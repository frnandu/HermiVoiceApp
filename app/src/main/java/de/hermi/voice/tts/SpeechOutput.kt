package de.hermi.voice.tts

import android.content.Context
import android.content.res.Resources
import android.media.AudioFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import de.hermi.voice.AppLocale
import de.hermi.voice.audio.EchoReference
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Sprachausgabe der Antwort über die auf dem Gerät installierten TTS-Engines.
 *
 * HermiVoice bringt keine eigenen Stimmen mit: Engines und Stimmen verwaltet Android
 * bzw. die jeweilige Engine-App. Die Sprache wird je Antwort erkannt; hat die
 * Standard-Engine dafür keine Stimme, kommen die übrigen installierten Engines dran.
 *
 * Spracherkennung und Engine-Bindung dauern (bis zu Sekunden) und laufen deshalb auf
 * einem eigenen Thread; alle öffentlichen Methoden kehren sofort zurück.
 *
 * [onVoiceMissing] (Main-Thread, einmal je Sprache): Keine Engine hat eine Stimme für
 * die erkannte Sprache, vorgelesen wird ersatzweise mit der Standardstimme. Der zweite
 * Wert nennt eine Engine, die die Sprache nach einem Download anbietet (oder null).
 * [onSpeakingChanged] (Main-Thread): Vorlesen hat begonnen bzw. ist zu Ende; Pausen
 * zwischen den Sätzen einer noch eintreffenden Antwort zählen als Vorlesen.
 */
class SpeechOutput(
    context: Context,
    private val onVoiceMissing: (Locale, String?) -> Unit = { _, _ -> },
    private val onSpeakingChanged: (Boolean) -> Unit = {}
) {

    private class Engine(val name: String?, val tts: TextToSpeech, val ready: CompletableFuture<Boolean>) {
        fun await(seconds: Long): Boolean =
            try { ready.get(seconds, TimeUnit.SECONDS) } catch (_: java.util.concurrent.TimeoutException) { false }

        fun supports(locale: Locale): Int =
            try { tts.isLanguageAvailable(locale) } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "hermi-tts") }

    /** Schützt [request] und die Engine-Aufrufe: Ein stop() darf nicht zwischen
     *  Gültigkeitsprüfung und speak() rutschen. */
    private val lock = Any()
    private var request = 0

    // Zustand der aktuellen Antwort, ebenfalls durch [lock] geschützt.
    private var receiving = false
    private var started = false
    private var queued = 0
    private var speaking = false

    /** Das gerade Vorgelesene, um es aus dem Mikrofonsignal herausrechnen zu können. */
    val echo = EchoReference()

    /** true, sobald die Stimme wirklich zu hören ist (bis zum Ende des Vorlesens). */
    @Volatile var isAudible = false
        private set

    private fun isCurrent(utteranceId: String?) = utteranceId?.substringBefore('/') == request.toString()

    private fun position() = SystemClock.elapsedRealtime() * EchoReference.RATE / 1000

    /** Zählt fertige Stücke; die Kennung eines Stücks ist „Nummer der Antwort/Stück“. */
    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            echo.started(utteranceId.orEmpty(), position())
            synchronized(lock) { if (isCurrent(utteranceId)) isAudible = true }
        }
        override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
            if (audioFormat == AudioFormat.ENCODING_PCM_16BIT && channelCount == 1) {
                echo.begin(utteranceId.orEmpty(), sampleRateInHz)
            }
        }
        override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
            if (audio != null) echo.append(utteranceId.orEmpty(), audio)
        }
        override fun onDone(utteranceId: String?) = ended(utteranceId)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = ended(utteranceId)
        override fun onError(utteranceId: String?, errorCode: Int) {
            Log.w(TAG, "TTS-Fehler beim Sprechen: $errorCode")
            ended(utteranceId)
        }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = ended(utteranceId)

        private fun ended(utteranceId: String?) = synchronized(lock) {
            if (isCurrent(utteranceId) && queued > 0) {
                queued--
                updateSpeaking()
            }
        }
    }

    /** Beim Start gebundene Standard-Engine; liefert auch die Engine-Liste. */
    private val initial = open(null)
    /** Gebundene Engines nach Paketname; weitere kommen erst bei Bedarf dazu. */
    private val engines = mutableMapOf(initial.tts.defaultEngine.orEmpty() to initial)

    // Nur auf dem Worker-Thread.
    private var lastLanguage: String? = null
    private val reportedMissing = mutableSetOf<String>()

    /** true, wenn die Init der Standard-Engine fehlgeschlagen ist (z. B. keine
     *  TTS-Engine installiert). Während der Init: false. */
    val isUnavailable: Boolean
        get() = initial.ready.isDone && !initial.ready.join()

    /** true, solange noch etwas vorgelesen wird oder gleich beginnt (Stimme lädt noch). */
    val isBusy: Boolean
        get() = synchronized(lock) { receiving || queued > 0 }

    /** Liest eine fertige Antwort vor und ersetzt eine laufende Wiedergabe. */
    fun speak(text: String, question: String = "") {
        beginAnswer(question).apply {
            append(text)
            finish()
        }
    }

    /**
     * Beginnt eine neue Antwort, die schon während des Empfangs vorgelesen wird, und
     * ersetzt eine laufende Wiedergabe. [question] hilft, die Sprache kurzer Antworten
     * zu erkennen. Jedes spätere [stop] oder [beginAnswer] beendet auch diese Antwort.
     */
    fun beginAnswer(question: String): Answer {
        val id = synchronized(lock) {
            stop()
            receiving = true
            request
        }
        return Answer(id, question).also { it.prepare() }
    }

    /**
     * Eine Antwort, die stückweise eintrifft: Jeder vollständige Satz geht sofort an
     * die Engine. Alle Methoden kehren sofort zurück und gehen von jedem Thread.
     */
    inner class Answer internal constructor(private val id: Int, private val question: String) {
        private val buffer = SentenceBuffer()
        private var pieces = 0

        // Nur auf dem Worker-Thread. Eine Antwort behält ihre Stimme, denn zwei
        // Engines würden durcheinander sprechen.
        private var engine: Engine? = null
        private var questionGuess: Guess? = null

        fun append(text: String) = synchronized(buffer) {
            buffer.append(text)?.let { piece -> enqueue { speakPiece(piece) } }
            Unit
        }

        /** Ende der Antwort: spricht auch den Rest ohne Satzzeichen. */
        fun finish() = synchronized(buffer) {
            buffer.rest()?.let { piece -> enqueue { speakPiece(piece) } }
            enqueue {
                synchronized(lock) {
                    if (id == request) {
                        receiving = false
                        updateSpeaking()
                    }
                }
            }
        }

        /** Verwirft die Antwort; eine neuere Wiedergabe bleibt unberührt. */
        fun cancel() = synchronized(lock) { if (id == request) stop() }

        /** Bindet die voraussichtliche Stimme schon, während das Modell noch arbeitet. */
        internal fun prepare() = enqueue {
            questionGuess = detect(question)
            val language = chooseLanguage(null, null, questionGuess, lastLanguage ?: appLanguage())
            findVoice(language, report = false)?.let { (engine, locale) ->
                synchronized(lock) { if (id == request) engine.tts.language = locale }
            }
        }

        private fun speakPiece(text: String) {
            if (synchronized(lock) { id != request }) return
            val clean = TtsTextPrep.clean(text)
            val chunks = TtsTextPrep.split(clean, TextToSpeech.getMaxSpeechInputLength() - 100)
            if (chunks.isEmpty()) return
            val target = engine ?: chooseVoice(clean) ?: return
            synchronized(lock) {
                // Inzwischen gestoppt oder durch eine neuere Antwort ersetzt.
                if (id != request) return
                for (chunk in chunks) {
                    val mode = if (started) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
                    val result = target.tts.speak(chunk, mode, null, "$id/${pieces++}")
                    if (result == TextToSpeech.SUCCESS) {
                        started = true
                        queued++
                    } else {
                        Log.w(TAG, "TTS speak() status=$result (0=SUCCESS)")
                    }
                }
                updateSpeaking()
            }
        }

        private fun chooseVoice(text: String): Engine? {
            val alone = detect(text)
            val withQuestion = if (question.isBlank()) null else detect("$question\n$text")
            val language = chooseLanguage(alone, withQuestion, questionGuess, lastLanguage ?: appLanguage())
            lastLanguage = language

            val (chosen, locale) = findVoice(language, report = true) ?: run {
                val fallback = readyEngines().firstOrNull()
                if (fallback == null) {
                    Log.w(TAG, "TTS nicht bereit, übersprungen")
                    return null
                }
                fallback to listOf(AppLocale.effectiveLocale(appContext), Locale.getDefault())
                    .firstOrNull { fallback.supports(it) >= 0 }
            }
            synchronized(lock) {
                if (id != request) return null
                if (locale != null) chosen.tts.language = locale
            }
            Log.i(TAG, "TTS: Sprache=$language (Antwort $alone, mit Frage $withQuestion) " +
                "Stimme=${locale?.toLanguageTag()} Engine=${chosen.name}")
            engine = chosen
            return chosen
        }
    }

    private fun enqueue(task: () -> Unit) {
        try {
            worker.execute {
                try {
                    task()
                } catch (_: InterruptedException) {
                    // shutdown() während des Wartens auf eine Engine.
                } catch (e: Exception) {
                    Log.w(TAG, "TTS speak() Fehler", e)
                }
            }
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "TTS bereits freigegeben, Ausgabe übersprungen")
        }
    }

    private fun appLanguage() = AppLocale.effectiveLocale(appContext).language

    /** Wahrscheinlichste Sprache laut geräteinterner Android-Erkennung. */
    private fun detect(text: String): Guess? {
        if (Build.VERSION.SDK_INT < 29 || text.isBlank()) return null
        return try {
            val sample = text.take(DETECT_CHARS)
            val result = appContext.getSystemService(TextClassificationManager::class.java)
                .textClassifier.detectLanguage(TextLanguage.Request.Builder(sample).build())
            if (result.localeHypothesisCount == 0) return null
            val top = result.getLocale(0)
            Guess(top.language, result.getConfidenceScore(top), sample.count { it.isLetter() })
        } catch (e: Exception) {
            Log.w(TAG, "Spracherkennung des Textes fehlgeschlagen", e)
            null
        }
    }

    /** Standard-Engine zuerst, dann die übrigen; null, wenn keine eine Stimme hat. */
    private fun findVoice(language: String, report: Boolean): Pair<Engine, Locale>? {
        // Region des Nutzers bevorzugen (en-GB statt irgendeines Englisch).
        val system = Resources.getSystem().configuration.locales
        val locales = (0 until system.size()).map { system[it] }
            .filter { it.language == language } + Locale.forLanguageTag(language)

        var downloadable: String? = null
        for (engine in readyEngines()) {
            for (l in locales) {
                val support = engine.supports(l)
                if (support >= TextToSpeech.LANG_AVAILABLE) return engine to l
                if (support == TextToSpeech.LANG_MISSING_DATA && downloadable == null) {
                    downloadable = initial.tts.engines.firstOrNull { it.name == engine.name }?.label
                }
            }
        }
        if (report && reportedMissing.add(language)) {
            val hint = downloadable
            main.post { onVoiceMissing(Locale.forLanguageTag(language), hint) }
        }
        return null
    }

    /** Alle benutzbaren Engines, die aktuelle Standard-Engine zuerst (der Nutzer kann sie
     *  jederzeit umstellen). Träge: Gebunden wird nur, was wirklich abgefragt wird. */
    private fun readyEngines(): Sequence<Engine> {
        val defaultName = initial.tts.defaultEngine.orEmpty()
        val names = listOf(defaultName) + initial.tts.engines.map { it.name }.filter { it != defaultName }
        return names.asSequence().mapNotNull { name ->
            val engine = synchronized(lock) { engines.getOrPut(name) { open(name.ifEmpty { null }) } }
            if (engine.await(if (name == defaultName) INIT_TIMEOUT_S else OTHER_INIT_TIMEOUT_S)) {
                engine
            } else {
                // Nicht merken: Beim nächsten Mal neu versuchen.
                synchronized(lock) { engines.remove(name) }
                engine.tts.shutdown()
                null
            }
        }
    }

    private fun open(engine: String?): Engine {
        val ready = CompletableFuture<Boolean>()
        val tts = TextToSpeech(appContext, { status ->
            Log.i(TAG, "TTS-Init ${engine ?: "Standard"}: ${if (status == TextToSpeech.SUCCESS) "SUCCESS" else "status=$status"}")
            ready.complete(status == TextToSpeech.SUCCESS)
        }, engine)
        tts.setOnUtteranceProgressListener(progress)
        return Engine(engine ?: tts.defaultEngine, tts, ready)
    }

    /** Nur mit [lock] aufrufen. */
    private fun updateSpeaking() {
        val now = queued > 0 || (receiving && started)
        if (now == speaking) return
        speaking = now
        if (!now) isAudible = false
        main.post { onSpeakingChanged(now) }
    }

    /** Bricht die laufende Wiedergabe ab (z. B. beim Start einer neuen Aufnahme). */
    fun stop() = synchronized(lock) {
        request++
        receiving = false
        started = false
        queued = 0
        stopEngines()
        echo.stopped(position())
        updateSpeaking()
    }

    private fun stopEngines() {
        for (engine in engines.values) {
            try { engine.tts.stop() } catch (e: Exception) { Log.w(TAG, "TTS stop() Fehler", e) }
        }
    }

    /** Gibt alle Engines frei (z. B. im onDestroy der Activity). */
    fun shutdown() {
        worker.shutdownNow()
        synchronized(lock) {
            request++
            for (engine in engines.values) engine.tts.shutdown()
            engines.clear()
        }
    }

    companion object {
        private const val TAG = "HermiVoice"
        private const val INIT_TIMEOUT_S = 15L
        private const val OTHER_INIT_TIMEOUT_S = 5L
        private const val DETECT_CHARS = 1000
        private const val SHORT_TEXT_LETTERS = 40

        /**
         * Kurze Texte erkennt Android oft falsch („Ja, klar.“ → Schwedisch, 0,72) oder nur
         * zögerlich („Nie mam dostępu do internetu.“ → Polnisch, 0,63). Ist die Antwort
         * allein nicht eindeutig, entscheidet sie deshalb zusammen mit der Frage, dann die
         * Frage allein (Antwort nur aus Eigennamen), zuletzt [fallback].
         */
        internal fun chooseLanguage(
            answer: Guess?, withQuestion: Guess?, question: Guess?, fallback: String
        ): String = when {
            answer != null && answer.isClear() -> answer.language
            withQuestion != null && withQuestion.score >= 0.5f -> withQuestion.language
            question != null && question.isClear() -> question.language
            else -> fallback
        }
    }

    internal data class Guess(val language: String, val score: Float, val letters: Int) {
        fun isClear() = score >= if (letters < SHORT_TEXT_LETTERS) 0.9f else 0.5f
        override fun toString() = "$language=$score"
    }
}

package de.hermi.voice.stt

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import kotlin.math.abs

/**
 * Diktat über OSTT mit Live-Vorschau. OSTT liefert selbst keine Zwischenergebnisse und
 * nimmt nur eine Anfrage gleichzeitig an. Deshalb geht das bisher Gesprochene während
 * der Aufnahme wiederholt als eigene kurze Anfrage ([OsttSession]) an OSTT.
 *
 * Damit das Ergebnis nach dem Loslassen schnell da ist:
 * - Deckt die letzte Vorschau schon alles Gesprochene ab, ist sie das Ergebnis.
 * - Text bis zu einer Sprechpause steht fest, sobald der Abschnitt lang genug ist;
 *   danach wird nur noch der Rest erkannt.
 *
 * [write] und [finish] gehen von jedem Thread, [cancel] nur vom Main-Thread; alle
 * Callbacks und der gesamte Zustand liegen auf dem Main-Thread. Nach [finish] kommt
 * genau EIN [onResult] oder [onFailure], außer nach [cancel].
 */
@RequiresApi(33)
class OsttDictation(
    context: Context,
    component: ComponentName,
    private val silenceFactor: Float,
    private val silenceFloor: Float,
    private val onPartial: (String) -> Unit,
    private val onResult: (String) -> Unit,
    private val onFailure: (Int) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val recognizer =
        SpeechRecognizer.createSpeechRecognizer(context.applicationContext, component)

    // Aktueller Abschnitt; alle Positionen in Samples ab Abschnittsbeginn.
    private val blocks = ArrayDeque<FloatArray>()
    private var length = 0
    private var speechEnd = 0
    /** Letzte Sprechpause: Hier lässt sich der Abschnitt teilen (0 = keine). */
    private var cut = 0
    private var previewed = 0
    private var previewText = ""

    /** Feststehender Text der abgeschlossenen Abschnitte. */
    private var committed = ""
    private var peak = 0f
    private var session: OsttSession? = null
    private var previewsEnabled = true
    private var nextPreviewAt = 0L
    private var retryAt = 0L
    private var retries = 0
    private var finishedAt = 0L
    private var ended = false

    /** Nimmt 16-kHz-Mono-Samples (-1..1) an; [samples] darf danach nicht mehr geändert werden. */
    fun write(samples: FloatArray) {
        main.post {
            if (ended || finishedAt != 0L) return@post
            blocks.addLast(samples)
            length += samples.size
            val level = samples.maxOfOrNull { abs(it) } ?: 0f
            if (level > peak) peak = level
            if (level >= maxOf(peak * silenceFactor, silenceFloor)) speechEnd = length
            if (speechEnd > 0 && inPause() && cut < speechEnd) cut = length
            step()
        }
    }

    /** Ende der Aufnahme. */
    fun finish() {
        main.post {
            if (ended || finishedAt != 0L) return@post
            finishedAt = SystemClock.elapsedRealtime()
            step()
        }
    }

    fun cancel() {
        end()
        session?.cancel()
        session = null
    }

    private fun end() {
        if (ended) return
        ended = true
        // Nicht aus dem Callback des Recognizers heraus zerstören.
        main.post { recognizer.destroy() }
    }

    private fun inPause() = length - speechEnd >= PAUSE

    /** Entscheidet, ob jetzt eine Anfrage fällig ist. Läuft nach jedem Block und Ergebnis. */
    private fun step() {
        if (ended || session != null) return
        if (finishedAt != 0L) {
            val covered = previewText.isNotBlank() && previewed >= speechEnd + MARGIN
            val onlySilenceLeft = speechEnd == 0 && committed.isNotEmpty()
            if (covered || onlySilenceLeft) complete(previewText) else request(length, final = true)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!previewsEnabled || speechEnd == 0 || now < retryAt) return
        if (inPause()) {
            // Sofort, denn das ist oft schon das Ende der Nachricht.
            if (previewed < speechEnd + MARGIN) request(length)
        } else if (cut >= COMMIT_AFTER) {
            request(cut)
        } else if (length - previewed >= PREVIEW_STEP && length <= MAX_ROLLING &&
            now >= nextPreviewAt
        ) {
            request(length)
        }
    }

    /** Lässt die ersten [covers] Samples des Abschnitts erkennen (immer eine Blockgrenze). */
    private fun request(covers: Int, final: Boolean = false) {
        val atPause = covers == cut || inPause()
        val startedAt = SystemClock.elapsedRealtime()
        val audio = FloatArray(covers)
        var pos = 0
        for (b in blocks) {
            if (pos >= covers) break
            b.copyInto(audio, pos)
            pos += b.size
        }

        fun failed(code: Int) {
            session = null
            // Vorübergehend: OSTT arbeitet für eine andere App oder startet gerade neu.
            val transient = code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                code == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
            when {
                final && transient && retries++ < MAX_RETRIES -> main.postDelayed(::step, RETRY_MS)
                final -> { end(); onFailure(code) }
                else -> {
                    // Vorschau ist Beiwerk: Ein echter Fehler meldet sich beim Endergebnis.
                    Log.w(TAG, "OSTT-Vorschau fehlgeschlagen: $code")
                    if (!transient) previewsEnabled = false
                    retryAt = SystemClock.elapsedRealtime() + RETRY_MS
                    main.postDelayed(::step, RETRY_MS)
                }
            }
        }

        try {
            session = OsttSession(recognizer, onResult = { text ->
                session = null
                if (final) {
                    complete(text)
                } else {
                    // Teilt die Anfrage an einer älteren Pause, zeigt die Vorschau schon mehr.
                    if (text.isNotBlank() && covers >= previewed) onPartial(join(committed, text))
                    previewed = covers
                    previewText = text
                    if (text.isNotBlank() && atPause && covers >= COMMIT_AFTER) commit(covers)
                    // Lücke lassen: Eine laufende Vorschau lässt sich nicht unterbrechen und
                    // würde das Endergebnis nach dem Loslassen aufhalten.
                    val now = SystemClock.elapsedRealtime()
                    nextPreviewAt = now + (now - startedAt) / 2
                    // Erst den Callback des Recognizers verlassen, dann neu starten.
                    main.post(::step)
                }
            }, onFailure = ::failed).also {
                it.start()
                it.write(audio)
                it.finish()
            }
        } catch (e: Exception) {
            Log.e(TAG, "OSTT-Anfrage fehlgeschlagen", e)
            failed(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    /** Schreibt den Vorschautext der ersten [samples] fest und verwirft deren Audio. */
    private fun commit(samples: Int) {
        committed = join(committed, previewText)
        var dropped = 0
        while (dropped < samples) dropped += blocks.removeFirst().size
        length -= dropped
        speechEnd = maxOf(0, speechEnd - dropped)
        cut = maxOf(0, cut - dropped)
        previewed = 0
        previewText = ""
    }

    private fun complete(text: String) {
        end()
        Log.i(TAG, "OSTT: Text ${SystemClock.elapsedRealtime() - finishedAt} ms nach Aufnahmeende")
        onResult(join(committed, text))
    }

    private fun join(a: String, b: String) = "$a $b".trim()

    private companion object {
        const val TAG = "HermiVoice"
        const val MS = 16
        /** So lange Stille gilt als Sprechpause. */
        const val PAUSE = 400 * MS
        /** Stille, die eine Vorschau nach dem letzten Wort mindestens enthalten muss,
         *  um als Endergebnis zu gelten (sonst fehlt evtl. eine leise Endsilbe). */
        const val MARGIN = 200 * MS
        const val PREVIEW_STEP = 800 * MS
        const val COMMIT_AFTER = 3_000 * MS
        /** Längere Abschnitte ohne Pause nicht mehr fortlaufend neu erkennen. */
        const val MAX_ROLLING = 10_000 * MS
        const val RETRY_MS = 300L
        const val MAX_RETRIES = 10
    }
}

package de.hermi.voice.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import de.hermi.voice.audio.AudioSource
import de.hermi.voice.audio.EchoFilter
import de.hermi.voice.tts.SpeechPlayer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.tanh

/**
 * Hört während des Vorlesens mit ([BargeInDetector]): Beim leisesten Verdacht hält die Stimme
 * ([player]) an. Ob wirklich der Nutzer gemeint war, sagt [check] anhand des erkannten Textes
 * (gerufen auf dem Audio-Thread, Antwort von überall; die Aufnahme zu holen dauert etwas
 * und gehört auf einen anderen Thread). Bis dahin dauert die Pause höchstens
 * [CLEAR_WAIT_MS]; eine spätere Antwort zählt trotzdem noch. Bei allem anderen geht das
 * Vorlesen an derselben Stelle weiter. Unabhängig davon hört ein eigenes Modell die ganze
 * Zeit auf [wakePhrases].
 *
 * [onHeard] kommt genau einmal, auf einem eigenen Thread, nie mit [Heard.NOTHING]. Nach
 * [Heard.TALK] (nur mit [anySpeech]) ist sie selbst die Aufnahme dieser Nachricht: Alles ab
 * kurz vor dem ersten Wort bleibt gepuffert und geht mit [start] an die Erkennung. Ein
 * Wechsel des Mikrofons mitten im Satz würde Wörter verschlucken.
 *
 * [playing]: Die Stimme ist wirklich zu hören (vorher gibt es nichts zu unterbrechen).
 * [profiles]: das bisher Gelernte je Ausgabegerät.
 */
class BargeInSource(
    private val context: Context,
    private val amplify: Boolean,
    private val player: SpeechPlayer,
    private val profiles: MutableMap<Int, BargeInDetector.Profile>,
    private val wakePhrases: List<String>,
    private val anySpeech: Boolean,
    private val playing: () -> Boolean,
    private val check: (() -> FloatArray, (Heard) -> Unit) -> Unit,
    private val onHeard: (Heard) -> Unit
) : AudioSource {

    @Volatile override var gain = 1f
    @Volatile private var open = true

    private class Sink(val onSamples: (FloatArray) -> Unit, val onAmplitude: (Float) -> Unit)
    @Volatile private var sink: Sink? = null

    private val lock = Any()
    private var finished = false
    private val onFinished = mutableListOf<() -> Unit>()

    private val reported = AtomicBoolean()

    private fun report(heard: Heard) {
        if (open && reported.compareAndSet(false, true)) onHeard(heard)
    }

    /** Eigener Thread, denn das Laden des Modells darf das Mikrofon nicht aufhalten. */
    private val forWakeWord = LinkedBlockingQueue<FloatArray>()
    @Volatile private var spotting = true

    private fun spotWakeWord() {
        val spotter = WakeModel.spotter(context, wakePhrases) ?: return
        val stream = spotter.createStream()
        try {
            while (open && !reported.get()) {
                val block = forWakeWord.poll(200, TimeUnit.MILLISECONDS) ?: continue
                stream.acceptWaveform(block, WakeModel.SAMPLE_RATE)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                    if (spotter.getResult(stream).keyword.isEmpty()) continue
                    Log.i(TAG, "Unterbrechen: Aktivierungswort")
                    report(Heard.WAKE)
                    return
                }
            }
        } finally {
            stream.release()
            spotter.release()
        }
    }

    fun listen() {
        thread(name = "hermi-barge-in-wake") {
            try {
                spotWakeWord()
            } catch (e: Exception) {
                Log.e(TAG, "Aktivierungswort beim Vorlesen nicht möglich", e)
            } finally {
                spotting = false
                forWakeWord.clear()
            }
        }
        thread(name = "hermi-barge-in") {
            try {
                run()
            } catch (e: Exception) {
                Log.e(TAG, "Unterbrechen nicht möglich", e)
            } finally {
                val callbacks = synchronized(lock) {
                    finished = true
                    onFinished.toList()
                }
                callbacks.forEach { it() }
            }
        }
    }

    override fun start(onSamples: (FloatArray) -> Unit, onAmplitude: (Float) -> Unit) {
        sink = Sink(onSamples, onAmplitude)
    }

    override fun stop(onFinished: () -> Unit) {
        open = false
        val done = synchronized(lock) {
            if (!finished) this.onFinished += onFinished
            finished
        }
        if (done) onFinished()
    }

    fun close() = stop { }

    @SuppressLint("MissingPermission") // Der freihändige Modus läuft nur mit erteilter Berechtigung.
    private fun run() {
        // Nicht VOICE_COMMUNICATION: Deren Echounterdrückung kann das Mikrofon während der
        // Wiedergabe ganz stummschalten, auch den Nutzer (so beim Pixel 9).
        val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, WakeModel.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, WakeModel.SAMPLE_RATE * 2
        )
        val vad = WakeModel.vad(context)
        var paused = false
        var interrupted = false
        /** Antworten von [check] mit der Nummer der Pause, zu der sie gehören. */
        val answers = ConcurrentLinkedQueue<Pair<Int, Heard>>()
        var pauses = 0
        var resumeAt = Long.MAX_VALUE
        try {
            if (mic.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "Unterbrechen: Mikrofon nicht verfügbar")
                return
            }
            mic.startRecording()

            var detector: BargeInDetector? = null
            val pcm = ShortArray(WakeModel.WINDOW)
            val played = FloatArray(WakeModel.WINDOW)
            val held = ArrayDeque<FloatArray>()
            /** Die letzten Sekunden, um die Vorlesestimme aus einer Aufnahme herauszurechnen. */
            val recent = ArrayDeque<Pair<FloatArray, FloatArray?>>()
            var sincePause = 0
            var tail = TAIL
            var frames = 0L
            var count = 0
            // Nach dem Ende noch kurz weiterlesen: Das Satzende steckt im Puffer.
            while (open || (sink != null && tail-- > 0)) {
                if (mic.read(pcm, 0, pcm.size) != pcm.size) break
                val block = FloatArray(pcm.size) { pcm[it] / 32768f }
                val time = recordedAt(mic, frames)
                frames += pcm.size
                held.addLast(block)
                if (spotting) forWakeWord += block
                if (!interrupted) {
                    while (!paused && held.size > BEFORE) held.removeFirst()
                    if (!playing()) continue
                    val current = detector ?: BargeInDetector(
                        profiles.getOrPut(player.outputType) { BargeInDetector.Profile() }, vad::compute
                    ).also { detector = it }
                    val known = player.read(time + BargeInDetector.LOOKAHEAD * WINDOW_NANOS, played)
                    recent.addLast(block to if (known) played.copyOf() else null)
                    if (recent.size > MEMORY) recent.removeFirst()
                    sincePause++
                    val event = current.accept(block, if (known) played else null)
                    if (event != BargeInDetector.Event.NONE || ++count % 16 == 0) log(event, current)
                    when (event) {
                        BargeInDetector.Event.PAUSE -> {
                            player.pause()
                            paused = true
                            pauses++
                            sincePause = 0
                            resumeAt = Long.MAX_VALUE
                        }
                        BargeInDetector.Event.CHECK -> {
                            if (anySpeech && current.isStillTalking) {
                                interrupted = true
                            } else {
                                val number = pauses
                                check(clip(recent, sincePause + LEAD, current)) { answers += number to it }
                                val wait = if (!current.isClear) 0L else if (anySpeech) TALK_WAIT_MS else CLEAR_WAIT_MS
                                resumeAt = SystemClock.elapsedRealtime() + wait
                            }
                        }
                        BargeInDetector.Event.NONE -> {}
                    }
                    while (true) {
                        val (number, heard) = answers.poll() ?: break
                        val isCurrent = paused && number == pauses
                        when (heard) {
                            Heard.STOP, Heard.WAKE -> report(heard)
                            // Nach dem Weiterlesen fehlt der Anfang des Gesagten.
                            Heard.TALK -> if (isCurrent) interrupted = true
                            Heard.NOTHING -> if (isCurrent) resumeAt = 0L
                        }
                    }
                    if (interrupted) {
                        report(Heard.TALK)
                    } else {
                        if (paused && !reported.get() && SystemClock.elapsedRealtime() >= resumeAt) {
                            current.resume()
                            player.resume()
                            paused = false
                        }
                        continue
                    }
                }
                val target = sink ?: continue
                while (held.isNotEmpty()) deliver(held.removeFirst(), target)
            }
        } finally {
            if (paused && !interrupted) player.resume()
            try { mic.stop() } catch (_: IllegalStateException) {}
            mic.release()
            vad.release()
        }
    }

    private val timestamp = AudioTimestamp()

    /** Wann (System.nanoTime) das Mikrofon den Frame [frame] aufgenommen hat. */
    private fun recordedAt(mic: AudioRecord, frame: Long): Long =
        if (mic.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
            timestamp.nanoTime + (frame - timestamp.framePosition) * 1_000_000_000L / WakeModel.SAMPLE_RATE
        } else {
            System.nanoTime() - WINDOW_NANOS
        }

    /** Nur Pegel, zum Nachjustieren auf echten Geräten. */
    private fun log(event: BargeInDetector.Event, detector: BargeInDetector) {
        Log.d(TAG, "Unterbrechen: %s Mikrofon=%.4f Echo=%.4f unerklärt=%.4f Versatz=%d ms%s".format(
            event, detector.level, detector.expected, detector.unexplained, detector.lagMs,
            if (detector.isReady) "" else " (lernt)"
        ))
    }

    /** Stellt die letzten [windows] Fenster zum Erkennen bereit; gerechnet wird erst beim Aufruf. */
    private fun clip(
        recent: Collection<Pair<FloatArray, FloatArray?>>, windows: Int, detector: BargeInDetector
    ): () -> FloatArray {
        val blocks = recent.toList()
        val delay = (BargeInDetector.LOOKAHEAD * WakeModel.WINDOW + detector.lagMs * WakeModel.SAMPLE_RATE / 1000)
        return {
            val mic = FloatArray(blocks.size * WakeModel.WINDOW) { blocks[it / WakeModel.WINDOW].first[it % WakeModel.WINDOW] }
            val played = FloatArray(mic.size) {
                val i = it - delay
                if (i < 0 || i >= mic.size) 0f else blocks[i / WakeModel.WINDOW].second?.get(i % WakeModel.WINDOW) ?: 0f
            }
            // Etwas Stille am Ende: Manche Erkenner verschlucken sonst das letzte Wort.
            EchoFilter.clean(mic, played, minOf(mic.size, windows * WakeModel.WINDOW)).copyOf(
                minOf(mic.size, windows * WakeModel.WINDOW) + SILENCE
            )
        }
    }

    private fun deliver(block: FloatArray, target: Sink) {
        if (amplify) for (i in block.indices) block[i] = tanh(block[i] * gain)
        target.onSamples(block)
        target.onAmplitude(block.max())
    }

    private companion object {
        const val TAG = "HermiVoice"
        const val WINDOW_NANOS = WakeModel.WINDOW * 1_000_000_000L / WakeModel.SAMPLE_RATE // 32 ms
        /** So viele Fenster vor dem Anhalten gehören schon zur Nachricht (Wortanfang). */
        const val BEFORE = 12
        const val TAIL = 9
        /** Für die Prüfung genügt weniger Vorlauf, denn dort stört die Vorlesestimme noch. */
        const val LEAD = 8
        const val MEMORY = 190 // 6 s
        const val SILENCE = 3_200
        /** So lange wartet das Vorlesen auf den erkannten Text, wenn deutlich gesprochen wurde. */
        const val CLEAR_WAIT_MS = 1_200L
        const val TALK_WAIT_MS = 3_000L
    }
}

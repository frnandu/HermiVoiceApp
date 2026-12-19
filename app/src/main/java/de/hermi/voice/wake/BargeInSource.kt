package de.hermi.voice.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.util.Log
import de.hermi.voice.audio.AudioSource
import de.hermi.voice.tts.SpeechPlayer
import kotlin.concurrent.thread
import kotlin.math.tanh

/**
 * Hört während des Vorlesens mit ([BargeInDetector]): Beim leisesten Verdacht hält die Stimme
 * ([player]) an, und spricht wirklich jemand, meldet sie [onSpeech] (einmal, auf dem
 * Audio-Thread). Sonst geht das Vorlesen an derselben Stelle weiter.
 *
 * Danach ist sie selbst die Aufnahme dieser Nachricht: Alles ab kurz vor dem ersten Wort
 * bleibt gepuffert und geht mit [start] an die Erkennung. Ein Wechsel des Mikrofons mitten
 * im Satz würde Wörter verschlucken.
 *
 * [playing]: Die Stimme ist wirklich zu hören (vorher gibt es nichts zu unterbrechen).
 * [profiles]: das bisher Gelernte je Ausgabegerät.
 */
class BargeInSource(
    private val context: Context,
    private val amplify: Boolean,
    private val player: SpeechPlayer,
    private val profiles: MutableMap<Int, BargeInDetector.Profile>,
    private val playing: () -> Boolean,
    private val onSpeech: () -> Unit
) : AudioSource {

    @Volatile override var gain = 1f
    @Volatile private var open = true

    private class Sink(val onSamples: (FloatArray) -> Unit, val onAmplitude: (Float) -> Unit)
    @Volatile private var sink: Sink? = null

    private val lock = Any()
    private var finished = false
    private val onFinished = mutableListOf<() -> Unit>()

    fun listen() {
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
                if (!interrupted) {
                    while (!paused && held.size > BEFORE) held.removeFirst()
                    if (!playing()) continue
                    val current = detector ?: BargeInDetector(
                        profiles.getOrPut(player.outputType) { BargeInDetector.Profile() }, vad::compute
                    ).also { detector = it }
                    val known = player.read(time + BargeInDetector.LOOKAHEAD * WINDOW_NANOS, played)
                    val event = current.accept(block, if (known) played else null)
                    when (event) {
                        BargeInDetector.Event.PAUSE -> { player.pause(); paused = true }
                        BargeInDetector.Event.RESUME -> { player.resume(); paused = false }
                        BargeInDetector.Event.INTERRUPT -> interrupted = true
                        BargeInDetector.Event.NONE -> {}
                    }
                    if (event != BargeInDetector.Event.NONE || ++count % 16 == 0) log(event, current)
                    if (!interrupted) continue
                    onSpeech()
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
    }
}

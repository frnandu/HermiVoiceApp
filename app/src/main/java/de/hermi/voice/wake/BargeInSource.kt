package de.hermi.voice.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import de.hermi.voice.audio.AudioSource
import de.hermi.voice.audio.EchoCanceller
import de.hermi.voice.audio.EchoReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Hört während des Vorlesens mit, rechnet die eigene Stimme ([echo]) heraus und meldet
 * [onSpeech] (einmal, auf dem Audio-Thread), sobald jemand hineinspricht.
 *
 * Danach ist sie selbst die Aufnahme dieser Nachricht: Alles ab kurz vor dem ersten Wort
 * bleibt gepuffert und geht mit [start] an die Erkennung. Ein Wechsel des Mikrofons mitten
 * im Satz würde Wörter verschlucken.
 *
 * [playing]: Die Stimme ist wirklich zu hören (vorher gibt es nichts zu unterbrechen).
 */
class BargeInSource(
    private val context: Context,
    private val amplify: Boolean,
    private val echo: EchoReference,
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
        // Wiedergabe ganz stummschalten (siehe EchoCanceller).
        val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, WakeModel.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, WakeModel.SAMPLE_RATE * 2
        )
        val vad = WakeModel.vad(context)
        try {
            if (mic.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "Unterbrechen: Mikrofon nicht verfügbar")
                return
            }
            mic.startRecording()

            val canceller = EchoCanceller(echo)
            val detector = BargeInDetector(vad::compute)
            val pcm = ShortArray(BLOCK)
            val held = ArrayDeque<FloatArray>()
            var interrupted = false
            var tail = TAIL_BLOCKS
            var position = 0L
            var blocks = 0
            // Nach dem Ende noch kurz weiterlesen: Das Satzende steckt im Puffer.
            while (open || (sink != null && tail-- > 0)) {
                if (mic.read(pcm, 0, BLOCK) != BLOCK) break
                val raw = FloatArray(BLOCK) { pcm[it] / 32768f }
                // Samples zählen ist genauer als die Uhr; neu ansetzen nur nach einer Lücke.
                position += BLOCK
                val clock = SystemClock.elapsedRealtime() * WakeModel.SAMPLE_RATE / 1000 - BLOCK
                if (abs(clock - position) > WakeModel.SAMPLE_RATE / 2) position = clock
                val block = canceller.process(raw, position)
                held.addLast(block)
                if (!interrupted) {
                    if (held.size > BEFORE_BLOCKS) held.removeFirst()
                    if (!playing()) continue
                    interrupted = detector.accept(block, canceller.echo, canceller.ready, canceller.settling)
                    if (interrupted || ++blocks % 5 == 0) {
                        // Nur Pegel, zum Nachjustieren auf echten Geräten.
                        Log.d(TAG, (if (interrupted) "Unterbrochen" else "Unterbrechen") +
                            ": Mikrofon=%.4f ohne Echo=%.4f Verhältnis=%.3f Grenze=%.3f Verzögerung=%s%s".format(
                                level(raw), level(block), detector.ratio, detector.limit,
                                canceller.delay?.let { "${it / 16} ms" },
                                if (canceller.settling) " (passt an)" else if (canceller.ready) "" else " (ohne Echo)"
                            ))
                    }
                    if (!interrupted) continue
                    onSpeech()
                }
                val target = sink ?: continue
                while (held.isNotEmpty()) deliver(held.removeFirst(), target)
            }
        } finally {
            try { mic.stop() } catch (_: IllegalStateException) {}
            mic.release()
            vad.release()
        }
    }

    private fun level(a: FloatArray) = sqrt(a.sumOf { (it * it).toDouble() } / a.size)

    private fun deliver(block: FloatArray, target: Sink) {
        if (amplify) for (i in block.indices) block[i] = tanh(block[i] * gain)
        target.onSamples(block)
        target.onAmplitude(block.max())
    }

    private companion object {
        const val TAG = "HermiVoice"
        const val BLOCK = WakeModel.WINDOW * 3 // 96 ms
        /** Ab hier gehört der Ton zur Nachricht: Ansprechzeit plus leiser Wortanfang. */
        const val BEFORE_BLOCKS = 8
        const val TAIL_BLOCKS = 3
    }
}

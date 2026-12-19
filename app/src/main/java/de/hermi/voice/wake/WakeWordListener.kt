package de.hermi.voice.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.Vad
import kotlin.concurrent.thread

/**
 * Hört auf die Aktivierungswörter. Ein eigener Thread besitzt Modelle und Mikrofon;
 * [listening] gibt das Mikrofon frei bzw. öffnet es wieder, die Modelle bleiben geladen.
 *
 * Um Akku zu sparen, läuft dauerhaft nur die sehr kleine Spracherkennung „spricht da
 * jemand?“ (VAD); das eigentliche Modell rechnet nur, solange gesprochen wird.
 *
 * Callbacks kommen auf dem Listener-Thread.
 */
class WakeWordListener(
    private val context: Context,
    private val phrases: List<String>,
    private val onWake: () -> Unit,
    private val onUnusable: () -> Unit
) {
    private val lock = Object()
    private var wanted = false
    private var released = false
    @Volatile private var record: AudioRecord? = null

    var listening: Boolean
        get() = synchronized(lock) { wanted }
        set(value) {
            synchronized(lock) {
                if (wanted == value) return
                wanted = value
                lock.notifyAll()
            }
            // Weckt einen blockierten read(), damit das Mikrofon sofort frei wird.
            if (!value) try { record?.stop() } catch (_: IllegalStateException) {}
        }

    init {
        thread(name = "hermi-wake") { run() }
    }

    fun release() {
        listening = false
        synchronized(lock) {
            released = true
            lock.notifyAll()
        }
    }

    private fun active() = synchronized(lock) { wanted && !released }

    private fun run() {
        var spotter: KeywordSpotter? = null
        var vad: Vad? = null
        try {
            spotter = WakeModel.spotter(context, phrases)
            if (spotter == null) {
                onUnusable()
                return
            }
            vad = WakeModel.vad(context)
            Log.i(TAG, "Aktivierungswörter geladen: $phrases")
            while (true) {
                synchronized(lock) { while (!wanted && !released) lock.wait() }
                if (!active()) return
                if (!listen(spotter, vad)) synchronized(lock) {
                    // Mikrofon gerade nicht verfügbar (z. B. Anruf): gleich noch einmal.
                    if (wanted && !released) lock.wait(RETRY_MS)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Aktivierungswörter nicht nutzbar", e)
            onUnusable()
        } finally {
            spotter?.release()
            vad?.release()
        }
    }

    /** Hört zu, bis das Wort fällt oder [listening] aus ist; false bei Mikrofonproblemen. */
    @SuppressLint("MissingPermission") // Der Dienst startet nur mit erteilter Berechtigung.
    private fun listen(spotter: KeywordSpotter, vad: Vad): Boolean {
        val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, WakeModel.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, WakeModel.SAMPLE_RATE * 2
        )
        var stream: OnlineStream? = null
        try {
            if (mic.state != AudioRecord.STATE_INITIALIZED) return false
            record = mic
            mic.startRecording()
            vad.reset()
            val pcm = ShortArray(BLOCK)
            val before = ArrayDeque<FloatArray>()
            var hold = 0
            while (active()) {
                val n = mic.read(pcm, 0, BLOCK)
                if (!active()) break
                if (n != BLOCK) return false
                val block = FloatArray(BLOCK) { pcm[it] / 32768f }
                val speech = (0 until BLOCK step WakeModel.WINDOW)
                    .maxOf { vad.compute(block.copyOfRange(it, it + WakeModel.WINDOW)) }
                if (speech >= GATE) hold = HOLD_BLOCKS
                if (hold == 0) {
                    stream?.release()
                    stream = null
                    before.addLast(block)
                    if (before.size > BEFORE_BLOCKS) before.removeFirst()
                    continue
                }
                hold--
                val current = stream ?: spotter.createStream().also { fresh ->
                    stream = fresh
                    // Der leise Wortanfang liegt vor dem Ansprechen der VAD.
                    before.forEach { fresh.acceptWaveform(it, WakeModel.SAMPLE_RATE) }
                    before.clear()
                }
                current.acceptWaveform(block, WakeModel.SAMPLE_RATE)
                while (spotter.isReady(current)) {
                    spotter.decode(current)
                    val hit = spotter.getResult(current).keyword
                    if (hit.isNotEmpty()) {
                        Log.i(TAG, "Aktivierungswort erkannt: ${phrases.getOrNull(hit.toIntOrNull() ?: -1)}")
                        synchronized(lock) { wanted = false }
                        onWake()
                        return true
                    }
                }
            }
            return true
        } finally {
            record = null
            try { mic.stop() } catch (_: IllegalStateException) {}
            mic.release()
            stream?.release()
        }
    }

    private companion object {
        const val TAG = "HermiVoice"
        const val RETRY_MS = 3_000L
        const val BLOCK = WakeModel.WINDOW * 3 // 96 ms
        const val GATE = 0.3f
        const val HOLD_BLOCKS = 12
        const val BEFORE_BLOCKS = 6
    }
}

package de.hermi.voice.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.floor

/**
 * Spielt von der Engine nur erzeugtes Audio selbst ab. Anders als bei der Wiedergabe durch
 * die Engine lässt es sich sofort anhalten und an derselben Stelle fortsetzen, und [read]
 * weiß genau, was wann aus dem Lautsprecher kommt (für das Unterbrechen durch Sprechen).
 *
 * Stücke spielen in der Reihenfolge von [expect]. [onAudible] und [onEnded] melden (auf dem
 * Wiedergabe-Thread), dass ein Stück wirklich zu hören bzw. zu Ende ist; nach [stop] kommt
 * für die verworfenen Stücke nichts mehr. Thread-sicher.
 */
class SpeechPlayer(
    private val onAudible: (String) -> Unit,
    private val onEnded: (String) -> Unit,
    /** Eine mit [mark] gemeldete Stelle (Zeichenposition im Stück) ist jetzt zu hören. */
    private val onMark: (String, Int) -> Unit = { _, _ -> }
) {
    private class Piece(val id: String) {
        var rate = 0
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var channels = 1
        val chunks = ArrayDeque<ShortArray>()
        var complete = false
        var audible = false
        var firstFrame = -1L
        var endFrame = Long.MAX_VALUE
        /** Wortanfänge: Frame im Audio des Stücks → Zeichenposition im Text. */
        val marks = ArrayDeque<Pair<Long, Int>>()
    }

    private val lock = Object()
    /** Noch nicht vollständig geschrieben bzw. geschrieben, aber noch nicht ausgespielt. */
    private val waiting = ArrayDeque<Piece>()
    private val finishing = ArrayDeque<Piece>()
    private var offset = 0

    private var track: AudioTrack? = null
    private var rate = 0
    private var written = 0L
    private var padding = 0
    /** Die letzten Sekunden des Geschriebenen; Index = Frame modulo Länge. */
    private var history = ShortArray(0)
    private val timestamp = AudioTimestamp()

    private var paused = false
    /** Wann angehalten wurde und welcher Frame da zu hören war. */
    private var pausedAt = 0L
    private var frameAtPause = 0.0
    /** Seit wann (ununterbrochen) gespielt wird. */
    private var playingSince = 0L
    /** Frames zwischen Abspielposition und dem, was wirklich zu hören ist (< 0 = unbekannt). */
    private var latency = -1.0
    private var oddTimestamps = 0
    private var running = false
    private var released = false

    /** Kündigt ein Stück an, dessen Audio noch kommt. */
    fun expect(id: String) = synchronized(lock) {
        waiting.addLast(Piece(id))
        if (!running && !released) {
            running = true
            thread(name = "hermi-speech") { run() }
        }
        lock.notifyAll()
    }

    /** Das angekündigte Stück entfällt. */
    fun drop(id: String) = synchronized(lock) { waiting.removeAll { it.id == id }; Unit }

    fun begin(id: String, rate: Int, encoding: Int, channels: Int) = synchronized(lock) {
        val piece = waiting.firstOrNull { it.id == id } ?: return
        piece.rate = rate
        piece.encoding = encoding
        piece.channels = maxOf(1, channels)
    }

    fun append(id: String, pcm: ByteArray) = synchronized(lock) {
        val piece = waiting.firstOrNull { it.id == id } ?: return
        val samples = toMono(pcm, piece.encoding, piece.channels)
        if (samples.isNotEmpty()) piece.chunks.addLast(samples)
        lock.notifyAll()
    }

    /** Ab [frame] (im Audio des Stücks) wird das Zeichen [char] gesprochen. */
    fun mark(id: String, frame: Long, char: Int) = synchronized(lock) {
        waiting.firstOrNull { it.id == id }?.marks?.addLast(frame to char)
        Unit
    }

    /** Für das Stück kommt kein Audio mehr. */
    fun end(id: String) = synchronized(lock) {
        waiting.firstOrNull { it.id == id }?.complete = true
        lock.notifyAll()
    }

    /** Hält sofort an; [resume] setzt an derselben Stelle fort. */
    fun pause() = synchronized(lock) {
        if (!paused) track?.let { pausedAt = System.nanoTime(); frameAtPause = frameAt(it, pausedAt) }
        paused = true
        track?.pause()
        Unit
    }

    fun resume() = synchronized(lock) {
        if (!paused) return
        paused = false
        playingSince = System.nanoTime()
        track?.play()
        lock.notifyAll()
    }

    /** Verwirft alles, auch das schon Geschriebene. */
    fun stop() = synchronized(lock) {
        waiting.clear()
        finishing.clear()
        paused = false
        closeTrack()
        lock.notifyAll()
    }

    fun release() = synchronized(lock) {
        released = true
        stop()
    }

    /** Art des Ausgabegeräts (AudioDeviceInfo.TYPE_…), 0 = unbekannt. */
    val outputType: Int
        get() = synchronized(lock) { track?.routedDevice?.type ?: 0 }

    /**
     * Schreibt nach [out] (16 kHz), was ab [nanos] (System.nanoTime) zu hören ist bzw. war.
     * false, wenn gerade nichts spielt.
     */
    fun read(nanos: Long, out: FloatArray): Boolean = synchronized(lock) {
        val first = position(nanos)
        if (first.isNaN()) return false
        copy(first, out)
        true
    }

    /** Welcher Frame zum Zeitpunkt [nanos] zu hören ist; NaN, wenn gerade nichts spielt. */
    private fun position(nanos: Long): Double {
        val track = track ?: return Double.NaN
        if (!paused) return frameAt(track, nanos)
        if (nanos > pausedAt + FADE_NANOS) return Double.NaN
        return frameAtPause + (nanos - pausedAt) * rate / 1e9
    }

    private fun copy(first: Double, out: FloatArray) {
        val oldest = maxOf(0L, written - history.size)
        fun at(frame: Long) =
            if (frame in oldest until written) history[(frame % history.size).toInt()] / 32768f else 0f
        for (i in out.indices) {
            val exact = first + i * rate / 16_000.0
            val frame = floor(exact).toLong()
            val between = (exact - frame).toFloat()
            out[i] = at(frame) * (1 - between) + at(frame + 1) * between
        }
    }

    /**
     * Wie [read], aber lückenlos: Jeder Aufruf setzt genau dort fort, wo der vorige endete.
     * Die gemessenen Zeiten schwanken sonst, und schon Bruchteile einer Millisekunde
     * machen es unmöglich, das Echo herauszurechnen.
     */
    inner class Follower {
        private var next = Double.NaN
        private var drift = 0.0
        /** Beim letzten [read] musste der Zeitbezug berichtigt werden. */
        var jumped = false
            private set

        fun read(nanos: Long, out: FloatArray): Boolean = synchronized(lock) {
            jumped = false
            val measured = position(nanos)
            if (measured.isNaN()) {
                next = Double.NaN
                return false
            }
            val off = measured - next
            if (next.isNaN() || abs(off) > rate * MAX_OFF_S) {
                next = measured
                drift = 0.0
                jumped = true
            } else {
                drift += (off - drift) * 0.05
                if (abs(drift) > rate * MAX_DRIFT_S) {
                    next += drift
                    drift = 0.0
                    jumped = true
                }
            }
            copy(next, out)
            next += out.size * rate / 16_000.0
            true
        }
    }

    /** Welcher Frame zum Zeitpunkt [nanos] zu hören ist. */
    private fun frameAt(track: AudioTrack, nanos: Long): Double {
        val now = System.nanoTime()
        val played = playedFrames(track)
        // Nach dem Fortsetzen liefert Android eine Weile noch den Zeitstempel von vor der Pause;
        // hochgerechnet läge er um deren ganze Dauer daneben.
        if (track.getTimestamp(timestamp) && timestamp.nanoTime > playingSince + SETTLE_NANOS) {
            val measured = played - (timestamp.framePosition + (now - timestamp.nanoTime) * rate / 1e9)
            val plausible = measured in 0.0..rate * MAX_LATENCY_S &&
                (latency < 0 || abs(measured - latency) < rate * JITTER_S)
            if (plausible) {
                latency = if (latency < 0) measured else latency + (measured - latency) * 0.05
                oddTimestamps = 0
                // Genauer als die Abspielposition, die nur in Schritten vorrückt.
                return timestamp.framePosition + (nanos - timestamp.nanoTime) * rate / 1e9
            } else if (++oddTimestamps > 30) { // dauerhaft anders, z. B. anderes Ausgabegerät
                latency = -1.0
                oddTimestamps = 0
            }
        }
        val behind = if (latency < 0) rate * USUAL_LATENCY_S else latency
        return played - behind + (nanos - now) * rate / 1e9
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val audible = ArrayList<String>()
        val marked = ArrayList<Pair<String, Int>>()
        val ended = ArrayList<String>()
        while (true) {
            synchronized(lock) {
                if (waiting.isEmpty() && finishing.isEmpty()) {
                    // Zwischen zwei Sätzen einer Antwort offen lassen, danach aufräumen.
                    lock.wait(IDLE_MS)
                    if (waiting.isEmpty() && finishing.isEmpty()) {
                        closeTrack()
                        running = false
                        return
                    }
                }
                try {
                    if (!paused) write()
                } catch (e: Exception) {
                    // Nicht hängen bleiben: Das Stück gilt als gesprochen.
                    Log.w(TAG, "Wiedergabe fehlgeschlagen", e)
                    waiting.removeFirstOrNull()?.let { ended += it.id }
                    offset = 0
                    closeTrack()
                    finishing.forEach { ended += it.id }
                    finishing.clear()
                }
                collect(audible, marked, ended)
            }
            // Ohne Sperre: Die Empfänger dürfen ihrerseits stop() aufrufen.
            audible.forEach(onAudible)
            marked.forEach { (id, char) -> onMark(id, char) }
            ended.forEach(onEnded)
            audible.clear()
            marked.clear()
            ended.clear()
            synchronized(lock) { if (waiting.isNotEmpty() || finishing.isNotEmpty()) lock.wait(POLL_MS) }
        }
    }

    /** Füllt den Puffer, ohne zu blockieren. */
    private fun write() {
        while (true) {
            val piece = waiting.firstOrNull()
            val chunk = piece?.chunks?.firstOrNull()
            if (piece != null && chunk == null && piece.complete) {
                piece.endFrame = written
                if (piece.firstFrame < 0) piece.firstFrame = written
                finishing.addLast(waiting.removeFirst())
                padding = track?.bufferSizeInFrames ?: 0
                continue
            }
            if (piece == null || chunk == null) {
                // Ein fast leerer Puffer spielt sonst nicht an bzw. nicht zu Ende.
                if (finishing.isNotEmpty() && padding > 0) {
                    val count = put(ShortArray(minOf(padding, PAD_FRAMES)), 0)
                    padding -= count
                    if (count > 0) continue
                }
                return
            }
            if (track == null || rate != piece.rate) {
                if (finishing.isNotEmpty()) return // erst ausspielen
                closeTrack()
                openTrack(piece.rate)
            }
            if (piece.firstFrame < 0) piece.firstFrame = written
            val count = put(chunk, offset)
            if (count == 0) return
            offset += count
            if (offset == chunk.size) {
                piece.chunks.removeFirst()
                offset = 0
            }
        }
    }

    private fun put(samples: ShortArray, from: Int): Int {
        val track = track ?: return 0
        val count = track.write(samples, from, samples.size - from, AudioTrack.WRITE_NON_BLOCKING)
        check(count >= 0) { "AudioTrack: $count" }
        for (i in 0 until count) history[((written + i) % history.size).toInt()] = samples[from + i]
        written += count
        return count
    }

    private fun collect(
        audible: MutableList<String>,
        marked: MutableList<Pair<String, Int>>,
        ended: MutableList<String>
    ) {
        val played = track?.let(::playedFrames) ?: 0L
        for (piece in finishing + listOfNotNull(waiting.firstOrNull())) {
            if (!piece.audible && piece.firstFrame in 0 until played) {
                piece.audible = true
                audible += piece.id
            }
            if (piece.firstFrame >= 0) {
                while (piece.marks.isNotEmpty() && piece.firstFrame + piece.marks.first().first <= played) {
                    marked += piece.id to piece.marks.removeFirst().second
                }
            }
        }
        while (finishing.isNotEmpty() && (track == null || finishing.first().endFrame <= played)) {
            ended += finishing.removeFirst().id
        }
    }

    private fun playedFrames(track: AudioTrack) = track.playbackHeadPosition.toLong() and 0xffffffffL

    private fun openTrack(rate: Int) {
        val smallest = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(smallest, rate / 5 * 2)) // mindestens 0,2 s
            .build()
            .also { it.play() }
        this.rate = rate
        playingSince = System.nanoTime()
        latency = -1.0
        written = 0
        padding = 0
        history = ShortArray(rate * 4)
    }

    private fun closeTrack() {
        offset = 0
        val old = track ?: return
        track = null
        try {
            old.pause()
            old.flush()
        } catch (_: IllegalStateException) {
        }
        old.release()
    }

    internal companion object {
        private const val TAG = "HermiVoice"
        private const val POLL_MS = 10L
        private const val IDLE_MS = 2_000L
        private const val PAD_FRAMES = 1_024
        private const val USUAL_LATENCY_S = 0.06
        private const val MAX_LATENCY_S = 0.6
        /** Die Abspielposition rückt in Schritten vor; so viel darf die Messung schwanken. */
        private const val JITTER_S = 0.05
        /** Ab diesem Fehler springt [Follower] sofort bzw. sobald er anhält. */
        private const val MAX_OFF_S = 0.03
        private const val MAX_DRIFT_S = 0.006
        private const val SETTLE_NANOS = 100_000_000L
        /** So lange klingt nach dem Anhalten noch, was schon unterwegs war. */
        private const val FADE_NANOS = 150_000_000L

        fun toMono(pcm: ByteArray, encoding: Int, channels: Int): ShortArray {
            val bytes = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            val values = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> IntArray(pcm.size) { ((pcm[it].toInt() and 255) - 128) shl 8 }
                AudioFormat.ENCODING_PCM_FLOAT ->
                    IntArray(pcm.size / 4) { (bytes.getFloat(it * 4).coerceIn(-1f, 1f) * 32767).toInt() }
                else -> IntArray(pcm.size / 2) { bytes.getShort(it * 2).toInt() }
            }
            return ShortArray(values.size / channels) { frame ->
                var sum = 0
                for (c in 0 until channels) sum += values[frame * channels + c]
                (sum / channels).toShort()
            }
        }
    }
}

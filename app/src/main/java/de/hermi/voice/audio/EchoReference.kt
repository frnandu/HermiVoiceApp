package de.hermi.voice.audio

/**
 * Was die Sprachausgabe gerade abspielt, auf der Zeitachse des Geräts (16 kHz, Position =
 * Millisekunden seit dem Start × 16). Damit lässt sich die eigene Stimme aus dem
 * Mikrofonsignal herausrechnen. Thread-sicher.
 */
class EchoReference {

    private class Piece(val id: String, val rate: Int) {
        var start = -1L
        var end = Long.MAX_VALUE
        var samples = FloatArray(RATE)
        var size = 0
        // Zustand der Abtastratenwandlung über Blockgrenzen hinweg.
        var position = 0.0
        var previous = 0f
    }

    private val pieces = ArrayDeque<Piece>()

    /** Beginn des zuletzt gestarteten Stücks (-1 = noch keines). */
    @get:Synchronized
    var newestStart = -1L
        private set

    /** Die Engine beginnt, das Stück [id] zu erzeugen. */
    @Synchronized
    fun begin(id: String, rate: Int) {
        if (rate <= 0) return
        pieces.addLast(Piece(id, rate))
        while (pieces.size > MAX_PIECES) pieces.removeFirst()
    }

    /** Erzeugtes Audio (PCM 16 Bit, mono) des Stücks [id]. */
    @Synchronized
    fun append(id: String, pcm: ByteArray) {
        val piece = pieces.lastOrNull { it.id == id } ?: return
        val step = piece.rate.toDouble() / RATE
        for (i in 0 until pcm.size / 2) {
            val value = ((pcm[2 * i].toInt() and 255) or (pcm[2 * i + 1].toInt() shl 8)) / 32768f
            // Lineare Interpolation genügt: Verglichen wird vor allem der Sprachbereich.
            while (piece.position <= 1.0) {
                if (piece.size == piece.samples.size) piece.samples = piece.samples.copyOf(piece.size * 2)
                piece.samples[piece.size++] =
                    piece.previous + (value - piece.previous) * piece.position.toFloat()
                piece.position += step
            }
            piece.position -= 1.0
            piece.previous = value
        }
    }

    /** Die Wiedergabe des Stücks [id] beginnt bei [at]. */
    @Synchronized
    fun started(id: String, at: Long) {
        pieces.lastOrNull { it.id == id }?.start = at
        newestStart = at
    }

    /** Die Wiedergabe wurde bei [at] abgebrochen; später eintreffendes Audio zählt nicht. */
    @Synchronized
    fun stopped(at: Long) {
        pieces.removeAll { it.start < 0 }
        for (piece in pieces) piece.end = minOf(piece.end, at)
    }

    /** Füllt [out] mit dem Ausgegebenen ab Position [from]; Stille, wo nichts lief. */
    @Synchronized
    fun read(from: Long, out: FloatArray) {
        out.fill(0f)
        for (piece in pieces) {
            if (piece.start < 0) continue
            val first = maxOf(from, piece.start)
            val last = minOf(from + out.size, piece.start + piece.size, piece.end)
            for (t in first until last) out[(t - from).toInt()] = piece.samples[(t - piece.start).toInt()]
        }
    }

    companion object {
        const val RATE = 16_000
        private const val MAX_PIECES = 8
    }
}

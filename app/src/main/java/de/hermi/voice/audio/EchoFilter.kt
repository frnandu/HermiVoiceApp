package de.hermi.voice.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Dämpft in einer kurzen Aufnahme, was aus dem eigenen Lautsprecher stammt. Sonst liest der
 * Erkenner die Vorlesestimme mit und überhört ein kurzes „Stop“ darin.
 *
 * Verglichen werden nur Lautstärken je Frequenz, nicht die Wellenform: Das verträgt den
 * ungenauen Zeitbezug zwischen Wiedergabe und Mikrofon und die Verzerrung kleiner
 * Lautsprecher, an denen eine echte Echokompensation scheitert.
 */
object EchoFilter {

    private const val SIZE = BandEnergy.WINDOW
    private const val HOP = 128 // 8 ms
    private const val BINS = SIZE / 2 + 1
    /** Je so viele benachbarte Frequenzen teilen sich einen gelernten Wert. */
    private const val GROUP = 4
    /** Das Echo trifft bis zu so viele Schritte früher bzw. später ein als erwartet. */
    private const val EARLIER = 4
    private const val LATER = 14
    /** Ab so vielen Schritten klingt es nach. */
    private const val TAIL = 6
    private const val USUAL = 0.8f
    private const val STRENGTH = 4f
    private const val LEAST = 0.0025f

    private val window = FloatArray(SIZE) { sqrt(0.5 - 0.5 * cos(2 * PI * it / SIZE)).toFloat() }

    /**
     * [mic] und [played] (16 kHz) sind gleich lang und gehören zeitlich zusammen. Liefert die
     * letzten [keep] Samples gefiltert; aus allem davor lernt der Filter, wie laut der
     * Lautsprecher am Mikrofon ankommt.
     */
    fun clean(mic: FloatArray, played: FloatArray, keep: Int): FloatArray {
        require(mic.size == played.size && keep <= mic.size)
        val steps = (mic.size + SIZE) / HOP
        val real = Array(steps) { FloatArray(SIZE) }
        val imaginary = Array(steps) { FloatArray(SIZE) }
        val heard = Array(steps) { FloatArray(BINS) }
        val sent = Array(steps) { FloatArray(BINS) }
        val re = FloatArray(SIZE)
        val im = FloatArray(SIZE)
        for (t in 0 until steps) {
            load(mic, t, real[t])
            BandEnergy.fft(real[t], imaginary[t])
            for (k in 0 until BINS) heard[t][k] = real[t][k] * real[t][k] + imaginary[t][k] * imaginary[t][k]
            load(played, t, re)
            im.fill(0f)
            BandEnergy.fft(re, im)
            for (k in 0 until BINS) sent[t][k] = re[k] * re[k] + im[k] * im[k]
        }
        val echo = arriving(sent)
        val learnFrom = (mic.size - keep) / HOP
        val gain = learn(heard, echo, learnFrom)

        val out = FloatArray(mic.size + 2 * SIZE)
        for (t in 0 until steps) {
            for (k in 0 until BINS) {
                val rest = 1 - STRENGTH * gain[k / GROUP] * echo[t][k] / (heard[t][k] + 1e-9f)
                val factor = sqrt(rest.coerceIn(LEAST, 1f))
                real[t][k] *= factor
                imaginary[t][k] *= factor
                if (k in 1 until SIZE / 2) {
                    real[t][SIZE - k] = real[t][k]
                    imaginary[t][SIZE - k] = -imaginary[t][k]
                }
            }
            BandEnergy.fft(imaginary[t], real[t]) // zurück
            // Die quadrierten Fenster summieren sich bei dieser Schrittweite zu 2.
            for (i in 0 until SIZE) out[t * HOP + i] += real[t][i] * window[i] / (2 * SIZE)
        }
        return FloatArray(keep) { out[mic.size - keep + it + SIZE] }
    }

    /** Schritt [t] beginnt [SIZE] Samples vor `t * HOP`, damit der Anfang voll abgedeckt ist. */
    private fun load(from: FloatArray, t: Int, into: FloatArray) {
        for (i in 0 until SIZE) into[i] = (from.getOrNull(t * HOP + i - SIZE) ?: 0f) * window[i]
    }

    private fun arriving(sent: Array<FloatArray>): Array<FloatArray> {
        val wide = Array(sent.size) { t ->
            val s = sent[t]
            FloatArray(BINS) { k ->
                max(s[k], 0.5f * max(if (k > 0) s[k - 1] else 0f, if (k < BINS - 1) s[k + 1] else 0f))
            }
        }
        return Array(sent.size) { t ->
            val most = FloatArray(BINS)
            var fade = 1f
            for (ago in -EARLIER until LATER) {
                if (ago >= TAIL) fade *= 0.6f
                val s = wide.getOrNull(t - ago) ?: continue
                for (k in 0 until BINS) if (s[k] * fade > most[k]) most[k] = s[k] * fade
            }
            most
        }
    }

    private fun learn(heard: Array<FloatArray>, echo: Array<FloatArray>, until: Int): FloatArray =
        FloatArray(BINS / GROUP + 1) { group ->
            val bins = group * GROUP until minOf(BINS, (group + 1) * GROUP)
            var loudest = 0f
            for (t in 0 until until) for (k in bins) loudest = max(loudest, echo[t][k])
            val ratios = ArrayList<Float>()
            for (t in 0 until until) for (k in bins) {
                if (echo[t][k] > 0.02f * loudest) ratios += heard[t][k] / echo[t][k]
            }
            ratios.sort()
            if (ratios.size < 50) 0f else ratios[(ratios.size * USUAL).toInt()]
        }
}

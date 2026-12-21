package de.hermi.voice.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Energie je Frequenzband eines Fensters von [WINDOW] Samples (16 kHz); die Summe
 *  entspricht etwa dem mittleren Quadrat des Signals. */
object BandEnergy {

    const val WINDOW = 512
    private val EDGES_HZ = intArrayOf(200, 400, 600, 900, 1_300, 1_900, 2_700, 3_800, 5_500)
    val BANDS = EDGES_HZ.size - 1

    private val edges = IntArray(EDGES_HZ.size) { EDGES_HZ[it] * WINDOW / 16_000 }
    private val hann = FloatArray(WINDOW) { (0.5 - 0.5 * cos(2 * PI * it / WINDOW)).toFloat() }
    private val cosines = FloatArray(WINDOW / 2) { cos(2 * PI * it / WINDOW).toFloat() }
    private val sines = FloatArray(WINDOW / 2) { -sin(2 * PI * it / WINDOW).toFloat() }
    private val scale = 2f / (WINDOW * hann.sumOf { (it * it).toDouble() }.toFloat())

    fun of(samples: FloatArray): FloatArray {
        val re = FloatArray(WINDOW) { samples[it] * hann[it] }
        val im = FloatArray(WINDOW)
        fft(re, im)
        return FloatArray(BANDS) { band ->
            var sum = 0f
            for (k in edges[band] until edges[band + 1]) sum += re[k] * re[k] + im[k] * im[k]
            sum * scale
        }
    }

    /** Fouriertransformation an Ort und Stelle; mit vertauschten Teilen die Umkehrung (mal [WINDOW]). */
    internal fun fft(re: FloatArray, im: FloatArray) {
        var j = 0
        for (i in 1 until WINDOW) {
            var bit = WINDOW shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val r = re[i]; re[i] = re[j]; re[j] = r
                val m = im[i]; im[i] = im[j]; im[j] = m
            }
        }
        var size = 2
        while (size <= WINDOW) {
            val half = size / 2
            for (start in 0 until WINDOW step size) for (k in 0 until half) {
                val c = cosines[k * WINDOW / size]
                val s = sines[k * WINDOW / size]
                val a = start + k
                val b = a + half
                val x = re[b] * c - im[b] * s
                val y = re[b] * s + im[b] * c
                re[b] = re[a] - x; im[b] = im[a] - y
                re[a] += x; im[a] += y
            }
            size *= 2
        }
    }
}

package de.hermi.voice.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rechnet die eigene Sprachausgabe ([played]) aus dem Mikrofonsignal heraus.
 *
 * Die Echounterdrückung von Android ist für Telefonate gebaut und kann, solange der
 * Lautsprecher spielt, das ganze Mikrofon stummschalten, auch den Nutzer (so beim Pixel 9).
 * Hier wird nur entfernt, was wirklich aus dem Lautsprecher kam: erst die Verzögerung per
 * Kreuzkorrelation suchen, dann den Weg vom Lautsprecher zum Mikrofon mit einem adaptiven
 * Filter (NLMS) nachbilden. Nicht thread-sicher.
 */
class EchoCanceller(private val played: EchoReference) {

    /** Das geschätzte Echo im zuletzt verarbeiteten Block. */
    var echo = FloatArray(0)
        private set
    /** true, solange das Echo nachweislich großteils entfernt wird. */
    val ready: Boolean
        get() = converged && !adapting
    /** true nach Beginn eines Stücks oder einem Sprung, bis das Echo wieder verschwindet.
     *  Ohne je gefundenes Echo (Kopfhörer) gibt es nichts anzupassen. */
    val settling: Boolean
        get() = adapting && delay != null
    /** Gefundene Verzögerung in Samples (null = noch unbekannt). */
    var delay: Int? = null
        private set

    // Zwei Filter: Das lernende darf sich irren (etwa wenn der Nutzer spricht), das
    // benutzte übernimmt nur nachweislich bessere Stände.
    private val learning = FloatArray(TAPS)
    private val used = FloatArray(TAPS)
    private var better = 0
    private var adapting = false
    private var converged = false
    private var lastMic = 0f
    private var lastOut = 0f

    private val recent = FloatArray(ALIGN)
    private var blocks = 0
    private var lost = 0
    private var aligned = false
    private var settleEnd = 0L
    private var clean = 0
    private var pieceStart = -1L

    /** [mic] beginnt bei Position [at]; liefert das Signal ohne Echo. */
    fun process(mic: FloatArray, at: Long): FloatArray {
        align(mic, at)
        echo = FloatArray(mic.size)
        val shift = delay ?: return mic.copyOf()

        // x[0] dient nur der Vorbetonung; gelernt wird auf vorbetontem Signal, weil der
        // Filter sonst an den leisen Höhen der Sprache sehr lange lernt.
        val x = FloatArray(mic.size + TAPS + 1)
        played.read(at - shift + LEAD - TAPS - 1, x)
        val sharp = FloatArray(mic.size + TAPS) { x[it + 1] - EMPHASIS * x[it] }
        val out = FloatArray(mic.size)
        var power = 0f
        for (k in 0 until TAPS) power += sharp[k] * sharp[k]
        var micEnergy = 0f
        var usedError = 0f
        var learningError = 0f
        var rawIn = 0f
        var rawOut = 0f
        for (i in mic.indices) {
            power = maxOf(0f, power + sharp[i + TAPS] * sharp[i + TAPS] - sharp[i] * sharp[i])
            var a = 0f
            var b = 0f
            for (k in 0 until TAPS) {
                a += used[k] * x[i + 2 + k]
                b += learning[k] * sharp[i + 1 + k]
            }
            echo[i] = a
            out[i] = mic[i] - a
            val m = mic[i] - EMPHASIS * lastMic
            val u = out[i] - EMPHASIS * lastOut
            lastMic = mic[i]
            lastOut = out[i]
            val e = m - b
            val gain = STEP * e / (power + REGULARIZATION)
            for (k in 0 until TAPS) learning[k] += gain * sharp[i + 1 + k]
            micEnergy += m * m
            usedError += u * u
            learningError += e * e
            rawIn += mic[i] * mic[i]
            rawOut += out[i] * out[i]
        }
        if (power > QUIET) judge(micEnergy, usedError, learningError)
        if (rawIn > AUDIBLE * mic.size) clean = if (rawOut < PROVEN * rawIn) clean + 1 else 0
        if (clean >= 2) {
            converged = true
            adapting = false
        } else if (at > settleEnd) {
            adapting = false
        }
        // Passt der Filter gerade nicht, wäre das Ergebnis schlechter als das Original.
        return if (rawOut > rawIn) mic.copyOf() else out
    }

    private fun judge(mic: Float, usedError: Float, learningError: Float) {
        if (learningError < 0.9f * usedError && learningError < 0.7f * mic) {
            if (++better >= 2) {
                learning.copyInto(used)
                better = 0
            }
        } else {
            better = 0
            // Verlernt (Nutzer spricht, lautes Geräusch): vom guten Stand aus weiter.
            if (learningError > 1.3f * usedError) used.copyInto(learning)
        }
    }

    /**
     * Hält die Verzögerung aktuell: Jedes Stück beginnt mit einer etwas anderen, und sie
     * springt, wenn die Ausgabe stockt. Der gelernte Filter bleibt dabei gültig.
     */
    private fun align(mic: FloatArray, at: Long) {
        recent.copyInto(recent, 0, mic.size)
        mic.copyInto(recent, recent.size - mic.size)
        blocks++
        val now = at + mic.size
        played.newestStart.let {
            if (it != pieceStart) {
                pieceStart = it
                unsettle(it + (delay ?: 0))
            }
        }
        // Nur Ton nach Beginn des Stücks: Der davor hat noch die alte Verzögerung.
        val heard = (now - pieceStart - (delay ?: 0)).coerceAtMost(ALIGN.toLong()).toInt()
        if (heard < MIN_HEARD || (aligned && blocks % 4 != 0)) return

        val window = recent.copyOfRange(ALIGN - heard, ALIGN)
        val from = now - heard - MAX_DELAY
        val reference = FloatArray(heard + MAX_DELAY - MIN_DELAY)
        played.read(from, reference)
        if (reference.sumOf { (it * it).toDouble() } / reference.size < AUDIBLE) return

        val peak = correlate(window, reference) ?: return
        val current = delay
        if (current == null || !converged) {
            if (current == null || abs(peak - current) > TOLERANCE) {
                delay = peak
                learning.fill(0f)
                used.fill(0f)
                unsettle(now)
                relearn(window, now, peak)
            }
            return
        }
        // Der Filter hat seinen Schwerpunkt nicht unbedingt dort, wo die Suche ihn sieht.
        val found = peak - skew()
        val kept = leftover(used, window, now, current)
        lost = if (kept > 0.6f * leftover(used, window, now, null)) lost + 1 else 0
        if (abs(found - current) <= TOLERANCE && lost < MAX_LOST) {
            if (!aligned) relearn(window, now, current)
            return
        }
        // Besser als bisher, oder bisher schon länger wirkungslos.
        if (leftover(used, window, now, found) < 0.7f * kept || lost >= MAX_LOST) {
            // Schon wenige Samples Versatz kosten viel Wirkung: den besten Nachbarn nehmen.
            val best = (found - REFINE..found + REFINE).minBy { leftover(used, window, now, it) }
            delay = best
            lost = 0
            unsettle(now)
            relearn(window, now, best)
        }
    }

    private fun unsettle(at: Long) {
        adapting = true
        aligned = false
        clean = 0
        settleEnd = at + SETTLE
    }

    /** Lernt sofort aus dem schon Gehörten, statt auf neuen Ton zu warten. */
    private fun relearn(window: FloatArray, now: Long, shift: Int) {
        aligned = true
        used.copyInto(learning)
        val x = FloatArray(window.size + TAPS + 1)
        played.read(now - window.size - shift + LEAD - TAPS - 1, x)
        val sharp = FloatArray(window.size + TAPS) { x[it + 1] - EMPHASIS * x[it] }
        repeat(2) {
            var power = 0f
            for (k in 0 until TAPS) power += sharp[k] * sharp[k]
            for (i in window.indices) {
                power = maxOf(0f, power + sharp[i + TAPS] * sharp[i + TAPS] - sharp[i] * sharp[i])
                var b = 0f
                for (k in 0 until TAPS) b += learning[k] * sharp[i + 1 + k]
                val e = window[i] - EMPHASIS * (if (i > 0) window[i - 1] else 0f) - b
                val gain = STEP * e / (power + REGULARIZATION)
                for (k in 0 until TAPS) learning[k] += gain * sharp[i + 1 + k]
            }
        }
        if (leftover(learning, window, now, shift) < 0.9f * leftover(used, window, now, shift)) {
            learning.copyInto(used)
        } else {
            used.copyInto(learning)
        }
    }

    /** Versatz des stärksten Filterwerts gegenüber der erwarteten Stelle. */
    private fun skew(): Int {
        var best = 0
        for (k in 1 until TAPS) if (abs(used[k]) > abs(used[best])) best = k
        return TAPS - 1 - best - LEAD
    }

    /** Energie am Ende von [mic], die [filter] bei Verzögerung [shift] übrig lässt
     *  (null = ohne Filter). */
    private fun leftover(filter: FloatArray, mic: FloatArray, now: Long, shift: Int?): Float {
        val n = minOf(mic.size, CHECK)
        val x = FloatArray(n + TAPS)
        if (shift != null) played.read(now - n - shift + LEAD - TAPS, x)
        var sum = 0f
        for (i in 0 until n) {
            var a = 0f
            for (k in 0 until TAPS) a += filter[k] * x[i + 1 + k]
            val e = mic[mic.size - n + i] - a
            sum += e * e
        }
        return sum
    }

    /** Verzögerung von [mic] gegenüber [played] (GCC-PHAT) oder null, wenn unklar. */
    private fun correlate(mic: FloatArray, played: FloatArray): Int? {
        val ar = FloatArray(FFT); val ai = FloatArray(FFT)
        val br = FloatArray(FFT); val bi = FloatArray(FFT)
        mic.copyInto(ar)
        played.copyInto(br)
        fft(ar, ai, false)
        fft(br, bi, false)
        for (k in 0 until FFT) {
            // played * conj(mic), auf gleichen Betrag gebracht, nur Sprachbereich.
            val bin = minOf(k, FFT - k)
            val re = br[k] * ar[k] + bi[k] * ai[k]
            val im = bi[k] * ar[k] - br[k] * ai[k]
            val magnitude = sqrt(re * re + im * im)
            val weight = if (bin in LOW_BIN..HIGH_BIN && magnitude > 1e-12f) 1f / magnitude else 0f
            ar[k] = re * weight
            ai[k] = im * weight
        }
        fft(ar, ai, true)
        var best = 0
        var sum = 0.0
        val range = MAX_DELAY - MIN_DELAY
        for (offset in 0 until range) {
            val v = abs(ar[offset])
            sum += (v * v).toDouble()
            if (v > abs(ar[best])) best = offset
        }
        val noise = sqrt(sum / range).toFloat()
        if (abs(ar[best]) < CONFIDENT * noise) return null
        return MAX_DELAY - best
    }

    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                val r = re[i]; re[i] = re[j]; re[j] = r
                val m = im[i]; im[i] = im[j]; im[j] = m
            }
        }
        var len = 2
        while (len <= n) {
            val half = len / 2
            val stride = FFT / len
            for (start in 0 until n step len) for (k in 0 until half) {
                val c = COS[k * stride]
                val s = if (inverse) -SIN[k * stride] else SIN[k * stride]
                val p = start + k
                val q = p + half
                val r = re[q] * c - im[q] * s
                val m = re[q] * s + im[q] * c
                re[q] = re[p] - r; im[q] = im[p] - m
                re[p] += r; im[p] += m
            }
            len *= 2
        }
    }

    private companion object {
        /** 64 ms Nachhall: Lautsprecher und Mikrofon sitzen im selben Gehäuse. */
        const val TAPS = 1024
        /** So viele Samples darf das Echo früher kommen als gemessen. */
        const val LEAD = 96
        const val STEP = 0.5f
        const val EMPHASIS = 0.9f
        const val REGULARIZATION = 0.01f
        const val QUIET = 0.005f
        const val ALIGN = 12_800 // 0,8 s
        const val MIN_HEARD = 4_800
        const val CHECK = 4_000
        /** Spätestens dann zählt wieder alles, auch wenn das Echo nicht verschwindet. */
        const val SETTLE = 24_000
        /** Ab diesem Rest (-10 dB) gilt das Echo als entfernt. */
        const val PROVEN = 0.1f
        const val AUDIBLE = 1e-5f
        const val MAX_DELAY = 12_000 // 750 ms
        const val MIN_DELAY = 0
        const val MAX_LOST = 3
        const val REFINE = 8
        const val TOLERANCE = 24
        const val CONFIDENT = 10f
        const val FFT = 32_768
        const val LOW_BIN = 300 * FFT / 16_000
        const val HIGH_BIN = 6_000 * FFT / 16_000
        val COS = FloatArray(FFT / 2) { cos(2 * PI * it / FFT).toFloat() }
        val SIN = FloatArray(FFT / 2) { -sin(2 * PI * it / FFT).toFloat() }
    }
}

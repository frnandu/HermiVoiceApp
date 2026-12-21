package de.hermi.voice.audio

import kotlin.math.log10
import kotlin.math.max

/**
 * Rechnet die eigene Vorlesestimme laufend aus dem Mikrofonsignal heraus, damit der Nutzer
 * nicht lauter sein muss als der Lautsprecher.
 *
 * Bildet den Weg vom Lautsprecher zum Mikrofon mit einem adaptiven Filter nach (Kalman-Filter
 * im Frequenzbereich, in Blöcke zerlegt). Je Frequenz merkt er sich, wie unsicher das Gelernte
 * noch ist: Anfangs lernt er schnell, und spricht der Nutzer dazwischen, verlernt er nichts.
 * Was übrig bleibt (Verzerrung, Nachhall), dämpft vor der Erkennung [EchoFilter].
 * Nicht thread-sicher.
 */
class EchoCanceller {

    private val filterRe = Array(PARTS) { FloatArray(BINS) }
    private val filterIm = Array(PARTS) { FloatArray(BINS) }
    private val unsure = Array(PARTS) { FloatArray(BINS) { 1f } }
    private val sentRe = Array(PARTS) { FloatArray(BINS) }
    private val sentIm = Array(PARTS) { FloatArray(BINS) }
    private var newest = 0
    private val previous = FloatArray(BLOCK)
    private val rest = FloatArray(BINS)
    private val re = FloatArray(SIZE)
    private val im = FloatArray(SIZE)
    private val errorRe = FloatArray(BINS)
    private val errorIm = FloatArray(BINS)
    private var energyIn = 0f
    private var energyOut = 0f

    /** Um wie viel dB das Mikrofonsignal zuletzt leiser wurde, solange vorgelesen wurde. */
    val removedDb: Float
        get() = if (energyOut <= 0f) 0f else 10 * log10(energyIn / energyOut)

    /** Der Zeitbezug kann sich etwas verschoben haben: schnell nachlernen, nichts vergessen. */
    fun readjust() = unsure.forEach { it.fill(1f) }

    /**
     * [mic]: das nächste Stück vom Mikrofon. [played]: was [LOOKAHEAD] Samples später zu hören
     * ist. Beide gleich lang, ein Vielfaches von [BLOCK]. Liefert das Stück ohne Echo.
     */
    fun process(mic: FloatArray, played: FloatArray): FloatArray {
        require(mic.size == played.size && mic.size % BLOCK == 0)
        val out = FloatArray(mic.size)
        for (from in mic.indices step BLOCK) block(mic, played, from, out)
        return out
    }

    private fun block(mic: FloatArray, played: FloatArray, from: Int, out: FloatArray) {
        previous.copyInto(re)
        played.copyInto(re, BLOCK, from, from + BLOCK)
        played.copyInto(previous, 0, from, from + BLOCK)
        im.fill(0f)
        BandEnergy.fft(re, im)
        newest = (newest + PARTS - 1) % PARTS
        re.copyInto(sentRe[newest], 0, 0, BINS)
        im.copyInto(sentIm[newest], 0, 0, BINS)

        // Das erwartete Echo.
        re.fill(0f)
        im.fill(0f)
        for (p in 0 until PARTS) {
            val xr = sentRe[(newest + p) % PARTS]
            val xi = sentIm[(newest + p) % PARTS]
            val wr = filterRe[p]
            val wi = filterIm[p]
            for (k in 0 until BINS) {
                re[k] += wr[k] * xr[k] - wi[k] * xi[k]
                im[k] += wr[k] * xi[k] + wi[k] * xr[k]
            }
        }
        toTime()
        var before = 0f
        var after = 0f
        var loudness = 0f
        for (i in 0 until BLOCK) {
            val heard = mic[from + i]
            val error = heard - re[BLOCK + i] / SIZE
            out[from + i] = error
            before += heard * heard
            after += error * error
            loudness += previous[i] * previous[i]
        }
        if (loudness > AUDIBLE * BLOCK) {
            energyIn += (before - energyIn) * MEASURE
            energyOut += (after - energyOut) * MEASURE
        }

        re.fill(0f, 0, BLOCK)
        out.copyInto(re, BLOCK, from, from + BLOCK)
        im.fill(0f)
        BandEnergy.fft(re, im)
        re.copyInto(errorRe, 0, 0, BINS)
        im.copyInto(errorIm, 0, 0, BINS)
        for (k in 0 until BINS) {
            val power = errorRe[k] * errorRe[k] + errorIm[k] * errorIm[k]
            rest[k] = max(0.8f * rest[k] + 0.2f * power, SMALLEST)
        }
        learn()
        // Falsch Gelerntes (Zeitsprung) darf das Signal nicht verschlechtern.
        if (after > before) mic.copyInto(out, from, from, from + BLOCK)
    }

    private fun learn() {
        val uncertain = FloatArray(BINS)
        for (p in 0 until PARTS) {
            val xr = sentRe[(newest + p) % PARTS]
            val xi = sentIm[(newest + p) % PARTS]
            for (k in 0 until BINS) uncertain[k] += unsure[p][k] * (xr[k] * xr[k] + xi[k] * xi[k])
        }
        for (p in 0 until PARTS) {
            val xr = sentRe[(newest + p) % PARTS]
            val xi = sentIm[(newest + p) % PARTS]
            val wr = filterRe[p]
            val wi = filterIm[p]
            val unsure = unsure[p]
            re.fill(0f)
            im.fill(0f)
            for (k in 0 until BINS) {
                val step = unsure[k] / (0.5f * uncertain[k] + rest[k])
                re[k] = step * (xr[k] * errorRe[k] + xi[k] * errorIm[k])
                im[k] = step * (xr[k] * errorIm[k] - xi[k] * errorRe[k])
                unsure[k] *= KEEP * (1 - 0.5f * step * (xr[k] * xr[k] + xi[k] * xi[k]))
            }
            // Nur die erste Hälfte gehört zu diesem Teil des Filters.
            toTime()
            for (i in 0 until BLOCK) re[i] /= SIZE
            re.fill(0f, BLOCK, SIZE)
            im.fill(0f)
            BandEnergy.fft(re, im)
            for (k in 0 until BINS) {
                wr[k] += re[k]
                wi[k] += im[k]
                unsure[k] += (1 - KEEP) * (wr[k] * wr[k] + wi[k] * wi[k] + 1e-6f)
            }
        }
    }

    /** Aus den ersten [BINS] Werten in [re]/[im] das Zeitsignal in [re], [SIZE]-fach zu groß. */
    private fun toTime() {
        for (k in 1 until SIZE / 2) {
            re[SIZE - k] = re[k]
            im[SIZE - k] = -im[k]
        }
        im[0] = 0f
        im[SIZE / 2] = 0f
        BandEnergy.fft(im, re)
    }

    companion object {
        /** So viele Samples früher als gemessen darf das Echo eintreffen (40 ms). */
        const val LOOKAHEAD = 640
        private const val SIZE = BandEnergy.WINDOW
        const val BLOCK = SIZE / 2
        private const val BINS = SIZE / 2 + 1
        /** 160 ms, einschließlich [LOOKAHEAD]. */
        private const val PARTS = 10
        private const val KEEP = 0.9995f
        private const val SMALLEST = 1e-6f
        private const val AUDIBLE = 1e-5f
        private const val MEASURE = 0.01f
    }
}

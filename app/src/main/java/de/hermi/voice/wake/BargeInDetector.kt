package de.hermi.voice.wake

import kotlin.math.sqrt

/**
 * Erkennt, dass jemand in das Vorlesen hineinspricht.
 *
 * Vom Echo der eigenen Stimme bleibt nach dem Herausrechnen immer ein Rest, der wie Sprache
 * klingt. Es zählt deshalb nur Sprache, die lauter ist als dieser Rest sein kann: Solange
 * das Echo berechnet wird, vergleicht [accept] Rest und Echo über rund 0,3 s, sonst (Stimme
 * unbekannt, Kopfhörer) die Lautstärke mit der der letzten Sekunden. Die Grenzwerte stammen
 * aus Simulationen mit echter Sprache über nachgebildetem Lautsprecherecho.
 * [speechProbability] bewertet je [WakeModel.WINDOW] Samples (0..1). Nicht thread-sicher.
 */
class BargeInDetector(private val speechProbability: (FloatArray) -> Float) {

    /** Was vom Echo zuletzt übrig blieb (Anteil) und wie viel dafür als Sprache zählt. */
    var ratio = 0f
        private set
    var limit = 0f
        private set

    // Energien je Fenster.
    private val energies = ArrayDeque<Float>()
    private val echoes = ArrayDeque<Float>()
    private val speech = ArrayDeque<Boolean>()
    private val ratios = ArrayDeque<Float>()
    private val levels = ArrayDeque<Float>()
    private val hits = ArrayDeque<Boolean>()
    private var loudestEcho = 0f
    private var run = 0
    private var sinceReady = 0

    /**
     * [samples]: Mikrofon ohne Echo, [echo]: das entfernte Echo, beide gleich lang und ein
     * Vielfaches von [WakeModel.WINDOW]. [ready]: Das Echo wird gerade gut entfernt;
     * [settling]: es passt gerade nicht, nichts zählt. true, sobald jemand hineinspricht.
     */
    fun accept(samples: FloatArray, echo: FloatArray, ready: Boolean, settling: Boolean): Boolean {
        for (start in samples.indices step WakeModel.WINDOW) {
            val end = start + WakeModel.WINDOW
            val isSpeech = speechProbability(samples.copyOfRange(start, end)) >= SPEECH
            val energy = energy(samples, start, end)
            val echoEnergy = energy(echo, start, end)
            loudestEcho = maxOf(loudestEcho * FADE, echoEnergy)
            val spoken = when {
                settling -> { reset(); false }
                ready -> { hits.clear(); aboveEcho(energy, echoEnergy, isSpeech) }
                else -> { reset(); aboveUsual(sqrt(energy), isSpeech) }
            }
            if (spoken) return true
        }
        return false
    }

    private fun aboveEcho(energy: Float, echo: Float, isSpeech: Boolean): Boolean {
        add(energies, energy, SPAN)
        add(echoes, echo, SPAN)
        add(speech, isSpeech, SPAN)
        if (energies.size < SPAN) return false
        ratio = sqrt(energies.sum() / (echoes.sum() + SPAN * SILENCE))
        // Ohne die letzten Fenster: Dort könnte schon der Nutzer sprechen.
        val before = ratios.take(maxOf(0, ratios.size - SPAN - 3))
        val usual = if (before.size < SPAN) USUAL_REST else before.sorted()[before.size / 2]
        add(ratios, ratio, HISTORY)
        limit = maxOf(if (++sinceReady < FRESH) MIN_RATIO_FRESH else MIN_RATIO, 2 * usual)
        val level = sqrt(energies.sum() / SPAN)
        val spoken = ratio > limit && level > maxOf(FLOOR, 0.05f * sqrt(loudestEcho)) &&
            speech.count { it } > SPAN * 6 / 10
        run = if (spoken) run + 1 else 0
        return run >= 3
    }

    private fun aboveUsual(level: Float, isSpeech: Boolean): Boolean {
        add(levels, level, HISTORY)
        val before = levels.take(maxOf(0, levels.size - RECENT))
        if (before.size < LEARNING) return false
        val threshold = maxOf(FLOOR_ALONE, 1.8f * before.max())
        ratio = level
        limit = threshold
        add(hits, isSpeech && level >= threshold, 16)
        return hits.count { it } >= 8
    }

    private fun reset() {
        energies.clear()
        echoes.clear()
        speech.clear()
        run = 0
        sinceReady = 0
    }

    private fun <T> add(queue: ArrayDeque<T>, value: T, size: Int) {
        queue.addLast(value)
        if (queue.size > size) queue.removeFirst()
    }

    private fun energy(a: FloatArray, from: Int, to: Int): Float {
        var sum = 0f
        for (i in from until to) sum += a[i] * a[i]
        return sum / (to - from)
    }

    // Zeiten in Fenstern zu 32 ms.
    private companion object {
        const val SPEECH = 0.5f
        const val SPAN = 10
        const val HISTORY = 125 // 4 s
        const val RECENT = 19 // 0,6 s
        const val LEARNING = 25 // 0,8 s
        const val MIN_RATIO = 0.35f
        /** In der ersten Sekunde nach einer Anpassung schwankt der Rest noch stark. */
        const val MIN_RATIO_FRESH = 0.8f
        const val FRESH = 31
        const val USUAL_REST = 0.1f
        const val SILENCE = 1e-6f
        /** Leiser spricht niemand mit dem Gerät; ohne bekanntes Echo vorsichtiger. */
        const val FLOOR = 0.003f
        const val FLOOR_ALONE = 0.004f
        const val FADE = 0.99f
    }
}

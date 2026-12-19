package de.hermi.voice.wake

import de.hermi.voice.audio.BandEnergy
import de.hermi.voice.audio.BandEnergy.BANDS
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Erkennt in zwei Schritten, dass jemand in das Vorlesen hineinspricht.
 *
 * Solange die Stimme läuft, ist sie am Mikrofon oft so laut wie der Nutzer. Verglichen wird
 * deshalb je Frequenzband mit dem, was gerade aus dem Lautsprecher kommt: Schon wenig nicht
 * erklärbare Sprache genügt für [Event.PAUSE]. In der Pause ist normale Sprache leicht zu
 * erkennen ([Event.INTERRUPT]); kommt nichts, geht es an derselben Stelle weiter
 * ([Event.RESUME]). Ein Irrtum kostet so nur eine kurze Pause. Die Grenzwerte stammen aus
 * Simulationen mit echter Sprache und den auf einem Pixel 9 gemessenen Pegeln.
 *
 * [speechProbability] bewertet je [WakeModel.WINDOW] Samples (0..1). Nicht thread-sicher.
 */
class BargeInDetector(
    private val profile: Profile,
    private val speechProbability: (FloatArray) -> Float
) {
    enum class Event { NONE, PAUSE, INTERRUPT, RESUME }

    /** Wie laut der Lautsprecher je Band am Mikrofon ankommt (dB); bleibt über mehrere
     *  Antworten erhalten, damit auch der Anfang der nächsten schon stimmt. */
    class Profile {
        internal val gain = FloatArray(BANDS)
        /** Die letzten Verhältnisse Mikrofon zu Lautsprecher (dB), nur bei kräftigem Ton. */
        internal val ratios = Array(BANDS) { ArrayDeque<Float>() }
        internal val peak = FloatArray(BANDS)
        internal var known = false
        internal var lag = 0
    }

    /** Zum Nachjustieren: Pegel am Mikrofon, erwartetes Echo, nicht erklärbarer Anteil. */
    var level = 0f
        private set
    var expected = 0f
        private set
    var unexplained = 0f
        private set
    val lagMs: Int
        get() = profile.lag * WakeModel.WINDOW / 16
    val isReady: Boolean
        get() = profile.known

    private val mics = ArrayDeque<FloatArray>()
    private val references = ArrayDeque<FloatArray>()
    private val hot = ArrayDeque<Boolean>()
    private val levels = ArrayDeque<Float>()
    private var windows = 0
    private var skip = 0
    private var paused = false
    private var pausedFor = 0
    /** Energie der letzten Fenster: nicht erklärbar und erwartet. */
    private val rests = ArrayDeque<Float>()
    private val echoes = ArrayDeque<Float>()
    /** Wie deutlich die Sprache vor der Pause das Echo übertraf. */
    private var clarity = 0f

    /**
     * [mic]: das nächste Fenster vom Mikrofon. [played]: was [LOOKAHEAD] Fenster später zu
     * hören ist (null = unbekannt). Beide [WakeModel.WINDOW] Samples lang.
     */
    fun accept(mic: FloatArray, played: FloatArray?): Event {
        val isSpeech = speechProbability(mic) >= SPEECH
        val heard = BandEnergy.of(mic)
        level = sqrt(heard.sum())
        add(levels, level, QUIET_SPAN)
        if (paused) return listen(isSpeech)

        add(mics, heard, HISTORY)
        add(references, if (played == null) FloatArray(BANDS) else BandEnergy.of(played), HISTORY)
        if (skip > 0) { skip--; return Event.NONE }
        if (references.size < MIN_HISTORY) return Event.NONE
        if (++windows % 16 == 0) findLag()

        val echo = FloatArray(BANDS) { arriving(it) }
        learn(heard, echo)
        if (!profile.known) return Event.NONE

        var explained = 0f
        var rest = 0f
        for (b in 0 until BANDS) {
            val limit = echo[b] * power(profile.gain[b])
            explained += limit
            rest += maxOf(0f, heard[b] - MARGIN * limit)
        }
        expected = sqrt(explained)
        unexplained = sqrt(rest)
        val isHot = isSpeech && unexplained > floor() && rest > SHARE * heard.sum()
        add(hot, isHot, SPAN)
        add(rests, rest, SPAN)
        add(echoes, explained, SPAN)
        if (hot.count { it } < HOT) return Event.NONE

        clarity = sqrt(rests.sum() / (echoes.sum() + AUDIBLE))
        hot.clear()
        paused = true
        pausedFor = 0
        return Event.PAUSE
    }

    private fun listen(isSpeech: Boolean): Event {
        pausedFor++
        // Erst muss verklingen, was noch unterwegs war; danach genügt ein Fenster Sprache.
        // Ein kurzes „Stop“ ist dann oft schon vorbei, zählt aber, wenn es deutlich war.
        if (pausedFor <= FADE) return Event.NONE
        if (clarity > CERTAIN || (isSpeech && level > floor())) return Event.INTERRUPT
        if (pausedFor < FADE + LISTEN) return Event.NONE
        paused = false
        mics.clear()
        references.clear()
        skip = AFTER_PAUSE
        return Event.RESUME
    }

    /** Leiser spricht niemand mit dem Gerät; in lauter Umgebung entsprechend mehr. */
    private fun floor() = maxOf(FLOOR, 2 * levels.sorted()[levels.size / 20])

    /** Energie aus dem Lautsprecher, die jetzt samt Nachhall ankommt. */
    private fun arriving(band: Int): Float {
        val newest = references.size - 1 - LOOKAHEAD - profile.lag + 1
        var most = 0f
        var fade = 1f
        for (i in 0 until 7) {
            if (i >= 3) fade *= 0.4f
            val reference = references.getOrNull(newest - i) ?: continue
            most = maxOf(most, reference[band] * fade)
        }
        return most
    }

    /**
     * Was der Lautsprecher üblicherweise beiträgt: je Band der Wert, unter dem die meisten
     * der letzten Fenster liegen. Einzelne Wörter des Nutzers verschieben ihn kaum; leiser
     * Ton zählt nicht, denn dort überwiegen Nachhall und Rauschen.
     */
    private fun learn(heard: FloatArray, echo: FloatArray) {
        for (b in 0 until BANDS) {
            profile.peak[b] = maxOf(profile.peak[b] * PEAK_FADE, echo[b])
            if (echo[b] > maxOf(AUDIBLE, STRONG * profile.peak[b])) {
                add(profile.ratios[b], decibels(heard[b] / echo[b]), MEMORY)
            }
        }
        if (windows % 8 != 0 && profile.known) return
        if (profile.ratios.maxOf { it.size } < FIRST) return
        val all = profile.ratios.flatMap { it }.sorted()
        for (b in 0 until BANDS) {
            val values = if (profile.ratios[b].size < FIRST / 2) all else profile.ratios[b].sorted()
            profile.gain[b] = values[(values.size * USUAL).toInt()]
        }
        profile.known = true
    }

    /** Zeitversatz zwischen Wiedergabe und Mikrofon aus dem Lautstärkeverlauf. */
    private fun findLag() {
        if (mics.size < HISTORY / 2) return
        val mic = FloatArray(mics.size) { decibels(mics[it].sum() + AUDIBLE) }
        val played = FloatArray(references.size) { decibels(references[it].sum() + AUDIBLE) }
        var best = profile.lag
        var bestMatch = 0.5f
        for (lag in -LOOKAHEAD..MAX_LAG) {
            val shift = LOOKAHEAD + lag
            val match = correlation(mic, played, shift) + if (lag == profile.lag) 0.05f else 0f
            if (match > bestMatch) { bestMatch = match; best = lag }
        }
        if (best == profile.lag) return
        val similar = abs(best - profile.lag) <= 1
        profile.lag = best
        // Ein Fenster Unterschied deckt [arriving] ab; sonst war das Gelernte falsch.
        if (similar) return
        profile.known = false
        profile.ratios.forEach { it.clear() }
        hot.clear()
    }

    private fun correlation(mic: FloatArray, played: FloatArray, shift: Int): Float {
        val n = mic.size - MAX_LAG - LOOKAHEAD
        var sx = 0f; var sy = 0f; var sxx = 0f; var syy = 0f; var sxy = 0f
        for (i in mic.size - n until mic.size) {
            val x = mic[i]
            val y = played[i - shift]
            sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y
        }
        val spread = (sxx - sx * sx / n) * (syy - sy * sy / n)
        return if (spread <= 0f) 0f else (sxy - sx * sy / n) / sqrt(spread)
    }

    private fun decibels(x: Float) = 10 * log10(maxOf(x, 1e-10f))
    private fun power(db: Float) = 10f.pow(db / 10)

    private fun <T> add(queue: ArrayDeque<T>, value: T, size: Int) {
        queue.addLast(value)
        if (queue.size > size) queue.removeFirst()
    }

    // Zeiten in Fenstern zu 32 ms.
    companion object {
        const val LOOKAHEAD = 2
        private const val MAX_LAG = 10
        private const val HISTORY = 100
        private const val MIN_HISTORY = 16
        private const val QUIET_SPAN = 100
        private const val FIRST = 25

        private const val SPEECH = 0.5f
        /** Erst ab diesem Vielfachen des erwarteten Echos gilt ein Band als nicht erklärt. */
        private const val MARGIN = 1.5f
        /** So viel der Energie muss unerklärt sein, in [HOT] der letzten [SPAN] Fenster. */
        private const val SHARE = 0.4f
        private const val SPAN = 5
        private const val HOT = 3
        /** In der Pause: verklingen lassen, dann höchstens so lange auf Sprache warten. */
        private const val FADE = 5
        private const val LISTEN = 14
        /** Ab diesem Vielfachen des erwarteten Echos war es sicher der Nutzer. */
        private const val CERTAIN = 2.5f
        /** Nach der Pause, bis Wiedergabe und Mikrofon wieder zusammenpassen. */
        private const val AFTER_PAUSE = 12
        private const val USUAL = 0.8f
        private const val MEMORY = 200
        private const val STRONG = 0.1f
        private const val PEAK_FADE = 0.998f
        private const val FLOOR = 0.004f
        private const val AUDIBLE = 1e-6f
    }
}

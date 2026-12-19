package de.hermi.voice.wake

import de.hermi.voice.audio.BandEnergy
import de.hermi.voice.audio.BandEnergy.BANDS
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
        internal val heard = Array(BANDS) { ArrayList<Float>() }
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
    private var hits = 0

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
        if (!profile.known) { learnFirst(heard, echo); return Event.NONE }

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
        if (!isHot) learn(heard, echo, STEP)
        if (hot.count { it } < HOT) return Event.NONE

        hot.clear()
        paused = true
        pausedFor = 0
        hits = 0
        return Event.PAUSE
    }

    private fun listen(isSpeech: Boolean): Event {
        pausedFor++
        // Erst muss verklingen, was noch unterwegs war.
        if (pausedFor <= FADE) return Event.NONE
        if (isSpeech && level > floor()) hits++
        if (hits >= CONFIRM) return Event.INTERRUPT
        if (pausedFor < FADE + LISTEN) return Event.NONE
        paused = false
        // Es war doch das Echo: Beim nächsten Mal erklärt sich dasselbe von selbst.
        for (i in maxOf(0, mics.size - SPAN) until mics.size) {
            learn(mics[i], FloatArray(BANDS) { arriving(it, mics.size - 1 - i) }, STEP_WRONG)
        }
        mics.clear()
        references.clear()
        skip = AFTER_PAUSE
        return Event.RESUME
    }

    /** Leiser spricht niemand mit dem Gerät; in lauter Umgebung entsprechend mehr. */
    private fun floor() = maxOf(FLOOR, 2 * levels.sorted()[levels.size / 20])

    /** Energie aus dem Lautsprecher, die jetzt (vor [ago] Fenstern) samt Nachhall ankommt. */
    private fun arriving(band: Int, ago: Int = 0): Float {
        val newest = references.size - 1 - ago - LOOKAHEAD - profile.lag + 1
        var most = 0f
        var fade = 1f
        for (i in 0 until 7) {
            if (i >= 3) fade *= 0.4f
            val reference = references.getOrNull(newest - i) ?: continue
            most = maxOf(most, reference[band] * fade)
        }
        return most
    }

    private fun learnFirst(heard: FloatArray, echo: FloatArray) {
        for (b in 0 until BANDS) if (echo[b] > AUDIBLE) profile.heard[b] += decibels(heard[b] / echo[b])
        if (profile.heard.maxOf { it.size } < FIRST) return
        val all = profile.heard.flatMap { it }.sorted()
        for (b in 0 until BANDS) {
            val values = profile.heard[b].sorted().ifEmpty { all }
            profile.gain[b] = values[values.size * 8 / 10]
        }
        profile.heard.forEach { it.clear() }
        profile.known = true
    }

    /** Nachführen auf den Wert, unter dem vier Fünftel der Fenster liegen. */
    private fun learn(heard: FloatArray, echo: FloatArray, step: Float) {
        for (b in 0 until BANDS) if (echo[b] > AUDIBLE) {
            val ratio = decibels(heard[b] / echo[b])
            profile.gain[b] += if (ratio > profile.gain[b]) 0.8f * step else -0.2f * step
        }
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
        profile.lag = best
        // Mit falschem Versatz gelernt: noch einmal von vorn.
        profile.known = false
        profile.heard.forEach { it.clear() }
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
        private const val SHARE = 0.25f
        private const val SPAN = 6
        private const val HOT = 4
        /** In der Pause: verklingen lassen, dann höchstens so lange auf Sprache warten. */
        private const val FADE = 8
        private const val LISTEN = 14
        private const val CONFIRM = 4
        /** Nach der Pause, bis Wiedergabe und Mikrofon wieder zusammenpassen. */
        private const val AFTER_PAUSE = 12
        private const val STEP = 0.15f
        private const val STEP_WRONG = 1.5f
        private const val FLOOR = 0.004f
        private const val AUDIBLE = 1e-6f
    }
}

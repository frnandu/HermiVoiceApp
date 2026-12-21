package de.hermi.voice.wake

import de.hermi.voice.audio.BandEnergy
import de.hermi.voice.audio.BandEnergy.BANDS
import de.hermi.voice.audio.EchoCanceller
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Bemerkt, dass jemand in das Vorlesen hineinspricht, und grenzt das Gesagte ein.
 *
 * Auch nach dem [de.hermi.voice.audio.EchoCanceller] bleibt etwas von der Stimme übrig.
 * Verglichen wird deshalb je Frequenzband mit dem, was gerade aus dem Lautsprecher kommt:
 * Schon wenig nicht erklärbare Sprache genügt für einen Verdacht. Ob es dem Gerät galt,
 * lässt sich an der Lautstärke nicht ablesen; das entscheidet der Aufrufer am erkannten Text.
 *
 * Ohne [mayPause] geht das Vorlesen dabei weiter: Kurz nach dem Verdacht kommt
 * [Event.CHECK]. Irrtümer hört niemand, er darf also dauerhaft empfindlich bleiben.
 *
 * Mit [mayPause] hält ein Verdacht das Vorlesen an ([Event.PAUSE]); in der Stille wartet er
 * das Ende des Gesagten ab ([Event.CHECK]), und der Aufrufer setzt mit [resume] fort. Nach
 * einem Irrtum pausiert er eine Weile nicht mehr (jedes Mal länger).
 * Die Grenzwerte stammen aus Simulationen mit echter Sprache, Aufnahmen aus einer Cafeteria
 * und den auf einem Pixel 9 gemessenen Pegeln.
 *
 * [speechProbability] bewertet je [WakeModel.WINDOW] Samples (0..1). Nicht thread-sicher.
 */
class BargeInDetector(
    private val profile: Profile,
    private val mayPause: Boolean,
    private val speechProbability: (FloatArray) -> Float
) {
    enum class Event { NONE, PAUSE, CHECK }

    /** Wie laut der Lautsprecher je Band am Mikrofon ankommt (dB); bleibt über mehrere
     *  Antworten erhalten, damit auch der Anfang der nächsten schon stimmt. */
    class Profile {
        internal val gain = FloatArray(BANDS)
        /** Die letzten Verhältnisse Mikrofon zu Lautsprecher (dB), nur bei kräftigem Ton. */
        internal val ratios = Array(BANDS) { ArrayDeque<Float>() }
        internal val peak = FloatArray(BANDS)
        internal var known = false
        /** Der Zeitversatz ist gemessen, oder es gibt kein messbares Echo (Kopfhörer). */
        internal var aligned = false
        internal var windows = 0
        internal var lag = 0
        internal val canceller = EchoCanceller()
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
        get() = profile.known && profile.aligned
    /** Bei [Event.CHECK]: So viele Fenster vor und nach dem Verdacht gehören dazu. */
    var span = 0
        private set
    /** Bei [Event.CHECK]: Es war deutlich Sprache zu hören, nicht nur ein Verdacht. */
    var isClear = false
        private set
    /** Bei [Event.CHECK]: Es wird immer noch gesprochen. */
    var isStillTalking = false
        private set

    private val mics = ArrayDeque<FloatArray>()
    private val references = ArrayDeque<FloatArray>()
    private val hot = ArrayDeque<Boolean>()
    private val levels = ArrayDeque<Float>()
    private var windows = 0
    private var skip = 0
    private var paused = false
    private var pausedFor = 0
    private var silence = 0
    private var voiced = 0
    /** Was in der letzten Pause zu hören war, je Fenster. */
    private val during = ArrayList<FloatArray>()
    private var rejected = 0
    /** Irrtümer in Folge und bis wann deshalb nicht mehr pausiert wird. */
    private var needless = 0
    private var noPauseUntil = 0
    /** Läuft nach einem Verdacht ohne Pause bis zur Prüfung herunter. */
    private var checkIn = 0
    private var lastRejected = 0
    /** Umgebung (andere Leute, Musik) je Band, gemessen in den Pausen. */
    private val crowd = FloatArray(BANDS)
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
        if (paused) return listen(isSpeech, heard)

        add(mics, heard, HISTORY)
        add(references, if (played == null) FloatArray(BANDS) else BandEnergy.of(played), HISTORY)
        if (skip > 0) { skip--; return Event.NONE }
        if (references.size < MIN_HISTORY) return Event.NONE
        if (++windows % 16 == 0) findLag()

        val echo = FloatArray(BANDS) { arriving(it) }
        learn(heard, echo)
        if (++profile.windows >= NO_ECHO) profile.aligned = true
        if (!isReady) return Event.NONE

        if (windows % 8 == 0) measureNoise()
        var explained = 0f
        var rest = 0f
        for (b in 0 until BANDS) {
            val limit = echo[b] * power(profile.gain[b])
            explained += limit
            crowd[b] *= CROWD_FADE
            rest += maxOf(0f, heard[b] - MARGIN * limit - ABOVE_NOISE * maxOf(noise[b], crowd[b]))
        }
        expected = sqrt(explained)
        unexplained = sqrt(rest)
        val isHot = isSpeech && unexplained > floor() && rest > SHARE * heard.sum()
        add(hot, isHot, SPAN)
        add(rests, rest, SPAN)
        add(echoes, explained, SPAN)
        if (checkIn > 0) {
            if (--checkIn > 0) return Event.NONE
            hot.clear()
            span = LEAD + WITHOUT_PAUSE
            isClear = false
            isStillTalking = false
            return Event.CHECK
        }
        if (hot.count { it } < HOT) return Event.NONE
        if (!mayPause || windows < noPauseUntil) {
            checkIn = WITHOUT_PAUSE
            return Event.NONE
        }

        clarity = sqrt(rests.sum() / (echoes.sum() + AUDIBLE))
        hot.clear()
        paused = true
        pausedFor = 0
        silence = 0
        voiced = 0
        during.clear()
        return Event.PAUSE
    }

    private fun listen(isSpeech: Boolean, heard: FloatArray): Event {
        pausedFor++
        // Erst muss verklingen, was noch unterwegs war.
        if (pausedFor <= FADE || silence < 0) return Event.NONE
        during += heard
        if (isSpeech && level > floor()) { voiced++; silence = 0 } else silence++
        isStillTalking = pausedFor >= LONGEST
        val enough = if (voiced > 0) ENDED else UNHEARD
        if (silence < enough && !isStillTalking) return Event.NONE
        isClear = voiced > 0 || clarity > CLEAR
        silence = -1 // nur einmal melden
        span = LEAD + pausedFor
        return Event.CHECK
    }

    /** Das Vorlesen geht nach einer Pause weiter: Es war nicht der Nutzer. */
    fun resume() {
        if (!paused) return
        paused = false
        // Wer lange oder immer wieder redet, ohne das Gerät zu meinen, zählt künftig erst, wenn
        // er lauter wird. Sonst gilt nur, was fast die ganze Pause zu hören war: Ein kurzes,
        // überhörtes „Stop“ darf nicht dazu führen, dass der Nutzer schreien muss.
        if (windows - lastRejected > FORGET) rejected = 0
        if (voiced > 0) { rejected++; lastRejected = windows }
        val isChatter = voiced >= LONG_SPEECH || rejected >= PATIENCE
        if (during.isNotEmpty()) for (b in 0 until BANDS) {
            val sorted = during.map { it[b] }.sorted()
            crowd[b] = maxOf(crowd[b], sorted[if (isChatter) sorted.size * 9 / 10 else sorted.size / 2])
        }
        if (windows > noPauseUntil + FORGET) needless = 0
        noPauseUntil = windows + minOf(LONGEST_HOLD, FIRST_HOLD shl minOf(needless++, 10))
        skip = AFTER_PAUSE
    }

    private val noise = FloatArray(BANDS)

    /** Gleichmäßiges Rauschen: was auch in den leisesten Fenstern noch da ist. */
    private fun measureNoise() {
        if (mics.size < HISTORY / 2) return
        for (b in 0 until BANDS) noise[b] = mics.map { it[b] }.sorted()[mics.size / 10]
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
        if (bestMatch > 0.5f) profile.aligned = true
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
        private const val FIRST = 40
        private const val NO_ECHO = 120
        /** So viele Fenster vor dem Verdacht gehören schon zum Gesagten. */
        private const val LEAD = 8
        private const val WITHOUT_PAUSE = 28
        /** Nach dem ersten Irrtum 4 s keine Pause, dann 8, 16, … bis 60 s. */
        private const val FIRST_HOLD = 125
        private const val LONGEST_HOLD = 1_875

        private const val SPEECH = 0.5f
        /** Erst ab diesem Vielfachen des erwarteten Echos gilt ein Band als nicht erklärt. */
        private const val MARGIN = 2f
        /** So viel der Energie muss unerklärt sein, in [HOT] der letzten [SPAN] Fenster. */
        private const val SHARE = 0.5f
        private const val SPAN = 5
        private const val HOT = 3
        /** So weit muss der Nutzer aus Rauschen und Stimmengewirr herausragen (Energie). */
        private const val ABOVE_NOISE = 3f
        /** Etwa 1 dB je Sekunde. */
        private const val CROWD_FADE = 0.993f
        /** In der Pause: verklingen lassen, dann auf das Ende des Gesagten warten. */
        private const val FADE = 5
        private const val ENDED = 10
        private const val UNHEARD = 6
        private const val LONGEST = 45
        /** So viele Fenster Sprache hat kein Stoppwort. */
        private const val LONG_SPEECH = 20
        /** So viele Irrtümer nacheinander, dann redet wohl jemand anderes; nach [FORGET] vergessen. */
        private const val PATIENCE = 3
        private const val FORGET = 600
        /** Ab diesem Vielfachen des erwarteten Echos war es wohl der Nutzer. */
        private const val CLEAR = 1.2f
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

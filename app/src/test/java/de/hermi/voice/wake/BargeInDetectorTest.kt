package de.hermi.voice.wake

import de.hermi.voice.wake.BargeInDetector.Event
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInDetectorTest {

    private val random = Random(1)
    private var probability = 0.9f
    private val detector = BargeInDetector(BargeInDetector.Profile()) { probability }
    private var window = 0
    private var playing = true

    /** Vorgelesenes: Silben mit wechselnder Lautstärke, vor allem tiefe Töne. */
    private val voice = List(2_000) { i ->
        val loud = if (i / 5 % 3 == 2) 0.02 else 0.1 + 0.05 * random.nextDouble()
        FloatArray(WakeModel.WINDOW) { (loud * sin(2 * PI * 500 * it / 16_000)).toFloat() }
    }

    /** Lässt [seconds] laufen: Echo mit [echo]-facher Lautstärke, dazu der Nutzer (2 kHz)
     *  mit Pegel [user]. Liefert alle Ereignisse; nach PAUSE schweigt der Lautsprecher. */
    private fun run(seconds: Double, echo: Float, user: Float = 0f): List<Event> {
        val events = ArrayList<Event>()
        repeat((seconds * 16_000 / WakeModel.WINDOW).toInt()) {
            val mic = FloatArray(WakeModel.WINDOW) {
                val own = if (playing) echo * voice[window][it] else 0f
                own + (user * 1.41 * sin(2 * PI * 2_000 * it / 16_000)).toFloat()
            }
            val event = detector.accept(mic, if (playing) voice[window + BargeInDetector.LOOKAHEAD] else null)
            if (playing) window++
            if (event == Event.PAUSE) playing = false
            if (event == Event.RESUME) playing = true
            if (event != Event.NONE) events += event
            if (event == Event.INTERRUPT) return events
        }
        return events
    }

    @Test
    fun ownVoiceDoesNotPause() {
        assertEquals(emptyList<Event>(), run(20.0, echo = 0.3f))
        assertTrue(detector.isReady)
    }

    @Test
    fun userQuieterThanTheVoiceInterrupts() {
        run(5.0, echo = 0.3f)
        assertEquals(listOf(Event.PAUSE, Event.INTERRUPT), run(1.0, echo = 0.3f, user = 0.015f))
    }

    @Test
    fun readingContinuesWhenNobodyKeepsTalking() {
        run(5.0, echo = 0.3f)
        assertEquals(listOf(Event.PAUSE), run(0.15, echo = 0.3f, user = 0.03f))
        val after = run(5.0, echo = 0.3f)
        assertEquals(Event.RESUME, after.first())
        assertFalse(Event.INTERRUPT in after)
    }

    @Test
    fun noiseWithoutSpeechDoesNotPause() {
        run(5.0, echo = 0.3f)
        probability = 0.1f
        assertEquals(emptyList<Event>(), run(3.0, echo = 0.3f, user = 0.1f))
    }

    @Test
    fun interruptsWithHeadphones() {
        run(5.0, echo = 0f)
        assertEquals(listOf(Event.PAUSE, Event.INTERRUPT), run(1.0, echo = 0f, user = 0.01f))
    }
}

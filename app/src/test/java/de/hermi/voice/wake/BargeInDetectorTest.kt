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

    /** Lässt [seconds] laufen: Echo mit [echo]-facher Lautstärke, dazu der Nutzer mit
     *  Pegel [user] und Tonhöhe [pitch]. Liefert alle Ereignisse; nach PAUSE schweigt der Lautsprecher. */
    private fun run(seconds: Double, echo: Float, user: Float = 0f, pitch: Int = 2_000): List<Event> {
        val events = ArrayList<Event>()
        repeat((seconds * 16_000 / WakeModel.WINDOW).toInt()) {
            val mic = FloatArray(WakeModel.WINDOW) {
                val own = if (playing) echo * voice[window][it] else 0f
                own + (user * 1.41 * sin(2 * PI * pitch * it / 16_000)).toFloat()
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

    /** Nach mehreren vergeblichen Pausen musste man schreien, um noch gehört zu werden. */
    @Test
    fun staysSensitiveAfterNeedlessPauses() {
        run(5.0, echo = 0.3f)
        repeat(8) {
            // In der Tonlage der Vorlesestimme, sonst verwechselt sie niemand.
            run(0.2, echo = 0.3f, user = 0.04f, pitch = 500)
            assertFalse(Event.INTERRUPT in run(1.5, echo = 0.3f))
        }
        assertEquals(listOf(Event.PAUSE, Event.INTERRUPT), run(0.6, echo = 0.3f, user = 0.04f, pitch = 500))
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

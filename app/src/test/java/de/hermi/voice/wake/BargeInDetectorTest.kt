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
    private var detector = BargeInDetector(BargeInDetector.Profile(), mayPause = true) { probability }
    private var window = 0
    private var playing = true

    /** Vorgelesenes: Silben mit wechselnder Lautstärke, vor allem tiefe Töne. */
    private val voice = List(2_000) { i ->
        val loud = if (i / 5 % 3 == 2) 0.02 else 0.1 + 0.05 * random.nextDouble()
        FloatArray(WakeModel.WINDOW) { (loud * sin(2 * PI * 500 * it / 16_000)).toFloat() }
    }

    /** Lässt [seconds] laufen: Echo mit [echo]-facher Lautstärke, dazu der Nutzer mit
     *  Pegel [user] und Tonhöhe [pitch]. Liefert alle Ereignisse; nach PAUSE
     *  schweigt der Lautsprecher, CHECK beendet den Lauf. */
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
            if (event != Event.NONE) events += event
            if (event == Event.CHECK) return events
        }
        return events
    }

    private fun resume() {
        detector.resume()
        playing = true
    }

    @Test
    fun ownVoiceDoesNotPause() {
        assertEquals(emptyList<Event>(), run(20.0, echo = 0.3f))
        assertTrue(detector.isReady)
    }

    @Test
    fun userQuieterThanTheVoiceIsChecked() {
        run(5.0, echo = 0.3f)
        assertEquals(listOf(Event.PAUSE), run(0.7, echo = 0.3f, user = 0.015f))
        probability = 0f
        assertEquals(listOf(Event.CHECK), run(1.0, echo = 0.3f))
        assertTrue(detector.isClear)
        assertFalse(detector.isStillTalking)
    }

    @Test
    fun aLongMessageIsReportedBeforeItEnds() {
        run(5.0, echo = 0.3f)
        assertEquals(listOf(Event.PAUSE, Event.CHECK), run(5.0, echo = 0.3f, user = 0.03f))
        assertTrue(detector.isStillTalking)
    }

    /** Nach mehreren vergeblichen Pausen musste man schreien, um noch gehört zu werden. */
    @Test
    fun staysSensitiveAfterNeedlessPauses() {
        run(5.0, echo = 0.3f)
        repeat(8) {
            // In der Tonlage der Vorlesestimme, sonst verwechselt sie niemand.
            val events = run(0.2, echo = 0.3f, user = 0.045f, pitch = 500) + run(1.2, echo = 0.3f)
            assertTrue("Versuch $it: $events", Event.CHECK in events)
            resume()
            run(1.0, echo = 0.3f)
        }
    }

    /** Das Vorlesen darf sich nie Wort für Wort selbst unterbrechen. */
    @Test
    fun checksWithoutPausingAfterAMistake() {
        run(5.0, echo = 0.3f)
        assertEquals(listOf(Event.PAUSE, Event.CHECK), run(3.0, echo = 0.3f, user = 0.03f))
        resume()
        // Lauter als alles bisher, also wieder verdächtig.
        assertEquals(listOf(Event.CHECK), run(3.0, echo = 0.3f, user = 0.12f))
        assertTrue(playing)
        run(5.0, echo = 0.3f)
        assertEquals(Event.PAUSE, run(3.0, echo = 0.3f, user = 0.25f).first())
    }

    /** Redet die Umgebung ununterbrochen, soll nicht alle paar Sekunden geprüft werden. */
    @Test
    fun getsUsedToPeopleTalkingNearby() {
        run(5.0, echo = 0.3f)
        assertEquals(listOf(Event.PAUSE, Event.CHECK), run(5.0, echo = 0.3f, user = 0.03f))
        resume()
        assertEquals(emptyList<Event>(), run(4.0, echo = 0.3f, user = 0.03f))
    }

    @Test
    fun noiseWithoutSpeechDoesNotPause() {
        run(5.0, echo = 0.3f)
        probability = 0.1f
        assertEquals(emptyList<Event>(), run(3.0, echo = 0.3f, user = 0.1f))
    }

    @Test
    fun worksWithHeadphones() {
        run(5.0, echo = 0f)
        assertEquals(listOf(Event.PAUSE), run(1.0, echo = 0f, user = 0.01f))
    }

    /** Ohne Pausen darf er nie abstumpfen: Auch der zwanzigste Versuch zählt, gleich laut. */
    @Test
    fun neverNeedsShoutingWithoutPauses() {
        detector = BargeInDetector(BargeInDetector.Profile(), mayPause = false) { probability }
        run(5.0, echo = 0.3f)
        repeat(20) {
            val events = run(0.4, echo = 0.3f, user = 0.03f) + run(1.2, echo = 0.3f)
            assertEquals("Versuch $it", listOf(Event.CHECK), events)
            assertTrue(playing)
            run(1.0, echo = 0.3f)
        }
    }
}

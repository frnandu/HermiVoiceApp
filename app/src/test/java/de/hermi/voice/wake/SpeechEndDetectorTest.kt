package de.hermi.voice.wake

import de.hermi.voice.wake.SpeechEndDetector.Result
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechEndDetectorTest {

    /** Spielt Abschnitte (Sekunden, gesprochen?) ab; liefert Ergebnis und Zeitpunkt. */
    private fun run(
        vararg parts: Pair<Double, Boolean>,
        detector: SpeechEndDetector = SpeechEndDetector { if (it[0] > 0f) 0.9f else 0.05f }
    ): Pair<Result, Double> {
        var time = 0.0
        for ((seconds, speech) in parts) {
            repeat((seconds * 10).toInt()) {
                time += 0.1
                val result = detector.accept(FloatArray(1600) { if (speech) 1f else 0f })
                if (result != Result.CONTINUE) return result to time
            }
        }
        return Result.CONTINUE to time
    }

    @Test
    fun endsAfterSilence() {
        val (result, time) = run(1.0 to false, 2.0 to true, 5.0 to false)
        assertEquals(Result.FINISHED, result)
        assertEquals(4.5, time, 0.15)
    }

    @Test
    fun shortPauseKeepsRecording() {
        assertEquals(Result.CONTINUE, run(1.0 to true, 1.2 to false, 1.0 to true, 1.2 to false).first)
    }

    @Test
    fun givesUpWhenNothingIsSaid() {
        val (result, time) = run(20.0 to false)
        assertEquals(Result.NOTHING_SAID, result)
        assertEquals(6.0, time, 0.15)
    }

    private fun patient(seconds: Int) =
        SpeechEndDetector(seconds, minSpeech = 6) { if (it[0] > 0f) 0.9f else 0.05f }

    @Test
    fun waitsAsLongAsConfigured() {
        val (result, time) = run(40.0 to false, detector = patient(20))
        assertEquals(Result.NOTHING_SAID, result)
        assertEquals(20.0, time, 0.15)
    }

    @Test
    fun speechJustBeforeTheEndOfTheWaitCounts() {
        val (result, time) = run(9.0 to false, 2.0 to true, 5.0 to false, detector = patient(10))
        assertEquals(Result.FINISHED, result)
        assertEquals(12.5, time, 0.15)
    }

    @Test
    fun shortNoiseIsNotSpeech() {
        val (result, time) = run(2.0 to false, 0.1 to true, 20.0 to false, detector = patient(10))
        assertEquals(Result.NOTHING_SAID, result)
        assertEquals(10.0, time, 0.15)
    }
}

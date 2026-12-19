package de.hermi.voice.wake

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInDetectorTest {

    private var probability = 0.9f
    private val detector = BargeInDetector { probability }

    /** Spielt [seconds] mit festem Pegel ohne Echo und Echopegel; true bei Unterbrechung. */
    private fun play(
        seconds: Double, level: Float, echo: Float, ready: Boolean = true, settling: Boolean = false
    ): Boolean {
        repeat((seconds * 16_000 / WakeModel.WINDOW).toInt()) {
            val samples = FloatArray(WakeModel.WINDOW) { level }
            if (detector.accept(samples, FloatArray(WakeModel.WINDOW) { echo }, ready, settling)) return true
        }
        return false
    }

    @Test
    fun leftoverEchoDoesNotInterrupt() {
        assertFalse(play(10.0, 0.01f, 0.1f))
        assertFalse(play(10.0, 0.02f, 0.1f))
    }

    @Test
    fun speechQuieterThanTheEchoInterruptsQuickly() {
        assertFalse(play(4.0, 0.01f, 0.1f))
        assertTrue(play(0.6, 0.05f, 0.1f))
    }

    @Test
    fun nothingCountsWhileTheEchoIsNotUnderstood() {
        assertFalse(play(4.0, 0.1f, 0.1f, settling = true))
    }

    @Test
    fun noiseDoesNotInterrupt() {
        probability = 0.1f
        assertFalse(play(4.0, 0.2f, 0.1f))
    }

    @Test
    fun speechWithHeadphonesInterrupts() {
        assertFalse(play(4.0, 0.0005f, 0f, ready = false))
        assertTrue(play(0.6, 0.02f, 0f, ready = false))
    }

    @Test
    fun unknownEchoNeedsLouderSpeech() {
        assertFalse(play(10.0, 0.05f, 0f, ready = false))
        assertTrue(play(0.6, 0.12f, 0f, ready = false))
    }
}

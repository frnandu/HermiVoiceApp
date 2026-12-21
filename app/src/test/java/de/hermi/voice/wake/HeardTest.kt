package de.hermi.voice.wake

import org.junit.Assert.assertEquals
import org.junit.Test

class HeardTest {

    private fun hear(text: String, anySpeech: Boolean = false) =
        Heard.of(text, StopWords.DEFAULT, listOf("hey dude", "okay hermi"), anySpeech)

    @Test
    fun stopAndWakeWordsCount() {
        assertEquals(Heard.STOP, hear("Stop."))
        assertEquals(Heard.STOP, hear("Já chega!", anySpeech = true))
        assertEquals(Heard.WAKE, hear("Hey, dude!"))
        assertEquals(Heard.WAKE, hear("Hej, dudę."))
        assertEquals(Heard.WAKE, hear("light breeze. Hey dude, what's the time?"))
    }

    @Test
    fun otherSpeechOnlyCountsWhenWanted() {
        for (text in listOf("Did you see what he posted?", "Hey, do the dishes", "They need food", "Bus stop")) {
            assertEquals(text, Heard.NOTHING, hear(text))
            assertEquals(text, Heard.TALK, hear(text, anySpeech = true))
        }
    }

    @Test
    fun noiseNeverCounts() {
        for (text in listOf("", " ", "…")) assertEquals(Heard.NOTHING, hear(text, anySpeech = true))
    }
}

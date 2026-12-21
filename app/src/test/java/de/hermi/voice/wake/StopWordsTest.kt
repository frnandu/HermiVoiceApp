package de.hermi.voice.wake

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StopWordsTest {

    private fun stops(text: String) = StopWords.matches(text, StopWords.DEFAULT)

    @Test
    fun stopWordsAloneStop() {
        for (text in listOf("Stop.", "stop, stop!", "Dość!", "dosc", "Pára.", "Já chega!", "Silêncio", "STOPP")) {
            assertTrue(text, stops(text))
        }
    }

    @Test
    fun longerMessagesAreSent() {
        for (text in listOf("Stop, tell me about Warsaw", "Para onde vamos?", "Chega de chuva?", "", "…")) {
            assertFalse(text, stops(text))
        }
    }

    @Test
    fun emptyListNeverStops() = assertFalse(StopWords.matches("stop", ""))

    @Test
    fun findsWordsTheAnswerSaysItself() {
        assertTrue(StopWords.mentions("Na trzecim stopniu schodów", "Stop."))
        assertFalse(StopWords.mentions("Jutro będzie słońce", "Stop."))
        assertFalse(StopWords.mentions("", "Stop."))
    }
}

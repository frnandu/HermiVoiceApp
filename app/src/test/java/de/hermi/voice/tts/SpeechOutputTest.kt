package de.hermi.voice.tts

import de.hermi.voice.tts.SpeechOutput.Companion.chooseLanguage
import de.hermi.voice.tts.SpeechOutput.Guess
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechOutputTest {

    @Test
    fun clearAnswerDecidesAlone() {
        assertEquals("pl", chooseLanguage(Guess("pl", 0.99f, 19), Guess("en", 0.9f, 60), null, "en"))
    }

    @Test
    fun longTextAcceptsMixedLanguage() {
        assertEquals("de", chooseLanguage(Guess("de", 0.6f, 58), null, null, "en"))
        assertEquals("en", chooseLanguage(Guess("de", 0.4f, 58), null, null, "en"))
    }

    @Test
    fun unsureShortAnswerUsesQuestion() {
        // „Nie mam dostępu do internetu.“ wurde als erste Antwort englisch vorgelesen.
        assertEquals("pl", chooseLanguage(Guess("pl", 0.63f, 24), Guess("pl", 0.95f, 50), null, "en"))
        assertEquals("de", chooseLanguage(Guess("sv", 0.72f, 7), Guess("de", 0.9f, 30), null, "en"))
    }

    @Test
    fun answerOfNamesUsesQuestionAlone() {
        assertEquals("pl", chooseLanguage(Guess("el", 0.23f, 44), Guess("pl", 0.48f, 62), Guess("pl", 0.99f, 18), "en"))
    }

    @Test
    fun withoutAnyClueUsesFallback() {
        assertEquals("pl", chooseLanguage(Guess("sl", 0.36f, 5), null, null, "pl"))
        assertEquals("en", chooseLanguage(null, null, Guess("sv", 0.5f, 5), "en"))
    }
}

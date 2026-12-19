package de.hermi.voice.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SentenceBufferTest {

    /** Füttert zeichenweise und liefert alle Stücke inklusive Rest. */
    private fun pieces(text: String): List<String> {
        val buffer = SentenceBuffer()
        return text.mapNotNull { buffer.append(it.toString()) } + listOfNotNull(buffer.rest())
    }

    @Test
    fun emitsEachSentenceAsSoonAsItEnds() {
        assertEquals(
            listOf("Dzisiaj jest ładna pogoda. ", "Weź kurtkę! ", "Coś jeszcze?"),
            pieces("Dzisiaj jest ładna pogoda. Weź kurtkę! Coś jeszcze?")
        )
    }

    @Test
    fun shortGreetingWaitsForNextSentence() {
        assertEquals(listOf("Cześć! W czym mogę pomóc? ", "Pytaj."), pieces("Cześć! W czym mogę pomóc? Pytaj."))
    }

    @Test
    fun numbersAndAbbreviationsDoNotEndSentence() {
        val text = "Am 19. Dezember, z. B. um 3.5 Uhr, geht es los."
        assertEquals(listOf(text), pieces(text))
    }

    @Test
    fun codeBlockStaysTogether() {
        val code = "```\nval a = 1. \nfoo()\n```\n"
        assertEquals(
            listOf("So geht das in Kotlin ganz einfach:\n", code, "Fertig."),
            pieces("So geht das in Kotlin ganz einfach:\n" + code + "Fertig.")
        )
    }

    @Test
    fun nothingIsLost() {
        val text = "**Wichtig!** Er sagte: „Komm her.“ Dann\n\n- eins\n- zwei\n\n1. A\n2. B… Ende"
        assertEquals(text, pieces(text).joinToString(""))
    }

    @Test
    fun emptyAnswerStaysSilent() {
        val buffer = SentenceBuffer()
        assertNull(buffer.append(" \n"))
        assertNull(buffer.rest())
    }
}

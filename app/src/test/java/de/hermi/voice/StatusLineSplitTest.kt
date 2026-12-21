package de.hermi.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusLineSplitTest {

    private fun lines(text: String, max: Int) =
        splitStatusLines(text, max).map { text.substring(it.first, it.last + 1) }

    @Test
    fun breaksAtWordsAndKeepsEveryCharacter() {
        val text = "Das ist ein etwas längerer Satz, der umbrechen muss."
        val ranges = splitStatusLines(text, 20)
        // Lückenlos: jede Zeichenposition liegt in genau einer Zeile.
        assertEquals(0, ranges.first().first)
        assertEquals(text.length - 1, ranges.last().last)
        ranges.zipWithNext().forEach { (a, b) -> assertEquals(a.last + 1, b.first) }
        lines(text, 20).forEach { assertTrue("zu lang: '$it'", it.trim().length <= 20) }
        assertEquals(listOf("Das ist ein etwas ", "längerer Satz, der ", "umbrechen muss."), lines(text, 20))
    }

    @Test
    fun shortTextIsOneLine() {
        assertEquals(listOf("Hallo Welt."), lines("Hallo Welt.", 30))
    }

    @Test
    fun overlongWordGetsItsOwnLine() {
        assertEquals(
            listOf("a ", "Donaudampfschifffahrtsgesellschaft ", "b"),
            lines("a Donaudampfschifffahrtsgesellschaft b", 10)
        )
    }
}

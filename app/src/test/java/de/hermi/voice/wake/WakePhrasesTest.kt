package de.hermi.voice.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakePhrasesTest {

    private val lexicon = mapOf("HEY" to "HH EY1", "DUDE" to "D UW1 D", "HELLO" to "HH AH0 L OW1")

    @Test
    fun parsesSeveralPhrases() {
        assertEquals(listOf("hey dude", "Hello"), WakePhrases.parse(" hey  dude\n\nHello, HEY DUDE, 123"))
    }

    @Test
    fun wordsIgnoreAccentsAndPunctuation() {
        assertEquals(listOf("HEY", "LODZ", "DON'T"), WakePhrases.words("Héy, Łódź – don’t!"))
    }

    @Test
    fun heyDudeCoversCommonPronunciations() {
        assertEquals(
            setOf("HH EY1 D UW1 D @0", "HH EY1 D UW1 T @0", "HH EY1 D Y UW1 D @0", "HH EY1 D Y UW1 T @0"),
            WakePhrases.keywordLines(listOf("hey dude"), lexicon).toSet()
        )
    }

    @Test
    fun unknownWordsAreReportedAndSkipped() {
        val phrases = listOf("hey grzegorz", "hello")
        assertEquals(listOf("GRZEGORZ"), WakePhrases.unknownWords(phrases, lexicon))
        assertTrue(WakePhrases.keywordLines(phrases, lexicon).all { it.endsWith("@1") })
    }
}

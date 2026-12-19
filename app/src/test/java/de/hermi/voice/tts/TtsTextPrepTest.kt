package de.hermi.voice.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsTextPrepTest {

    private fun clean(text: String) = TtsTextPrep.clean(text).replace(Regex(" +"), " ")

    @Test
    fun emojisAreNotSpoken() {
        assertEquals("Cześć! Jak leci?", clean("Cześć 👋! Jak leci? 😊"))
        assertEquals("Gotowe Dalej", clean("Gotowe🎉Dalej"))
        assertEquals("Rodzina i flaga koniec", clean("Rodzina 👨‍👩‍👧‍👦 i flaga 🇵🇱 👍🏽 🏴󠁧󠁢󠁥󠁮󠁧󠁿 koniec"))
        assertEquals("Uwaga serce", clean("⚠️ Uwaga ❤️ serce ⭐ ▶️ ℹ️ ✅"))
        assertEquals("", clean("👍"))
    }

    @Test
    fun emojisInsideMarkdown() {
        assertEquals("Plan\nZrobione\n1 Pierwszy", clean("## 🚀 Plan\n- ✅ **Zrobione**\n1️⃣ Pierwszy"))
    }

    @Test
    fun ordinarySymbolsStay() {
        val text = "3°C, 50 %, 5 €, 2 × 3 = 6, A → B, Nokia™ ©, 12:30, zażółć, 日本語, नमस्ते"
        assertEquals(text, clean(text))
    }
}

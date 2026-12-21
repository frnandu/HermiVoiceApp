package de.hermi.voice.wake

import java.text.Normalizer

/** Wörter, die das Vorlesen nur beenden, statt als Nachricht gesendet zu werden. */
object StopWords {

    val DEFAULT = listOf(
        "stop", "stopp", "cancel", "quiet", "enough",
        "cisza", "dość", "wystarczy", "ruhe",
        "para", "pare", "chega", "já chega", "basta", "silêncio", "cancela", "cancelar"
    ).joinToString(", ")

    /** true, wenn [text] nur aus Stoppwörtern besteht („Stop, stop!“), nicht „Stop the timer“. */
    fun matches(text: String, stopWords: String): Boolean {
        val phrases = stopWords.split(',', ';', '\n').map(::words).filter { it.isNotEmpty() }
            .sortedByDescending { it.size }
        var rest = words(text)
        if (rest.isEmpty()) return false
        while (rest.isNotEmpty()) {
            val phrase = phrases.firstOrNull { rest.take(it.size) == it } ?: return false
            rest = rest.drop(phrase.size)
        }
        return true
    }

    /** true, wenn in [spoken] etwas wie [text] vorkommt, auch als Wortanfang: Aus „stopniu“ hört
     *  ein Erkenner schnell „Stop“. */
    fun mentions(spoken: String, text: String): Boolean {
        val heard = words(text)
        return words(spoken).any { word -> heard.any { word.startsWith(it) } }
    }

    /** Kleingeschrieben, ohne Akzente und Satzzeichen: Erkenner schreiben das verschieden. */
    internal fun words(text: String): List<String> =
        Normalizer.normalize(text.lowercase().replace('ł', 'l'), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}"), "")
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }
}

package de.hermi.voice.wake

import java.text.Normalizer

/**
 * Übersetzt frei gewählte Aktivierungswörter in die Laute, auf die das
 * Erkennungsmodell hört. Das Modell kennt nur englische Laute.
 */
object WakePhrases {

    const val DEFAULT = "hey dude"

    /** Zerlegt die Eingabe aus den Einstellungen (Komma oder neue Zeile trennt). */
    fun parse(input: String): List<String> =
        input.split(',', ';', '\n')
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { p -> p.any { it.isLetter() } }
            .distinctBy { it.lowercase() }

    /** Wörter in der Schreibweise des Wörterbuchs (Großbuchstaben, ohne Akzente). */
    fun words(phrase: String): List<String> =
        Normalizer.normalize(phrase.replace('ł', 'l').replace('Ł', 'L').replace('’', '\''), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}"), "")
            .uppercase()
            .split(Regex("[^A-Z']+"))
            .filter { it.any(Char::isLetter) }

    /**
     * Zeilen für die Schlüsselwortdatei: je Aussprache „LAUTE @KENNUNG“, die Kennung ist
     * die Position in [phrases]. [lexicon] enthält die Laute je Wort; Phrasen mit
     * unbekannten Wörtern fehlen im Ergebnis (siehe [unknownWords]).
     */
    fun keywordLines(phrases: List<String>, lexicon: Map<String, String>): List<String> =
        phrases.flatMapIndexed { index, phrase ->
            val words = words(phrase).map { lexicon[it] ?: return@flatMapIndexed emptyList<String>() }
            if (words.isEmpty()) emptyList()
            else variants(words.joinToString(" ").split(' ')).map { "${it.joinToString(" ")} @$index" }
        }

    fun unknownWords(phrases: List<String>, lexicon: Map<String, String>): List<String> =
        phrases.flatMap { words(it) }.filter { it !in lexicon }.distinct()

    /** Verbreitete Aussprachen neben der amerikanischen: „djuud“ statt „duud“ und, wie
     *  in Polen oder Deutschland üblich, ein hart gesprochener letzter Laut. */
    private fun variants(phones: List<String>): List<List<String>> {
        val withGlide = phones.flatMapIndexed { i, p ->
            if (p == "UW1" && i > 0 && phones[i - 1] in GLIDE_AFTER) listOf("Y", p) else listOf(p)
        }
        return listOf(phones, withGlide)
            .flatMap { v -> listOf(v, v.dropLast(1) + (HARDENED[v.last()] ?: v.last())) }
            .distinct()
    }

    private val GLIDE_AFTER = setOf("D", "T", "N")
    private val HARDENED = mapOf("D" to "T", "B" to "P", "G" to "K", "Z" to "S", "V" to "F")
}

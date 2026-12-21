package de.hermi.voice.wake

/** Was während des Vorlesens gesagt wurde, und was daraus folgt. */
enum class Heard {
    /** Geräusch, andere Leute oder die Vorlesestimme selbst: weiterlesen. */
    NOTHING,
    /** Ein Stoppwort: Vorlesen beenden, nichts senden. */
    STOP,
    /** Ein Aktivierungswort: Vorlesen beenden und auf die Frage warten. */
    WAKE,
    /** Der Nutzer redet einfach los; zählt nur, wenn das so eingestellt ist. */
    TALK;

    companion object {
        fun of(text: String, stopWords: String, wakePhrases: List<String>, anySpeech: Boolean): Heard {
            val words = StopWords.words(text)
            return when {
                StopWords.matches(text, stopWords) -> STOP
                wakePhrases.any { contains(words, StopWords.words(it)) } -> WAKE
                anySpeech && words.isNotEmpty() -> TALK
                else -> NOTHING
            }
        }

        /** Mehrsprachige Erkenner schreiben „hey dude“ auch „hej dudę“ oder „ey dude“. */
        private fun contains(words: List<String>, phrase: List<String>): Boolean {
            val wanted = phrase.joinToString("")
            if (wanted.isEmpty()) return false
            val allowed = wanted.length * 2 / 7
            return words.indices.any { from ->
                (from + 1..minOf(words.size, from + phrase.size + 1)).any { to ->
                    distance(words.subList(from, to).joinToString(""), wanted) <= allowed
                }
            }
        }

        /** Wie viele Buchstaben sich unterscheiden (Levenshtein). */
        private fun distance(a: String, b: String): Int {
            var row = IntArray(b.length + 1) { it }
            for (i in a.indices) {
                val next = IntArray(b.length + 1)
                next[0] = i + 1
                for (j in b.indices) {
                    next[j + 1] = minOf(row[j + 1] + 1, next[j] + 1, row[j] + if (a[i] == b[j]) 0 else 1)
                }
                row = next
            }
            return row[b.length]
        }
    }
}

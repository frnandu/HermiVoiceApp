package de.hermi.voice.tts

/**
 * Sammelt eine eintreffende Antwort und gibt sie in sprechbaren Stücken heraus, die an
 * einem Satz- oder Zeilenende aufhören. Codeblöcke bleiben zusammen, damit
 * [TtsTextPrep.clean] sie als Ganzes entfernen kann. Nicht thread-sicher.
 */
internal class SentenceBuffer {

    private val buffer = StringBuilder()
    private var started = false

    /** Nimmt [text] auf; liefert alles bis zum letzten fertigen Satz, sonst null. */
    fun append(text: String): String? {
        buffer.append(text)
        // Ein neues Ende kann nur entstehen, wenn Leerraum dazukommt.
        if (text.none { it.isWhitespace() }) return null
        val end = lastEnd()
        if (end <= 0) return null
        // Das erste Stück entscheidet über die Stimme; ein „Hallo!“ reicht dafür nicht.
        if (!started && (0 until end).count { buffer[it].isLetter() } < MIN_FIRST_LETTERS) return null
        return take(end)
    }

    /** Liefert den verbliebenen Text, null wenn nichts mehr da ist. */
    fun rest(): String? = take(buffer.length)

    private fun take(end: Int): String? {
        val piece = buffer.substring(0, end)
        if (piece.isBlank()) return null
        buffer.delete(0, end)
        started = true
        return piece
    }

    private fun lastEnd(): Int {
        var end = 0
        var inCode = false
        var i = 0
        while (i < buffer.length) {
            if (buffer.startsWith(FENCE, i)) {
                inCode = !inCode
                i += FENCE.length
                continue
            }
            if (!inCode && buffer[i].isWhitespace() && (buffer[i] == '\n' || endsSentence(i))) end = i + 1
            i++
        }
        return end
    }

    /** true, wenn direkt vor [space] ein Satz endet (auch „…“ oder **…!**). */
    private fun endsSentence(space: Int): Boolean {
        var p = space - 1
        while (p >= 0 && buffer[p] in CLOSING) p--
        if (p < 1) return false
        return when (buffer[p]) {
            '!', '?', '…' -> true
            // Kein Satzende: „19. Dezember“, „1. Punkt“, „z. B.“
            '.' -> !buffer[p - 1].isDigit() &&
                !(buffer[p - 1].isLetter() && (p < 2 || !buffer[p - 2].isLetterOrDigit()))
            else -> false
        }
    }

    private companion object {
        const val FENCE = "```"
        const val CLOSING = "*_\"'”“’»«)]"
        const val MIN_FIRST_LETTERS = 15
    }
}

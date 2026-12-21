package de.hermi.voice

/**
 * Teilt den vorgelesenen Text für die Medienkarte der Status-Benachrichtigung in
 * wortgenaue Zeilen (Zeichenbereiche) mit höchstens [max] Zeichen. Ein überlanges
 * Wort bekommt eine eigene Zeile. Leerzeichen gehören zur vorherigen Zeile, damit
 * jede Zeichenposition genau einer Zeile zugeordnet ist.
 */
internal fun splitStatusLines(text: String, max: Int): List<IntRange> {
    val result = ArrayList<IntRange>()
    var lineStart = 0
    var lastBreak = -1 // Index des letzten Leerzeichens in der aktuellen Zeile
    var i = 0
    while (i < text.length) {
        if (text[i].isWhitespace()) lastBreak = i
        if (i - lineStart + 1 > max && lastBreak > lineStart) {
            result += lineStart..lastBreak
            lineStart = lastBreak + 1
            lastBreak = -1
            i = lineStart
            continue
        }
        i++
    }
    if (lineStart < text.length) result += lineStart until text.length
    return result
}

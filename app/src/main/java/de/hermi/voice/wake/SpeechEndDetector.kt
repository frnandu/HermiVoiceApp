package de.hermi.voice.wake

/**
 * Erkennt bei freihändiger Aufnahme, wann die Nachricht zu Ende gesprochen ist.
 * [speechProbability] bewertet je ein Fenster von [WakeModel.WINDOW] Samples (0..1).
 * Kommt [waitSeconds] lang keine Sprache, endet sie mit [Result.NOTHING_SAID]; als Sprache
 * zählen [minSpeech] Fenster (je 32 ms) am Stück. Nicht thread-sicher.
 */
class SpeechEndDetector(
    private val waitSeconds: Int = 6,
    private val minSpeech: Int = 3,
    private val speechProbability: (FloatArray) -> Float
) {

    enum class Result { CONTINUE, FINISHED, NOTHING_SAID }

    private val window = FloatArray(WakeModel.WINDOW)
    private var filled = 0
    private var total = 0
    private var speechRun = 0
    private var silence = 0
    /** true, sobald gesprochen wurde. */
    var spoke = false
        private set

    fun accept(samples: FloatArray): Result {
        for (s in samples) {
            window[filled++] = s
            if (filled < window.size) continue
            filled = 0
            evaluate(speechProbability(window.copyOf()))
        }
        return when {
            spoke && silence >= END_SILENCE -> Result.FINISHED
            !spoke && total >= waitSeconds * WINDOWS_PER_SECOND -> Result.NOTHING_SAID
            spoke && total >= MAX_LENGTH -> Result.FINISHED
            else -> Result.CONTINUE
        }
    }

    private fun evaluate(probability: Float) {
        total++
        if (probability >= SPEECH) {
            speechRun++
            silence = 0
            // Ein einzelnes Knacken ist noch keine Sprache.
            if (!spoke && speechRun >= minSpeech) {
                spoke = true
                total = 0 // Die Wartezeit zählt nicht zur Länge der Nachricht.
            }
        } else {
            speechRun = 0
            silence++
        }
    }

    private companion object {
        const val SPEECH = 0.5f
        private const val WINDOWS_PER_SECOND = WakeModel.SAMPLE_RATE / WakeModel.WINDOW.toFloat()
        val END_SILENCE = (1.5f * WINDOWS_PER_SECOND).toInt()
        val MAX_LENGTH = (120 * WINDOWS_PER_SECOND).toInt()
    }
}

package de.hermi.voice.wake

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/**
 * Mitgelieferte Modelle für die Aktivierungswörter (assets/wake):
 * sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20 und Silero VAD.
 */
object WakeModel {

    const val SAMPLE_RATE = 16_000
    /** Fenstergröße, die das VAD-Modell verlangt (32 ms). */
    const val WINDOW = 512

    private const val ASSETS = "wake"
    /** Bei neuen Modelldateien erhöhen, damit sie neu entpackt werden. */
    private const val VERSION = 1
    private val MODEL_FILES = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")

    // Auf „hey dude“ mit synthetischen Stimmen und LibriSpeech abgestimmt.
    private const val SCORE = 2f
    private const val THRESHOLD = 0.15f

    /** Laute der gesuchten [words]; unbekannte Wörter fehlen im Ergebnis. */
    fun lexicon(context: Context, words: Collection<String>): Map<String, String> {
        val wanted = words.toSet()
        val found = HashMap<String, String>()
        context.assets.open("$ASSETS/en.phone").bufferedReader().useLines { lines ->
            for (line in lines) {
                val space = line.indexOf(' ')
                if (space <= 0) continue
                val word = line.substring(0, space)
                if (word in wanted && word !in found) {
                    found[word] = line.substring(space).trim()
                    if (found.size == wanted.size) break
                }
            }
        }
        return found
    }

    /** Lädt das Modell für [phrases]; null, wenn kein Wort davon im Wörterbuch steht. */
    fun spotter(context: Context, phrases: List<String>): KeywordSpotter? {
        val lines = WakePhrases.keywordLines(phrases, lexicon(context, phrases.flatMap(WakePhrases::words)))
        if (lines.isEmpty()) return null
        val dir = unpack(context)
        val keywords = File(dir, "keywords.txt").apply { writeText(lines.joinToString("\n", postfix = "\n")) }
        fun path(name: String) = File(dir, name).absolutePath
        return KeywordSpotter(
            config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = path("encoder.onnx"), decoder = path("decoder.onnx"), joiner = path("joiner.onnx")
                    ),
                    tokens = path("tokens.txt"),
                    numThreads = 1,
                    modelType = "zipformer2"
                ),
                keywordsFile = keywords.absolutePath,
                keywordsScore = SCORE,
                keywordsThreshold = THRESHOLD
            )
        )
    }

    fun vad(context: Context) = Vad(
        context.assets,
        VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = "$ASSETS/silero_vad.onnx", windowSize = WINDOW),
            sampleRate = SAMPLE_RATE,
            numThreads = 1
        )
    )

    /** Entpackt die Modelle: Schlüsselwortdatei und Modell müssen beide im Dateisystem liegen. */
    private fun unpack(context: Context): File {
        val dir = File(context.noBackupFilesDir, "wake-$VERSION").apply { mkdirs() }
        for (name in MODEL_FILES) {
            val target = File(dir, name)
            if (target.exists()) continue
            val temp = File(dir, "$name.tmp")
            context.assets.open("$ASSETS/$name").use { input -> temp.outputStream().use { input.copyTo(it) } }
            check(temp.renameTo(target)) { "Modell nicht entpackt: $name" }
        }
        return dir
    }
}

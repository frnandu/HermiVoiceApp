package de.hermi.voice

import android.speech.SpeechRecognizer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.hermi.voice.stt.Ostt
import de.hermi.voice.stt.OsttSession
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Schickt die mitgelieferte 16-kHz-WAV an die installierte App „Offline Speech to
 * Text“. Wird übersprungen, wenn OSTT fehlt; braucht dort ein installiertes Modell.
 */
@RunWith(AndroidJUnit4::class)
class OsttSessionInstrumentedTest {

    @Test
    fun transcribesBundledWav() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        assumeTrue("OSTT: ${Ostt.status(app)}", Ostt.status(app) == Ostt.Status.READY)

        val wav = app.assets.open("stt_selftest.wav").use { it.readBytes() }
        val samples = FloatArray((wav.size - 44) / 2) {
            val lo = wav[44 + it * 2].toInt() and 0xFF
            ((wav[45 + it * 2].toInt() shl 8) or lo) / 32767f
        }
        val outcome = CompletableFuture<String>()
        instrumentation.runOnMainSync {
            val session = OsttSession(
                SpeechRecognizer.createSpeechRecognizer(app, Ostt.component(app)!!),
                onResult = { outcome.complete(it) },
                onFailure = { outcome.completeExceptionally(AssertionError("OSTT-Fehler $it")) }
            )
            session.start()
            // In 100-ms-Blöcken wie vom Mikrofon.
            for (i in samples.indices step 1600) {
                session.write(samples.copyOfRange(i, minOf(i + 1600, samples.size)))
            }
            session.finish()
        }
        val text = outcome.get(90, TimeUnit.SECONDS)
        println("TRANSCRIPT=<$text>")
        assertTrue("Transkription leer!", text.isNotBlank())
    }
}

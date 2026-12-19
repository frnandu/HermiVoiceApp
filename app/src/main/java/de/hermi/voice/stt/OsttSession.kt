package de.hermi.voice.stt

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Externe Spracherkennung über die App „Offline Speech to Text“ (OSTT). Modelle,
 * Sprachen und Wörterbuch verwaltet der Nutzer dort; HermiVoice bindet nur deren
 * [RecognitionService] an.
 */
object Ostt {
    const val PACKAGE = "app.offlinespeechtotext"
    const val INSTALL_URL = "https://zapstore.dev/apps/app.offlinespeechtotext"

    /** Von OSTT deklariert, sobald zugeliefertes Audio länger als 60 s sein darf.
     *  Ältere Versionen schneiden still nach einer Minute ab. */
    private const val META_MAX_SECONDS =
        "app.offlinespeechtotext.capability.CALLER_AUDIO_MAX_SECONDS"

    enum class Status { READY, ANDROID_TOO_OLD, NOT_INSTALLED, OUTDATED }

    fun status(context: Context): Status {
        // EXTRA_AUDIO_SOURCE (Audio vom Aufrufer) gibt es erst ab Android 13.
        if (Build.VERSION.SDK_INT < 33) return Status.ANDROID_TOO_OLD
        val info = serviceInfo(context) ?: return Status.NOT_INSTALLED
        return if (info.metaData?.containsKey(META_MAX_SECONDS) == true) Status.READY
        else Status.OUTDATED
    }

    fun component(context: Context): ComponentName? =
        serviceInfo(context)?.let { ComponentName(it.packageName, it.name) }

    private fun serviceInfo(context: Context) =
        context.packageManager.queryIntentServices(
            Intent(RecognitionService.SERVICE_INTERFACE).setPackage(PACKAGE),
            PackageManager.GET_META_DATA
        ).firstOrNull()?.serviceInfo
}

/**
 * Eine Anfrage an OSTT: ein Stück Audio hinein, ein Text heraus. Das Mikrofon bleibt bei HermiVoice: Nur so
 * funktioniert Push-to-Talk unverändert, und Android verweigert einem nicht als
 * Systemstandard gewählten Erkennungsdienst den Mikrofonzugriff.
 *
 * Ablauf: [start] → beliebig oft [write] → [finish]; danach kommt genau EIN Aufruf
 * von [onResult] oder [onFailure] (Main-Thread), außer nach [cancel]. Alles außer
 * [write] und [finish] gehört auf den Main-Thread.
 *
 * Der [recognizer] gehört dem Aufrufer und darf für aufeinanderfolgende Anfragen
 * wiederverwendet werden. Je Anfrage neu zu binden wäre falsch: OSTT beendet seinen
 * Dienst mit der letzten Verbindung und träfe damit die gerade gestartete Anfrage.
 */
@RequiresApi(33)
class OsttSession(
    private val recognizer: SpeechRecognizer,
    private val onResult: (String) -> Unit,
    private val onFailure: (Int) -> Unit
) : RecognitionListener {

    private val main = Handler(Looper.getMainLooper())
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var readEnd: ParcelFileDescriptor? = null
    private var ended = false
    private val resultTimeout = Runnable {
        end {
            recognizer.cancel()
            onFailure(ERROR_TIMEOUT)
        }
    }

    fun start() {
        val pipe = ParcelFileDescriptor.createPipe()
        readEnd = pipe[0]
        recognizer.setRecognitionListener(this)
        recognizer.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        )
        // Eigener Schreib-Thread: Lädt OSTT noch das Modell, läuft die Pipe voll und
        // write() blockiert — der Mikrofon-Thread darf davon nichts merken.
        thread(name = "hermi-ostt-pipe", isDaemon = true) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    while (true) {
                        val chunk = queue.take()
                        if (chunk === END) break
                        out.write(chunk)
                    }
                }
            } catch (e: IOException) {
                // Gegenseite weg; der Fehler selbst kommt über onError.
                Log.w(TAG, "OSTT-Pipe geschlossen: ${e.message}")
            }
        }
    }

    /** Reicht 16-kHz-Mono-Samples (-1..1) weiter; blockiert nie. */
    fun write(samples: FloatArray) {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
            bytes[i * 2] = v.toByte()
            bytes[i * 2 + 1] = (v shr 8).toByte()
        }
        queue.add(bytes)
    }

    /** Ende der Aufnahme: Die Pipe wird nach dem letzten Stück geschlossen. */
    fun finish() {
        queue.add(END)
        main.post { if (!ended) main.postDelayed(resultTimeout, RESULT_TIMEOUT_MS) }
    }

    /** Verwirft die Aufnahme; es folgt kein Callback mehr. */
    fun cancel() = end { recognizer.cancel() }

    private fun end(report: () -> Unit) {
        if (ended) return
        ended = true
        main.removeCallbacks(resultTimeout)
        queue.add(END)
        // Verzögert: startListening() übergibt den Deskriptor asynchron. Das Schließen
        // löst zugleich einen Schreib-Thread, der noch an einer vollen Pipe hängt.
        main.postDelayed({ try { readEnd?.close() } catch (_: IOException) {} }, 5_000)
        report()
    }

    override fun onResults(results: Bundle?) {
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull().orEmpty().trim()
        end { onResult(text) }
    }

    override fun onError(error: Int) = end {
        // „Nichts erkannt“ ist kein Fehler, sondern ein leeres Ergebnis.
        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            onResult("")
        } else {
            onFailure(error)
        }
    }

    override fun onReadyForSpeech(params: Bundle?) = Unit
    override fun onBeginningOfSpeech() = Unit
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = Unit
    override fun onPartialResults(partialResults: Bundle?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit

    companion object {
        private const val TAG = "HermiVoice"
        private const val SAMPLE_RATE = 16000
        /** Großzügig: Große Modelle laden und rechnen auf dem Handy teils lange. */
        private const val RESULT_TIMEOUT_MS = 120_000L
        /** Eigener Code (außerhalb der SpeechRecognizer-Codes): keine Antwort von OSTT. */
        const val ERROR_TIMEOUT = -1
        private val END = ByteArray(0)
    }
}

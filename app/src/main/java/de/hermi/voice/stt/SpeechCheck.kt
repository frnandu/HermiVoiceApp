package de.hermi.voice.stt

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Erkennt nebenbei einzelne kurze Aufnahmen mit OSTT, ohne dass daraus eine Nachricht wird.
 * OSTT nimmt nur eine Anfrage gleichzeitig an: Kommt eine neue, während die vorige noch
 * läuft, wartet sie; von mehreren wartenden zählt nur die letzte. Alles auf dem Main-Thread.
 */
@RequiresApi(33)
class SpeechCheck(context: Context, component: ComponentName) {

    private class Request(val samples: FloatArray, val onText: (String) -> Unit)

    private val recognizer =
        SpeechRecognizer.createSpeechRecognizer(context.applicationContext, component)
    private var session: OsttSession? = null
    private var next: Request? = null
    private var closed = false

    /** [onText] bekommt den Text; leer, wenn nichts erkannt wurde oder es nicht ging. */
    fun recognize(samples: FloatArray, onText: (String) -> Unit) {
        if (closed) return
        val request = Request(samples, onText)
        if (session != null) {
            next?.onText?.invoke("")
            next = request
        } else {
            start(request)
        }
    }

    private fun start(request: Request) {
        fun done(text: String) {
            session = null
            if (closed) return
            request.onText(text)
            // [onText] kann schon die nächste Anfrage gestellt haben.
            if (session == null) next?.let { next = null; start(it) }
        }
        try {
            session = OsttSession(recognizer, onResult = ::done, onFailure = { code ->
                Log.w(TAG, "Unterbrechen: OSTT-Fehler $code")
                done("")
            }).also {
                it.start()
                it.write(request.samples)
                it.finish()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unterbrechen: OSTT nicht nutzbar", e)
            done("")
        }
    }

    fun close() {
        if (closed) return
        closed = true
        next = null
        session?.cancel()
        session = null
        // Verzögert: Mit der letzten Verbindung beendet OSTT seinen Dienst und träfe damit die
        // Aufnahme, die gleich nach dem Unterbrechen beginnt.
        Handler(Looper.getMainLooper()).postDelayed({ recognizer.destroy() }, 5_000)
    }

    private companion object {
        const val TAG = "HermiVoice"
    }
}

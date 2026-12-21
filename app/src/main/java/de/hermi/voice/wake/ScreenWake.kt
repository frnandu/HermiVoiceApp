package de.hermi.voice.wake

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * Hält den Bildschirm während einer freihändigen Nachricht an (und schaltet ihn dafür ein).
 *
 * Bei ausgeschaltetem Bildschirm sperrt Android OSTT auf die langsamsten Kerne: Der Text
 * kommt dann erst rund 10 s nach Sprechende statt nach höchstens 1 s. Von außen lässt sich
 * das nur über den Bildschirm ändern.
 */
class ScreenWake(context: Context) {

    private val power = context.getSystemService(PowerManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    // Für ein Aufwecken ohne eigenes Fenster (App im Hintergrund) gibt es keinen Ersatz.
    // BRIGHT statt DIM: Der Bildschirm bleibt beim Vorlesen hell statt abzudunkeln.
    @Suppress("DEPRECATION")
    private val lock = power.newWakeLock(
        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
        "HermiVoice:screen"
    ).apply { setReferenceCounted(false) }

    fun acquire(ms: Long = MAX_MS) {
        try {
            lock.acquire(ms)
            main.postDelayed({
                if (lock.isHeld && !power.isInteractive) Log.w("HermiVoice", "Android schaltet den Bildschirm nicht ein")
            }, 1_000L)
        } catch (e: Exception) {
            Log.w("HermiVoice", "Bildschirm nicht einschaltbar", e)
        }
    }

    fun release() {
        if (lock.isHeld) lock.release()
    }

    private companion object {
        /** Notbremse: längste Aufnahme (120 s) plus Erkennung. */
        const val MAX_MS = 150_000L
    }
}

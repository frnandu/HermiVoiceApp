package de.hermi.voice.wake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import de.hermi.voice.MainActivity
import de.hermi.voice.R
import de.hermi.voice.config.AppConfig

/**
 * Freihändiger Modus: hört auch im Hintergrund und bei ausgeschaltetem Bildschirm auf
 * die Aktivierungswörter. Als Mikrofon-Vordergrunddienst hält er zugleich den Prozess
 * samt [MainActivity] am Leben, die Aufnahme, Senden und Vorlesen übernimmt.
 *
 * Android erlaubt den Start nur, solange die App sichtbar ist. Alle Methoden des
 * Companions gehören auf den Main-Thread, dort kommen auch die Callbacks an.
 */
class WakeWordService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var listener: WakeWordListener? = null
    private var phrases: List<String> = emptyList()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TURN_OFF) {
            AppConfig(this).handsFree = false
            stopSelf()
            onTurnedOff?.invoke()
            return START_NOT_STICKY
        }
        val configured = WakePhrases.parse(AppConfig(this).wakePhrases)
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(configured),
                if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            )
        } catch (e: Exception) {
            Log.e(TAG, "Freihändiger Modus nicht startbar", e)
            stopSelf()
            return START_NOT_STICKY
        }
        starting = false
        if (stopRequested) {
            stopSelf()
            return START_NOT_STICKY
        }
        current = this
        if (wakeLock == null) {
            // Ohne WakeLock schläft die CPU bei ausgeschaltetem Bildschirm ein.
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hermi:wake").apply { acquire() }
        }
        if (listener == null || configured != phrases) {
            phrases = configured
            listener?.release()
            listener = WakeWordListener(
                applicationContext, configured,
                onWake = { main.post { if (current === this) onWake?.invoke() } },
                onUnusable = { main.post { if (current === this) onUnusable?.invoke() } }
            ).also { it.listening = wanted }
        }
        // Nicht STICKY: Aus dem Hintergrund dürfte er das Mikrofon nicht öffnen.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (current === this) current = null
        listener?.release()
        listener = null
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun notification(phrases: List<String>): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.wake_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        val turnOff = PendingIntent.getService(
            this, 2, Intent(this, WakeWordService::class.java).setAction(ACTION_TURN_OFF), flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hearing)
            .setContentTitle(getString(R.string.wake_notification_title))
            .setContentText(getString(R.string.wake_say, phrases.joinToString(" / ")))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.wake_turn_off), turnOff)
            .build()
    }

    companion object {
        private const val TAG = "HermiVoice"
        private const val CHANNEL_ID = "hermi_wake_word"
        private const val NOTIFICATION_ID = 1003
        private const val ACTION_TURN_OFF = "de.hermi.voice.action.WAKE_OFF"

        private var current: WakeWordService? = null
        private var wanted = false
        /** Start angefordert, onStartCommand steht noch aus. */
        private var starting = false
        private var stopRequested = false

        var onWake: (() -> Unit)? = null
        /** Modus über die Benachrichtigung ausgeschaltet. */
        var onTurnedOff: (() -> Unit)? = null
        /** Aktivierungswörter unbekannt oder Modell nicht ladbar. */
        var onUnusable: (() -> Unit)? = null

        val isRunning: Boolean get() = current != null

        /** Startet den Modus bzw. übernimmt geänderte Aktivierungswörter. */
        fun start(context: Context) {
            stopRequested = false
            try {
                context.startForegroundService(Intent(context, WakeWordService::class.java))
                starting = true
            } catch (e: Exception) {
                Log.e(TAG, "Freihändiger Modus nicht startbar", e)
            }
        }

        fun stop(context: Context) {
            // Android beendet die App, wenn ein angeforderter Vordergrunddienst stoppt,
            // bevor er startForeground() aufrufen konnte.
            if (starting) stopRequested = true
            else context.stopService(Intent(context, WakeWordService::class.java))
        }

        /** false, solange die App aufnimmt, antwortet oder spricht. */
        fun setListening(listening: Boolean) {
            wanted = listening
            current?.listener?.listening = listening
        }
    }
}

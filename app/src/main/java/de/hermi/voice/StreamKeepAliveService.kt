package de.hermi.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Foreground-Service, der den Prozess am Leben hält, solange eine Streaming-
 * Antwort läuft. Ohne ihn friert Android die App beim Wechsel in den Hintergrund
 * ein bzw. kappt die Verbindung (Cached-Apps-Freezer/Doze) — der Stream bricht ab.
 *
 * Der Stream-Thread selbst bleibt in der MainActivity; der Service hält nur den
 * Prozess (Foreground-Priorität + Partial-WakeLock) und zeigt die eine, stille
 * Status-Benachrichtigung des Gesprächs:
 *  - Hört zu / Erkenne Sprache: normale Benachrichtigung mit dem erkannten Text.
 *  - Antwort: Medienkarte (MediaStyle + MediaSession), deren Stopp-/Abbrechen-
 *    Knöpfe ohne Aufklappen sichtbar sind. Der vorgelesene Satz läuft zeilenweise
 *    durch: Titel = die gerade gesprochene Zeile, Untertitel = der Rest des Satzes.
 */
class StreamKeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val safetyStop = Runnable { stopSelf() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            // Wie der Stopp-Button im Chat: sauberer Nutzer-Abbruch.
            cancelHandler?.invoke()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP_TTS) {
            // Stopp-Button der Benachrichtigung: laufendes Vorlesen verstummen lassen.
            stopTtsHandler?.invoke()
            return START_NOT_STICKY
        }
        try {
            startForeground(
                NOTIFICATION_ID, buildNotification(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            isRunning = true
        } catch (_: Exception) {
            // Start nicht erlaubt (z. B. aus dem Hintergrund): Stream läuft ohne Service weiter.
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hermi:stream")?.apply {
                setReferenceCounted(false)
                acquire(MAX_RUNTIME_MS)
            }
        }
        // Sicherheitsnetz: Bleibt der Stop aus (Thread-Fehler), beendet sich der Service selbst.
        handler.removeCallbacks(safetyStop)
        handler.postDelayed(safetyStop, MAX_RUNTIME_MS)
        return START_NOT_STICKY
    }

    /** Android 15+: dataSync-Services haben ein Laufzeitlimit; dann sauber beenden. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(safetyStop)
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        isRunning = false
        super.onDestroy()
    }

    /**
     * Alle Zustände und Aufrufe laufen auf dem Main-Thread (Aufrufer: MainActivity,
     * SpeechOutput-Callbacks). Ausnahme: [updateRecognizedText] kommt auch vom
     * Audio-Thread und postet sich deshalb selbst.
     */
    companion object {
        private const val CHANNEL_ID = "hermi_stream_active"
        private const val NOTIFICATION_ID = 1002
        private const val ACTION_CANCEL = "de.hermi.voice.action.CANCEL_STREAM"
        private const val ACTION_STOP_TTS = "de.hermi.voice.action.STOP_TTS"
        /** Obergrenze: größte Stream-Grenze (15 min) + First-Token + Puffer. */
        private const val MAX_RUNTIME_MS = 20 * 60 * 1000L

        /** Zeichen je Titelzeile der Medienkarte (große Schrift, eine Zeile). Wird die
         *  Zeile auf dem Gerät abgeschnitten: kleiner; bleibt Platz frei: größer. */
        private const val LINE_CHARS = 30
        /** Nur ohne Wortmarken der Engine: geschätzte Sprechdauer je Zeichen. */
        private const val ESTIMATE_MS_PER_CHAR = 75L
        private const val ESTIMATE_TICK_MS = 250L

        private val main = Handler(Looper.getMainLooper())

        /** Wird von der MainActivity gesetzt (Abbruch wie Stopp-Button). */
        @Volatile var cancelHandler: (() -> Unit)? = null

        /** Wird von der MainActivity gesetzt: Stopp-Button beendet das Vorlesen. */
        @Volatile var stopTtsHandler: (() -> Unit)? = null

        /** true, solange der Foreground-Service läuft. */
        @Volatile private var isRunning = false

        /** true, solange eine Status-Benachrichtigung gezeigt wird (auch ohne FGS). */
        private var statusVisible = false

        /** Application-Context für Neuposts aus dem Schätz-Takt (kein Activity-Leak). */
        private var appContext: Context? = null

        // Normale Benachrichtigung (Hören/Erkennen).
        private var plainTitleRes: Int = R.string.notif_state_listening
        private var plainText: String? = null

        // Medienkarte (Antwort). Titel/Untertitel sind die EINZIGE Quelle für
        // MediaMetadata UND Notification-Text, damit jedes Rendern gleich aussieht.
        private var mediaMode = false
        private var session: MediaSessionCompat? = null
        private var cardTitle = ""
        private var cardSubtitle = ""

        // Zeilenweise Anzeige des gerade gesprochenen Stücks.
        private var sentence = ""
        private var lines: List<IntRange> = emptyList()
        private var cursor = 0
        private var exactTiming = false
        private var sentenceStartMs = 0L

        private val estimateTick = object : Runnable {
            override fun run() {
                if (!mediaMode || sentence.isEmpty() || exactTiming) return
                val elapsed = System.currentTimeMillis() - sentenceStartMs
                val estimate = (elapsed / ESTIMATE_MS_PER_CHAR).toInt()
                    .coerceAtMost(sentence.length - 1)
                if (estimate > cursor) {
                    cursor = estimate
                    renderLine()
                }
                main.postDelayed(this, ESTIMATE_TICK_MS)
            }
        }

        // ── Öffentliche Zustandswechsel ──────────────────────────────────

        /** „Hört zu …“ mit (später) erkanntem Zwischentext. */
        fun showListening(context: Context) = showPlain(context, R.string.notif_state_listening)

        /** „Erkenne Sprache …“. */
        fun showRecognizing(context: Context) = showPlain(context, R.string.notif_state_recognizing)

        /** Erkannten Zwischentext zeigen (auch vom Audio-Thread aufrufbar). */
        fun updateRecognizedText(context: Context, text: String) {
            val app = context.applicationContext
            main.post {
                if (!statusVisible || mediaMode) return@post
                plainText = text
                post(app)
            }
        }

        /**
         * Antwort-Phase beginnt: Medienkarte für die GESAMTE Antwort (inkl. Vorlesen).
         * Bis der erste Satz zu hören ist, steht der Antwort-Status im Titel.
         */
        fun showResponding(context: Context) {
            val app = context.applicationContext
            mediaMode = true
            clearSentence()
            setCard(app, app.getString(R.string.stream_notification_title), "")
            show(app)
        }

        /** Fortschritt des Vorlesens (von SpeechOutput, Main-Thread). */
        fun onSpeechProgress(context: Context, text: String, char: Int, exact: Boolean) {
            if (!mediaMode || text.isBlank()) return
            if (text != sentence) {
                sentence = text
                lines = splitStatusLines(text, LINE_CHARS)
                cursor = 0
                exactTiming = false
                sentenceStartMs = System.currentTimeMillis()
                main.removeCallbacks(estimateTick)
                main.postDelayed(estimateTick, ESTIMATE_TICK_MS)
            }
            if (exact) {
                exactTiming = true
                main.removeCallbacks(estimateTick)
            }
            // Nie rückwärts (eine späte „Stück beginnt“-Meldung nach Wortmarken).
            if (char > cursor) cursor = char
            renderLine(context.applicationContext)
        }

        /** Alles beendet: Benachrichtigung entfernen, Service stoppen. */
        fun stop(context: Context) {
            cancelHandler = null
            stopTtsHandler = null
            statusVisible = false
            leaveMediaMode()
            plainText = null
            // Falls die Benachrichtigung ohne FGS läuft (Hintergrund-Fallback),
            // muss sie hier explizit verschwinden.
            try { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) } catch (_: Exception) {}
            try {
                context.stopService(Intent(context, StreamKeepAliveService::class.java))
            } catch (_: Exception) {}
        }

        // ── Intern ───────────────────────────────────────────────────────

        private fun showPlain(context: Context, titleRes: Int) {
            val app = context.applicationContext
            leaveMediaMode()
            plainTitleRes = titleRes
            plainText = null
            show(app)
        }

        private fun leaveMediaMode() {
            mediaMode = false
            clearSentence()
            session?.release()
            session = null
            cardTitle = ""
            cardSubtitle = ""
        }

        private fun clearSentence() {
            main.removeCallbacks(estimateTick)
            sentence = ""
            lines = emptyList()
            cursor = 0
            exactTiming = false
        }

        /** Sichtbar machen: Service starten bzw. vorhandene Benachrichtigung ersetzen. */
        private fun show(app: Context) {
            appContext = app
            statusVisible = true
            if (isRunning) {
                post(app)
                return
            }
            try {
                app.startForegroundService(Intent(app, StreamKeepAliveService::class.java))
            } catch (_: Exception) {
                // Hintergrundstart nicht erlaubt (z. B. freihändig über den
                // Wake-Word-Dienst): gleiche Benachrichtigung ohne FGS zeigen.
                post(app)
            }
        }

        private fun post(app: Context) {
            try {
                NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, buildNotification(app))
            } catch (_: SecurityException) {
                // Benachrichtigungs-Berechtigung entzogen: still überspringen.
            }
        }

        /** Zeile mit dem gerade gesprochenen Wort in den Titel, Rest darunter. */
        private fun renderLine(app: Context? = null) {
            if (lines.isEmpty()) return
            val index = lines.indexOfFirst { cursor <= it.last }.let { if (it < 0) lines.lastIndex else it }
            val line = lines[index]
            val title = sentence.substring(line.first, line.last + 1).trim()
            val rest = sentence.substring(line.last + 1).trim()
            setCard(app, title, rest)
        }

        /**
         * Medienkarte aktualisieren — nur wenn sich wirklich etwas ändert.
         * Die System-UI liest Titel/Untertitel aus der Session nur, wenn die
         * Benachrichtigung (neu) gepostet wird; eine reine Metadata-Änderung zeichnet
         * die Karte nicht neu. Deshalb: erst Metadata setzen, dann dieselbe
         * Benachrichtigung neu posten (wie Musik-Apps beim Titelwechsel).
         */
        private fun setCard(context: Context?, title: String, subtitle: String) {
            if (title == cardTitle && subtitle == cardSubtitle && session != null) return
            cardTitle = title
            cardSubtitle = subtitle
            val app = context?.applicationContext ?: appContext ?: return
            val s = session ?: createSession(app)
            s.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                    .build()
            )
            if (statusVisible && mediaMode) post(app)
        }

        private fun buildNotification(context: Context): Notification {
            createChannel(context)
            val openApp = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancel = PendingIntent.getService(
                context, 1,
                Intent(context, StreamKeepAliveService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openApp)
            val s = if (mediaMode) session ?: createSession(context) else null
            if (s != null) {
                val stopTts = PendingIntent.getService(
                    context, 2,
                    Intent(context, StreamKeepAliveService::class.java).setAction(ACTION_STOP_TTS),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.setContentTitle(cardTitle)
                    .setContentText(cardSubtitle)
                    .addAction(R.drawable.ic_notif_stop_reading, context.getString(R.string.notif_stop_reading), stopTts)
                    .addAction(R.drawable.ic_notif_cancel, context.getString(R.string.stream_notification_cancel), cancel)
                    .setStyle(
                        androidx.media.app.NotificationCompat.MediaStyle()
                            .setMediaSession(s.sessionToken)
                            .setShowActionsInCompactView(0, 1)
                    )
            } else {
                builder.setContentTitle(context.getString(plainTitleRes))
                    .addAction(0, context.getString(R.string.stream_notification_cancel), cancel)
                plainText?.takeIf { it.isNotBlank() }?.let { text ->
                    builder.setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                }
            }
            return builder.build()
        }

        /**
         * MediaSession nur für die Medienkarte (kein echter Player). Android 13+
         * nimmt Titel/Untertitel aus der MediaMetadata und die Knöpfe aus den
         * CustomActions des PlaybackState.
         */
        private fun createSession(context: Context): MediaSessionCompat {
            val app = context.applicationContext
            return MediaSessionCompat(app, "hermi_status").apply {
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onCustomAction(action: String?, extras: Bundle?) {
                        when (action) {
                            ACTION_STOP_TTS -> stopTtsHandler?.invoke()
                            ACTION_CANCEL -> cancelHandler?.invoke()
                        }
                    }
                })
                setPlaybackState(
                    PlaybackStateCompat.Builder()
                        .setState(PlaybackStateCompat.STATE_PLAYING, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
                        .setActions(0)
                        .addCustomAction(
                            PlaybackStateCompat.CustomAction.Builder(
                                ACTION_STOP_TTS, app.getString(R.string.notif_stop_reading),
                                R.drawable.ic_notif_stop_reading
                            ).build()
                        )
                        .addCustomAction(
                            PlaybackStateCompat.CustomAction.Builder(
                                ACTION_CANCEL, app.getString(R.string.stream_notification_cancel),
                                R.drawable.ic_notif_cancel
                            ).build()
                        )
                        .build()
                )
                // Metadata VOR dem ersten Posten setzen, sonst zeigt die Karte den App-Namen.
                setMetadata(
                    MediaMetadataCompat.Builder()
                        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, cardTitle)
                        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, cardSubtitle)
                        .build()
                )
                isActive = true
                session = this
            }
        }

        private fun createChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.stream_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }
}

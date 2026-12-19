package de.hermi.voice.wake

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** Kurze Signaltöne des freihändigen Modus, auch ohne Blick aufs Display unterscheidbar. */
enum class Chime(val durationMs: Int, private vararg val notes: Double) {

    /** „Ich höre zu“: aufsteigend. */
    LISTENING(180, 660.0, 990.0),
    /** „Verstanden und gesendet“: ein kurzer heller Ton. */
    SENT(90, 1320.0),
    /** „Nichts verstanden“: absteigend und länger. */
    NOT_HEARD(300, 520.0, 350.0),
    /** „Vorlesen beendet, nichts gesendet“: zweimal derselbe kurze Ton. */
    STOPPED(180, 660.0, 660.0);

    private val samples: ShortArray by lazy {
        val perNote = RATE * durationMs / 1000 / notes.size
        ShortArray(perNote * notes.size) { i ->
            val t = i % perNote
            // Weich ein- und ausblenden, sonst knackt es.
            val fade = min(1.0, min(t, perNote - t) / (RATE * 0.008))
            (sin(2 * PI * notes[i / perNote] * t / RATE) * fade * 0.35 * Short.MAX_VALUE).toInt().toShort()
        }
    }

    fun play() {
        Log.i(TAG, "Signalton $name")
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            Handler(Looper.getMainLooper()).postDelayed({ track.release() }, durationMs + 500L)
        } catch (e: Exception) {
            Log.w(TAG, "Signalton nicht abspielbar", e)
        }
    }

    private companion object {
        const val TAG = "HermiVoice"
        const val RATE = 24_000
    }
}

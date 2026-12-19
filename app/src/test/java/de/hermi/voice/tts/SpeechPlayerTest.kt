package de.hermi.voice.tts

import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack

/** Spielt in Echtzeit aus einem Puffer von 0,2 s; pause() hält die Position an. */
@Implements(AudioTrack::class)
class RealTimeTrack : ShadowAudioTrack() {
    private var written = 0
    private var played = 0.0
    private var since = 0L

    private fun advance() {
        val now = System.nanoTime()
        if (since != 0L) played = minOf(written.toDouble(), played + (now - since) * 16_000 / 1e9)
        if (since != 0L) since = now
    }

    @Implementation
    public override fun play() { since = System.nanoTime() }

    @Implementation
    fun pause() { advance(); since = 0 }

    @Implementation
    fun write(data: ShortArray, offset: Int, size: Int, mode: Int): Int {
        advance()
        val count = minOf(size, 3_200 - (written - played.toInt()))
        written += count
        return count
    }

    @Implementation
    public override fun getPlaybackHeadPosition(): Int { advance(); return played.toInt() }
}

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [RealTimeTrack::class])
class SpeechPlayerTest {

    private val events = LinkedBlockingQueue<String>()
    private val player = SpeechPlayer({ events += "audible $it" }, { events += "ended $it" })
    private val sound = ByteArray(8_000) { (it % 7).toByte() }

    private fun next(): String? = events.poll(3, TimeUnit.SECONDS)
    private fun add(id: String) {
        player.begin(id, 16_000, AudioFormat.ENCODING_PCM_16BIT, 1)
        player.append(id, sound)
        player.end(id)
    }

    @After
    fun release() = player.release()

    @Test
    fun playsPiecesInOrder() {
        player.expect("1/0")
        player.expect("1/1")
        add("1/0")
        add("1/1")
        val order = List(4) { next() }
        assertEquals("audible 1/0", order.first())
        assertEquals("ended 1/1", order.last())
        assertEquals(setOf("ended 1/0", "audible 1/1"), order.subList(1, 3).toSet())
    }

    @Test
    fun pieceWithoutAudioStillEnds() {
        player.expect("1/0")
        player.end("1/0")
        assertEquals("ended 1/0", next())
    }

    @Test
    fun pauseHoldsAndResumeContinues() {
        player.expect("1/0")
        add("1/0") // 0,25 s
        assertEquals("audible 1/0", next())
        player.pause()
        assertNull(events.poll(600, TimeUnit.MILLISECONDS))
        player.resume()
        assertEquals("ended 1/0", next())
    }

    @Test
    fun stoppedPiecesStaySilent() {
        player.pause()
        player.expect("1/0")
        add("1/0")
        player.stop()
        player.append("1/0", sound)
        player.expect("2/0")
        add("2/0")
        assertEquals("audible 2/0", next())
        assertEquals("ended 2/0", next())
    }

    @Test
    fun convertsFormats() {
        val floats = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        floats.putFloat(1f).putFloat(0f).putFloat(-2f).putFloat(-1f)
        assertArrayEquals(
            shortArrayOf(16383, -32767), SpeechPlayer.toMono(floats.array(), AudioFormat.ENCODING_PCM_FLOAT, 2)
        )
        assertArrayEquals(
            shortArrayOf(0, 32512), SpeechPlayer.toMono(byteArrayOf(-128, -1), AudioFormat.ENCODING_PCM_8BIT, 1)
        )
    }
}

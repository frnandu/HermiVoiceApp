package de.hermi.voice.audio

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoFilterTest {

    private fun tone(hertz: Int, level: Float, from: Int = 0) =
        FloatArray(64_000) { if (it < from) 0f else (level * sin(2 * PI * hertz * it / 16_000)).toFloat() }

    private fun level(x: List<Float>) = sqrt(x.map { it * it }.average()).toFloat()

    @Test
    fun removesTheEchoAndKeepsTheUser() {
        val played = tone(500, 0.5f)
        val user = tone(1_500, 0.03f, from = 56_000)
        // 20 ms später und zehnmal leiser am Mikrofon.
        val mic = FloatArray(played.size) { 0.1f * (played.getOrNull(it - 320) ?: 0f) + user[it] }
        val clean = EchoFilter.clean(mic, played, keep = 16_000).toList()
        assertTrue("Echo ${level(clean.take(7_000))}", level(clean.take(7_000)) < 0.1f * level(mic.take(7_000)))
        val kept = level(clean.takeLast(6_000)) / level(user.takeLast(6_000))
        assertTrue("Nutzer $kept", kept in 0.8f..1.2f)
    }

    @Test
    fun changesNothingWithoutPlayback() {
        val mic = tone(440, 0.1f)
        assertArrayEquals(
            mic.takeLast(8_000).toFloatArray(), EchoFilter.clean(mic, FloatArray(mic.size), keep = 8_000), 1e-3f
        )
    }
}

package de.hermi.voice.audio

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoCancellerTest {

    private val random = Random(1)
    private val delay = 3_500

    /** Rauschen mit Silbenrhythmus und wie Sprache mit mehr Tiefen als Höhen. */
    private fun voice(seconds: Int): FloatArray {
        var last = 0.0
        return FloatArray(seconds * 16_000) {
            last = 0.9 * last + random.nextGaussian() * 0.04 * (if (it / 3_200 % 3 == 2) 0.05 else 1.0)
            last.toFloat()
        }
    }

    private fun pcm(samples: FloatArray) = ByteArray(samples.size * 2).also { bytes ->
        samples.forEachIndexed { i, f ->
            val v = (f * 32767).toInt()
            bytes[2 * i] = v.toByte()
            bytes[2 * i + 1] = (v shr 8).toByte()
        }
    }

    private fun energy(a: FloatArray, from: Int, to: Int) =
        (from until to).sumOf { (a[it] * a[it]).toDouble() }

    @Test
    fun removesOwnVoiceButKeepsTheUser() {
        val voice = voice(8)
        val reference = EchoReference().apply {
            begin("1/0", 16_000)
            append("1/0", pcm(voice))
            started("1/0", 0)
        }
        val user = FloatArray(voice.size) { if (it in 96_000 until 104_000) (random.nextGaussian() * 0.04).toFloat() else 0f }
        val mic = FloatArray(voice.size) { t ->
            fun v(i: Int) = voice.getOrElse(i) { 0f }
            user[t] + 0.5f * v(t - delay) - 0.2f * v(t - delay - 9) + 0.1f * v(t - delay - 200)
        }

        val canceller = EchoCanceller(reference)
        val out = FloatArray(mic.size)
        for (at in 0 until mic.size / 1_536 * 1_536 step 1_536) {
            canceller.process(mic.copyOfRange(at, at + 1_536), at.toLong()).copyInto(out, at)
        }

        assertTrue(canceller.ready)
        assertEquals(delay.toFloat(), canceller.delay!!.toFloat(), 30f)
        // Vor dem Nutzer: mindestens 15 dB weniger Echo.
        assertTrue(energy(out, 64_000, 96_000) < 0.03 * energy(mic, 64_000, 96_000))
        // Der Nutzer bleibt erhalten.
        val rest = FloatArray(out.size) { out[it] - user[it] }
        assertTrue(energy(rest, 96_000, 104_000) < 0.5 * energy(user, 96_000, 104_000))
    }

    @Test
    fun referenceConvertsSampleRateAndEndsWithStop() {
        val reference = EchoReference()
        reference.begin("1/0", 8_000)
        reference.append("1/0", pcm(FloatArray(8_000) { 0.5f }))
        reference.started("1/0", 1_000)
        val out = FloatArray(16_000)
        reference.read(1_000, out)
        assertEquals(0.5f, out[100], 0.01f)
        assertEquals(0.5f, out[15_900], 0.01f)

        reference.stopped(5_000)
        reference.read(1_000, out)
        assertEquals(0.5f, out[3_900], 0.01f)
        assertEquals(0f, out[4_100], 0f)
    }
}

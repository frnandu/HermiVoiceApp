package de.hermi.voice.audio

import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoCancellerTest {

    private val random = Random(1)
    private val seconds = 12
    private val played = FloatArray(16_000 * seconds + EchoCanceller.LOOKAHEAD) { 0.2f * random.nextGaussian().toFloat() }

    /** Direkter Weg nach [delay] Samples und ein Nachhall. */
    private fun echo(at: Int, delay: Int) =
        0.4f * (played.getOrNull(at - delay) ?: 0f) - 0.2f * (played.getOrNull(at - delay - 230) ?: 0f)

    private fun level(x: List<Float>) = sqrt(x.map { it * it }.average()).toFloat()

    private fun run(canceller: EchoCanceller, mic: FloatArray): List<Float> =
        (0 until mic.size / 512).flatMap { w ->
            canceller.process(
                mic.copyOfRange(w * 512, w * 512 + 512),
                FloatArray(512) { played[w * 512 + it + EchoCanceller.LOOKAHEAD] }
            ).toList()
        }

    @Test
    fun removesOwnVoiceButKeepsAQuieterUser() {
        val user = FloatArray(16_000 * seconds) {
            if (it / 16_000 < 8) 0f else (0.03 * sin(2 * PI * 700 * it / 16_000)).toFloat()
        }
        val mic = FloatArray(user.size) { echo(it, 300) + user[it] }
        val out = run(EchoCanceller(), mic)
        val rest = level(out.subList(16_000 * 6, 16_000 * 8)) / level(mic.toList().subList(16_000 * 6, 16_000 * 8))
        assertTrue("Rest $rest", rest < 0.05f)
        val spoken = 16_000 * 10 until 16_000 * 11
        val wrong = level(spoken.map { out[it] - user[it] })
        assertTrue("Fehler $wrong", wrong < 0.01f)
    }

    /** Zwischen zwei Antworten kann sich die Verzögerung etwas ändern. */
    @Test
    fun findsBackAfterATimeShift() {
        val half = 16_000 * seconds / 2
        val mic = FloatArray(half * 2) { echo(it, if (it < half) 300 else 420) }
        val canceller = EchoCanceller()
        run(canceller, mic.copyOf(half / 512 * 512))
        canceller.readjust()
        val from = half / 512 * 512
        var rest = emptyList<Float>()
        for (w in from / 512 until mic.size / 512) {
            rest = canceller.process(
                mic.copyOfRange(w * 512, w * 512 + 512),
                FloatArray(512) { played[w * 512 + it + EchoCanceller.LOOKAHEAD] }
            ).toList()
        }
        assertTrue("Rest ${level(rest)}", level(rest) < 0.05f * level(mic.takeLast(16_000)))
    }

    @Test
    fun changesNothingWithoutPlayback() {
        val mic = FloatArray(512) { sin(it * 0.3f) * 0.1f }
        assertArrayEquals(mic, EchoCanceller().process(mic, FloatArray(512)), 1e-6f)
    }
}

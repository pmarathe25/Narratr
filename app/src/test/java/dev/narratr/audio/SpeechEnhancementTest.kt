package dev.narratr.audio

import dev.narratr.data.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class SpeechEnhancementTest {
    @Test fun autoRequiresRepeatedBroadbandNoiseAboveTheResidualFloor() {
        val frames = 2L * SAMPLE_RATE
        fun mix(calibrated: Boolean = false, sample: (Long) -> Float): Float =
            automaticSpeechIsolationMix(frames, calibrated) { start, samples ->
                for (index in samples.indices) samples[index] = sample(start + index)
            }

        val random = Random(6)
        val noise = FloatArray(frames.toInt()) { random.nextFloat() * 2f - 1f }
        assertEquals(0f, mix { 0.0002f * noise[it.toInt()] }, 0f)
        assertEquals(0f, mix { 0.05f * sin(2.0 * PI * 120 * it / SAMPLE_RATE).toFloat() }, 0f)
        assertEquals(0f, mix { if (it < ROOM_PROBE_FRAMES) 0.05f * noise[it.toInt()] else 0f }, 0f)
        val inferred = mix { 0.009f * noise[it.toInt()] }
        val calibrated = mix(calibrated = true) { 0.009f * noise[it.toInt()] }
        assertTrue(inferred > 0f && inferred < 0.80f)
        assertTrue(calibrated > 0f && calibrated < inferred)
        assertEquals(0.80f, mix { 0.08f * noise[it.toInt()] }, 1e-6f)
        assertEquals(0.55f, mix(calibrated = true) { 0.08f * noise[it.toInt()] }, 1e-6f)
    }
}

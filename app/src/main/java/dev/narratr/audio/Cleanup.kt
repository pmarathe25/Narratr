package dev.narratr.audio

import dev.narratr.data.SAMPLE_RATE
import kotlin.math.PI
import kotlin.math.sqrt

internal fun normalized(sample: Short): Float = sample / 32768f

internal fun pcm16(sample: Float): Short =
    (sample.coerceIn(-1f, 32767f / 32768f) * 32768f).let { Math.round(it).toShort() }

internal class RumbleFilter(hz: Double) {
    private val enabled = hz > 0
    private val w = 2 * PI * hz.coerceIn(0.0, 1000.0) / SAMPLE_RATE
    private val alpha = kotlin.math.sin(w) / sqrt(2.0)
    private val cos = kotlin.math.cos(w)
    private val b0 = (1 + cos) / (2 * (1 + alpha))
    private val b1 = -2 * b0
    private val filter = Biquad(b0, b1, b0, -2 * cos / (1 + alpha), (1 - alpha) / (1 + alpha))

    fun process(sample: Double): Double = if (enabled) filter.process(sample) else sample
}

internal class Biquad(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun process(input: Double): Double {
        val output = b0 * input + z1
        z1 = b1 * input - a1 * output + z2
        z2 = b2 * input - a2 * output
        return output
    }
}

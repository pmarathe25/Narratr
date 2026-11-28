package dev.narratr.audio

import dev.narratr.data.CleanupSettings
import dev.narratr.data.SAMPLE_RATE
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal fun normalized(sample: Short): Float = sample / 32768f

internal fun pcm16(sample: Float): Short =
    (sample.coerceIn(-1f, 32767f / 32768f) * 32768f).let { Math.round(it).toShort() }

/**
 * A three-band downward expander. A room-tone profile sets a separate threshold for
 * each band, so a fan concentrated in one band doesn't also gate the rest of the voice.
 */
internal class Cleanup(settings: CleanupSettings, roomFloor: DoubleArray?) {
    private val rumble = RumbleFilter(settings.rumbleHz)
    // Ease off in quiet rooms. Increase attenuation as the measured noise floor rises.
    private val fraction = if (settings.automatic) {
        val power = roomFloor?.sumOf { it * it } ?: 0.0
        val levelDb = 10 * log10(power.coerceAtLeast(1e-12))
        0.85 * ((levelDb + 65) / 30).coerceIn(0.0, 1.0)
    } else settings.noiseReduction
    private val bands = NoiseBands()
    private val envelope = DoubleArray(3)
    private val gain = DoubleArray(3) { 1.0 }
    private val noisePower = (roomFloor ?: doubleArrayOf(0.0016, 0.0012, 0.0008)).let { floor ->
        DoubleArray(3) { band -> max(floor[band] * floor[band], 1e-12) }
    }

    fun process(sample: Float): Float {
        val filtered = rumble.process(sample.toDouble())
        if (fraction == 0.0) return filtered.toFloat()
        bands.split(filtered)
        var output = 0.0
        for (band in 0..2) {
            val value = bands.values[band]
            val power = value * value
            val smooth = if (power > envelope[band]) 0.994 else 0.9993
            envelope[band] = smooth * envelope[band] + (1 - smooth) * power
            val floor = noisePower[band]
            val noiseShare = min(1.0, floor * 2.25 / max(floor, envelope[band]))
            val target = 1.0 - 0.94 * fraction * noiseShare
            val response = if (target > gain[band]) 0.985 else 0.9985
            gain[band] = response * gain[band] + (1 - response) * target
            output += value * gain[band]
        }
        return output.toFloat()
    }
}

internal class RoomToneMeasurement(rumbleHz: Double) {
    private val rumble = RumbleFilter(rumbleHz)
    private val bands = NoiseBands()
    private val squares = DoubleArray(3)
    private var count = 0L

    fun add(sample: Short) {
        bands.split(rumble.process(normalized(sample).toDouble()))
        for (band in 0..2) squares[band] += bands.values[band] * bands.values[band]
        count++
    }

    fun floor(): DoubleArray? = if (count == 0L) null else DoubleArray(3) {
        sqrt(squares[it] / count)
    }
}

private class NoiseBands {
    private val lowAmount = 1 - exp(-2 * PI * 350 / SAMPLE_RATE)
    private val highAmount = 1 - exp(-2 * PI * 2500 / SAMPLE_RATE)
    private var low = 0.0
    private var middle = 0.0
    val values = DoubleArray(3)

    fun split(sample: Double) {
        low += lowAmount * (sample - low)
        middle += highAmount * (sample - middle)
        values[0] = low
        values[1] = middle - low
        values[2] = sample - middle
    }
}

private class RumbleFilter(hz: Double) {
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

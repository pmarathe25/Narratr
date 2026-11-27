package dev.narratr.audio

import dev.narratr.data.SAMPLE_RATE
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

private const val TARGET_LUFS = -19.0
private const val CEILING_DBTP = -2.0
internal const val LIMIT_BLOCK = SAMPLE_RATE / 50

/** One measurement and gain setup for the assembled project, regardless of export splitting. */
@ConsistentCopyVisibility
data class MasteringProfile internal constructor(
    val sourceLufs: Double,
    val outputLufs: Double,
    val outputPeakDbtp: Double,
    internal val gain: Float,
    internal val useLimiter: Boolean,
    internal val correction: Float,
)

internal fun measureMastering(render: ((FloatArray, Int) -> Unit) -> Unit): MasteringProfile {
    val original = measure(render)
    val ceiling = amplitude(CEILING_DBTP - 0.02)
    if (!original.lufs.isFinite()) {
        val gain = if (original.peak > ceiling) ceiling / original.peak else 1.0
        return MasteringProfile(
            original.lufs, original.lufs, decibels(original.peak * gain), gain.toFloat(), false, 1f,
        )
    }
    var gainDb = TARGET_LUFS - original.lufs
    val initialGain = amplitude(gainDb)
    if (original.peak * initialGain <= ceiling) {
        return MasteringProfile(
            original.lufs, TARGET_LUFS, decibels(original.peak * initialGain), initialGain.toFloat(), false, 1f,
        )
    }
    var profile = MasteringProfile(original.lufs, TARGET_LUFS, CEILING_DBTP, initialGain.toFloat(), true, 1f)
    // Measure the time-varying limiter and compensate if limiting moves integrated loudness.
    // The final constant correction covers intersample peaks after changing limiter gain.
    for (attempt in 0..1) {
        val limited = measure { emit ->
            val limiter = MasteringStream(profile, emit)
            render(limiter::accept)
            limiter.finish()
        }
        val correction = if (limited.peak > ceiling) ceiling / limited.peak else 1.0
        val outputLufs = limited.lufs + decibels(correction)
        profile = profile.copy(
            outputLufs = outputLufs,
            outputPeakDbtp = decibels(limited.peak * correction),
            correction = correction.toFloat(),
        )
        if (!outputLufs.isFinite() || abs(TARGET_LUFS - outputLufs) <= 0.15 || attempt == 1) break
        gainDb += (TARGET_LUFS - outputLufs).coerceIn(-6.0, 6.0)
        profile = profile.copy(gain = amplitude(gainDb).toFloat(), correction = 1f)
    }
    return profile
}

private fun measure(render: ((FloatArray, Int) -> Unit) -> Unit): Measurement {
    val meter = LoudnessMeter()
    val peaks = TruePeakMeter()
    render { samples, count ->
        for (index in 0 until count) {
            val sample = samples[index].toDouble()
            meter.add(sample)
            peaks.add(sample)
        }
    }
    return Measurement(meter.integrated(), peaks.peak())
}

private data class Measurement(val lufs: Double, val peak: Double)

internal class MasteringStream(
    private val profile: MasteringProfile,
    private val emit: (FloatArray, Int) -> Unit,
) {
    private var next = FloatArray(LIMIT_BLOCK)
    private var pending = FloatArray(LIMIT_BLOCK)
    private var nextSize = 0
    private var pendingSize = 0
    private var nextPeak = 0f
    private var pendingGain = 1f
    private var previousGain = 1f
    private val limit = amplitude(CEILING_DBTP - 0.55).toFloat()

    fun accept(samples: FloatArray, count: Int) {
        if (!profile.useLimiter) {
            if (profile.gain != 1f) {
                for (index in 0 until count) samples[index] *= profile.gain
            }
            emit(samples, count)
            return
        }
        for (index in 0 until count) {
            val value = samples[index] * profile.gain
            next[nextSize++] = value
            nextPeak = maxOf(nextPeak, abs(value))
            if (nextSize == next.size) pushBlock()
        }
    }

    fun finish() {
        if (!profile.useLimiter) return
        if (nextSize > 0) pushBlock()
        emitPending(1f)
        pendingSize = 0
    }

    private fun pushBlock() {
        val nextGain = if (nextPeak > limit) limit / nextPeak else 1f
        emitPending(nextGain)
        previousGain = pendingGain
        pendingGain = nextGain
        val empty = pending
        pending = next
        next = empty
        pendingSize = nextSize
        nextSize = 0
        nextPeak = 0f
    }

    private fun emitPending(nextGain: Float) {
        if (pendingSize == 0) return
        val head = minOf(previousGain, pendingGain)
        val tail = minOf(nextGain, pendingGain)
        for (index in 0 until pendingSize) {
            val fraction = index.toFloat() / maxOf(1, pendingSize - 1)
            val gain = if (fraction < 0.5f) {
                head + fraction * 2 * (pendingGain - head)
            } else {
                pendingGain + (fraction * 2 - 1) * (tail - pendingGain)
            }
            pending[index] *= gain
        }
        emit(pending, pendingSize)
    }
}

/** BS.1770 mono K-weighting and absolute/relative gating, at 48 kHz. */
internal class LoudnessMeter {
    private val shelf = Biquad(
        1.53512485958697, -2.69169618940638, 1.19839281085285,
        -1.69065929318241, 0.73248077421585,
    )
    private val highPass = Biquad(
        1.0, -2.0, 1.0,
        -1.99004745483398, 0.99007225036621,
    )
    private val step = SAMPLE_RATE / 10
    private val steps = DoubleArray(4)
    private var stepIndex = 0
    private var stepsSeen = 0
    private var framesInStep = 0
    private var energy = 0.0
    // 0.01 LU bins bound memory even for multi-day recordings.
    private val bins = LongArray(14_001)
    private val sums = DoubleArray(bins.size)

    fun add(input: Double) {
        val weighted = highPass.process(shelf.process(input))
        energy += weighted * weighted
        framesInStep++
        if (framesInStep == step) {
            steps[stepIndex] = energy
            stepIndex = (stepIndex + 1) % steps.size
            stepsSeen = minOf(stepsSeen + 1, steps.size)
            if (stepsSeen == steps.size) {
                val power = steps.sum() / (step * steps.size)
                val loudness = lufs(power)
                if (loudness >= -70) {
                    val bin = ((loudness + 70) * 100).toInt().coerceAtMost(bins.lastIndex)
                    bins[bin]++
                    sums[bin] += power
                }
            }
            framesInStep = 0
            energy = 0.0
        }
    }

    fun integrated(): Double {
        if (stepsSeen < steps.size) {
            val frames = stepsSeen * step + framesInStep
            if (frames == 0) return Double.NEGATIVE_INFINITY
            val result = lufs((steps.sum() + energy) / frames)
            return if (result >= -70) result else Double.NEGATIVE_INFINITY
        }
        val count = bins.sum()
        if (count == 0L) return Double.NEGATIVE_INFINITY
        val relativeGate = lufs(sums.sum() / count) - 10
        val first = ((relativeGate + 70) * 100).toInt().coerceIn(0, bins.lastIndex)
        var gatedCount = 0L
        var gatedSum = 0.0
        for (bin in first..bins.lastIndex) {
            gatedCount += bins[bin]
            gatedSum += sums[bin]
        }
        return lufs(gatedSum / gatedCount)
    }

    private fun lufs(power: Double) = -0.691 + 10 * log10(power)
}

/** Four samples per frame, using a windowed sinc for the intersample phases. */
internal class TruePeakMeter {
    private val taps = 32
    private val block = 64
    private val samples = DoubleArray(taps - 1 + block)
    private val coefficients = Array(3) { phase ->
        val values = DoubleArray(taps) { tap ->
            val x = tap - (taps / 2 - 1) - (phase + 1) / 4.0
            val sinc = sin(PI * x) / (PI * x)
            val window = 0.5 + 0.5 * cos(2 * PI * x / taps)
            sinc * window
        }
        val sum = values.sum()
        for (index in values.indices) values[index] /= sum
        values
    }
    private val interpolationBound = coefficients.maxOf { phase -> phase.sumOf { abs(it) } }
    private var position = 0
    private var previousPeak = 0.0
    private var blockPeak = 0.0
    private var maximum = 0.0

    fun add(input: Double) {
        samples[taps - 1 + position++] = input
        blockPeak = maxOf(blockPeak, abs(input))
        if (position == block) finishBlock()
    }

    private fun finishBlock() {
        maximum = maxOf(maximum, blockPeak)
        // A quiet block cannot change the maximum even if its samples add in phase.
        if (maxOf(previousPeak, blockPeak) * interpolationBound > maximum) {
            for (start in 0 until position) {
                for (phase in coefficients) {
                    var interpolated = 0.0
                    for (tap in 0 until taps) interpolated += phase[tap] * samples[start + tap]
                    maximum = maxOf(maximum, abs(interpolated))
                }
            }
        }
        samples.copyInto(samples, 0, position, position + taps - 1)
        previousPeak = blockPeak
        blockPeak = 0.0
        position = 0
    }

    fun peak(): Double {
        // Let the final real frames pass through every interpolation phase.
        repeat(taps) { add(0.0) }
        if (position > 0) finishBlock()
        return maximum
    }
}

private fun amplitude(db: Double): Double = 10.0.pow(db / 20)
private fun decibels(amplitude: Double): Double = 20 * log10(amplitude)

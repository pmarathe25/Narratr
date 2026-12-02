package dev.narratr.audio

import dev.narratr.data.SAMPLE_RATE
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

private const val TONE_FFT_SIZE = 16384
private const val TONE_HOP = TONE_FFT_SIZE / 2
private val toneFft = NoiseFft(TONE_FFT_SIZE)
internal const val STEADY_TONE_RADIUS = 12288

@Serializable
internal data class SteadyTone(val radiansPerFrame: Double, val amplitude: Double)

/** Find narrow peaks that stay present at a similar level throughout room tone. */
internal fun findSteadyTones(samples: FloatArray, checkActive: () -> Unit): List<SteadyTone> {
    val count = 1 + (samples.size - TONE_FFT_SIZE) / TONE_HOP
    if (count < 4) return emptyList()
    return findSteadyTones(count, TONE_FFT_SIZE, 0.6f, checkActive) { frame, index ->
        samples[frame * TONE_HOP + index]
    }
}

/** Compare separated, corroborated pauses without concatenating their PCM. */
internal fun findSteadyTones(windows: List<FloatArray>, checkActive: () -> Unit): List<SteadyTone> {
    if (windows.size < 4) return emptyList()
    return findSteadyTones(windows.size, ROOM_PROBE_FRAMES, 0.75f, checkActive) { frame, index ->
        windows[frame][index]
    }
}

private fun findSteadyTones(
    count: Int,
    frames: Int,
    levelAgreement: Float,
    checkActive: () -> Unit,
    sample: (frame: Int, index: Int) -> Float,
): List<SteadyTone> {
    val real = FloatArray(TONE_FFT_SIZE)
    val imaginary = FloatArray(TONE_FFT_SIZE)
    val windowStep = TONE_FFT_SIZE / frames
    val spectra = Array(count) { frame ->
        checkActive()
        for (index in 0 until frames) real[index] = sample(frame, index) * toneFft.window[index * windowStep]
        if (frames < TONE_FFT_SIZE) real.fill(0f, frames)
        imaginary.fill(0f)
        toneFft.transform(real, imaginary, inverse = false)
        FloatArray(TONE_FFT_SIZE / 2 + 1) { bin ->
            sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin])
        }
    }
    val levels = FloatArray(count)
    val median = FloatArray(spectra[0].size) { bin ->
        for (frame in levels.indices) levels[frame] = spectra[frame][bin]
        levels.sort()
        (levels[levels.lastIndex / 2] + levels[levels.size / 2]) * 0.5f
    }
    val minimumPower = median.sumOf { (it * it).toDouble() } * 0.003
    val neighbors = FloatArray(18)
    val tones = mutableListOf<SteadyTone>()
    val firstBin = 13 // About 38 Hz at 48 kHz.
    val lastBin = 20_000 * TONE_FFT_SIZE / SAMPLE_RATE
    for (bin in firstBin..lastBin) {
        val peak = median[bin]
        if (peak <= median[bin - 1] || peak <= median[bin + 1] || peak * peak <= minimumPower) continue
        for (index in 0 until 9) {
            neighbors[index] = median[bin - 12 + index]
            neighbors[index + 9] = median[bin + 4 + index]
        }
        neighbors.sort()
        if (peak < 3f * (neighbors[8] + neighbors[9])) continue
        for (frame in levels.indices) {
            val bins = spectra[frame]
            levels[frame] = maxOf(bins[bin - 1], bins[bin], bins[bin + 1])
        }
        levels.sort()
        if (levels[levels.lastIndex / 5] < levelAgreement * levels[levels.lastIndex * 4 / 5]) continue

        // Interpolate the peak in log magnitude to resolve frequencies between FFT bins.
        val left = ln(median[bin - 1].toDouble().coerceAtLeast(1e-12))
        val middle = ln(peak.toDouble())
        val right = ln(median[bin + 1].toDouble().coerceAtLeast(1e-12))
        val offset = 0.5 * (left - right) / (left - 2 * middle + right)
        val amplitude = exp(middle - 0.25 * (left - right) * offset) * 4 / frames
        tones += SteadyTone(2 * PI * (bin + offset) / TONE_FFT_SIZE, amplitude)
    }
    return tones.sortedByDescending { it.amplitude }.take(8)
}

/** Fit the level and phase again for each pause before measuring the remaining broadband noise. */
internal fun quietWindowResidual(window: FloatArray, tones: List<SteadyTone>): FloatArray {
    val result = window.copyOf()
    val step = TONE_FFT_SIZE / window.size
    for (tone in tones) {
        val realStep = cos(tone.radiansPerFrame)
        val imaginaryStep = sin(tone.radiansPerFrame)
        var cosine = 1.0
        var sine = 0.0
        var real = 0.0
        var imaginary = 0.0
        for (index in window.indices) {
            val weighted = window[index] * toneFft.window[index * step]
            real += weighted * cosine
            imaginary += weighted * sine
            val nextCosine = cosine * realStep - sine * imaginaryStep
            sine = cosine * imaginaryStep + sine * realStep
            cosine = nextCosine
        }
        val scale = minOf(4.0 / window.size, 1.15 * tone.amplitude / sqrt(real * real + imaginary * imaginary))
        cosine = 1.0
        sine = 0.0
        for (index in window.indices) {
            result[index] -= ((real * cosine + imaginary * sine) * scale).toFloat()
            val nextCosine = cosine * realStep - sine * imaginaryStep
            sine = cosine * imaginaryStep + sine * realStep
            cosine = nextCosine
        }
    }
    return result
}

/**
 * Estimate each calibrated tone's current phase and level from a centered
 * triangular window in the recording. Limit subtraction to the calibrated
 * level so a coincident voice harmonic cannot drive the noise estimate.
 */
internal class SteadyToneRemoval(private val tones: List<SteadyTone>) {
    private val window = STEADY_TONE_RADIUS + 1
    private val inputReal = DoubleArray(window)
    private val inputImaginary = DoubleArray(window)
    private val averageReal = DoubleArray(window)
    private val averageImaginary = DoubleArray(window)
    private var correction = FloatArray(0)
    private var normalization = DoubleArray(0)

    fun remove(
        samples: FloatArray,
        validStart: Int,
        validEnd: Int,
        from: Int,
        to: Int,
        amount: Float,
        checkActive: () -> Unit,
    ) {
        val count = to - from
        if (count <= 0) return
        if (correction.size < count) {
            correction = FloatArray(count)
            normalization = DoubleArray(count)
        }
        correction.fill(0f, 0, count)
        val fullWeight = window.toDouble() * window
        for (index in 0 until count) {
            val frame = from + index
            val missingLeft = (validStart + STEADY_TONE_RADIUS - frame).coerceAtLeast(0)
            val missingRight = (frame + STEADY_TONE_RADIUS + 1 - validEnd).coerceAtLeast(0)
            val missingWeight = (missingLeft * (missingLeft + 1) + missingRight * (missingRight + 1)) * 0.5
            normalization[index] = 2 / maxOf(fullWeight - missingWeight, fullWeight * 0.5)
        }
        for (tone in tones) accumulate(samples, validStart, validEnd, from, to, tone, checkActive)
        for (index in 0 until count) samples[from + index] -= amount * correction[index]
    }

    private fun accumulate(
        samples: FloatArray, validStart: Int, validEnd: Int, from: Int, to: Int,
        tone: SteadyTone, checkActive: () -> Unit,
    ) {
        val phase = tone.radiansPerFrame
        val stepReal = cos(phase)
        val stepImaginary = sin(phase)
        val lagReal = cos(phase * STEADY_TONE_RADIUS)
        val lagImaginary = sin(phase * STEADY_TONE_RADIUS)
        val limit = 1.15 * tone.amplitude
        val limitSquared = limit * limit
        var cosine = 1.0
        var sine = 0.0
        var boxReal = 0.0
        var boxImaginary = 0.0
        var triangleReal = 0.0
        var triangleImaginary = 0.0
        var head = 0
        val begin = from - STEADY_TONE_RADIUS
        for (frame in begin until to + STEADY_TONE_RADIUS) {
            val position = frame - begin
            if ((position and 4095) == 0) checkActive()
            val sample = if (frame in validStart until validEnd) samples[frame].toDouble() else 0.0
            val real = sample * cosine
            val imaginary = sample * sine
            if (position >= window) {
                boxReal -= inputReal[head]
                boxImaginary -= inputImaginary[head]
                triangleReal -= averageReal[head]
                triangleImaginary -= averageImaginary[head]
            }
            inputReal[head] = real
            inputImaginary[head] = imaginary
            boxReal += real
            boxImaginary += imaginary
            averageReal[head] = boxReal
            averageImaginary[head] = boxImaginary
            triangleReal += boxReal
            triangleImaginary += boxImaginary
            if (++head == window) head = 0

            val index = frame - STEADY_TONE_RADIUS - from
            if (index >= 0) {
                val componentReal = triangleReal * normalization[index]
                val componentImaginary = triangleImaginary * normalization[index]
                val power = componentReal * componentReal + componentImaginary * componentImaginary
                val scale = if (power > limitSquared) limit / sqrt(power) else 1.0
                val delayedCosine = cosine * lagReal + sine * lagImaginary
                val delayedSine = sine * lagReal - cosine * lagImaginary
                correction[index] += ((componentReal * delayedCosine + componentImaginary * delayedSine) * scale).toFloat()
            }
            val nextCosine = cosine * stepReal - sine * stepImaginary
            sine = cosine * stepImaginary + sine * stepReal
            cosine = nextCosine
        }
    }
}

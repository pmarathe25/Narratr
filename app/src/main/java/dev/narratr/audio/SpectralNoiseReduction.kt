package dev.narratr.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val FFT_SIZE = 2048
private const val HOP = FFT_SIZE / 4
private const val BINS = FFT_SIZE / 2 + 1
private const val SMOOTH_RADIUS = 2
internal const val NOISE_PROFILE_GROUP = HOP * 24
internal const val ROOM_PROBE_FRAMES = HOP * 16
internal const val NOISE_RENDER_BLOCK = HOP * 64
private val noiseFft = NoiseFft(FFT_SIZE)

internal data class ToneBand(val bin: Int, val residualPower: Float)

internal class NoiseProfile(
    val power: FloatArray,
    private val inferred: Boolean,
    val tones: List<SteadyTone> = emptyList(),
    val referencePower: FloatArray = power,
    val toneBands: List<ToneBand> = emptyList(),
) {
    private val originalPower = referencePower.sum()

    fun automaticAmount(): Float {
        val levelDb = 10f * log10(originalPower.coerceAtLeast(1e-12f))
        val limit = if (inferred) 0.72f else 0.96f
        return limit * ((levelDb + 78f) / 16f).coerceIn(0f, 1f)
    }

    fun adjustedLevel(ratio: Float): NoiseProfile {
        val amplitude = sqrt(ratio).toDouble()
        return NoiseProfile(
            FloatArray(power.size) { power[it] * ratio },
            inferred,
            tones.map { it.copy(amplitude = it.amplitude * amplitude) },
            FloatArray(referencePower.size) { referencePower[it] * ratio },
            toneBands.map { it.copy(residualPower = it.residualPower * ratio) },
        )
    }

    fun withTones(residual: NoiseProfile, tones: List<SteadyTone>): NoiseProfile {
        // Allow a small residual for slight changes in a tone's level or frequency.
        val bands = tones.map { (it.radiansPerFrame * FFT_SIZE / (2 * PI)).roundToInt() }
            .distinct()
            .map { ToneBand(it, referencePower[it] * 0.05f) }
        return NoiseProfile(residual.power, inferred, tones, referencePower, bands)
    }
}

/** Take the median of short averaged spectra so a brief tap cannot dominate the profile. */
internal class NoiseProfileMeasurement(private val retainSteadyAudio: Boolean = false) {
    private data class SteadyWindow(val power: FloatArray, val samples: FloatArray?)

    private val spectrum = NoiseSpectrum()
    private val groups = mutableListOf<FloatArray>()
    private val steadyGroups = mutableListOf<SteadyWindow>()

    fun add(samples: FloatArray, count: Int, start: Int = 0) {
        if (count == 0) return
        val power = FloatArray(BINS)
        val frameLevels = FloatArray(1 + (count - FFT_SIZE).coerceAtLeast(0) / HOP)
        var frame = 0
        var offset = start
        val end = start + count
        var weight = 0f
        do {
            spectrum.analyze(samples, offset, start, end)
            var level = 0f
            for (bin in power.indices) {
                val binPower = spectrum.power[bin]
                power[bin] += binPower
                level += binPower
            }
            frameLevels[frame++] = level
            weight += spectrum.coverage
            offset += HOP
        } while (offset + FFT_SIZE <= end)
        if (weight == 0f) return
        for (bin in power.indices) power[bin] /= weight
        groups += power
        if (frameLevels.size >= 5) {
            // Vowels and consonants can match between windows while changing
            // substantially within each window. Steady room noise rarely does.
            frameLevels.sort()
            val low = frameLevels[frameLevels.lastIndex / 10]
            val high = frameLevels[frameLevels.lastIndex * 9 / 10]
            if (low > 1e-11f && high <= 1.8f * low) {
                val audio = if (retainSteadyAudio && count == ROOM_PROBE_FRAMES) samples.copyOfRange(start, end) else null
                steadyGroups += SteadyWindow(power, audio)
            }
        }
    }

    fun profile(inferred: Boolean): NoiseProfile? {
        if (groups.isEmpty()) return null
        val selected = if (inferred) groups.sortedBy { it.sum() }.take(maxOf(1, groups.size / 4)) else groups
        val power = medianSpectrum(selected)
        if (inferred) {
            // A take with continuous speech may have no noise-only window. Bound both
            // the total estimate and any individual peak picked up from speech.
            val scale = minOf(1f, 0.000025f / power.sum().coerceAtLeast(1e-12f))
            for (bin in power.indices) power[bin] = minOf(power[bin] * scale, 0.0000015f)
        }
        return NoiseProfile(power, inferred)
    }

    /** A repeatable noise floor in the gaps lets us avoid cutting a loud estimate down to the fallback cap. */
    fun confirmedQuietProfile(checkActive: () -> Unit = {}): NoiseProfile? {
        if (groups.size < 6 || steadyGroups.size < 3) return null
        val levels = groups.map { it.sum() }.sorted()
        val upperLevel = levels[levels.lastIndex * 3 / 4]
        val ordered = steadyGroups.map { it to it.power.sum() }.sortedBy { it.second }
        for ((reference, level) in ordered.take(ordered.size / 3)) {
            if (level < 1e-8f || upperLevel < level * 2f) continue
            val bands = bandLevels(reference.power)
            val tonal = bands.max() > level * 0.65f
            val consistent = ordered.mapNotNull { (window, windowLevel) ->
                val ratio = windowLevel / level
                if (ratio !in 0.72f..1.4f) return@mapNotNull null
                if (relativeDifference(bandLevels(window.power), bands, ratio, windowLevel) > 0.25) return@mapNotNull null
                val threshold = if (tonal) 0.34 else 0.62
                window.takeIf { relativeDifference(it.power, reference.power, ratio, windowLevel) <= threshold }
            }
            if (consistent.size >= 3) {
                val original = NoiseProfile(medianSpectrum(consistent.map { it.power }), inferred = true)
                val audio = consistent.mapNotNull { it.samples }
                val tones = findSteadyTones(audio, checkActive)
                if (tones.isEmpty()) return original
                val residual = NoiseProfileMeasurement()
                for (window in audio) {
                    checkActive()
                    residual.add(quietWindowResidual(window, tones), window.size)
                }
                return original.withTones(checkNotNull(residual.profile(inferred = false)), tones)
            }
        }
        return null
    }

    private fun medianSpectrum(spectra: List<FloatArray>): FloatArray {
        val values = FloatArray(spectra.size)
        return FloatArray(BINS) { bin ->
            for (index in values.indices) values[index] = spectra[index][bin]
            values.sort()
            (values[values.lastIndex / 2] + values[values.size / 2]) * 0.5f
        }
    }

    fun alignRoomProfile(room: NoiseProfile, checkActive: () -> Unit = {}): NoiseProfile {
        val reference = room.referencePower
        val referenceLevel = reference.sum()
        if (steadyGroups.size < 3) return room
        if (referenceLevel < 1e-10f) return confirmedQuietProfile(checkActive) ?: room
        val referenceBands = bandLevels(reference)
        val informative = referenceBands.indices.filter { referenceBands[it] > referenceLevel * 0.003f }
        val tonal = referenceBands.max() > referenceLevel * 0.65f
        val ratios = steadyGroups.mapNotNull { window ->
            val group = window.power
            val level = group.sum()
            if (level < 1e-11f) return@mapNotNull null
            val bands = bandLevels(group)
            val ratio = if (informative.size < 3) level / referenceLevel else {
                val bandRatios = informative.map { bands[it] / referenceBands[it] }.sorted()
                bandRatios[bandRatios.size / 2]
            }
            if (ratio !in 0.025f..40f || relativeDifference(bands, referenceBands, ratio, level) > 0.34) {
                return@mapNotNull null
            }
            // For tones check individual bins as well, so a nearby voice
            // harmonic in the same octave is less likely to match.
            if (tonal && relativeDifference(group, reference, ratio, level) > 0.42) return@mapNotNull null
            ratio
        }.sorted()

        // Prefer the lowest repeatedly observed level. Speech can raise the
        // apparent level of a window that otherwise resembles room noise.
        for (index in 0 until ratios.size - 2) {
            if (ratios[index + 2] > ratios[index] * 1.45f) continue
            val ratio = ratios[index + 1]
            if (ratio in 0.66f..1.5f) return room
            return room.adjustedLevel(ratio.coerceIn(0.0625f, 16f))
        }
        // Several quiet windows with a different noise spectrum are better
        // evidence than an unrelated room recording.
        val candidate = confirmedQuietProfile(checkActive) ?: return room
        val candidateLevel = candidate.referencePower.sum()
        val ratio = candidateLevel / referenceLevel
        val mismatch = relativeDifference(bandLevels(candidate.referencePower), referenceBands, ratio, candidateLevel)
        return if (mismatch > 0.55) candidate else room
    }

    private fun bandLevels(power: FloatArray): FloatArray = FloatArray(roomBandEdges.lastIndex) { band ->
        var level = 0f
        for (bin in roomBandEdges[band] until roomBandEdges[band + 1]) level += power[bin]
        level
    }

    private fun relativeDifference(observed: FloatArray, reference: FloatArray, ratio: Float, level: Float): Double =
        observed.indices.sumOf { abs(observed[it] - ratio * reference[it]).toDouble() } / level
}

// Approximately octave-spaced, from 94 Hz through 12 kHz, with bands at both ends.
private val roomBandEdges = intArrayOf(0, 4, 8, 16, 32, 64, 128, 256, 512, BINS)

internal fun roomProbeStarts(duration: Long): List<Long> {
    if (duration < 4L * ROOM_PROBE_FRAMES) return emptyList()
    val last = duration - ROOM_PROBE_FRAMES
    val candidates = (0..15).map { last / 15 * it } +
        listOf(ROOM_PROBE_FRAMES.toLong(), last - ROOM_PROBE_FRAMES, last)
    val starts = mutableListOf<Long>()
    for (start in candidates.sorted()) {
        if (starts.isEmpty() || start - starts.last() >= ROOM_PROBE_FRAMES) starts += start
    }
    return starts
}

internal fun measureRoomNoise(samples: FloatArray, checkActive: () -> Unit): NoiseProfile? {
    fun measure(values: FloatArray): NoiseProfile? {
        val measurement = NoiseProfileMeasurement()
        for (start in values.indices step NOISE_PROFILE_GROUP) {
            checkActive()
            measurement.add(values, minOf(values.size - start, NOISE_PROFILE_GROUP), start)
        }
        return measurement.profile(inferred = false)
    }
    val original = measure(samples) ?: return null
    val tones = findSteadyTones(samples, checkActive)
    if (tones.isEmpty()) return original
    val cleaned = samples.copyOf()
    SteadyToneRemoval(tones).remove(cleaned, 0, cleaned.size, 0, cleaned.size, 1f, checkActive)
    val residual = checkNotNull(measure(cleaned))
    return original.withTones(residual, tones)
}

/**
 * Fixed room-tone profile with a soft Wiener gain. A finite neighborhood and
 * source-aligned hops give range renders the same masks as sequential playback.
 */
internal class SpectralNoiseReduction(private val profile: NoiseProfile, private val amount: Float) {
    private val frames = Array(2 * SMOOTH_RADIUS + 1) { NoiseSpectrum() }
    private val gains = FloatArray(BINS)
    private val evidence = FloatArray(BINS)
    private val noisePower = profile.power.copyOf()
    private val toneRemoval = profile.tones.takeIf { it.isNotEmpty() }?.let(::SteadyToneRemoval)
    private val toneContext = if (toneRemoval == null) 0 else STEADY_TONE_RADIUS
    private val history = HOP * (FFT_SIZE / HOP - 1 + SMOOTH_RADIUS) + toneContext
    private val input = FloatArray(NOISE_RENDER_BLOCK + history + FFT_SIZE + SMOOTH_RADIUS * HOP + toneContext)

    fun render(
        start: Long,
        count: Int,
        sourceLength: Long,
        read: (start: Long, samples: FloatArray, offset: Int, count: Int) -> Unit,
        checkActive: () -> Unit,
    ): FloatArray {
        val inputStart = start - history
        val validStart = (-inputStart).coerceAtLeast(0).toInt()
        val validEnd = minOf(input.size.toLong(), sourceLength - inputStart).toInt()
        read(inputStart + validStart, input, validStart, validEnd - validStart)
        toneRemoval?.remove(input, validStart, validEnd, maxOf(validStart, toneContext),
            minOf(validEnd, input.size - toneContext), amount, checkActive)

        val output = FloatArray(count)
        for (index in frames.indices) frames[index].analyze(input, toneContext + index * HOP, validStart, validEnd)
        var first = 0
        var offset = -(FFT_SIZE - HOP)
        while (offset < count) {
            checkActive()
            val before = frames[first]
            val previous = frames[(first + 1) % frames.size]
            val center = frames[(first + 2) % frames.size]
            val next = frames[(first + 3) % frames.size]
            val after = frames[(first + 4) % frames.size]
            val weight = before.coverage + 2f * previous.coverage + 3f * center.coverage +
                2f * next.coverage + after.coverage
            val onsetScale = 0.55f / center.coverage.coerceAtLeast(1e-6f)
            for (bin in gains.indices) {
                val average = (before.power[bin] + 2f * previous.power[bin] + 3f * center.power[bin] +
                    2f * next.power[bin] + after.power[bin]) / weight
                val floor = profile.power[bin].coerceAtLeast(1e-15f)
                evidence[bin] = (average / floor).coerceAtMost(12f)
                // Preserve onsets without opening the mask for an isolated peak in hiss.
                gains[bin] = maxOf(average, onsetScale * center.power[bin])
            }
            for ((bin, residualPower) in profile.toneBands) {
                // When neighboring bins carry a harmonic or consonant, back off
                // the extra attenuation on the unresolved part of this tone.
                val neighbor = maxOf(gains[bin - 1], gains[bin + 1])
                val threshold = 4f * residualPower
                val allowance = (1f - neighbor / threshold.coerceAtLeast(1e-15f)).coerceAtLeast(0f)
                noisePower[bin] = maxOf(profile.power[bin], residualPower * allowance)
            }
            for (bin in gains.indices) {
                val nearby = evidence[maxOf(0, bin - 2)] + evidence[maxOf(0, bin - 1)] + evidence[bin] +
                    evidence[minOf(BINS - 1, bin + 1)] + evidence[minOf(BINS - 1, bin + 2)]
                val support = minOf(1f, nearby / 12f)
                val observed = (gains[bin] * support).coerceAtLeast(1e-15f)
                gains[bin] = (1f - 1.65f * noisePower[bin] / observed).coerceIn(0.08f, 1f)
            }
            center.synthesize(gains, amount, output, offset)
            offset += HOP
            if (offset < count) {
                val nextWindow = offset + history + SMOOTH_RADIUS * HOP
                before.analyze(input, nextWindow, validStart, validEnd)
                first = (first + 1) % frames.size
            }
        }
        return output
    }
}

private class NoiseSpectrum {
    private val real = FloatArray(FFT_SIZE)
    private val imaginary = FloatArray(FFT_SIZE)
    val power = FloatArray(BINS)
    var coverage = 0f
        private set

    fun analyze(samples: FloatArray, offset: Int, validStart: Int, validEnd: Int) {
        real.fill(0f)
        imaginary.fill(0f)
        val first = (validStart - offset).coerceIn(0, FFT_SIZE)
        val end = (validEnd - offset).coerceIn(first, FFT_SIZE)
        val windowPower = noiseFft.windowEnergy[end] - noiseFft.windowEnergy[first]
        coverage = windowPower / noiseFft.windowEnergy.last()
        if (first == end) {
            power.fill(0f)
            return
        }
        for (index in first until end) real[index] = samples[offset + index] * noiseFft.window[index]
        noiseFft.transform(real, imaginary, inverse = false)
        val scale = 2f / (FFT_SIZE * noiseFft.windowEnergy.last())
        for (bin in power.indices) power[bin] = (real[bin] * real[bin] + imaginary[bin] * imaginary[bin]) * scale
        power[0] *= 0.5f
        power[BINS - 1] *= 0.5f
    }

    fun synthesize(gains: FloatArray, amount: Float, output: FloatArray, offset: Int) {
        for (bin in gains.indices) {
            val gain = gains[bin]
            val left = (gains[maxOf(0, bin - 1)] - gain).coerceIn(-0.2f, 0.2f)
            val right = (gains[minOf(BINS - 1, bin + 1)] - gain).coerceIn(-0.2f, 0.2f)
            val scale = 1f - amount * (1f - gain - 0.15f * (left + right))
            real[bin] *= scale
            imaginary[bin] *= scale
            if (bin in 1 until BINS - 1) {
                real[FFT_SIZE - bin] *= scale
                imaginary[FFT_SIZE - bin] *= scale
            }
        }
        noiseFft.transform(real, imaginary, inverse = true)
        // Four quarter-hop Hann windows sum to 1.5 after analysis and synthesis.
        val first = maxOf(0, -offset)
        val end = minOf(FFT_SIZE, output.size - offset)
        for (index in first until end) {
            output[offset + index] += real[index] * noiseFft.window[index] * (2f / (3f * FFT_SIZE))
        }
    }
}

internal class NoiseFft(private val size: Int) {
    val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * PI * it / size)).toFloat() }
    val windowEnergy = FloatArray(size + 1).apply {
        for (index in window.indices) this[index + 1] = this[index] + window[index] * window[index]
    }
    private val reverse = IntArray(size) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(size)) }
    private val cosines = FloatArray(size / 2) { cos(2 * PI * it / size).toFloat() }
    private val sines = FloatArray(size / 2) { sin(2 * PI * it / size).toFloat() }

    fun transform(real: FloatArray, imaginary: FloatArray, inverse: Boolean) {
        if (transformNative(real, imaginary, inverse)) return
        transformKotlin(real, imaginary, inverse)
    }

    internal fun transformNative(real: FloatArray, imaginary: FloatArray, inverse: Boolean): Boolean =
        DenoiseNative.available && DenoiseNative.transformFft(real, imaginary, cosines, sines, inverse)

    internal fun transformKotlin(real: FloatArray, imaginary: FloatArray, inverse: Boolean) {
        for (index in reverse.indices) {
            val other = reverse[index]
            if (index >= other) continue
            val r = real[index]
            val i = imaginary[index]
            real[index] = real[other]
            imaginary[index] = imaginary[other]
            real[other] = r
            imaginary[other] = i
        }
        val direction = if (inverse) 1f else -1f
        var width = 2
        while (width <= size) {
            val half = width / 2
            val step = size / width
            var block = 0
            while (block < size) {
                for (index in 0 until half) {
                    val left = block + index
                    val right = left + half
                    val cosine = cosines[index * step]
                    val sine = direction * sines[index * step]
                    val r = cosine * real[right] - sine * imaginary[right]
                    val i = cosine * imaginary[right] + sine * real[right]
                    real[right] = real[left] - r
                    imaginary[right] = imaginary[left] - i
                    real[left] += r
                    imaginary[left] += i
                }
                block += width
            }
            width *= 2
        }
    }
}

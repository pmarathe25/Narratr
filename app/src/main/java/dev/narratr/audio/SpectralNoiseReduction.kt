package dev.narratr.audio

import dev.narratr.data.SAMPLE_RATE
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
// Some phones leave low-level comfort noise when the microphone gate closes.
private const val QUIET_GATE_POWER = 1e-6f
internal const val NOISE_PROFILE_GROUP = HOP * 24
internal const val ROOM_PROBE_FRAMES = HOP * 16
internal const val NOISE_RENDER_BLOCK = HOP * 64
private val noiseFft = NoiseFft(FFT_SIZE)

@Serializable
internal data class ToneBand(val bin: Int, val residualPower: Float)

internal enum class NoiseProfileSource { ROOM_TONE, CONFIRMED_PAUSES, GATED_MIC, ESTIMATED }

@Serializable
internal class NoiseProfile(
    val power: FloatArray,
    val source: NoiseProfileSource,
    val tones: List<SteadyTone> = emptyList(),
    val referencePower: FloatArray = power,
    val toneBands: List<ToneBand> = emptyList(),
) {
    @Transient val referenceLevel = referencePower.sum()

    val quietEnoughForGate: Boolean get() = referenceLevel < QUIET_GATE_POWER

    fun automaticAmount(): Float {
        val levelDb = 10f * log10(referenceLevel.coerceAtLeast(1e-12f))
        val limit = if (source == NoiseProfileSource.ROOM_TONE) 0.96f else 0.72f
        return limit * ((levelDb + 78f) / 16f).coerceIn(0f, 1f)
    }

    fun adjustedLevel(ratio: Float): NoiseProfile {
        val amplitude = sqrt(ratio).toDouble()
        return NoiseProfile(
            FloatArray(power.size) { power[it] * ratio },
            source,
            tones.map { it.copy(amplitude = it.amplitude * amplitude) },
            FloatArray(referencePower.size) { referencePower[it] * ratio },
            toneBands.map { it.copy(residualPower = it.residualPower * ratio) },
        )
    }

    fun withTones(residual: NoiseProfile, tones: List<SteadyTone>): NoiseProfile {
        // Allow a small residual for slight changes in a tone's level or frequency.
        val bands = tones.map { (it.radiansPerFrame * FFT_SIZE / (2 * PI)).roundToInt() }
            .distinct()
            .map { ToneBand(it, referencePower[it] * 0.03f) }
        return NoiseProfile(residual.power, source, tones, referencePower, bands)
    }
}

// Both spectra contain 1025 float bins. Bound the read even if a disposable entry is damaged.
internal fun RenderDiskCache.readNoiseProfile(key: String): NoiseProfile? {
    val bytes = read(key, 1, 64 * 1024) ?: return null
    return try {
        Json.decodeFromString<NoiseProfile>(bytes.decodeToString()).takeIf { profile ->
            profile.power.size == BINS && profile.referencePower.size == BINS &&
                profile.toneBands.all { it.bin in 1 until BINS - 1 }
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun RenderDiskCache.writeNoiseProfile(key: String, profile: NoiseProfile) {
    write(key, Json.encodeToString(profile).encodeToByteArray())
}

/** Find one broadband noise observation per probe, even if a phone opens its mic for only a syllable. */
private class DiffuseNoiseProbe {
    private val power = FloatArray(BINS)
    private val band = FloatArray(16)
    private var frames = 0
    private var bestScore = 0f
    private var voicedPeak = 0f
    var voiced: FloatArray? = null
        private set
    private var best: FloatArray? = null

    fun diffuseFloor(): FloatArray? = best?.also { floor ->
        // A vowel can leave narrow harmonics in an otherwise diffuse sample. Compare
        // the valleys between them when matching the noise in different syllables.
        for (from in floor.indices step band.size) {
            val count = minOf(band.size, floor.size - from)
            floor.copyInto(band, 0, from, from + count)
            band.sort(0, count)
            val cap = band[count / 4]
            for (bin in from until from + count) floor[bin] = minOf(floor[bin], cap)
        }
    }

    fun reset() {
        frames = 0
        bestScore = 0f
        voicedPeak = 0f
        best = null
        voiced = null
    }

    fun add(spectrum: FloatArray) {
        if (frames == 0) spectrum.copyInto(power) else for (i in power.indices) power[i] += spectrum[i]
        if (++frames < 4) return
        frames = 0
        val total = power.sum()
        if (total < 4 * QUIET_GATE_POWER) return
        var peak = 0f
        for (bin in 3 until 128) peak = maxOf(peak, power[bin])
        if (peak > 0.07f * total && peak > voicedPeak) {
            voicedPeak = peak
            voiced = FloatArray(BINS) { power[it] * 0.25f }
        }
        var valleys = 0f
        var speechBandPower = 0f
        var supportedBands = 0
        var hasLowMids = false
        // Examine 375 Hz bands up to 7.5 kHz. A formant or sibilant alone
        // rarely fills several of these bands and the lower midrange together.
        for (from in 0 until 320 step band.size) {
            power.copyInto(band, 0, from, from + band.size)
            val sum = band.sum()
            band.sort()
            val diffuse = band[band.size / 4] * band.size
            valleys += minOf(diffuse, sum)
            speechBandPower += sum
            if (sum > 0.027f * total && diffuse > 0.33f * sum) {
                supportedBands++
                if (from < 64) hasLowMids = true
            }
        }
        if (!hasLowMids || supportedBands < 4) return
        val score = valleys / speechBandPower
        if (score > maxOf(bestScore, 0.28f)) {
            bestScore = score
            best = FloatArray(BINS) { power[it] * 0.25f }
        }
    }
}

/** Take the median of short averaged spectra so a brief tap cannot dominate the profile. */
internal class NoiseProfileMeasurement(private val retainSteadyAudio: Boolean = false, detectGatedNoise: Boolean = false) {
    private data class SteadyWindow(val power: FloatArray, val samples: FloatArray?)

    private val spectrum = NoiseSpectrum()
    private val groups = mutableListOf<FloatArray>()
    private val shortProbe = if (detectGatedNoise) DiffuseNoiseProbe() else null
    private val diffuseWindows = mutableListOf<FloatArray>()
    private val voicedWindows = mutableListOf<FloatArray>()
    private var quietestPeak = Float.POSITIVE_INFINITY
    private var secondQuietestPeak = Float.POSITIVE_INFINITY
    private val steadyGroups = mutableListOf<SteadyWindow>()

    fun add(samples: FloatArray, count: Int, start: Int = 0) {
        if (count == 0) return
        val power = FloatArray(BINS)
        val frameLevels = FloatArray(1 + (count - FFT_SIZE).coerceAtLeast(0) / HOP)
        shortProbe?.reset()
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
            shortProbe?.add(spectrum.power)
            frameLevels[frame++] = level
            weight += spectrum.coverage
            offset += HOP
        } while (offset + FFT_SIZE <= end)
        if (weight == 0f) return
        for (bin in power.indices) power[bin] /= weight
        groups += power
        shortProbe?.diffuseFloor()?.let(diffuseWindows::add)
        shortProbe?.voiced?.let(voicedWindows::add)
        if (shortProbe != null) {
            val peak = frameLevels.max()
            secondQuietestPeak = minOf(secondQuietestPeak, maxOf(quietestPeak, peak))
            quietestPeak = minOf(quietestPeak, peak)
        }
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

    fun profile(inferred: Boolean, requireDiffuse: Boolean = false): NoiseProfile? {
        if (groups.isEmpty()) return null
        val selected = if (inferred) groups.sortedBy { it.sum() }.take(maxOf(1, groups.size / 4)) else groups
        val power = medianSpectrum(selected)
        if (inferred) {
            // Keep uncertain energy and individual voice harmonics out of the noise estimate.
            val scale = minOf(1f, 0.000025f / power.sum().coerceAtLeast(1e-12f))
            for (bin in power.indices) power[bin] = minOf(power[bin] * scale, 0.0000015f)
            if (!addPersistentHiss(power) && requireDiffuse) return null
        }
        return NoiseProfile(power, if (inferred) NoiseProfileSource.ESTIMATED else NoiseProfileSource.ROOM_TONE)
    }

    /** Recover a broadband floor even when every probe contains speech. */
    private fun addPersistentHiss(power: FloatArray): Boolean {
        val floor = FloatArray(BINS)
        // A microphone noise gate can output digital zero between phrases while
        // still recording hiss under speech. Muted windows carry no floor evidence.
        val audible = groups.filter { group -> group.any { it > 0f } }
        if (audible.size < 6) return false
        // 16 bins cover 375 Hz. Leave the lowest band, containing voice fundamentals
        // and mains hum, to the conservative estimator and the separate tone detector.
        val band = FloatArray(16)
        val levels = FloatArray(audible.size)
        var supported = 0
        for (first in band.size until BINS - 1 step band.size) {
            for ((index, group) in audible.withIndex()) {
                group.copyInto(band, 0, first, first + band.size)
                band.sort()
                // A strong harmonic or a steep formant can raise a band's mean.
                // Only use bands with comparable energy across their interior bins.
                levels[index] = if (band[12] <= 2.5f * band[4]) band[8] else 0f
            }
            levels.sort()
            val low = levels[levels.lastIndex / 4]
            if (low > 1e-9f && levels[levels.lastIndex * 3 / 4] <= 2f * low) {
                supported++
                for (bin in first until first + band.size) {
                    // Respect notches and the band edge of a bandwidth-limited mic.
                    for (index in audible.indices) levels[index] = audible[index][bin]
                    levels.sort()
                    floor[bin] = minOf(low, levels[levels.lastIndex / 4])
                }
            }
        }
        if (supported < 4) return false
        // Unverified windows may also contain soft unvoiced consonants.
        val gated = audible.size <= groups.size / 2
        for (bin in power.indices) {
            // Sibilants occupy the upper bands. Leave extra room there when all we have is speech.
            val hz = bin * SAMPLE_RATE.toFloat() / FFT_SIZE
            val fraction = if (gated) 0.85f else 0.9f - 0.28f * ((hz - 4000f) / 4000f).coerceIn(0f, 1f)
            power[bin] = maxOf(power[bin], fraction * floor[bin])
        }
        return true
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
                val original = NoiseProfile(medianSpectrum(consistent.map { it.power }), NoiseProfileSource.CONFIRMED_PAUSES)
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

    fun hasGateEvidence(roomPower: Float?): Boolean =
        (roomPower ?: secondQuietestPeak) < QUIET_GATE_POWER && diffuseWindows.size >= 2 && voicedWindows.size >= 2

    /** Require independent examples with similar level and spectral shape before learning a gated floor. */
    fun gatedProfile(roomPower: Float? = null): NoiseProfile? {
        if (!hasGateEvidence(roomPower) || diffuseWindows.size < 4) return null
        val bands = diffuseWindows.map(::bandLevels)
        val levels = bands.map { it.sum() }
        val cluster = diffuseWindows.indices.map { reference ->
            // The gate may be opening or closing. Compare the spectral shape independently
            // of level, then use only observations at a repeatable level for the actual floor.
            val sameShape = diffuseWindows.indices.filter { i ->
                val ratio = levels[i] / levels[reference]
                relativeDifference(bands[i], bands[reference], ratio, levels[i]) < 0.32
            }
            if (sameShape.size * 2 < diffuseWindows.size) emptyList()
            else sameShape.filter { levels[it] / levels[reference] in 0.4f..2.5f }
        }.maxBy { it.size }
        if (cluster.size < 4) return null
        val floor = medianSpectrum(cluster.map(diffuseWindows::get))
        // Fricatives and breathing can also sound diffuse. Verify the same floor
        // is present between voice harmonics in several independent voiced probes.
        val level = floor.sum()
        if (level <= 16f * (roomPower ?: secondQuietestPeak)) return null
        val audible = voicedWindows.filter { it.sum() >= 2f * level }
        val corroborated = audible.count { voice ->
            var shared = 0f
            for (bin in floor.indices) shared += minOf(voice[bin], floor[bin])
            shared >= 0.65f * level
        }
        if (corroborated < 3 || corroborated * 2 < audible.size) return null
        return NoiseProfile(floor, NoiseProfileSource.GATED_MIC)
    }

    fun alignRoomProfile(room: NoiseProfile, checkActive: () -> Unit = {}): NoiseProfile {
        val reference = room.referencePower
        val referenceLevel = room.referenceLevel
        if (referenceLevel < 1e-10f) return confirmedQuietProfile(checkActive) ?: room
        if (steadyGroups.size < 3) return room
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
        if (candidate.tones.isNotEmpty() && room.tones.isEmpty() && !tonal) {
            // A sustained voice harmonic can look stationary in the take. If the hiss
            // underneath it still matches the recorded room, keep that calibration.
            val residualLevel = candidate.power.sum()
            val ratio = residualLevel / referenceLevel
            if (ratio in 0.0625f..16f &&
                relativeDifference(bandLevels(candidate.power), referenceBands, ratio, residualLevel) < 0.25) {
                return if (ratio in 0.66f..1.5f) room else room.adjustedLevel(ratio)
            }
        }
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

/** Estimate common gain changes in the microphone's usable bandwidth, using the existing FFTs. */
private class BroadbandNoiseLevel(profile: NoiseProfile) {
    private class Band(val from: Int, val end: Int, val reference: Float)

    // Octave spacing weights low and high frequencies equally on wideband microphones.
    // A narrow line, an empty band or a band beyond the mic's cutoff is a poor gain reference.
    private val bands = buildList {
        val edges = intArrayOf(8, 16, 32, 64, 128, 256, 512, BINS)
        val minimum = maxOf(1e-11f, profile.referencePower.sum() * 0.002f)
        for (i in 0 until edges.lastIndex) {
            var sum = 0f
            var peak = 0f
            for (bin in edges[i] until edges[i + 1]) {
                sum += profile.power[bin]
                peak = maxOf(peak, profile.power[bin])
            }
            if (sum > minimum && sum > 4f * peak) add(Band(edges[i], edges[i + 1], sum))
        }
    }.toTypedArray()
    private val ratios = FloatArray(bands.size)
    var burstLevel = 1f
        private set

    fun estimate(power: FloatArray): Float {
        if (bands.size < 4) return 1f
        for (i in bands.indices) {
            val band = bands[i]
            var sum = 0f
            for (bin in band.from until band.end) sum += power[bin]
            ratios[i] = sum / band.reference
        }
        ratios.sort()
        // A burst of static raises low and high noise bands together. Sibilants
        // and vowels usually concentrate their energy in only part of the spectrum.
        val low = ratios[bands.size / 5]
        val high = ratios[ratios.lastIndex - bands.size / 5]
        burstLevel = if (low > 3f && high < 2.4f * low && ratios.first() > 0.4f * low) low else 1f
        // A formant or sibilant raises some bands. A preamp gain change moves most of them together.
        return ratios[ratios.lastIndex / 3]
    }
}

/** Look across a band before treating a short-lived peak in the hiss as speech. */
private class HissBands(profile: NoiseProfile) {
    companion object { const val WIDTH = 16 }
    private val diffuse = BooleanArray((BINS + WIDTH - 1) / WIDTH) { band ->
        val from = band * WIDTH
        val end = minOf(BINS, from + WIDTH)
        var sum = 0f
        var peak = 0f
        for (i in from until end) {
            sum += profile.power[i]
            peak = maxOf(peak, profile.power[i])
        }
        sum > 1e-10f && sum > 5f * peak
    }
    private val confidence = FloatArray(diffuse.size)

    fun update(evidence: FloatArray, current: FloatArray, noise: FloatArray, coverage: Float) {
        for (band in diffuse.indices) {
            if (!diffuse[band]) continue
            val from = band * WIDTH
            val end = minOf(BINS, from + WIDTH)
            var average = 0f
            var onset = 0f
            for (bin in from until end) {
                average += evidence[bin]
                onset += minOf(12f, current[bin] / (noise[bin] * coverage).coerceAtLeast(1e-15f))
            }
            val ratio = maxOf(average, 0.8f * onset) / (end - from)
            confidence[band] = ((2f - ratio) / 0.85f).coerceIn(0f, 1f)
        }
    }

    fun at(bin: Int): Float {
        // Interpolate between band centers so the mask has no hard frequency edges.
        val left = (bin + WIDTH / 2) / WIDTH - 1
        val mix = ((bin + WIDTH / 2) % WIDTH).toFloat() / WIDTH
        val a = confidence[maxOf(0, left)]
        return a + mix * (confidence[minOf(confidence.lastIndex, left + 1)] - a)
    }
}

/**
 * Profile-based noise reduction with a soft Wiener gain. A finite neighborhood and
 * source-aligned hops give range renders the same masks as sequential playback.
 */
internal class SpectralNoiseReduction(private val profile: NoiseProfile, private val amount: Float, automatic: Boolean = false) {
    private val hiss = HissBands(profile)
    private val extraStrength = if (automatic && profile.source != NoiseProfileSource.ESTIMATED) minOf(1f - amount, 0.32f * amount) else 0f
    private val strengths = FloatArray(BINS)
    private val maxNoiseScale = if (profile.source == NoiseProfileSource.GATED_MIC) 4f else 16f
    private val maxBurstScale = if (profile.source == NoiseProfileSource.GATED_MIC) 4f else 32f
    private val broadband = if (profile.source == NoiseProfileSource.ESTIMATED) null else BroadbandNoiseLevel(profile)
    private val frames = Array(2 * SMOOTH_RADIUS + 1) { NoiseSpectrum(broadband) }
    private val gains = FloatArray(BINS)
    private val evidence = FloatArray(BINS)
    private val noisePower = FloatArray(BINS)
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
        // Include both FFT and tone-removal history so real sound still rings into adjacent pauses.
        val output = FloatArray(count)
        if ((validStart until validEnd).all { input[it] == 0f }) return output
        toneRemoval?.remove(input, validStart, validEnd, maxOf(validStart, toneContext),
            minOf(validEnd, input.size - toneContext), amount, checkActive)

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
            // Require the gain shift to persist across overlapping frames. Around unity keep the
            // calibrated level, and bound changes so a brief or spectrally ambiguous sound stays audible.
            val low = frames.minOf { it.relativeLevel }
            val high = frames.maxOf { it.relativeLevel }
            val sustained = when {
                low > 1.5f -> minOf(maxNoiseScale, low - 0.5f)
                high < 0.5f -> maxOf(0.125f, 2f * high)
                else -> 1f
            }
            // Use the faster estimate only when two adjacent windows agree on the noise shape.
            val burstConfirmed = center.burstLevel > 1f && maxOf(previous.burstLevel, next.burstLevel) > 1f
            val noiseScale = if (burstConfirmed) maxOf(sustained, minOf(maxBurstScale, center.burstLevel)) else sustained
            val onsetScale = 0.55f / center.coverage.coerceAtLeast(1e-6f)
            for (bin in gains.indices) {
                val average = (before.power[bin] + 2f * previous.power[bin] + 3f * center.power[bin] +
                    2f * next.power[bin] + after.power[bin]) / weight
                noisePower[bin] = profile.power[bin] * noiseScale
                val floor = noisePower[bin].coerceAtLeast(1e-15f)
                evidence[bin] = (average / floor).coerceAtMost(12f)
                // Preserve onsets without opening the mask for an isolated peak in hiss.
                gains[bin] = maxOf(average, onsetScale * center.power[bin])
            }
            hiss.update(evidence, center.power, noisePower, center.coverage)
            for ((bin, residualPower) in profile.toneBands) {
                // When neighboring bins carry a harmonic or consonant, back off
                // the extra attenuation on the unresolved part of this tone.
                val neighbor = maxOf(gains[bin - 1], gains[bin + 1])
                val threshold = 4f * residualPower
                val allowance = (1f - neighbor / threshold.coerceAtLeast(1e-15f)).coerceAtLeast(0f)
                noisePower[bin] = maxOf(noisePower[bin], residualPower * allowance)
            }
            for (bin in gains.indices) {
                val nearby = evidence[maxOf(0, bin - 2)] + evidence[maxOf(0, bin - 1)] + evidence[bin] +
                    evidence[minOf(BINS - 1, bin + 1)] + evidence[minOf(BINS - 1, bin + 2)]
                val support = minOf(1f, nearby / 12f)
                val observed = (gains[bin] * support).coerceAtLeast(1e-15f)
                // Use less oversubtraction for persistent components with evidence in adjacent bins.
                val speech = ((evidence[bin] - 2f) / 4f).coerceIn(0f, 1f) * support
                val subtraction = 1.65f - 0.95f * speech
                val confidence = hiss.at(bin) * ((4f - evidence[bin]) * 0.5f).coerceIn(0f, 1f)
                val gain = (1f - subtraction * noisePower[bin] / observed).coerceIn(0.08f, 1f)
                gains[bin] = gain * (1f - 0.65f * confidence)
                strengths[bin] = amount + extraStrength * confidence
            }
            center.synthesize(gains, strengths, output, offset)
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

private class NoiseSpectrum(private val broadband: BroadbandNoiseLevel? = null) {
    var burstLevel = 1f
        private set
    var relativeLevel = 1f
        private set
    private val real = FloatArray(FFT_SIZE)
    private val imaginary = FloatArray(FFT_SIZE)
    val power = FloatArray(BINS)
    var coverage = 0f
        private set

    fun analyze(samples: FloatArray, offset: Int, validStart: Int, validEnd: Int) {
        val first = (validStart - offset).coerceIn(0, FFT_SIZE)
        val end = (validEnd - offset).coerceIn(first, FFT_SIZE)
        val windowPower = noiseFft.windowEnergy[end] - noiseFft.windowEnergy[first]
        coverage = windowPower / noiseFft.windowEnergy.last()
        imaginary.fill(0f)
        if (first == end) {
            real.fill(0f)
            relativeLevel = 1f
            burstLevel = 1f
            power.fill(0f)
            return
        }
        if (first > 0) real.fill(0f, 0, first)
        if (end < FFT_SIZE) real.fill(0f, end, FFT_SIZE)
        for (index in first until end) real[index] = samples[offset + index] * noiseFft.window[index]
        noiseFft.transform(real, imaginary, inverse = false)
        val scale = 2f / (FFT_SIZE * noiseFft.windowEnergy.last())
        for (bin in power.indices) power[bin] = (real[bin] * real[bin] + imaginary[bin] * imaginary[bin]) * scale
        power[0] *= 0.5f
        power[BINS - 1] *= 0.5f
        if (coverage >= 0.95f && broadband != null) {
            relativeLevel = broadband.estimate(power)
            burstLevel = broadband.burstLevel
        } else {
            relativeLevel = 1f
            burstLevel = 1f
        }
    }

    fun synthesize(gains: FloatArray, strengths: FloatArray, output: FloatArray, offset: Int) {
        for (bin in gains.indices) {
            val gain = gains[bin]
            val left = (gains[maxOf(0, bin - 1)] - gain).coerceIn(-0.2f, 0.2f)
            val right = (gains[minOf(BINS - 1, bin + 1)] - gain).coerceIn(-0.2f, 0.2f)
            val scale = 1f - strengths[bin] * (1f - gain - 0.15f * (left + right))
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

package dev.narratr.audio

import dev.narratr.data.EQ_BAND_FREQUENCIES
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.VoiceSettings
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Runs at the edited playback rate, before output gain and loudness measurement. */
internal class VoiceProcessor(settings: VoiceSettings) {
    private val filters = settings.eqBandsDb.mapIndexedNotNull { index, gain ->
        if (gain == 0.0) null else peakingFilter(EQ_BAND_FREQUENCIES[index], gain)
    }.toTypedArray()
    private val deEsser = settings.deEssing.takeIf { it > 0.0 }?.let(::DeEsser)
    private val compressor = settings.compression.takeIf { it > 0.0 }?.let(::SpeechCompressor)

    fun process(input: Float): Float {
        var value = input.toDouble()
        for (filter in filters) value = filter.process(value)
        value = deEsser?.process(value) ?: value
        return (compressor?.process(value) ?: value).toFloat()
    }
}

// Constant-Q peaking filters. At the center frequency the gain is exactly the band setting.
private fun peakingFilter(hz: Int, gainDb: Double): Biquad {
    val frequency = 2 * PI * hz / SAMPLE_RATE
    val amplitude = 10.0.pow(gainDb / 40)
    val alpha = sin(frequency) / 2
    val a0 = 1 + alpha / amplitude
    val middle = -2 * cos(frequency) / a0
    return Biquad((1 + alpha * amplitude) / a0, middle, (1 - alpha * amplitude) / a0,
        middle, (1 - alpha / amplitude) / a0)
}

private class PowerEnvelope(attackSeconds: Double, releaseSeconds: Double) {
    private val attack = 1 - exp(-1 / (SAMPLE_RATE * attackSeconds))
    private val release = 1 - exp(-1 / (SAMPLE_RATE * releaseSeconds))
    private var power = 0.0

    fun track(sample: Double): Double {
        val next = sample * sample
        power += (if (next > power) attack else release) * (next - power)
        return power
    }
}

private class SpeechCompressor(amount: Double) {
    private val detector = PowerEnvelope(0.006, 0.065)
    private val thresholdPower = 10.0.pow((-14 - 8 * amount) / 10)
    private val exponent = (1 - 1 / (1 + 3 * amount)) / 2

    fun process(input: Double): Double {
        val level = detector.track(input)
        return if (level <= thresholdPower) input else input * (thresholdPower / level).pow(exponent)
    }
}

private class DeEsser(amount: Double) {
    // Subtract only the detected sibilance band. Lower-pitched narration stays at unity.
    private val band = run {
        val frequency = 2 * PI * 7200 / SAMPLE_RATE
        val alpha = sin(frequency) / (2 * 1.1)
        val a0 = 1 + alpha
        Biquad(alpha / a0, 0.0, -alpha / a0, -2 * cos(frequency) / a0, (1 - alpha) / a0)
    }
    private val detector = PowerEnvelope(0.002, 0.035)
    private val thresholdPower = 10.0.pow((-19 - 11 * amount) / 10)
    private val maxCut = 1 - 10.0.pow(-12 * amount / 20)

    fun process(input: Double): Double {
        val sibilance = band.process(input)
        val level = detector.track(sibilance)
        if (level <= thresholdPower) return input
        return input - maxCut * (1 - sqrt(thresholdPower / level)) * sibilance
    }
}

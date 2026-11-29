package dev.narratr.audio

import dev.narratr.data.EQ_BAND_FREQUENCIES
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.VoiceSettings
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceProcessorTest {
    private fun gainDb(settings: VoiceSettings, frequency: Int, amplitude: Double): Double {
        val processor = VoiceProcessor(settings)
        var inputPower = 0.0
        var outputPower = 0.0
        for (frame in 0 until SAMPLE_RATE) {
            val input = (amplitude * sin(2 * PI * frequency * frame / SAMPLE_RATE)).toFloat()
            val output = processor.process(input).toDouble()
            if (frame >= SAMPLE_RATE / 2) {
                inputPower += input.toDouble() * input
                outputPower += output * output
            }
        }
        return 10 * log10(outputPower / inputPower)
    }

    @Test fun equalizerDeliversTheSelectedGainAtEachBandCenter() {
        for ((index, frequency) in EQ_BAND_FREQUENCIES.withIndex()) {
            for (gain in listOf(-12.0, 6.0, 12.0)) {
                val bands = EQ_BAND_FREQUENCIES.indices.map { if (it == index) gain else 0.0 }
                assertEquals(gain, gainDb(VoiceSettings(eqBandsDb = bands), frequency, 0.15), 0.02)
            }
        }
        assertEquals(0.0, gainDb(VoiceSettings(eqBandsDb = listOf(12.0, 0.0, 0.0, 0.0, 0.0)), 8000, .15), .05)
    }

    @Test fun compressionReducesLoudSpeechAndDeEssingTargetsSibilance() {
        val compressor = VoiceSettings(compression = 1.0)
        assertEquals(0.0, gainDb(compressor, 300, .02), .01)
        assertTrue(gainDb(compressor, 300, .8) < -10)
        val deEsser = VoiceSettings(deEssing = 1.0)
        assertEquals(0.0, gainDb(deEsser, 300, .6), .05)
        assertTrue(gainDb(deEsser, 7200, .6) < -8)
        assertEquals(0.0, gainDb(deEsser, 7200, .01), .01)
    }
}

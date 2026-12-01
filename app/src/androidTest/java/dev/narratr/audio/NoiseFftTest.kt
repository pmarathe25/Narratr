package dev.narratr.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class NoiseFftTest {
    @Test fun nativeFftMatchesKotlinAtBothDenoisingSizes() {
        val random = Random(21)
        for (size in listOf(2048, 16384)) {
            val fft = NoiseFft(size)
            for (input in listOf(FloatArray(size), FloatArray(size) { random.nextFloat() * 2f - 1f })) {
                val expectedReal = input.copyOf()
                val expectedImaginary = FloatArray(size)
                val real = input.copyOf()
                val imaginary = FloatArray(size)
                for (inverse in listOf(false, true)) {
                    fft.transformKotlin(expectedReal, expectedImaginary, inverse)
                    assertTrue("Native FFT was unavailable", fft.transformNative(real, imaginary, inverse))
                    assertTrue("Real FFT values differed at size $size", expectedReal.contentEquals(real))
                    assertTrue("Imaginary FFT values differed at size $size", expectedImaginary.contentEquals(imaginary))
                }
            }
        }
    }
}

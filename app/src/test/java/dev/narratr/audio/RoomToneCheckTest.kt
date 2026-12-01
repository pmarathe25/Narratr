package dev.narratr.audio

import dev.narratr.data.SAMPLE_RATE
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class RoomToneCheckTest {
    @Test
    fun steadyHumAndStaticAreUsable() {
        val samples = noise()
        val check = RoomToneCheck()
        check.add(samples, samples.size)
        assertEquals(RoomToneQuality.OK, check.quality())
    }

    @Test
    fun clippingAndStrongSoundChangesAreFlagged() {
        val samples = noise().apply {
            for (index in 20_000 until 23_000) this[index] = (sin(index * 0.03) * 5600).toInt().toShort()
        }
        val check = RoomToneCheck()
        check.add(samples, samples.size)
        assertEquals(RoomToneQuality.UNSTEADY, check.quality())

        val clipped = RoomToneCheck()
        samples.fill(Short.MIN_VALUE, 40_000, 40_120)
        clipped.add(samples, samples.size)
        assertEquals(RoomToneQuality.CLIPPED, clipped.quality())
    }

    private fun noise(): ShortArray {
        val random = Random(12)
        return ShortArray(3 * SAMPLE_RATE) {
            (430 * sin(2 * PI * 60 * it / SAMPLE_RATE) + random.nextInt(-410, 411)).toInt().toShort()
        }
    }
}

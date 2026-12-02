package dev.narratr.audio

import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal enum class RoomToneQuality { OK, CLIPPED, UNSTEADY, UNAVAILABLE }

internal suspend fun inspectRoomTone(directory: File, take: SourceTake, limit: Long): RoomToneQuality =
    withContext(Dispatchers.IO) {
        try {
            val check = RoomToneCheck()
            val samples = ShortArray(AUDIO_BLOCK)
            PcmFiles(directory, listOf(take)).use { files ->
                var frame = 0L
                val end = minOf(take.frameCount, limit)
                while (frame < end) {
                    ensureActive()
                    val count = minOf(AUDIO_BLOCK.toLong(), end - frame).toInt()
                    files.read(take, frame, samples, count)
                    check.add(samples, count)
                    frame += count
                }
            }
            check.quality()
        } catch (_: IOException) {
            RoomToneQuality.UNAVAILABLE
        }
    }

/** Looks for strong evidence of contamination without treating steady noise as an error. */
internal class RoomToneCheck {
    private val window = SAMPLE_RATE / 100
    private val levels = mutableListOf<Double>()
    private var power = 0.0
    private var frames = 0
    private var clipped = 0
    private var largestPeak = 0
    private var peakWindowPower = 0.0

    fun add(samples: ShortArray, count: Int) {
        for (index in 0 until count) {
            val peak = abs(samples[index].toInt())
            if (peak >= 32760) clipped++
            val value = normalized(samples[index]).toDouble()
            power += value * value
            largestPeak = maxOf(largestPeak, peak)
            frames++
            if (frames == window) {
                val mean = power / window
                levels += mean
                if (largestPeak >= 4096) peakWindowPower = maxOf(peakWindowPower, mean)
                largestPeak = 0
                power = 0.0
                frames = 0
            }
        }
    }

    fun quality(): RoomToneQuality {
        if (clipped >= 8) return RoomToneQuality.CLIPPED
        if (levels.isEmpty()) return RoomToneQuality.OK
        val sorted = levels.sorted()
        val usual = sorted[sorted.size / 4]
        val loud = maxOf(usual * 12, 0.0001)
        return if (sorted.count { it > loud } >= 3 || peakWindowPower > loud) RoomToneQuality.UNSTEADY
        else RoomToneQuality.OK
    }
}

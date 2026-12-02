package dev.narratr.audio

import dev.narratr.data.SourceTake
import kotlin.math.abs
import kotlin.math.roundToInt

/** Repairs isolated spikes and short static bursts in the original PCM. */
internal class MicClickRepair {
    companion object {
        private const val MAX_WIDTH = 8
        private const val FLANK = 12
        private const val CONTEXT = StaticBurstRepair.CONTEXT
        const val INPUT_CAPACITY = AUDIO_BLOCK + 2 * CONTEXT
    }

    private val input = ShortArray(INPUT_CAPACITY)
    private val bursts = StaticBurstRepair()

    fun read(files: PcmFiles, take: SourceTake, start: Long, target: ShortArray, count: Int, strength: Float) {
        // Include both flanks in source coordinates, even when a seek or a PCM file splits a click.
        val before = minOf(CONTEXT.toLong(), start).toInt()
        val after = minOf(CONTEXT.toLong(), take.frameCount - start - count).toInt()
        val size = before + count + after
        files.read(take, start - before, input, size)
        input.copyInto(target, 0, before, before + count)
        for (first in maxOf(FLANK + 1, before - MAX_WIDTH + 1) until minOf(before + count, size - FLANK - 1)) {
            val end = clickEnd(first, size)
            if (end == first) continue
            val left = input[first - 1].toInt()
            val slope = (input[end] - left).toFloat() / (end - first + 1)
            for (i in maxOf(before, first) until minOf(end, before + count)) {
                val estimate = left + slope * (i - first + 1)
                target[i - before] = (input[i] + strength * (estimate - input[i])).roundToInt().toShort()
            }
        }
        bursts.repair(input, size, start - before, before, count, strength, target)
    }

    private fun clickEnd(first: Int, size: Int): Int {
        val left = input[first - 1].toInt()
        val entry = abs(input[first] - left)
        if (entry < 512 || entry < 3 * abs(left - input[first - 2])) return first
        val before = meanStep(first - 1 - FLANK)
        if (entry < 6 * before) return first
        for (end in first + 1..minOf(first + MAX_WIDTH, size - FLANK - 1)) {
            val exit = abs(input[end] - input[end - 1])
            val edge = minOf(entry, exit)
            if (edge < 512) continue
            val variation = maxOf(before, meanStep(end))
            if (edge < 6 * variation) continue
            val bridge = input[end] - left
            val steps = end - first + 1
            if (3 * abs(bridge) <= edge && abs(bridge) <= steps * maxOf(128, 2 * variation)) return end
            // A click on a rising or falling vowel may rejoin far from its starting level.
            // Only bridge that larger gap if the slopes on both sides independently support it.
            val leftSlope = (left - input[first - 4]) / 3f
            val rightSlope = (input[end + 3] - input[end]) / 3f
            val slope = bridge.toFloat() / steps
            if (leftSlope * slope > 0 && rightSlope * slope > 0 &&
                abs(slope - (leftSlope + rightSlope) / 2) <= 0.45f * abs(slope)) return end
        }
        return first
    }

    private fun meanStep(start: Int): Int {
        var sum = 0
        for (i in start until start + FLANK) sum += abs(input[i + 1] - input[i])
        return sum / FLANK
    }
}

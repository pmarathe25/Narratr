package dev.narratr.audio

import kotlin.math.abs
import kotlin.math.roundToInt

/** Repair brief, abrupt bursts of broadband interference using speech on both sides. */
internal class StaticBurstRepair {
    companion object {
        private const val TILE = 8
        private const val MAX_TILES = 20
        private const val FLANK_TILES = 6
        private const val TRAINING = 96
        private const val ORDER = 10
        const val CONTEXT = (MAX_TILES + 3) * TILE + TRAINING + 2
    }

    private val roughness = IntArray((AUDIO_BLOCK + 2 * CONTEXT) / TILE + 1)
    private val signal = DoubleArray(TRAINING + (MAX_TILES + 2) * TILE)
    private val correlation = DoubleArray(ORDER + 1)
    private val coefficients = DoubleArray(ORDER + 1)
    private val previous = DoubleArray(ORDER + 1)
    private val forward = DoubleArray((MAX_TILES + 2) * TILE)

    fun repair(input: ShortArray, size: Int, sourceStart: Long, before: Int, count: Int, strength: Float, output: ShortArray) {
        // Absolute tile alignment keeps a partial read identical to a render from the start.
        val phase = (sourceStart % TILE).toInt()
        val offset = 2 + Math.floorMod(-phase - 2, TILE)
        val tiles = (size - offset) / TILE
        for (tile in 0 until tiles) {
            val from = offset + tile * TILE
            var sum = 0
            for (i in from until from + TILE) sum += abs(input[i] - 2 * input[i - 1] + input[i - 2])
            roughness[tile] = sum
        }
        for (first in FLANK_TILES until tiles - FLANK_TILES) {
            if (roughness[first] < TILE * 1500 || roughness[first] < 2 * roughness[first - 1]) continue
            val left = flankLevel(first - FLANK_TILES)
            if (roughness[first] < 4 * left) continue
            val end = burstEnd(first, tiles, left)
            if (end == first) continue
            // Include the edge tiles, which can contain a partial burst.
            val from = offset + (first - 1) * TILE
            val stop = offset + (end + 1) * TILE
            if (from >= before + count || stop <= before || from < TRAINING || stop + TRAINING > size) continue

            var steps = 0
            var curvature = 0
            for (i in offset + first * TILE until offset + end * TILE) {
                val step = input[i] - input[i - 1]
                steps += abs(step)
                curvature += abs(step - (input[i - 1] - input[i - 2]))
            }
            // A large low-frequency transient or a periodic vowel is poor evidence of static.
            if (curvature < 1.25f * steps || isPeriodic(input, offset + first * TILE, offset + end * TILE)) continue

            val length = stop - from
            predict(input, from - TRAINING, 1, length)
            signal.copyInto(forward, 0, TRAINING, TRAINING + length)
            predict(input, stop + TRAINING - 1, -1, length)
            for (i in maxOf(before, from) until minOf(before + count, stop)) {
                val j = i - from
                val blend = (j + 1.0) / (length + 1.0)
                val estimate = forward[j] * (1 - blend) + signal[TRAINING + length - 1 - j] * blend
                output[i - before] = (input[i] + strength * (estimate - input[i])).roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }
    }

    private fun flankLevel(from: Int): Int {
        var sum = 0
        for (i in from until from + FLANK_TILES) sum += roughness[i]
        return maxOf(TILE * 160, sum / FLANK_TILES)
    }

    private fun burstEnd(first: Int, tiles: Int, left: Int): Int {
        var peak = roughness[first]
        var total = peak
        for (end in first + 1..minOf(first + MAX_TILES, tiles - FLANK_TILES)) {
            val quiet = maxOf(2 * left, peak / 4)
            if (roughness[end] < quiet && roughness[end + 1] < quiet) {
                val length = end - first
                if (length < 3 || total / length < 4 * maxOf(left, flankLevel(end))) return first
                return end
            }
            peak = maxOf(peak, roughness[end])
            total += roughness[end]
        }
        return first
    }

    private fun isPeriodic(input: ShortArray, from: Int, end: Int): Boolean {
        // A brief high-pitched tone can also have sharp edges. Its successive
        // waveform cycles agree, unlike the irregular changes in static.
        for (lag in 2..8) {
            var cross = 0.0
            var aPower = 0.0
            var bPower = 0.0
            for (i in from + lag until end) {
                val a = (input[i] - input[i - 1]).toDouble()
                val b = (input[i - lag] - input[i - lag - 1]).toDouble()
                cross += a * b
                aPower += a * a
                bPower += b * b
            }
            if (cross * cross > 0.8 * aPower * bPower) return true
        }
        return false
    }

    /** Autocorrelation linear prediction with a small noise floor to keep extrapolation stable. */
    private fun predict(input: ShortArray, start: Int, direction: Int, length: Int) {
        for (i in 0 until TRAINING) signal[i] = input[start + direction * i].toDouble()
        for (lag in 0..ORDER) {
            var sum = 0.0
            for (i in lag until TRAINING) sum += signal[i] * signal[i - lag]
            correlation[lag] = sum
        }
        var error = correlation[0] * 1.005 + 1.0
        coefficients.fill(0.0)
        for (order in 1..ORDER) {
            var residual = correlation[order]
            for (j in 1 until order) residual -= coefficients[j] * correlation[order - j]
            val reflection = (residual / error).coerceIn(-0.98, 0.98)
            coefficients.copyInto(previous, endIndex = order)
            for (j in 1 until order) coefficients[j] = previous[j] - reflection * previous[order - j]
            coefficients[order] = reflection
            error *= 1 - reflection * reflection
        }
        for (i in TRAINING until TRAINING + length) {
            var predicted = 0.0
            for (j in 1..ORDER) predicted += coefficients[j] * signal[i - j]
            signal[i] = predicted
        }
    }
}

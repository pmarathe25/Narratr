package dev.narratr.audio

import kotlin.math.abs

// Three surrounding samples on each side plus up to two earlier samples of a click.
internal const val CLICK_REPAIR_CONTEXT = 5
private const val MAX_CLICK_FRAMES = 3
private const val MIN_CLICK_JUMP = 640

/** Reconstruct very short impulses across otherwise smooth PCM. Decisions use the original samples. */
internal fun repairClicks(
    input: ShortArray, valid: Int, start: Int, count: Int, output: FloatArray, offset: Int,
) {
    val end = start + count
    for (i in start until end) output[offset + i - start] = normalized(input[i])

    for (first in maxOf(3, start - MAX_CLICK_FRAMES + 1) until minOf(end, valid - 3)) {
        val left = input[first - 1].toInt()
        val leadingJump = abs(input[first] - left)
        if (leadingJump <= MIN_CLICK_JUMP) continue
        val leadingSlope = maxOf(abs(left - input[first - 2]), abs(input[first - 2] - input[first - 3]))
        if (leadingJump <= 6 * leadingSlope) continue
        for (width in 1..minOf(MAX_CLICK_FRAMES, valid - first - 3)) {
            val rightAt = first + width
            val right = input[rightAt].toInt()
            val trailingSlope = maxOf(abs(input[rightAt + 1] - right), abs(input[rightAt + 2] - input[rightAt + 1]))
            val threshold = maxOf(MIN_CLICK_JUMP, 6 * maxOf(leadingSlope, trailingSlope, abs(right - left)))
            if (leadingJump <= threshold || abs(input[rightAt - 1] - right) <= threshold) continue

            val step = (right - left).toFloat() / (width + 1)
            if ((0 until width).any { abs(input[first + it] - (left + step * (it + 1))) <= threshold }) continue
            for (frame in maxOf(start, first) until minOf(end, rightAt)) {
                output[offset + frame - start] = (left + step * (frame - first + 1)) / 32768f
            }
            break
        }
    }
}

package dev.narratr.ui

import dev.narratr.data.SAMPLE_RATE
import kotlin.math.roundToLong

internal data class TimelineWindow(val start: Long, val length: Long) {
    val end get() = start + length

    fun frameAt(fraction: Float): Long =
        start + (length * fraction.coerceIn(0f, 1f).toDouble()).roundToLong()

    fun pan(total: Long, forward: Boolean): TimelineWindow {
        val shift = maxOf(1L, length / 2)
        val delta = if (forward) minOf(shift, total - end) else -minOf(shift, start)
        return copy(start = start + delta)
    }

    /** Keep the audio under the previous midpoint under the moving fingers. */
    fun transform(total: Long, from: Float, to: Float, scale: Float): TimelineWindow {
        val nextLength = (length / scale.toDouble()).roundToLong().coerceIn(
            minOf(total, SAMPLE_RATE / 4L), minOf(total, 300L * SAMPLE_RATE),
        )
        val nextStart = frameAt(from) - (nextLength * to.coerceIn(0f, 1f).toDouble()).roundToLong()
        return TimelineWindow(nextStart.coerceIn(0L, total - nextLength), nextLength)
    }
}

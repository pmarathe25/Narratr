package dev.narratr.audio

import dev.narratr.data.TimelineLayout
import kotlin.math.abs
import kotlin.math.pow

// Sample throughout each column so a pause at its midpoint does not erase the surrounding speech.
private const val SLICES_PER_COLUMN = 8
private const val FRAMES_PER_SLICE = 384

internal fun sampleOverviewPeaks(
    layout: TimelineLayout,
    start: Long,
    end: Long,
    columns: Int,
    checkActive: () -> Unit,
    read: (takeId: String, frame: Long, buffer: ShortArray, count: Int) -> Unit,
): FloatArray {
    val peaks = FloatArray(columns)
    val spans = layout.intersecting(start, end)
    if (spans.isEmpty()) return peaks
    val sliceCount = columns * SLICES_PER_COLUMN
    val duration = end - start
    val whole = duration / sliceCount
    val remainder = duration % sliceCount
    fun boundary(slice: Int) = start + whole * slice + remainder * slice / sliceCount
    val buffer = ShortArray(FRAMES_PER_SLICE)
    var index = 0
    fun gainAt(index: Int) = 10.0.pow(spans[index].span.gainDb / 20).toFloat()
    var gain = gainAt(index)
    for (slice in 0 until sliceCount) {
        val left = boundary(slice)
        val right = boundary(slice + 1)
        if (left == right) continue
        val column = slice / SLICES_PER_COLUMN
        while (index < spans.size && spans[index].start < right) {
            checkActive()
            val placed = spans[index]
            val span = placed.span
            // Sample both sides of an edit boundary so a short audible clip has a peak of its own.
            val overlapStart = maxOf(left, placed.start)
            val overlapEnd = minOf(right, placed.end)
            val middle = overlapStart + (overlapEnd - overlapStart) / 2
            val frames = minOf(FRAMES_PER_SLICE.toLong(), span.sourceEnd - span.sourceStart).toInt()
            val center = span.sourceAt(middle - placed.start)
            val from = (center - frames / 2).coerceIn(span.sourceStart, span.sourceEnd - frames)
            read(span.takeId, from, buffer, frames)
            var peak = 0
            for (sample in 0 until frames) peak = maxOf(peak, abs(buffer[sample].toInt()))
            peaks[column] = maxOf(peaks[column], (gain * peak / 32768f).coerceAtMost(1f))
            if (placed.end > right) break
            index++
            if (index < spans.size) gain = gainAt(index)
        }
    }
    return peaks
}

package dev.narratr.audio

import dev.narratr.data.TimelineLayout
import kotlin.math.abs
import kotlin.math.pow

// Sample throughout each column so a pause at its midpoint does not erase the surrounding speech.
private const val SLICES_PER_COLUMN = 8
// Keep the batch dimensions consistent with waveform_rpc.h.
internal const val FRAMES_PER_SLICE = 384
internal const val WAVEFORM_BATCH_SIZE = 64

internal typealias WaveformPeaks = (samples: ShortArray, windows: Int, peaks: IntArray) -> Boolean

internal fun sampleOverviewPeaks(
    layout: TimelineLayout,
    start: Long,
    end: Long,
    columns: Int,
    checkActive: () -> Unit,
    offload: WaveformPeaks? = null,
    read: (takeId: String, frame: Long, buffer: ShortArray, count: Int, offset: Int) -> Unit,
): FloatArray {
    val peaks = FloatArray(columns)
    val spans = layout.intersecting(start, end)
    if (spans.isEmpty()) return peaks
    val sliceCount = columns * SLICES_PER_COLUMN
    val duration = end - start
    val whole = duration / sliceCount
    val remainder = duration % sliceCount
    fun boundary(slice: Int) = start + whole * slice + remainder * slice / sliceCount
    val batch = offload?.let { WaveformBatch(peaks, it) }
    val buffer = batch?.samples ?: ShortArray(FRAMES_PER_SLICE)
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
            read(span.takeId, from, buffer, frames, batch?.offset ?: 0)
            if (batch != null) batch.add(frames, column, gain)
            else mergePeak(peaks, column, gain, samplePeak(buffer, 0, frames))
            if (placed.end > right) break
            index++
            if (index < spans.size) gain = gainAt(index)
        }
    }
    batch?.flush()
    return peaks
}

internal fun samplePeak(samples: ShortArray, start: Int, end: Int): Int {
    var peak = 0
    for (sample in start until end) peak = maxOf(peak, abs(samples[sample].toInt()))
    return peak
}

private fun mergePeak(peaks: FloatArray, column: Int, gain: Float, peak: Int) {
    peaks[column] = maxOf(peaks[column], (gain * peak / 32768f).coerceAtMost(1f))
}

private class WaveformBatch(private val result: FloatArray, private val offload: WaveformPeaks) {
    val samples = ShortArray(WAVEFORM_BATCH_SIZE * FRAMES_PER_SLICE)
    val offset: Int get() = count * FRAMES_PER_SLICE
    private val columns = IntArray(WAVEFORM_BATCH_SIZE)
    private val gains = FloatArray(WAVEFORM_BATCH_SIZE)
    private val peaks = IntArray(WAVEFORM_BATCH_SIZE)
    private var count = 0
    private var canOffload = true

    fun add(frames: Int, column: Int, gain: Float) {
        if (!canOffload) {
            mergePeak(result, column, gain, samplePeak(samples, 0, frames))
            return
        }
        if (frames < FRAMES_PER_SLICE) samples.fill(0, offset + frames, offset + FRAMES_PER_SLICE)
        columns[count] = column
        gains[count] = gain
        count++
        if (count == WAVEFORM_BATCH_SIZE) flush()
    }

    fun flush() {
        if (count == 0) return
        canOffload = offload(samples, count, peaks)
        for (index in 0 until count) {
            val peak = if (canOffload) peaks[index] else {
                val start = index * FRAMES_PER_SLICE
                samplePeak(samples, start, start + FRAMES_PER_SLICE)
            }
            mergePeak(result, columns[index], gains[index], peak)
        }
        count = 0
    }
}

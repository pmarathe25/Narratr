package dev.narratr.recording

import dev.narratr.data.SAMPLE_RATE
import kotlin.math.abs

internal const val PEAK_FRAMES = SAMPLE_RATE / 50
private const val PAGE_SIZE = 256

/** Completed pages are immutable and shared across snapshots, even on long takes. */
class LivePeaks internal constructor(
    private val pages: Array<PeakPage?>,
    pageCount: Int,
    private val tail: FloatArray,
) {
    private val sealedBins = pageCount * PAGE_SIZE
    internal val size = sealedBins + tail.size

    internal operator fun get(index: Int): Float =
        if (index < sealedBins) pages[index / PAGE_SIZE]!!.bins[index % PAGE_SIZE]
        else tail[index % PAGE_SIZE]

    internal fun peakIn(first: Int, end: Int): Float {
        var index = first
        var peak = 0f
        while (index < end && index % PAGE_SIZE != 0) peak = maxOf(peak, this[index++])
        val completeEnd = minOf(end, sealedBins)
        while (completeEnd - index >= PAGE_SIZE) {
            peak = maxOf(peak, pages[index / PAGE_SIZE]!!.peak)
            index += PAGE_SIZE
        }
        while (index < end) peak = maxOf(peak, this[index++])
        return peak
    }
}

internal class PeakPage(val bins: FloatArray) {
    val peak = bins.max()
}

internal class CapturePeaks {
    // The capture thread sets each slot once. A published snapshot only reads the
    // prefix that was complete at publication, even if capture fills more slots.
    private var pages = arrayOfNulls<PeakPage>(8)
    private var pageCount = 0
    private var page = FloatArray(PAGE_SIZE)
    private var bins = 0
    private var frames = 0
    private var peak = 0

    fun append(samples: ShortArray, count: Int) {
        for (i in 0 until count) {
            peak = maxOf(peak, abs(samples[i].toInt()))
            if (++frames == PEAK_FRAMES) {
                page[bins++] = peak / 32768f
                peak = 0
                frames = 0
                if (bins == PAGE_SIZE) {
                    if (pageCount == pages.size) pages = pages.copyOf(pages.size * 2)
                    pages[pageCount++] = PeakPage(page)
                    page = FloatArray(PAGE_SIZE)
                    bins = 0
                }
            }
        }
    }

    fun snapshot(): LivePeaks {
        val tail = page.copyOf(bins + if (frames > 0) 1 else 0)
        if (frames > 0) tail[bins] = peak / 32768f
        return LivePeaks(pages, pageCount, tail)
    }
}

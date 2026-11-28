package dev.narratr.recording

import dev.narratr.data.SAMPLE_RATE
import kotlin.math.abs

internal const val PEAK_FRAMES = SAMPLE_RATE / 50
private const val PAGE_SIZE = 256

/** Completed pages are immutable and shared across snapshots, even on long takes. */
class LivePeaks internal constructor(
    private val pages: List<FloatArray>,
    private val tail: FloatArray,
) {
    internal val size = pages.size * PAGE_SIZE + tail.size

    internal operator fun get(index: Int): Float =
        if (index / PAGE_SIZE < pages.size) pages[index / PAGE_SIZE][index % PAGE_SIZE]
        else tail[index % PAGE_SIZE]
}

internal class CapturePeaks {
    private var pages = emptyList<FloatArray>()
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
                    pages = pages + listOf(page)
                    page = FloatArray(PAGE_SIZE)
                    bins = 0
                }
            }
        }
    }

    fun snapshot(): LivePeaks {
        val tail = page.copyOf(bins + if (frames > 0) 1 else 0)
        if (frames > 0) tail[bins] = peak / 32768f
        return LivePeaks(pages, tail)
    }
}

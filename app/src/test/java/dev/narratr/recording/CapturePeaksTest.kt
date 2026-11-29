package dev.narratr.recording

import org.junit.Assert.assertEquals
import org.junit.Test

class CapturePeaksTest {
    @Test fun partialReadsAndPageRolloverPreserveOldSnapshots() {
        val peaks = CapturePeaks()
        peaks.append(shortArrayOf(-8192, Short.MIN_VALUE), 1)
        val first = peaks.snapshot()
        val rest = ShortArray(PEAK_FRAMES * 256) { 0 }.apply {
            this[PEAK_FRAMES - 2] = Short.MIN_VALUE
            this[lastIndex] = 16384
        }
        peaks.append(rest, rest.size)
        val latest = peaks.snapshot()
        assertEquals(1, first.size)
        assertEquals(.25f, first[0], 0f)
        assertEquals(257, latest.size)
        assertEquals(1f, latest[0], 0f)
        assertEquals(0f, latest[255], 0f)
        assertEquals(.5f, latest[256], 0f)
    }

    @Test fun rangePeaksIncludeCompletePagesAndPartialTails() {
        val peaks = CapturePeaks()
        val samples = ShortArray(PEAK_FRAMES * 512).apply {
            this[PEAK_FRAMES * 4] = 8192
            this[PEAK_FRAMES * 256] = Short.MIN_VALUE
            this[lastIndex - 1] = 16384
        }
        peaks.append(samples, samples.size - 1)
        val partial = peaks.snapshot()
        assertEquals(512, partial.size)
        assertEquals(.25f, partial.peakIn(0, 256), 0f)
        assertEquals(1f, partial.peakIn(240, 512), 0f)
        assertEquals(.5f, partial.peakIn(257, 512), 0f)
        assertEquals(0f, partial.peakIn(512, 512), 0f)

        peaks.append(shortArrayOf(24576), 1)
        assertEquals(.75f, peaks.snapshot().peakIn(257, 512), 0f)
        assertEquals(.5f, partial.peakIn(257, 512), 0f)
    }
}

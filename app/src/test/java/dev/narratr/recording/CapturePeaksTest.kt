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
}

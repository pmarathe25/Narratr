package dev.narratr.audio

import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.CleanupSettings
import dev.narratr.data.Section
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.ui.WaveformCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class WaveformOverviewTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun overviewReadsBoundedSourceExcerptsAndDistinguishesSpeechFromSilence() {
        val columns = 60
        for (minutes in listOf(15, 480)) {
            val half = minutes * 30L * SAMPLE_RATE
            val trim = 17L * SAMPLE_RATE
            val layout = TimelineLayout(listOf(
                TimelineSpan("pause", 0L, half),
                TimelineSpan("speech", trim, trim + 2 * half, rate = 2.0, gainDb = -6.0),
            ))
            var framesRead = 0
            var checks = 0
            val peaks = sampleOverviewPeaks(layout, 0L, layout.duration, columns, { checks++ }) { take, frame, buffer, count ->
                assertTrue(count in 1..384)
                framesRead += count
                val value = if (take == "pause") 0 else {
                    assertTrue(frame in trim..(trim + 2 * half - count))
                    // A short pause near the center of each column should leave its surrounding speech visible.
                    val bin = 2 * half / (columns / 2)
                    if ((frame - trim) % bin in (bin * 3 / 8)..(bin * 5 / 8)) 0 else 16384
                }
                buffer.fill(value.toShort(), 0, count)
            }
            assertEquals(8 * columns, checks)
            assertEquals(8 * 384 * columns, framesRead)
            assertTrue(peaks.take(columns / 2).all { it == 0f })
            peaks.drop(columns / 2).forEach { assertEquals(.25059, it.toDouble(), .00001) }
        }
    }

    @Test fun closeUpIncludesAnIsolatedOneFramePeakAndReusesTheCachedWindow() = runBlocking {
        val frames = 2L * SAMPLE_RATE
        val path = files.newFile("impulse.pcm")
        RandomAccessFile(path, "rw").use {
            it.setLength(2 * frames)
            it.seek(2 * (frames - 7))
            it.write(0)
            it.write(128)
        }
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(path.name, frames)), finished = true)
        val book = ProjectSnapshot("book", "Impulse", listOf(take), TimelineState(spans = listOf(TimelineSpan(take.id, 0, frames))))
        val cache = WaveformCache(AudioRenderer(files.root))
        val key = cache.key(book, 0, frames)
        val peaks = cache.load(book, key)
        assertEquals(1f, peaks.last(), 0f)
        assertTrue(peaks.dropLast(1).all { it == 0f })
        assertSame(peaks, cache.load(book, key))
    }

    @Test fun chapterLabelsReuseTheWaveformButProcessingChangesInvalidateIt() {
        val cleanup = CleanupSettings(rumbleHz = 80.0)
        val chapter = Section("chapter", "First chapter", 0, cleanup = cleanup)
        val state = TimelineState(sections = listOf(chapter))
        val book = ProjectSnapshot("book", "Book", timeline = state)
        val cache = WaveformCache(AudioRenderer(files.root))
        val key = cache.key(book, 0, SAMPLE_RATE.toLong())
        fun editedKey(timeline: TimelineState) = cache.key(book.copy(timeline = timeline), key.start, key.end)

        assertEquals(key, editedKey(state.copy(sections = listOf(chapter.copy(title = "Renamed chapter")))))
        assertNotEquals(key, editedKey(state.copy(sections = listOf(chapter.copy(cleanup = null)))))
        assertNotEquals(key, editedKey(state.copy(effects = emptyList())))
    }

    @Test fun overviewShowsShortEditsBetweenSamplingPoints() {
        val duration = 480L * 60 * SAMPLE_RATE
        val insertedAt = duration / 2 + 100
        val layout = TimelineLayout(listOf(
            TimelineSpan("silence", 0, insertedAt),
            TimelineSpan("retake", 0, 2),
            TimelineSpan("silence", insertedAt, duration - 2),
        ))
        var retakeReads = 0
        val peaks = sampleOverviewPeaks(layout, 0, duration, 60, {}) { take, frame, buffer, count ->
            if (take == "retake") {
                retakeReads++
                assertEquals(0L, frame)
                assertEquals(2, count)
            }
            buffer.fill(if (take == "retake") 16384 else 0, 0, count)
        }
        assertEquals(1, retakeReads)
        assertEquals(.5f, peaks[30], 0f)
        assertEquals(1, peaks.count { it > 0f })
    }
}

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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import kotlin.math.abs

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
            val peaks = sampleOverviewPeaks(layout, 0L, layout.duration, columns, { checks++ }) { take, frame, buffer, count, offset ->
                assertTrue(count in 1..384)
                framesRead += count
                val value = if (take == "pause") 0 else {
                    assertTrue(frame in trim..(trim + 2 * half - count))
                    // A short pause near the center of each column should leave its surrounding speech visible.
                    val bin = 2 * half / (columns / 2)
                    if ((frame - trim) % bin in (bin * 3 / 8)..(bin * 5 / 8)) 0 else 16384
                }
                buffer.fill(value.toShort(), offset, offset + count)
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

    @Test fun longOverviewKeepsItsPeaksWhenASelectionOnlyChangesCleanup() {
        val duration = 7200L * SAMPLE_RATE
        val span = TimelineSpan("voice", 0, duration)
        val cache = WaveformCache(AudioRenderer(files.root))
        fun key(spans: List<TimelineSpan>) = cache.key(
            ProjectSnapshot("book", "Book", timeline = TimelineState(spans = spans)), 0, duration)
        val original = key(listOf(span))
        val half = duration / 2
        val left = span.copy(sourceEnd = half)
        val right = span.copy(sourceStart = half, processing = CleanupSettings(80.0))
        assertEquals(original, key(listOf(left, right)))
        assertNotEquals(original, key(listOf(left, right.copy(gainDb = -3.0))))
        assertNotEquals(original, key(listOf(left, right.copy(rate = 1.2))))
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
        val peaks = sampleOverviewPeaks(layout, 0, duration, 60, {}) { take, frame, buffer, count, offset ->
            if (take == "retake") {
                retakeReads++
                assertEquals(0L, frame)
                assertEquals(2, count)
            }
            buffer.fill(if (take == "retake") 16384 else 0, offset, offset + count)
        }
        assertEquals(1, retakeReads)
        assertEquals(.5f, peaks[30], 0f)
        assertEquals(1, peaks.count { it > 0f })
    }

    @Test fun batchedPeaksMatchCpuAcrossShortEditsAndAnOffloadFailure() {
        val layout = TimelineLayout(listOf(
            TimelineSpan("voice", 0, 2053, gainDb = -3.0),
            TimelineSpan("short", 0, 2),
            TimelineSpan("voice", 2053, 6000, gainDb = -6.0),
        ))
        fun overview(offload: WaveformPeaks? = null) =
            sampleOverviewPeaks(layout, 0, layout.duration, 20, {}, offload) { take, frame, samples, count, offset ->
                for (index in 0 until count) {
                    samples[offset + index] = if (take == "short") 1234 else ((frame + index) * 17).toShort()
                }
            }

        val expected = overview()
        for (fail in listOf(false, true)) {
            val batches = mutableListOf<Int>()
            val actual = overview { samples, windows, peaks ->
                batches += windows
                for (window in 0 until windows) {
                    val start = window * FRAMES_PER_SLICE
                    peaks[window] = (start until start + FRAMES_PER_SLICE).maxOf { abs(samples[it].toInt()) }
                }
                // A failed call can have written partial or invalid output.
                if (fail && batches.size == 2) {
                    peaks.fill(0)
                    false
                } else true
            }
            assertArrayEquals(expected, actual, 0f)
            assertEquals(if (fail) listOf(64, 64) else listOf(64, 64, 34), batches)
        }
    }

    @Test fun batchDestinationOffsetIsPreservedAcrossPcmChunks() {
        val first = files.newFile("first.pcm").apply { writeBytes(byteArrayOf(10, 0, 20, 0)) }
        val second = files.newFile("second.pcm").apply { writeBytes(byteArrayOf(-1, -1, 0, -128)) }
        val take = SourceTake("voice", TakeKind.RECORDING,
            listOf(PcmChunk(first.name, 2), PcmChunk(second.name, 2)), finished = true)
        val batch = ShortArray(FRAMES_PER_SLICE * 2) { 123 }
        PcmFiles(files.root, listOf(take)).use { pcm ->
            pcm.read(take, 1, batch, count = 3, targetOffset = FRAMES_PER_SLICE)
        }
        assertArrayEquals(shortArrayOf(123, 20, -1, Short.MIN_VALUE, 123),
            batch.copyOfRange(FRAMES_PER_SLICE - 1, FRAMES_PER_SLICE + 4))
    }
}

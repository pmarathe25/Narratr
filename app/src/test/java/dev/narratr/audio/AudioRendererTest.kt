package dev.narratr.audio

import dev.narratr.data.CleanupSettings
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineJoin
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioRendererTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun switchingCleanupMidBufferWritesEachFrameInTheChosenMode() {
        val take = source(temporary.root, "voice", 6_000) { tone(it, 70, 8_000) }
        val book = ProjectSnapshot("project", "Comparison", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
            cleanup = CleanupSettings(rumbleHz = 120.0),
        ))
        val renderer = AudioRenderer(temporary.root)
        val start = 57
        val cleanedFrom = 878
        val originalFrom = 3_109
        val end = 5_233
        val expected = rendered(renderer, book, start.toLong(), end.toLong(), cleaned = false)
        val filtered = rendered(renderer, book, cleanedFrom.toLong(), originalFrom.toLong())
        assertTrue(filtered[100] != expected[cleanedFrom - start + 100])
        filtered.copyInto(expected, cleanedFrom - start)
        val actual = ShortArray(expected.size)
        val choice = AtomicBoolean(false)
        var frame = start
        renderer.renderPlayback(book, start.toLong(), end.toLong(), choice) { samples, offset, count ->
            val boundary = when {
                frame < cleanedFrom -> cleanedFrom
                frame < originalFrom -> originalFrom
                else -> end
            }
            val accepted = minOf(count, 79, boundary - frame)
            samples.copyInto(actual, frame - start, offset, offset + accepted)
            frame += accepted
            choice.set(frame in cleanedFrom until originalFrom)
            accepted
        }
        assertEquals(end, frame)
        assertArrayEquals(expected, actual)
    }

    @Test
    fun retakeCrossfadesBothJoinsWithForwardSourceHandles() {
        val root = temporary.root
        val original = source(root, "original", 1_200) { (it * 10).toShort() }
        val retake = source(root, "retake", 300, TakeKind.RETAKE) { (-15_000 + it).toShort() }
        val book = ProjectSnapshot(
            "project", "Retake", listOf(original, retake),
            TimelineState(
                spans = listOf(
                    TimelineSpan(original.id, 0, 400),
                    TimelineSpan(retake.id, 0, 300),
                    TimelineSpan(original.id, 800, 1_200),
                ),
                joins = listOf(TimelineJoin(400, 80), TimelineJoin(700, 80)),
            ),
        )
        val renderer = AudioRenderer(root)
        val samples = rendered(renderer, book)
        assertEquals(1_100, samples.size)
        assertEquals(3_990, samples[399].toInt())
        assertEquals(4_000, samples[400].toInt())
        assertEquals(-14_921, samples[479].toInt())
        assertEquals(-14_780, samples[620].toInt())
        assertEquals(7_990, samples[699].toInt())
        assertEquals(8_000, samples[700].toInt())
        assertTrue(samples[401] > samples[400])
        assertTrue(samples[698] < samples[699])
        assertArrayEquals(samples.copyOfRange(390, 710), rendered(renderer, book, 390, 710))
    }

    @Test
    fun loudnessAndCeilingAreAppliedAcrossTheBookAndRangePlaybackMatchesTheMaster() {
        val root = temporary.root
        val take = source(root, "dynamics", 4 * SAMPLE_RATE) {
            if (it in SAMPLE_RATE..SAMPLE_RATE + 96) tone(it, 10_500, 31_000) else tone(it, 440, 2_200)
        }
        val book = ProjectSnapshot(
            "project", "Dynamics", listOf(take),
            TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount))),
        )
        val renderer = AudioRenderer(root)
        val profile = renderer.scanMastering(book)
        val mastered = rendered(renderer, book, profile = profile)
        val meter = LoudnessMeter()
        val peak = TruePeakMeter()
        for (sample in mastered) {
            meter.add(normalized(sample).toDouble())
            peak.add(normalized(sample).toDouble())
        }
        assertEquals(-19.0, meter.integrated(), 0.25)
        assertTrue(20 * log10(peak.peak()) <= -2)
        assertEquals(-19.0, profile.outputLufs, 0.25)
        val start = SAMPLE_RATE.toLong() - 15
        val end = start + 190
        assertArrayEquals(
            mastered.copyOfRange(start.toInt(), end.toInt()),
            rendered(renderer, book, start, end, profile = profile),
        )
    }

    private fun source(
        root: File,
        id: String,
        frames: Int,
        kind: TakeKind = TakeKind.RECORDING,
        sample: (Int) -> Short,
    ): SourceTake {
        val path = "$id.pcm"
        File(root, path).outputStream().buffered().use { stream ->
            for (frame in 0 until frames) stream.pcm(sample(frame))
        }
        return SourceTake(id, kind, listOf(PcmChunk(path, frames.toLong())), finished = true)
    }

    private fun OutputStream.pcm(sample: Short) {
        write(sample.toInt() and 0xff)
        write((sample.toInt() ushr 8) and 0xff)
    }

    private fun tone(frame: Int, hz: Int, amplitude: Int): Short =
        (amplitude * sin(2 * PI * hz * frame / SAMPLE_RATE)).toInt().toShort()

    private fun rendered(
        renderer: AudioRenderer,
        book: ProjectSnapshot,
        start: Long = 0,
        end: Long = book.durationFrames,
        cleaned: Boolean = true,
        profile: MasteringProfile? = null,
    ): ShortArray {
        val result = ShortArray((end - start).toInt())
        var offset = 0
        renderer.render(book, start, end, cleaned, profile) { samples, count ->
            samples.copyInto(result, offset, 0, count)
            offset += count
        }
        assertEquals(result.size, offset)
        return result
    }
}

package dev.narratr.audio

import dev.narratr.data.CleanupSettings
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import java.io.File
import java.io.OutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.random.Random
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeechCleanupTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun roomToneReducesSteadyBackgroundWithoutMutatingSource() {
        val root = temporary.root
        val room = source(root, "room", SAMPLE_RATE, TakeKind.ROOM_TONE) { tone(it, 180, 800) }
        val narration = source(root, "narration", 2 * SAMPLE_RATE) { tone(it, 180, 800) }
            .copy(roomToneTakeId = room.id)
        val book = ProjectSnapshot(
            "project", "Room noise", listOf(room, narration),
            TimelineState(
                spans = listOf(TimelineSpan(narration.id, 0, narration.frameCount)),
                cleanup = CleanupSettings(noiseReduction = 1.0),
            ),
        )
        val renderer = AudioRenderer(root)
        val cleaned = rendered(renderer, book, SAMPLE_RATE.toLong())
        val original = rendered(renderer, book, SAMPLE_RATE.toLong(), cleaned = false)
        assertTrue(energy(cleaned) < energy(original) / 30)
        assertEquals(tone(SAMPLE_RATE + 91, 180, 800), original[91])
        val moderate = book.copy(timeline = book.timeline.copy(cleanup = CleanupSettings(noiseReduction = .65)))
        val automatic = moderate.copy(takes = listOf(room, narration.copy(roomToneTakeId = null)))
        assertTrue(energy(rendered(renderer, moderate, SAMPLE_RATE.toLong())) <
            energy(rendered(renderer, automatic, SAMPLE_RATE.toLong())) / 2)
    }

    @Test
    fun unprofiledNoiseIsSuppressedAndStrengthMixKeepsEveryFrameAligned() {
        val random = Random(42)
        val size = SAMPLE_RATE + 137
        val noise = ShortArray(size) { random.nextInt(-2000, 2001).toShort() }
        val take = source(temporary.root, "unprofiled", size) { noise[it] }
        val raw = ProjectSnapshot("project", "Noise", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, size.toLong())),
        ))
        val renderer = AudioRenderer(temporary.root)
        fun cleaned(strength: Double) = raw.copy(timeline = raw.timeline.copy(
            cleanup = CleanupSettings(noiseReduction = strength),
        ))
        val wet = rendered(renderer, cleaned(1.0))
        assertTrue(energy(wet.copyOfRange(SAMPLE_RATE / 2, size)) < energy(noise) / 10)
        assertArrayEquals(noise, rendered(renderer, raw))
        val half = rendered(renderer, cleaned(.5))
        for (i in noise.indices) {
            assertTrue(abs(2 * half[i] - noise[i] - wet[i]) <= 2)
        }
        // An off-hop seek warmed from the same source origin should match the full render.
        assertArrayEquals(wet.copyOfRange(439, 1409), rendered(renderer, cleaned(1.0), 439, 1409))
        assertArrayEquals(noise, rendered(renderer, cleaned(1.0), cleaned = false))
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

    private fun energy(samples: ShortArray): Double = samples.sumOf {
        val sample = it.toDouble()
        sample * sample
    } / samples.size

    private fun rendered(
        renderer: AudioRenderer,
        book: ProjectSnapshot,
        start: Long = 0,
        end: Long = book.durationFrames,
        cleaned: Boolean = true,
    ): ShortArray {
        val result = ShortArray((end - start).toInt())
        var offset = 0
        renderer.render(book, start, end, cleaned) { samples, count ->
            samples.copyInto(result, offset, 0, count)
            offset += count
        }
        assertEquals(result.size, offset)
        return result
    }
}

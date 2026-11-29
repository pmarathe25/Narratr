package dev.narratr.audio

import dev.narratr.data.AudioEffect
import dev.narratr.data.CleanupSettings
import dev.narratr.data.EffectKind
import dev.narratr.data.EffectScope
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourceRange
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineEditor
import dev.narratr.data.TimelineJoin
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.data.changeEffect
import java.io.File
import java.io.OutputStream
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
    fun selectionMasteringIsReversibleAndMatchesPlaybackAtBothEdges() {
        val take = source(temporary.root, "source", 3 * SAMPLE_RATE) { tone(it, 380, 1200) }
        val state = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount)), normalizationLufs = null)
        val book = ProjectSnapshot("range", "Excerpt", listOf(take), state)
        val renderer = AudioRenderer(temporary.root)
        val start = SAMPLE_RATE.toLong() + 83
        val end = start + SAMPLE_RATE + 27
        val scope = EffectScope(passage = listOf(SourceRange(take.id, start, end)))
        val effect = AudioEffect(EffectKind.NORMALIZE, scope, -18.0)
        fun output(timeline: TimelineState, first: Long = 0, last: Long = take.frameCount): ShortArray {
            val result = ShortArray((last - first).toInt())
            var cursor = 0
            renderer.renderMastered(book.copy(timeline = timeline), {}, {}, first, last) { data, count ->
                data.copyInto(result, cursor, 0, count)
                cursor += count
            }
            assertEquals(result.size, cursor)
            return result
        }
        val original = output(state)
        val applied = state.changeEffect(effect)
        val master = output(applied)
        assertArrayEquals(original.copyOfRange(0, start.toInt()), master.copyOfRange(0, start.toInt()))
        assertArrayEquals(original.copyOfRange(end.toInt(), original.size), master.copyOfRange(end.toInt(), master.size))
        val meter = LoudnessMeter()
        for (i in start.toInt() until end.toInt()) meter.add(normalized(master[i]).toDouble())
        assertEquals(-18.0, meter.integrated(), .2)
        assertArrayEquals(master.copyOfRange(start.toInt()-32, end.toInt()+32), output(applied, start-32, end+32))
        val trim = AudioEffect(EffectKind.GAIN, scope, -6.0)
        val quiet = output(applied.changeEffect(trim))
        val quieter = LoudnessMeter()
        for (i in start.toInt() until end.toInt()) quieter.add(normalized(quiet[i]).toDouble())
        assertEquals(-24.0, quieter.integrated(), .2)
        // The book target keeps its full measurement when a local override is added.
        val dynamicTake = source(temporary.root, "dynamic", 3 * SAMPLE_RATE) {
            tone(it, 380, if (it.toLong() in start until end) 12000 else 2300)
        }
        val dynamic = book.copy(takes = listOf(dynamicTake), timeline = TimelineState(
            spans = listOf(TimelineSpan(dynamicTake.id, 0, dynamicTake.frameCount))))
        fun prefix(project: ProjectSnapshot): ShortArray {
            val pcm = ShortArray(start.toInt())
            var offset = 0
            renderer.renderMastered(project, {}, {}, end = start) { data, count ->
                data.copyInto(pcm, offset, 0, count)
                offset += count
            }
            return pcm
        }
        val local = effect.copy(scope = EffectScope(passage = listOf(SourceRange(dynamicTake.id, start, end))))
        assertArrayEquals(prefix(dynamic), prefix(dynamic.copy(timeline = dynamic.timeline.changeEffect(local))))
        val bypassed = applied.changeEffect(effect.copy(enabled = false))
        assertArrayEquals(original, output(bypassed))
        assertArrayEquals(master, output(bypassed.changeEffect(effect)))
        assertArrayEquals(original, output(applied.changeEffect(effect, remove = true)))
        assertArrayEquals(original, rendered(renderer, book))
    }

    @Test
    fun adjustingOutputGainReusesTheBookMeasurementWhileCleanupAndTempoAreRemeasured() {
        val take = source(temporary.root, "voice", SAMPLE_RATE) { tone(it, 380, 2000) }
        val original = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount)))
        val normalized = original.changeEffect(AudioEffect(EffectKind.NORMALIZE, EffectScope(), -19.0))
        val renderer = AudioRenderer(temporary.root)
        fun analysisReads(state: TimelineState): Int {
            var reads = 0
            var beforePlayback = 0
            val book = ProjectSnapshot("id", "Book", listOf(take), state)
            renderer.renderMastered(book, { reads++ }, { beforePlayback = reads }, end = 1024) { _, _ -> }
            return beforePlayback
        }
        assertTrue(analysisReads(normalized) > 0)
        val passage = EffectScope(passage = listOf(SourceRange(take.id, 1000, 10000)))
        val gain = AudioEffect(EffectKind.GAIN, passage, -6.0)
        val trimmed = normalized.changeEffect(gain)
        assertEquals(0, analysisReads(trimmed))
        assertEquals(0, analysisReads(trimmed.changeEffect(gain.copy(value = 3.0))))
        val cleaned = trimmed.changeEffect(AudioEffect(EffectKind.RUMBLE, passage, 60.0))
        assertTrue(analysisReads(cleaned) > 0)
        assertTrue(analysisReads(cleaned.changeEffect(AudioEffect(EffectKind.TEMPO, passage, 1.25))) > 0)
    }

    @Test
    fun unchangedPcmIsExactAcrossBlocksAndFileBoundaries() {
        val first = ShortArray(AUDIO_BLOCK + 21) { (it * 113).toShort() }
        val second = ShortArray(AUDIO_BLOCK + 7) { (-it * 231).toShort() }
        first[0] = Short.MIN_VALUE
        second[0] = Short.MAX_VALUE
        val take1 = source(temporary.root, "first", first.size) { first[it] }
        val take2 = source(temporary.root, "second", second.size) { second[it] }
        val take = take1.copy(chunks = take1.chunks + take2.chunks)
        val book = ProjectSnapshot("project", "Chunks", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
        ))
        val renderer = AudioRenderer(temporary.root)
        val expected = first + second
        assertArrayEquals(expected, rendered(renderer, book))
        assertArrayEquals(expected.copyOfRange(3, expected.size - 5), rendered(renderer, book, 3, take.frameCount - 5))
    }

    @Test
    fun tempoWindowReuseKeepsSeeksIdenticalToASingleRender() {
        val root = temporary.root
        val take = source(root, "tempo", 32 * SAMPLE_RATE) { frame ->
            tone(frame, 200 + frame / SAMPLE_RATE, 8_000)
        }
        val book = ProjectSnapshot("project", "Tempo", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount, rate = 0.8)),
        ))
        val renderer = AudioRenderer(root)
        val full = rendered(renderer, book)
        val start = 36 * SAMPLE_RATE - 5_000
        val end = start + 20_000
        assertArrayEquals(full.copyOfRange(start, end), rendered(renderer, book, start.toLong(), end.toLong()))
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

        val midpoint = SAMPLE_RATE.toLong()
        val bypassed = TimelineEditor.setCleanupEnabled(book.timeline, midpoint, book.durationFrames, false)
        val partial = rendered(renderer, book.copy(timeline = bypassed))
        assertArrayEquals(original, partial.copyOfRange(SAMPLE_RATE, 2 * SAMPLE_RATE))
        assertArrayEquals(rendered(renderer, book, 0L, midpoint), partial.copyOfRange(0, SAMPLE_RATE))
        assertEquals(book.timeline, TimelineEditor.setCleanupEnabled(bypassed, midpoint, book.durationFrames, true))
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
        val streamed = ShortArray(mastered.size)
        var measured = false
        var written = 0
        renderer.renderMastered(book, checkActive = {}, onMeasured = { measured = true }) { samples, count ->
            assertTrue(measured)
            samples.copyInto(streamed, written, 0, count)
            written += count
        }
        assertEquals(mastered.size, written)
        assertArrayEquals(mastered, streamed)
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

    @Test
    fun automaticCleanupStartsAtTheSectionBoundaryWithinOneTake() {
        val room = source(temporary.root, "sample", SAMPLE_RATE, TakeKind.ROOM_TONE) { tone(it, 180, 800) }
        val voice = source(temporary.root, "voice", SAMPLE_RATE * 3) { tone(it, 180, 800) }.copy(roomToneTakeId = room.id)
        val second = SAMPLE_RATE.toLong()
        val book = ProjectSnapshot("p", "Two sections", listOf(room, voice), TimelineState(
            spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)),
            sections = listOf(Section("a", "First", 0), Section("b", "Second", second, CleanupSettings(automatic = true))),
        ))
        val renderer = AudioRenderer(temporary.root)
        val cleaned = rendered(renderer, book)
        val raw = rendered(renderer, book, cleaned = false)
        assertArrayEquals(raw.copyOf(SAMPLE_RATE), cleaned.copyOf(SAMPLE_RATE))
        assertTrue(energy(cleaned.copyOfRange(SAMPLE_RATE, cleaned.size)) < energy(raw.copyOfRange(SAMPLE_RATE, raw.size)) / 3)
        assertArrayEquals(cleaned.copyOfRange(SAMPLE_RATE, cleaned.size), rendered(renderer, book, second))
    }

    @Test
    fun roomSampleMeasurementUsesEachPassagesCleanupMode() {
        val room = source(temporary.root, "room", SAMPLE_RATE, TakeKind.ROOM_TONE) {
            tone(it, 180, if (it < SAMPLE_RATE / 3) 8000 else 300)
        }
        val voice = source(temporary.root, "voice", SAMPLE_RATE * 2) { tone(it, 180, 700) }.copy(roomToneTakeId = room.id)
        val second = SAMPLE_RATE.toLong()
        val passage = EffectScope(passage = listOf(SourceRange(voice.id, second, voice.frameCount)))
        val timeline = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)), effects = emptyList())
            .changeEffect(AudioEffect(EffectKind.NOISE, EffectScope(), 1.0))
            .changeEffect(AudioEffect(EffectKind.NOISE, passage, -1.0))
        val book = ProjectSnapshot("p", "Room sample", listOf(room, voice), timeline)
        val renderer = AudioRenderer(temporary.root)
        assertArrayEquals(rendered(renderer, book, second), rendered(renderer, book).copyOfRange(SAMPLE_RATE, SAMPLE_RATE * 2))
    }

    @Test
    fun matchingARetakeAccountsForItsInheritedOutputGain() {
        val voice = source(temporary.root, "voice", SAMPLE_RATE * 3) { tone(it, 440, 1200) }
        val retake = source(temporary.root, "retake", SAMPLE_RATE, TakeKind.RETAKE) { tone(it, 440, 1200) }
        val timeline = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)), effects = emptyList())
            .changeEffect(AudioEffect(EffectKind.GAIN, EffectScope(), 6.0))
        val book = ProjectSnapshot("p", "Level match", listOf(voice), timeline)
        val estimate = AudioRenderer(temporary.root).estimateRetakeGain(book, SAMPLE_RATE.toLong(), SAMPLE_RATE * 2L, retake)
        assertEquals(0.0, estimate, 0.05)
    }

    @Test
    fun boostingAPassageRaisesOnlyTheSelectedSamples() {
        val voice = source(temporary.root, "voice", 900) { 1000.toShort() }
        val timeline = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)))
        val book = ProjectSnapshot("p", "Volume", listOf(voice), TimelineEditor.gain(timeline, 300, 600, 6.0))
        val output = rendered(AudioRenderer(temporary.root), book)
        assertArrayEquals(ShortArray(900) { if (it in 300 until 600) 1995 else 1000 }, output)
    }

    @Test
    fun exportsHonorTheNormalizationTargetAndOffSetting() {
        val voice = source(temporary.root, "voice", SAMPLE_RATE * 2) { tone(it, 440, 1000) }
        val timeline = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)), normalizationLufs = -23.0)
        val book = ProjectSnapshot("p", "Loudness", listOf(voice), timeline)
        val renderer = AudioRenderer(temporary.root)
        assertEquals(-23.0, renderer.scanMastering(book).outputLufs, 0.25)
        val output = ShortArray(voice.frameCount.toInt())
        var offset = 0
        renderer.renderMastered(book.copy(timeline = timeline.copy(normalizationLufs = null)), {}, {}) { samples, count ->
            samples.copyInto(output, offset, 0, count)
            offset += count
        }
        assertArrayEquals(rendered(renderer, book), output)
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

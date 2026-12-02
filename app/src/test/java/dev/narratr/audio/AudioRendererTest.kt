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
import dev.narratr.data.effectRack
import dev.narratr.data.resolveRack
import dev.narratr.data.keepVersion
import dev.narratr.data.withEdit
import dev.narratr.data.prepareTake
import dev.narratr.data.previewTake
import dev.narratr.data.ORIGINAL_TAKE_VERSION
import java.io.File
import java.io.OutputStream
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioRendererTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun automaticCleanupRepairsShortClicksAcrossPcmChunksAndSeeks() {
        val size = AUDIO_BLOCK
        val clean = source(temporary.root, "clean", 2 * size) { 120 }
        val left = source(temporary.root, "left", size) { if (it == size - 1) 24_000 else 120 }
        val right = source(temporary.root, "right", size) { if (it < 2) -20_000 else 120 }
        val damaged = left.copy(chunks = left.chunks + right.chunks)
        fun book(take: SourceTake) = ProjectSnapshot("clicks", "Click repair", listOf(take),
            TimelineState(spans = listOf(TimelineSpan(take.id, 0L, take.frameCount)),
                cleanup = CleanupSettings(automatic = true), normalizationLufs = null))

        val renderer = AudioRenderer(temporary.root)
        val expected = rendered(renderer, book(clean))
        val repaired = rendered(renderer, book(damaged))
        assertArrayEquals(expected, repaired)
        assertArrayEquals(repaired.copyOfRange(size, size + 7),
            rendered(renderer, book(damaged), start = size.toLong(), end = size + 7L))
        assertEquals((-20_000).toShort(), rendered(renderer, book(damaged), cleaned = false)[size])
    }

    @Test
    fun automaticCleanupInfersNoiseWhenRoomToneAudioIsUnavailable() {
        val random = Random(19)
        val voice = source(temporary.root, "voice", 2 * SAMPLE_RATE) {
            (random.nextInt(-700, 701) + if (it < SAMPLE_RATE) 0 else tone(it, 180, 4_000)).toShort()
        }
        val room = SourceTake("room", TakeKind.ROOM_TONE, listOf(PcmChunk("room.pcm", SAMPLE_RATE.toLong())),
            finished = true)
        val state = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)),
            cleanup = CleanupSettings(automatic = true))
        val book = ProjectSnapshot("missing-room", "Missing room tone", listOf(voice), state)
        val renderer = AudioRenderer(temporary.root)
        val expected = rendered(renderer, book)
        val linked = voice.copy(roomToneTakeId = room.id)
        assertArrayEquals(expected, rendered(renderer, book.copy(takes = listOf(linked))))
        assertArrayEquals(expected, rendered(renderer, book.copy(takes = listOf(linked, room))))
        File(temporary.root, "room.pcm").writeBytes(ByteArray(64))
        assertArrayEquals(expected, rendered(renderer, book.copy(takes = listOf(linked, room))))
    }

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
        for (kind in listOf(EffectKind.COMPRESSOR, EffectKind.DEESSER)) {
            assertTrue(analysisReads(cleaned.changeEffect(AudioEffect(kind, passage, 0.5))) > 0)
        }
        val eq = AudioEffect(EffectKind.EQUALIZER, passage, 0.0, eqBandsDb = listOf(0.0, 4.0, 0.0, 0.0, 0.0))
        assertTrue(analysisReads(cleaned.changeEffect(eq)) > 0)
    }

    @Test
    fun scopedVoiceEffectsSurviveSerializationAndMatchSoughtPreviewAtTempo() {
        val take = source(temporary.root, "voice", SAMPLE_RATE * 5) {
            (tone(it, 300, 8400) + tone(it, 7200, 4400)).toShort()
        }
        val state = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount)), normalizationLufs = null)
            .changeEffect(AudioEffect(EffectKind.TEMPO, EffectScope(), 1.1))
        val book = ProjectSnapshot("id", "Voice FX", listOf(take), state)
        val scope = EffectScope(passage = listOf(SourceRange(take.id, SAMPLE_RATE / 2L, 4L * SAMPLE_RATE)))
        val eq = AudioEffect(EffectKind.EQUALIZER, scope, 0.0, eqBandsDb = listOf(0.0, 6.0, 0.0, -3.0, 0.0))
        val compressor = AudioEffect(EffectKind.COMPRESSOR, scope, .8)
        val deEsser = AudioEffect(EffectKind.DEESSER, scope, .7)
        val renderer = AudioRenderer(temporary.root)
        val edited = state.changeEffect(eq).changeEffect(compressor).changeEffect(deEsser)
        val persisted = kotlinx.serialization.json.Json.decodeFromString<TimelineState>(
            kotlinx.serialization.json.Json.encodeToString(TimelineState.serializer(), edited))
        assertEquals(edited, persisted)
        val original = rendered(renderer, book)
        val full = rendered(renderer, book.copy(timeline = persisted))
        val from = persisted.spans.first().frameCount.toInt()
        val to = full.size - persisted.spans.last().frameCount.toInt()
        assertArrayEquals(original.copyOf(from), full.copyOf(from))
        assertArrayEquals(original.copyOfRange(to, original.size), full.copyOfRange(to, full.size))
        assertTrue(!original.copyOfRange(from, to).contentEquals(full.copyOfRange(from, to)))
        // Audition after the warmup window through the same entry point as an export.
        val seek = 3L * SAMPLE_RATE + 87
        val preview = mutableListOf<Short>()
        renderer.renderMastered(book.copy(timeline = persisted), {}, {}, seek, seek + 3100) { samples, count ->
            for (i in 0 until count) preview.add(samples[i])
        }
        assertArrayEquals(full.copyOfRange(seek.toInt(), seek.toInt() + 3100), preview.toShortArray())
        val bypass = persisted.changeEffect(eq.copy(enabled = false)).changeEffect(compressor.copy(enabled = false))
            .changeEffect(deEsser, remove = true)
        assertArrayEquals(original, rendered(renderer, book.copy(timeline = bypass)))
    }

    @Test
    fun normalizationMeasuresTheProcessedVoiceAndOutputGainFollowsCompression() {
        val take = source(temporary.root, "speech", 2 * SAMPLE_RATE) { tone(it, 1000, 14000) }
        val scope = EffectScope()
        val state = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount)))
            .changeEffect(AudioEffect(EffectKind.COMPRESSOR, scope, 1.0))
            .changeEffect(AudioEffect(EffectKind.EQUALIZER, scope, 0.0, eqBandsDb = listOf(0.0, 0.0, 3.0, 0.0, 0.0)))
        val renderer = AudioRenderer(temporary.root)
        fun loudness(timeline: TimelineState): Double {
            val book = ProjectSnapshot("p", "Levels", listOf(take), timeline)
            val meter = LoudnessMeter()
            renderer.renderMastered(book, {}, {}) { samples, count ->
                for (i in 0 until count) meter.add(normalized(samples[i]).toDouble())
            }
            return meter.integrated()
        }
        assertEquals(-19.0, loudness(state), .20)
        assertEquals(-25.0, loudness(state.changeEffect(AudioEffect(EffectKind.GAIN, scope, -6.0))), .20)
    }

    @Test
    fun revertingRetakeAcrossTakesRestoresTheOriginalMasteredExportSampleForSample() {
        val one = source(temporary.root, "first", SAMPLE_RATE) { tone(it, 310, 8000) }
        val two = source(temporary.root, "second", SAMPLE_RATE) { tone(it, 430, 1500) }
        val replacement = source(temporary.root, "dub", SAMPLE_RATE / 2, TakeKind.RETAKE) { tone(it, 520, 2800) }
        val timeline = TimelineState(spans = listOf(TimelineSpan(one.id, 0, one.frameCount), TimelineSpan(two.id, 0, two.frameCount)),
            joins = listOf(TimelineJoin(one.frameCount, 480)), sections = listOf(Section("intro", "Intro", 0)))
        val book = ProjectSnapshot("p", "Takes", listOf(one, two, replacement), timeline)
        val renderer = AudioRenderer(temporary.root)
        fun export(project: ProjectSnapshot): ShortArray {
            val result = ShortArray(project.durationFrames.toInt())
            var offset = 0
            renderer.renderMastered(project, {}, {}) { samples, count ->
                samples.copyInto(result, offset, 0, count)
                offset += count
            }
            assertEquals(result.size, offset)
            return result
        }
        val source = export(book)
        val cut = book.withEdit(TimelineEditor.remove(book.timeline, 0, book.durationFrames))
        assertEquals(0L, cut.durationFrames)
        assertArrayEquals(source, export(cut.copy(timeline = cut.undo.single())))
        val kept = book.prepareTake(replacement.id, SAMPLE_RATE * 3L / 4, SAMPLE_RATE * 3L / 2)
            .keepVersion(replacement.id, replacement.id, 2.0, 240, true)
        val active = kept.previewTake(replacement.id, replacement.id).book
        assertTrue(!source.contentEquals(export(active)))
        val originalPreview = active.previewTake(replacement.id, ORIGINAL_TAKE_VERSION)
        assertArrayEquals(source, export(originalPreview.book))
        assertArrayEquals(source, export(kept))
        val local = EffectScope(passage = listOf(SourceRange(one.id, SAMPLE_RATE * 3L / 4, one.frameCount)))
        val applied = kept.copy(timeline = kept.timeline.changeEffect(AudioEffect(EffectKind.GAIN, local, -6.0)))
        val alternative = applied.previewTake(replacement.id, replacement.id)
        // One third of the original region now takes up one third of the shorter recording.
        val from = alternative.start + 1000
        val to = from + 2500
        val dry = rendered(renderer, active, from, to)
        val adjusted = rendered(renderer, alternative.book, from, to)
        assertEquals(-6.0, 10 * log10(energy(adjusted) / energy(dry)), .02)
        assertArrayEquals(export(applied), export(alternative.book.previewTake(replacement.id, ORIGINAL_TAKE_VERSION).book))
    }

    @Test
    fun sectionAndSelectionBypassesSilenceOnlyTheInheritedEffectInsideTheirOwnRanges() {
        val take = source(temporary.root, "voice", 1000) { 1000.toShort() }
        val original = TimelineState(spans = listOf(TimelineSpan("voice", 0, 1000)), normalizationLufs = null,
            sections = listOf(Section("a", "A", 0), Section("b", "B", 500)))
        val section = EffectScope("b")
        val bookGain = AudioEffect(EffectKind.GAIN, EffectScope(), 6.0)
        val bypass = bookGain.copy(scope = section, enabled = false)
        val restored = bookGain.copy(scope = EffectScope(passage = listOf(SourceRange("voice", 600, 700))))
        val localOff = bypass.copy(scope = EffectScope(passage = listOf(SourceRange("voice", 200, 300))))
        val state = original.changeEffect(bookGain).changeEffect(bypass).changeEffect(restored).changeEffect(localOff)
        val book = ProjectSnapshot("p", "Bypass", listOf(take), state)
        assertArrayEquals(ShortArray(1000) { if (it < 200 || it in 300 until 500 || it in 600 until 700) 1995 else 1000 },
            rendered(AudioRenderer(temporary.root), book))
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
    fun crossfadeKeepsTheCleanupOfEachLegacySection() {
        val root = temporary.root
        val before = source(root, "before", SAMPLE_RATE * 2) { 8_000 }
        val after = source(root, "after", SAMPLE_RATE * 2) { 16_000 }
        val join = SAMPLE_RATE.toLong()
        val state = TimelineState(
            spans = listOf(TimelineSpan(before.id, 0, join), TimelineSpan(after.id, join, join * 2)),
            sections = listOf(Section("intro", "Intro", 0), Section("second", "Second", join, CleanupSettings(rumbleHz = 80.0))),
            joins = listOf(TimelineJoin(join, 480)),
        )
        val book = ProjectSnapshot("book", "Legacy", listOf(before, after), state)
        val modern = book.copy(timeline = state.copy(effects = state.effectRack()).resolveRack())
        val renderer = AudioRenderer(root)
        val start = join - 520
        val end = join + 520
        val expected = rendered(renderer, modern, start, end)
        assertArrayEquals(expected, rendered(renderer, book, start, end))
        assertArrayEquals(expected.copyOfRange(480, 640), rendered(renderer, book, start + 480, start + 640))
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
    fun autoSuppressesFanAndMicStaticUnderSpeechAcrossSeeks() {
        val root = temporary.root
        val random = Random(71)
        val length = 3 * SAMPLE_RATE
        val quiet = SAMPLE_RATE / 2
        val voiceEnd = length - quiet
        val clean = ShortArray(length) { frame ->
            if (frame !in quiet until voiceEnd) 0 else {
                val envelope = (0.35 + 0.65 * sin(2 * PI * 2.5 * frame / SAMPLE_RATE).let { it * it })
                ((tone(frame, 151, 2100) + tone(frame, 302, 1400) +
                    tone(frame, 906, 900) + tone(frame, 2718, 360)) * envelope).toInt().toShort()
            }
        }
        for (kind in listOf("fan", "static")) {
            fun noise(frame: Int): Int = if (kind == "fan") {
                tone(frame, 180, 430) + tone(frame, 360, 210) + random.nextInt(-100, 101)
            } else {
                random.nextInt(-390, 391) - random.nextInt(-180, 181)
            }
            val room = source(root, "room-$kind", length, TakeKind.ROOM_TONE) { frame ->
                // A loud sound in one group must not set the noise floor for the whole take.
                (noise(frame) + if (frame in 13_000..18_000) tone(frame, 906, 10_000).toInt() else 0).toShort()
            }
            val mixed = source(root, "voice-$kind", length) { frame ->
                (clean[frame] + noise(frame + 547)).toShort()
            }.copy(roomToneTakeId = room.id)
            val book = ProjectSnapshot("p-$kind", "Narration", listOf(room, mixed), TimelineState(
                spans = listOf(TimelineSpan(mixed.id, 0, mixed.frameCount)),
                cleanup = CleanupSettings(80.0, automatic = true),
                normalizationLufs = null,
            ))
            val renderer = AudioRenderer(root)
            val processed = rendered(renderer, book)
            val original = rendered(renderer, book, cleaned = false)
            val highPass = RumbleFilter(80.0)
            val target = ShortArray(length) { pcm16(highPass.process(normalized(clean[it]).toDouble()).toFloat()) }
            fun speechError(samples: ShortArray) = (quiet until voiceEnd).sumOf { frame ->
                val delta = samples[frame].toDouble() - target[frame]
                delta * delta
            }
            assertTrue("$kind must be reduced under speech", speechError(processed) < speechError(original) * 0.5)
            assertTrue("$kind must be reduced in pauses",
                energy(processed.copyOfRange(2000, quiet)) < energy(original.copyOfRange(2000, quiet)) * 0.125)
            val seek = NOISE_RENDER_BLOCK - 173
            val range = processed.copyOfRange(seek, length)
            assertArrayEquals(range, rendered(renderer, book, seek.toLong()))
            assertArrayEquals(processed.copyOfRange(length - 9, length), rendered(renderer, book, length - 9L))
            val playbackOrExport = ShortArray(range.size)
            var offset = 0
            renderer.renderMastered(book, {}, {}, start = seek.toLong()) { samples, count ->
                samples.copyInto(playbackOrExport, offset, 0, count)
                offset += count
            }
            assertEquals(range.size, offset)
            assertArrayEquals(range, playbackOrExport)
        }
    }

    @Test
    fun steadyHumIsRemovedUnderANearbyVoiceHarmonic() {
        val root = temporary.root
        val length = 3 * SAMPLE_RATE
        val room = source(root, "hum", length, TakeKind.ROOM_TONE) { tone(it, 120, 1400) }
        val clean = ShortArray(length) { frame ->
            (tone(frame, 132, 1250) + tone(frame, 264, 460) + tone(frame, 396, 235)).toShort()
        }
        val voice = source(root, "voice", length) { frame ->
            (clean[frame] + tone(frame + 251, 120, 1400)).toShort()
        }.copy(roomToneTakeId = room.id)
        val book = ProjectSnapshot("book", "Narration near hum", listOf(room, voice), TimelineState(
            spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)),
            cleanup = CleanupSettings(automatic = true),
        ))
        val renderer = AudioRenderer(root)
        val processed = rendered(renderer, book)
        val first = SAMPLE_RATE / 2
        val last = length - first
        fun component(samples: ShortArray, hz: Int) =
            (first until last).sumOf { samples[it] * sin(2 * PI * hz * it / SAMPLE_RATE) }

        val voiceRatio = component(processed, 132) / component(clean, 132)
        assertTrue("Nearby voice fundamental should retain its level, ratio was $voiceRatio", voiceRatio in 0.96..1.02)
        val raw = rendered(renderer, book, cleaned = false)
        fun error(samples: ShortArray) = (first until last).sumOf {
            val difference = samples[it].toDouble() - clean[it]
            difference * difference
        }
        val errorRatio = error(processed) / error(raw)
        assertTrue("Hum that overlaps speech should be suppressed, error ratio was $errorRatio", errorRatio < 0.015)
        val seek = NOISE_RENDER_BLOCK + 117L
        assertArrayEquals(processed.copyOfRange(seek.toInt(), length), rendered(renderer, book, seek))
    }

    @Test
    fun roomToneLevelIsAlignedSeparatelyForTakesThatShareASample() {
        val root = temporary.root
        val length = 3 * SAMPLE_RATE
        val random = Random(72)
        val calibration = IntArray(length) { random.nextInt(-600, 601) }
        val background = IntArray(length) { random.nextInt(-600, 601) }
        val clean = ShortArray(length) { frame ->
            if (frame in SAMPLE_RATE until 2 * SAMPLE_RATE) tone(frame, 277, 1100) else 0
        }
        val room = source(root, "shared-room", length, TakeKind.ROOM_TONE) { calibration[it].toShort() }
        val renderer = AudioRenderer(root)
        val ratios = listOf(2.5, 0.4)
        val takes = ratios.mapIndexed { index, ratio ->
            source(root, "take-$index", length) { frame ->
                (clean[frame] + (background[frame] * ratio).toInt()).toShort()
            }.copy(roomToneTakeId = room.id)
        }
        val timeline = TimelineState(
            spans = takes.map { TimelineSpan(it.id, 0, it.frameCount) },
            cleanup = CleanupSettings(automatic = true),
        )
        val book = ProjectSnapshot("shared", "Shared sample", listOf(room) + takes, timeline)
        val output = rendered(renderer, book)
        for ((index, ratio) in ratios.withIndex()) {
            val matched = source(root, "matched-$index", length, TakeKind.ROOM_TONE) {
                (calibration[it] * ratio).toInt().toShort()
            }
            val take = takes[index].copy(roomToneTakeId = matched.id)
            val reference = ProjectSnapshot("ref-$index", "Matched sample", listOf(matched, take),
                timeline.copy(spans = listOf(timeline.spans[index])))
            val expected = rendered(renderer, reference)
            val first = index * length
            val difference = ShortArray(length) { (output[first + it] - expected[it]).toShort() }
            val raw = rendered(renderer, book, first.toLong(), first.toLong() + length, cleaned = false)
            val noise = ShortArray(length) { (raw[it] - clean[it]).toShort() }
            assertTrue("Take $index should be close to matched room tone",
                energy(difference) < energy(noise) * 0.012)
            assertArrayEquals(output.copyOfRange(first + 921, first + length),
                rendered(renderer, book, first + 921L, first + length.toLong()))
        }
    }

    @Test
    fun automaticCleanupCanInferMicStaticFromQuietPartsOfARecording() {
        val root = temporary.root
        val random = Random(72)
        val take = source(root, "mic", 3 * SAMPLE_RATE) { frame ->
            val voice = if (frame in SAMPLE_RATE until 2 * SAMPLE_RATE) tone(frame, 223, 1500).toInt() else 0
            (voice + random.nextInt(-175, 176)).toShort()
        }
        val book = ProjectSnapshot("p", "No room sample", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
            cleanup = CleanupSettings(automatic = true),
        ))
        val renderer = AudioRenderer(root)
        val clean = rendered(renderer, book)
        val raw = rendered(renderer, book, cleaned = false)
        assertTrue(energy(clean.copyOfRange(2000, SAMPLE_RATE - 2000)) <
            energy(raw.copyOfRange(2000, SAMPLE_RATE - 2000)) * 0.35)
        val cleanVoice = energy(clean.copyOfRange(SAMPLE_RATE + 2000, 2 * SAMPLE_RATE - 2000))
        val rawVoice = energy(raw.copyOfRange(SAMPLE_RATE + 2000, 2 * SAMPLE_RATE - 2000))
        assertTrue(cleanVoice > rawVoice * 0.95)
    }

    @Test
    fun repeatedQuietWindowsCanConfirmLouderStaticWithMissingOrUnrelatedRoomTone() {
        val root = temporary.root
        val random = Random(729)
        val length = 4 * SAMPLE_RATE
        val voiceStart = SAMPLE_RATE
        val voiceEnd = 3 * SAMPLE_RATE
        val take = source(root, "unprofiled-mic", length) { frame ->
            val voice = if (frame in voiceStart until voiceEnd) tone(frame, 223, 3200).toInt() else 0
            (voice + random.nextInt(-950, 951)).toShort()
        }
        val book = ProjectSnapshot("p", "Unprofiled mic", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
            cleanup = CleanupSettings(automatic = true),
        ))
        val renderer = AudioRenderer(root)
        val clean = rendered(renderer, book)
        val raw = rendered(renderer, book, cleaned = false)
        val cleanedPause = energy(clean.copyOfRange(4000, voiceStart - 4000))
        val rawPause = energy(raw.copyOfRange(4000, voiceStart - 4000))
        assertTrue("Confirmed noise floor should handle loud static", cleanedPause < rawPause * 0.35)

        val first = voiceStart + 4000
        val last = voiceEnd - 4000
        fun voiceProjection(values: ShortArray) = (first until last).sumOf {
            values[it].toDouble() * tone(it, 223, 3200)
        }
        assertTrue("Voice should survive the higher noise estimate", voiceProjection(clean) > voiceProjection(raw) * 0.95)

        val unrelated = source(root, "unrelated-room", 3 * SAMPLE_RATE, TakeKind.ROOM_TONE) { tone(it, 620, 1300) }
        val wrongReference = book.copy(takes = listOf(unrelated, take.copy(roomToneTakeId = unrelated.id)))
        assertArrayEquals(clean, rendered(renderer, wrongReference))
    }

    @Test
    fun quietWindowsIdentifyHumWithoutRemovingNearbySpeech() {
        val root = temporary.root
        val length = 4 * SAMPLE_RATE
        val voiceStart = SAMPLE_RATE
        val voiceEnd = 3 * SAMPLE_RATE
        val target = ShortArray(length) { frame ->
            if (frame in voiceStart until voiceEnd) tone(frame, 132, 2200) else 0
        }
        val take = source(root, "unprofiled-hum", length) { frame ->
            (target[frame] + tone(frame, 120, 850)).toShort()
        }
        val book = ProjectSnapshot("p", "Unprofiled hum", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
            cleanup = CleanupSettings(automatic = true),
        ))
        val renderer = AudioRenderer(root)
        val clean = rendered(renderer, book)
        val raw = rendered(renderer, book, cleaned = false)
        val interior = (voiceStart + SAMPLE_RATE / 3) until (voiceEnd - SAMPLE_RATE / 3)
        fun projection(samples: ShortArray) = interior.sumOf { samples[it].toDouble() * target[it] }
        fun error(samples: ShortArray) = interior.sumOf {
            val delta = samples[it].toDouble() - target[it]
            delta * delta
        }
        assertTrue("Hum should be reduced under speech", error(clean) < error(raw) * 0.18)
        assertTrue("Nearby voice should retain its level", projection(clean) > projection(target) * 0.96)
        val seek = 2L * SAMPLE_RATE + 711
        assertArrayEquals(clean.copyOfRange(seek.toInt(), length), rendered(renderer, book, seek))
    }

    @Test
    fun repeatedVoicedWindowsWithChangingLevelsDoNotConfirmNoise() {
        val measurement = NoiseProfileMeasurement()
        for (window in 0 until 10) {
            val amplitude = if (window < 5) 1300 else 4200
            val frames = FloatArray(ROOM_PROBE_FRAMES) { index ->
                val envelope = if (index in 2000..5100) 1f else 0.12f
                normalized(tone(index, 186, amplitude)) * envelope
            }
            measurement.add(frames, frames.size)
        }
        assertNull(measurement.confirmedQuietProfile())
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
        val region = EffectScope(passage = listOf(SourceRange(voice.id, SAMPLE_RATE.toLong(), SAMPLE_RATE * 2L)))
        val local = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)), effects = emptyList())
            .changeEffect(AudioEffect(EffectKind.GAIN, region, 6.0))
        val matched = AudioRenderer(temporary.root).estimateRetakeGain(book.copy(timeline = local), SAMPLE_RATE.toLong(), SAMPLE_RATE * 2L, retake)
        assertEquals(-6.0, matched, 0.05)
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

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
import dev.narratr.data.VoiceSettings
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
import java.io.RandomAccessFile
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
    fun seekingAndComparingEffectsNearTheEndOfTwoHoursHasBoundedPreparation() {
        val frames = 2 * 3600L * SAMPLE_RATE
        val file = temporary.newFile("two-hours.pcm")
        val start = frames - SAMPLE_RATE
        RandomAccessFile(file, "rw").use {
            it.setLength(frames * 2)
            it.seek(start * 2)
            repeat(4096) { _ -> it.writeShort(0x0008) } // 2048 in little-endian PCM
        }
        val take = SourceTake("long", TakeKind.RECORDING, listOf(PcmChunk(file.name, frames)), finished = true)
        val book = ProjectSnapshot("p", "Two hours", listOf(take), TimelineState(spans = listOf(TimelineSpan(take.id, 0, frames))))
        val disk = temporary.newFolder("cache")
        fun audition(project: ProjectSnapshot): Pair<Int, ShortArray> {
            var checks = 0
            var preparation = -1
            val samples = mutableListOf<Short>()
            AudioRenderer(temporary.root, disk).renderMastered(project,
                { assertTrue("Preparation grew with file length", ++checks < 200) }, { preparation = checks },
                start, start + 4096, playback = true) { data, count ->
                for (i in 0 until count) samples += data[i]
            }
            assertEquals(4096, samples.size)
            return preparation to samples.toShortArray()
        }
        val (cold, original) = audition(book)
        assertTrue(cold > 0)
        assertEquals(2048, original[1000].toInt())
        val compressor = AudioEffect(EffectKind.COMPRESSOR, EffectScope(), 1.0)
        val edited = book.copy(timeline = book.timeline.changeEffect(compressor))
        assertTrue(audition(edited).first > 0)
        val (warm, undo) = audition(book)
        assertEquals(0, warm)
        assertArrayEquals(original, undo)
    }

    @Test
    fun sampledPlaybackCannotSupplyAnExportProfileAndExactMeasurementSurvivesReopen() {
        val frames = 61L * SAMPLE_RATE
        val file = temporary.newFile("mostly-quiet.pcm")
        RandomAccessFile(file, "rw").use {
            it.setLength(frames * 2)
            val head = ByteArray(2 * SAMPLE_RATE)
            java.nio.ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                .put(ShortArray(SAMPLE_RATE) { tone(it, 380, 4200) })
            it.write(head)
        }
        val take = SourceTake("t", TakeKind.RECORDING, listOf(PcmChunk(file.name, frames)), finished = true)
        val book = ProjectSnapshot("p", "Levels", listOf(take), TimelineState(spans = listOf(TimelineSpan(take.id, 0, frames))))
        val disk = temporary.newFolder("profiles")
        fun excerpt(playback: Boolean): Pair<Int, ShortArray> {
            var reads = 0
            var before = -1
            val pcm = mutableListOf<Short>()
            AudioRenderer(temporary.root, disk).renderMastered(book, { reads++ }, { before = reads },
                end = 4096, playback = playback) { data, count -> for (i in 0 until count) pcm += data[i] }
            return before to pcm.toShortArray()
        }
        val (sampledReads, estimate) = excerpt(true)
        val (exactReads, exact) = excerpt(false)
        assertTrue(exactReads > sampledReads)
        assertTrue(!exact.contentEquals(estimate))
        val (warmReads, listen) = excerpt(true)
        assertEquals(0, warmReads)
        assertArrayEquals(exact, listen)
    }

    @Test
    fun cachedCleanupAndTempoAreReusableAcrossEditsAndRecoverFromEvictionOrCorruption() {
        val take = source(temporary.root, "speech", 4 * SAMPLE_RATE) { tone(it, 400, 1200) }
        val state = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount, rate = 1.2)),
            cleanup = CleanupSettings(80.0, .6), normalizationLufs = null)
        val book = ProjectSnapshot("p", "Cache", listOf(take), state)
        val disk = temporary.newFolder("renders")
        fun excerpt(project: ProjectSnapshot): Pair<Int, ShortArray> {
            var checks = 0
            val result = mutableListOf<Short>()
            AudioRenderer(temporary.root, disk).render(project, SAMPLE_RATE.toLong(), SAMPLE_RATE + 1024L,
                checkActive = { checks++ }) { samples, count -> for (i in 0 until count) result += samples[i] }
            return checks to result.toShortArray()
        }
        val (cold, original) = excerpt(book)
        val (warm, cached) = excerpt(book)
        assertArrayEquals(original, cached)
        assertTrue(warm < cold)
        val gain = book.copy(timeline = state.copy(spans = state.spans.map { it.copy(gainDb = -6.0) }))
        val (gainReads, adjusted) = excerpt(gain)
        assertEquals(warm, gainReads)
        assertEquals(-6.0, 10 * log10(energy(adjusted) / energy(original)), .05)
        val replaced = book.copy(takes = listOf(source(temporary.root, "other", 4 * SAMPLE_RATE) {
            tone(it, 250, 3400)
        }.copy(id = take.id)))
        val expected = rendered(AudioRenderer(temporary.root), replaced, SAMPLE_RATE.toLong(), SAMPLE_RATE + 1024L)
        assertTrue(!original.contentEquals(expected))
        assertArrayEquals(expected, excerpt(replaced).second)
        // Damage complete entries without changing their length.
        disk.walk().filter { it.isFile }.forEach { file ->
            RandomAccessFile(file, "rw").use { entry ->
                val last = entry.length() - 1
                entry.seek(last)
                val byte = entry.read()
                entry.seek(last)
                entry.write(byte xor 255)
            }
        }
        val (rebuilt, repaired) = excerpt(book)
        assertTrue(rebuilt > warm)
        assertArrayEquals(original, repaired)
        val openSession = RenderDiskCache(disk, book.id)
        RenderDiskCache(disk, book.id).removeProject()
        openSession.write("stale", byteArrayOf(1))
        assertTrue(disk.walk().none { it.isFile })
        assertArrayEquals(original, excerpt(book).second)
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
    fun reopenedBookReusesTheMeasuredNoiseProfileAtANewPositionAndStrength() {
        val root = temporary.root
        val disk = temporary.newFolder("cache")
        val random = Random(731)
        fun background(i: Int) = tone(i, 910, 1050) + random.nextInt(-300, 301)
        val room = source(root, "room", 2 * SAMPLE_RATE, TakeKind.ROOM_TONE) { background(it).toShort() }
        val take = source(root, "narration", 3 * SAMPLE_RATE) { (tone(it, 230, 2400) + background(it)).toShort() }
            .copy(roomToneTakeId = room.id)
        val state = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
            cleanup = CleanupSettings(80.0, 0.7))
        val book = ProjectSnapshot("p", "Profile reuse", listOf(room, take), state)
        rendered(AudioRenderer(root, disk), book, 0, 512)
        val edited = book.copy(timeline = state.copy(cleanup = CleanupSettings(80.0, automatic = true)))
        fun excerpt(renderer: AudioRenderer, project: ProjectSnapshot): Pair<ShortArray, Int> {
            val samples = ShortArray(1024)
            var offset = 0
            var checks = 0
            renderer.render(project, 2L * SAMPLE_RATE, 2L * SAMPLE_RATE + samples.size, checkActive = { checks++ }) { pcm, size ->
                pcm.copyInto(samples, offset, 0, size)
                offset += size
            }
            assertEquals(samples.size, offset)
            return samples to checks
        }
        val (expected, cold) = excerpt(AudioRenderer(root), edited)
        val (output, warm) = excerpt(AudioRenderer(root, disk), edited)
        assertArrayEquals(expected, output)
        assertTrue("New strength and passage should reuse calibration ($warm vs $cold)", warm < cold)
        val newRoom = source(root, "other-room", 2 * SAMPLE_RATE, TakeKind.ROOM_TONE) { 0 }
        val swapped = edited.copy(takes = listOf(take, newRoom.copy(id = room.id)))
        val changed = excerpt(AudioRenderer(root, disk), swapped).first
        assertTrue(!changed.contentEquals(output))
        assertArrayEquals(excerpt(AudioRenderer(root), swapped).first, changed)
    }

    @Test
    fun adjacentVoiceEditsKeepSeekAndExportInAgreement() {
        val voice = VoiceSettings(compression = .8, deEssing = .5)
        val take = source(temporary.root, "voice-edits", 4 * SAMPLE_RATE) {
            tone(it, 300, 11000 + 6000 * ((it / 4600) % 2))
        }
        val other = source(temporary.root, "second-voice", 4 * SAMPLE_RATE) { tone(it, 3000, 2000) }
        val stride = SAMPLE_RATE / 4L
        val spans = List(16) { i ->
            TimelineSpan(if (i == 10) other.id else take.id, i * stride, (i + 1) * stride,
                gainDb = if (i % 2 == 0) -3.0 else 1.0, voice = if (i == 13) null else voice)
        }
        for (rate in listOf(1.0, 1.25)) {
            val book = ProjectSnapshot("p", "Voice", listOf(take, other), TimelineState(spans = spans.map { it.copy(rate = rate) }))
            val renderer = AudioRenderer(temporary.root)
            val full = rendered(renderer, book)
            val step = book.timeline.spans.first().frameCount.toInt()
            for (index in 1 until spans.size) {
                val start = index * step + 7
                assertArrayEquals(full.copyOfRange(start, start + 128), rendered(renderer, book, start.toLong(), start + 128L))
            }
        }
    }

    @Test
    fun cachedDigitalSilenceLeavesSurroundingAudioIntact() {
        val random = Random(132)
        val room = source(temporary.root, "room-silence", SAMPLE_RATE, TakeKind.ROOM_TONE) { random.nextInt(-300, 301).toShort() }
        val take = source(temporary.root, "pauses", 5 * NOISE_RENDER_BLOCK) { i ->
            if (i < NOISE_RENDER_BLOCK || i >= 4 * NOISE_RENDER_BLOCK) tone(i, 415, 4000) else 0
        }.copy(roomToneTakeId = room.id)
        val book = ProjectSnapshot("p", "Pauses", listOf(room, take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)), cleanup = CleanupSettings(noiseReduction = .75)))
        val disk = temporary.newFolder("pause-cache")
        val expected = rendered(AudioRenderer(temporary.root), book)
        assertArrayEquals(expected, rendered(AudioRenderer(temporary.root, disk), book))
        assertTrue(disk.walk().any { it.isFile && it.length() == 5L })
        assertTrue(expected.copyOfRange(2 * NOISE_RENDER_BLOCK, 3 * NOISE_RENDER_BLOCK).all { it == 0.toShort() })
        assertArrayEquals(expected, rendered(AudioRenderer(temporary.root, disk), book))
    }

    @Test
    fun staticBurstsAtChunkBoundariesAreRepairedWithoutErasingTonalTransients() {
        val random = Random(15021)
        val clean = ShortArray(3 * AUDIO_BLOCK) { i ->
            (tone(i, 211, 1800) + if (i in 2000 until 2080) tone(i, 12000, 8000).toInt() else 0).toShort()
        }
        val start = AUDIO_BLOCK - 48
        val end = start + 98
        val damaged = clean.copyOf()
        for (i in start until end) damaged[i] = (clean[i] + random.nextInt(-14000, 14001)).toShort()
        val first = source(temporary.root, "burst1", AUDIO_BLOCK) { damaged[it] }
        val second = source(temporary.root, "burst2", damaged.size - AUDIO_BLOCK) { damaged[AUDIO_BLOCK + it] }
        val take = first.copy(chunks = first.chunks + second.chunks)
        PcmFiles(temporary.root, listOf(take), MicClickRepair.INPUT_CAPACITY).use { files ->
            val repair = MicClickRepair()
            fun read(from: Int, length: Int, strength: Float = 1f) = ShortArray(length).also {
                repair.read(files, take, from.toLong(), it, length, strength)
            }
            val whole = ShortArray(clean.size)
            for (i in clean.indices step AUDIO_BLOCK) read(i, AUDIO_BLOCK).copyInto(whole, i)
            fun error(data: ShortArray) = (start until end).sumOf { i ->
                val delta = data[i].toDouble() - clean[i]
                delta * delta
            }
            assertTrue("Static burst residual error", error(whole) < 0.12 * error(damaged))
            assertArrayEquals(clean.copyOfRange(1900, 2200), whole.copyOfRange(1900, 2200))
            for (from in start - 12 until end + 12) {
                assertArrayEquals(whole.copyOfRange(from, from + 19), read(from, 19))
            }
            val half = read(start, end - start, 0.5f)
            for (i in half.indices) assertTrue(kotlin.math.abs(half[i] * 2 - whole[start + i] - damaged[start + i]) <= 2)
        }
    }

    @Test
    fun steadyTrebleHissFallsDuringGapsWithoutTakingTheQuietVoiceWithIt() {
        val random = Random(391)
        var low = 0.0
        val duration = 4 * SAMPLE_RATE
        val voice = ShortArray(duration)
        val take = source(temporary.root, "treble-hiss", duration) { i ->
            val n = random.nextInt(-1400, 1401)
            low += 0.24 * (n - low)
            if (i % SAMPLE_RATE > SAMPLE_RATE / 2) {
                voice[i] = (tone(i, 227, 1100) + tone(i, 681, 500)).toShort()
            }
            (voice[i] + n - 0.85 * low).toInt().toShort()
        }
        val book = ProjectSnapshot("hiss", "Quiet speech", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)), cleanup = CleanupSettings(automatic = true)))
        val renderer = AudioRenderer(temporary.root)
        val raw = rendered(renderer, book, cleaned = false)
        val clean = rendered(renderer, book)
        val quiet = 3000 until SAMPLE_RATE / 2 - 3000
        val hissRatio = quiet.sumOf { clean[it].toDouble() * clean[it] } /
            quiet.sumOf { raw[it].toDouble() * raw[it] }
        val speechLevel = clean.indices.sumOf { clean[it].toDouble() * voice[it] } / voice.sumOf { it.toDouble() * it }
        assertTrue("Residual hiss power $hissRatio", hissRatio < 0.075)
        assertTrue("Quiet voice level $speechLevel", speechLevel in 0.92..1.08)
    }

    @Test
    fun suppressionFollowsBroadbandStaticSurgesAndPreservesSibilants() {
        val random = Random(829)
        val room = source(temporary.root, "hiss", 2 * SAMPLE_RATE, TakeKind.ROOM_TONE) { random.nextInt(-700, 701).toShort() }
        val length = 4 * SAMPLE_RATE
        val consonants = ShortArray(length)
        val clean = ShortArray(length)
        var last = 0
        val mic = source(temporary.root, "surges", length) { i ->
            val phase = i % 24000
            val breath = random.nextInt(-1700, 1701)
            if (phase in 12000 until 15200) consonants[i] = (breath - last).toShort()
            last = breath
            clean[i] = (tone(i, 193, 1300) + consonants[i]).toShort()
            val level = if (phase in 2700 until 5600) 5 else 1
            (clean[i] + level * random.nextInt(-700, 701)).toShort()
        }.copy(roomToneTakeId = room.id)
        val book = ProjectSnapshot("static", "Bursts", listOf(room, mic), TimelineState(
            spans = listOf(TimelineSpan(mic.id, 0, mic.frameCount)), cleanup = CleanupSettings(automatic = true)))
        val renderer = AudioRenderer(temporary.root)
        val raw = rendered(renderer, book, cleaned = false)
        val output = rendered(renderer, book)
        fun surgeError(data: ShortArray) = data.indices.sumOf { i ->
            val delta = if (i % 24000 in 2700 until 5600) data[i].toDouble() - clean[i] else 0.0
            delta * delta
        }
        val residual = surgeError(output) / surgeError(raw)
        val projection = consonants.indices.sumOf { (output[it] - tone(it, 193, 1300)).toDouble() * consonants[it] } /
            consonants.sumOf { it.toDouble() * it }
        val surgeFrames = clean.indices.filter { it % 24000 in 2700 until 5600 }
        val voiceLevel = surgeFrames.sumOf { output[it] * clean[it].toDouble() } /
            surgeFrames.sumOf { clean[it].toDouble() * clean[it] }
        assertTrue("Sustained voice should survive the surge, level $voiceLevel", voiceLevel in 0.90..1.10)
        assertTrue("Static surge residual $residual", residual < 0.17)
        assertTrue("Sibilant level $projection", projection in 0.84..1.07)
        val from = NOISE_RENDER_BLOCK.toLong() - 191
        assertArrayEquals(output.copyOfRange(from.toInt(), from.toInt() + 4096), rendered(renderer, book, from, from + 4096))
    }

    @Test
    fun cleanupRepairsIsolatedClicksAcrossFilesBlocksAndSeeks() {
        val root = temporary.root
        val seam = AUDIO_BLOCK
        val clean = ShortArray(NOISE_RENDER_BLOCK + 256) { i ->
            when (i) {
                in 900..946 -> (800 * (i - 923)).toShort() // A click here lands on a steep slope.
                in 1400..1499 -> 12000 // A sustained, sharp onset.
                in 2000..2500 -> tone(i, 7800, 6000) // A short burst of high-frequency content.
                else -> tone(i, 220, 1800)
            }
        }
        val noisy = clean.copyOf()
        val clicks = listOf(501..501, 921..927, seam - 2..seam + 4, NOISE_RENDER_BLOCK - 3..NOISE_RENDER_BLOCK + 4)
        for (range in clicks) for (i in range) {
            noisy[i] = (noisy[i] + if (i == 501 || i in 921..927 || i % 2 == 0) 15000 else -12000).toShort()
        }
        val room = source(root, "quiet", AUDIO_BLOCK, TakeKind.ROOM_TONE) { 0 }
        val first = source(root, "part1", seam) { noisy[it] }
        val second = source(root, "part2", noisy.size - seam) { noisy[seam + it] }
        val voice = first.copy(chunks = first.chunks + second.chunks, roomToneTakeId = room.id)
        val state = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)),
            cleanup = CleanupSettings(automatic = true))
        val book = ProjectSnapshot("p", "Clicks", listOf(room, voice), state)
        val renderer = AudioRenderer(root)
        val output = rendered(renderer, book)
        val half = rendered(renderer, book.copy(timeline = state.copy(cleanup = CleanupSettings(noiseReduction = 0.5))))
        for (i in clean.indices) {
            if (clicks.any { i in it }) {
                assertEquals("auto at $i", clean[i].toDouble(), output[i].toDouble(), 18.0)
                assertEquals("manual at $i", (clean[i] + noisy[i]) / 2.0, half[i].toDouble(), 10.0)
            } else assertEquals("undamaged frame $i", clean[i], output[i])
        }
        for (range in clicks) {
            val start = range.last.toLong()
            assertArrayEquals(output.copyOfRange(range.last, range.last + 20), rendered(renderer, book, start, start + 20))
        }
        assertArrayEquals(noisy, rendered(renderer, book, cleaned = false))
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
    fun micGainChangesDuringATakeDoNotBringBackHissOrBuryQuietSpeech() {
        val length = 6 * SAMPLE_RATE
        val random = Random(405)
        var lowPass = 0.0
        fun micNoise(): Double {
            lowPass += 0.32 * (random.nextInt(-1500, 1501) - lowPass)
            return lowPass
        }
        val room = source(temporary.root, "preamp", 2 * SAMPLE_RATE, TakeKind.ROOM_TONE) { micNoise().toInt().toShort() }
        val speech = ShortArray(length) { frame ->
            if (frame / SAMPLE_RATE != 1 && frame / SAMPLE_RATE != 4) 0 else {
                val envelope = 0.65 + 0.35 * sin(2 * PI * 3 * frame / SAMPLE_RATE)
                ((tone(frame, 179, 1250) + tone(frame, 537, 620) + tone(frame, 1253, 240)) * envelope).toInt().toShort()
            }
        }
        val mic = source(temporary.root, "mic-agc", length) { frame ->
            val gain = if (frame < 3 * SAMPLE_RATE) 1 else 3
            (speech[frame] + micNoise() * gain).toInt().toShort()
        }
        val renderer = AudioRenderer(temporary.root)
        for (calibration in listOf(room.id, null)) {
            val take = mic.copy(roomToneTakeId = calibration)
            val book = ProjectSnapshot("agc", "Changing hiss", listOf(room, take), TimelineState(
                spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
                cleanup = CleanupSettings(automatic = true), normalizationLufs = null))
            val raw = rendered(renderer, book, cleaned = false)
            val clean = rendered(renderer, book)
            val pause = 5 * SAMPLE_RATE + 2400 until length - 2400
            val spoken = 4 * SAMPLE_RATE + 2400 until 5 * SAMPLE_RATE - 2400
            fun error(data: ShortArray, range: IntRange) = range.sumOf {
                val delta = data[it].toDouble() - speech[it]
                delta * delta
            }
            val pauseRatio = error(clean, pause) / error(raw, pause)
            val speechRatio = error(clean, spoken) / error(raw, spoken)
            val projection = spoken.sumOf { clean[it].toDouble() * speech[it] } /
                spoken.sumOf { speech[it].toDouble() * speech[it] }
            assertTrue("Raised hiss in pause, room=$calibration, power ratio=$pauseRatio", pauseRatio < 0.30)
            assertTrue("Raised hiss under speech, room=$calibration, error ratio=$speechRatio", speechRatio < 0.45)
            assertTrue("Quiet speech level, room=$calibration, projection=$projection", kotlin.math.abs(20 * log10(projection)) < 1.0)
            val seek = 6L * NOISE_RENDER_BLOCK - 197
            assertArrayEquals(clean.copyOfRange(seek.toInt(), seek.toInt() + 4096), rendered(renderer, book, seek, seek + 4096))
        }
    }

    @Test
    fun mutedPhonePausesDoNotHideHissUnderSyllables() {
        val random = Random(1649)
        val length = 12 * SAMPLE_RATE
        val vowel = ShortArray(length)
        var hiss = 0.0
        var phase = 0.0
        val mic = source(temporary.root, "gated-phone", length) { i ->
            val t = i.toDouble() / SAMPLE_RATE
            val inPhrase = i % 62400 < 35520
            val syllable = i % 11040
            phase += 2 * PI * (171 + 21 * sin(2 * PI * 3.1 * t)) / SAMPLE_RATE
            if (inPhrase && syllable < 6000) {
                val envelope = sin(PI * syllable / 6000)
                vowel[i] = (envelope * (3600 * sin(phase) + 1500 * sin(3 * phase) + 660 * sin(7 * phase))).toInt().toShort()
            }
            hiss += 0.36 * (random.nextInt(-3300, 3301) - hiss)
            (vowel[i] + if (inPhrase) hiss else hiss * 0.015).toInt().toShort()
        }
        val room = source(temporary.root, "gated-room", SAMPLE_RATE, TakeKind.ROOM_TONE) { 0 }
        val comfort = source(temporary.root, "comfort-noise", SAMPLE_RATE, TakeKind.ROOM_TONE) { random.nextInt(-18, 19).toShort() }
        for (roomId in listOf(room.id, comfort.id, null)) {
            val take = mic.copy(roomToneTakeId = roomId)
            val book = ProjectSnapshot("phone", "Phrases", listOf(room, comfort, take), TimelineState(
                spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
                cleanup = CleanupSettings(automatic = true), normalizationLufs = null))
            val cache = File(temporary.root, "gated-cache")
            val renderer = AudioRenderer(temporary.root, cache)
            val raw = rendered(renderer, book, cleaned = false)
            val clean = rendered(renderer, book)
            var inputError = 0.0
            var outputError = 0.0
            var speechPower = 0.0
            var projection = 0.0
            for (i in vowel.indices) if (vowel[i] != 0.toShort()) {
                val target = vowel[i].toDouble()
                inputError += (raw[i] - target) * (raw[i] - target)
                outputError += (clean[i] - target) * (clean[i] - target)
                speechPower += target * target
                projection += clean[i] * target
            }
            assertTrue("Noise under syllables, room=$roomId: ${outputError / inputError}", outputError < 0.65 * inputError)
            assertTrue("Speech level, room=$roomId: ${projection / speechPower}", projection / speechPower in 0.92..1.08)
            val start = 4L * NOISE_RENDER_BLOCK - 795
            assertArrayEquals(clean.copyOfRange(start.toInt(), start.toInt() + 3000), rendered(renderer, book, start, start + 3000))
            assertArrayEquals(clean.copyOfRange(start.toInt(), start.toInt() + 3000),
                rendered(AudioRenderer(temporary.root, cache), book, start, start + 3000))
        }
    }

    @Test
    fun recurringBreathySoundsSeparatedFromCleanVowelsAreNotAMicNoiseFloor() {
        val measurement = NoiseProfileMeasurement(detectGatedNoise = true)
        val random = Random(910)
        repeat(8) { probe ->
            measurement.add(FloatArray(ROOM_PROBE_FRAMES), ROOM_PROBE_FRAMES)
            val phrase = FloatArray(ROOM_PROBE_FRAMES) { i ->
                if (i < ROOM_PROBE_FRAMES / 2) random.nextDouble(-0.05, 0.05).toFloat()
                else (0.16 * sin(2 * PI * (147 + probe * 9) * i / SAMPLE_RATE)).toFloat()
            }
            measurement.add(phrase, phrase.size)
        }
        assertNull(measurement.gatedProfile())
    }

    @Test
    fun continuousNarrationCanRevealDiffuseMicHissWithoutAQuietSample() {
        val length = 6 * SAMPLE_RATE
        val random = Random(1085)
        var phase = 0.0
        var lastBreath = 0.0
        val consonants = ShortArray(length)
        val target = ShortArray(length) { frame ->
            val t = frame.toDouble() / SAMPLE_RATE
            phase += (165 + 33 * sin(2 * PI * t)) * 2 * PI / SAMPLE_RATE
            val breath = random.nextDouble(-800.0, 800.0)
            if (frame % SAMPLE_RATE in 18000 until 25500) consonants[frame] = (breath - lastBreath).toInt().toShort()
            lastBreath = breath
            val level = 1.0 + 0.12 * sin(2 * PI * 3.8 * t)
            ((1400 * sin(phase) + 700 * sin(3 * phase) + 420 * sin(7 * phase)) * level + consonants[frame]).toInt().toShort()
        }
        val take = source(temporary.root, "constant-narration", length) { (target[it] + random.nextInt(-1750, 1751)).toShort() }
        val book = ProjectSnapshot("speech", "Continuous narration", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
            cleanup = CleanupSettings(automatic = true), normalizationLufs = null))
        val renderer = AudioRenderer(temporary.root)
        val clean = rendered(renderer, book)
        val raw = rendered(renderer, book, cleaned = false)
        fun error(data: ShortArray) = data.indices.sumOf { i ->
            val delta = data[i].toDouble() - target[i]
            delta * delta
        }
        fun projection(signal: ShortArray) = signal.indices.sumOf { clean[it].toDouble() * signal[it] } /
            signal.indices.sumOf { signal[it].toDouble() * signal[it] }
        val residual = error(clean) / error(raw)
        val consonantLevel = projection(consonants)
        assertTrue("Steady hiss under continuous speech, error ratio=$residual", residual < 0.50)
        assertTrue("Voiced narration should retain its level", projection(target) > 0.90)
        assertTrue("Brief unvoiced sounds should survive, projection=$consonantLevel", consonantLevel > 0.70)
    }

    @Test
    fun electronicWhineIsSuppressedUnderANearbyHighFrequencyComponent() {
        val length = 2 * SAMPLE_RATE
        val room = source(temporary.root, "whine", length, TakeKind.ROOM_TONE) { tone(it, 6317, 1300) }
        val wanted = ShortArray(length) { (tone(it, 253, 1800) + tone(it, 6329, 600)).toShort() }
        val take = source(temporary.root, "headset", length) { (wanted[it] + tone(it + 931, 6317, 1300)).toShort() }
            .copy(roomToneTakeId = room.id)
        val book = ProjectSnapshot("usb", "Whine", listOf(room, take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)), cleanup = CleanupSettings(automatic = true)))
        val clean = rendered(AudioRenderer(temporary.root), book)
        val interior = SAMPLE_RATE / 2 until length - SAMPLE_RATE / 2
        fun amplitude(hz: Int, offset: Int) = interior.sumOf { clean[it] * sin(2 * PI * hz * (it + offset) / SAMPLE_RATE) } *
            2 / interior.count()
        val whine = amplitude(6317, 931)
        val neighbor = amplitude(6329, 0)
        assertTrue("Residual whine amplitude $whine", kotlin.math.abs(whine) < 130)
        assertTrue("Nearby high-frequency amplitude $neighbor", neighbor in 550.0..630.0)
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
    fun calibratedElectronicWhineIsRemovedBesideTreblyVoiceDetail() {
        val root = temporary.root
        val length = 2 * SAMPLE_RATE
        val room = source(root, "whine", length, TakeKind.ROOM_TONE) { tone(it, 8000, 900) }
        val clean = ShortArray(length) { (tone(it, 223, 3100) + tone(it, 8014, 660)).toShort() }
        val take = source(root, "voice", length) { (clean[it] + tone(it + 17, 8000, 900)).toShort() }
            .copy(roomToneTakeId = room.id)
        val book = ProjectSnapshot("whine", "Electronic whine", listOf(room, take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)), cleanup = CleanupSettings(automatic = true),
        ))
        val processed = rendered(AudioRenderer(root), book)
        val interior = SAMPLE_RATE / 2 until length - SAMPLE_RATE / 2
        val error = interior.sumOf {
            val difference = processed[it].toDouble() - clean[it]
            difference * difference
        }
        val originalNoise = interior.sumOf { tone(it + 17, 8000, 900).toDouble().let { x -> x * x } }
        assertTrue("Residual power fraction was ${error / originalNoise}", error < 0.02 * originalNoise)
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
    fun denoisingPastTheSigned32BitFrameLimitMatchesAShortRenderAcrossAChunkBoundary() {
        val root = temporary.root
        val prefix = Int.MAX_VALUE + 1L // Over twelve hours at 48 kHz, aligned to the noise render block.
        val random = Random(81)
        val room = source(root, "room", SAMPLE_RATE, TakeKind.ROOM_TONE) { random.nextInt(-600, 601).toShort() }
        val signal = source(root, "signal", NOISE_RENDER_BLOCK * 3) {
            (tone(it, 247, 3800) + random.nextInt(-600, 601)).toShort()
        }.copy(roomToneTakeId = room.id)
        val split = NOISE_RENDER_BLOCK + 73
        val pcm = File(root, "signal.pcm").readBytes()
        RandomAccessFile(File(root, "long.pcm"), "rw").use {
            it.seek(2 * prefix)
            it.write(pcm, 0, 2 * split)
        }
        File(root, "tail.pcm").outputStream().use { it.write(pcm, 2 * split, pcm.size - 2 * split) }
        val long = signal.copy(chunks = listOf(PcmChunk("long.pcm", prefix + split),
            PcmChunk("tail.pcm", signal.frameCount - split)))
        fun book(take: SourceTake) = ProjectSnapshot("book", "Late chapter", listOf(room, take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
            cleanup = CleanupSettings(80.0, automatic = true), normalizationLufs = null,
        ))
        val renderer = AudioRenderer(root)
        val expected = rendered(renderer, book(signal))
        val start = split - 400
        val actual = rendered(renderer, book(long), prefix + start)
        assertArrayEquals(expected.copyOfRange(start, expected.size), actual)
    }

    @Test
    fun persistentHissIsReducedDuringContinuousVoiceWithoutRoomTone() {
        val frames = 4 * SAMPLE_RATE
        val clean = ShortArray(frames) { frame ->
            val envelope = 0.65 + 0.35 * sin(2 * PI * 3.4 * frame / SAMPLE_RATE)
            ((tone(frame, 179, 4300) + tone(frame, 537, 1500) + tone(frame, 2685, 420)) * envelope).toInt().toShort()
        }
        val random = Random(187)
        val take = source(temporary.root, "continuous", frames) {
            (clean[it] + random.nextInt(-1250, 1251)).toShort()
        }
        val book = ProjectSnapshot("book", "Continuous narration", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, take.frameCount)), cleanup = CleanupSettings(automatic = true),
        ))
        val renderer = AudioRenderer(temporary.root)
        val raw = rendered(renderer, book, cleaned = false)
        val processed = rendered(renderer, book)
        fun error(signal: ShortArray) = signal.indices.sumOf {
            val difference = signal[it].toDouble() - clean[it]
            difference * difference
        }
        val residual = error(processed) / error(raw)
        assertTrue("Residual hiss power fraction was $residual", residual < 0.35)
        for ((hz, amplitude) in listOf(179 to 4300, 537 to 1500, 2685 to 420)) {
            fun component(signal: ShortArray) = signal.indices.sumOf { signal[it].toDouble() * tone(it, hz, amplitude) }
            val retained = component(processed) / component(clean)
            assertTrue("Voice component at ${hz}Hz retained $retained", retained in 0.93..1.04)
        }
        val mutedRoom = source(temporary.root, "muted", SAMPLE_RATE, TakeKind.ROOM_TONE) { 0 }
        val mutedCalibration = book.copy(takes = listOf(mutedRoom, take.copy(roomToneTakeId = mutedRoom.id)))
        assertArrayEquals(processed, rendered(renderer, mutedCalibration))
    }

    @Test
    fun gatedPausesDoNotHideHissInAudibleMicrophoneWindows() {
        val measurement = NoiseProfileMeasurement()
        val random = Random(111)
        val silence = FloatArray(NOISE_PROFILE_GROUP)
        repeat(12) { window ->
            measurement.add(silence, silence.size)
            val voice = FloatArray(NOISE_PROFILE_GROUP) {
                normalized(tone(it, 140 + window * 5, 2600)) + random.nextFloat() * 0.06f - 0.03f
            }
            measurement.add(voice, voice.size)
        }
        val inferred = requireNotNull(measurement.profile(inferred = true))
        // Uniform noise in [-0.03, 0.03] contributes 0.0003 mean square.
        assertTrue(inferred.power.sum() in 0.00018f..0.0004f)
        assertTrue(inferred.power.take(16).sum() < 0.00001f)
    }

    @Test
    fun intermittentBroadbandConsonantsDoNotRaiseTheInferredHissFloor() {
        val measurement = NoiseProfileMeasurement()
        val random = Random(515)
        for (window in 0 until 12) {
            val samples = FloatArray(NOISE_PROFILE_GROUP) {
                val voicing = normalized(tone(it, 150 + 7 * window, 2800))
                voicing + if (window % 3 == 0) random.nextFloat() * 0.08f - 0.04f else 0f
            }
            measurement.add(samples, samples.size)
        }
        val inferred = requireNotNull(measurement.profile(inferred = true))
        assertTrue(inferred.power.sum() <= 0.0000251f)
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

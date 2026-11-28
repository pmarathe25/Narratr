package dev.narratr.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class TimelineEditorTest {
    @Test
    fun restoreValidatesMarkerKeysAndOrderingAcrossUndoAndPendingSections() {
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("voice.pcm", 100)))
        val opening = Section("intro", "Introduction", 0)
        val chapter = Section("next", "Next", 20)
        val flag = ReviewFlag("check", "Listen", 10)
        val state = TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, 100)),
            sections = listOf(opening, chapter),
            flags = listOf(flag),
        )
        val project = ProjectSnapshot("book", "Book", listOf(take), state)
        validateSnapshot(project)
        for (invalid in listOf(
            state.copy(sections = listOf(opening, chapter, opening.copy(frame = 30))),
            state.copy(sections = listOf(opening, chapter, Section("early", "Earlier", 10))),
            state.copy(flags = listOf(flag, flag.copy(frame = 15))),
        )) {
            assertThrows(IllegalArgumentException::class.java) { validateSnapshot(project.copy(undo = listOf(invalid))) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateSnapshot(project.copy(pendingSections = listOf(PendingTakeSection(take.id, chapter))))
        }
    }

    @Test
    fun changeTempoAcrossChunksKeepsMarkersAndTheOriginalTake() {
        val start = seconds(7 * 3600)
        val end = start + seconds(12)
        val duration = seconds(8 * 3600)
        val boundary = start + seconds(6)
        val take = SourceTake(
            "recording", TakeKind.RECORDING,
            listOf(PcmChunk("audio/0.pcm", boundary), PcmChunk("audio/1.pcm", duration - boundary)),
            finished = true,
        )
        val timeline = TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, duration)),
            sections = listOf(
                Section("intro", "Introduction", 0),
                Section("boundary", "Chapter", boundary),
                Section("later", "Later", end + seconds(10)),
            ),
            flags = listOf(ReviewFlag("flag", "Review", start + seconds(2))),
            listeningFrame = end + seconds(1),
        )

        val edited = TimelineEditor.tempo(timeline, start, end, 0.8)
        assertEquals(duration + seconds(3), edited.durationFrames)
        assertEquals(15 * SAMPLE_RATE.toLong(), edited.spans[1].frameCount)
        assertEquals(start, edited.spans[1].sourceStart)
        assertEquals(end, edited.spans[1].sourceEnd)
        assertEquals(start + seconds(7) + SAMPLE_RATE / 2, edited.sections[1].frame)
        assertEquals(end + seconds(13), edited.sections[2].frame)
        assertEquals(start + seconds(2) + SAMPLE_RATE / 2, edited.flags.single().frame)
        assertEquals(end + seconds(4), edited.listeningFrame)

        val snapshot = ProjectSnapshot("book", "Narration", listOf(take), edited, listOf(timeline))
        val recovered = Json.decodeFromString(
            ProjectSnapshot.serializer(),
            Json.encodeToString(ProjectSnapshot.serializer(), snapshot),
        )
        assertEquals(snapshot, recovered)

        val reset = TimelineEditor.tempo(recovered.timeline, start, start + seconds(15), 1.0)
        assertEquals(timeline.spans, reset.spans)
        assertEquals(timeline.sections, reset.sections)
        assertEquals(timeline.flags, reset.flags)
        assertEquals(timeline.listeningFrame, reset.listeningFrame)
    }

    @Test
    fun repeatedTempoRestoresMarkersOnOriginalSourceFramesBeyondIntRange() {
        val start = Int.MAX_VALUE.toLong() + 10
        val duration = start + 100
        val timeline = TimelineState(
            spans = listOf(TimelineSpan("recording", 0, duration)),
            sections = listOf(Section("intro", "Introduction", 0)),
            flags = listOf(ReviewFlag("flag", "Review", start + 1)),
        )

        val faster = TimelineEditor.tempo(timeline, start, start + 12, 2.0)
        val slower = TimelineEditor.tempo(faster, start, start + 6, 0.5)
        val reset = TimelineEditor.tempo(slower, start, start + 24, 1.0)

        assertEquals(duration - 6, faster.durationFrames)
        assertEquals(duration + 12, slower.durationFrames)
        assertEquals(start + 2, slower.flags.single().frame)
        assertEquals(timeline.flags, reset.flags)
        assertEquals(timeline.spans, reset.spans)
    }

    @Test
    fun retakeShiftsBothJoinsAndMovesMarkersWithReplacement() {
        val before = TimelineState(
            spans = listOf(TimelineSpan("recording", 0, 120)),
            sections = listOf(Section("intro", "Introduction", 0), Section("later", "Later", 75)),
            flags = listOf(ReviewFlag("flag", "Review", 40)),
            listeningFrame = 120,
        )
        val replacement = TimelineSpan("retake", 0, 60, gainDb = -2.0)
        val retained = TimelineEditor.retake(before, 20, 60, replacement, fadeFrames = 5)

        assertEquals(140L, retained.durationFrames)
        assertEquals(listOf(TimelineJoin(20, 5), TimelineJoin(80, 5)), retained.joins)
        assertEquals(replacement, retained.spans[1])
        assertEquals(95L, retained.sections[1].frame)
        assertEquals(50L, retained.flags.single().frame)
        assertEquals(140L, retained.listeningFrame)

        val slowed = TimelineEditor.tempo(retained, 20, 80, 0.5)
        assertEquals(listOf(TimelineJoin(20, 5), TimelineJoin(140, 5)), slowed.joins)
        assertEquals(80L, slowed.flags.single().frame)
        assertTrue(slowed.spans.any { it.takeId == replacement.takeId && it.gainDb == -2.0 })
    }

    @Test
    fun removingAcrossTakesKeepsMarkersAtTheCutAndSupportsAnEmptyTimeline() {
        val state = TimelineState(
            spans = listOf(TimelineSpan("a", 0, 100, rate = 0.5), TimelineSpan("b", 0, 100)),
            sections = listOf(Section("intro", "Introduction", 0), Section("b", "Chapter", 200)),
            joins = listOf(TimelineJoin(200, 20)),
            flags = listOf(ReviewFlag("after", "Review", 280)),
            listeningFrame = 130,
        )
        val cut = TimelineEditor.remove(state, 100, 240)
        assertEquals(listOf(TimelineSpan("a", 0, 50, rate = 0.5), TimelineSpan("b", 40, 100)), cut.spans)
        assertEquals(listOf(0L, 100L), cut.sections.map { it.frame })
        assertEquals(100L, cut.listeningFrame)
        assertEquals(140L, cut.flags.single().frame)
        assertTrue(cut.joins.isEmpty())
        val empty = TimelineEditor.remove(cut, 0, cut.durationFrames)
        assertTrue(empty.spans.isEmpty())
        assertEquals(listOf(0L, 0L), empty.sections.map { it.frame })
        assertEquals(0L, empty.listeningFrame)
        assertTrue(empty.sectionPositions.isEmpty())
    }

    @Test
    fun volumeAddsToExistingGainWithoutMovingOtherAudioOrMarkers() {
        val state = TimelineState(
            spans = listOf(TimelineSpan("a", 0, 100, rate = 0.5), TimelineSpan("b", 0, 100, gainDb = -2.0)),
            sections = listOf(Section("intro", "Introduction", 0), Section("b", "Chapter", 200)),
        )
        val louder = TimelineEditor.gain(state, 100, 250, 6.0)
        assertEquals(listOf(0.0, 6.0, 4.0, -2.0), louder.spans.map { it.gainDb })
        assertEquals(state.durationFrames, louder.durationFrames)
        assertEquals(state.sections, louder.sections)
        assertEquals(state, TimelineEditor.gain(louder, 100, 250, -6.0))
    }

    private fun seconds(value: Int) = value * SAMPLE_RATE.toLong()
}

package dev.narratr.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class TimelineEditorTest {
    @Test
    fun tempoFrameLookupPreservesRoundingAndHandlesLongOffsets() {
        val random = kotlin.random.Random(172)
        val ranges = listOf(0L to 2_000L, 19L to 20_000L, 97L to Long.MAX_VALUE / 3,
            Long.MAX_VALUE - 10_000L to Long.MAX_VALUE)
        for (rate in listOf(.5, .7, .999999, 1.0, 1.000001, 1.25, 1.999999, 2.0)) {
            for ((from, to) in ranges) {
                val span = TimelineSpan("voice", from, to, rate)
                repeat(1_000) {
                    val frame = random.nextLong(1, span.frameCount)
                    var first = from
                    var last = to
                    while (first < last) {
                        val middle = first + (last - first) / 2
                        if (span.outputOffset(middle) < frame) first = middle + 1 else last = middle
                    }
                    val prior = first - 1
                    val expected = if (frame - span.outputOffset(prior) < span.outputOffset(first) - frame) prior else first
                    assertEquals(expected, span.sourceAt(frame))
                }
                assertEquals(from, span.sourceAt(-1))
                assertEquals(to, span.sourceAt(Long.MAX_VALUE))
            }
        }
    }

    @Test
    fun windowLookupsSkipEmptySpansAndCutsStayInTimelineOrder() {
        val first = TimelineSpan("first", 0, 10)
        val empty = TimelineSpan("subframe", 1, 2, rate = 2.0)
        val last = TimelineSpan("last", 0, 10)
        val layout = TimelineLayout(listOf(first, empty, last))

        assertEquals(0L, empty.frameCount)
        assertEquals(listOf(first, last), layout.intersecting(9L, 11L).map { it.span })
        assertEquals(listOf(last), layout.intersecting(10L, 20L).map { it.span })
        assertTrue(layout.intersecting(11L, 11L).isEmpty())
        assertEquals(listOf(0L, 2L, 6L, 10L, 10L, 16L),
            layout.splitAt(16, 6, 6, 2, 10, 20, 0).map { it.start })
    }

    @Test
    fun restoreValidatesMarkerKeysAndOrderingAcrossUndoAndPendingSections() {
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("voice.pcm", 100)))
        val opening = Section("intro", "Introduction", 0)
        val chapter = Section("next", "Next", 20)
        val state = TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, 100)),
            sections = listOf(opening, chapter),
        )
        val project = ProjectSnapshot("book", "Book", listOf(take), state)
        validateSnapshot(project)
        for (invalid in listOf(
            state.copy(sections = listOf(opening, chapter, opening.copy(frame = 30))),
            state.copy(sections = listOf(opening, chapter, Section("early", "Earlier", 10))),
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
            listeningFrame = end + seconds(1),
        )

        val edited = TimelineEditor.tempo(timeline, start, end, 0.8)
        assertEquals(duration + seconds(3), edited.durationFrames)
        assertEquals(15 * SAMPLE_RATE.toLong(), edited.spans[1].frameCount)
        assertEquals(start, edited.spans[1].sourceStart)
        assertEquals(end, edited.spans[1].sourceEnd)
        assertEquals(start + seconds(7) + SAMPLE_RATE / 2, edited.sections[1].frame)
        assertEquals(end + seconds(13), edited.sections[2].frame)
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
        assertEquals(timeline.listeningFrame, reset.listeningFrame)
    }

    @Test
    fun repeatedTempoRestoresMarkersOnOriginalSourceFramesBeyondIntRange() {
        val start = Int.MAX_VALUE.toLong() + 10
        val duration = start + 100
        val timeline = TimelineState(
            spans = listOf(TimelineSpan("recording", 0, duration)),
            sections = listOf(Section("intro", "Introduction", 0), Section("next", "Next", start + 1)),
        )

        val faster = TimelineEditor.tempo(timeline, start, start + 12, 2.0)
        val slower = TimelineEditor.tempo(faster, start, start + 6, 0.5)
        val reset = TimelineEditor.tempo(slower, start, start + 24, 1.0)

        assertEquals(duration - 6, faster.durationFrames)
        assertEquals(duration + 12, slower.durationFrames)
        assertEquals(start + 2, slower.sections[1].frame)
        assertEquals(timeline.sections, reset.sections)
        assertEquals(timeline.spans, reset.spans)
    }

    @Test
    fun retakeShiftsBothJoinsAndMovesMarkersWithReplacement() {
        val before = TimelineState(
            spans = listOf(TimelineSpan("recording", 0, 120)),
            sections = listOf(
                Section("intro", "Introduction", 0),
                Section("inside", "Inside replacement", 40),
                Section("later", "Later", 75),
            ),
            listeningFrame = 120,
        )
        val replacement = TimelineSpan("retake", 0, 60, gainDb = -2.0)
        val retained = TimelineEditor.retake(before, 20, 60, replacement, fadeFrames = 5)

        assertEquals(140L, retained.durationFrames)
        assertEquals(listOf(TimelineJoin(20, 5), TimelineJoin(80, 5)), retained.joins)
        assertEquals(replacement, retained.spans[1])
        assertEquals(95L, retained.sections[2].frame)
        assertEquals(50L, retained.sections[1].frame)
        assertEquals(140L, retained.listeningFrame)

        val slowed = TimelineEditor.tempo(retained, 20, 80, 0.5)
        assertEquals(listOf(TimelineJoin(20, 5), TimelineJoin(140, 5)), slowed.joins)
        assertEquals(80L, slowed.sections[1].frame)
        assertTrue(slowed.spans.any { it.takeId == replacement.takeId && it.gainDb == -2.0 })
    }

    @Test
    fun removingAcrossTakesKeepsMarkersAtTheCutAndSupportsAnEmptyTimeline() {
        val state = TimelineState(
            spans = listOf(TimelineSpan("a", 0, 100, rate = 0.5), TimelineSpan("b", 0, 100)),
            sections = listOf(Section("intro", "Introduction", 0), Section("b", "Chapter", 200)),
            joins = listOf(TimelineJoin(200, 20)),
            listeningFrame = 130,
        )
        val cut = TimelineEditor.remove(state, 100, 240)
        assertEquals(listOf(TimelineSpan("a", 0, 50, rate = 0.5), TimelineSpan("b", 40, 100)), cut.spans)
        assertEquals(listOf(0L, 100L), cut.sections.map { it.frame })
        assertEquals(100L, cut.listeningFrame)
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

    @Test
    fun tempoBypassPreservesPresetAndRestoresSectionTiming() {
        val start = seconds(2)
        val sourceEnd = seconds(6)
        val state = TimelineState(
            spans = listOf(TimelineSpan("voice", 0, seconds(10))),
            sections = listOf(Section("intro", "Introduction", 0), Section("next", "Next", seconds(8))),
            listeningFrame = seconds(5),
        )
        val slower = TimelineEditor.tempo(state, start, sourceEnd, 0.8)
        val bypassed = TimelineEditor.setTempoEnabled(slower, start, seconds(7), false)

        assertEquals(state.durationFrames, bypassed.durationFrames)
        assertEquals(state.sections, bypassed.sections)
        assertEquals(state.listeningFrame, bypassed.listeningFrame)
        assertEquals(0.8, bypassed.spans[1].rate, 0.0)
        assertEquals(false, bypassed.spans[1].tempoEnabled)

        val enabled = TimelineEditor.setTempoEnabled(bypassed, start, sourceEnd, true)
        assertEquals(slower, enabled)
    }

    private fun seconds(value: Int) = value * SAMPLE_RATE.toLong()
}

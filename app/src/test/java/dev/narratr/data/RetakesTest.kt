package dev.narratr.data

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class RetakesTest {
    private fun take(id: String, kind: TakeKind, duration: Long) =
        SourceTake(id, kind, listOf(PcmChunk("$id.pcm", duration)), finished = true)
    private val sources = listOf(take("a", TakeKind.RECORDING, 200), take("b", TakeKind.RECORDING, 200),
        take("r2", TakeKind.RETAKE, 53), take("r3", TakeKind.RETAKE, 91))
    private val original = TimelineState(spans = listOf(TimelineSpan("a", 0, 200), TimelineSpan("b", 0, 200)),
        joins = listOf(TimelineJoin(200, 28)), sections = listOf(Section("intro", "Intro", 0), Section("next", "Next", 212)))
    private val book = ProjectSnapshot("p", "Versions", sources, original)

    @Test fun resettingLegacyTempoAfterRetakeSurvivesReopeningAndAppendingAudio() {
        val slowed = TimelineEditor.tempo(original, 0, 80, .8)
        val stored = book.copy(timeline = slowed).prepareTake("r2", 150, 240).keepVersion("r2", "r2", 0.0, 7, true)
        val retaken = stored.previewTake("r2", "r2").book
        assertNotNull(retaken.timeline.effects)
        val reset = TimelineEditor.tempo(retaken.timeline, 0, 100, 1.0)
        assertEquals(retaken.durationFrames - 20, reset.durationFrames)
        val reopened = Json.decodeFromString<TimelineState>(Json.encodeToString(reset))
        val extended = reopened.copy(spans = reopened.spans + TimelineSpan("continued", 0, 98)).resolveRack()
        assertEquals(reset.durationFrames + 98, extended.durationFrames)
        assertEquals(1.0, extended.spans.first().playbackRate, .0)
    }

    @Test fun versionsFollowEditsAndRestoreExactSourceClipsCrossfadesAndSectionAnchors() {
        val stored = book.prepareTake("r2", 140, 260).keepVersion("r2", "r2", 2.0, 7, true)
        val initial = stored.takeRegions().single()
        assertEquals(ORIGINAL_TAKE_VERSION, initial.activeId)
        val second = stored.previewTake(initial.id, "r2")
        assertEquals(140L, second.start)
        assertEquals(193L, second.end)
        val third = second.book.prepareTake("r3", second.start, second.end).keepVersion("r3", "r2", 0.0, 8, false)
        val fromDisk = Json.decodeFromString<ProjectSnapshot>(Json.encodeToString(third))
        validateSnapshot(fromDisk)
        val versions = fromDisk.takeRegions().single().versions.map { it.id }
        assertEquals(listOf(ORIGINAL_TAKE_VERSION, "r2", "r3"), versions)
        val chosen = fromDisk.previewTake(initial.id, "r3")
        val restored = chosen.book.previewTake(initial.id, ORIGINAL_TAKE_VERSION).book
        assertEquals(original.spans, restored.timeline.spans)
        assertEquals(original.joins, restored.timeline.joins)
        assertEquals(original.sections, restored.timeline.sections)
        val trimmed = restored.copy(timeline = TimelineEditor.remove(restored.timeline, 20, 50))
        val region = trimmed.takeRegions().single()
        assertEquals(110L, region.start)
        assertEquals(230L, region.end)
        val retimed = trimmed.copy(timeline = TimelineEditor.tempo(trimmed.timeline, 0, region.start, 2.0))
        assertEquals(55L, retimed.takeRegions().single().start)
        val cut = retimed.takeRegions().single()
        val removed = retimed.copy(timeline = TimelineEditor.remove(retimed.timeline, cut.start, cut.end))
        assertTrue(removed.takeRegions().isEmpty())
        assertEquals(3, removed.takeGroups.single().versions.size)
    }

    @Test fun acceptedLegacyTakesInUndoAndRedoRecoverTheSameRegionAndOriginal() {
        val second = TimelineEditor.retake(original, 140, 260, TimelineSpan("r2", 0, 53), 7)
        val third = TimelineEditor.retake(second, 140, 193, TimelineSpan("r3", 0, 91), 8)
        val legacy = book.copy(timeline = second, undo = listOf(original), redo = listOf(third))
        val recovered = legacy.recoverTakeGroups()
        assertEquals(recovered, recovered.recoverTakeGroups())
        val region = recovered.takeRegions().single()
        assertEquals("r2", region.activeId)
        assertEquals(listOf(ORIGINAL_TAKE_VERSION, "r2", "r3"), region.versions.map { it.id })
        val restored = recovered.previewTake(region.id, ORIGINAL_TAKE_VERSION).book
        assertEquals(original.spans, restored.timeline.spans)
        assertEquals(original.sections, restored.timeline.sections)
        assertEquals(original.joins, restored.timeline.joins)
    }

    @Test fun partialCrossingAndTempoSelectionsFollowEachVersionAndRoundTripExactly() {
        val stored = book.prepareTake("r2", 140, 260).keepVersion("r2", "r2", 0.0, 7, true)
            .prepareTake("r3", 140, 260).keepVersion("r3", "r2", 0.0, 8, true)
        val layout = TimelineLayout(original.spans)
        val inside = layout.passage(160, 254)
        val crossing = layout.passage(100, 168)
        val gain = AudioEffect(EffectKind.GAIN, inside, -6.0)
        val tempo = AudioEffect(EffectKind.TEMPO, inside, .75)
        val state = stored.timeline.copy(savedSelections = listOf(inside, crossing)).changeEffect(gain).changeEffect(tempo)
        val edited = stored.copy(timeline = state)
        val second = edited.previewTake("r2", "r2").book
        val middle = EffectScope(passage = listOf(SourceRange("r2", 9, 50)))
        assertEquals(listOf(middle, EffectScope(passage = listOf(SourceRange("a", 100, 140), SourceRange("r2", 0, 12)))),
            second.timeline.savedSelections)
        assertEquals(gain.copy(scope = middle), second.timeline.effectRack().single { it.kind == EffectKind.GAIN })
        assertEquals(tempo.copy(scope = middle), second.timeline.effectRack().single { it.kind == EffectKind.TEMPO })
        assertEquals(state.selectionMarkers.single { it.scope == inside }.number, second.timeline.selectionMarkers.single { it.scope == middle }.number)
        val clip = second.timeline.spans.first { it.takeId == "r2" && it.sourceStart == 9L }
        assertEquals(-6.0, clip.gainDb, .0)
        assertEquals(.75, clip.playbackRate, .0)
        val third = second.previewTake("r2", "r3").book
        val restored = third.previewTake("r2", ORIGINAL_TAKE_VERSION).book
        assertEquals(state.savedSelections, restored.timeline.savedSelections)
        assertEquals(state.effectRack(), restored.timeline.effectRack())
        assertEquals(state.selectionMarkers, restored.timeline.selectionMarkers)
        assertEquals(state.spans, restored.timeline.spans)
    }
}

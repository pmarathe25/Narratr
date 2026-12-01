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

    private fun ProjectSnapshot.cut(from: Long, to: Long, id: String) = cutTake(from, to, id)

    @Test fun wholeBookCutCanBeRestoredAtZeroAfterAppendingWithoutLosingEdits() {
        val marked = TimelineLayout(original.spans).passage(150, 250)
        val timeline = original.changeEffect(AudioEffect(EffectKind.GAIN, marked, -3.0))
        val edited = book.copy(timeline = timeline)
        val empty = edited.cut(0, edited.durationFrames, "whole")
        assertEquals(0L, empty.durationFrames)
        val point = empty.takeRegions().single()
        assertEquals(0L, point.start)
        assertEquals(0L, point.end)
        assertEquals(CUT_TAKE_VERSION, point.activeId)
        val reopened = Json.decodeFromString<ProjectSnapshot>(Json.encodeToString(empty))
        validateSnapshot(reopened)
        val withAppend = reopened.copy(timeline = reopened.timeline.copy(spans = listOf(TimelineSpan("r3", 0, 20))).resolveRack())
        val restored = withAppend.previewTake("whole", ORIGINAL_TAKE_VERSION)
        assertEquals(0L, restored.start)
        assertEquals(edited.durationFrames, restored.end)
        assertEquals(420L, restored.book.durationFrames)
        assertEquals(timeline.spans, restored.book.timeline.spans.dropLast(1))
        assertEquals(timeline.joins, restored.book.timeline.joins)
        assertEquals(timeline.sections, restored.book.timeline.sections)
        assertEquals(timeline.effects, restored.book.timeline.effects)
        assertEquals(timeline.selectionMarkers, restored.book.timeline.selectionMarkers)
        validateSnapshot(restored.book)
    }

    @Test fun adjacentSkippedRegionsRemainInSourceOrderWhicheverOneIsRestoredFirst() {
        val skipped = book.cut(0, 200, "left").cut(0, 200, "right")
        assertEquals(0L, skipped.durationFrames)
        assertEquals(listOf("left", "right"), skipped.takeRegions().map { it.id })
        for ((first, second) in listOf("left" to "right", "right" to "left")) {
            val one = skipped.previewTake(first, ORIGINAL_TAKE_VERSION).book
            val two = one.previewTake(second, ORIGINAL_TAKE_VERSION).book
            assertEquals(original.spans, two.timeline.spans)
            assertEquals(original.sections, two.timeline.sections)
            assertEquals(original.joins, two.timeline.joins)
            assertEquals(listOf(0L, 200L), two.takeRegions().map { it.start })
        }
    }

    @Test fun nestedCutPointReturnsWithItsOuterVersionAndKeepsItsOwnAlternatives() {
        val inner = book.prepareTake("r2", 140, 170).keepVersion("r2", "r2", 0.0, 8, true).cut(140, 170, "request")
        val outer = inner.cut(100, 180, "outer")
        assertEquals(listOf("outer"), outer.takeRegions().map { it.id })
        val recovered = outer.previewTake("outer", ORIGINAL_TAKE_VERSION).book
        val point = recovered.takeRegions().single { it.id == "r2" }
        assertEquals(140L, point.start)
        assertEquals(point.start, point.end)
        assertEquals(listOf(ORIGINAL_TAKE_VERSION, "r2", CUT_TAKE_VERSION), point.versions.map { it.id })
        val restored = recovered.previewTake("r2", ORIGINAL_TAKE_VERSION).book
        assertEquals(original.spans, restored.timeline.spans)
        assertEquals(original.sections, restored.timeline.sections)
        assertEquals(original.joins, restored.timeline.joins)
    }

    @Test fun restoringSkippedOuterRecordingPreservesTheLevelsOfANestedReplacement() {
        val outer = book.prepareTake("r2", 0, 120).keepVersion("r2", "r2", 3.0, 0, true).previewTake("r2", "r2")
        val inner = outer.book.prepareTake("r3", 10, 40).keepVersion("r3", "r3", 9.0, 0, true).previewTake("r3", "r3")
        val parent = inner.book.takeRegions().single { it.id == "r2" }
        val skipped = inner.book.cut(parent.start, parent.end, "cut-request")
        val restored = skipped.previewTake("r2", "r2").book
        assertEquals(inner.book.timeline.spans, restored.timeline.spans)
        assertEquals("r3", restored.takeRegions().single { it.id == "r3" }.activeId)
    }

    @Test fun nestedRecordingBelongsToTheActiveParentTakeAcrossSwitchesAndReopen() {
        val outer = book.prepareRecordingTake("r2", 100, 220).keepVersion("r2", "r2", 0.0, 0, true)
            .previewTake("r2", "r2").book
        val inner = outer.prepareRecordingTake("r3", 100, 130).keepVersion("r3", "r3", 0.0, 0, true)
            .previewTake("r3", "r3").book
        val correction = inner.takeRegions().single { it.id == "r3" }
        assertEquals(TakeParent("r2", "r2"), correction.parent)

        val refreshed = inner.keepVersion("r2", "r2", 3.0, 4, true).assembleTake("r2", "r2", refresh = true).book
        assertEquals(correction, refreshed.takeRegions().single { it.id == "r3" })
        assertTrue(refreshed.timeline.spans.any { it.takeId == "r3" })

        val switched = refreshed.previewTake("r2", ORIGINAL_TAKE_VERSION).book
        assertEquals(listOf("r2"), switched.takeRegions().map { it.id })
        assertFalse(switched.timeline.spans.any { it.takeId == "r3" })
        val reopened = Json.decodeFromString<ProjectSnapshot>(Json.encodeToString(switched))
        validateSnapshot(reopened)
        val restored = reopened.previewTake("r2", "r2").book
        assertEquals(refreshed.timeline.spans, restored.timeline.spans)
        assertEquals(correction, restored.takeRegions().single { it.id == "r3" })
    }

    @Test fun switchingACorrectionKeepsItsParentAfterACutMakesTheirBoundariesEqual() {
        val outer = book.prepareRecordingTake("r2", 100, 160).keepVersion("r2", "r2", 0.0, 0, true)
            .previewTake("r2", "r2").book
        val inner = outer.prepareRecordingTake("r3", 100, 140).keepVersion("r3", "r3", 0.0, 0, true)
        val cut = inner.withEdit(TimelineEditor.remove(inner.timeline, 140, 153))
        assertEquals(listOf(140L, 140L), cut.takeRegions().map { it.end })

        val switched = cut.previewTake("r3", "r3").book
        assertEquals(listOf("r2", "r3"), switched.takeRegions().map { it.id })
        assertEquals(listOf(191L, 191L), switched.takeRegions().map { it.end })
        val otherParent = switched.previewTake("r2", ORIGINAL_TAKE_VERSION).book
        assertEquals(listOf("r2"), otherParent.takeRegions().map { it.id })
        val restored = otherParent.previewTake("r2", "r2").book
        assertEquals(switched.timeline.spans, restored.timeline.spans)
        assertEquals(switched.takeRegions(), restored.takeRegions())
        val original = restored.previewTake("r3", ORIGINAL_TAKE_VERSION).book
        assertEquals(cut.timeline.spans, original.timeline.spans)
        assertEquals(cut.takeRegions(), original.takeRegions())
    }

    @Test fun emptyCorrectionRemainsAtTheSamePointWhenSwitchingBackToItsParent() {
        val blank = SourceTake("blank", TakeKind.RETAKE, finished = true)
        val outer = book.copy(takes = book.takes + blank)
            .prepareRecordingTake("r2", 100, 160).keepVersion("r2", "r2", 0.0, 0, true)
            .previewTake("r2", "r2").book
        val inner = outer.prepareRecordingTake(blank.id, 100, 140).keepVersion(blank.id, blank.id, 0.0, 0, true)
        val cut = inner.withEdit(TimelineEditor.remove(inner.timeline, 140, 153))
        val empty = cut.previewTake(blank.id, blank.id).book
        assertEquals(listOf(100L, 100L), empty.takeRegions().map { it.end })

        val otherParent = empty.previewTake("r2", ORIGINAL_TAKE_VERSION).book
        assertEquals(listOf("r2"), otherParent.takeRegions().map { it.id })
        val restored = otherParent.previewTake("r2", "r2").book
        assertEquals(empty.timeline.spans, restored.timeline.spans)
        assertEquals(empty.takeRegions(), restored.takeRegions())
        val audible = restored.previewTake(blank.id, ORIGINAL_TAKE_VERSION).book
        assertEquals(cut.timeline.spans, audible.timeline.spans)
        assertEquals(cut.takeRegions(), audible.takeRegions())
    }

    @Test fun crossingSelectionOffersAnExistingRegionAndUncoveredAudioWithoutSilentlyTrimming() {
        val grouped = book.prepareRecordingTake("r2", 100, 200).keepVersion("r2", "r2", 0.0, 0, true)
        val crossing = grouped.resolveRetakeSelection(150, 250) as RetakeSelection.Conflict
        assertEquals(listOf("r2"), crossing.regions.map { it.id })
        assertEquals(listOf(FrameInterval(200, 250)), crossing.uncovered)
        assertTrue(runCatching { grouped.prepareRecordingTake("r3", 150, 250) }.isFailure)
        assertEquals("r2", grouped.prepareRecordingTake("r3", 100, 200).pendingRetakes["r3"])
        assertNull(grouped.prepareRecordingTake("r3", 200, 250).takeGroups.last().parent)

        val enclosing = grouped.resolveRetakeSelection(50, 250) as RetakeSelection.Conflict
        assertEquals(listOf(FrameInterval(50, 100), FrameInterval(200, 250)), enclosing.uncovered)
    }

    @Test fun aSelectionCrossingAChildOffersTheUncoveredPartInsideItsParent() {
        val grouped = book.prepareRecordingTake("r2", 100, 240).keepVersion("r2", "r2", 0.0, 0, true)
            .prepareRecordingTake("r3", 140, 180).keepVersion("r3", "r3", 0.0, 0, true)
        val crossing = grouped.resolveRetakeSelection(150, 210) as RetakeSelection.Conflict
        assertEquals(listOf("r3"), crossing.regions.map { it.id })
        assertEquals(listOf(FrameInterval(180, 210)), crossing.uncovered)
        val uncovered = grouped.resolveRetakeSelection(180, 210) as RetakeSelection.Ready
        assertEquals(TakeParent("r2", ORIGINAL_TAKE_VERSION), uncovered.parent)
    }

    @Test fun legacyCrossingsReportAffectedRegionsAndAllowRecordingForAnExactRegion() {
        val legacy = book.prepareTake("r2", 100, 200).keepVersion("r2", "r2", 0.0, 0, true)
            .prepareTake("r3", 150, 250).keepVersion("r3", "r3", 0.0, 0, true)
        assertEquals(listOf("r3"), legacy.crossingTakeRegions("r2").map { it.id })
        assertEquals(listOf("r2"), legacy.crossingTakeRegions("r3").map { it.id })
        assertEquals("r2", legacy.prepareRecordingTake("new", 100, 200, "r2").pendingRetakes["new"])
        val ambiguous = legacy.resolveRetakeSelection(160, 180) as RetakeSelection.Conflict
        assertEquals(listOf("r2", "r3"), ambiguous.regions.map { it.id })
        assertTrue(ambiguous.uncovered.isEmpty())
    }

    @Test fun emptyRecordingIsAnInactiveAlternativeAndCanBeFollowedByAnotherRecordingAtThePoint() {
        val blank = SourceTake("blank", TakeKind.RETAKE, finished = true)
        val stored = book.copy(takes = book.takes + blank).prepareTake(blank.id, 100, 160)
            .keepVersion(blank.id, blank.id, 0.0, 0, false)
        assertEquals(original.spans, stored.timeline.spans)
        assertEquals(ORIGINAL_TAKE_VERSION, stored.takeRegions().single().activeId)
        val point = stored.previewTake(blank.id, blank.id)
        assertEquals(100L, point.start)
        assertEquals(point.start, point.end)
        val another = point.book.prepareTake("r3", point.start, point.end, regionId = blank.id)
            .keepVersion("r3", blank.id, 0.0, 0, false)
        assertEquals(340L, another.durationFrames)
        val active = another.previewTake(blank.id, "r3")
        assertEquals(431L, active.book.durationFrames)
        val restored = active.book.previewTake(blank.id, ORIGINAL_TAKE_VERSION).book
        assertEquals(original.spans, restored.timeline.spans)
        validateSnapshot(restored)
    }

    @Test fun deletingActiveAndInactiveTakesKeepsTheOriginalAndCanBeUndone() {
        val stored = book.prepareTake("r2", 140, 260).keepVersion("r2", "r2", 0.0, 7, true)
            .prepareTake("r3", 140, 260).keepVersion("r3", "r2", 0.0, 8, true)
        val active = stored.previewTake("r2", "r2").book
        val inactiveDeleted = active.removeRetake("r3")
        assertEquals(active.timeline.spans, inactiveDeleted.timeline.spans)
        assertEquals(listOf(ORIGINAL_TAKE_VERSION, "r2"), inactiveDeleted.takeRegions().single().versions.map { it.id })

        val deleted = inactiveDeleted.removeRetake("r2")
        val reopened = Json.decodeFromString<ProjectSnapshot>(Json.encodeToString(deleted))
        validateSnapshot(reopened)
        assertEquals(original.spans, reopened.timeline.spans)
        assertEquals(original.joins, reopened.timeline.joins)
        assertEquals(listOf(ORIGINAL_TAKE_VERSION), reopened.takeRegions().single().versions.map { it.id })
        assertTrue(runCatching { reopened.previewTake("r2", "r2") }.isFailure)
        val undone = reopened.copy(timeline = reopened.undo.last())
        assertEquals("r2", undone.takeRegions().single().activeId)
        assertEquals(active.timeline.spans, undone.timeline.spans)
        assertEquals(reopened, reopened.removeRetake("r2"))
    }

    @Test fun deletingTakeOneProtectsOverlappingActiveAudioAndTheFinalTake() {
        val stored = book.prepareTake("r2", 100, 180).keepVersion("r2", "r2", 0.0, 7, true)
            .prepareTake("r3", 155, 220).keepVersion("r3", "r3", 0.0, 8, true)
        assertEquals(TakeDeletionBlock.ActiveOverlap, stored.takeDeletionBlock("r2", ORIGINAL_TAKE_VERSION))
        assertTrue(runCatching { stored.removeRetake(ORIGINAL_TAKE_VERSION, "r2") }.isFailure)

        val switched = stored.previewTake("r2", "r2").book
        val deleted = switched.removeRetake(ORIGINAL_TAKE_VERSION, "r2")
        val restored = Json.decodeFromString<ProjectSnapshot>(Json.encodeToString(deleted))
        validateSnapshot(restored)
        assertEquals(switched.timeline.spans, restored.timeline.spans)
        assertEquals(switched.timeline.takePlacements, restored.timeline.takePlacements)
        assertEquals(switched.takes, restored.takes)
        assertEquals(listOf("r2"), restored.takeRegions().first { it.id == "r2" }.versions.map { it.id })
        assertEquals(TakeDeletionBlock.LastTake, restored.takeDeletionBlock("r2", "r2"))
        assertTrue(runCatching { restored.removeRetake("r2", "r2") }.isFailure)
        assertEquals(switched.timeline, restored.undo.last())
    }

    @Test fun deletingAnEmptyTakeRestoresAudioAndLeavesTheCutVersionAvailable() {
        val blank = SourceTake("blank", TakeKind.RETAKE, finished = true)
        val cut = book.copy(takes = book.takes + blank).cut(100, 160, "group")
        val stored = cut.prepareTake(blank.id, 100, 100, "group").keepVersion(blank.id, "group", 0.0, 0, false)
        val deleted = stored.previewTake("group", blank.id).book.removeRetake(blank.id)
        assertEquals(original.spans, deleted.timeline.spans)
        assertEquals(listOf(ORIGINAL_TAKE_VERSION, CUT_TAKE_VERSION), deleted.takeRegions().single().versions.map { it.id })
        val originalOnly = deleted.removeRetake(CUT_TAKE_VERSION, "group")
        assertEquals(deleted.timeline.spans, originalOnly.timeline.spans)
        assertEquals(listOf(ORIGINAL_TAKE_VERSION), originalOnly.takeRegions().single().versions.map { it.id })
        validateSnapshot(originalOnly)
    }

    @Test fun deletingAnActiveLegacyCutRequiresSwitchingIfAnotherRegionOverlaps() {
        val active = book.prepareTake("r2", 100, 160).keepVersion("r2", "r2", 0.0, 0, true)
            .cut(120, 140, "cut")
        assertEquals(TakeDeletionBlock.ActiveOverlap, active.takeDeletionBlock("cut", CUT_TAKE_VERSION))
        assertTrue(runCatching { active.removeRetake(CUT_TAKE_VERSION, "cut") }.isFailure)
        val restored = active.previewTake("cut", ORIGINAL_TAKE_VERSION).book
        val deleted = restored.removeRetake(CUT_TAKE_VERSION, "cut")
        assertEquals(restored.timeline.spans, deleted.timeline.spans)
        assertTrue("cut" in deleted.timeline.deletedCutGroups)
    }

    @Test fun deletingOneCutAtASharedPointLeavesTheOtherAndCanBeUndoneOrCutAgain() {
        val skipped = book.cut(0, 200, "left").cut(0, 200, "right")
        val deleted = skipped.removeRetake(CUT_TAKE_VERSION, "left")
        val reopened = Json.decodeFromString<ProjectSnapshot>(Json.encodeToString(deleted))
        validateSnapshot(reopened)
        assertEquals(original.spans.take(1), reopened.timeline.spans)
        assertEquals("right", reopened.takeRegions().single().id)
        assertTrue(runCatching { reopened.previewTake("left", CUT_TAKE_VERSION) }.isFailure)
        assertEquals(reopened, reopened.removeRetake(CUT_TAKE_VERSION, "left"))
        assertEquals(skipped.timeline, reopened.undo.last())

        val recut = reopened.cut(0, 200, "recut")
        assertEquals(0L, recut.durationFrames)
        assertEquals(listOf("left", "right"), recut.takeRegions().map { it.id })
        assertEquals(reopened.timeline, recut.undo.last())
    }

    @Test fun passageEffectsMapAcrossASkipOntoAnotherRecordingAndReturnToTheirOriginalSource() {
        val stored = book.prepareTake("r2", 140, 260).keepVersion("r2", "r2", 0.0, 7, true)
        val scope = TimelineLayout(original.spans).passage(160, 254)
        val gain = AudioEffect(EffectKind.GAIN, scope, -3.0)
        val edited = stored.copy(timeline = stored.timeline.changeEffect(gain))
        val cut = edited.cut(140, 260, "new")
        assertEquals(listOf(scope), cut.timeline.effectSelections)
        val moved = cut.copy(timeline = TimelineEditor.remove(cut.timeline, 20, 40)).previewTake("r2", "r2")
        assertEquals(120L, moved.start)
        val projected = moved.book.timeline.effectSelections.single()
        assertEquals(listOf(SourceRange("r2", 9, 50)), projected.passage)
        assertEquals(-3.0, moved.book.timeline.spans.first { it.takeId == "r2" && it.sourceStart == 9L }.gainDb, .0)
        val original = moved.book.previewTake("r2", CUT_TAKE_VERSION).book.previewTake("r2", ORIGINAL_TAKE_VERSION)
        assertEquals(120L, original.start)
        assertEquals(listOf(scope), original.book.timeline.effectSelections)
        assertEquals(edited.timeline.selectionMarkers, original.book.timeline.selectionMarkers)
    }

    @Test fun legacyTempoAndRetakeKeepTheSameSnapshotOnDiskAndInMemory() {
        val tempo = book.withEdit(TimelineEditor.tempo(book.timeline, 0, 80, .8))
        val scope = EffectScope(passage = listOf(SourceRange("a", 0, 80)))
        assertEquals(listOf(scope), tempo.timeline.effectSelections)
        val grouped = tempo.prepareTake("r2", 150, 240).keepVersion("r2", "r2", 0.0, 7, true)
        val selected = grouped.withEdit(grouped.previewTake("r2", "r2").book.timeline)
        val buffered = selected.withEdit(selected.timeline.withCleanup(CleanupSettings(70.0, .35), null))
        val bytes = Json.encodeToString(ProjectSnapshot.serializer(), buffered)
        val reopened = Json.decodeFromString<ProjectSnapshot>(bytes).restoreEffectInheritance()
        assertEquals(buffered, reopened)
        assertEquals(bytes, Json.encodeToString(ProjectSnapshot.serializer(), reopened))
        assertEquals(listOf(scope), reopened.timeline.effectSelections)
    }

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
        val crossingGain = AudioEffect(EffectKind.GAIN, crossing, -2.0)
        val state = stored.timeline.changeEffect(gain).changeEffect(tempo)
            .changeEffect(crossingGain).changeEffect(crossingGain, remove = true)
        val edited = stored.copy(timeline = state)
        val second = edited.previewTake("r2", "r2").book
        val middle = EffectScope(passage = listOf(SourceRange("r2", 9, 50)))
        assertEquals(listOf(middle, EffectScope(passage = listOf(SourceRange("a", 100, 140), SourceRange("r2", 0, 12)))),
            second.timeline.effectSelections)
        assertEquals(gain.copy(scope = middle), second.timeline.effectRack().single { it.kind == EffectKind.GAIN })
        assertEquals(tempo.copy(scope = middle), second.timeline.effectRack().single { it.kind == EffectKind.TEMPO })
        assertEquals(state.selectionMarkers.single { it.scope == inside }.number, second.timeline.selectionMarkers.single { it.scope == middle }.number)
        val clip = second.timeline.spans.first { it.takeId == "r2" && it.sourceStart == 9L }
        assertEquals(-6.0, clip.gainDb, .0)
        assertEquals(.75, clip.playbackRate, .0)
        val third = second.previewTake("r2", "r3").book
        val restored = third.previewTake("r2", ORIGINAL_TAKE_VERSION).book
        assertEquals(state.effectSelections, restored.timeline.effectSelections)
        assertEquals(state.effectRack(), restored.timeline.effectRack())
        assertEquals(state.selectionMarkers, restored.timeline.selectionMarkers)
        assertEquals(state.spans, restored.timeline.spans)
    }
}

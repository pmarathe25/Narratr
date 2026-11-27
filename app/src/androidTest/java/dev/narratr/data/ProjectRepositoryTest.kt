package dev.narratr.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProjectRepositoryTest {
    @Test
    fun restoredRecordingRemainsEditableAndCaptureReplayCannotDuplicateASection() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Narration")
        val first = listOf(PcmChunk("audio/first.pcm", 200))
        val second = listOf(PcmChunk("audio/second.pcm", 300))
        val section = Section("chapter", "Chapter", 50)
        repository.beginTake(project.id, "first", TakeKind.RECORDING)
        repository.commitTake(project.id, "first", first, emptyList())

        repository.applyTempo(project.id, 10, 110, 0.5)
        repository.beginTake(project.id, "second", TakeKind.RECORDING)
        val take = repository.commitTake(project.id, "second", second, listOf(section), interrupted = true)
        assertEquals(600L, take.durationFrames)
        assertEquals(350L, take.timeline.sections.last().frame)
        assertTrue(take.takes.last().interrupted)
        assertEquals(take, repository.commitTake(project.id, "second", second, listOf(section)))

        val restored = repository.restoreProject(take, "Restored book")
        assertNotEquals(project.id, restored.id)
        assertEquals(take.timeline, restored.timeline)
        val reverted = repository.undo(restored.id)
        assertEquals(500L, reverted.durationFrames)
        assertEquals(250L, reverted.timeline.sections.last().frame)
        assertEquals(600L, repository.getProject(project.id)?.durationFrames)

        val removed = repository.removeSection(project.id, section.id)
        assertEquals(removed, repository.commitTake(project.id, "second", second, listOf(section)))
    }

    @Test
    fun markerUndoPreservesOtherEditsAndProtectsOnlyTheOpeningSection() = runBlocking {
        val repository = ProjectRepository.open(InstrumentationRegistry.getInstrumentation().targetContext)
        val take = SourceTake("take", TakeKind.RECORDING, listOf(PcmChunk("audio/markers.pcm", 200)), finished = true)
        val book = repository.restoreProject(ProjectSnapshot(
            "markers", "Marker history", listOf(take),
            TimelineState(
                spans = listOf(TimelineSpan(take.id, 0, 200)),
                sections = listOf(Section("intro", "Opening", 0), Section("legacy", "Legacy", 0), Section("next", "Next", 80)),
                flags = listOf(ReviewFlag("review", "Review", 30)),
            ),
        ))

        assertTrue(runCatching { repository.removeSection(book.id, "intro") }.isFailure)
        assertTrue(runCatching { repository.addSection(book.id, "Duplicate", 80) }.isFailure)
        val removed = repository.removeSection(book.id, "legacy")
        assertEquals(listOf("intro", "next"), removed.timeline.sections.map { it.id })
        repository.setListeningPosition(book.id, 5)
        val restored = repository.restoreRemovedMarker(book.id, MarkerKind.Section, "legacy", removed.undo.lastIndex)
        assertEquals(book.timeline.sections, restored.timeline.sections)
        assertEquals(book.undo.size, restored.undo.size)
        assertEquals(5L, restored.timeline.listeningFrame)

        val removedFlag = repository.removeFlag(book.id, "review")
        repository.renameSection(book.id, "next", "Renamed")
        val edited = repository.restoreRemovedMarker(book.id, MarkerKind.Flag, "review", removedFlag.undo.lastIndex)
        assertEquals("Renamed", edited.timeline.sections.last().title)
        assertEquals(book.timeline.flags, edited.timeline.flags)
        assertEquals(edited, repository.restoreRemovedMarker(book.id, MarkerKind.Flag, "review", removedFlag.undo.lastIndex))
        // An older snackbar cannot act on a later removal after the flag was restored and edited.
        val removedAgain = repository.removeFlag(book.id, "review")
        assertEquals(removedAgain, repository.restoreRemovedMarker(book.id, MarkerKind.Flag, "review", removedFlag.undo.lastIndex))
        assertTrue(repository.restoreRemovedMarker(book.id, MarkerKind.Flag, "review", removedAgain.undo.lastIndex)
            .timeline.flags.any { it.id == "review" })
    }
}

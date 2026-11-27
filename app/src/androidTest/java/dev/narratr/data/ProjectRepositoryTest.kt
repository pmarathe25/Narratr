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
}

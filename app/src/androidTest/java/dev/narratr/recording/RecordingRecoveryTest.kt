package dev.narratr.recording

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.TimelineEditor
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectRepository
import dev.narratr.data.TakeKind
import dev.narratr.ui.Selection
import dev.narratr.ui.savedRetakeRange
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RecordingRecoveryTest {
    @Test
    fun interruptedChunksAndSectionRecoverExactlyOnceBeforeNextAppend() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Interrupted narration")
        val take = UUID.randomUUID().toString()
        val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, take, CaptureMode.Append), 2)
        repository.beginTake(project.id, take, TakeKind.RECORDING)
        val firstSamples = shortArrayOf(0x1234, -2, 0x0100)
        journal.write(firstSamples, firstSamples.size, ByteArray(firstSamples.size * 2))
        journal.addSection()
        journal.sealChunk()
        journal.write(shortArrayOf(0x5678), 1, ByteArray(2))
        journal.closeOutput()
        // Simulate a process stopping midway through the final sample of an open chunk.
        File(journal.directory, "000000000001.part").appendBytes(byteArrayOf(0x5a))
        val replay = CaptureJournal.read(journal.directory)
        RecordingService.recover(context)
        // This models the database commit having completed just before the journal was acknowledged.
        replay.publish(repository)
        RecordingService.recover(context)

        val recovered = requireNotNull(repository.getProject(project.id))
        val recoveredTake = recovered.takes.single()
        assertTrue(recoveredTake.finished)
        assertTrue(recoveredTake.interrupted)
        assertEquals(listOf(3L, 1L), recoveredTake.chunks.map { it.frameCount })
        assertEquals(4L, recovered.durationFrames)
        assertEquals(listOf(0L, 3L), recovered.timeline.sections.map { it.frame })
        assertArrayEquals(
            byteArrayOf(0x34, 0x12, -2, -1, 0, 1, 0x78, 0x56),
            recoveredTake.chunks.fold(byteArrayOf()) { bytes, chunk -> bytes + File(context.filesDir, chunk.relativePath).readBytes() },
        )

        val nextTake = UUID.randomUUID().toString()
        val next = CaptureJournal.create(
            context.filesDir,
            CaptureState(project.id, nextTake, CaptureMode.Append, startFrame = recovered.durationFrames),
            3,
        )
        repository.beginTake(project.id, nextTake, TakeKind.RECORDING)
        next.write(shortArrayOf(1, 2), 2, ByteArray(4))
        next.finish(message = null, cancel = false)
        val finished = next.publish(repository)
        val continued = requireNotNull(repository.getProject(project.id))
        assertEquals(4L, finished.startFrame)
        assertEquals(6L, finished.positionFrames)
        assertEquals(6L, continued.durationFrames)
        assertEquals(listOf(take, nextTake), continued.timeline.spans.map { it.takeId })
        assertEquals(listOf(0L, 3L), continued.timeline.sections.map { it.frame })
    }

    @Test
    fun cancelledRetakeIsDiscardedDuringRecovery() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Cancelled retake")
        val take = UUID.randomUUID().toString()
        val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, take, CaptureMode.Retake()), 2)
        repository.beginTake(project.id, take, TakeKind.RETAKE)
        journal.write(shortArrayOf(1, 2), 2, ByteArray(4))
        journal.finish(message = null, cancel = true)
        RecordingService.recover(context)

        val restored = requireNotNull(repository.getProject(project.id))
        assertTrue(restored.takes.isEmpty())
        assertEquals(project.timeline, restored.timeline)
        assertFalse(journal.directory.exists())
    }

    @Test
    fun recoveredRetakeResumesItsSourcePassageAfterATempoChange() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val id = repository.createProject("Anchored draft").id
        repository.beginTake(id, "narration", TakeKind.RECORDING)
        val source = repository.commitTake(id, "narration", listOf(PcmChunk("original.pcm", 1000)), emptyList())
        val passage = requireNotNull(TimelineEditor.retakePassage(source.timeline, 200, 600))
        val draftId = UUID.randomUUID().toString()
        val journal = CaptureJournal.create(context.filesDir, CaptureState(id, draftId, CaptureMode.Retake(passage)), 1)
        journal.write(shortArrayOf(1, 2), 2, ByteArray(4))
        journal.finish(message = null, cancel = false)
        CaptureJournal.read(journal.directory).publish(repository)
        // Change timing both before and within the original source selection.
        repository.applyTempo(id, 0, 200, .5)
        val edited = repository.applyTempo(id, 500, 700, 2.0)
        val restored = repository.restoreProject(edited)
        assertEquals(Selection(400, 700), restored.savedRetakeRange())
        assertTrue(runCatching { repository.applyRetake(restored.id, 200, 600, draftId) }.isFailure)
        val applied = repository.applyRetake(restored.id, 400, 700, draftId)
        assertEquals(listOf(draftId), applied.timeline.spans.filter { it.takeId == draftId }.map { it.takeId })
        assertEquals(null, applied.savedRetakeRange())
    }

    @Test
    fun discardingFinishedDraftRemovesItsFilesOnlyWhenUnreferenced() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Discarded retakes")

        suspend fun captureDraft(): CaptureJournal {
            val take = UUID.randomUUID().toString()
            val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, take, CaptureMode.Retake()), 2)
            repository.beginTake(project.id, take, TakeKind.RETAKE)
            journal.write(shortArrayOf(1, 2), 2, ByteArray(4))
            journal.finish(message = null, cancel = false)
            journal.publish(repository)
            return journal
        }

        val local = captureDraft()
        RecordingService.discardDraft(context, project.id, local.takeId)
        assertFalse(local.directory.exists())
        assertTrue(requireNotNull(repository.getProject(project.id)).takes.isEmpty())

        val shared = captureDraft()
        val copy = repository.restoreProject(requireNotNull(repository.getProject(project.id)), "Shared source test")
        RecordingService.discardDraft(context, project.id, shared.takeId)
        assertTrue(requireNotNull(repository.getProject(project.id)).takes.isEmpty())
        val path = requireNotNull(repository.getProject(copy.id)).takes.single().chunks.single().relativePath
        assertTrue(File(context.filesDir, path).isFile)
    }
}

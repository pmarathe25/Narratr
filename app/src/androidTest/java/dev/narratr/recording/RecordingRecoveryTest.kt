package dev.narratr.recording

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.ORIGINAL_TAKE_VERSION
import dev.narratr.data.takeRegions
import dev.narratr.data.ProjectRepository
import dev.narratr.data.PcmChunk
import dev.narratr.data.TakeKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RecordingRecoveryTest {
    @Test fun aMissingFinalChunkLeavesTheJournalAvailableForRetry() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Retry missing chunk")
        val id = UUID.randomUUID().toString()
        val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, id, CaptureMode.Append), 1)
        repository.beginTake(project.id, id, TakeKind.RECORDING)
        repeat(2) {
            journal.write(shortArrayOf(1, 2), 2, ByteArray(4))
            journal.sealChunk()
        }
        journal.finish(null, false)
        val finalChunk = File(journal.directory, "000000000001.pcm")
        val held = File(journal.directory, "held")
        assertTrue(finalChunk.renameTo(held))
        try {
            val failure = runCatching { CaptureJournal.read(journal.directory).publish(repository) }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertTrue(File(journal.directory, "capture.json").isFile)
            assertEquals(0L, repository.getProject(project.id)!!.durationFrames)
        } finally {
            check(held.renameTo(finalChunk))
            CaptureJournal.read(journal.directory).publish(repository)
        }
        assertEquals(4L, repository.getProject(project.id)!!.durationFrames)
        repository.deleteProject(project.id)
    }

    @Test
    fun unreadableChunkListingPreservesTheTakeForRetry() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Retry recording recovery")
        val take = UUID.randomUUID().toString()
        val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, take, CaptureMode.Append), 2)
        try {
            repository.beginTake(project.id, take, TakeKind.RECORDING)
            journal.write(shortArrayOf(712, -1400), 2, ByteArray(4))
            journal.finish(message = null, cancel = false)
            // A regular file at the directory path makes listFiles fail, even on a rooted emulator.
            val saved = File(journal.directory.parentFile, "$take.saved")
            check(journal.directory.renameTo(saved))
            try {
                check(journal.directory.createNewFile())
                val failure = runCatching { journal.publish(repository) }.exceptionOrNull()
                assertTrue("Expected a retryable storage failure, got $failure", failure is IOException)
                assertFalse(requireNotNull(repository.getProject(project.id)).takes.single().finished)
            } finally {
                journal.directory.delete()
                check(saved.renameTo(journal.directory))
            }
            journal.publish(repository)
            assertEquals(2L, requireNotNull(repository.getProject(project.id)).durationFrames)
        } finally {
            repository.deleteProject(project.id)
        }
    }

    @Test
    fun finishingAnEmptyRetakeKeepsTheOriginalAndAZeroDurationAlternative() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Empty retake")
        try {
            repository.beginTake(project.id, "narration", TakeKind.RECORDING)
            repository.commitTake(project.id, "narration", listOf(PcmChunk("audio/narration.pcm", 120)), emptyList())
            val take = UUID.randomUUID().toString()
            repository.prepareRetake(project.id, take, 30, 70)
            repository.beginTake(project.id, take, TakeKind.RETAKE)
            val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, take, CaptureMode.Retake), 2)
            journal.finish(message = null, cancel = false)
            val replay = CaptureJournal.read(journal.directory)
            journal.publish(repository)
            replay.publish(repository)
            RecordingService.recover(context)
            val ready = requireNotNull(repository.getProject(project.id))
            val region = ready.takeRegions().single()
            assertEquals(ORIGINAL_TAKE_VERSION, region.activeId)
            assertEquals(setOf(ORIGINAL_TAKE_VERSION, take), region.versions.map { it.id }.toSet())
            assertEquals(120L, ready.durationFrames)
            val shortened = repository.selectTake(project.id, region.id, take)
            assertEquals(80L, shortened.durationFrames)
            assertEquals(30L, shortened.takeRegions().single().start)
            assertEquals(30L, shortened.takeRegions().single().end)
            val restored = repository.selectTake(project.id, region.id, ORIGINAL_TAKE_VERSION)
            assertEquals(ready.timeline.spans, restored.timeline.spans)
            assertEquals(0L, restored.takes.single { it.id == take }.frameCount)
        } finally {
            repository.deleteProject(project.id)
        }
    }

    @Test
    fun replayedRoomToneJournalKeepsTheNewerAssignment() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Room-tone recovery")
        repository.beginTake(project.id, "narration", TakeKind.RECORDING)
        repository.commitTake(project.id, "narration", listOf(PcmChunk("audio/narration.pcm", 10)), emptyList())

        suspend fun recordTone(): CaptureJournal {
            val takeId = UUID.randomUUID().toString()
            val state = CaptureState(project.id, takeId, CaptureMode.RoomTone("narration"))
            val journal = CaptureJournal.create(context.filesDir, state, 1)
            journal.write(shortArrayOf(1, 2), 2, ByteArray(4))
            journal.finish(message = null, cancel = false)
            return journal
        }

        val first = recordTone()
        val replay = CaptureJournal.read(first.directory)
        first.publish(repository)
        assertEquals(first.takeId, repository.getProject(project.id)?.takes?.first()?.roomToneTakeId)

        val second = recordTone()
        second.publish(repository)
        replay.publish(repository)
        assertEquals(second.takeId, repository.getProject(project.id)?.takes?.first()?.roomToneTakeId)
    }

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
        val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, take, CaptureMode.Retake), 2)
        repository.beginTake(project.id, take, TakeKind.RETAKE)
        journal.write(shortArrayOf(1, 2), 2, ByteArray(4))
        journal.finish(message = null, cancel = true)
        RecordingService.recover(context)

        val restored = requireNotNull(repository.getProject(project.id))
        assertTrue(restored.takes.isEmpty())
        assertEquals(project.timeline, restored.timeline)
        assertFalse(journal.directory.exists())
    }

    @Test fun discardingARestoredDraftCleansItsChunkAndPreservesTheRestOfTheRestore() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Restored draft")
        val folder = "takes/restored-${UUID.randomUUID()}"
        val directory = File(context.filesDir, folder)
        check(directory.mkdirs())
        try {
            for ((index, kind) in listOf(TakeKind.RECORDING, TakeKind.RETAKE).withIndex()) {
                val path = "$folder/chunk-$index.pcm"
                File(context.filesDir, path).writeBytes(byteArrayOf(3, 0))
                repository.beginTake(project.id, "take-$index", kind)
                repository.commitTake(project.id, "take-$index", listOf(PcmChunk(path, 1)), emptyList())
            }
            RecordingService.discardDraft(context, project.id, "take-1")
            assertFalse(File(directory, "chunk-1.pcm").exists())
            assertTrue(File(directory, "chunk-0.pcm").exists())
        } finally {
            repository.deleteProject(project.id)
        }
        assertFalse(directory.exists())
    }

    @Test
    fun discardingFinishedDraftRemovesItsFilesOnlyWhenUnreferenced() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("Discarded retakes")

        suspend fun captureDraft(): CaptureJournal {
            val take = UUID.randomUUID().toString()
            val journal = CaptureJournal.create(context.filesDir, CaptureState(project.id, take, CaptureMode.Retake), 2)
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

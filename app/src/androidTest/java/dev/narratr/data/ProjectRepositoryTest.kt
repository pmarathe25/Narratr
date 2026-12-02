package dev.narratr.data

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ProjectRepositoryTest {
    @Test
    fun attachingARecoveredTakeChecksTheSelectionAndKeepsItsParent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repo = ProjectRepository(context, database)
            val source = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("voice.pcm", 200)), finished = true)
            val book = repo.createProject("Recovered take", source)
            suspend fun finish(takeId: String, frames: Long) {
                repo.beginTake(book.id, takeId, TakeKind.RETAKE)
                repo.commitTake(book.id, takeId, listOf(PcmChunk("$takeId.pcm", frames)), emptyList())
            }
            repo.prepareRetake(book.id, "parent", 40, 100)
            finish("parent", 60)
            repo.selectTake(book.id, "parent", "parent")
            finish("saved", 20)
            val before = repo.getProject(book.id)
            assertTrue(runCatching { repo.keepRetake(book.id, 80, 120, "saved") }.isFailure)
            assertEquals(before, repo.getProject(book.id))

            val attached = repo.keepRetake(book.id, 50, 70, "saved")
            assertEquals(TakeParent("parent", "parent"), attached.takeRegions().single { it.id == "saved" }.parent)
            assertEquals(listOf("parent"), repo.selectTake(book.id, "parent", ORIGINAL_TAKE_VERSION).takeRegions().map { it.id })
            assertEquals(attached.takeRegions(), repo.selectTake(book.id, "parent", "parent").takeRegions())
        } finally {
            database.close()
        }
    }

    @Test
    fun wholeBookCutCanBeUndoneRedoneReopenedAndRestoredWithoutARecording() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repo = ProjectRepository(context, database)
            val source = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("voice.pcm", 100)), finished = true)
            val book = repo.createProject("Cut at zero", source)
            val empty = repo.removeRange(book.id, 0, book.durationFrames)
            assertEquals(0L, empty.durationFrames)
            assertTrue(empty.takeGroups.isEmpty())
            assertEquals(book.timeline.spans, repo.undo(book.id).timeline.spans)
            assertEquals(empty.timeline, repo.redo(book.id).timeline)
            val reopened = ProjectRepository(context, database)
            val restored = reopened.undo(book.id)
            assertEquals(book.timeline.spans, restored.timeline.spans)
            val copy = reopened.restoreProject(empty)
            assertEquals(100L, reopened.undo(copy.id).durationFrames)
        } finally {
            database.close()
        }
    }

    @Test
    fun retakeCompletionKeepsAlternativesAcrossReopenUndoAndBackupRestore() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repo = ProjectRepository(context, database)
            val source = SourceTake("source", TakeKind.RECORDING, listOf(PcmChunk("source.pcm", 200)), finished = true)
            val book = repo.createProject("Retakes", source)
            suspend fun record(id: String, count: Long) {
                repo.prepareRetake(book.id, id, 40, 100)
                repo.beginTake(book.id, id, TakeKind.RETAKE)
                repo.commitTake(book.id, id, listOf(PcmChunk("$id.pcm", count)), emptyList())
            }
            record("dub2", 90)
            record("dub3", 35)
            val reopened = ProjectRepository(context, database)
            val captured = requireNotNull(reopened.getProject(book.id))
            assertTrue(captured.timeline.effectSelections.isEmpty())
            assertTrue(captured.timeline.selectionMarkers.isEmpty())
            val group = captured.takeRegions().single()
            assertEquals(ORIGINAL_TAKE_VERSION, group.activeId)
            assertEquals(3, group.versions.size)
            val selected = TimelineLayout(book.timeline.spans).passage(50, 89)
            val edited = repo.changeEffect(book.id, AudioEffect(EffectKind.GAIN, selected, -3.0))
            val active = reopened.selectTake(book.id, group.id, "dub3")
            assertEquals(175L, active.durationFrames)
            assertEquals("dub3", active.timeline.effectSelections.single().passage.single().takeId)
            val undone = repo.undo(book.id)
            assertEquals(ORIGINAL_TAKE_VERSION, undone.takeRegions().single().activeId)
            assertEquals(edited.timeline.effectSelections, undone.timeline.effectSelections)
            assertEquals(edited.timeline.selectionMarkers, undone.timeline.selectionMarkers)
            assertEquals(edited.timeline.effectRack(), undone.timeline.effectRack())
            assertEquals("dub3", repo.redo(book.id).takeRegions().single().activeId)
            assertTrue(runCatching { reopened.discardTake(book.id, "dub2") }.isFailure)
            val restored = reopened.restoreProject(active)
            assertEquals(230L, reopened.selectTake(restored.id, group.id, "dub2").durationFrames)
            assertEquals(edited.timeline.spans, reopened.selectTake(restored.id, group.id, ORIGINAL_TAKE_VERSION).timeline.spans)
        } finally {
            database.close()
        }
    }

    @Test
    fun newAndImportedBooksGetDefaultsWhileReopenedAndRestoredBooksKeepTheirEdits() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repository = ProjectRepository(context, database)
            val audio = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("audio/voice.pcm", 200)), finished = true)
            val defaults = setOf(
                AudioEffect(EffectKind.NOISE, EffectScope(), -1.0),
                AudioEffect(EffectKind.NORMALIZE, EffectScope(), -19.0),
                AudioEffect(EffectKind.RUMBLE, EffectScope(), 80.0),
            )
            val empty = repository.createProject("New")
            val imported = repository.createProject("Imported", audio)
            assertEquals(defaults, empty.timeline.effectRack().toSet())
            assertEquals(defaults, imported.timeline.effectRack().toSet())

            val rumble = defaults.single { it.kind == EffectKind.RUMBLE }
            val noise = defaults.single { it.kind == EffectKind.NOISE }
            repository.changeEffect(imported.id, rumble, remove = true)
            val edited = repository.changeEffect(imported.id, noise.copy(enabled = false))
            val expected = defaults - rumble - noise + noise.copy(enabled = false)
            val reopened = ProjectRepository(context, database)
            assertEquals(expected, reopened.getProject(edited.id)?.timeline?.effectRack()?.toSet())
            assertEquals(expected, reopened.restoreProject(edited).timeline.effectRack().toSet())

            val older = empty.copy(timeline = empty.timeline.copy(cleanup = CleanupSettings(automatic = true)))
            assertEquals(defaults - rumble, reopened.restoreProject(older).timeline.effectRack().toSet())
        } finally {
            database.close()
        }
    }

    @Test
    fun deletingAnEditedSelectionRemovesOnlyItsOverridesAndUndoRestoresTheRange() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repo = ProjectRepository(context, database)
            val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("voice.pcm", 48000)), finished = true)
            val book = repo.createProject("Selected audio", take)
            val passage = TimelineLayout(book.timeline.spans).passage(12000, 36000)
            val gain = AudioEffect(EffectKind.GAIN, EffectScope(), 2.0)
            repo.changeEffect(book.id, gain)
            val tempo = AudioEffect(EffectKind.TEMPO, passage, .5)
            val edited = repo.changeEffect(book.id, tempo)
            assertEquals(listOf(passage), edited.timeline.effectSelections)
            val undone = repo.undo(book.id)
            assertTrue(undone.timeline.effectSelections.isEmpty())
            assertTrue(undone.timeline.selectionMarkers.isEmpty())
            assertTrue(tempo !in undone.timeline.effectRack())
            assertEquals(edited.timeline, repo.redo(book.id).timeline)
            val removed = repo.removeSelection(book.id, passage)
            assertEquals(listOf(take), removed.takes)
            assertEquals(book.durationFrames, removed.durationFrames)
            assertTrue(removed.timeline.effectSelections.isEmpty())
            assertTrue(gain in removed.timeline.effectRack())
            assertTrue(tempo !in removed.timeline.effectRack())
            assertEquals(edited.timeline, repo.undo(book.id).timeline)
        } finally {
            database.close()
        }
    }

    @Test
    fun legacyDatabaseKeepsSnapshotPartsThroughMigrations() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-${UUID.randomUUID()}.db"
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { database ->
            database.execSQL("CREATE TABLE projects (id TEXT NOT NULL PRIMARY KEY, updatedAt INTEGER NOT NULL)")
            database.execSQL("""
                CREATE TABLE project_snapshot_parts (
                    projectId TEXT NOT NULL, part INTEGER NOT NULL, bytes BLOB NOT NULL,
                    PRIMARY KEY (projectId, part), FOREIGN KEY (projectId) REFERENCES projects(id) ON DELETE CASCADE
                )
            """.trimIndent())
            database.execSQL("INSERT INTO projects VALUES ('old-book', 42)")
            database.execSQL("INSERT INTO project_snapshot_parts VALUES ('old-book', 0, X'7B7D')")
            database.version = 1
        }
        val database = Room.databaseBuilder(context, ProjectDatabase::class.java, name)
            .addMigrations(PROJECT_SUMMARIES_MIGRATION, PROJECT_PLAYHEADS_MIGRATION, PROJECT_DELETION_MIGRATION,
                DELETED_PROJECTS_MIGRATION)
            .build()
        try {
            val dao = database.projects()
            val row = checkNotNull(dao.project("old-book"))
            assertEquals(42L, row.updatedAt)
            assertNull(row.title)
            assertTrue(dao.playheads(row.id).isEmpty())
            assertTrue(!dao.canRecoverProject(row.id))
            withContext(Dispatchers.IO) {
                dao.snapshotParts(row.id).use { cursor ->
                    assertEquals(1, cursor.count)
                    assertTrue(cursor.moveToFirst())
                    assertEquals("{}", cursor.getBlob(0).decodeToString())
                }
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun snapshotSpanningMultipleCursorWindowsKeepsRedoAfterReopening() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repository = ProjectRepository(context, database)
            val original = repository.createProject("Long section title")
            val title = "🎧".repeat(550_000)
            val edited = repository.addSection(original.id, title, 0)
            val reader = ProjectRepository(context, database)
            assertEquals(edited, reader.getProject(original.id))
            repository.undo(original.id)
            assertEquals(original.copy(redo = listOf(edited.timeline)), reader.getProject(original.id))
            assertEquals(edited, reader.redo(original.id))
            reader.undo(original.id)
            assertTrue(reader.addSection(original.id, "Another edit", 0).redo.isEmpty())
        } finally {
            database.close()
        }
    }

    @Test
    fun savedPlayheadsPreserveUndoMappingsWithoutChangingSnapshotParts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repository = ProjectRepository(context, database)
            val id = repository.createProject("Listening position").id
            repository.beginTake(id, "original", TakeKind.RECORDING)
            repository.commitTake(id, "original", listOf(PcmChunk("original.pcm", 300)), emptyList())
            repository.beginTake(id, "replacement", TakeKind.RETAKE)
            repository.commitTake(id, "replacement", listOf(PcmChunk("replacement.pcm", 90)), emptyList())
            repository.applyRetake(id, 40, 100, "replacement")
            val dao = database.projects()
            suspend fun serializedParts() = withContext(Dispatchers.IO) {
                dao.snapshotParts(id).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getBlob(0).decodeToString()) }
                }
            }
            val originalParts = serializedParts()

            // 170 maps to source frame 140 in the old timeline. Audio inside the retake has no old position.
            val shared = repository.setListeningPosition(id, 170)
            assertEquals(140L, shared.undo.last().listeningFrame)
            val insideRetake = repository.setListeningPosition(id, 55)
            assertEquals(140L, insideRetake.undo.last().listeningFrame)
            assertEquals(originalParts, serializedParts())
            assertEquals(2, dao.playheads(id).size)

            val reopened = ProjectRepository(context, database)
            assertEquals(insideRetake, reopened.getProject(id))
            assertEquals(insideRetake, reopened.observeProject(id).first())
            val undone = reopened.undo(id)
            assertEquals(140L, undone.timeline.listeningFrame)
            assertEquals("original", undone.timeline.listeningPosition?.takeId)
            assertTrue(dao.playheads(id).isEmpty())
            assertEquals(undone, ProjectRepository(context, database).getProject(id))
        } finally {
            database.close()
        }
    }

    @Test
    fun deletingOneCopyPreservesSharedAudioUntilTheLastProjectIsDeleted() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        val take = UUID.randomUUID().toString()
        val path = "recordings/$take/000000000000.pcm"
        val file = File(context.filesDir, path)
        try {
            file.parentFile!!.mkdirs()
            file.writeBytes(ByteArray(40))
            val repository = ProjectRepository(context, database)
            val project = repository.createProject("First")
            repository.beginTake(project.id, take, TakeKind.RECORDING)
            val complete = repository.commitTake(project.id, take, listOf(PcmChunk(path, 20)), emptyList())
            val copy = repository.restoreProject(complete, "Second")
            repository.deleteProject(project.id)
            assertNull(repository.getProject(project.id))
            assertTrue(file.isFile)
            assertEquals(listOf(copy.id), repository.observeProjectSummaries().first().map { it.id })
            repository.deleteProject(copy.id)
            assertTrue(!file.exists())
        } finally {
            file.delete()
            file.parentFile?.delete()
            database.close()
        }
    }

    @Test
    fun preRecordingSampleIsLinkedOnlyToItsTakeAndAddsNoBookTime() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repository = ProjectRepository(context, database)
            val id = repository.createProject("Samples").id
            repository.beginTake(id, "tone", TakeKind.ROOM_TONE)
            val sampled = repository.commitTake(id, "tone", listOf(PcmChunk("sample.pcm", 144000)), emptyList())
            assertEquals(0L, sampled.durationFrames)
            repository.beginTake(id, "voice", TakeKind.RECORDING, "tone")
            val first = repository.commitTake(id, "voice", listOf(PcmChunk("voice.pcm", 200)), emptyList())
            assertEquals("tone", first.takes.last().roomToneTakeId)
            assertEquals(200L, first.durationFrames)
            val next = repository.beginTake(id, "next", TakeKind.RECORDING)
            assertNull(next.takes.last().roomToneTakeId)
        } finally {
            database.close()
        }
    }

    @Test
    fun largeUnicodeSnapshotsRoundTripAndUpdateTheLibrary() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ProjectRepository.open(context)
        val project = repository.createProject("abc🎧é".repeat(9_000))
        repository.beginTake(project.id, "recording", TakeKind.RECORDING)
        repository.commitTake(project.id, "recording", listOf(PcmChunk("audio/book.pcm", 200)), emptyList())
        val edited = repository.addSection(project.id, "Chapter", 100)

        assertEquals(edited, repository.getProject(project.id))
        val summary = repository.observeProjectSummaries().first().single { it.id == project.id }
        assertTrue(summary.title.endsWith("…") && project.title.startsWith(summary.title.dropLast(1)))
        assertEquals(200L, summary.durationFrames)
        assertEquals(2, summary.sectionCount)
    }

    @Test
    fun recoveredMarkerBatchKeepsInsertionNumbersAndTiesInEveryRevision() = runBlocking {
        val repository = ProjectRepository.open(InstrumentationRegistry.getInstrumentation().targetContext)
        val book = repository.createProject("Recovered chapters")
        repository.beginTake(book.id, "first", TakeKind.RECORDING)
        repository.commitTake(book.id, "first", listOf(PcmChunk("audio/base.pcm", 200)), emptyList())
        repository.applyTempo(book.id, 0, 200, 0.5)
        repository.beginTake(book.id, "second", TakeKind.RECORDING)
        val markers = listOf(Section("late", "Later", 100), Section("early", "Earlier", 25, markerNumber = 7),
            Section("tie", "At the same time", 25))
        val restored = repository.commitTake(book.id, "second", listOf(PcmChunk("audio/next.pcm", 200)), markers)
        for (state in listOf(restored.timeline, repository.undo(book.id).timeline)) {
            val added = state.sections.filter { it.id in setOf("late", "early", "tie") }
            assertEquals(listOf("early", "tie", "late"), added.map { it.id })
            assertEquals(listOf(7, 8, 2), added.map { it.markerNumber })
            assertEquals(listOf(25L, 25L, 100L), added.map { state.sectionPositions.getValue(it.id).sourceFrame })
        }
    }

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

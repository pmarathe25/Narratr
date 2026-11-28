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
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ProjectRepositoryTest {
    @Test
    fun legacyDatabaseKeepsSnapshotPartsThroughBothMigrations() = runBlocking {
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
            .addMigrations(PROJECT_SUMMARIES_MIGRATION, PROJECT_PLAYHEADS_MIGRATION)
            .build()
        try {
            val dao = database.projects()
            val row = checkNotNull(dao.project("old-book"))
            assertEquals(42L, row.updatedAt)
            assertNull(row.title)
            assertTrue(dao.playheads(row.id).isEmpty())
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
    fun snapshotSpanningMultipleCursorWindowsCanShrinkAfterUndo() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ProjectDatabase::class.java).build()
        try {
            val repository = ProjectRepository(context, database)
            val original = repository.createProject("Long review notes")
            val note = "🎧".repeat(550_000)
            val edited = repository.addFlag(original.id, note, 0)
            val reader = ProjectRepository(context, database)
            assertEquals(edited, reader.getProject(original.id))
            repository.undo(original.id)
            assertEquals(original, reader.getProject(original.id))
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

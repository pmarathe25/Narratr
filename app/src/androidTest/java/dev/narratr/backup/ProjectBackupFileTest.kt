package dev.narratr.backup

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectRepository
import dev.narratr.data.TakeKind
import dev.narratr.data.revisions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ProjectBackupFileTest {
    @Test
    fun documentPreservesAudioAndEditsAndRejectsIncompleteOrCorruptCopies() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = ProjectRepository.open(context)
        val backup = ProjectBackupFile(context)
        val project = repo.createProject("Document transfer")
        val take = UUID.randomUUID().toString()
        val relative = "recordings/$take/000000000000.pcm"
        val original = File(context.filesDir, relative)
        val bytes = ByteArray(150_000) { (it * 13).toByte() }
        val document = File.createTempFile("existing-backup-", ".narratr", context.cacheDir)
        var restoredId: String? = null
        try {
            original.parentFile!!.mkdirs()
            original.writeBytes(bytes)
            repo.beginTake(project.id, take, TakeKind.RECORDING)
            repo.commitTake(project.id, take, listOf(PcmChunk(relative, bytes.size / 2L)), emptyList())
            repo.addSection(project.id, "Chapter two", 320)
            val edited = repo.applyTempo(project.id, 0, 512, 0.8)
            val output = ByteArrayOutputStream()
            backup.save(project.id, output)
            val complete = output.toByteArray()
            backup.saveToDocument(project.id, Uri.fromFile(document))
            assertArrayEquals(complete, document.readBytes())
            val directories = File(context.filesDir, "takes")
            val before = directories.list().orEmpty().toSet()
            val projectsBefore = repo.listProjectIds().toSet()
            val damaged = complete.clone().apply { this[size - 33] = (this[size - 33].toInt() xor 1).toByte() }
            for (invalid in listOf(complete.copyOf(complete.size - 2048), damaged, complete + 0.toByte())) {
                try {
                    backup.restore(invalid.inputStream())
                    throw AssertionError("A damaged file was restored")
                } catch (_: IOException) {
                    assertEquals(projectsBefore, repo.listProjectIds().toSet())
                    assertEquals(before, directories.list().orEmpty().toSet())
                }
            }
            val id = backup.restore(complete.inputStream())
            restoredId = id
            val restored = checkNotNull(repo.getProject(id))
            assertNotEquals(project.id, id)
            assertEquals(edited.revisions.toList(), restored.revisions.toList())
            assertEquals("Document transfer (restored)", restored.title)
            val restoredPath = restored.takes.single().chunks.single().relativePath
            assertNotEquals(relative, restoredPath)
            assertArrayEquals(bytes, File(context.filesDir, restoredPath).readBytes())
            repo.renameSection(id, restored.timeline.sections.last().id, "Renamed after restore")
            assertEquals("Chapter two", repo.getProject(project.id)!!.timeline.sections.last().title)
            assertEquals("Renamed after restore", repo.getProject(id)!!.timeline.sections.last().title)

            assertTrue(original.delete())
            try {
                backup.saveToDocument(project.id, Uri.fromFile(document))
                throw AssertionError("A project with missing audio was exported")
            } catch (_: IOException) {
                assertArrayEquals(complete, document.readBytes())
            }
        } finally {
            document.delete()
            restoredId?.let { repo.deleteProject(it) }
            repo.deleteProject(project.id)
            original.parentFile?.delete()
        }
    }
}

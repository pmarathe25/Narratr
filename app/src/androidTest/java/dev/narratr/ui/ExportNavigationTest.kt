package dev.narratr.ui

import android.app.Application
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.export.ExportDestination
import dev.narratr.export.Mp3Range
import dev.narratr.export.encodeMp3
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportNavigationTest {
    @Test fun exportSurvivesProjectChangesAndCanBeCanceledAndRetried() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as Application
        val model = StudioModel(app)
        val dir = File(app.filesDir, "export-test-${UUID.randomUUID()}").apply { mkdir() }
        val pcm = File(dir, "recording.pcm").apply { writeBytes(ByteArray(SAMPLE_RATE * 2)) }
        val frames = SAMPLE_RATE.toLong()
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(pcm.relativeTo(app.filesDir).path, frames)), finished = true)
        val book = ProjectSnapshot("first", "First book", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, frames)), normalizationLufs = null,
        ))
        val other = book.copy(id = "second", title = "Second book")
        fun start(project: ProjectSnapshot): Uri {
            val uri = Uri.fromFile(File(dir, "${project.id}.mp3"))
            model.prepareExport(project)
            model.finishExportSelection(project.id, ExportDestination.WholeBook(uri))
            return uri
        }

        // Hold the shared encoder to keep the first export active for deterministic navigation.
        val locked = CompletableDeferred<Unit>()
        val hold = launch(Dispatchers.IO) {
            encodeMp3(dir, 1L, listOf(Mp3Range(1L, null)), {
                locked.complete(Unit)
                awaitCancellation()
            }) { _, _ -> error("No audio should be published") }
        }
        try {
            withTimeout(15_000) {
                locked.await()
                instrumentation.runOnMainSync {
                    model.open(book.id)
                    start(book)
                    model.open(null)
                    model.open(other.id)
                    assertEquals(book.id, model.exporting.value?.projectId)
                    model.open(book.id)
                    model.cancelExport()
                }
                model.exporting.first { it == null }
                assertFalse(File(dir, "first.mp3").exists())
                assertTrue(model.lastExports.value.isEmpty())
                hold.cancelAndJoin()

                for (project in listOf(book, other)) {
                    instrumentation.runOnMainSync { start(project) }
                    model.lastExports.first { project.id in it }
                }
                assertEquals(setOf(book.id, other.id), model.lastExports.value.keys)
                for (project in listOf(book, other)) {
                    val file = File(dir, "${project.id}.mp3")
                    assertEquals(listOf(Uri.fromFile(file)), model.lastExports.value[project.id])
                    assertTrue(file.length() > 256)
                }
            }
        } finally {
            hold.cancelAndJoin()
            instrumentation.runOnMainSync { model.cancelExport() }
            withTimeout(10_000) { model.exporting.first { it == null } }
            dir.deleteRecursively()
        }
        Unit
    }
}

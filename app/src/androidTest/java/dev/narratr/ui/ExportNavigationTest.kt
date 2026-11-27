package dev.narratr.ui

import android.net.Uri
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.lifecycle.ViewModelProvider
import dev.narratr.MainActivity
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.export.ExportDestination
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ExportNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun libraryCanCancelTheOriginatingBooksExportAfterOpeningAnotherBook() {
        val model = ui.runOnUiThread { ViewModelProvider(ui.activity)[StudioModel::class.java] }
        val context = ui.activity
        val frames = SAMPLE_RATE * 600L
        val file = File.createTempFile("export-test-", ".pcm", context.filesDir)
        RandomAccessFile(file, "rw").use { it.setLength(frames * 2) }
        val result = File.createTempFile("export-", ".mp3", context.cacheDir)
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(file.name, frames)), finished = true)
        val book = runBlocking {
            model.repository.restoreProject(ProjectSnapshot(
                "test", "Export ${UUID.randomUUID().toString().take(8)}", listOf(take),
                TimelineState(spans = listOf(TimelineSpan(take.id, 0, frames)),
                    sections = listOf(Section("intro", "Introduction", 0))),
            ))
        }
        val other = runBlocking { model.repository.createProject("Another book") }
        try {
            ui.runOnUiThread {
                model.open(book.id)
                model.prepareExport(book)
                model.finishExportSelection(book.id, ExportDestination.WholeBook(Uri.fromFile(result)))
            }
            ui.waitUntil(10_000) { model.exporting.value?.projectId == book.id }
            ui.runOnUiThread {
                model.open(other.id)
                model.cancelExport(other.id)
            }
            assertEquals(book.id, model.exporting.value?.projectId)
            val cancel = ui.onNodeWithContentDescription("Cancel export for ${book.title}")
            cancel.assertDoesNotExist()
            ui.runOnUiThread { model.open(null) }
            ui.waitUntil(30_000) { model.library.value.orEmpty().any { it.id == book.id } }
            ui.onNode(hasScrollAction()).performScrollToKey(book.id)
            cancel.performClick()
            ui.waitUntil(20_000) { model.exporting.value == null }
        } finally {
            ui.runOnUiThread { model.cancelExport(book.id) }
            result.delete()
        }
    }
}

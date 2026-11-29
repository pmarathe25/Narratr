package dev.narratr.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.PcmChunk
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

class RecordingReviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun appendFinishedOutsideEditorFitsTheBookOnceAndPreservesSubsequentSeeking() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val repository = model.repository
        val second = SAMPLE_RATE.toLong()
        fun chunk(takeId: String, seconds: Int): PcmChunk {
            val path = "recordings/$takeId/000000000000.pcm"
            val file = File(app.filesDir, path)
            file.parentFile!!.mkdirs()
            RandomAccessFile(file, "rw").use { it.setLength(seconds * second * 2) }
            return PcmChunk(path, seconds * second)
        }
        val originalId = UUID.randomUUID().toString()
        val original = SourceTake(originalId, TakeKind.RECORDING, listOf(chunk(originalId, 20)), finished = true)
        val book = runBlocking { repository.createProject("Append review", original) }
        try {
            compose.setContent { NarratrApp(model) }
            val takeId = UUID.randomUUID().toString()
            val audio = chunk(takeId, 10)
            val completed = runBlocking {
                repository.setListeningPosition(book.id, 3 * second)
                repository.beginTake(book.id, takeId, TakeKind.RECORDING)
                repository.commitTake(book.id, takeId, listOf(audio), emptyList())
            }
            assertEquals(takeId, completed.pendingRecordingReview)
            assertEquals(20 * second, completed.timeline.listeningFrame)

            compose.runOnIdle { model.open(book.id) }
            val whole = compose.onNodeWithContentDescription("Waveform, 0:00 to 0:30")
            compose.waitUntil(15_000) { runCatching { whole.fetchSemanticsNode() }.isSuccess }
            compose.onNodeWithText("0:20.0").assertExists()
            compose.onNodeWithText("Review take").assertDoesNotExist()
            whole.performSemanticsAction(SemanticsActions.SetProgress) { it(.5f) }
            compose.onNodeWithText("0:15.0").assertExists()
            compose.onNodeWithText("Review take").assertDoesNotExist()
            compose.waitUntil(10_000) {
                runBlocking { repository.getProject(book.id)?.let {
                    it.pendingRecordingReview == null && it.timeline.listeningFrame == 15 * second
                } == true }
            }
            // A replayed recording journal and a fresh editor must both preserve the narrator's position.
            val replayed = runBlocking { repository.commitTake(book.id, takeId, listOf(audio), emptyList()) }
            assertNull(replayed.pendingRecordingReview)
            assertEquals(15 * second, replayed.timeline.listeningFrame)
            compose.onNodeWithContentDescription("Audiobooks").performClick()
            compose.onNodeWithText("Audiobooks").assertExists()
            compose.runOnIdle { model.open(book.id) }
            val position = compose.onNodeWithText("0:15.0")
            compose.waitUntil(10_000) { runCatching { position.fetchSemanticsNode() }.isSuccess }
        } finally {
            compose.runOnIdle { model.open(null) }
            runBlocking { repository.deleteProject(book.id) }
        }
    }
}

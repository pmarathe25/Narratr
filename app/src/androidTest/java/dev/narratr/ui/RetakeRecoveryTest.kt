package dev.narratr.ui

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.ORIGINAL_TAKE_VERSION
import dev.narratr.data.takeRegions
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineEditor
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class RetakeRecoveryTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test fun savedRangeFollowsOriginalAudioAndRequiresReselectionAfterItsContentChanges() {
        val book = ProjectSnapshot(UUID.randomUUID().toString(), "Original",
            timeline = TimelineState(spans = listOf(TimelineSpan("original", 0, 100))))
        try {
            rememberRetakeRange(app, book.id, "replacement", book, Selection(30, 80))
            val trimmed = book.copy(timeline = TimelineEditor.remove(book.timeline, 0, 10))
            assertEquals(Selection(20, 70), savedRetakeRange(app, trimmed, "replacement"))
            val changed = book.copy(timeline = TimelineEditor.remove(book.timeline, 40, 50))
            assertNull(savedRetakeRange(app, changed, "replacement"))
        } finally {
            clearRetakeRanges(app, book.id)
        }
    }

    @Test fun recoveredTakeCanBeAuditionedAndSwappedWithOriginalWithoutLosingEither() {
        val model = StudioModel(app)
        val audio = File(app.filesDir, "retake-review-${UUID.randomUUID()}.pcm")
        val replacementAudio = File(app.filesDir, "replacement-review-${UUID.randomUUID()}.pcm")
        val frames = 4L * SAMPLE_RATE
        audio.writeBytes(ByteArray(2 * frames.toInt()))
        replacementAudio.writeBytes(ByteArray(SAMPLE_RATE))
        val original = SourceTake("original", TakeKind.RECORDING, listOf(PcmChunk(audio.name, frames)), finished = true)
        val retake = SourceTake("replacement", TakeKind.RETAKE, listOf(PcmChunk(replacementAudio.name, SAMPLE_RATE / 2L)),
            finished = true, interrupted = true)
        val timeline = TimelineState(spans = listOf(TimelineSpan(original.id, 0, frames)),
            sections = listOf(Section("section", "Opening", 0)))
        val book = runBlocking {
            model.repository.restoreProject(ProjectSnapshot("test", "Review recovery", listOf(original, retake), timeline))
        }
        val range = Selection(SAMPLE_RATE.toLong(), 2L * SAMPLE_RATE)
        try {
            rememberRetakeRange(app, book.id, retake.id, book, range)
            model.open(book.id)
            compose.setContent { NarratrApp(model) }
            fun snapshot() = runBlocking { requireNotNull(model.repository.getProject(book.id)) }
            fun activeVersion() = snapshot().takeRegions().singleOrNull()?.activeId
            val expand = compose.onNodeWithContentDescription("Expand takes at ${clock(range.start, true)}")
            compose.waitUntil(20_000) { runCatching { expand.fetchSemanticsNode() }.isSuccess }
            expand.performScrollTo().performClick()
            compose.onNodeWithText("Interrupted").assertExists()
            val preview = compose.onNodeWithContentDescription("Preview Take 2")
            compose.waitUntil(15_000) { runCatching { preview.assertIsEnabled() }.isSuccess }
            preview.performScrollTo().performClick()
            assertEquals(ORIGINAL_TAKE_VERSION, activeVersion())
            val use = compose.onNodeWithContentDescription("Use Take 2")
            use.performScrollTo().performClick()
            compose.waitUntil(15_000) { activeVersion() == retake.id }
            val edited = snapshot()
            assertEquals(range.start, edited.timeline.spans.first().sourceEnd)
            assertEquals(retake.id, edited.timeline.spans[1].takeId)
            assertEquals(range.end, edited.timeline.spans.last().sourceStart)
            assertEquals(listOf(original, retake), edited.takes)
            val switchBack = compose.onNodeWithContentDescription("Use Original")
            compose.waitUntil(15_000) { runCatching { switchBack.assertIsEnabled() }.isSuccess }
            switchBack.performScrollTo().performClick()
            compose.waitUntil(15_000) { activeVersion() == ORIGINAL_TAKE_VERSION }
            assertEquals(frames, snapshot().durationFrames)
            assertEquals(listOf(original.id), snapshot().timeline.spans.map { it.takeId }.distinct())
            assertEquals(setOf(ORIGINAL_TAKE_VERSION, retake.id), snapshot().takeRegions().single().versions.map { it.id }.toSet())
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
            clearRetakeRanges(app, book.id)
            audio.delete()
            replacementAudio.delete()
        }
    }
}

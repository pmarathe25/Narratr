package dev.narratr.ui

import android.app.Application
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTouchInput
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
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class RetakeRecoveryTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private fun useVersion(label: String) {
        val action = hasContentDescription("Use $label")
        compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction())).performScrollToNode(action)
        compose.onNode(action).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
    }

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

    @Test fun cuttingTheWholeBookLeavesAVisibleTakePickerAndCanBeReversedAfterReopening() {
        val model = StudioModel(app)
        val frames = 2L * SAMPLE_RATE
        val audio = File(app.filesDir, "edge-${UUID.randomUUID()}.pcm")
        audio.writeBytes(ByteArray(frames.toInt() * 2))
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(audio.name, frames)), finished = true)
        val book = runBlocking { model.repository.createProject("Full book cut", take) }
        fun snapshot() = runBlocking { requireNotNull(model.repository.getProject(book.id)) }
        try {
            model.open(book.id)
            compose.setContent { NarratrApp(model) }
            val list = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithContentDescription("Mark new section").fetchSemanticsNode() }.isSuccess }
            list.performScrollToNode(hasContentDescription("Timeline ruler"))
            compose.onNodeWithContentDescription("Timeline ruler").performTouchInput {
                down(Offset(0f, centerY))
                moveTo(Offset(width.toFloat(), centerY))
                up()
            }
            compose.onNodeWithText("Play selection").assertExists()
            assertTrue(snapshot().timeline.selectionMarkers.isEmpty())
            assertEquals(book.undo.size, snapshot().undo.size)
            list.performScrollToNode(hasText("Cut"))
            compose.onNodeWithText("Cut").performScrollTo().performClick()
            compose.waitUntil(15_000) { snapshot().durationFrames == 0L }
            val restore = compose.onNodeWithContentDescription("Use Original")
            compose.waitUntil(15_000) { runCatching { restore.fetchSemanticsNode() }.isSuccess }
            compose.onNodeWithContentDescription("Audiobooks").performClick()
            compose.onNodeWithText(book.title).performClick()
            val point = compose.onNodeWithContentDescription("Expand takes at 0:00.000")
            compose.waitUntil(15_000) { runCatching { point.fetchSemanticsNode() }.isSuccess }
            point.performScrollTo().performClick()
            compose.onNodeWithContentDescription("Preview Cut").assertDoesNotExist()
            compose.onNodeWithContentDescription("Preview Original").assertIsEnabled()
            useVersion("Original")
            compose.waitUntil(15_000) { snapshot().durationFrames == frames }
            assertEquals(ORIGINAL_TAKE_VERSION, snapshot().takeRegions().single().activeId)
            assertEquals(listOf(take.id), snapshot().timeline.spans.map { it.takeId }.distinct())
            useVersion("Cut")
            compose.waitUntil(15_000) { snapshot().durationFrames == 0L }
            assertEquals(listOf(take), snapshot().takes)
            assertTrue(snapshot().timeline.selectionMarkers.isEmpty())
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
            audio.delete()
        }
    }

    @Test fun interruptedTakeCanBeAuditionedAndSwappedWithOriginalWithoutLosingEither() {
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
            runBlocking { model.repository.keepRetake(book.id, range.start, range.end, retake.id) }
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
            useVersion("Take 2")
            compose.waitUntil(15_000) { activeVersion() == retake.id }
            val edited = snapshot()
            assertEquals(range.start, edited.timeline.spans.first().sourceEnd)
            assertEquals(retake.id, edited.timeline.spans[1].takeId)
            assertEquals(range.end, edited.timeline.spans.last().sourceStart)
            assertEquals(listOf(original, retake), edited.takes)
            val switchBack = compose.onNodeWithContentDescription("Use Original")
            compose.waitUntil(15_000) { runCatching { switchBack.assertIsEnabled() }.isSuccess }
            useVersion("Original")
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

package dev.narratr.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.ViewModelProvider
import dev.narratr.MainActivity
import dev.narratr.data.CleanupSettings
import dev.narratr.data.ReviewFlag
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.Section
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class TimelineGestureTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun openTimeline(
        flags: List<ReviewFlag> = emptyList(),
        cleanup: CleanupSettings = CleanupSettings(),
    ): Pair<StudioModel, ProjectSnapshot> {
        val model = ui.runOnUiThread { ViewModelProvider(ui.activity)[StudioModel::class.java] }
        val frames = SAMPLE_RATE * 20L
        val file = File.createTempFile("gesture-", ".pcm", ui.activity.filesDir)
        RandomAccessFile(file, "rw").use { it.setLength(frames * 2) }
        val take = SourceTake("take", TakeKind.RECORDING, listOf(PcmChunk(file.name, frames)), finished = true)
        val book = runBlocking {
            model.repository.restoreProject(ProjectSnapshot(
                "fixture", "Timeline gestures", listOf(take),
                TimelineState(spans = listOf(TimelineSpan(take.id, 0, frames)),
                    sections = listOf(Section("intro", "Introduction", 0)), flags = flags, cleanup = cleanup),
            ))
        }
        ui.runOnUiThread { model.open(book.id) }
        ui.waitUntil(45_000) { model.currentBook.value?.id == book.id }
        return model to book
    }

    @Test
    fun originalAndCleanedSwitchInPlaceInEditorAndDraftPreview() {
        val (model, book) = openTimeline(cleanup = CleanupSettings(rumbleHz = 120.0))
        val cleaned = ui.onNodeWithText("Cleaned")
        ui.waitUntil(15_000) { runCatching { cleaned.assertExists() }.isSuccess }
        cleaned.assertIsSelected()
        val original = ui.onNodeWithText("Original")
        original.performClick()
        original.assertIsSelected()
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithText("Play").performSemanticsAction(SemanticsActions.OnClick)
            ui.waitUntil(10_000) { (model.listening.value?.frame ?: 0) >= SAMPLE_RATE }
            val before = model.listening.value!!
            assertTrue(!before.preview && !before.cleaned)
            cleaned.performSemanticsAction(SemanticsActions.OnClick)
            ui.mainClock.advanceTimeByFrame()
            val after = model.listening.value!!
            assertTrue(after.cleaned && after.frame >= before.frame)
            ui.waitUntil(10_000) { (model.listening.value?.frame ?: 0) > after.frame }
            ui.runOnUiThread { model.stopPlayback() }
            ui.mainClock.advanceTimeByFrame()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        cleaned.assertIsSelected()
        ui.onNodeWithText("Audio cleanup").performClick()
        val dialog = hasAnyAncestor(isDialog())
        val previewOriginal = ui.onNode(hasText("Original") and dialog)
        val previewCleaned = ui.onNode(hasText("Cleaned") and dialog)
        previewCleaned.assertIsSelected()
        previewOriginal.performClick()
        previewOriginal.assertIsSelected()
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithText("Play preview").performSemanticsAction(SemanticsActions.OnClick)
            val start = model.listening.value!!.frame
            ui.waitUntil(10_000) { (model.listening.value?.frame ?: 0) >= start + SAMPLE_RATE }
            val before = model.listening.value!!
            assertTrue(before.preview && !before.cleaned)
            previewCleaned.performSemanticsAction(SemanticsActions.OnClick)
            ui.mainClock.advanceTimeByFrame()
            val after = model.listening.value!!
            assertTrue(after.preview && after.cleaned && after.frame >= before.frame)
            ui.waitUntil(10_000) { (model.listening.value?.frame ?: 0) > after.frame }
            ui.onNodeWithText("Stop preview").performSemanticsAction(SemanticsActions.OnClick)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(book.timeline.cleanup, runBlocking { model.repository.getProject(book.id)!!.timeline.cleanup })
    }

    @Test
    fun markerListKeepsTransportReachableAndUndoRestoresOnlyTheRemovedFlag() {
        val flags = List(40) { ReviewFlag("flag-$it", "Review ${it + 1}", it * 50L) }
        val (model, book) = openTimeline(flags)
        val flagsTab = ui.onNodeWithText("Flags")
        val markers = ui.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onLast()
        ui.waitUntil(15_000) { runCatching { markers.assertExists() }.isSuccess }
        markers.performScrollToNode(hasText("Flags"))
        flagsTab.performClick()
        markers.performScrollToNode(hasText("Review 40"))
        ui.onNodeWithText("Play").assertIsDisplayed()
        ui.onNodeWithText("Record").assertIsDisplayed()
        ui.onNodeWithContentDescription("Remove Review 40").performClick()
        ui.waitUntil(10_000) { runCatching { ui.onNodeWithText("Undo").assertIsDisplayed() }.isSuccess }
        ui.onNodeWithText("Play").assertIsDisplayed()
        runBlocking { model.repository.renameSection(book.id, "intro", "Revised introduction") }
        ui.onNodeWithText("Undo").performClick()
        ui.waitUntil(10_000) {
            val timeline = runBlocking { model.repository.getProject(book.id) }?.timeline
            timeline?.flags?.size == 40 && timeline.sections.single().title == "Revised introduction"
        }
    }

    @Test
    fun dragSeeksPinchZoomsAndSelectionLeavesThePlayheadAlone() {
        val (model, book) = openTimeline()
        val wave = ui.onNodeWithContentDescription("Waveform from", substring = true)
        ui.waitUntil(15_000) { runCatching { wave.assertExists() }.isSuccess }
        wave.performTouchInput {
            swipe(Offset(width * .25f, centerY), Offset(width * .75f, centerY))
        }
        fun saved() = runBlocking { model.repository.getProject(book.id)!!.timeline.listeningFrame }
        ui.waitUntil(10_000) { saved() in 14L * SAMPLE_RATE..16L * SAMPLE_RATE }
        val playhead = saved()

        wave.performTouchInput {
            down(0, Offset(width * .4f, centerY))
            down(1, Offset(width * .6f, centerY))
            updatePointerTo(0, Offset(width * .3f, centerY))
            updatePointerTo(1, Offset(width * .7f, centerY))
            move()
            up(1)
            up(0)
        }
        val zoomed = ui.onNodeWithContentDescription("Waveform from 0:05.000 to 0:15.000")
        zoomed.assertExists()
        val later = zoomed.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Later window" }
        ui.runOnIdle { later.action() }
        val panned = ui.onNodeWithContentDescription("Waveform from 0:10.000 to 0:20.000")
        panned.assertExists()
        assertEquals(playhead, saved())
        val earlier = panned.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Earlier window" }
        ui.runOnIdle { earlier.action() }
        zoomed.assertExists()
        ui.onNodeWithText("Select range").performClick()
        wave.performTouchInput {
            swipe(Offset(width * .8f, centerY), Offset(width * .3f, centerY))
        }
        ui.onNodeWithText("Retake").assertExists()
        assertEquals(playhead, saved())

        ui.onNodeWithText("Select range").performClick()
        ui.onNodeWithContentDescription("Zoom out").performClick()
        wave.performSemanticsAction(SemanticsActions.SetProgress) { it(2f) }
        ui.waitUntil(10_000) { saved() == 2L * SAMPLE_RATE }
        wave.performSemanticsAction(SemanticsActions.RequestFocus)
        wave.performKeyInput { pressKey(Key.DirectionRight) }
        ui.waitUntil(10_000) { saved() == 3L * SAMPLE_RATE }
        wave.performTouchInput { click(Offset(width * .05f, centerY)) }
        // Real AudioTrack callbacks keep scheduling frames. Drive composition explicitly
        // so Espresso cannot wait out the clip before delivering the drag.
        ui.mainClock.autoAdvance = false
        ui.onNodeWithText("Play").performClick()
        ui.mainClock.advanceTimeByFrame()
        ui.waitUntil(10_000) { model.listening.value != null }
        wave.performTouchInput {
            down(Offset(width * .2f, centerY))
            moveTo(Offset(width * .4f, centerY))
        }
        ui.waitUntil(10_000) { model.listening.value == null }
        wave.performTouchInput { up() }
        ui.waitUntil(10_000) {
            val resumed = model.listening.value?.frame
            resumed != null && resumed in 7L * SAMPLE_RATE..12L * SAMPLE_RATE
        }
        ui.runOnUiThread { model.stopPlayback() }
        ui.mainClock.autoAdvance = true
    }
}

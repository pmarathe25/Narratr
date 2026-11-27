package dev.narratr.ui

import android.Manifest
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.MainActivity
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.recording.ROOM_TONE_SECONDS
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RoomNoiseSamplingTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun samplesAtThePlayheadAndReturnsToCleanupForComparison() {
        val context = ui.activity
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.RECORD_AUDIO,
        )
        val model = ui.runOnUiThread { ViewModelProvider(context)[StudioModel::class.java] }
        val frames = SAMPLE_RATE * 2L
        val takes = listOf(TakeKind.RECORDING, TakeKind.RETAKE).map { kind ->
            val file = File.createTempFile("room-test-", ".pcm", context.filesDir)
            RandomAccessFile(file, "rw").use { it.setLength(frames * 2) }
            SourceTake(kind.name, kind, listOf(PcmChunk(file.name, frames)), finished = true)
        }
        val timeline = TimelineState(
            spans = takes.map { TimelineSpan(it.id, 0, frames) },
            sections = listOf(Section("intro", "Introduction", 0)),
            listeningFrame = frames,
        )
        val book = runBlocking {
            model.repository.restoreProject(ProjectSnapshot("test", "Room sample", takes, timeline))
        }
        ui.runOnUiThread { model.open(book.id) }
        val cleanup = ui.onNodeWithText("Audio cleanup")
        ui.waitUntil(20_000) { runCatching { cleanup.assertExists() }.isSuccess }
        cleanup.performClick()
        ui.onNodeWithText("Record room noise").performClick()
        val recorded = ui.onNodeWithText("Record new sample")
        ui.waitUntil(30_000) { runCatching { recorded.assertExists() }.isSuccess }
        ui.onNodeWithText("Cleaned").assertExists()
        val staged = runBlocking { model.repository.getProject(book.id)!! }
        assertNull(staged.takes.last { it.id == takes.last().id }.roomToneTakeId)
        assertEquals(timeline.cleanup, staged.timeline.cleanup)
        assertEquals(takes.last().id, staged.takes.single { it.kind == TakeKind.ROOM_TONE }.pendingRoomSampleFor)
        ui.onNodeWithText("Apply cleanup").performClick()
        ui.waitUntil(10_000) {
            runBlocking { model.repository.getProject(book.id)!!.timeline.cleanup.noiseReduction > 0 }
        }
        val result = runBlocking { model.repository.getProject(book.id)!! }
        val sample = result.takes.single { it.kind == TakeKind.ROOM_TONE }
        assertEquals(ROOM_TONE_SECONDS * SAMPLE_RATE.toLong(), sample.frameCount)
        assertNull(result.takes.first { it.id == takes.first().id }.roomToneTakeId)
        assertEquals(sample.id, result.takes.first { it.id == takes.last().id }.roomToneTakeId)
        assertNull(sample.pendingRoomSampleFor)
        assertEquals(timeline.spans, result.timeline.spans)
        assertEquals(timeline.listeningFrame, result.timeline.listeningFrame)

        cleanup.performClick()
        ui.onNodeWithText("Advanced settings").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Remove room sample").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Cancel").performClick()
        val cancelled = runBlocking { model.repository.getProject(book.id)!! }
        assertEquals(result, cancelled)
        val reverted = runBlocking { model.repository.undo(book.id) }
        assertNull(reverted.takes.first { it.id == takes.last().id }.roomToneTakeId)
        assertEquals(timeline.cleanup, reverted.timeline.cleanup)

        cleanup.performClick()
        ui.onNodeWithText("Record room noise").performClick()
        ui.waitUntil(30_000) { runCatching { recorded.assertExists() }.isSuccess }
        ui.onNodeWithText("Cancel").performClick()
        ui.waitUntil(10_000) { runBlocking { model.repository.getProject(book.id)!!.takes == reverted.takes } }
        assertTrue(runBlocking { model.repository.getProject(book.id)!!.undo.isEmpty() })
    }
}

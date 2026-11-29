package dev.narratr.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class StudioWorkflowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun libraryLongPressConfirmsDeletionAndCancelKeepsTheProject() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val title = "Delete test ${UUID.randomUUID()}"
        val book = runBlocking { model.repository.createProject(title) }
        try {
            compose.setContent { NarratrApp(model) }
            val delete = compose.onNodeWithContentDescription("Delete $title")
            compose.waitUntil(10_000) { runCatching { delete.fetchSemanticsNode() }.isSuccess }
            compose.onNodeWithText(title).performTouchInput { longClick() }
            compose.onNodeWithText("Cancel").performClick()
            delete.performClick()
            compose.onNodeWithText("Delete").performClick()
            compose.waitUntil(10_000) { runBlocking { model.repository.getProject(book.id) == null } }
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
        }
    }

    @Test fun createRecordReviewAdjustVolumeAndExport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as Application
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val model = StudioModel(app)
        val mp3 = File(app.cacheDir, "walkthrough-${UUID.randomUUID()}.mp3")
        val picker = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    check(contract is ActivityResultContracts.CreateDocument)
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(Uri.fromFile(mp3)))
                }
            }
        }
        val prompt = model.promptForRoomTone.value
        model.setPromptForRoomTone(true)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { NarratrApp(model) }
            }
            compose.onNodeWithText("New audiobook").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("Walkthrough")
            compose.onNodeWithText("Create").performClick()
            val record = compose.onNodeWithText("Record")
            compose.waitUntil(15_000) { runCatching { record.fetchSemanticsNode() }.isSuccess }
            record.performClick()
            compose.onNodeWithText("Record background sample").performClick()
            val start = compose.onNodeWithText("Start narration")
            compose.waitUntil(30_000) { runCatching { start.fetchSemanticsNode() }.isSuccess }
            runBlocking {
                withTimeout(30_000) {
                    val finish = launch(Dispatchers.Default) {
                        RecordingService.state.first { it.mode == CaptureMode.Append && it.capturedFrames >= SAMPLE_RATE && it.isActive }
                        RecordingService.command(app, CaptureCommand.Finish)
                    }
                    start.performClick()
                    finish.join()
                    RecordingService.state.first { it.mode == CaptureMode.Append && !it.isActive }
                }
            }
            val bookId = requireNotNull(model.projectId.value)
            val saved = runBlocking { requireNotNull(model.repository.getProject(bookId)) }
            val sample = saved.takes.single { it.kind == TakeKind.ROOM_TONE }
            val narration = saved.takes.single { it.kind == TakeKind.RECORDING }
            assertEquals(RecordingService.BACKGROUND_SAMPLE_FRAMES, sample.frameCount)
            assertEquals(sample.id, narration.roomToneTakeId)
            assertTrue(narration.frameCount > 0)
            assertEquals(narration.frameCount, saved.durationFrames)

            val review = compose.onNodeWithText("Review take")
            compose.waitUntil(10_000) { runCatching { review.fetchSemanticsNode() }.isSuccess }
            review.performClick()
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToNode(hasContentDescription("Enable Noise reduction"))
            val cleanup = compose.onNodeWithContentDescription("Enable Noise reduction")
            cleanup.performClick()
            compose.waitUntil(10_000) {
                runBlocking { model.repository.getProject(bookId)?.timeline?.effects?.any { it.kind == dev.narratr.data.EffectKind.NOISE && !it.enabled } == true }
            }
            cleanup.performClick()
            compose.waitUntil(10_000) {
                runBlocking { model.repository.getProject(bookId)?.timeline?.spans?.all { it.processing?.automatic == true } == true }
            }
            list.performScrollToNode(hasText("Add effect"))
            compose.onNodeWithText("Add effect").performClick()
            compose.onNodeWithText("Loudness").performClick()
            compose.onNodeWithText("Add").performClick()
            compose.waitUntil(10_000) {
                runBlocking { model.repository.getProject(bookId)?.timeline?.spans?.singleOrNull()?.gainDb == 3.0 }
            }
            compose.onNodeWithText("Export").performClick()
            compose.onNodeWithText("Whole book").performClick()
            compose.waitUntil(30_000) { model.lastExports.value[bookId] != null }
            compose.onNodeWithText("Last export").assertExists()
            assertEquals(listOf(Uri.fromFile(mp3)), model.lastExports.value[bookId])
            assertTrue(mp3.length() > 256)
        } finally {
            if (RecordingService.state.value.isActive) {
                RecordingService.command(app, CaptureCommand.Finish)
                compose.waitUntil(15_000) { !RecordingService.state.value.isActive }
            }
            model.setPromptForRoomTone(prompt)
            model.projectId.value?.let { runBlocking { model.repository.deleteProject(it) } }
            mp3.delete()
        }
    }

    @Test fun jumpFromASectionClearsTheOldPassageAndShowsTheWaveform() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val second = SAMPLE_RATE.toLong()
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("section-test.pcm", 60 * second)), finished = true)
        val book = ProjectSnapshot("section-test", "Chapters", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, 60 * second)),
            sections = (0 until 30).map { Section("s$it", "Chapter $it", it * second) } +
                Section("target", "Target chapter", 48 * second),
        ))
        compose.setContent { Editor(book, CaptureState(), model, {}, {}, { _, _ -> }) }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Selection"))
        compose.onNodeWithText("Selection").performClick()
        compose.onNode(hasText("Set range") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Play selection").assertExists()
        list.performScrollToNode(hasContentDescription("Sections"))
        compose.onNodeWithContentDescription("Sections").performClick()
        compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText("Target chapter"))
        compose.onNodeWithText("Target chapter").performClick()
        compose.onNodeWithText("0:48.0").assertIsDisplayed()
        compose.onNodeWithText("Play selection").assertDoesNotExist()
    }

    @Test fun cleanupPreviewUsesTheChosenSectionEvenWhenThePlayheadIsInAnother() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val second = SAMPLE_RATE.toLong()
        val length = 70 * second
        val take = SourceTake("take", TakeKind.RECORDING, listOf(PcmChunk("preview.pcm", length)), finished = true)
        val book = ProjectSnapshot("scope-test", "Test book", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, length)),
            sections = listOf(Section("one", "Opening", 0), Section("two", "Chapter two", 30 * second)),
            listeningFrame = 5 * second,
        ))
        var backupOpens = 0
        compose.setContent { Editor(book, CaptureState(), model, {}, { backupOpens++ }, { _, _ -> }) }
        compose.onNodeWithContentDescription("Undo").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Redo").assertIsNotEnabled()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Normalization"))
        compose.onNodeWithText("Section").performClick()
        compose.onNodeWithText("Chapter two").performClick()
        compose.onNodeWithText("Add effect").performClick()
        compose.onNodeWithText("Loudness").performClick()
        compose.onNode(hasText("Chapter two") and hasAnyAncestor(isDialog())).assertExists()
        compose.onNodeWithText("+3.0 dB").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Add effect").performClick()
        compose.onNodeWithText("Noise reduction").performClick()
        compose.onNodeWithText("Automatic").assertExists()
        compose.onNodeWithText("Preview").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Room tone before recording").assertIsDisplayed()
        compose.onNodeWithText("Drive backups").performClick()
        compose.runOnIdle { assertEquals(1, backupOpens) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Section").assertExists()
        compose.onNodeWithText("Export").performClick()
        compose.onNodeWithText("One MP3 per section").assertExists()
    }
}

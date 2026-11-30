package dev.narratr.ui

import android.Manifest
import android.app.Application
import android.os.ParcelFileDescriptor
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.view.descendants
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.printToString
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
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
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.RecordingService
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class RetakeRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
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

    @Test fun deletingAllSelectedAudioLeavesInlineTakesAndCanBeReversedAfterReopening() {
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
            val ruler = compose.onNodeWithContentDescription("Timeline ruler")
            compose.waitUntil(30_000) { runCatching { ruler.fetchSemanticsNode() }.isSuccess }
            list.performScrollToNode(hasContentDescription("Timeline ruler"))
            ruler.performTouchInput {
                down(Offset(0f, centerY))
                moveTo(Offset(width.toFloat(), centerY))
                up()
            }
            compose.onNodeWithContentDescription("Play selection").assertIsEnabled()
            assertTrue(snapshot().timeline.selectionMarkers.isEmpty())
            assertEquals(book.undo.size, snapshot().undo.size)
            list.performScrollToIndex(0)
            compose.onAllNodes(hasContentDescription("Cut selected audio")).assertCountEquals(1)
            compose.onNodeWithContentDescription("Cut selected audio").assertIsDisplayed().assertIsEnabled().performClick()
            compose.waitUntil(15_000) { snapshot().durationFrames == 0L }
            val takes = compose.onNodeWithText("Takes (2)")
            val restore = compose.onNodeWithContentDescription("Use Original")
            takes.performScrollTo()
            restore.assertDoesNotExist()
            compose.onNodeWithContentDescription("Audiobooks").performClick()
            val project = compose.onNodeWithText(book.title)
            compose.waitUntil(15_000) { runCatching { project.assertIsDisplayed() }.isSuccess }
            project.performClick()
            compose.waitUntil(15_000) { runCatching { takes.fetchSemanticsNode() }.isSuccess }
            restore.assertDoesNotExist()
            takes.performScrollTo().performClick()
            compose.onNodeWithContentDescription("Play No audio").assertDoesNotExist()
            compose.onNodeWithContentDescription("Play Original").assertIsEnabled()
            useVersion("Original")
            compose.waitUntil(15_000) { snapshot().durationFrames == frames }
            assertEquals(ORIGINAL_TAKE_VERSION, snapshot().takeRegions().single().activeId)
            assertEquals(listOf(take.id), snapshot().timeline.spans.map { it.takeId }.distinct())
            useVersion("No audio")
            compose.waitUntil(15_000) { snapshot().durationFrames == 0L }
            compose.onNodeWithContentDescription("Delete No audio").performScrollTo().performClick()
            compose.onNodeWithText("Delete and restore original").assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { snapshot().takeRegions().isEmpty() }
            assertEquals(frames, snapshot().durationFrames)
            compose.onNodeWithText("Takes (1)").performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("Play Original").performScrollTo().assertIsEnabled()
            compose.onNodeWithContentDescription("Record another take").assertIsEnabled()
            compose.onNodeWithContentDescription("Delete No audio").assertDoesNotExist()
            assertEquals(listOf(take), snapshot().takes)
            assertTrue(snapshot().timeline.selectionMarkers.isEmpty())
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
            audio.delete()
        }
    }

    @Test fun interruptedTakeCanBeAuditionedAndSwappedWithOriginalWithoutLosingEither() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val overlayPermission = "${app.packageName} SYSTEM_ALERT_WINDOW"
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
        val originalMode = Regex("SYSTEM_ALERT_WINDOW: (\\w+)").find(shell("appops get $overlayPermission"))
            ?.groupValues?.get(1) ?: "default"
        val model = StudioModel(app)
        val prompt = model.promptForRoomTone.value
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
            val activity = compose.activity
            compose.setContent {
                CompositionLocalProvider(LocalActivity provides activity) { NarratrApp(model) }
            }
            fun snapshot() = runBlocking { requireNotNull(model.repository.getProject(book.id)) }
            fun activeVersion() = snapshot().takeRegions().singleOrNull()?.activeId
            fun transportBounds(vararg labels: String) = labels.map { label ->
                compose.onNodeWithContentDescription(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.also { bounds ->
                    val target = with(compose.density) { 48.dp.roundToPx().toFloat() }
                    assertEquals("$label width", target, bounds.width, 1f)
                    assertEquals("$label height", target, bounds.height, 1f)
                }
            }
            val preview = compose.onNodeWithContentDescription("Play Take 2")
            val another = compose.onNodeWithContentDescription("Record another take")
            val leadIn = compose.onNodeWithContentDescription("Play lead-in")
            val takes = compose.onNodeWithText("Takes (2)")
            val wave = compose.onNodeWithContentDescription("Waveform,", substring = true)
            try {
                compose.waitUntil(30_000) { runCatching { wave.fetchSemanticsNode() }.isSuccess }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError(compose.onRoot().printToString(), timeout)
            }
            preview.assertDoesNotExist()
            leadIn.assertDoesNotExist()
            another.assertDoesNotExist()
            val (_, _, initialOverlay) = transportBounds("Play", "Record at end", "Floating recording controls")
            val waveBefore = wave.fetchSemanticsNode().boundsInRoot
            assertEquals(waveBefore.right, initialOverlay.right, 1f)
            val takesBefore = compose.onNodeWithText("Takes (1)").fetchSemanticsNode().boundsInRoot
            wave.performTouchInput {
                down(Offset(width * .375f, height - 4.dp.toPx()))
                up()
            }
            compose.onNodeWithText("0:01.5").assertExists()
            compose.onNodeWithContentDescription("Browse take passages").assertDoesNotExist()
            compose.onNodeWithContentDescription("Record at end").assertIsEnabled()
            assertEquals(waveBefore, wave.fetchSemanticsNode().boundsInRoot)
            assertEquals(takesBefore, takes.fetchSemanticsNode().boundsInRoot)
            preview.assertDoesNotExist()
            another.assertDoesNotExist()
            takes.performScrollTo().performClick()
            val overlay = compose.onNodeWithContentDescription("Floating recording controls")
            compose.onAllNodes(hasContentDescription("floating recording controls", substring = true, ignoreCase = true))
                .assertCountEquals(1)
            transportBounds("Play lead-in", "Record another take")
            compose.onNodeWithText("New take").assertDoesNotExist()
            val leadInPlayback = runBlocking {
                withTimeout(15_000) {
                    val started = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        requireNotNull(model.listening.first { it?.takePreview is TakePreview.LeadIn })
                    }
                    leadIn.performScrollTo().performClick()
                    started.await()
                }
            }
            assertEquals(0L, leadInPlayback.frame)
            preview.assertIsEnabled()
            compose.onNodeWithText("0:01.5").assertExists()
            compose.onNodeWithText("Interrupted").assertExists()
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
            val crossfade = compose.onNodeWithContentDescription("Crossfade for Take 2")
            crossfade.performScrollTo()
            val (crossfadeBounds, deleteBounds) = transportBounds("Crossfade for Take 2", "Delete Take 2")
            assertEquals(crossfadeBounds.top, deleteBounds.top, 1f)
            crossfade.performClick()
            compose.onNodeWithContentDescription("Play first join").assertIsDisplayed()
            compose.onNodeWithContentDescription("Play last join").assertIsDisplayed()
            compose.onNodeWithContentDescription("Crossfade milliseconds")
                .performSemanticsAction(SemanticsActions.SetProgress) { it(30f) }
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(15_000) {
                snapshot().takeRegions().single().versions.last().joins.first().fadeFrames == 30L * SAMPLE_RATE / 1000
            }
            compose.onNodeWithContentDescription("Delete Take 2").performScrollTo().performClick()
            compose.onNodeWithText("Delete and restore original").assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { snapshot().takeRegions().isEmpty() }
            assertEquals(frames, snapshot().durationFrames)
            val editorList = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
            editorList.performScrollToIndex(0)
            compose.onNodeWithContentDescription("Undo").performClick()
            compose.waitUntil(15_000) { activeVersion() == retake.id }
            val switchBack = compose.onNodeWithContentDescription("Use Original")
            compose.waitUntil(15_000) { runCatching { switchBack.assertIsEnabled() }.isSuccess }
            useVersion("Original")
            compose.waitUntil(15_000) { activeVersion() == ORIGINAL_TAKE_VERSION }
            assertEquals(frames, snapshot().durationFrames)
            assertEquals(listOf(original.id), snapshot().timeline.spans.map { it.takeId }.distinct())
            val region = snapshot().takeRegions().single()
            assertEquals(setOf(ORIGINAL_TAKE_VERSION, retake.id), region.versions.map { it.id }.toSet())

            automation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            shell("appops set $overlayPermission allow")
            model.setPromptForRoomTone(false)
            val list = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
            fun select(from: Float, to: Float) {
                list.performScrollToNode(hasContentDescription("Timeline ruler"))
                compose.onNodeWithContentDescription("Timeline ruler").performTouchInput {
                    down(Offset(width * from, centerY))
                    moveTo(Offset(width * to, centerY))
                    up()
                }
                list.performScrollToIndex(0)
            }
            select(.375f, .60f)
            val selectedButtons = transportBounds(
                "Play selection", "Record take for selection", "Cut selected audio", "Floating recording controls",
            )
            val (selectedPlay, selectedRecord, selectedCut, selectedOverlay) = selectedButtons
            assertEquals(selectedPlay.top, selectedRecord.top, 1f)
            assertEquals(selectedRecord.top, selectedCut.top, 1f)
            assertEquals(with(compose.density) { 3.dp.roundToPx().toFloat() }, selectedCut.left - selectedRecord.right, 1f)
            assertEquals(initialOverlay.right, selectedOverlay.right, 1f)
            assertTrue(selectedOverlay.left - selectedCut.right > with(compose.density) { 3.dp.toPx() })

            select(.25f, .50f)
            compose.onNodeWithContentDescription("Record take for selection").assertIsEnabled()
            compose.onNodeWithText("Record take").assertDoesNotExist()
            transportBounds("Play selection", "Record take for selection", "Floating recording controls")
            wave.performTouchInput { down(Offset(width * .8f, centerY)); up() }
            wave.performTouchInput { down(Offset(width * .375f, centerY)); up() }
            overlay.assertIsOff()
            overlay.performClick().assertIsOn()
            assertTrue(!RecordingService.state.value.isActive)
            another.performScrollTo().assertIsDisplayed().performClick()
            runBlocking {
                val live = withTimeoutOrNull(25_000) {
                    RecordingService.state.first {
                        it.projectId == book.id && it.mode == CaptureMode.Retake &&
                            (it.phase == CapturePhase.Recording || it.phase == CapturePhase.Failed)
                    }
                } ?: error("Retake did not start. Current state: ${RecordingService.state.value}")
                assertEquals(live.message, CapturePhase.Recording, live.phase)
                assertEquals(region.id, snapshot().pendingRetakes[live.takeId])

                // Switch away explicitly if the test activity stays foregrounded by the runner.
                if (withTimeoutOrNull(3_000) { RecordingService.visibleEditor.first { it != book.id }; true } != true) {
                    shell("input keyevent KEYCODE_HOME")
                }
                val floating = withTimeoutOrNull(20_000) {
                    var shown = false
                    while (!shown) {
                        instrumentation.runOnMainSync {
                            shown = WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>().any { view ->
                                (view.layoutParams as? WindowManager.LayoutParams)?.title == "Narratr recording controls" &&
                                    view.descendants.any { it.isShown && it.contentDescription == "Finish retake" }
                            }
                        }
                        if (!shown) delay(100)
                    }
                    true
                }
                assertTrue("Floating retake controls were missing. Visible project: ${RecordingService.visibleEditor.value}. Notice: ${model.notice.value}",
                    floating == true)
            }
        } finally {
            val live = RecordingService.state.value
            if (live.projectId == book.id && live.isActive) {
                RecordingService.command(app, CaptureCommand.Cancel, live.takeId)
                runBlocking { withTimeout(20_000) { RecordingService.state.first { !it.isActive } } }
            }
            model.setPromptForRoomTone(prompt)
            shell("appops set $overlayPermission $originalMode")
            runBlocking { model.repository.deleteProject(book.id) }
            clearRetakeRanges(app, book.id)
            audio.delete()
            replacementAudio.delete()
        }
    }
}

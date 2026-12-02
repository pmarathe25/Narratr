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
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import dev.narratr.data.keepVersion
import dev.narratr.data.prepareTake
import dev.narratr.data.previewTake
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
import org.junit.Assert.assertFalse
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

    @Test fun crossingSelectionOffersExplicitChoicesAndWarnsBeforeSwitchingLegacyTakes() {
        val model = StudioModel(app)
        fun source(id: String, kind: TakeKind, frames: Long): SourceTake {
            val audio = File(app.filesDir, "crossing-${UUID.randomUUID()}.pcm")
            audio.writeBytes(ByteArray(frames.toInt() * 2))
            return SourceTake(id, kind, listOf(PcmChunk(audio.name, frames)), finished = true)
        }
        val rate = SAMPLE_RATE.toLong()
        val voice = source("voice", TakeKind.RECORDING, 4 * rate)
        val first = source("one", TakeKind.RETAKE, rate)
        val second = source("two", TakeKind.RETAKE, rate)
        val timeline = TimelineState(spans = listOf(TimelineSpan(voice.id, 0, 4 * rate)),
            sections = listOf(Section("intro", "Introduction", 0)))
        val legacy = ProjectSnapshot("test", "Crossing takes", listOf(voice, first, second), timeline)
            .prepareTake(first.id, rate, 2 * rate).keepVersion(first.id, first.id, 0.0, 0, true)
            .prepareTake(second.id, 3 * rate / 2, 5 * rate / 2).keepVersion(second.id, second.id, 0.0, 0, true)
        val book = runBlocking { model.repository.restoreProject(legacy) }
        fun snapshot() = runBlocking { requireNotNull(model.repository.getProject(book.id)) }
        try {
            model.open(book.id)
            compose.setContent { NarratrTheme { NarratrApp(model) } }
            val ruler = compose.onNodeWithContentDescription("Timeline ruler")
            compose.waitUntil(30_000) { runCatching { ruler.fetchSemanticsNode() }.isSuccess }
            val list = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
            list.performScrollToNode(hasContentDescription("Timeline ruler"))
            ruler.performTouchInput {
                down(Offset(width * .375f, centerY))
                moveTo(Offset(width * .75f, centerY))
                up()
            }
            list.performScrollToIndex(0)
            compose.onNodeWithContentDescription("Record take for selection").performClick()
            val chooser = compose.onNodeWithText("Choose a passage")
            chooser.assertIsDisplayed()
            compose.onNodeWithText("Then tap Record again.").assertIsDisplayed()
            compose.onNodeWithText("New passage").assertIsDisplayed()
            assertTrue(snapshot().pendingRetakes.isEmpty())
            compose.onNodeWithText("Adjust selection").performClick()

            compose.onNodeWithContentDescription("Floating recording controls").performClick()
            chooser.assertIsDisplayed()
            compose.onNodeWithText("Then tap the overlay button again.").assertIsDisplayed()
            val existingPassages = compose.onAllNodesWithText("Existing passage")
            existingPassages.assertCountEquals(2)
            existingPassages[0].performClick()
            chooser.assertDoesNotExist()
            assertFalse(RecordingService.state.value.isActive)

            compose.onNodeWithText("Takes (2)").performScrollTo().performClick()
            useVersion("Take 2")
            compose.onNodeWithText("Switch take?").assertIsDisplayed()
            compose.onNodeWithText("You may hear different audio where the takes overlap.").assertIsDisplayed()
            assertEquals(ORIGINAL_TAKE_VERSION, snapshot().takeRegions().first { it.id == first.id }.activeId)
            compose.onNodeWithText("Switch take").performClick()
            compose.waitUntil(15_000) { snapshot().takeRegions().first { it.id == first.id }.activeId == first.id }
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
            listOf(voice, first, second).forEach { File(app.filesDir, it.chunks.single().relativePath).delete() }
        }
    }

    @Test fun cuttingAllSelectedAudioCreatesNoTakeAndCanBeUndoneAfterReopening() {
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
            assertTrue(snapshot().takeGroups.isEmpty())
            compose.onNodeWithContentDescription("Audiobooks").performClick()
            val project = compose.onNodeWithText(book.title)
            compose.waitUntil(15_000) { runCatching { project.assertIsDisplayed() }.isSuccess }
            project.performClick()
            val undo = compose.onNodeWithContentDescription("Undo")
            compose.waitUntil(20_000) { runCatching { undo.assertIsEnabled() }.isSuccess }
            undo.performClick()
            compose.waitUntil(15_000) { snapshot().durationFrames == frames }
            val takes = compose.onNodeWithText("Takes (1)")
            compose.waitUntil(15_000) { runCatching { takes.fetchSemanticsNode() }.isSuccess }
            takes.performScrollTo().performClick()
            compose.onNodeWithContentDescription("Play Take 1").assertIsEnabled()
            compose.onNodeWithContentDescription("Crossfade for Take 1").assertIsEnabled()
            compose.onNodeWithContentDescription("Delete Take 1").performClick()
            compose.onNodeWithText("Keep Take 1").assertIsDisplayed()
            compose.onNodeWithText("OK").performClick()
            assertEquals(frames, snapshot().durationFrames)
            compose.onNodeWithContentDescription("Audiobooks").performClick()
            compose.waitUntil(15_000) { runCatching { project.assertIsDisplayed() }.isSuccess }
            project.performClick()
            compose.waitUntil(20_000) { runCatching { takes.fetchSemanticsNode() }.isSuccess }
            takes.performScrollTo()
            compose.onNodeWithContentDescription("Play Take 1").assertIsEnabled()
            assertEquals(listOf(take), snapshot().takes)
            assertTrue(snapshot().timeline.selectionMarkers.isEmpty())
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
            audio.delete()
        }
    }

    @Test fun primaryRecordCanAddATakeAtAnEmptyWholeBookPassage() {
        val model = StudioModel(app)
        val prompt = model.promptForRoomTone.value
        val frames = SAMPLE_RATE.toLong()
        val audio = File(app.filesDir, "empty-passage-${UUID.randomUUID()}.pcm")
        audio.writeBytes(ByteArray((frames * 2).toInt()))
        val original = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(audio.name, frames)), finished = true)
        val blank = SourceTake("blank", TakeKind.RETAKE, finished = true)
        val timeline = TimelineState(spans = listOf(TimelineSpan(original.id, 0, frames)),
            sections = listOf(Section("opening", "Opening", 0)))
        val empty = ProjectSnapshot("test", "Empty whole-book take", listOf(original, blank), timeline)
            .prepareTake(blank.id, 0, frames).keepVersion(blank.id, blank.id, 0.0, 0, true)
            .previewTake(blank.id, blank.id).book
        val book = runBlocking { model.repository.restoreProject(empty) }
        try {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            model.setPromptForRoomTone(false)
            model.open(book.id)
            compose.setContent { NarratrApp(model) }
            val wave = compose.onNodeWithContentDescription("Waveform")
            compose.waitUntil(30_000) { runCatching { wave.fetchSemanticsNode() }.isSuccess }
            wave.performTouchInput { down(Offset(2.dp.toPx(), height - 8.dp.toPx())); up() }
            compose.onNodeWithContentDescription("Record take for selection").assertIsEnabled().performClick()
            val live = runBlocking { withTimeout(25_000) {
                RecordingService.state.first { it.projectId == book.id && it.phase == CapturePhase.Recording }
            } }
            assertEquals(CaptureMode.Retake, live.mode)
            assertEquals(blank.id, runBlocking { model.repository.getProject(book.id) }?.pendingRetakes?.get(live.takeId))
        } finally {
            val capture = RecordingService.state.value
            if (capture.projectId == book.id && capture.isActive) {
                RecordingService.command(app, CaptureCommand.Cancel, capture.takeId)
                runBlocking { withTimeout(20_000) { RecordingService.state.first { !it.isActive } } }
            }
            model.setPromptForRoomTone(prompt)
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
            leadIn.assertDoesNotExist()
            another.assertDoesNotExist()
            compose.onNodeWithText("New take").assertDoesNotExist()
            val leadInPlayback = runBlocking {
                withTimeout(15_000) {
                    val started = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        requireNotNull(model.listening.first { it?.takePreview is TakePreview.Version })
                    }
                    preview.performScrollTo().performClick()
                    started.await()
                }
            }
            assertEquals(0L, leadInPlayback.frame)
            compose.runOnIdle { model.stopPlayback() }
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
            compose.onNodeWithText("Delete", substring = false).assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { snapshot().takeRegions().singleOrNull()?.versions?.size == 1 }
            assertEquals(frames, snapshot().durationFrames)
            val editorList = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
            editorList.performScrollToIndex(0)
            compose.onNodeWithContentDescription("Undo").performClick()
            compose.waitUntil(15_000) { activeVersion() == retake.id }
            wave.performTouchInput { down(Offset(width * .30f, centerY)); up() }
            val switchBack = compose.onNodeWithContentDescription("Use Take 1")
            compose.waitUntil(15_000) { runCatching { switchBack.assertIsEnabled() }.isSuccess }
            useVersion("Take 1")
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
            overlay.performClick()
            fun overlayControl(label: String): android.view.View? {
                var control: android.view.View? = null
                instrumentation.runOnMainSync {
                    control = WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>()
                        .firstOrNull { (it.layoutParams as? WindowManager.LayoutParams)?.title == "Narratr recording controls" }
                        ?.descendants?.firstOrNull { it.isShown && it.contentDescription == label }
                }
                return control
            }
            runBlocking {
                val action = "Record take for selection"
                if (withTimeoutOrNull(4_000) {
                        while (overlayControl(action) == null) delay(100)
                        true
                    } != true
                ) shell("input keyevent KEYCODE_HOME")
                val record = withTimeoutOrNull(25_000) {
                    var control = overlayControl(action)
                    while (control == null) {
                        delay(100)
                        control = overlayControl(action)
                    }
                    control
                } ?: error("Selection overlay did not open. Prepared audiobook: ${RecordingService.readyOverlay.value}")
                assertFalse(RecordingService.state.value.isActive)
                instrumentation.runOnMainSync { record.performClick() }
                val live = withTimeoutOrNull(25_000) {
                    RecordingService.state.first {
                        it.projectId == book.id && it.mode == CaptureMode.Retake &&
                            (it.phase == CapturePhase.Recording || it.phase == CapturePhase.Failed)
                    }
                } ?: error("Retake did not start. Current state: ${RecordingService.state.value}")
                assertEquals(live.message, CapturePhase.Recording, live.phase)
                assertTrue(live.takeId in snapshot().pendingRetakes)
                withTimeout(20_000) {
                    while (overlayControl("Finish retake") == null) delay(100)
                }
                // Finish without bringing the studio to the foreground, as the notification can do.
                RecordingService.controlFromOverlay(CaptureCommand.Finish, requireNotNull(live.takeId))
                val finished = withTimeout(25_000) { RecordingService.state.first { it.projectId == book.id && !it.isActive } }
                assertEquals(live.takeId, finished.takeId)
                assertEquals(live.overlayRetakeRange, finished.overlayRetakeRange)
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

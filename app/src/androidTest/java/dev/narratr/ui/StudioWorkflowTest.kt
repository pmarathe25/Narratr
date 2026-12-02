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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.AudioEffect
import dev.narratr.data.changeEffect
import dev.narratr.data.EffectKind
import dev.narratr.data.EffectScope
import dev.narratr.data.SourceRange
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

    @Test fun replacingAnEffectPreviewPlaysTheNewExcerptAndLeavesEditsUnchanged() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val frames = 4L * SAMPLE_RATE
        val audio = File.createTempFile("effect-preview-", ".pcm", app.filesDir)
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(audio.name, frames)), finished = true)
        val book = ProjectSnapshot("preview", "Preview", listOf(take),
            TimelineState(spans = listOf(TimelineSpan(take.id, 0, frames)), effects = emptyList()))
        val gain = AudioEffect(EffectKind.GAIN, EffectScope(), 2.0)
        val start = SAMPLE_RATE.toLong()
        try {
            audio.writeBytes(ByteArray((frames * 2).toInt()))
            compose.runOnUiThread {
                model.previewEffect(book, gain, Selection(0, start))
                assertTrue(model.listening.value?.preparing == true)
                model.stopPlayback()
                assertEquals(null, model.listening.value)
                model.previewEffect(book, gain.copy(enabled = false), Selection(start, frames))
            }
            val playing = runBlocking { withTimeout(20_000) {
                model.listening.first { it?.preview == true && !it.preparing }
            } }
            assertTrue(requireNotNull(playing).frame >= start)
            assertTrue(book.timeline.effects.orEmpty().isEmpty())
            assertTrue(book.undo.isEmpty())
        } finally {
            compose.runOnUiThread { model.stopPlayback() }
            audio.delete()
        }
    }

    @Test fun searchKeepsTheQueryWhenReturningFromAnAudiobook() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val series = "Night journey ${UUID.randomUUID()}"
        val books = runBlocking { (1..8).map { model.repository.createProject("$series · $it") } }
        val book = books.first()
        val title = book.title
        try {
            compose.setContent { NarratrApp(model) }
            val search = compose.onNodeWithContentDescription("Search audiobooks")
            compose.waitUntil(10_000) { runCatching { search.fetchSemanticsNode() }.isSuccess }
            search.performClick()
            val field = compose.onNode(hasSetTextAction())
            field.performTextInput("no such title ${book.id}")
            compose.onNodeWithText("No matching audiobooks").assertIsDisplayed()
            compose.onNodeWithContentDescription("Clear search").performClick()
            field.performTextReplacement("  NIGHT journey  ")
            field.performImeAction()
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(title))
            compose.onNodeWithText(title).performClick()
            val backToLibrary = compose.onNodeWithContentDescription("Audiobooks")
            compose.waitUntil(15_000) { runCatching { backToLibrary.fetchSemanticsNode() }.isSuccess }
            backToLibrary.performClick()
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithText(title).assertIsDisplayed() }.isSuccess }
            compose.onNodeWithText("  NIGHT journey  ").assertExists()
            compose.onNodeWithContentDescription("Close search").performClick()
            search.assertIsDisplayed()
        } finally {
            runBlocking { books.forEach { model.repository.deleteProject(it.id) } }
        }
    }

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
            val record = compose.onNodeWithContentDescription("Record at end")
            compose.waitUntil(15_000) { runCatching { record.fetchSemanticsNode() }.isSuccess }
            record.performClick()
            compose.onNodeWithText("Record background sample").performClick()
            val start = compose.onNode(hasText("Start narration") or hasText("Keep sample and record"))
            compose.waitUntil(30_000) { runCatching { start.assertIsEnabled() }.isSuccess }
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

            compose.waitUntil(15_000) { runCatching { compose.onNodeWithContentDescription("Play").fetchSemanticsNode() }.isSuccess }
            compose.onNodeWithText("Review take").assertDoesNotExist()
            val list = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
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

    @Test fun goToTimeAcceptsAnHourTimestampAndRejectsInputPastTheEnd() {
        val hour = 3600L * SAMPLE_RATE
        var confirmed: Long? = null
        compose.setContent {
            TimeDialog("Go to time", hour / 2, hour * 2, {}) { confirmed = it }
        }
        val field = compose.onNode(hasSetTextAction())
        field.performTextInput("2:00:01")
        compose.onNodeWithText("Go").assertIsNotEnabled()
        field.performImeAction()
        assertEquals(null, confirmed)
        field.performTextReplacement("1:23:45.5")
        field.performImeAction()
        compose.runOnIdle { assertEquals(5025L * SAMPLE_RATE + SAMPLE_RATE / 2, confirmed) }
    }

    @Test fun jumpingToSectionMovesThePlayheadWithoutScrollingTheView() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val second = SAMPLE_RATE.toLong()
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk("section-test.pcm", 60 * second)), finished = true)
        val book = ProjectSnapshot("section-test", "Chapters", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, 60 * second)),
            sections = (0 until 30).map { Section("s$it", "Chapter $it", it * second) } +
                Section("target", "Target chapter", 48 * second),
            effectSelections = listOf(EffectScope(passage = listOf(SourceRange(take.id, second / 2, second)))),
        ))
        compose.setContent { Editor(book, CaptureState(), model, {}, {}, { _, _ -> }) }
        val overlay = compose.onNode(hasContentDescription("Floating recording controls") and hasAnyAncestor(hasScrollToIndexAction()))
        val overlayBounds = overlay.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("Record at end").assertIsEnabled()
        compose.onNodeWithContentDescription("Cut selected audio").assertDoesNotExist()
        val list = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
        list.performScrollToNode(hasText("Selection"))
        compose.onNodeWithText("Selection").performClick()
        list.performScrollToIndex(0)
        compose.onNodeWithContentDescription("Play selection").assertIsEnabled()
        compose.onNodeWithContentDescription("Record take for selection").assertIsEnabled()
        compose.onNodeWithContentDescription("Cut selected audio").assertIsEnabled()
        assertEquals(overlayBounds, overlay.assertIsEnabled().fetchSemanticsNode().boundsInRoot)
        val heading = hasText("Chapter 0") and !hasClickAction()
        list.performScrollToNode(heading)
        compose.onNode(heading).assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithContentDescription("Play selection").assertIsEnabled()
        compose.onNodeWithContentDescription("Section list").assertDoesNotExist()
        list.performScrollToNode(hasText("Section"))
        compose.onNodeWithText("Section").performScrollTo().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        val inSections = hasAnyAncestor(hasContentDescription("Section list"))
        // On short screens the nested section list itself can be below the outer viewport.
        compose.onNodeWithContentDescription("Section list").performScrollTo().performScrollToNode(hasText("Target chapter"))
        val destination = compose.onNode(inSections and hasText("Target chapter")).performScrollTo().assertIsDisplayed()
        val rowBounds = destination.fetchSemanticsNode().boundsInRoot
        destination.performClick().assertIsSelected()
        assertEquals(rowBounds, destination.fetchSemanticsNode().boundsInRoot)
        list.performScrollToNode(hasText("0:48.0"))
        compose.onNodeWithText("0:48.0").assertIsDisplayed()
        list.performScrollToNode(hasContentDescription("Waveform, 0:00 to 0:12"))
        compose.onNodeWithContentDescription("Waveform, 0:00 to 0:12").assertIsDisplayed()
        list.performScrollToIndex(0)
        compose.onNodeWithContentDescription("Play selection").assertDoesNotExist()
        compose.onNodeWithContentDescription("Record at end").assertIsEnabled()
        compose.onNodeWithContentDescription("Cut selected audio").assertDoesNotExist()
        compose.onNodeWithContentDescription("Timeline ruler").performTouchInput {
            click(Offset(width / 16f, height - 6.dp.toPx()))
        }
        compose.onNodeWithText("0:00.5").assertIsDisplayed()
        compose.onNodeWithContentDescription("Play selection").assertIsEnabled()
        list.performScrollToNode(hasText("Selection"))
        compose.onNodeWithText("Selection").assertIsSelected()
    }

    @Test fun sectionTabUsesThePlayheadAndItsListSwitchesTheEffectPlaybackRange() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val second = SAMPLE_RATE.toLong()
        val length = 70 * second
        val take = SourceTake("take", TakeKind.RECORDING, listOf(PcmChunk("preview.pcm", length)), finished = true)
        val book = ProjectSnapshot("scope-test", "Test book", listOf(take), TimelineState(
            spans = listOf(TimelineSpan(take.id, 0, length)),
            sections = listOf(Section("one", "Opening", 0), Section("two", "Chapter two", 30 * second)),
            listeningFrame = 35 * second,
        ))
        compose.setContent { Editor(book, CaptureState(), model, {}, {}, { _, _ -> }) }
        compose.onNodeWithContentDescription("Undo").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Redo").assertIsNotEnabled()
        val list = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
        list.performScrollToNode(hasText("Normalization"))
        compose.onNodeWithText("Section").performScrollTo().performClick()
        compose.onNodeWithText("0:35.0").assertExists()
        val inSections = hasAnyAncestor(hasContentDescription("Section list"))
        compose.onNode(inSections and hasText("Chapter two")).assertIsSelected()
        compose.onNodeWithText("Normalization").performScrollTo().performClick()
        compose.onNodeWithText("Preview from 0:35.0").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(inSections and hasText("Opening")).performScrollTo().performClick()
        list.performScrollToNode(hasContentDescription("Section list"))
        compose.onNode(inSections and hasContentDescription("Rename Opening")).performClick()
        compose.onNodeWithText("Rename section").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Add section").assertDoesNotExist()
        compose.onNodeWithText("Add effect").performScrollTo().performClick()
        compose.onNodeWithText("Loudness").performClick()
        compose.onNode(hasText("Opening") and hasAnyAncestor(isDialog())).assertExists()
        compose.onNodeWithText("+3.0 dB").assertExists()
        compose.onNodeWithText("Preview from 0:00.0").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Add effect").performScrollTo().performClick()
        compose.onNodeWithText("Noise reduction").performClick()
        compose.onNode(hasText("Auto") and hasAnyAncestor(isDialog())).assertIsSelected()
        compose.onNodeWithText("Speech isolation").performScrollTo().performClick().assertIsSelected()
        val manual = compose.onNodeWithText("Manual")
        manual.performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithContentDescription("Noise reduction").performSemanticsAction(SemanticsActions.SetProgress) { it(.73f) }
        compose.onNodeWithText("73%").assertExists()
        compose.onNode(hasText("Auto") and hasAnyAncestor(isDialog())).performScrollTo().performClick().assertIsSelected()
        manual.performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("73%").assertExists()
        compose.onNodeWithText("Play with effect").assertExists()
        compose.onNodeWithText("Play without effect").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Export").performClick()
        compose.onNodeWithText("One MP3 per section").assertExists()
    }

    @Test fun markerSelectionsAndGlobalDriveSettingsSurviveNavigation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val second = SAMPLE_RATE.toLong()
        val audio = File(app.filesDir, "controls-${UUID.randomUUID()}.pcm")
        audio.writeBytes(ByteArray((40 * second).toInt()))
        val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(audio.name, 20 * second)), finished = true)
        val book = runBlocking { model.repository.createProject("Studio controls", take) }
        val list = compose.onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))
        fun show(label: String) = list.performScrollToNode(hasText(label))
        fun openGlobalDrive() {
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithText("Drive backups").performClick()
            compose.onNodeWithText("Choose Drive folder").assertIsEnabled()
            compose.onNodeWithText("Use Narratr Backups").assertDoesNotExist()
            compose.onNodeWithText("Back up now").assertDoesNotExist()
            compose.onNodeWithText("Open backup file").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithContentDescription("Back").performClick()
        }
        fun snapshot() = runBlocking { requireNotNull(model.repository.getProject(book.id)) }
        fun dragRange(from: Float, to: Float) {
            val before = snapshot()
            val ruler = hasContentDescription("Timeline ruler")
            list.performScrollToNode(ruler)
            compose.onNode(ruler).performTouchInput {
                down(Offset(width * from, centerY))
                moveTo(Offset(width * to, centerY))
                up()
            }
            compose.onNodeWithContentDescription("Play selection").assertIsEnabled()
            val current = snapshot()
            assertEquals(before.timeline.selectionMarkers, current.timeline.selectionMarkers)
            assertEquals(before.undo.size, current.undo.size)
        }
        fun bypassNormalization() {
            val toggle = hasContentDescription("Enable Normalization")
            list.performScrollToNode(toggle)
            compose.onNode(toggle).performScrollTo().performClick()
        }
        try {
            runBlocking { model.repository.setListeningPosition(book.id, 5 * second) }
            compose.setContent { NarratrApp(model) }
            openGlobalDrive()
            val project = compose.onNodeWithText(book.title)
            compose.waitUntil(15_000) { runCatching { project.assertIsDisplayed() }.isSuccess }
            project.performClick()
            val mark = compose.onNodeWithContentDescription("Mark new section")
            compose.waitUntil(15_000) { runCatching { mark.fetchSemanticsNode() }.isSuccess }
            mark.performClick()
            compose.waitUntil(10_000) { runBlocking { model.repository.getProject(book.id)?.timeline?.sections?.last()?.frame == 5 * second } }
            compose.waitUntil(10_000) { runCatching { mark.assertIsNotEnabled() }.isSuccess }
            val markerNumbers = runBlocking { model.repository.getProject(book.id)!!.timeline.sections.map { it.markerNumber } }
            assertEquals(listOf(1, 2), markerNumbers)
            compose.onNodeWithContentDescription("Undo").performClick()
            compose.waitUntil(10_000) { runCatching { mark.assertIsEnabled() }.isSuccess }
            compose.onNodeWithContentDescription("Redo").performClick()
            compose.waitUntil(10_000) { runCatching { mark.assertIsNotEnabled() }.isSuccess }

            show("Selection")
            compose.onNodeWithText("Selection").performScrollTo().performClick()
            compose.onNodeWithText("New selection").assertDoesNotExist()
            dragRange(.5f, .67f)
            list.performScrollToIndex(0)
            compose.onNodeWithContentDescription("Play selection").assertIsDisplayed().performClick()
            show("Add effect")
            compose.onNodeWithText("Add effect").performScrollTo().performClick()
            compose.onNodeWithText("Loudness").performClick()
            compose.onNodeWithText("Play with effect").performScrollTo().performClick()
            compose.onNodeWithText("Cancel").performClick()
            assertTrue(snapshot().timeline.effectSelections.isEmpty())
            compose.onNodeWithContentDescription("Selection list").assertDoesNotExist()
            bypassNormalization()
            compose.waitUntil(10_000) { runBlocking { model.repository.getProject(book.id)?.timeline?.effectSelections?.size == 1 } }
            val firstSelection = snapshot().timeline.effectSelections.single().passage.single()
            show("Section")
            compose.onNodeWithText("Section").performScrollTo().performClick()
            val inSections = hasAnyAncestor(hasContentDescription("Section list"))
            compose.onNode(inSections and hasText("Section 2")).assertIsSelected()
            compose.onNode(inSections and hasText("Introduction")).performClick()
            show("Selection")
            compose.onNodeWithText("Selection").performScrollTo().performClick()
            dragRange(.04f, .17f)
            bypassNormalization()
            compose.waitUntil(10_000) { runBlocking { model.repository.getProject(book.id)?.timeline?.effectSelections?.size == 2 } }
            val firstRange = "${clock(firstSelection.from, true)}–${clock(firstSelection.until, true)}"
            val first = compose.onNode(hasAnyAncestor(hasContentDescription("Selection list")) and hasText(firstRange))
            first.performScrollTo()
            val selectionBounds = first.fetchSemanticsNode().boundsInRoot
            first.performClick().assertIsSelected()
            assertEquals(selectionBounds, first.fetchSemanticsNode().boundsInRoot)
            openGlobalDrive()
            list.performScrollToIndex(0)
            compose.onNodeWithContentDescription("Play selection").assertIsEnabled()
            list.performScrollToIndex(1)
            first.assertIsSelected()
            compose.onNodeWithContentDescription("Delete saved selection $firstRange").performScrollTo().performClick()
            compose.onNodeWithText("Delete selection?").assertIsDisplayed()
            compose.onNodeWithText("Delete").performClick()
            compose.waitUntil(10_000) { runBlocking { model.repository.getProject(book.id)?.timeline?.effectSelections?.size == 1 } }
            val afterRemovingSelection = snapshot()
            assertEquals(book.durationFrames, afterRemovingSelection.durationFrames)
            assertEquals(book.takes, afterRemovingSelection.takes)
            first.assertDoesNotExist()
            compose.onNodeWithText("Section").performScrollTo().performClick()
            list.performScrollToIndex(1)
            compose.onNodeWithContentDescription("Delete Section 2").performScrollTo().performClick()
            compose.onNodeWithText("Delete section?").assertIsDisplayed()
            compose.onNodeWithText("Delete").performClick()
            compose.waitUntil(10_000) { runBlocking { model.repository.getProject(book.id)?.timeline?.sections?.size == 1 } }
            compose.onNodeWithText("Export").performClick()
            openGlobalDrive()
            compose.onNodeWithText("One MP3 per section").assertExists()
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
            audio.delete()
        }
    }

    @Test fun rackKeepsInheritedLabelsAndPassageBypassSurvivesEditing() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val length = 4L * SAMPLE_RATE
        val chapter = EffectScope(sectionId = "chapter")
        val passage = EffectScope(passage = listOf(SourceRange("voice", SAMPLE_RATE.toLong(), 2L * SAMPLE_RATE)))
        val rumble = AudioEffect(EffectKind.RUMBLE, EffectScope(), 80.0)
        val timeline = TimelineState(spans = listOf(TimelineSpan("voice", 0, length)),
            sections = listOf(Section("chapter", "First chapter", 0)), effects = listOf(rumble), normalizationLufs = null)
        val book = mutableStateOf(ProjectSnapshot("inheritance", "Inheritance", timeline = timeline))
        val scope = mutableStateOf(chapter)
        compose.setContent {
            NarratrTheme {
                EffectRack(book.value, scope.value, Selection(0, length), "First chapter", true, model, onOpenAtPlayhead = { 0L },
                    onChange = { effect, remove -> book.value = book.value.copy(timeline = book.value.timeline.changeEffect(effect, remove)) },
                    scopeControls = {})
            }
        }
        val toggle = compose.onNodeWithContentDescription("Enable Rumble filter")
        val adjust = compose.onNodeWithText("Rumble filter")
        compose.onNodeWithText("From book").assertExists()
        toggle.performClick().assertIsOff()
        compose.onNodeWithText("From book").assertDoesNotExist()
        compose.runOnIdle { scope.value = passage }
        compose.onNodeWithText("From section").assertExists()
        toggle.assertIsOff()
        adjust.performClick()
        compose.onNodeWithText("Save").performClick()
        toggle.assertIsOff()
        compose.onNodeWithText("From section").assertExists()
        compose.runOnIdle {
            book.value = book.value.copy(timeline = book.value.timeline.changeEffect(rumble.copy(scope = chapter, value = 110.0)))
        }
        toggle.assertIsOn().performClick().assertIsOff()
        compose.runOnIdle {
            book.value = book.value.copy(timeline = book.value.timeline.changeEffect(rumble.copy(scope = chapter, value = 100.0)))
        }
        toggle.assertIsOff()
        compose.onNodeWithText("From section").assertDoesNotExist()
        adjust.performClick()
        compose.onNodeWithText("Use section or book settings").performClick()
        toggle.assertIsOn()
        compose.onNodeWithText("From section").assertExists()
        toggle.performClick().assertIsOff()
        toggle.performClick().assertIsOn()
        compose.onNodeWithText("From section").assertExists()
        compose.runOnIdle { scope.value = chapter }
        adjust.performClick()
        compose.onNodeWithText("Use book settings").performClick()
        compose.onNodeWithText("From book").assertExists()
    }

    @Test fun graphicEqEditsOneBandAndRetainsItsSettingsWhenBypassed() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val book = runBlocking { model.repository.createProject("EQ test") }
        try {
            model.open(book.id)
            compose.setContent { NarratrApp(model) }
            val list = compose.onNode(hasScrollToIndexAction())
            compose.waitUntil(15_000) { runCatching { list.fetchSemanticsNode() }.isSuccess }
            list.performScrollToNode(hasText("Add effect"))
            compose.onNodeWithText("Add effect").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("Graphic EQ").performClick()
            compose.onNodeWithContentDescription("3 kHz").performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
            compose.onNodeWithText("Add").performClick()
            fun eq() = runBlocking { model.repository.getProject(book.id)?.timeline?.effects?.find { it.kind == EffectKind.EQUALIZER } }
            compose.waitUntil(10_000) { eq()?.eqBandsDb == listOf(0.0, 0.0, 0.0, 4.0, 0.0) }
            list.performScrollToNode(hasContentDescription("Enable Graphic EQ"))
            compose.onNodeWithContentDescription("Enable Graphic EQ").performClick()
            compose.waitUntil(10_000) { eq()?.enabled == false }
            assertEquals(4.0, eq()?.eqBandsDb?.get(3))
        } finally {
            runBlocking { model.repository.deleteProject(book.id) }
        }
    }
}

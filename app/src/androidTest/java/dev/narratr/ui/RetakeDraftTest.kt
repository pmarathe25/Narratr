package dev.narratr.ui

import android.Manifest
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.MainActivity
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectRepository
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.RetakePassage
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineEditor
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.RecordingService
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RetakeDraftTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    /** Read through Android's accessibility bridge so recording and drawing use the activity's normal main looper. */
    private fun enabledButton(label: String): AccessibilityNodeInfo? {
        val root = automation.rootInActiveWindow ?: return null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            for (index in 0 until node.childCount) node.getChild(index)?.let(pending::addLast)
            val text = node.text?.toString().orEmpty()
            val matches = text == label || text.startsWith("$label, ") || text.startsWith("$label\n") ||
                node.contentDescription?.toString() == label
            if (!matches) continue
            var button: AccessibilityNodeInfo? = node
            while (button != null) {
                if (button.isClickable) {
                    if (button.isVisibleToUser && button.isEnabled) return button
                    break
                }
                button = button.parent
            }
        }
        return null
    }

    private fun waitFor(description: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 40_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(120)
        }
        error("Timed out waiting for $description")
    }

    private fun tap(label: String) {
        waitFor(label) { enabledButton(label)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
    }

    private fun resumeDraft() {
        tap("Project actions")
        tap("Resume saved retake")
    }

    private fun fixtureTake(kind: TakeKind, frames: Long, passage: RetakePassage? = null): SourceTake {
        val file = File.createTempFile("retake-", ".pcm", context.filesDir)
        RandomAccessFile(file, "rw").use { it.setLength(frames * 2) }
        return SourceTake(UUID.randomUUID().toString(), kind, listOf(PcmChunk(file.name, frames)), finished = true, retakePassage = passage)
    }

    @Test
    fun retryAndBackKeepBothPassageDraftsUntilDiscardIsConfirmed() {
        automation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val frames = SAMPLE_RATE.toLong()
        val voice = fixtureTake(TakeKind.RECORDING, frames * 4)
        val timeline = TimelineState(
            spans = listOf(TimelineSpan(voice.id, 0, voice.frameCount)),
            sections = listOf(Section("intro", "Opening", 0)),
        )
        val passage = requireNotNull(TimelineEditor.retakePassage(timeline, frames, frames * 3))
        val firstDraft = fixtureTake(TakeKind.RETAKE, frames, passage)
        val repository = ProjectRepository.open(context)
        val title = "Retake " + UUID.randomUUID().toString().take(8)
        val book = runBlocking {
            repository.restoreProject(ProjectSnapshot("fixture", title, listOf(voice, firstDraft), timeline))
        }
        fun saved() = runBlocking { repository.getProject(book.id)!! }
        fun files(take: SourceTake) = take.chunks.map { File(context.filesDir, it.relativePath) }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { ViewModelProvider(it)[StudioModel::class.java].open(book.id) }
            resumeDraft()
            tap("Record another take")
            try {
                runBlocking {
                    withTimeout(40_000) { RecordingService.state.first {
                        it.projectId == book.id && it.phase == CapturePhase.Recording && it.capturedFrames > 0L
                    } }
                }
                tap("Finish retake")
                waitFor("the finished replacement") { enabledButton("Accept retake") != null }
            } finally {
                val current = RecordingService.state.value
                if (current.projectId == book.id && current.isActive) {
                    RecordingService.command(context, CaptureCommand.Finish)
                    runBlocking { withTimeout(40_000) { RecordingService.state.first { !it.isActive } } }
                }
            }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            val recorded = saved()
            val replacements = recorded.takes.filter { it.retakePassage == passage }
            assertEquals(2, replacements.size)
            val secondDraft = replacements.single { it.id != firstDraft.id }
            assertTrue((files(firstDraft) + files(secondDraft)).all { it.isFile })

            tap("Back to audiobooks")
            tap(book.title)
            resumeDraft()
            tap("Discard take")
            tap("Cancel")
            assertEquals(recorded.takes, saved().takes)
            assertTrue(files(secondDraft).all { it.isFile })

            tap("Discard take")
            tap("Discard")
            waitFor("the discarded take to be removed") { saved().takes.size == 2 && files(secondDraft).none { it.exists() } }
            assertTrue(saved().takes.any { it.id == firstDraft.id })
            assertTrue(files(firstDraft).all { it.isFile })
            assertEquals(timeline.spans, saved().timeline.spans)
        }
    }
}

package dev.narratr.recording

import android.content.Context
import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.inspector.WindowInspector
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.FutureTask

class RecordingOverlayTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("test-$name", mode)
    }

    @Test fun pausedSectionConfirmationAndDragAcrossReattachment() {
        val ops = "appops"
        val permission = "SYSTEM_ALERT_WINDOW"
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).bufferedReader().use { it.readText() }
        val oldMode = Regex("SYSTEM_ALERT_WINDOW: (\\w+)").find(shell("$ops get ${app.packageName} $permission"))
            ?.groupValues?.get(1) ?: "default"
        val preferences = context.getSharedPreferences("recording_overlay", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val commands = mutableListOf<CaptureCommand>()
        var overlay = RecordingOverlay(context) { commands.add(it) }
        val paused = CaptureState("book", "take", CaptureMode.Append, CapturePhase.Paused,
            capturedFrames = SAMPLE_RATE * 15L, startFrame = SAMPLE_RATE * 60L)
        val marked = paused.copy(sections = listOf(Section("cue", "Section 2", paused.positionFrames)))
        try {
            shell("$ops set ${app.packageName} $permission allow")
            onMain { overlay.update(paused) }
            instrumentation.waitForIdleSync()
            val strip = onMain { strip() }
            val density = app.resources.displayMetrics.density
            onMain {
                assertTrue(strip.height in 1..(56 * density).toInt())
                assertTrue(strip.width > strip.height * 3)
                gesture(strip, strip.control("New section"))
            }
            instrumentation.waitForIdleSync()
            onMain {
                assertEquals(listOf(CaptureCommand.NewSection), commands)
                assertTrue(strip.hasStatus("Paused, 0:15"))
                overlay.update(marked)
                assertTrue(strip.hasStatus("Section 2 added, 1:15"))
            }
            // The confirmation must expire even if the paused service publishes no more ticks.
            val timeout = context.getSystemService(AccessibilityManager::class.java)?.getRecommendedTimeoutMillis(
                2500, AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_ICONS,
            ) ?: 2500
            val deadline = SystemClock.uptimeMillis() + timeout + 5000
            while (onMain { strip.hasStatus("Section 2 added") } && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(100)
            }
            val position = onMain {
                assertTrue(strip.hasStatus("Paused, 0:15"))
                val before = strip.layoutParams as WindowManager.LayoutParams
                val oldY = before.y
                gesture(strip, strip.control("Finish session"), dy = 60 * density)
                assertTrue(before.y > oldY)
                assertEquals(listOf(CaptureCommand.NewSection), commands)
                before.x to before.y
            }
            onMain {
                overlay.close()
                overlay = RecordingOverlay(context) { commands.add(it) }
                overlay.update(marked)
            }
            instrumentation.waitForIdleSync()
            onMain {
                val reopened = strip()
                val placed = reopened.layoutParams as WindowManager.LayoutParams
                assertEquals(position, placed.x to placed.y)
                assertTrue(reopened.hasStatus("Paused, 0:15"))
                overlay.update(marked.copy(phase = CapturePhase.Recording))
                assertTrue(reopened.control("Pause").isShown)
                overlay.update(marked.copy(phase = CapturePhase.Saving))
                assertFalse(reopened.control("Finish session").isShown)

                val sample = CaptureState("book", "sample", CaptureMode.RoomTone(), CapturePhase.Recording, SAMPLE_RATE.toLong())
                overlay.update(sample)
                assertTrue(reopened.hasStatus("Room sound, 0:01 / 0:03"))
                assertFalse(reopened.control("Finish sample").isShown)
                assertFalse(reopened.control("Pause").isShown)
                reopened.control("Discard sample").performClick()
                assertEquals(CaptureCommand.Cancel, commands.last())

                overlay.update(sample.copy(mode = CaptureMode.Retake))
                assertTrue(reopened.control("Finish retake").isShown)
                assertTrue(reopened.control("Discard retake").isShown)
                assertFalse(reopened.control("New section").isShown)
                reopened.control("Discard retake").performClick()
                assertEquals(CaptureCommand.Cancel, commands.last())
            }
        } finally {
            onMain { overlay.close() }
            preferences.edit().clear().commit()
            shell("$ops set ${app.packageName} $permission $oldMode")
        }
    }

    private fun strip() = WindowInspector.getGlobalWindowViews().single {
        (it.layoutParams as? WindowManager.LayoutParams)?.title == "Narratr recording controls"
    } as ViewGroup

    private fun ViewGroup.control(label: String) = descendants.single { it.contentDescription == label }

    private fun ViewGroup.hasStatus(prefix: String) = descendants.any {
        it.contentDescription?.startsWith(prefix) == true
    }

    private fun gesture(strip: ViewGroup, button: View, dy: Float = 0f) {
        val start = SystemClock.uptimeMillis()
        val x = button.x + button.width / 2f
        val y = button.y + button.height / 2f
        fun send(action: Int, offset: Float) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y + offset, 0)
            try {
                strip.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        if (dy != 0f) send(MotionEvent.ACTION_MOVE, dy)
        send(MotionEvent.ACTION_UP, dy)
    }

    private fun <T> onMain(action: () -> T): T {
        val task = FutureTask(action)
        instrumentation.runOnMainSync(task)
        return task.get()
    }
}

package dev.narratr.recording

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.MainActivity
import dev.narratr.R
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.ui.StudioModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RecordingControlsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun takeElapsedAndFloatingControlsFollowRecordingContext() {
        val context = ui.activity
        val capture = CaptureState(
            mode = CaptureMode.Append, phase = CapturePhase.Recording,
            startFrame = 720L * SAMPLE_RATE, capturedFrames = 3L * SAMPLE_RATE,
        )
        assertEquals(context.getString(R.string.capture_elapsed, "0:03"), capture.elapsedLabel(context))
        for (phase in CapturePhase.entries) {
            val visible = phase in listOf(CapturePhase.Recording, CapturePhase.Paused, CapturePhase.Saving)
            assertEquals(phase.name, visible, capture.copy(phase = phase).showsFloatingControls(false, true))
        }
        assertFalse(capture.showsFloatingControls(true, true))
        assertFalse(capture.showsFloatingControls(false, false))
        assertFalse(capture.copy(mode = CaptureMode.Retake()).showsFloatingControls(false, true))
        assertFalse(capture.copy(mode = CaptureMode.RoomTone("take")).showsFloatingControls(false, true))
    }

    @Test
    fun aStaleForegroundStartCannotStopANewerQueuedTake() {
        val context = ui.activity.applicationContext
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.RECORD_AUDIO,
        )
        val model = ui.runOnUiThread { ViewModelProvider(ui.activity)[StudioModel::class.java] }
        val book = runBlocking { model.repository.createProject("Queued recording request") }
        ui.runOnUiThread {
            // Both requests have reached Android before either onStartCommand can run on this thread.
            context.startForegroundService(RecordingService.startIntent(context, "expired-take"))
            RecordingService.start(context, book.id)
        }
        try {
            runBlocking {
                withTimeout(30_000) {
                    RecordingService.state.first { it.projectId == book.id &&
                        it.phase == CapturePhase.Recording && it.capturedFrames > 0 }
                }
            }
        } finally {
            RecordingService.command(context, CaptureCommand.Finish)
        }
        val finished = runBlocking {
            withTimeout(30_000) { RecordingService.state.first { it.projectId == book.id && !it.isActive } }
        }
        assertEquals(CapturePhase.Finished, finished.phase)
        assertEquals(1, runBlocking { model.repository.getProject(book.id)!! }.takes.size)
    }

    @Test
    fun recordingSurvivesLeavingTheAppAndRespondsToNotificationControls() {
        val context = ui.activity.applicationContext
        val device = InstrumentationRegistry.getInstrumentation().uiAutomation
        device.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            device.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val model = ui.runOnUiThread { ViewModelProvider(ui.activity)[StudioModel::class.java] }
        val book = runBlocking { model.repository.createProject("Notification control test") }
        ui.activityRule.scenario.onActivity { model.open(book.id) }
        fun awaitControl(label: String) {
            val controls = ui.onAllNodesWithText(label)
            try {
                ui.waitUntil(45_000) { controls.fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
            } catch (failure: ComposeTimeoutException) {
                throw AssertionError("Missing '$label' for requested book ${book.id}. Selected ${model.projectId.value}, " +
                    "activity ${ui.activityRule.scenario.state}, capture ${RecordingService.state.value}.", failure)
            }
        }
        val record = context.getString(R.string.capture_start_recording)
        awaitControl(record)
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        fun notificationWith(label: Int): Notification {
            val expires = SystemClock.elapsedRealtime() + 20_000
            do {
                manager.activeNotifications.map { it.notification }.firstOrNull { notice ->
                    notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == book.title &&
                        notice.actions?.any { it.title == context.getString(label) } == true
                }?.let { return it }
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < expires)
            error("Timed out waiting for recording notification action " + context.getString(label))
        }
        fun awaitState(predicate: (CaptureState) -> Boolean): CaptureState = runBlocking {
            withTimeout(30_000) { RecordingService.state.first { it.projectId == book.id && predicate(it) } }
        }
        ui.onNodeWithText(record).performClick()
        try {
            awaitState { it.phase == CapturePhase.Recording && it.capturedFrames > 0 }
            ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            val notice = notificationWith(R.string.capture_pause)
            assertEquals(Notification.VISIBILITY_PRIVATE, notice.visibility)
            val redacted = requireNotNull(notice.publicVersion)
            assertEquals(context.getString(R.string.capture_notification_recording),
                redacted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertTrue(redacted.actions.isNullOrEmpty())
            notice.actions.single { it.title == context.getString(R.string.capture_pause) }.actionIntent.send()
            val paused = awaitState { it.phase == CapturePhase.Paused }
            val pausedNotice = notificationWith(R.string.capture_resume)
            assertEquals(paused.statusAndTime(context), pausedNotice.extras.getCharSequence(Notification.EXTRA_TEXT))
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            awaitControl(paused.elapsedLabel(context))
            ui.onNodeWithText(context.getString(R.string.capture_resume)).performClick()
            awaitState { it.phase == CapturePhase.Recording && it.capturedFrames > paused.capturedFrames }
            notificationWith(R.string.capture_pause).actions.single {
                it.title == context.getString(R.string.capture_finish)
            }.actionIntent.send()
            val finished = awaitState { it.phase == CapturePhase.Finished }
            val saved = runBlocking { model.repository.getProject(book.id) }
            assertNotNull(saved)
            assertEquals(finished.capturedFrames, saved!!.durationFrames)
        } finally {
            if (RecordingService.state.value.projectId == book.id && RecordingService.state.value.isActive) {
                RecordingService.command(context, CaptureCommand.Finish)
                awaitState { !it.isActive }
            }
        }
    }
}

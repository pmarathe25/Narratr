package dev.narratr.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.audio.RoomToneQuality
import dev.narratr.data.ProjectSummary
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RecordingSetupTest {
    @get:Rule val compose = createComposeRule()

    @Test fun unsteadyRoomToneCanBeKeptOrRetaken() {
        var action = ""
        compose.setContent {
            BackgroundSampleDialog(CaptureMode.Append, sampling = null, ready = true, busy = false,
                checking = false, quality = RoomToneQuality.UNSTEADY, error = null,
                onSample = { action = "retake" }, onStart = { action = "keep" }, onDismiss = {})
        }
        compose.onNodeWithText("Check background sample").assertExists()
        compose.onNodeWithText("Retake background sample").performClick()
        compose.runOnIdle { assertEquals("retake", action) }
        compose.onNodeWithText("Keep sample and record").performClick()
        compose.runOnIdle { assertEquals("keep", action) }
    }

    @Test fun libraryOpensAPausedRecordingAndSurfacesAnInterruptedTake() {
        val books = listOf(ProjectSummary("other", "Other book", 1000, 1), ProjectSummary("paused", "Read aloud", 1000, 1))
        val capture = mutableStateOf(CaptureState("paused", "take", CaptureMode.Append, CapturePhase.Paused, 12L * SAMPLE_RATE))
        var openedId: String? = null
        compose.setContent {
            Library(books, capture.value, exportingId = "other", onDelete = {}, onSettings = {},
                onOpen = { openedId = it }, onCreate = {})
        }
        compose.onNodeWithText("Narration paused", substring = true).assertExists()
        compose.onNodeWithText("Return to recording").performClick()
        compose.runOnIdle {
            assertEquals("paused", openedId)
            capture.value = capture.value.copy(phase = CapturePhase.Interrupted)
        }
        compose.onNodeWithText("Recording interrupted").assertExists()
        compose.onNodeWithText("Exporting MP3").assertExists()
        compose.onNodeWithContentDescription("Delete Read aloud").assertIsEnabled()
        compose.onNodeWithContentDescription("Delete Other book").assertDoesNotExist()
    }

    @Test fun microphoneDenialProvidesAppSettingsAndCancelAllowsRetry() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        var settings: Intent? = null
        val denied = object : ContextWrapper(app) {
            override fun checkSelfPermission(permission: String) =
                if (permission == Manifest.permission.RECORD_AUDIO) PackageManager.PERMISSION_DENIED else super.checkSelfPermission(permission)
            override fun startActivity(intent: Intent) { settings = intent }
        }
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides denied, LocalActivity provides null, LocalActivityResultRegistryOwner provides registry) {
                val launcher = rememberCaptureLauncher("permission-check", model)
                Button(enabled = launcher.pending == null, onClick = { launcher.launch(CaptureMode.Append, null, "take", false) }) {
                    Text("Begin")
                }
            }
        }
        compose.onNodeWithText("Begin").performClick()
        compose.onNodeWithText("Open Settings").performClick()
        compose.runOnIdle {
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings?.action)
            assertEquals("package:${app.packageName}", settings?.dataString)
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Begin").assertIsEnabled()
    }

    @Test fun permittedOverlayOpensSamplingAndAnExternalDiscardAllowsRetryOrSkip() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as Application
        val automation = instrumentation.uiAutomation
        automation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) automation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command),
        ).bufferedReader().use { it.readText() }
        val permission = "${app.packageName} SYSTEM_ALERT_WINDOW"
        val originalMode = Regex("SYSTEM_ALERT_WINDOW: (\\w+)").find(shell("appops get $permission"))
            ?.groupValues?.get(1) ?: "default"
        val model = StudioModel(app)
        val book = runBlocking { model.repository.createProject("Overlay sample") }
        val previousPrompt = model.promptForRoomTone.value
        try {
            shell("appops set $permission allow")
            model.setPromptForRoomTone(true)
            model.open(book.id)
            compose.setContent { NarratrApp(model) }
            val overlay = compose.onNodeWithContentDescription("Floating recording controls")
            compose.waitUntil(15_000) { runCatching { overlay.fetchSemanticsNode() }.isSuccess }
            val sample = compose.onNodeWithText("Record background sample")
            overlay.assertIsOff().performClick().assertIsOn()
            sample.assertDoesNotExist()
            assertTrue(!RecordingService.state.value.isActive)
            compose.onNodeWithContentDescription("Record at end").performClick()
            runBlocking {
                withTimeout(20_000) {
                    val pause = launch(Dispatchers.Default) {
                        val live = RecordingService.state.first {
                            it.projectId == book.id && it.mode == CaptureMode.RoomTone() && it.phase == CapturePhase.Recording
                        }
                        RecordingService.command(app, CaptureCommand.PauseResume, live.takeId)
                    }
                    sample.performClick()
                    pause.join()
                }
            }
            val resume = compose.onNodeWithText("Resume sample")
            compose.waitUntil(10_000) { runCatching { resume.fetchSemanticsNode() }.isSuccess }
            resume.assertIsEnabled()
            compose.onNodeWithText("Discard sample").assertIsEnabled()
            RecordingService.command(app, CaptureCommand.Cancel)
            compose.waitUntil(15_000) { runCatching { sample.assertIsEnabled() }.isSuccess }
            compose.onNodeWithText("Skip and record").assertIsEnabled()
            compose.onNodeWithText("Cancel").performClick()
            overlay.assertIsOn().performClick().assertIsOff()
            assertTrue(runBlocking { requireNotNull(model.repository.getProject(book.id)).takes.isEmpty() })
        } finally {
            val live = RecordingService.state.value
            if (live.projectId == book.id && live.isActive) {
                RecordingService.command(app, CaptureCommand.Cancel, live.takeId)
                compose.waitUntil(15_000) { !RecordingService.state.value.isActive }
            }
            model.setPromptForRoomTone(previousPrompt)
            runBlocking { model.repository.deleteProject(book.id) }
            shell("appops set $permission $originalMode")
        }
    }
}

package dev.narratr.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService

@Composable
internal fun BackgroundSampleDialog(
    mode: CaptureMode,
    sampling: CaptureState?,
    ready: Boolean,
    busy: Boolean,
    error: String?,
    onSample: () -> Unit,
    onStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val take = if (mode == CaptureMode.Retake) "replacement" else "narration"
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (ready) "Background sample ready" else "Sample your surroundings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    sampling != null -> {
                        val remaining = (RecordingService.BACKGROUND_SAMPLE_FRAMES - sampling.capturedFrames).coerceAtLeast(0)
                        val seconds = (remaining + SAMPLE_RATE - 1) / SAMPLE_RATE
                        Text(when (sampling.phase) {
                            CapturePhase.Starting -> "Opening microphone…"
                            CapturePhase.Saving -> "Saving background sample…"
                            CapturePhase.Paused -> "Background sample paused."
                            else -> "Stay quiet for $seconds more ${if (seconds == 1L) "second" else "seconds"}."
                        })
                        LinearProgressIndicator(progress = {
                            (sampling.capturedFrames.toFloat() / RecordingService.BACKGROUND_SAMPLE_FRAMES).coerceIn(0f, 1f)
                        })
                    }
                    ready -> Text("This sample will guide noise reduction for your $take.")
                    else -> {
                        Text("Record three seconds without speaking, then start your $take. The sample stays outside the audiobook.")
                        error?.let { Text(it, color = RecordingRed) }
                        Button(enabled = !busy, onClick = onSample) { Text("Record background sample") }
                    }
                }
            }
        },
        confirmButton = {
            if (sampling?.phase == CapturePhase.Paused) {
                TextButton(onClick = { RecordingService.command(context, CaptureCommand.PauseResume, sampling.takeId) }) { Text("Resume sample") }
            } else if (sampling == null) {
                TextButton(enabled = !busy, onClick = onStart) { Text(if (ready) "Start $take" else "Skip and record") }
            }
        },
        dismissButton = {
            if (sampling != null) {
                TextButton(enabled = sampling.phase != CapturePhase.Saving,
                    onClick = { RecordingService.command(context, CaptureCommand.Cancel, sampling.takeId) }) { Text("Discard sample") }
            } else {
                TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
internal fun OverlayDialog(recording: Boolean, onRecord: () -> Unit, onDismiss: () -> Unit, report: (String) -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val originalTakeId = rememberSaveable { RecordingService.state.value.takeId.orEmpty() }
    val showExistingTake = rememberSaveable { recording }
    var allowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = Settings.canDrawOverlays(context) }
    if (allowed) {
        LifecycleResumeEffect(Unit) {
            onDismiss()
            val capture = RecordingService.state.value
            if (showExistingTake) {
                if (capture.isActive && capture.takeId == originalTakeId && activity?.moveTaskToBack(true) != true) {
                    report("Switch to your reader to show the recording overlay.")
                }
            } else if (!capture.isActive) {
                onRecord()
            }
            onPauseOrDispose { }
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Recording overlay") },
        text = { Text("Allow Narratr to display over other apps so you can pause, mark sections, and finish while reading.") },
        confirmButton = {
            TextButton(onClick = {
                try {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                } catch (_: ActivityNotFoundException) {
                    report("Open Android Settings and allow Narratr to display over other apps.")
                }
            }) { Text("Enable overlay") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

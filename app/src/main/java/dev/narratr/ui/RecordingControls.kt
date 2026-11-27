package dev.narratr.ui

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.narratr.R
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.RetakePassage
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.TakeKind
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import dev.narratr.recording.elapsedLabel
import dev.narratr.recording.finishLabel
import dev.narratr.recording.pauseLabel
import dev.narratr.recording.statusLabel
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal val CaptureRequestSaver = Saver<CaptureMode?, String>(
    save = { mode ->
        when (mode) {
            CaptureMode.Append -> "append"
            is CaptureMode.Retake -> mode.passage?.let {
                "retake:" + Json.encodeToString(RetakePassage.serializer(), it)
            } ?: "retake"
            is CaptureMode.RoomTone ->
                (if (mode.deferAssignment) "draftTone:" else "tone:") + mode.recordingTakeId
            null -> null
        }
    },
    restore = { token ->
        when {
            token == "append" -> CaptureMode.Append
            token == "retake" -> CaptureMode.Retake()
            token.startsWith("retake:") -> try {
                CaptureMode.Retake(Json.decodeFromString(RetakePassage.serializer(), token.substringAfter(':')))
            } catch (_: SerializationException) {
                null
            }
            token.startsWith("tone:") -> CaptureMode.RoomTone(token.substringAfter(':'))
            token.startsWith("draftTone:") -> CaptureMode.RoomTone(token.substringAfter(':'), deferAssignment = true)
            else -> null
        }
    },
)

internal class CaptureLauncher(
    val start: (CaptureMode) -> Unit,
    val permissionDialog: @Composable () -> Unit,
)

@Composable
internal fun rememberCaptureLauncher(projectId: String, model: StudioModel): CaptureLauncher {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var pending by rememberSaveable(projectId, stateSaver = CaptureRequestSaver) { mutableStateOf(null) }
    var denied by rememberSaveable(projectId) { mutableStateOf(false) }
    fun launch(mode: CaptureMode) {
        model.stopPlayback()
        RecordingService.start(context, projectId, mode)
    }
    fun hasMicrophone() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    fun complete(granted: Boolean) {
        val mode = pending ?: return
        if (granted) {
            pending = null
            denied = false
            launch(mode)
        } else {
            denied = true
        }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), ::complete)
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (hasMicrophone()) complete(true) else pending = null
    }
    val start = { mode: CaptureMode ->
        if (hasMicrophone()) launch(mode)
        else {
            pending = mode
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    return CaptureLauncher(start) {
        if (denied) {
            val canAskAgain = activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == true
            fun cancel() {
                denied = false
                pending = null
            }
            AlertDialog(
                onDismissRequest = ::cancel,
                title = { Text(stringResource(R.string.capture_mic_title)) },
                text = {
                    Text(stringResource(if (canAskAgain) R.string.capture_mic_message else R.string.capture_mic_settings_message),
                        Modifier.verticalScroll(rememberScrollState()))
                },
                confirmButton = {
                    TextButton(onClick = {
                        denied = false
                        if (canAskAgain) microphone.launch(Manifest.permission.RECORD_AUDIO)
                        else try {
                            settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                        } catch (_: ActivityNotFoundException) {
                            pending = null
                            model.report(context.getString(R.string.capture_settings_unavailable))
                        }
                    }) { Text(stringResource(if (canAskAgain) R.string.capture_mic_retry else R.string.capture_open_settings)) }
                },
                dismissButton = { TextButton(onClick = ::cancel) { Text(stringResource(R.string.capture_cancel)) } },
            )
        }
    }
}

@Composable
internal fun RecordingTools(
    book: ProjectSnapshot,
    capture: CaptureState,
    model: StudioModel,
    enabled: Boolean,
    playing: Boolean,
    onPlay: () -> Unit,
    onStart: (CaptureMode) -> Unit,
) {
    if (capture.isActive) {
        if (capture.projectId == book.id) {
            CaptureControls(capture)
        } else {
            Column {
                Text(stringResource(R.string.capture_other_project), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { capture.projectId?.let(model::openExisting) }) {
                    Text(stringResource(R.string.capture_return_recording))
                }
            }
        }
        return
    }
    if (book.durationFrames == 0L) {
        Button(onClick = { onStart(CaptureMode.Append) }, enabled = enabled) {
            Icon(painterResource(R.drawable.studio_mic), null, Modifier.size(18.dp))
            Text(stringResource(R.string.capture_start_recording), Modifier.padding(start = 6.dp))
        }
        return
    }
    val padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onPlay, enabled = enabled, modifier = Modifier.weight(1f), contentPadding = padding) {
            Icon(painterResource(if (playing) R.drawable.studio_pause else R.drawable.studio_play),
                null, Modifier.size(18.dp))
            Text(stringResource(if (playing) R.string.capture_pause else R.string.capture_play), Modifier.padding(start = 6.dp))
        }
        OutlinedButton(onClick = { onStart(CaptureMode.Append) }, enabled = enabled, modifier = Modifier.weight(1f),
            contentPadding = padding) {
            Icon(painterResource(R.drawable.studio_mic), null, Modifier.size(18.dp))
            Text(stringResource(R.string.capture_record), Modifier.padding(start = 6.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecordingDetails(book: ProjectSnapshot, capture: CaptureState, model: StudioModel, onReviewRecovered: (Long) -> Unit) {
    if (capture.isActive) {
        if (capture.projectId == book.id && capture.mode == CaptureMode.Append) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val position = if (capture.phase == CapturePhase.Starting) book.durationFrames else capture.positionFrames
                Text(
                    stringResource(R.string.capture_book_position, clock(position)),
                    Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                RecordingPdfAction(model)
            }
        }
        return
    }
    val recovered = remember(book.takes, book.timeline.spans) {
        book.takes.lastOrNull { it.kind == TakeKind.RECORDING && it.finished }
            ?.takeIf { it.interrupted && it.frameCount > 0 }?.let { take ->
                var end = 0L
                var last: Long? = null
                for (span in book.timeline.spans) {
                    end += span.frameCount
                    if (span.takeId == take.id) last = end
                }
                last?.let { take.id to it }
            }
    }
    val issue = capture.takeIf {
        it.projectId == book.id && it.mode == CaptureMode.Append &&
            (it.phase == CapturePhase.Interrupted || it.phase == CapturePhase.Failed)
    }
    if (issue == null && recovered == null) return
    val recoveryEnd = recovered?.takeIf { issue == null || issue.takeId == it.first }?.second
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val message = when {
            recoveryEnd != null -> stringResource(R.string.capture_recovered_at, clock(recoveryEnd, true))
            issue != null && issue.capturedFrames > 0 -> stringResource(R.string.capture_stopped_at, clock(issue.positionFrames, true))
            else -> stringResource(R.string.capture_status_stopped)
        }
        Text(
            listOfNotNull(message, issue?.message).joinToString(" "),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
        )
        if (recoveryEnd != null) {
            TextButton(onClick = { onReviewRecovered((recoveryEnd - 5L * SAMPLE_RATE).coerceAtLeast(0)) }) {
                Text(stringResource(R.string.capture_review_recovered))
            }
        }
    }
}

@Composable
private fun RecordingPdfAction(model: StudioModel) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    val prefs = remember(context) { context.getSharedPreferences("recording_permissions", Context.MODE_PRIVATE) }
    var offerControls by rememberSaveable { mutableStateOf(false) }
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) try {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(view, context.getString(R.string.capture_pdf_chooser)))
        } catch (_: ActivityNotFoundException) {
            model.report(context.getString(R.string.capture_pdf_unavailable))
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pdf.launch("application/pdf") }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { pdf.launch("application/pdf") }
    OutlinedButton(onClick = {
        val notificationsOn = manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(RecordingService.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        if (notificationsOn || Settings.canDrawOverlays(context)) pdf.launch("application/pdf")
        else offerControls = true
    }) { Text(stringResource(R.string.capture_open_pdf)) }
    if (offerControls) {
        val canRequest = Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!prefs.getBoolean("asked_for_notifications", false) ||
                activity?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true)
        AlertDialog(
            onDismissRequest = { offerControls = false },
            title = { Text(stringResource(R.string.capture_external_title)) },
            text = { Text(stringResource(R.string.capture_external_message), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = {
                    offerControls = false
                    if (Build.VERSION.SDK_INT >= 33 && canRequest) {
                        prefs.edit().putBoolean("asked_for_notifications", true).apply()
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else try {
                        val intent = if (!manager.areNotificationsEnabled()) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, RecordingService.CHANNEL_ID)
                        settings.launch(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                    } catch (_: ActivityNotFoundException) {
                        pdf.launch("application/pdf")
                    }
                }) { Text(stringResource(if (canRequest) R.string.capture_enable_notifications else R.string.capture_notification_settings)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    offerControls = false
                    pdf.launch("application/pdf")
                }) { Text(stringResource(R.string.capture_open_pdf)) }
            },
        )
    }
}

@Composable
internal fun FloatingControlsMenuItem(model: StudioModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    DropdownMenuItem(text = { Text(stringResource(R.string.capture_floating_controls)) }, onClick = {
        onDismiss()
        try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
        } catch (_: ActivityNotFoundException) {
            model.report(context.getString(R.string.capture_settings_unavailable))
        }
    })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptureControls(capture: CaptureState) {
    val context = LocalContext.current
    val recordable = capture.phase == CapturePhase.Recording || capture.phase == CapturePhase.Paused
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(capture.statusLabel), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            Text(capture.elapsedLabel(context), color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelLarge)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = recordable, onClick = { RecordingService.command(context, CaptureCommand.PauseResume) }) {
                Text(stringResource(capture.pauseLabel))
            }
            Button(enabled = recordable, onClick = { RecordingService.command(context, CaptureCommand.Finish) }) {
                Text(stringResource(capture.mode.finishLabel))
            }
            if (capture.mode == CaptureMode.Append) {
                TextButton(enabled = recordable, onClick = { RecordingService.command(context, CaptureCommand.NewSection) }) {
                    Text(stringResource(R.string.capture_new_section))
                }
            }
            if (capture.mode is CaptureMode.RoomTone) {
                TextButton(enabled = recordable, onClick = { RecordingService.command(context, CaptureCommand.Cancel) }) {
                    Text(stringResource(R.string.capture_discard_sample))
                }
            }
        }
    }
}

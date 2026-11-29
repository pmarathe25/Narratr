package dev.narratr.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.R
import dev.narratr.backup.DriveBackupDialog
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.TakeKind
import dev.narratr.export.ExportDestination
import dev.narratr.export.wholeBookMp3Name
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService

internal val CaptureRequestSaver = Saver<CaptureMode?, String>(
    save = { mode ->
        when (mode) {
            CaptureMode.Append -> "append"
            CaptureMode.Retake -> "retake"
            is CaptureMode.RoomTone -> "tone:${mode.recordingTakeId.orEmpty()}"
            null -> null
        }
    },
    restore = { token ->
        when (token) {
            "append" -> CaptureMode.Append
            "retake" -> CaptureMode.Retake
            else -> CaptureMode.RoomTone(token.substringAfter(':').ifEmpty { null })
        }
    },
)

@Composable
internal fun NarratrApp(model: StudioModel) {
    val selected by model.projectId.collectAsStateWithLifecycle()
    val notice by model.notice.collectAsStateWithLifecycle()
    val capture by RecordingService.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var driveOpen by rememberSaveable(selected) { mutableStateOf(false) }
    var settingsOpen by rememberSaveable(selected) { mutableStateOf(false) }
    var newProject by rememberSaveable(selected) { mutableStateOf(false) }
    var exportProjectId by rememberSaveable { mutableStateOf<String?>(null) }
    fun finishExport(destination: ExportDestination?) {
        val projectId = exportProjectId ?: return
        exportProjectId = null
        model.finishExportSelection(projectId, destination)
    }
    val wholeFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mpeg")) { uri ->
        finishExport(uri?.let { ExportDestination.WholeBook(it, createdByPicker = true) })
    }
    val sectionFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        finishExport(uri?.let { ExportDestination.Sections(it) })
    }
    fun chooseExport(book: ProjectSnapshot, sections: Boolean) {
        if (exportProjectId != null || model.exporting.value != null) return
        exportProjectId = book.id
        model.prepareExport(book)
        try {
            if (sections) sectionFolder.launch(null) else wholeFile.launch(wholeBookMp3Name(book.title))
        } catch (error: ActivityNotFoundException) {
            finishExport(null)
            model.report("The file picker could not open on this device.")
        }
    }

    LaunchedEffect(notice) {
        val message = notice ?: return@LaunchedEffect
        snackbar.showSnackbar(message)
        if (model.notice.value == message) model.report(null)
    }

    val audioFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importAudio(uri)
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = Background,
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val id = selected
            if (settingsOpen) {
                RecordingSettings(model, onDrive = { driveOpen = true }) { settingsOpen = false }
            } else if (id == null) {
                val books by model.library.collectAsStateWithLifecycle(initialValue = null)
                val exporting by model.exporting.collectAsStateWithLifecycle()
                val importing by model.importing.collectAsStateWithLifecycle()
                Library(
                    books,
                    capture,
                    exporting?.projectId,
                    onDelete = model::deleteProject,
                    onSettings = { settingsOpen = true },
                    onOpen = model::open,
                    onCreate = { newProject = true },
                    onImport = { audioFile.launch(arrayOf("audio/*")) }, importing = importing,
                )
            } else {
                key(id) {
                    val selectedFlow = remember(id) { model.repository.observeProject(id) }
                    val book by selectedFlow.collectAsStateWithLifecycle(initialValue = null)
                    val current = book
                    BackHandler { model.open(null) }
                    if (current == null) {
                        Text("Opening project…", Modifier.padding(24.dp), color = Muted)
                    } else {
                        Editor(current, capture, model, { model.open(null) }, { driveOpen = true }, ::chooseExport)
                    }
                }
            }
        }
    }

    if (newProject) {
        TextEntryDialog(
            title = "New audiobook",
            label = "Project title",
            confirmLabel = "Create",
            onDismiss = { newProject = false },
        ) { title ->
            newProject = false
            model.create(title)
        }
    }
    if (driveOpen) {
        DriveBackupDialog(
            projectId = selected,
            onDismiss = { driveOpen = false },
            onRestored = { id ->
                driveOpen = false
                model.open(id)
            },
        )
    }
}

@Composable
internal fun RecordingSettings(model: StudioModel, onDrive: () -> Unit, onDismiss: () -> Unit) {
    val enabled by model.promptForRoomTone.collectAsStateWithLifecycle()
    BackHandler(onBack = onDismiss)
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize().background(Background)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", style = MaterialTheme.typography.titleLarge)
        }
        HorizontalDivider(color = FineLine)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text("Recording", Modifier.padding(bottom = 8.dp), color = Muted, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(16.dp))
                .toggleable(value = enabled, role = Role.Switch, onValueChange = model::setPromptForRoomTone)
                .padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Room tone before recording", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text("Three seconds of quiet helps identify background noise.", color = Muted,
                        style = MaterialTheme.typography.bodyMedium)
                }
                Switch(checked = enabled, onCheckedChange = null)
            }
            Text("Backups", Modifier.padding(top = 24.dp, bottom = 8.dp), color = Muted,
                style = MaterialTheme.typography.labelLarge)
            Surface(onClick = onDrive, shape = RoundedCornerShape(16.dp), color = Panel) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Glyph(R.drawable.ic_drive, tint = Accent)
                    Text("Drive backups", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Muted)
                }
            }
        }
    }
}

internal data class CaptureLauncher(val launch: (CaptureMode, String?, String) -> Unit, val pending: CaptureMode?)

@Composable
internal fun rememberCaptureLauncher(
    projectId: String,
    model: StudioModel,
): CaptureLauncher {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var pending by rememberSaveable(stateSaver = CaptureRequestSaver) { mutableStateOf(null) }
    var toneId by rememberSaveable { mutableStateOf<String?>(null) }
    var takeId by rememberSaveable { mutableStateOf(java.util.UUID.randomUUID().toString()) }
    var microphoneDenied by rememberSaveable { mutableStateOf(false) }
    var askedForNotifications by rememberSaveable { mutableStateOf(false) }

    fun launch(mode: CaptureMode) {
        try {
            model.stopPlayback()
            RecordingService.start(context, projectId, mode, toneId, takeId)
        } catch (failure: Exception) {
            model.report(failure.message ?: "Recording could not start.")
        }
    }

    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val mode = pending
        pending = null
        if (mode != null) {
            if (!granted && !Settings.canDrawOverlays(context)) {
                model.report("Enable notifications or the floating controls to manage recording outside Narratr.")
            }
            launch(mode)
        }
    }
    fun withMicrophone(mode: CaptureMode) {
        if (
            mode == CaptureMode.Append && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !Settings.canDrawOverlays(context) &&
            !askedForNotifications
        ) {
            askedForNotifications = true
            pending = mode
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            pending = null
            launch(mode)
        }
    }

    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val mode = pending
        if (mode != null) {
            microphoneDenied = !granted
            if (granted) withMicrophone(mode)
        }
    }
    if (microphoneDenied && pending != null) {
        val canAskAgain = activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == true
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            val mode = pending
            if (mode != null && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                microphoneDenied = false
                withMicrophone(mode)
            }
        }
        fun cancelRequest() {
            microphoneDenied = false
            pending = null
            toneId?.let { unusedSample ->
                model.action { RecordingService.discardDraft(context, projectId, unusedSample) }
            }
            toneId = null
        }
        AlertDialog(
            onDismissRequest = ::cancelRequest,
            title = { Text("Allow microphone access") },
            text = { Text(if (canAskAgain) "Narratr needs the microphone to record this take."
                else "In Android Settings, choose Permissions, then Microphone. Return to Narratr to continue recording.") },
            confirmButton = {
                TextButton(onClick = {
                    if (canAskAgain) {
                        microphoneDenied = false
                        microphone.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        try {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                        } catch (_: ActivityNotFoundException) {
                            model.report("Open Narratr’s app permissions in Android Settings.")
                        }
                    }
                }) { Text(if (canAskAgain) "Allow microphone" else "Open Settings") }
            },
            dismissButton = { TextButton(onClick = ::cancelRequest) { Text("Cancel") } },
        )
    }

    return CaptureLauncher(launch = launch@ { mode, sample, id ->
        if (pending != null || RecordingService.state.value.isActive) return@launch
        toneId = sample
        takeId = id
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            withMicrophone(mode)
        } else {
            pending = mode
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }, pending = pending)
}

@Composable
internal fun rememberOpenPdf(model: StudioModel): () -> Unit {
    val context = LocalContext.current
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            try {
                context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        "Read PDF with",
                    ),
                )
            } catch (_: ActivityNotFoundException) {
                model.report("Install a PDF reader to open this document.")
            }
        }
    }
    return { pdf.launch("application/pdf") }
}

@Composable
internal fun RecordingNotice(book: ProjectSnapshot, capture: CaptureState) {
    val recoveredAt = remember(book.takes, book.timeline.spans) {
        val lastSession = book.takes.lastOrNull { it.kind == TakeKind.RECORDING && it.finished }
            ?.takeIf { it.interrupted && it.frameCount > 0 }
        var cursor = 0L
        var lastFrame: Long? = null
        if (lastSession != null) {
            for (span in book.timeline.spans) {
                cursor += span.frameCount
                if (span.takeId == lastSession.id) lastFrame = cursor
            }
        }
        lastFrame
    }

    if (
        capture.projectId == book.id &&
        capture.mode == CaptureMode.Append &&
        (capture.phase == CapturePhase.Interrupted || capture.phase == CapturePhase.Failed)
    ) {
        Text(
            if (capture.capturedFrames > 0)
                "Recording stopped at ${clock(capture.positionFrames, true)}. ${capture.message.orEmpty()}".trim()
            else capture.message ?: "Recording stopped.",
            color = RecordingRed,
            style = MaterialTheme.typography.bodyMedium,
        )
    } else if (recoveredAt != null && !capture.isActive) {
        Text(
            "Last recording was interrupted. Recovered audio ends at ${clock(recoveredAt, true)}.",
            color = RecordingRed,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
internal fun RetakeCaptureControls(capture: CaptureState) {
    val context = LocalContext.current
    val recordable = capture.phase == CapturePhase.Recording || capture.phase == CapturePhase.Paused
    val status = when (capture.phase) {
        CapturePhase.Starting -> "Starting"
        CapturePhase.Paused -> "Paused"
        CapturePhase.Saving -> "Saving"
        else -> "Recording"
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$status  ·  ${clock(capture.capturedFrames, true).dropLast(2)}", color = RecordingRed,
            fontFamily = FontFamily.Monospace)
        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(48.dp)) {
            val peaks = capture.peaks ?: return@Canvas
            val spacing = 3.dp.toPx()
            val columns = (size.width / spacing).toInt()
            val first = (peaks.size - columns).coerceAtLeast(0)
            for (i in first until peaks.size) {
                val x = (i - first + .5f) * spacing
                val mid = size.height / 2
                val level = (kotlin.math.sqrt(peaks[i]) * mid).coerceAtLeast(1f)
                drawLine(RecordingRed, Offset(x, mid - level), Offset(x, mid + level), spacing * .65f)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = recordable,
                onClick = { RecordingService.command(context, CaptureCommand.PauseResume) },
            ) { Text(if (capture.phase == CapturePhase.Paused) "Resume" else "Pause") }
            Button(enabled = recordable, onClick = { RecordingService.command(context, CaptureCommand.Finish) }) {
                Text("Finish")
            }
        }
    }
}

package dev.narratr.backup

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.gms.auth.api.identity.AuthorizationResult
import dev.narratr.data.ProjectRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DriveBackupDialog(projectId: String?, onDismiss: () -> Unit, onRestored: (String) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { DriveBackupStore(context.applicationContext) }
    val authorization = remember(context) { DriveAuthorization(context) }
    val workManager = remember(context) { WorkManager.getInstance(context) }
    var folder by remember { mutableStateOf(store.selection()) }
    val work = remember(projectId, folder, workManager) {
        val selected = folder
        if (projectId == null || selected == null) flowOf(emptyList())
        else combine(
            workManager.getWorkInfosForUniqueWorkFlow(DriveBackup.workName(projectId, selected, automatic = false)),
            workManager.getWorkInfosForUniqueWorkFlow(DriveBackup.workName(projectId, selected, automatic = true)),
        ) { manual, automatic -> manual + automatic }
    }
    val workInfo by work.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var backups by remember(folder) { mutableStateOf(emptyList<DriveBackupEntry>()) }
    var refresh by remember { mutableStateOf(0) }
    var loadingBackups by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var restoringId by remember { mutableStateOf<String?>(null) }
    var restoreJob by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val running = workInfo.firstOrNull { it.state == WorkInfo.State.RUNNING }
    val queued = workInfo.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    val succeeded = workInfo.filter { it.state == WorkInfo.State.SUCCEEDED }.map { it.id }
    val workError = if (running == null) {
        workInfo.maxByOrNull { it.outputData.getLong(FINISHED_AT, 0) }?.outputData?.getString(ERROR)
    } else null

    LaunchedEffect(folder, refresh, succeeded) {
        if (projectId != null) return@LaunchedEffect
        val selected = folder ?: return@LaunchedEffect
        loadingBackups = true
        try {
            backups = store.list(selected)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = driveErrorMessage(failure)
        } finally {
            loadingBackups = false
        }
    }

    suspend fun select(result: AuthorizationResult) {
        val id = result.tokenResponseParams?.getString("picked_file_ids")?.trim()
        val token = result.accessToken
        if (id.isNullOrBlank() || ',' in id || token.isNullOrBlank()) {
            error = "Select one Google Drive folder to continue."
            return
        }
        folder = store.choose(id, token)
        refresh++
        ProjectRepository.open(context).listProjectIds().forEach { projectId ->
            DriveBackup.enqueueAutomatic(context, projectId)
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            picking = false
        } else {
            picking = true
            scope.launch {
                try {
                    select(authorization.fromIntent(result.data))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = driveErrorMessage(failure)
                } finally {
                    picking = false
                }
            }
        }
    }
    val closeEnabled = !picking && restoringId == null
    Dialog(onDismissRequest = { if (closeEnabled) onDismiss() }) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (projectId == null) "Drive backups" else "Back up audiobook",
                    style = MaterialTheme.typography.headlineSmall)
                val selected = folder
                if (selected != null) {
                    Text(selected.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                } else if (projectId != null) {
                    Text("Choose a Drive folder from Library options.", style = MaterialTheme.typography.bodyMedium)
                }
                if (picking || restoringId != null || loadingBackups) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                val progress = running?.progress
                if (progress != null) {
                    val total = progress.getInt(TOTAL, 0)
                    val complete = progress.getInt(COMPLETE, 0)
                    if (total > 0) {
                        LinearProgressIndicator(progress = { complete.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                        Text("Backing up audio · $complete of $total files", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("Backing up to Drive…", style = MaterialTheme.typography.bodySmall)
                    }
                } else if (queued) {
                    Text("Backup queued", style = MaterialTheme.typography.bodySmall)
                }
                (error ?: workError)?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }

                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val choosing = {
                        error = null
                        picking = true
                        scope.launch {
                            var waitingForPicker = false
                            try {
                                val result = authorization.pickFolder()
                                val pending = result.pendingIntent
                                if (pending != null) {
                                    picker.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                                    waitingForPicker = true
                                } else {
                                    select(result)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = driveErrorMessage(failure)
                            } finally {
                                if (!waitingForPicker) picking = false
                            }
                        }
                        Unit
                    }
                    if (projectId == null) {
                        Button(onClick = choosing, enabled = closeEnabled) {
                            Text(if (selected == null) "Choose Drive folder" else "Change folder")
                        }
                    } else if (selected != null) {
                        Button(enabled = closeEnabled && running == null && !queued, onClick = {
                            error = null
                            try {
                                DriveBackup.enqueueManual(context, projectId)
                            } catch (failure: Exception) {
                                error = driveErrorMessage(failure)
                            }
                        }) { Text("Back up now") }
                    }
                }

                if (projectId == null && selected != null) {
                    HorizontalDivider()
                    Text("Restore a backup", style = MaterialTheme.typography.titleMedium)
                    if (backups.isEmpty() && !loadingBackups && error == null) {
                        Text("No completed backups in this folder.", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (backups.isNotEmpty()) {
                        val dates = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()) }
                        LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 260.dp)) {
                            items(backups, key = { it.id }) { backup ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(backup.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(dates.format(backup.modifiedAt), style = MaterialTheme.typography.bodySmall)
                                    }
                                    TextButton(enabled = closeEnabled, onClick = {
                                        error = null
                                        restoringId = backup.id
                                        restoreJob = scope.launch {
                                            try {
                                                onRestored(store.restore(selected, backup.id))
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                error = driveErrorMessage(failure)
                                            } finally {
                                                restoringId = null
                                                restoreJob = null
                                            }
                                        }
                                    }) { Text(if (restoringId == backup.id) "Restoring…" else "Restore") }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (projectId == null && selected != null) {
                        TextButton(enabled = closeEnabled && !loadingBackups, onClick = { error = null; refresh++ }) {
                            Text("Refresh")
                        }
                    }
                    if (restoringId != null) {
                        TextButton(onClick = { restoreJob?.cancel() }) { Text("Cancel restore") }
                    } else {
                        TextButton(onClick = onDismiss, enabled = closeEnabled) { Text("Close") }
                    }
                }
            }
        }
    }
}

package dev.narratr.backup

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.narratr.R
import dev.narratr.data.ProjectSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupsScreen(
    project: ProjectSnapshot?,
    tab: BackupsTab,
    onTabChange: (BackupsTab) -> Unit,
    onBack: () -> Unit,
    onRestored: (String) -> Unit,
    model: BackupsModel = viewModel(),
) {
    val context = LocalContext.current
    val authorization = remember(context) { DriveAuthorization(context) }
    val scope = rememberCoroutineScope()
    var requesting by remember { mutableStateOf(false) }
    var pickerPurpose by rememberSaveable { mutableStateOf<BackupsTab?>(null) }
    var openWhenReady by rememberSaveable { mutableStateOf(false) }
    val transfer by model.transfer.collectAsStateWithLifecycle()
    val restoreActive = transfer is RestoreTransfer.Downloading || transfer is RestoreTransfer.Saving
    val folderEnabled = !requesting && pickerPurpose == null && !model.folderBusy && !restoreActive

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val purpose = pickerPurpose
        pickerPurpose = null
        if (purpose != null && result.resultCode == Activity.RESULT_OK) {
            try {
                model.acceptFolder(purpose, authorization.fromIntent(result.data))
            } catch (failure: Exception) {
                model.folderError(purpose, driveErrorMessage(failure))
            }
        }
    }
    fun chooseFolder() {
        val purpose = tab
        model.folderError(purpose, null)
        requesting = true
        scope.launch {
            try {
                val authorizationResult = authorization.pickFolder()
                val pending = authorizationResult.pendingIntent
                if (pending == null) {
                    model.acceptFolder(purpose, authorizationResult)
                } else {
                    pickerPurpose = purpose
                    picker.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                pickerPurpose = null
                model.folderError(purpose, driveErrorMessage(failure))
            } finally {
                requesting = false
            }
        }
    }
    fun restore(entry: DriveBackupEntry) {
        openWhenReady = true
        model.restore(entry)
    }
    fun leaveBackups() {
        openWhenReady = false
        onBack()
    }
    LaunchedEffect(tab, context) {
        if (tab == BackupsTab.Restore) {
            WorkManager.getInstance(context).getWorkInfosByTagFlow(DriveBackupWorker::class.java.name)
                .map { jobs -> jobs.filter { it.state == WorkInfo.State.SUCCEEDED }.map { it.id }.toSet() }
                .distinctUntilChanged()
                .collect { model.refresh() }
        }
    }
    LaunchedEffect(transfer, openWhenReady) {
        val finished = transfer as? RestoreTransfer.Finished
        if (openWhenReady && finished != null && finished == model.transfer.value) {
            openWhenReady = false
            onRestored(finished.projectId)
        }
    }
    BackHandler(onBack = ::leaveBackups)
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        TopAppBar(
            title = { Text("Backups") },
            modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
            navigationIcon = {
                IconButton(onClick = ::leaveBackups) {
                    Icon(painterResource(R.drawable.studio_back), contentDescription = "Navigate up")
                }
            },
            windowInsets = WindowInsets(0, 0, 0, 0),
        )
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            PrimaryTabRow(selectedTabIndex = tab.ordinal) {
                BackupsTab.entries.forEach { item ->
                    Tab(selected = item == tab, selectedContentColor = MaterialTheme.colorScheme.primary,
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant, onClick = {
                        if (item != tab) {
                            openWhenReady = false
                            onTabChange(item)
                        }
                    }, text = { Text(if (item == BackupsTab.Backup) "Back up" else "Restore") })
                }
            }
            if (tab == BackupsTab.Backup) {
                BackupSettings(project, model, folderEnabled, ::chooseFolder)
            } else {
                RestoreList(model, transfer, folderEnabled, ::chooseFolder, ::restore, onRestored)
            }
        }
    }
}

@Composable
private fun BackupSettings(
    project: ProjectSnapshot?,
    model: BackupsModel,
    folderEnabled: Boolean,
    onFolder: () -> Unit,
) {
    val folder = model.destination
    val books = if (project != null) listOf(project) else model.library.collectAsStateWithLifecycle(emptyList()).value
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("Automatic backups")
                if (folder == null) {
                    Text("Enabling backups queues every audiobook for upload to Google Drive over Wi-Fi. New recordings and edits are backed up automatically.")
                    Button(onClick = onFolder, enabled = folderEnabled) { Text("Enable automatic backups") }
                } else {
                    FolderDetails(folder)
                    Text("All audiobooks back up here over Wi-Fi after recording or editing. Changing folders queues the library again.", style = MaterialTheme.typography.bodyMedium)
                    TextButton(enabled = folderEnabled, onClick = onFolder) { Text("Change backup folder") }
                    TextButton(enabled = folderEnabled, onClick = model::disconnect) { Text("Disconnect backup folder") }
                }
                if (model.folderBusy) UpdatingFolder()
                model.backupError?.let { StatusText(it, error = true) }
            }
        }
        if (folder != null && books.isNotEmpty()) {
            item { HorizontalDivider() }
            item { SectionTitle(if (project != null) "Current audiobook" else "Audiobooks") }
            item { Text("Manual backups use the current network connection.", style = MaterialTheme.typography.bodyMedium) }
            items(books, key = { it.id }) { book -> BookBackup(book.id, book.title, folder) }
        }
    }
}

@Composable
private fun BookBackup(id: String, title: String, folder: DriveFolder) {
    val context = LocalContext.current
    val manager = remember(context) { WorkManager.getInstance(context) }
    val work = remember(id, folder, manager) {
        combine(
            manager.getWorkInfosForUniqueWorkFlow(DriveBackup.workName(id, folder, automatic = false)),
            manager.getWorkInfosForUniqueWorkFlow(DriveBackup.workName(id, folder, automatic = true)),
        ) { manual, automatic -> manual + automatic }
    }
    val infos by work.collectAsStateWithLifecycle(emptyList())
    val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
    val queued = infos.filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    val latest = infos.filter { it.outputData.getLong(FINISHED_AT, 0) > 0 }
        .maxByOrNull { it.outputData.getLong(FINISHED_AT, 0) }
    var error by remember(id, folder) { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        val active = running != null || queued.isNotEmpty()
        val total = running?.progress?.getInt(TOTAL, 0) ?: 0
        val count = running?.progress?.getInt(COMPLETE, 0) ?: 0
        if (running != null) {
            if (total > 0) {
                LinearProgressIndicator(progress = { count.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                Text("Backing up audio · $count of $total files", style = MaterialTheme.typography.bodySmall)
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                StatusText("Preparing backup…")
            }
        } else if (queued.isNotEmpty()) {
            StatusText("Backup queued")
        } else if (infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED }) {
            StatusText("Backup canceled")
        } else if (latest?.state == WorkInfo.State.SUCCEEDED) {
            Text("Last backup · ${formatDate(Instant.ofEpochMilli(latest.outputData.getLong(FINISHED_AT, 0)))}",
                style = MaterialTheme.typography.bodySmall)
        }
        val failure = error ?: latest?.takeIf { !active && it.state == WorkInfo.State.FAILED }?.outputData?.getString(ERROR)
        failure?.let { StatusText(it, error = true) }
        val action = if (active) "Cancel backup" else if (failure != null) "Retry backup" else "Back up now"
        TextButton(modifier = Modifier.semantics { contentDescription = "$action, $title" }, onClick = {
            error = null
            try {
                if (active) {
                    infos.filter { !it.state.isFinished }.forEach { manager.cancelWorkById(it.id) }
                } else {
                    DriveBackup.enqueueManual(context, id)
                }
            } catch (problem: Exception) {
                error = driveErrorMessage(problem)
            }
        }) { Text(action) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RestoreList(
    model: BackupsModel,
    transfer: RestoreTransfer?,
    folderEnabled: Boolean,
    onFolder: () -> Unit,
    onRestore: (DriveBackupEntry) -> Unit,
    onOpenCopy: (String) -> Unit,
) {
    val source = model.source
    val active = transfer is RestoreTransfer.Downloading || transfer is RestoreTransfer.Saving
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("Restore from Google Drive")
                Text("Restore an editable copy to your library.", style = MaterialTheme.typography.bodyMedium)
                if (source != null) FolderDetails(source)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (source == null) {
                        Button(onClick = onFolder, enabled = folderEnabled) { Text("Browse Drive folders") }
                    } else {
                        TextButton(onClick = onFolder, enabled = folderEnabled) { Text("Change restore folder") }
                        TextButton(onClick = model::refresh, enabled = !model.listing && !active) {
                            Text(if (model.listError == null) "Refresh" else "Retry loading backups")
                        }
                    }
                }
                if (model.folderBusy) UpdatingFolder()
                model.sourceError?.let { StatusText(it, error = true) }
                model.listError?.let { StatusText(it, error = true) }
                if (model.listing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    StatusText("Loading backups…")
                }
            }
        }
        if (transfer != null) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(transfer.entry.name, style = MaterialTheme.typography.titleMedium)
                    when (transfer) {
                        is RestoreTransfer.Downloading -> {
                            val progress = transfer.progress
                            if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            StatusText("Restoring audio…")
                            TextButton(onClick = model::cancelRestore) { Text("Cancel restore") }
                        }
                        is RestoreTransfer.Saving -> StatusText("Saving restored copy…")
                        is RestoreTransfer.Failed -> {
                            StatusText(transfer.message, error = true)
                            TextButton(onClick = { onRestore(transfer.entry) }) { Text("Retry restore") }
                        }
                        is RestoreTransfer.Canceled -> StatusText("Restore canceled")
                        is RestoreTransfer.Finished -> {
                            StatusText("Restored to your library")
                            TextButton(onClick = { onOpenCopy(transfer.projectId) }) { Text("Open restored copy") }
                        }
                    }
                }
            }
        }
        if (source != null && !model.listing && model.listError == null && model.entries.isEmpty()) {
            item { Text("No completed backups in this folder.") }
        }
        items(model.entries, key = { it.id }) { entry ->
            val date = formatDate(entry.modifiedAt)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text(entry.name, style = MaterialTheme.typography.titleMedium)
                Text(date, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !active && folderEnabled, onClick = { onRestore(entry) },
                    modifier = Modifier.semantics { contentDescription = "Restore a copy of ${entry.name}, $date" }) {
                    Text("Restore a copy")
                }
            }
        }
    }
}

@Composable
private fun UpdatingFolder() {
    LinearProgressIndicator(Modifier.fillMaxWidth())
    StatusText("Updating Drive folder…")
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun FolderDetails(folder: DriveFolder) {
    Text(folder.name, style = MaterialTheme.typography.titleMedium)
    folder.email?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun StatusText(text: String, error: Boolean = false) {
    Text(text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium)
}

private fun formatDate(date: Instant): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(date)

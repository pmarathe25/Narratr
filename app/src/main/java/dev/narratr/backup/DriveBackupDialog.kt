package dev.narratr.backup

import android.accounts.AccountManager
import android.os.ParcelFileDescriptor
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import dev.narratr.data.ProjectRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private enum class DriveDestination { Default, Custom, Reconnect }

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
    var listError by remember(folder) { mutableStateOf<String?>(null) }
    var accountName by rememberSaveable { mutableStateOf(store.pickerAccount()) }
    var destination by rememberSaveable { mutableStateOf(DriveDestination.Custom) }
    var expectedAccount by rememberSaveable { mutableStateOf<String?>(null) }
    var pickedFolderId by rememberSaveable { mutableStateOf<String?>(null) }
    var requestAccount by rememberSaveable { mutableStateOf(false) }
    var retryAuthorization by rememberSaveable { mutableStateOf(false) }
    var selectGoogleAccount by rememberSaveable { mutableStateOf(false) }
    var awaitingResult by rememberSaveable { mutableStateOf(false) }
    var authorizing by remember { mutableStateOf(false) }
    var needsAuthorization by remember(folder) { mutableStateOf(false) }
    var restoringId by remember { mutableStateOf<String?>(null) }
    var restoreJob by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val running = workInfo.firstOrNull { it.state == WorkInfo.State.RUNNING }
    val queued = workInfo.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    val succeeded = workInfo.filter { it.state == WorkInfo.State.SUCCEEDED }.map { it.id }
    val workError = if (running == null) {
        workInfo.maxByOrNull { it.outputData.getLong(FINISHED_AT, 0) }?.outputData?.getString(ERROR)
    } else null
    val visibleError = error ?: listError ?: workError

    LaunchedEffect(folder, refresh, succeeded) {
        val selected = folder ?: return@LaunchedEffect
        loadingBackups = true
        try {
            backups = store.list(selected)
            needsAuthorization = false
            listError = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            needsAuthorization = failure is DriveAuthorizationRequired ||
                (failure is ApiException && failure.statusCode == CommonStatusCodes.INTERNAL_ERROR)
            listError = driveErrorMessage(failure)
        } finally {
            loadingBackups = false
        }
    }

    suspend fun select(result: AuthorizationResult) {
        val token = result.accessToken ?: throw DriveAuthorizationRequired()
        val previous = if (destination == DriveDestination.Reconnect) requireNotNull(folder) else null
        val id = when (destination) {
            DriveDestination.Default -> null
            DriveDestination.Reconnect -> previous?.id
            DriveDestination.Custom -> pickedFolderId ?: result.tokenResponseParams?.getString("picked_file_ids")
                ?.trim()?.takeIf { it.isNotEmpty() && ',' !in it }
                ?: throw DriveBackupDataException("Google Drive did not return a folder. Choose one folder and confirm.")
        }
        try {
            val savedAccount = folder?.takeIf { selectGoogleAccount && accountName?.equals(it.email, ignoreCase = true) == true }
            folder = store.choose(
                id, token, accountName, reconnect = previous,
                expectedAccount = expectedAccount ?: savedAccount?.account,
                accountWasUnpinned = selectGoogleAccount,
            )
        } catch (failure: DriveAccountNameRequired) {
            // Finish the same folder selection after Android identifies the otherwise hidden account.
            expectedAccount = failure.accountId
            pickedFolderId = id
            requestAccount = true
            return
        }
        accountName = folder?.email
        needsAuthorization = false
        error = null
        refresh++
        ProjectRepository.open(context).listProjectIds().forEach { projectId ->
            DriveBackup.enqueueAutomatic(context, projectId)
        }
    }

    fun authorizationFailed(failure: Exception) {
        if (failure is ApiException) {
            if (failure.statusCode == CommonStatusCodes.CANCELED) return
            if (!selectGoogleAccount && failure.canRetryDriveAccount()) {
                retryAuthorization = true
                return
            }
        }
        error = driveErrorMessage(failure)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        awaitingResult = false
        if (result.resultCode == Activity.RESULT_OK || result.data != null) {
            authorizing = true
            scope.launch {
                try {
                    select(authorization.fromIntent(result.data))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    authorizationFailed(failure)
                } finally {
                    authorizing = false
                }
            }
        }
    }

    fun authorize(name: String?, selectAccount: Boolean = false) {
        error = null
        accountName = name
        selectGoogleAccount = selectAccount
        authorizing = true
        scope.launch {
            try {
                val result = authorization.authorize(
                    name,
                    pickFolder = destination == DriveDestination.Custom && pickedFolderId == null,
                    selectAccount = selectAccount,
                )
                val pending = result.pendingIntent
                if (pending == null) {
                    select(result)
                } else {
                    awaitingResult = true
                    picker.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                awaitingResult = false
                authorizationFailed(failure)
            } finally {
                authorizing = false
            }
        }
    }
    LaunchedEffect(retryAuthorization) {
        if (retryAuthorization) {
            retryAuthorization = false
            authorize(accountName, selectAccount = true)
        }
    }

    val accounts = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        awaitingResult = false
        if (result.resultCode == Activity.RESULT_OK) {
            val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
            if (result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE) == GOOGLE_ACCOUNT_TYPE && !name.isNullOrBlank()) {
                store.rememberPickerAccount(name)
                authorize(name)
            } else {
                error = "Choose a Google account on this device."
            }
        }
    }
    fun showAccounts() {
        try {
            awaitingResult = true
            accounts.launch(chooseDriveAccount(store.pickerAccount()))
        } catch (failure: Exception) {
            awaitingResult = false
            error = "The Google account chooser is unavailable on this device."
        }
    }
    LaunchedEffect(requestAccount) {
        if (requestAccount) {
            requestAccount = false
            showAccounts()
        }
    }

    fun connect(target: DriveDestination, switchAccount: Boolean = false) {
        error = null
        destination = target
        expectedAccount = null
        pickedFolderId = null
        val known = if (target == DriveDestination.Reconnect) folder?.email else store.pickerAccount()
        val visible = if (known != null || switchAccount) emptyList() else try {
            AccountManager.get(context).getAccountsByType(GOOGLE_ACCOUNT_TYPE).map { it.name }
        } catch (_: SecurityException) {
            emptyList()
        }
        when (val route = driveAccountRoute(known, visible, switchAccount)) {
            is DriveAccountRoute.Authorize -> authorize(route.name)
            DriveAccountRoute.Choose -> showAccounts()
        }
    }

    val summaries by remember(context) { ProjectRepository.open(context).observeProjectSummaries() }
        .collectAsState(initial = emptyList())
    var choosingProject by rememberSaveable { mutableStateOf(false) }
    var savingProject by rememberSaveable { mutableStateOf<String?>(null) }
    var documentStatus by remember { mutableStateOf<String?>(null) }
    var documentJob by remember { mutableStateOf<Job?>(null) }
    fun transfer(status: String, action: suspend () -> Unit) {
        error = null
        documentStatus = status
        documentJob = scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                documentStatus = null
                throw cancelled
            } catch (failure: Exception) {
                documentStatus = null
                error = failure.localizedMessage ?: "Couldn’t transfer the backup file."
            } finally {
                documentJob = null
            }
        }
    }
    val saveDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = savingProject
        savingProject = null
        if (uri != null && id != null) transfer("Saving…") {
            withContext(Dispatchers.IO) {
                val descriptor = context.contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IOException("The selected provider could not open the backup file.")
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                    try {
                        // Cloud providers can return a write-only pipe. Existing regular files need truncation.
                        if (descriptor.statSize > 0) output.channel.truncate(0)
                        ProjectBackupFile(context).save(id, output)
                    } catch (failure: Exception) {
                        runCatching { descriptor.closeWithError("Incomplete Narratr backup") }
                        throw failure
                    }
                }
            }
            documentStatus = "Backup saved."
        }
    }
    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) transfer("Restoring…") {
            val id = withContext(Dispatchers.IO) {
                val source = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("The selected provider could not open the backup file.")
                source.use { ProjectBackupFile(context).restore(it) }
            }
            onRestored(id)
        }
    }
    fun saveFile(id: String) {
        choosingProject = false
        savingProject = id
        val name = summaries.find { it.id == id }?.title?.take(120)?.replace('/', '-') ?: "Audiobook"
        saveDocument.launch("$name.narratr")
    }
    if (choosingProject) {
        AlertDialog(onDismissRequest = { choosingProject = false }, title = { Text("Choose an audiobook") },
            text = {
                LazyColumn {
                    items(summaries, key = { it.id }) { project ->
                        TextButton(onClick = { saveFile(project.id) }) { Text(project.title) }
                    }
                }
            }, confirmButton = { TextButton(onClick = { choosingProject = false }) { Text("Cancel") } })
    }
    val picking = awaitingResult || authorizing || requestAccount || retryAuthorization
    val dates = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()) }
    val closeEnabled = !picking && restoringId == null && documentJob == null
    Dialog(onDismissRequest = { if (closeEnabled) onDismiss() }) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Drive backups",
                    style = MaterialTheme.typography.headlineSmall)
                val selected = folder
                LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (selected != null) {
                                Text(selected.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            val shownAccount = selected?.email ?: accountName
                            if (shownAccount != null) {
                                Text(shownAccount, style = MaterialTheme.typography.bodySmall)
                            }
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (selected == null || !store.isDefault(selected) || visibleError != null) {
                                    Button(onClick = { connect(DriveDestination.Default) }, enabled = closeEnabled) {
                                        Text("Use Narratr Backups")
                                    }
                                }
                                TextButton(onClick = { connect(DriveDestination.Custom) }, enabled = closeEnabled) {
                                    Text(if (selected == null) "Choose Drive folder" else "Change folder")
                                }
                                if (selected != null && needsAuthorization) {
                                    Button(onClick = { connect(DriveDestination.Reconnect) }, enabled = closeEnabled) { Text("Reconnect") }
                                }
                                if (shownAccount != null || visibleError != null) {
                                    TextButton(onClick = { connect(DriveDestination.Default, switchAccount = true) }, enabled = closeEnabled) { Text("Switch account") }
                                }
                                if (projectId != null && selected != null) {
                                    Button(enabled = closeEnabled && !needsAuthorization && running == null && !queued, onClick = {
                                        error = null
                                        try {
                                            DriveBackup.enqueueManual(context, projectId)
                                        } catch (failure: Exception) {
                                            error = driveErrorMessage(failure)
                                        }
                                    }) { Text("Back up now") }
                                }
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
                            visibleError?.let {
                                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                            }
                            HorizontalDivider()
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    val id = projectId ?: summaries.singleOrNull()?.id
                                    if (id != null) saveFile(id) else choosingProject = true
                                }, enabled = closeEnabled && summaries.isNotEmpty()) { Text("Save backup file") }
                                TextButton(onClick = { openDocument.launch(arrayOf("*/*")) },
                                    enabled = closeEnabled) { Text("Open backup file") }
                            }
                            documentStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            if (selected != null) {
                                HorizontalDivider()
                                Text("Restore a backup", style = MaterialTheme.typography.titleMedium)
                                if (backups.isEmpty() && !loadingBackups && error == null && listError == null) {
                                    Text("No completed backups in this folder.", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    if (selected != null) {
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
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (selected != null) {
                        TextButton(enabled = closeEnabled && !loadingBackups, onClick = {
                            error = null
                            listError = null
                            refresh++
                        }) {
                            Text("Refresh")
                        }
                    }
                    if (documentJob != null || restoringId != null) {
                        TextButton(onClick = { (documentJob ?: restoreJob)?.cancel() }) { Text("Cancel") }
                    } else {
                        TextButton(onClick = onDismiss, enabled = closeEnabled) { Text("Close") }
                    }
                }
            }
        }
    }
}

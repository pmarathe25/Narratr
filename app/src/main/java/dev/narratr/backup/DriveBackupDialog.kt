package dev.narratr.backup

import android.accounts.AccountManager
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

private enum class DriveDestination { Folder, DefaultFolder, Reconnect }

private val folderSaver = listSaver<DriveFolder?, String>(
    save = { folder -> folder?.let { listOf(it.id, it.name, it.account, it.email.orEmpty()) }.orEmpty() },
    restore = { DriveFolder(it[0], it[1], it[2], it[3].ifBlank { null }) },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DriveBackupDialog(projectId: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { DriveBackupStore(context.applicationContext) }
    val authorization = remember(context) { DriveAuthorization(context) }
    val workManager = remember(context) { WorkManager.getInstance(context) }
    var folder by remember { mutableStateOf(store.selection()) }
    val backups = remember(projectId, folder, workManager) {
        val selected = folder
        if (projectId == null || selected == null) flowOf(emptyList())
        else workManager.getWorkInfosForUniqueWorkFlow(DriveBackup.backupWorkName(projectId, selected))
    }
    val recovery = remember(folder, workManager) {
        val selected = folder
        if (selected == null) flowOf(emptyList())
        else workManager.getWorkInfosForUniqueWorkFlow(DriveBackup.recoveryWorkName(selected))
    }
    val backupWork by backups.collectAsState(initial = emptyList())
    val recoveryWork by recovery.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var accountName by rememberSaveable { mutableStateOf(store.pickerAccount()) }
    var destination by rememberSaveable { mutableStateOf(DriveDestination.Folder) }
    var expectedAccount by rememberSaveable { mutableStateOf<String?>(null) }
    var pickedFolderId by rememberSaveable { mutableStateOf<String?>(null) }
    var folderFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var requestAccount by rememberSaveable { mutableStateOf(false) }
    var switchingAccount by rememberSaveable { mutableStateOf(false) }
    var retryAuthorization by rememberSaveable { mutableStateOf(false) }
    var selectGoogleAccount by rememberSaveable { mutableStateOf(false) }
    var awaitingResult by rememberSaveable { mutableStateOf(false) }
    var authorizing by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var changingFolder by rememberSaveable { mutableStateOf(false) }
    var enteringLink by rememberSaveable { mutableStateOf(false) }
    var folderLink by rememberSaveable { mutableStateOf("") }
    var reviewFolder by rememberSaveable(stateSaver = folderSaver) { mutableStateOf<DriveFolder?>(null) }
    val running = backupWork.firstOrNull { it.state == WorkInfo.State.RUNNING }
    val recovering = recoveryWork.any { it.state == WorkInfo.State.RUNNING }
    val recoveryResult = recoveryWork.maxByOrNull { it.outputData.getLong(FINISHED_AT, 0) }?.outputData
    val backupResult = backupWork.maxByOrNull { it.outputData.getLong(FINISHED_AT, 0) }?.outputData
    val recoveryError = recoveryResult?.getString(ERROR)?.takeUnless { recovering }
    val backupError = backupResult?.getString(ERROR)?.takeUnless { running != null }
    val needsAuthorization = folder != null &&
        (recoveryError != null && recoveryResult?.getBoolean(RECONNECT, false) == true ||
            backupError != null && backupResult?.getBoolean(RECONNECT, false) == true)

    suspend fun activate(selected: DriveFolder) {
        folder = selected
        accountName = selected.email
        reviewFolder = null
        changingFolder = false
        enteringLink = false
        folderLink = ""
        error = null
        DriveBackup.scheduleRecovery(context, folderChanged = true)
        ProjectRepository.open(context).listProjectIds().forEach { projectId ->
            DriveBackup.enqueueAutomatic(context, projectId)
        }
    }

    suspend fun select(result: AuthorizationResult) {
        val token = result.accessToken ?: throw DriveAuthorizationRequired()
        val previous = if (destination == DriveDestination.Reconnect) requireNotNull(folder) else null
        val id = when (destination) {
            DriveDestination.Reconnect -> requireNotNull(previous).id
            DriveDestination.DefaultFolder -> null
            DriveDestination.Folder -> {
                val picked = pickedFolderId ?: result.tokenResponseParams?.getString("picked_file_ids")
                    ?.trim()?.takeIf { it.isNotEmpty() && ',' !in it }
                if (folderFilter != null && picked != folderFilter) {
                    throw DriveBackupDataException("Google Drive didn’t return the linked folder. Check the link and the selected account.")
                }
                picked ?: throw DriveBackupDataException("Google Drive did not return a folder. Choose one folder and confirm.")
            }
        }
        try {
            val savedAccount = folder?.takeIf { selectGoogleAccount && accountName?.equals(it.email, ignoreCase = true) == true }
            val expected = expectedAccount ?: savedAccount?.account
            if (destination == DriveDestination.Folder) {
                reviewFolder = store.inspectFolder(id, token, accountName, expectedAccount = expected,
                    accountWasUnpinned = selectGoogleAccount)
                error = null
            } else {
                activate(store.choose(id, token, accountName, reconnect = previous, expectedAccount = expected,
                    accountWasUnpinned = selectGoogleAccount))
            }
        } catch (failure: DriveAccountNameRequired) {
            // Finish the same folder selection after Android identifies the otherwise hidden account.
            expectedAccount = failure.accountId
            pickedFolderId = id
            requestAccount = true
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
                    pickFolder = destination == DriveDestination.Folder && pickedFolderId == null,
                    selectAccount = selectAccount,
                    folderFilter = folderFilter,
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
        val switchOnly = switchingAccount
        switchingAccount = false
        if (result.resultCode == Activity.RESULT_OK) {
            val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
            if (result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE) == GOOGLE_ACCOUNT_TYPE && !name.isNullOrBlank()) {
                if (switchOnly) {
                    accountName = name
                    error = null
                } else {
                    store.rememberPickerAccount(name)
                    authorize(name)
                }
            } else {
                error = "Choose a Google account on this device."
            }
        }
    }
    fun showAccounts(switchOnly: Boolean = false) {
        try {
            awaitingResult = true
            switchingAccount = switchOnly
            accounts.launch(chooseDriveAccount(accountName))
        } catch (failure: Exception) {
            awaitingResult = false
            switchingAccount = false
            error = "The Google account chooser is unavailable on this device."
        }
    }
    LaunchedEffect(requestAccount) {
        if (requestAccount) {
            requestAccount = false
            showAccounts()
        }
    }

    fun connect(target: DriveDestination, filter: String? = null) {
        if (authorizing || awaitingResult) return
        error = null
        destination = target
        expectedAccount = null
        pickedFolderId = null
        folderFilter = filter
        val known = if (target == DriveDestination.Reconnect) folder?.email else accountName ?: store.pickerAccount()
        val visible = if (known != null) emptyList() else try {
            AccountManager.get(context).getAccountsByType(GOOGLE_ACCOUNT_TYPE).map { it.name }
        } catch (_: SecurityException) {
            emptyList()
        }
        when (val route = driveAccountRoute(known, visible)) {
            is DriveAccountRoute.Authorize -> authorize(route.name)
            DriveAccountRoute.Choose -> showAccounts()
        }
    }

    fun confirmFolder(selected: DriveFolder) {
        if (authorizing) return
        authorizing = true
        error = null
        scope.launch {
            try {
                store.saveSelection(selected)
                activate(selected)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = driveErrorMessage(failure)
            } finally {
                authorizing = false
            }
        }
    }

    LaunchedEffect(context) { DriveBackup.scheduleRecovery(context) }
    val picking = awaitingResult || authorizing || requestAccount || retryAuthorization
    val reviewing = reviewFolder
    val showingSettings = folder != null && !changingFolder && !enteringLink && reviewing == null
    val visibleError = error ?: if (showingSettings) recoveryError ?: backupError else null
    val canGoBack = reviewing != null || enteringLink || changingFolder
    fun goBack() {
        error = null
        when {
            reviewing != null -> reviewFolder = null
            enteringLink -> enteringLink = false
            changingFolder -> {
                changingFolder = false
                accountName = folder?.email
            }
            else -> onDismiss()
        }
    }
    Dialog(onDismissRequest = { if (!picking) goBack() }) {
        val focusManager = LocalFocusManager.current
        fun openFolderLink() {
            val id = driveFolderIdFromLink(folderLink)
            if (id == null) {
                error = "Paste a folder link copied from Google Drive."
            } else {
                focusManager.clearFocus()
                connect(DriveDestination.Folder, filter = id)
            }
        }
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    reviewing != null -> {
                        Text("Confirm backup folder", style = MaterialTheme.typography.headlineSmall)
                        DriveFolderDetails(reviewing)
                        Text("Narratr will back up audiobooks to this folder over Wi-Fi.")
                    }
                    enteringLink -> {
                        Text("Open a Drive folder link", style = MaterialTheme.typography.headlineSmall)
                        OutlinedTextField(
                            value = folderLink,
                            onValueChange = {
                                folderLink = it
                                error = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !picking,
                            label = { Text("Google Drive folder link") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = { openFolderLink() }),
                        )
                    }
                    showingSettings -> {
                        Text("Drive backups", style = MaterialTheme.typography.headlineSmall)
                        folder?.let { DriveFolderDetails(it) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (needsAuthorization) {
                                Button(onClick = { connect(DriveDestination.Reconnect) }, enabled = !picking) {
                                    Text("Reconnect")
                                }
                            }
                            TextButton(onClick = {
                                changingFolder = true
                                error = null
                            }, enabled = !picking) {
                                Text("Change folder")
                            }
                        }
                    }
                    else -> {
                        Text("Set up Drive backups", style = MaterialTheme.typography.headlineSmall)
                        accountName?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Button(onClick = { connect(DriveDestination.Folder) }, enabled = !picking) {
                            Text("Choose Drive folder")
                        }
                        TextButton(onClick = { connect(DriveDestination.DefaultFolder) }, enabled = !picking) {
                            Text("Set up $DEFAULT_DRIVE_FOLDER_NAME in My Drive")
                        }
                        TextButton(onClick = {
                            enteringLink = true
                            error = null
                        }, enabled = !picking) {
                            Text("Use a folder link")
                        }
                        TextButton(onClick = { showAccounts(switchOnly = true) }, enabled = !picking) {
                            Text("Switch account")
                        }
                    }
                }
                if (picking) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (showingSettings && recovering) {
                    Text("Checking Drive for audiobooks…", style = MaterialTheme.typography.bodySmall)
                } else if (showingSettings && running != null) {
                    val total = running.progress.getInt(TOTAL, 0)
                    val complete = running.progress.getInt(COMPLETE, 0)
                    if (total > 0) {
                        LinearProgressIndicator(progress = { complete.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                    }
                    Text("Backing up to Drive…", style = MaterialTheme.typography.bodySmall)
                } else if (showingSettings && visibleError == null) {
                    Text("Automatic on Wi-Fi", style = MaterialTheme.typography.bodySmall)
                }
                visibleError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = ::goBack, enabled = !picking) { Text(if (canGoBack) "Back" else "Close") }
                    if (reviewing != null) {
                        Button(onClick = { confirmFolder(reviewing) }, enabled = !picking) { Text("Use this folder") }
                    } else if (enteringLink) {
                        Button(onClick = ::openFolderLink, enabled = !picking && folderLink.isNotBlank()) {
                            Text("Open picker")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DriveFolderDetails(folder: DriveFolder) {
    Text(folder.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    folder.email?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

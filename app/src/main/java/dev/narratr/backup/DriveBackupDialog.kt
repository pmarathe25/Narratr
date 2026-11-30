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
import androidx.compose.material3.Button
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

private enum class DriveDestination { Folder, Reconnect }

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
    var requestAccount by rememberSaveable { mutableStateOf(false) }
    var retryAuthorization by rememberSaveable { mutableStateOf(false) }
    var selectGoogleAccount by rememberSaveable { mutableStateOf(false) }
    var awaitingResult by rememberSaveable { mutableStateOf(false) }
    var authorizing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val running = backupWork.firstOrNull { it.state == WorkInfo.State.RUNNING }
    val recovering = recoveryWork.any { it.state == WorkInfo.State.RUNNING }
    val recoveryResult = recoveryWork.maxByOrNull { it.outputData.getLong(FINISHED_AT, 0) }?.outputData
    val backupResult = backupWork.maxByOrNull { it.outputData.getLong(FINISHED_AT, 0) }?.outputData
    val recoveryError = recoveryResult?.getString(ERROR)?.takeUnless { recovering }
    val backupError = backupResult?.getString(ERROR)?.takeUnless { running != null }
    val visibleError = error ?: recoveryError ?: backupError
    val needsAuthorization = folder != null &&
        (recoveryError != null && recoveryResult?.getBoolean(RECONNECT, false) == true ||
            backupError != null && backupResult?.getBoolean(RECONNECT, false) == true)

    suspend fun select(result: AuthorizationResult) {
        val token = result.accessToken ?: throw DriveAuthorizationRequired()
        val previous = if (destination == DriveDestination.Reconnect) requireNotNull(folder) else null
        val id = when (destination) {
            DriveDestination.Reconnect -> requireNotNull(previous).id
            DriveDestination.Folder -> pickedFolderId ?: result.tokenResponseParams?.getString("picked_file_ids")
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
        error = null
        DriveBackup.scheduleRecovery(context, folderChanged = true)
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
                    pickFolder = destination == DriveDestination.Folder && pickedFolderId == null,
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

    LaunchedEffect(context) { DriveBackup.scheduleRecovery(context) }
    val picking = awaitingResult || authorizing || requestAccount || retryAuthorization
    Dialog(onDismissRequest = { if (!picking) onDismiss() }) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Drive backups", style = MaterialTheme.typography.headlineSmall)
                folder?.let { selected ->
                    Text(selected.name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
                val shownAccount = folder?.email ?: accountName
                shownAccount?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (needsAuthorization) {
                        Button(onClick = { connect(DriveDestination.Reconnect) }, enabled = !picking) { Text("Reconnect") }
                    }
                    if (folder == null) {
                        Button(onClick = { connect(DriveDestination.Folder) }, enabled = !picking) {
                            Text("Choose Drive folder")
                        }
                    } else {
                        TextButton(onClick = { connect(DriveDestination.Folder) }, enabled = !picking) { Text("Change folder") }
                    }
                    if (shownAccount != null || visibleError != null) {
                        TextButton(onClick = { connect(DriveDestination.Folder, switchAccount = true) }, enabled = !picking) {
                            Text("Switch account")
                        }
                    }
                }
                if (picking) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (recovering) {
                    Text("Checking Drive for audiobooks…", style = MaterialTheme.typography.bodySmall)
                } else if (running != null) {
                    val total = running.progress.getInt(TOTAL, 0)
                    val complete = running.progress.getInt(COMPLETE, 0)
                    if (total > 0) {
                        LinearProgressIndicator(progress = { complete.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                    }
                    Text("Backing up to Drive…", style = MaterialTheme.typography.bodySmall)
                } else if (folder != null && visibleError == null) {
                    Text("Automatic on Wi-Fi", style = MaterialTheme.typography.bodySmall)
                }
                visibleError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, enabled = !picking) { Text("Close") }
                }
            }
        }
    }
}

package dev.narratr.backup

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.auth.api.identity.AuthorizationResult
import dev.narratr.data.ProjectRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class BackupsTab { Backup, Restore }

internal sealed interface RestoreTransfer {
    val entry: DriveBackupEntry
    data class Downloading(override val entry: DriveBackupEntry, val progress: Float? = null) : RestoreTransfer
    data class Saving(override val entry: DriveBackupEntry) : RestoreTransfer
    data class Failed(override val entry: DriveBackupEntry, val message: String) : RestoreTransfer
    data class Finished(override val entry: DriveBackupEntry, val projectId: String) : RestoreTransfer
    data class Canceled(override val entry: DriveBackupEntry) : RestoreTransfer
}

internal class BackupsModel(app: Application, private val store: DriveBackupStore) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, DriveBackupStore(app))

    private val repository = ProjectRepository.open(app)
    val library = repository.observeProjects()

    var destination by mutableStateOf(store.selection())
        private set
    var source by mutableStateOf(store.restoreSource())
        private set
    var folderBusy by mutableStateOf(false)
        private set
    var backupError by mutableStateOf<String?>(null)
        private set
    var sourceError by mutableStateOf<String?>(null)
        private set

    var entries by mutableStateOf(emptyList<DriveBackupEntry>())
        private set
    var listing by mutableStateOf(false)
        private set
    var listError by mutableStateOf<String?>(null)
        private set
    private var listJob: Job? = null

    private val mutableTransfer = MutableStateFlow<RestoreTransfer?>(null)
    val transfer = mutableTransfer.asStateFlow()
    private var restoreJob: Job? = null

    fun folderError(tab: BackupsTab, message: String?) {
        if (tab == BackupsTab.Backup) backupError = message else sourceError = message
    }

    fun acceptFolder(tab: BackupsTab, result: AuthorizationResult) {
        if (folderBusy) return
        val id = result.tokenResponseParams?.getString("picked_file_ids")?.trim()
        val token = result.accessToken
        if (id.isNullOrBlank() || ',' in id || token.isNullOrBlank()) {
            folderError(tab, "Choose one Google Drive folder.")
            return
        }
        folderBusy = true
        folderError(tab, null)
        viewModelScope.launch {
            try {
                val folder = store.choose(id, token, forRestore = tab == BackupsTab.Restore)
                if (tab == BackupsTab.Backup) destination = folder
                updateSource()
                if (tab == BackupsTab.Backup) {
                    repository.listProjects().forEach { DriveBackup.enqueueAutomatic(getApplication(), it.id) }
                } else {
                    refresh()
                }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                folderError(tab, driveErrorMessage(failure))
            } finally {
                folderBusy = false
            }
        }
    }

    fun disconnect() {
        if (folderBusy) return
        folderBusy = true
        backupError = null
        viewModelScope.launch {
            try {
                store.disableAutomatic()
                destination = null
                updateSource()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                backupError = driveErrorMessage(failure)
            } finally {
                folderBusy = false
            }
        }
    }

    private fun updateSource() {
        val next = store.restoreSource()
        if (next == source) return
        listJob?.cancel()
        listing = false
        listError = null
        entries = emptyList()
        mutableTransfer.value = null
        source = next
    }

    fun refresh() {
        val folder = source ?: return
        listJob?.cancel()
        listJob = viewModelScope.launch {
            listing = true
            listError = null
            try {
                entries = store.list(folder)
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                listError = driveErrorMessage(failure)
            } finally {
                if (isActive) listing = false
            }
        }
    }

    fun restore(entry: DriveBackupEntry) {
        val folder = source ?: return
        if (restoreJob?.isActive == true) return
        mutableTransfer.value = RestoreTransfer.Downloading(entry)
        restoreJob = viewModelScope.launch {
            try {
                val id = store.restore(folder, entry.id,
                    onProgress = { mutableTransfer.value = RestoreTransfer.Downloading(entry, it) },
                    onCommitting = {
                        // Serialize the commit decision with the cancel button on the main thread.
                        withContext(Dispatchers.Main.immediate) { mutableTransfer.value = RestoreTransfer.Saving(entry) }
                    },
                )
                mutableTransfer.value = RestoreTransfer.Finished(entry, id)
            } catch (canceled: CancellationException) {
                mutableTransfer.value = RestoreTransfer.Canceled(entry)
                throw canceled
            } catch (failure: Exception) {
                mutableTransfer.value = RestoreTransfer.Failed(entry, driveErrorMessage(failure))
            }
        }
    }

    fun cancelRestore() {
        if (mutableTransfer.value is RestoreTransfer.Downloading) restoreJob?.cancel()
    }
}

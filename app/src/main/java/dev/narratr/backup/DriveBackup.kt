package dev.narratr.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object DriveBackup {
    fun enqueueAutomatic(context: Context, projectId: String) {
        try {
            enqueue(context.applicationContext, projectId)
        } catch (failure: RuntimeException) {
            // A scheduler failure must not turn a committed local edit into a failed operation.
            Log.w("DriveBackup", "Could not schedule an automatic backup", failure)
        }
    }

    internal fun backupWorkName(projectId: String, folder: DriveFolder): String =
        "drive-auto-${folder.account}-${folder.id}-$projectId"

    internal fun recoveryWorkName(folder: DriveFolder): String = "drive-recover-${folder.account}-${folder.id}"

    fun scheduleRecovery(context: Context, folderChanged: Boolean = false) {
        try {
            val folder = DriveBackupStore(context).selection() ?: return
            val input = workDataOf(RECOVER_LIBRARY to true, AUTOMATIC to true, FOLDER_ID to folder.id, ACCOUNT_ID to folder.account)
            val workManager = WorkManager.getInstance(context)
            val onDemand = OneTimeWorkRequestBuilder<DriveBackupWorker>()
                .setInputData(input).setConstraints(wifiConstraints())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build()
            workManager.enqueueUniqueWork(recoveryWorkName(folder),
                if (folderChanged) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, onDemand)
            val recurring = PeriodicWorkRequestBuilder<DriveBackupWorker>(15, TimeUnit.MINUTES)
                .setInputData(input).setConstraints(wifiConstraints()).setInitialDelay(15, TimeUnit.MINUTES).build()
            workManager.enqueueUniquePeriodicWork("drive-recover-periodic", ExistingPeriodicWorkPolicy.UPDATE, recurring)
        } catch (failure: RuntimeException) {
            Log.w("DriveBackup", "Could not schedule automatic recovery", failure)
        }
    }

    private fun enqueue(context: Context, projectId: String) {
        val folder = DriveBackupStore(context).selection() ?: return
        val work = OneTimeWorkRequestBuilder<DriveBackupWorker>()
            .setInputData(workDataOf(PROJECT_ID to projectId, AUTOMATIC to true, FOLDER_ID to folder.id, ACCOUNT_ID to folder.account))
            .setConstraints(wifiConstraints())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .setInitialDelay(10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(backupWorkName(projectId, folder), ExistingWorkPolicy.REPLACE, work)
    }

    private fun wifiConstraints(): Constraints = Constraints.Builder().setRequiredNetworkRequest(
        NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build(),
        NetworkType.UNMETERED,
    ).build()
}

class DriveBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val projectId = inputData.getString(PROJECT_ID)
        val recover = inputData.getBoolean(RECOVER_LIBRARY, false)
        val mutex = when {
            recover -> recoveryLock
            projectId != null -> projectLocks.getOrPut(projectId) { Mutex() }
            else -> return@withContext Result.failure()
        }
        val automatic = inputData.getBoolean(AUTOMATIC, false)
        mutex.withLock {
            val store = DriveBackupStore(applicationContext)
            val folder = store.selection() ?: return@withLock Result.success()
            if (folder.id != inputData.getString(FOLDER_ID) || folder.account != inputData.getString(ACCOUNT_ID)) {
                return@withLock Result.success()
            }
            val selectedNetwork = if (automatic) {
                val manager = applicationContext.getSystemService(ConnectivityManager::class.java)
                    ?: return@withLock Result.retry()
                val candidate = network ?: manager.activeNetwork ?: return@withLock Result.retry()
                val capabilities = manager.getNetworkCapabilities(candidate)
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) return@withLock Result.retry()
                candidate
            } else {
                network
            }
            try {
                if (recover) store.recoverMissing(folder, selectedNetwork)
                else store.publish(folder, requireNotNull(projectId), selectedNetwork) { complete, total ->
                    setProgress(workDataOf(COMPLETE to complete, TOTAL to total))
                }
                Result.success(workDataOf(FINISHED_AT to System.currentTimeMillis()))
            } catch (error: CancellationException) {
                throw error
            } catch (_: DriveSelectionChanged) {
                Result.success()
            } catch (error: DriveHttpException) {
                if (error.retryable) Result.retry() else failure(error)
            } catch (error: DriveBackupDataException) {
                failure(error)
            } catch (error: IOException) {
                Result.retry()
            } catch (error: ApiException) {
                if (error.statusCode == CommonStatusCodes.NETWORK_ERROR ||
                    error.statusCode == CommonStatusCodes.TIMEOUT ||
                    (error.statusCode == CommonStatusCodes.INTERNAL_ERROR && runAttemptCount < 2)
                ) Result.retry() else failure(error)
            } catch (error: Exception) {
                failure(error)
            }
        }
    }

    private fun failure(error: Exception): Result = Result.failure(
        workDataOf(ERROR to driveErrorMessage(error), FINISHED_AT to System.currentTimeMillis(),
            RECONNECT to (error is DriveAuthorizationRequired || error is ApiException &&
                error.statusCode == CommonStatusCodes.INTERNAL_ERROR)),
    )

    private companion object {
        val projectLocks = ConcurrentHashMap<String, Mutex>()
        val recoveryLock = Mutex()
    }
}

internal const val PROJECT_ID = "projectId"
private const val RECOVER_LIBRARY = "recoverLibrary"
internal const val FOLDER_ID = "folderId"
internal const val ACCOUNT_ID = "accountId"
internal const val AUTOMATIC = "automatic"
internal const val COMPLETE = "complete"
internal const val TOTAL = "total"
internal const val ERROR = "error"
internal const val RECONNECT = "reconnect"
internal const val FINISHED_AT = "finishedAt"

internal fun driveErrorMessage(error: Exception): String = when (error) {
    is DriveAuthorizationRequired, is DriveSelectionChanged, is DriveBackupDataException, is DriveHttpException ->
        error.message ?: "Google Drive is unavailable."
    is IOException -> "Could not connect to Drive or write the backup. Check your connection and available storage."
    is ApiException -> when (error.statusCode) {
        CommonStatusCodes.DEVELOPER_ERROR -> "Google OAuth is not configured for this app’s package and signing certificate (code 10)."
        CommonStatusCodes.API_NOT_CONNECTED -> "Google Play services is unavailable. Check that it is installed and up to date."
        CommonStatusCodes.INTERNAL_ERROR -> "Couldn’t authorize Drive (code 8)."
        CommonStatusCodes.NETWORK_ERROR, CommonStatusCodes.TIMEOUT -> "Could not reach Google. Check your connection and try again."
        else -> "Google Play services could not authorize Drive (code ${error.statusCode})."
    }
    else -> "Narratr could not complete the Drive operation."
}

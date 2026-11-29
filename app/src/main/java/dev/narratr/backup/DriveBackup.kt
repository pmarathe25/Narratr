package dev.narratr.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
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
            enqueue(context.applicationContext, projectId, automatic = true)
        } catch (failure: RuntimeException) {
            // A scheduler failure must not turn a committed local edit into a failed operation.
            Log.w("DriveBackup", "Could not schedule an automatic backup", failure)
        }
    }

    internal fun enqueueManual(context: Context, projectId: String) = enqueue(context, projectId, automatic = false)

    internal fun workName(projectId: String, folder: DriveFolder, automatic: Boolean): String {
        val kind = if (automatic) "auto" else "manual"
        return "drive-$kind-${folder.account}-${folder.id}-$projectId"
    }

    private fun enqueue(context: Context, projectId: String, automatic: Boolean) {
        val folder = DriveBackupStore(context).selection() ?: return
        val network = Constraints.Builder().apply {
            if (automatic) {
                setRequiredNetworkRequest(
                    NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    NetworkType.UNMETERED,
                )
            } else {
                setRequiredNetworkType(NetworkType.CONNECTED)
            }
        }.build()
        val work = OneTimeWorkRequestBuilder<DriveBackupWorker>()
            .setInputData(workDataOf(PROJECT_ID to projectId, AUTOMATIC to automatic, FOLDER_ID to folder.id, ACCOUNT_ID to folder.account))
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .apply { if (automatic) setInitialDelay(10, TimeUnit.SECONDS) }
            .build()
        val policy = if (automatic) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(workName(projectId, folder, automatic), policy, work)
    }
}

class DriveBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val projectId = inputData.getString(PROJECT_ID) ?: return@withContext Result.failure()
        val automatic = inputData.getBoolean(AUTOMATIC, false)
        val mutex = projectLocks.getOrPut(projectId) { Mutex() }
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
                store.publish(folder, projectId, selectedNetwork) { complete, total ->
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
        workDataOf(ERROR to driveErrorMessage(error), FINISHED_AT to System.currentTimeMillis()),
    )

    private companion object {
        val projectLocks = ConcurrentHashMap<String, Mutex>()
    }
}

internal const val PROJECT_ID = "projectId"
internal const val FOLDER_ID = "folderId"
internal const val ACCOUNT_ID = "accountId"
internal const val AUTOMATIC = "automatic"
internal const val COMPLETE = "complete"
internal const val TOTAL = "total"
internal const val ERROR = "error"
internal const val FINISHED_AT = "finishedAt"

internal fun driveErrorMessage(error: Exception): String = when (error) {
    is DriveAuthorizationRequired, is DriveSelectionChanged, is DriveBackupDataException, is DriveHttpException ->
        error.message ?: "Google Drive is unavailable."
    is IOException -> "Could not connect to Drive or write the backup. Check your connection and available storage."
    is ApiException -> when (error.statusCode) {
        CommonStatusCodes.DEVELOPER_ERROR -> "Google OAuth is not configured for this app’s package and signing certificate (code 10)."
        CommonStatusCodes.API_NOT_CONNECTED -> "Google Play services is unavailable. Check that it is installed and up to date."
        CommonStatusCodes.INTERNAL_ERROR -> "Google Play services couldn’t connect to Drive (code 8). Try again or use Switch account."
        CommonStatusCodes.NETWORK_ERROR, CommonStatusCodes.TIMEOUT -> "Could not reach Google. Check your connection and try again."
        else -> "Google Play services could not authorize Drive (code ${error.statusCode})."
    }
    else -> "Narratr could not complete the Drive operation."
}

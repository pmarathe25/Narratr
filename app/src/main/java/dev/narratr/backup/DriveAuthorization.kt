package dev.narratr.backup

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val DRIVE_FOLDER_MIME = "application/vnd.google-apps.folder"
private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"

internal class DriveAuthorization(context: Context) {
    private val client = Identity.getAuthorizationClient(context)

    suspend fun authorize(accountName: String?, pickFolder: Boolean): AuthorizationResult =
        client.authorize(driveRequest(accountName, pickFolder)).awaitResult()

    fun fromIntent(intent: Intent?): AuthorizationResult = client.getAuthorizationResultFromIntent(intent)

    suspend fun token(accountName: String): String = try {
        authorize(accountName, pickFolder = false).accessToken ?: throw DriveAuthorizationRequired()
    } catch (failure: ApiException) {
        if (failure.statusCode == CommonStatusCodes.SIGN_IN_REQUIRED || failure.statusCode == CommonStatusCodes.RESOLUTION_REQUIRED) {
            throw DriveAuthorizationRequired()
        }
        throw failure
    }

    suspend fun discardToken(token: String) {
        client.clearToken(ClearTokenRequest.builder().setToken(token).build()).awaitResult()
    }
}

internal const val GOOGLE_ACCOUNT_TYPE = "com.google"

internal fun chooseDriveAccount(current: String?): Intent = AccountManager.newChooseAccountIntent(
    current?.let { Account(it, GOOGLE_ACCOUNT_TYPE) }, null, arrayOf(GOOGLE_ACCOUNT_TYPE),
    null, null, null, null,
)

internal sealed interface DriveAccountRoute {
    data class Authorize(val name: String?) : DriveAccountRoute
    data object Choose : DriveAccountRoute
}

internal fun driveAccountRoute(saved: String?, visible: List<String>, switch: Boolean): DriveAccountRoute =
    when {
        switch -> DriveAccountRoute.Choose
        saved != null -> DriveAccountRoute.Authorize(saved)
        visible.size > 1 -> DriveAccountRoute.Choose
        // When Android hides device accounts, let Play services resolve its default during consent.
        else -> DriveAccountRoute.Authorize(visible.singleOrNull())
    }

internal fun driveRequest(accountName: String?, pickFolder: Boolean): AuthorizationRequest {
    return AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
        .setOptOutIncludingGrantedScopes(true)
        .apply {
            accountName?.let { setAccount(Account(it, GOOGLE_ACCOUNT_TYPE)) }
            if (pickFolder) {
                setPrompt(AuthorizationRequest.Prompt.CONSENT)
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true")
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION, "true")
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES, DRIVE_FOLDER_MIME)
            }
        }.build()
}

internal class DriveAuthorizationRequired : Exception("Reconnect your Google account to resume Drive backups.")

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        when {
            task.isCanceled -> continuation.cancel()
            task.isSuccessful -> continuation.resume(task.result)
            else -> continuation.resumeWithException(task.exception ?: DriveAuthorizationRequired())
        }
    }
}

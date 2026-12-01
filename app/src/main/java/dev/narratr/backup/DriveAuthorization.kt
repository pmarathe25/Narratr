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
import java.net.URI
import java.net.URISyntaxException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val DRIVE_FOLDER_MIME = "application/vnd.google-apps.folder"
private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
private val driveFolderPath = Regex("/drive/(?:u/[0-9]+/)?folders/([A-Za-z0-9_-]+)/?")

internal fun driveFolderIdFromLink(link: String): String? {
    val uri = try {
        URI(link.trim())
    } catch (_: URISyntaxException) {
        return null
    }
    if (!"https".equals(uri.scheme, ignoreCase = true) || !"drive.google.com".equals(uri.host, ignoreCase = true) ||
        uri.rawUserInfo != null || uri.port != -1
    ) return null
    return driveFolderPath.matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1)
}

internal class DriveAuthorization(context: Context) {
    private val client = Identity.getAuthorizationClient(context)

    suspend fun authorize(
        accountName: String?, pickFolder: Boolean, selectAccount: Boolean = false, folderFilter: String? = null,
    ): AuthorizationResult = client.authorize(driveRequest(accountName, pickFolder, selectAccount, folderFilter)).awaitResult()

    fun fromIntent(intent: Intent?): AuthorizationResult = client.getAuthorizationResultFromIntent(intent)

    suspend fun token(accountName: String): String = driveToken(accountName) { authorize(it, pickFolder = false) }

    suspend fun discardToken(token: String) {
        client.clearToken(ClearTokenRequest.builder().setToken(token).build()).awaitResult()
    }
}

internal suspend fun driveToken(accountName: String, authorize: suspend (String?) -> AuthorizationResult): String = try {
    val result = try {
        authorize(accountName)
    } catch (failure: ApiException) {
        if (!failure.canRetryDriveAccount()) throw failure
        // The store verifies the token's Drive identity before using either result.
        authorize(null)
    }
    result.accessToken?.takeUnless { result.hasResolution() } ?: throw DriveAuthorizationRequired()
} catch (failure: ApiException) {
    when (failure.statusCode) {
        CommonStatusCodes.SIGN_IN_REQUIRED, CommonStatusCodes.RESOLUTION_REQUIRED,
        CommonStatusCodes.INVALID_ACCOUNT -> throw DriveAuthorizationRequired()
        else -> throw failure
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

internal fun driveAccountRoute(saved: String?, visible: List<String>): DriveAccountRoute =
    when {
        saved != null -> DriveAccountRoute.Authorize(saved)
        visible.size > 1 -> DriveAccountRoute.Choose
        // When Android hides device accounts, let Play services resolve its default during consent.
        else -> DriveAccountRoute.Authorize(visible.singleOrNull())
    }

internal fun driveRequest(
    accountName: String?, pickFolder: Boolean, selectAccount: Boolean = false, folderFilter: String? = null,
): AuthorizationRequest {
    return AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
        .setOptOutIncludingGrantedScopes(true)
        .apply {
            if (!selectAccount && accountName != null) setAccount(Account(accountName, GOOGLE_ACCOUNT_TYPE))
            val accountPrompt = if (selectAccount) AuthorizationRequest.Prompt.SELECT_ACCOUNT else AuthorizationRequest.Prompt.NOT_SET
            if (pickFolder) {
                setPrompt(AuthorizationRequest.Prompt.CONSENT or accountPrompt)
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true")
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION, "true")
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES, DRIVE_FOLDER_MIME)
                if (folderFilter != null) {
                    addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_FILE_IDS, folderFilter)
                }
            } else if (selectAccount) {
                setPrompt(accountPrompt)
            }
        }.build()
}

internal fun ApiException.canRetryDriveAccount(): Boolean =
    statusCode == CommonStatusCodes.INTERNAL_ERROR || statusCode == CommonStatusCodes.INVALID_ACCOUNT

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

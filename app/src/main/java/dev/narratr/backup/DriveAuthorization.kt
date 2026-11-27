package dev.narratr.backup

import android.accounts.Account
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val DRIVE_FOLDER_MIME = "application/vnd.google-apps.folder"
private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"

internal class DriveAuthorization(context: Context) {
    private val client = Identity.getAuthorizationClient(context)

    suspend fun pickFolder(): AuthorizationResult = client.authorize(
        request()
            .setPrompt(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT)
            .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true")
            .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION, "true")
            .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES, DRIVE_FOLDER_MIME)
            .build(),
    ).awaitResult()

    fun fromIntent(intent: Intent?): AuthorizationResult = client.getAuthorizationResultFromIntent(intent)

    suspend fun token(accountEmail: String?): String {
        val builder = request()
        accountEmail?.let { builder.setAccount(Account(it, "com.google")) }
        val result = client.authorize(builder.build()).awaitResult()
        return result.accessToken ?: throw DriveAuthorizationRequired()
    }

    suspend fun discardToken(token: String) {
        client.clearToken(ClearTokenRequest.builder().setToken(token).build()).awaitResult()
    }

    private fun request(): AuthorizationRequest.Builder = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
        .setOptOutIncludingGrantedScopes(true)
}

internal class DriveAuthorizationRequired : Exception("Reconnect your Google Drive folder to continue.")

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        when {
            task.isCanceled -> continuation.cancel()
            task.isSuccessful -> continuation.resume(task.result)
            else -> continuation.resumeWithException(task.exception ?: DriveAuthorizationRequired())
        }
    }
}

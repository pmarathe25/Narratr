package dev.narratr.backup

import android.net.Network
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal data class DriveFile(
    val id: String,
    val name: String,
    val mimeType: String,
    val modifiedTime: String,
    val byteCount: Long,
    val sha256: String?,
    val canAddChildren: Boolean,
    val properties: Map<String, String>,
)

internal data class DriveAccount(val permissionId: String, val email: String?)

internal class DriveHttpException(val status: Int, private val response: String) : IOException(
    when (status) {
        403, 404 -> "Google Drive could not access the selected folder or a backup file."
        else -> "Google Drive returned an error ($status)."
    },
) {
    val retryable: Boolean get() = status == 408 || status == 429 || status >= 500 ||
        (status == 403 && (response.contains("rateLimitExceeded", ignoreCase = true) ||
            response.contains("userRateLimitExceeded", ignoreCase = true)))
}

internal class DriveClient(
    initialToken: String,
    private val refreshToken: (suspend (String) -> String)? = null,
    private val network: Network? = null,
    private val openConnection: ((URL) -> HttpURLConnection)? = null,
) {
    private var token = initialToken

    suspend fun account(): DriveAccount {
        val user = json(url(DRIVE, "about", "fields" to "user(permissionId,emailAddress)")).getJSONObject("user")
        return DriveAccount(user.getString("permissionId"), user.optString("emailAddress").ifBlank { null })
    }

    suspend fun metadata(id: String): DriveFile? = request(
        url(DRIVE, "files/${Uri.encode(id)}", "fields" to FILE_FIELDS, "supportsAllDrives" to "true"),
        accepted = setOf(200, 404),
    ) { connection, status -> if (status == 404) null else connection.readJson().toDriveFile() }

    suspend fun files(folder: String, vararg properties: Pair<String, String>): List<DriveFile> {
        val filters = properties.joinToString("") { (key, value) ->
            " and appProperties has { key='${queryLiteral(key)}' and value='${queryLiteral(value)}' }"
        }
        val query = "'${queryLiteral(folder)}' in parents and trashed=false$filters"
        val result = mutableListOf<DriveFile>()
        var pageToken: String? = null
        do {
            val page = json(url(
                DRIVE, "files", "q" to query, "fields" to "nextPageToken,files($FILE_FIELDS)",
                "pageSize" to "1000", "pageToken" to pageToken, "spaces" to "drive",
                "supportsAllDrives" to "true", "includeItemsFromAllDrives" to "true",
            ))
            val files = page.optJSONArray("files") ?: JSONArray()
            for (index in 0 until files.length()) result += files.getJSONObject(index).toDriveFile()
            pageToken = page.optString("nextPageToken").ifBlank { null }
        } while (pageToken != null)
        return result
    }

    suspend fun generateId(): String = json(
        url(DRIVE, "files/generateIds", "count" to "1", "space" to "drive"),
    ).getJSONArray("ids").getString(0)

    // A reserved ID makes retries idempotent if Drive commits a file before we see the response.
    suspend fun startUpload(
        folder: String,
        fileId: String,
        name: String,
        mime: String,
        bytes: Long,
        properties: Map<String, String>,
    ): String? {
        val metadata = JSONObject().apply {
            put("id", fileId)
            put("name", name)
            put("mimeType", mime)
            put("parents", JSONArray().put(folder))
            put("appProperties", JSONObject(properties))
        }.toString().encodeToByteArray()
        return request(
            url(UPLOAD, "files", "uploadType" to "resumable", "fields" to FILE_FIELDS, "supportsAllDrives" to "true"),
            method = "POST",
            headers = mapOf("Content-Type" to "application/json; charset=UTF-8",
                "X-Upload-Content-Type" to mime, "X-Upload-Content-Length" to bytes.toString()),
            payload = metadata,
            accepted = setOf(200, 201, 409),
        ) { connection, status ->
            if (status == 409) null else connection.getHeaderField("Location")
                ?: throw IOException("Drive did not return an upload session.")
        }
    }

    sealed interface UploadProgress {
        data class Complete(val file: DriveFile) : UploadProgress
        data class Partial(val offset: Long) : UploadProgress
        data object Expired : UploadProgress
    }

    suspend fun probe(session: String, total: Long): UploadProgress = uploadRequest(
        session, "bytes */$total", byteArrayOf(),
    )

    suspend fun upload(
        session: String,
        file: File,
        total: Long,
        start: Long,
        beforeBlock: suspend () -> Unit,
    ): UploadProgress {
        var offset = start
        RandomAccessFile(file, "r").use { source ->
            val buffer = ByteArray(UPLOAD_BLOCK)
            while (offset < total) {
                beforeBlock()
                val count = minOf(buffer.size.toLong(), total - offset).toInt()
                source.seek(offset)
                source.readFully(buffer, 0, count)
                when (val progress = uploadRequest(
                    session, "bytes $offset-${offset + count - 1}/$total",
                    if (count == buffer.size) buffer else buffer.copyOf(count),
                )) {
                    is UploadProgress.Partial -> {
                        if (progress.offset <= offset || progress.offset > offset + count) {
                            throw IOException("Drive returned an invalid upload offset.")
                        }
                        offset = progress.offset
                    }
                    else -> return progress
                }
            }
        }
        throw IOException("Drive did not confirm the uploaded file.")
    }

    private suspend fun uploadRequest(session: String, contentRange: String, bytes: ByteArray): UploadProgress {
        val endpoint = URL(session)
        check(endpoint.protocol == "https" && endpoint.host == "www.googleapis.com") {
            "Drive returned an invalid upload URL."
        }
        return request(
            session, method = "PUT", headers = mapOf("Content-Range" to contentRange), payload = bytes,
            accepted = setOf(200, 201, 308, 404, 410),
        ) { connection, status ->
            when (status) {
                404, 410 -> UploadProgress.Expired
                308 -> {
                    val range = connection.getHeaderField("Range")
                    val offset = if (range == null) 0L else {
                        RANGE.matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()?.plus(1)
                            ?: throw IOException("Drive returned an invalid upload range.")
                    }
                    UploadProgress.Partial(offset)
                }
                else -> UploadProgress.Complete(connection.readJson().toDriveFile())
            }
        }
    }

    suspend fun download(id: String, consumer: suspend (InputStream) -> Unit) {
        request(url(DRIVE, "files/${Uri.encode(id)}", "alt" to "media", "supportsAllDrives" to "true")) { connection, _ ->
            connection.inputStream.use { consumer(it) }
        }
    }

    private suspend fun json(url: String): JSONObject = request(url) { connection, _ -> connection.readJson() }

    private suspend fun <T> request(
        endpoint: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        payload: ByteArray? = null,
        accepted: Set<Int> = setOf(200),
        read: suspend (HttpURLConnection, Int) -> T,
    ): T {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            val url = URL(endpoint)
            val connection = openConnection?.invoke(url)
                ?: (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            val thrown = try {
                connection.requestMethod = method
                connection.connectTimeout = 20_000
                connection.readTimeout = 30_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Authorization", "Bearer $token")
                headers.forEach(connection::setRequestProperty)
                if (payload != null) {
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(payload.size)
                    connection.outputStream.use { it.write(payload) }
                }
                val status = connection.responseCode
                if (status in accepted) return read(connection, status)
                val buffer = ByteArray(4096)
                val response = connection.errorStream?.use { stream ->
                    val count = stream.read(buffer)
                    if (count > 0) buffer.decodeToString(endIndex = count) else ""
                }.orEmpty()
                DriveHttpException(status, response)
            } finally {
                connection.disconnect()
            }
            if (thrown.status == 401 && attempt == 0 && refreshToken != null) token = refreshToken.invoke(token)
            else throw thrown
        }
        error("Unreachable HTTP retry state")
    }

    private fun HttpURLConnection.readJson(): JSONObject =
        inputStream.bufferedReader().use { JSONObject(it.readText()) }

    private fun JSONObject.toDriveFile(): DriveFile {
        val appProperties = optJSONObject("appProperties") ?: JSONObject()
        return DriveFile(
            id = getString("id"), name = optString("name"), mimeType = optString("mimeType"),
            modifiedTime = optString("modifiedTime"), byteCount = optLong("size", -1L),
            sha256 = optString("sha256Checksum").ifBlank { null },
            canAddChildren = optJSONObject("capabilities")?.optBoolean("canAddChildren") == true,
            properties = appProperties.keys().asSequence().associateWith(appProperties::getString),
        )
    }

    private fun url(base: String, path: String, vararg query: Pair<String, String?>): String {
        val builder = Uri.parse("$base/$path").buildUpon()
        query.forEach { (key, value) -> if (value != null) builder.appendQueryParameter(key, value) }
        return builder.build().toString()
    }

    private fun queryLiteral(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")

    private companion object {
        const val DRIVE = "https://www.googleapis.com/drive/v3"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        const val FILE_FIELDS = "id,name,mimeType,modifiedTime,size,sha256Checksum,appProperties,capabilities(canAddChildren)"
        const val UPLOAD_BLOCK = 1024 * 1024
        val RANGE = Regex("bytes=0-([0-9]+)")
    }
}

internal fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")
internal fun ByteArray.hexDigest(): String = joinToString("") { "%02x".format(it) }

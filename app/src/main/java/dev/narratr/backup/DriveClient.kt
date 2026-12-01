package dev.narratr.backup

import android.net.Network
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
    val parents: Set<String>,
    val trashed: Boolean,
)

internal data class DriveAccount(val id: String, val email: String?)

internal class DriveHttpException(val status: Int, private val response: String) : IOException(
    when (status) {
        403 -> if ("accessNotConfigured" in response || "SERVICE_DISABLED" in response) {
            "The Google Drive API is disabled for this build’s Google Cloud project."
        } else "Google Drive could not access the selected folder or a backup file."
        404 -> "Google Drive could not find the selected folder or backup file."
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
    private val uploadBuffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(UPLOAD_BLOCK) }

    suspend fun account(): DriveAccount {
        val user = json(url(DRIVE, "about", "fields" to "user(permissionId,emailAddress)")).getJSONObject("user")
        val email = if (user.isNull("emailAddress")) null else user.getString("emailAddress").takeIf { it.isNotBlank() }
        return DriveAccount(user.getString("permissionId"), email)
    }

    suspend fun metadata(id: String): DriveFile? = request(
        url(DRIVE, "files/${Uri.encode(id)}", "fields" to "$FILE_FIELDS,parents,trashed", "supportsAllDrives" to "true"),
        accepted = setOf(200, 404),
    ) { connection, status -> if (status == 404) null else connection.readJson().toDriveFile() }

    fun files(folder: String?, vararg properties: Pair<String, String>): Flow<DriveFile> = flow {
        val filters = properties.joinToString("") { (key, value) ->
            " and appProperties has { key='${queryLiteral(key)}' and value='${queryLiteral(value)}' }"
        }
        val parent = folder?.let { "'${queryLiteral(it)}' in parents and " }.orEmpty()
        val query = "${parent}trashed=false$filters"
        var pageToken: String? = null
        do {
            val page = json(url(
                DRIVE, "files", "q" to query, "fields" to "nextPageToken,files($FILE_FIELDS)",
                "pageSize" to "1000", "pageToken" to pageToken, "spaces" to "drive",
                "supportsAllDrives" to "true", "includeItemsFromAllDrives" to "true",
            ))
            val files = page.optJSONArray("files") ?: JSONArray()
            for (index in 0 until files.length()) emit(files.getJSONObject(index).toDriveFile())
            pageToken = page.optString("nextPageToken").ifBlank { null }
        } while (pageToken != null)
    }

    suspend fun createFolder(name: String, property: Pair<String, String>): DriveFile {
        val metadata = JSONObject()
            .put("name", name)
            .put("mimeType", DRIVE_FOLDER_MIME)
            .put("appProperties", JSONObject(mapOf(property)))
        return request(
            url(DRIVE, "files", "fields" to "$FILE_FIELDS,trashed"),
            method = "POST",
            headers = mapOf("Content-Type" to "application/json; charset=UTF-8"),
            payload = metadata.toString().encodeToByteArray(),
            accepted = setOf(200, 201),
        ) { connection, _ -> connection.readJson().toDriveFile() }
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
        update: Boolean,
    ): String? {
        val metadata = JSONObject().apply {
            if (!update) {
                put("id", fileId)
                put("parents", JSONArray().put(folder))
            }
            put("name", name)
            put("mimeType", mime)
            put("appProperties", JSONObject(properties))
        }.toString().encodeToByteArray()
        return request(
            url(UPLOAD, if (update) "files/${Uri.encode(fileId)}" else "files", "uploadType" to "resumable",
                "fields" to FILE_FIELDS, "supportsAllDrives" to "true"),
            method = if (update) "PATCH" else "POST",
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

    suspend fun upload(session: String, file: File, total: Long, start: Long): UploadProgress {
        var offset = start
        RandomAccessFile(file, "r").use { source ->
            val buffer = uploadBuffer
            source.seek(start)
            while (offset < total) {
                val count = minOf(buffer.size.toLong(), total - offset).toInt()
                source.readFully(buffer, 0, count)
                when (val progress = uploadRequest(
                    session, "bytes $offset-${offset + count - 1}/$total", buffer, count,
                )) {
                    is UploadProgress.Partial -> {
                        if (progress.offset <= offset || progress.offset > offset + count) {
                            throw IOException("Drive returned an invalid upload offset.")
                        }
                        if (progress.offset != offset + count) source.seek(progress.offset)
                        offset = progress.offset
                    }
                    else -> return progress
                }
            }
        }
        throw IOException("Drive did not confirm the uploaded file.")
    }

    private suspend fun uploadRequest(
        session: String,
        contentRange: String,
        bytes: ByteArray,
        count: Int = bytes.size,
    ): UploadProgress {
        val endpoint = URL(session)
        check(endpoint.protocol == "https" && endpoint.host == "www.googleapis.com") {
            "Drive returned an invalid upload URL."
        }
        return request(
            session, method = "PUT", headers = mapOf("Content-Range" to contentRange), payload = bytes, payloadSize = count,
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

    suspend fun <T> download(id: String, consumer: suspend (InputStream) -> T): T =
        request(url(DRIVE, "files/${Uri.encode(id)}", "alt" to "media", "supportsAllDrives" to "true")) { connection, _ ->
            connection.inputStream.use { consumer(it) }
        }

    private suspend fun json(url: String): JSONObject = request(url) { connection, _ -> connection.readJson() }

    private suspend fun <T> request(
        endpoint: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        payload: ByteArray? = null,
        payloadSize: Int = payload?.size ?: 0,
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
                    connection.setFixedLengthStreamingMode(payloadSize)
                    connection.outputStream.use { it.write(payload, 0, payloadSize) }
                }
                val status = connection.responseCode
                if (status in accepted) return read(connection, status)
                val buffer = ByteArray(4096)
                val response = connection.errorStream?.use { stream ->
                    var size = 0
                    while (size < buffer.size) {
                        val count = stream.read(buffer, size, buffer.size - size)
                        if (count < 0) break
                        size += count
                    }
                    buffer.decodeToString(endIndex = size)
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
            parents = optJSONArray("parents")?.let { array ->
                (0 until array.length()).mapTo(mutableSetOf(), array::getString)
            }.orEmpty(),
            trashed = optBoolean("trashed"),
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
internal fun ByteArray.hexDigest(): String {
    val digits = "0123456789abcdef"
    return String(CharArray(size * 2).also { hex ->
        for (index in indices) {
            val byte = this[index].toInt() and 0xff
            hex[index * 2] = digits[byte ushr 4]
            hex[index * 2 + 1] = digits[byte and 0x0f]
        }
    })
}

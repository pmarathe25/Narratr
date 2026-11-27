package dev.narratr.backup

import android.content.Context
import android.net.Network
import android.util.AtomicFile
import dev.narratr.data.ProjectRepository
import dev.narratr.data.ProjectSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.UUID

@Serializable
internal data class DriveFolder(val id: String, val name: String, val account: String, val email: String?)

internal data class DriveBackupEntry(val id: String, val name: String, val modifiedAt: Instant)

internal class DriveBackupStore(
    private val context: Context,
    private val openConnection: ((URL) -> HttpURLConnection)? = null,
    private val tokenProvider: suspend (String?) -> String = { DriveAuthorization(context).token(it) },
) {
    private val preferences = context.getSharedPreferences("drive-backup", Context.MODE_PRIVATE)
    private val authorization by lazy { DriveAuthorization(context) }

    // Keep the original destination key so existing automatic-backup configurations survive updates.
    fun selection(): DriveFolder? = savedFolder("folder")

    fun restoreSource(): DriveFolder? = savedFolder("restoreFolder") ?: selection()

    private fun savedFolder(key: String): DriveFolder? =
        preferences.getString(key, null)?.let { json.decodeFromString(it) }

    suspend fun choose(id: String, token: String, forRestore: Boolean = false): DriveFolder = withContext(Dispatchers.IO) {
        val drive = DriveClient(token, openConnection = openConnection)
        val account = drive.account()
        val selected = drive.metadata(id)
        if (selected?.mimeType != DRIVE_FOLDER_MIME) throw DriveBackupDataException("Choose a Google Drive folder.")
        if (!forRestore && !selected.canAddChildren) {
            throw DriveBackupDataException("Choose a Drive folder you can add files to.")
        }
        val folder = DriveFolder(id, selected.name, account.permissionId, account.email)
        val key = if (forRestore) "restoreFolder" else "folder"
        if (!preferences.edit().putString(key, json.encodeToString(folder)).commit()) {
            throw IOException("Could not save the selected Drive folder.")
        }
        folder
    }

    suspend fun disableAutomatic() = withContext(Dispatchers.IO) {
        val edit = preferences.edit()
        if (!preferences.contains("restoreFolder")) {
            preferences.getString("folder", null)?.let { edit.putString("restoreFolder", it) }
        }
        if (!edit.remove("folder").commit()) throw IOException("Could not update automatic backup settings.")
    }

    suspend fun list(folder: DriveFolder): List<DriveBackupEntry> = withContext(Dispatchers.IO) {
        val drive = connect(folder)
        if (drive.metadata(folder.id)?.mimeType != DRIVE_FOLDER_MIME) throw DriveAuthorizationRequired()
        drive.files(folder.id, KIND to SNAPSHOT).mapNotNull { file ->
            val modified = runCatching { Instant.parse(file.modifiedTime) }.getOrNull() ?: return@mapNotNull null
            DriveBackupEntry(file.id, file.name.removeSuffix(SNAPSHOT_SUFFIX), modified)
        }.sortedByDescending { it.modifiedAt }
    }

    suspend fun restore(
        folder: DriveFolder,
        id: String,
        onProgress: (Float) -> Unit = {},
        onCommitting: suspend () -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val drive = connect(folder)
        val file = drive.files(folder.id, KIND to SNAPSHOT).find { it.id == id }
            ?: throw DriveBackupDataException("This backup is no longer in the selected folder.")
        if (file.byteCount !in 1..MAX_MANIFEST_BYTES) throw DriveBackupDataException("This backup manifest is invalid.")
        val bytes = ByteArray(file.byteCount.toInt())
        drive.download(id) { input ->
            var offset = 0
            while (offset < bytes.size) {
                currentCoroutineContext().ensureActive()
                val count = input.read(bytes, offset, bytes.size - offset)
                if (count < 0) throw DriveBackupDataException("The backup manifest is incomplete.")
                offset += count
            }
            if (input.read() != -1) throw DriveBackupDataException("The backup manifest size changed.")
        }
        if (file.sha256 != null && digest(bytes) != file.sha256) {
            throw DriveBackupDataException("The backup manifest could not be verified.")
        }
        val manifest = json.decodeFromString<BackupManifest>(bytes.decodeToString())
        if (manifest.version != FORMAT_VERSION) throw DriveBackupDataException("This backup needs a newer version of Narratr.")
        val chunkSizes = chunkSizes(manifest.project)
        if (chunkSizes.keys != manifest.audio.keys) throw DriveBackupDataException("The backup audio list is incomplete.")
        val availableAudio = drive.files(folder.id, KIND to AUDIO, PROJECT to manifest.project.id).associateBy { it.id }
        for ((path, audio) in manifest.audio) {
            val remote = availableAudio[audio.id]
            if (audio.bytes != chunkSizes.getValue(path) || !SHA256.matches(audio.sha256) ||
                remote?.byteCount != audio.bytes || remote.properties[CHECKSUM] != audio.sha256
            ) throw DriveBackupDataException("A backup audio file is missing or invalid.")
        }

        val relativeDir = "takes/restored-${UUID.randomUUID()}"
        val directory = File(context.filesDir, relativeDir)
        if (!directory.mkdirs()) throw IOException("Could not create storage for the restored project.")
        var committed = false
        try {
            val paths = mutableMapOf<String, String>()
            val expectedBytes = chunkSizes.values.sumOf { it.toDouble() }
            var downloaded = 0.0
            var lastPercent = -1
            onProgress(0f)
            for ((index, path) in chunkSizes.keys.withIndex()) {
                currentCoroutineContext().ensureActive()
                val audio = manifest.audio.getValue(path)
                val name = "chunk-$index.pcm"
                val target = File(directory, name)
                val hash = sha256()
                var total = 0L
                drive.download(audio.id) { input ->
                    target.outputStream().use { fileOutput ->
                        val output = fileOutput.buffered()
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > audio.bytes) throw DriveBackupDataException("A backup audio file changed size.")
                            output.write(buffer, 0, count)
                            hash.update(buffer, 0, count)
                            downloaded += count
                            val percent = (100.0 * downloaded / expectedBytes).toInt()
                            if (percent > lastPercent) {
                                lastPercent = percent
                                onProgress(percent / 100f)
                            }
                        }
                        output.flush()
                        fileOutput.fd.sync()
                    }
                }
                if (total != audio.bytes || hash.digest().hexDigest() != audio.sha256) {
                    throw DriveBackupDataException("A backup audio file could not be verified.")
                }
                paths[path] = "$relativeDir/$name"
            }
            val source = manifest.project
            val copy = source.copy(takes = source.takes.map { take ->
                take.copy(chunks = take.chunks.map { chunk -> chunk.copy(relativePath = paths.getValue(chunk.relativePath)) })
            })
            onCommitting()
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val result = ProjectRepository.open(context).restoreProject(copy, title = "${copy.title} (restored)")
                committed = true
                result.id
            }
        } finally {
            if (!committed) directory.deleteRecursively()
        }
    }

    suspend fun publish(
        folder: DriveFolder,
        projectId: String,
        network: Network?,
        report: suspend (Int, Int) -> Unit,
    ) {
        verifyFolder(folder)
        val drive = connect(folder, network)
        val repository = ProjectRepository.open(context)
        var current = repository.getProject(projectId) ?: return
        val directory = File(context.noBackupFilesDir, "drive/${digest("${folder.account}/${folder.id}/$projectId".encodeToByteArray())}")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create the backup journal.")
        val journal = UploadJournal(directory)
        val published = drive.files(folder.id, KIND to SNAPSHOT, PROJECT to projectId)
            .mapNotNull { it.properties[KEY] }.toMutableSet()
        var project = journal.plan() ?: current
        snapshot@ while (true) {
            val key = digest(json.encodeToString(project).encodeToByteArray())
            if (key !in published) {
                journal.savePlan(project)
                val chunks = chunkSizes(project)
                val remoteAudio = drive.files(folder.id, KIND to AUDIO, PROJECT to projectId)
                    .mapNotNull { file -> file.properties[KEY]?.let { it to file } }.toMap()
                val audio = linkedMapOf<String, BackupAudio>()
                report(0, chunks.size)
                for ((path, bytes) in chunks) {
                    verifyFolder(folder)
                    val audioKey = digest("$path:$bytes".encodeToByteArray())
                    val present = remoteAudio[audioKey]
                    val existingChecksum = present?.properties?.get(CHECKSUM)
                    if (present != null && present.byteCount == bytes && existingChecksum != null &&
                        SHA256.matches(existingChecksum) && (present.sha256 == null || present.sha256 == existingChecksum)
                    ) {
                        audio[path] = BackupAudio(present.id, bytes, existingChecksum)
                    } else {
                        val file = localMedia(path)
                        if (!file.isFile || file.length() != bytes) {
                            val latest = repository.getProject(projectId) ?: return
                            if (chunkSizes(latest)[path] != bytes) {
                                // The narrator can discard a take while an older snapshot waits for Wi-Fi.
                                journal.clear()
                                current = latest
                                project = latest
                                continue@snapshot
                            }
                            throw DriveBackupDataException("A project's audio file is missing or incomplete.")
                        }
                        val checksum = hashFile(file)
                        val uploaded = upload(
                            drive, journal, folder, file, "$audioKey.pcm", "application/octet-stream",
                            mapOf(KIND to AUDIO, PROJECT to projectId, KEY to audioKey, CHECKSUM to checksum),
                            checksum,
                        )
                        audio[path] = BackupAudio(uploaded.id, bytes, checksum)
                    }
                    if (audio.size == chunks.size || audio.size % 10 == 0) report(audio.size, chunks.size)
                }

                val manifest = json.encodeToString(BackupManifest(FORMAT_VERSION, project, audio)).encodeToByteArray()
                if (manifest.size.toLong() > MAX_MANIFEST_BYTES) throw DriveBackupDataException("This project has too much edit history for a single Drive backup.")
                val localManifest = File(directory, "manifest.json")
                localManifest.writeBytes(manifest)
                val name = project.title.take(150).ifBlank { "Untitled audiobook" } + SNAPSHOT_SUFFIX
                // The manifest is the sole publication marker. Uploads in progress never appear in the restore list.
                upload(drive, journal, folder, localManifest, name, "application/json",
                    mapOf(KIND to SNAPSHOT, PROJECT to projectId, KEY to key), digest(manifest))
                published += key
            }
            journal.clear()
            if (project == current) return
            project = current
        }
    }

    private suspend fun connect(folder: DriveFolder, network: Network? = null): DriveClient {
        currentCoroutineContext().ensureActive()
        val drive = DriveClient(tokenProvider(folder.email), refreshToken = { token ->
            authorization.discardToken(token)
            tokenProvider(folder.email)
        }, network = network, openConnection = openConnection)
        if (drive.account().permissionId != folder.account) throw DriveAuthorizationRequired()
        return drive
    }

    private suspend fun verifyFolder(folder: DriveFolder) {
        currentCoroutineContext().ensureActive()
        if (selection() != folder) throw DriveSelectionChanged()
    }

    private suspend fun upload(
        drive: DriveClient,
        journal: UploadJournal,
        folder: DriveFolder,
        file: File,
        name: String,
        mime: String,
        properties: Map<String, String>,
        checksum: String,
    ): DriveFile {
        val key = properties.getValue(KEY)
        val bytes = file.length()
        var attempt = journal.ticket()?.takeIf { it.key == key }
            ?: UploadTicket(key, drive.generateId(), null).also(journal::saveTicket)
        repeat(2) {
            verifyFolder(folder)
            val session = attempt.session
            val status = if (session != null) {
                when (val progress = drive.probe(session, bytes)) {
                    is DriveClient.UploadProgress.Partial -> drive.upload(session, file, bytes, progress.offset) { verifyFolder(folder) }
                    else -> progress
                }
            } else {
                val started = drive.startUpload(folder.id, attempt.id, name, mime, bytes, properties)
                if (started == null) {
                    val existing = drive.metadata(attempt.id) ?: throw IOException("Drive is still finalizing the upload.")
                    DriveClient.UploadProgress.Complete(existing)
                } else {
                    attempt = attempt.copy(session = started)
                    journal.saveTicket(attempt)
                    drive.upload(started, file, bytes, 0) { verifyFolder(folder) }
                }
            }
            when (status) {
                is DriveClient.UploadProgress.Complete -> {
                    val remote = status.file
                    if (remote.id != attempt.id || remote.byteCount != bytes ||
                        (remote.sha256 != null && remote.sha256 != checksum) || remote.properties[KEY] != key
                    ) throw DriveBackupDataException("Google Drive could not verify an uploaded backup file.")
                    journal.clearTicket()
                    return remote
                }
                DriveClient.UploadProgress.Expired -> {
                    // An expired session can also mean the response to the final PUT was lost.
                    attempt = attempt.copy(session = null)
                    journal.saveTicket(attempt)
                }
                is DriveClient.UploadProgress.Partial -> error("Incomplete transfer")
            }
        }
        throw IOException("The resumable upload will restart when Drive is reachable.")
    }

    private fun localMedia(relativePath: String): File {
        val root = context.filesDir.canonicalFile
        val file = File(root, relativePath).canonicalFile
        if (!file.toPath().startsWith(root.toPath()) || file == root) throw DriveBackupDataException("Invalid project audio path.")
        return file
    }

    private suspend fun hashFile(file: File): String {
        val hash = sha256()
        file.inputStream().use { source ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = source.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().hexDigest()
    }

    private fun chunkSizes(project: ProjectSnapshot): Map<String, Long> {
        val chunks = linkedMapOf<String, Long>()
        for (take in project.takes) {
            for (chunk in take.chunks) {
                if (chunk.frameCount !in 1..Long.MAX_VALUE / 2) throw DriveBackupDataException("Invalid project audio duration.")
                val bytes = chunk.frameCount * 2
                val previous = chunks.put(chunk.relativePath, bytes)
                if (previous != null && previous != bytes) throw DriveBackupDataException("Inconsistent project audio duration.")
            }
        }
        return chunks
    }

    private class UploadJournal(private val directory: File) {
        private val plan = AtomicFile(File(directory, "pending-snapshot.json"))
        private val ticket = AtomicFile(File(directory, "upload-ticket.json"))

        fun plan(): ProjectSnapshot? = read(plan)
        fun ticket(): UploadTicket? = read(ticket)
        fun savePlan(project: ProjectSnapshot) = write(plan, json.encodeToString(project))
        fun saveTicket(upload: UploadTicket) = write(ticket, json.encodeToString(upload))
        fun clearTicket() = ticket.delete()
        fun clear() {
            clearTicket()
            plan.delete()
            File(directory, "manifest.json").delete()
        }

        private inline fun <reified T> read(file: AtomicFile): T? = try {
            json.decodeFromString(file.readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            null
        }

        private fun write(file: AtomicFile, data: String) {
            val stream = file.startWrite()
            try {
                stream.write(data.encodeToByteArray())
                file.finishWrite(stream)
            } catch (error: IOException) {
                file.failWrite(stream)
                throw error
            }
        }
    }

    private companion object {
        const val FORMAT_VERSION = 1
        const val SNAPSHOT_SUFFIX = ".narratr.json"
        const val MAX_MANIFEST_BYTES = 64L * 1024 * 1024
        const val KIND = "narratrKind"
        const val PROJECT = "project"
        const val KEY = "key"
        const val CHECKSUM = "sha256"
        const val SNAPSHOT = "snapshot-v1"
        const val AUDIO = "audio-v1"
        val SHA256 = Regex("[0-9a-f]{64}")
        val json = Json { ignoreUnknownKeys = true }

        fun digest(bytes: ByteArray): String = sha256().digest(bytes).hexDigest()
    }
}

internal class DriveSelectionChanged : Exception("The selected Drive folder changed.")
internal class DriveBackupDataException(message: String) : IOException(message)

@Serializable
private data class BackupManifest(val version: Int, val project: ProjectSnapshot, val audio: Map<String, BackupAudio>)

@Serializable
private data class BackupAudio(val id: String, val bytes: Long, val sha256: String)

@Serializable
private data class UploadTicket(val key: String, val id: String, val session: String?)

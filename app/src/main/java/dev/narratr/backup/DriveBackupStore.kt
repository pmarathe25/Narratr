package dev.narratr.backup

import android.content.Context
import android.net.Network
import android.util.AtomicFile
import dev.narratr.data.ProjectRepository
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.validateSnapshot
import dev.narratr.data.withoutLegacyCutVersions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.time.Instant

@Serializable
internal data class DriveFolder(val id: String, val name: String, val account: String, val email: String?)

internal const val DEFAULT_DRIVE_FOLDER_NAME = "Narratr Backups"

internal data class DriveBackupEntry(val id: String, val name: String, val modifiedAt: Instant, val projectId: String)

@OptIn(ExperimentalSerializationApi::class)
internal class DriveBackupStore(
    private val context: Context,
    private val openConnection: ((URL) -> HttpURLConnection)? = null,
    private val discardToken: suspend (String) -> Unit = { DriveAuthorization(context).discardToken(it) },
    private val tokenProvider: suspend (String) -> String = { DriveAuthorization(context).token(it) },
) {
    private val preferences = context.getSharedPreferences("drive-backup", Context.MODE_PRIVATE)

    fun selection(): DriveFolder? = preferences.getString("folder", null)?.let { json.decodeFromString(it) }

    fun pickerAccount(): String? = selection()?.email ?: preferences.getString("pickerAccount", null)

    fun rememberPickerAccount(accountName: String) {
        preferences.edit().putString("pickerAccount", accountName).apply()
    }

    suspend fun choose(
        id: String?,
        token: String,
        accountName: String?,
        reconnect: DriveFolder? = null,
        expectedAccount: String? = null,
        accountWasUnpinned: Boolean = false,
    ): DriveFolder {
        val folder = inspectFolder(id, token, accountName, reconnect, expectedAccount, accountWasUnpinned)
        saveSelection(folder)
        return folder
    }

    suspend fun inspectFolder(
        id: String?,
        token: String,
        accountName: String?,
        reconnect: DriveFolder? = null,
        expectedAccount: String? = null,
        accountWasUnpinned: Boolean = false,
    ): DriveFolder = withContext(Dispatchers.IO) {
        val drive = DriveClient(token, openConnection = openConnection)
        val account = drive.account()
        val saved = reconnect ?: expectedAccount?.let { id -> selection()?.takeIf { it.account == id } }
        val expected = saved?.account ?: expectedAccount
        if (expected != null && account.id != expected) throw DriveAuthorizationRequired()
        if (accountName != null) {
            // Only a saved folder can prove the association when Drive hides the email.
            val savedEmailMatches = accountName.equals(saved?.email, ignoreCase = true)
            val verifyEmail = (accountWasUnpinned && !savedEmailMatches) || (expected == null && account.email != null)
            if (verifyEmail && !accountName.equals(account.email, ignoreCase = true)) {
                throw DriveBackupDataException("Google Drive couldn’t verify the requested account. Choose that account or use Switch account.")
            }
        }
        val name = account.email ?: accountName ?: throw DriveAccountNameRequired(account.id)
        if (reconnect != null) {
            verifyFolder(reconnect)
            check(id == reconnect.id)
        }
        val selected = if (id != null) drive.metadata(id) else defaultFolderLock.withLock {
            drive.files("root", defaultFolderMarker).firstOrNull { it.mimeType == DRIVE_FOLDER_MIME && it.canAddChildren }
                ?: drive.createFolder(DEFAULT_DRIVE_FOLDER_NAME, defaultFolderMarker)
        }
        if (selected?.mimeType != DRIVE_FOLDER_MIME || selected.trashed || !selected.canAddChildren) {
            throw DriveBackupDataException("Choose a Drive folder you can add files to.")
        }
        DriveFolder(selected.id, selected.name, account.id, name)
    }

    suspend fun saveSelection(folder: DriveFolder) = withContext(Dispatchers.IO) {
        if (!preferences.edit().putString("folder", json.encodeToString(folder)).commit()) {
            throw IOException("Could not save the selected Drive folder.")
        }
    }

    suspend fun list(folder: DriveFolder): List<DriveBackupEntry> = withContext(Dispatchers.IO) {
        val drive = connect(folder)
        backupsIn(drive, folder)
    }

    private suspend fun backupsIn(drive: DriveClient, folder: DriveFolder): List<DriveBackupEntry> {
        val selected = drive.metadata(folder.id)
        if (selected?.mimeType != DRIVE_FOLDER_MIME || selected.trashed) {
            throw DriveBackupDataException("Drive could not open this folder. Choose the backup folder again.")
        }
        return drive.files(folder.id, KIND to SNAPSHOT).mapNotNull { file ->
            val modified = runCatching { Instant.parse(file.modifiedTime) }.getOrNull() ?: return@mapNotNull null
            val projectId = file.properties[PROJECT]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DriveBackupEntry(file.id, file.name.removeSuffix(SNAPSHOT_SUFFIX), modified, projectId)
        }.toList().sortedWith(compareByDescending<DriveBackupEntry> { it.modifiedAt }.thenBy { it.id })
    }

    suspend fun recoverMissing(folder: DriveFolder, network: Network?, repository: ProjectRepository = ProjectRepository.open(context)) = withContext(Dispatchers.IO) {
        val drive = connect(folder, network)
        var unreadableBackup: DriveBackupDataException? = null
        for ((projectId, copies) in backupsIn(drive, folder).groupBy { it.projectId }) {
            if (!repository.canRecoverProject(projectId)) continue
            var failure: DriveBackupDataException? = null
            for (backup in copies) {
                verifyFolder(folder)
                try {
                    restore(drive, folder, backup.id, projectId, repository)
                    failure = null
                    break
                } catch (error: DriveBackupDataException) {
                    failure = error
                    if (error is NewerBackupFormat) break
                } catch (error: DriveHttpException) {
                    if (error.status != 404) throw error
                    failure = DriveBackupDataException("A backup file is missing.", error)
                }
            }
            if (failure != null) unreadableBackup = failure
        }
        unreadableBackup?.let { throw it }
    }

    suspend fun restore(folder: DriveFolder, id: String): String = withContext(Dispatchers.IO) {
        checkNotNull(restore(connect(folder), folder, id))
    }

    private suspend fun restore(
        drive: DriveClient, folder: DriveFolder, id: String, projectId: String? = null,
        repository: ProjectRepository = ProjectRepository.open(context),
    ): String? {
        val file = drive.metadata(id)
        if (file == null || file.trashed || folder.id !in file.parents || file.properties[KIND] != SNAPSHOT) {
            throw DriveBackupDataException("This backup is no longer in the selected folder.")
        }
        if (file.byteCount !in 1..MAX_MANIFEST_BYTES) throw DriveBackupDataException("This backup manifest is invalid.")
        val scope = currentCoroutineContext()
        val manifest = drive.download(id) { input ->
            val bounded = ManifestInput(input, file.byteCount) { scope.ensureActive() }
            val hash = sha256()
            val decoded = try {
                json.decodeFromStream<BackupManifest>(DigestInputStream(bounded, hash))
            } catch (error: IllegalArgumentException) {
                throw DriveBackupDataException("This backup manifest is invalid.", error)
            } catch (error: ArithmeticException) {
                throw DriveBackupDataException("This backup manifest contains an invalid duration.", error)
            }
            bounded.verifyComplete()
            val checksum = hash.digest().hexDigest()
            if (listOfNotNull(file.sha256, file.properties[CHECKSUM]).any { it != checksum }) {
                throw DriveBackupDataException("The backup manifest could not be verified.")
            }
            decoded
        }
        if (manifest.version != FORMAT_VERSION) throw NewerBackupFormat()
        if (projectId != null && manifest.project.id != projectId) {
            throw DriveBackupDataException("This backup does not match the audiobook listed in Drive.")
        }
        val project = manifest.project.withoutLegacyCutVersions()
        try {
            validateSnapshot(project)
        } catch (error: IllegalArgumentException) {
            throw DriveBackupDataException("This backup contains an invalid project.", error)
        } catch (error: ArithmeticException) {
            throw DriveBackupDataException("This backup contains an invalid duration.", error)
        }
        val chunkSizes = chunkSizes(project)
        if (chunkSizes.keys != manifest.audio.keys) throw DriveBackupDataException("The backup audio list is incomplete.")
        val missingAudio = mutableMapOf<String, BackupAudio>()
        for ((path, audio) in manifest.audio) {
            val previous = missingAudio.put(audio.id, audio)
            if (audio.bytes != chunkSizes.getValue(path) || !SHA256.matches(audio.sha256) ||
                (previous != null && previous != audio)
            ) throw DriveBackupDataException("A backup audio file is invalid.")
        }
        if (missingAudio.isNotEmpty()) {
            drive.files(folder.id, KIND to AUDIO, PROJECT to project.id).firstOrNull { remote ->
                val audio = missingAudio.remove(remote.id) ?: return@firstOrNull false
                if (remote.byteCount != audio.bytes || remote.properties[CHECKSUM] != audio.sha256 ||
                    (remote.sha256 != null && remote.sha256 != audio.sha256)
                ) throw DriveBackupDataException("A backup audio file is invalid.")
                missingAudio.isEmpty()
            }
            if (missingAudio.isNotEmpty()) throw DriveBackupDataException("A backup audio file is missing.")
        }

        val buffer = ByteArray(64 * 1024)
        return restoreBackupAudio(context, project, beforeCommit = { verifyFolder(folder) },
            keepProjectId = projectId != null, repository = repository) { path, target ->
            val audio = manifest.audio.getValue(path)
            val hash = sha256()
            var total = 0L
            drive.download(audio.id) { input ->
                target.outputStream().use { fileOutput ->
                    val scope = currentCoroutineContext()
                    while (true) {
                        scope.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > audio.bytes) throw DriveBackupDataException("A backup audio file changed size.")
                        fileOutput.write(buffer, 0, count)
                        hash.update(buffer, 0, count)
                    }
                    fileOutput.fd.sync()
                }
            }
            if (total != audio.bytes || hash.digest().hexDigest() != audio.sha256) {
                throw DriveBackupDataException("A backup audio file could not be verified.")
            }
        }
    }

    suspend fun publish(
        folder: DriveFolder,
        projectId: String,
        network: Network?,
        report: suspend (Int, Int) -> Unit,
    ) {
        val drive = connect(folder, network)
        val selected = drive.metadata(folder.id)
        if (selected?.mimeType != DRIVE_FOLDER_MIME || selected.trashed || !selected.canAddChildren) {
            throw DriveBackupDataException("Choose a writable Drive folder to resume backups.")
        }
        val repository = ProjectRepository.open(context)
        var current = repository.getProject(projectId) ?: return
        val directory = File(context.noBackupFilesDir, "drive/${digest("${folder.account}/${folder.id}/$projectId".encodeToByteArray())}")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create the backup journal.")
        val journal = UploadJournal(directory)
        var project = journal.plan() ?: current
        val buffer = ByteArray(64 * 1024)
        snapshot@ while (true) {
            val key = journal.savePlan(project)
            val currentBackup = drive.files(folder.id, KIND to SNAPSHOT, PROJECT to projectId).toList()
                .minWithOrNull(compareByDescending<DriveFile> { runCatching { Instant.parse(it.modifiedTime) }.getOrNull() }
                    .thenBy { it.id })
            val savedHash = currentBackup?.properties?.get(CHECKSUM)
            if (currentBackup?.properties?.get(KEY) != key ||
                (savedHash != null && currentBackup.sha256 != null && currentBackup.sha256 != savedHash)) {
                val chunks = chunkSizes(project)
                val pathsByKey by lazy(LazyThreadSafetyMode.NONE) {
                    chunks.entries.associate { (path, bytes) -> digest("$path:$bytes".encodeToByteArray()) to path }
                }
                val existingAudio = mutableMapOf<String, BackupAudio>()
                drive.files(folder.id, KIND to AUDIO, PROJECT to projectId).collect { remote ->
                    val path = pathsByKey[remote.properties[KEY]]
                    val checksum = remote.properties[CHECKSUM]
                    if (path != null && remote.byteCount == chunks.getValue(path) && checksum != null &&
                        SHA256.matches(checksum) && (remote.sha256 == null || remote.sha256 == checksum)
                    ) existingAudio[path] = BackupAudio(remote.id, remote.byteCount, checksum)
                }
                val audio = linkedMapOf<String, BackupAudio>()
                report(0, chunks.size)
                for ((path, bytes) in chunks) {
                    verifyFolder(folder)
                    val existing = existingAudio.remove(path)
                    if (existing != null) {
                        audio[path] = existing
                    } else {
                        val file = localMedia(context, path)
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
                        val checksum = hashFile(file, buffer)
                        val audioKey = digest("$path:$bytes".encodeToByteArray())
                        val uploaded = upload(
                            drive, journal, folder, file, "$audioKey.pcm", "application/octet-stream",
                            mapOf(KIND to AUDIO, PROJECT to projectId, KEY to audioKey, CHECKSUM to checksum),
                            checksum,
                        )
                        audio[path] = BackupAudio(uploaded.id, bytes, checksum)
                    }
                    if (audio.size == chunks.size || audio.size % 10 == 0) report(audio.size, chunks.size)
                }

                val localManifest = File(directory, "manifest.json")
                val hash = sha256()
                DigestOutputStream(localManifest.outputStream().buffered(), hash).use {
                    json.encodeToStream(BackupManifest(FORMAT_VERSION, project, audio), it)
                }
                if (localManifest.length() > MAX_MANIFEST_BYTES) {
                    throw DriveBackupDataException("This project has too much edit history for a single Drive backup.")
                }
                val name = project.title.take(150).ifBlank { "Untitled audiobook" } + SNAPSHOT_SUFFIX
                // Drive replaces the manifest only when its upload completes. Until then the previous backup is usable.
                val checksum = hash.digest().hexDigest()
                upload(drive, journal, folder, localManifest, name, "application/json",
                    mapOf(KIND to SNAPSHOT, PROJECT to projectId, KEY to key, CHECKSUM to checksum), checksum, currentBackup?.id)
            }
            journal.clear()
            if (project == current) return
            project = current
        }
    }

    private suspend fun connect(folder: DriveFolder, network: Network? = null): DriveClient {
        verifyFolder(folder)
        val accountName = folder.email?.takeIf { it.isNotBlank() } ?: throw DriveAuthorizationRequired()
        val drive = DriveClient(tokenProvider(accountName), refreshToken = { token ->
            discardToken(token)
            val renewed = tokenProvider(accountName)
            val identity = DriveClient(renewed, network = network, openConnection = openConnection).account()
            if (identity.id != folder.account) throw DriveAuthorizationRequired()
            renewed
        }, network = network, openConnection = openConnection)
        if (drive.account().id != folder.account) throw DriveAuthorizationRequired()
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
        existingId: String? = null,
    ): DriveFile {
        val key = properties.getValue(KEY)
        val bytes = file.length()
        var attempt = journal.ticket(key)?.takeIf { existingId == null || it.id == existingId }
            ?: UploadTicket(key, existingId ?: drive.generateId(), null).also(journal::saveTicket)
        repeat(2) {
            verifyFolder(folder)
            val session = attempt.session
            val status = if (session != null) {
                when (val progress = drive.probe(session, bytes)) {
                    is DriveClient.UploadProgress.Partial -> drive.upload(session, file, bytes, progress.offset)
                    else -> progress
                }
            } else {
                val started = drive.startUpload(folder.id, attempt.id, name, mime, bytes, properties, update = existingId != null)
                if (started == null) {
                    val existing = drive.metadata(attempt.id) ?: throw IOException("Drive is still finalizing the upload.")
                    DriveClient.UploadProgress.Complete(existing)
                } else {
                    attempt = attempt.copy(session = started)
                    journal.saveTicket(attempt)
                    drive.upload(started, file, bytes, 0)
                }
            }
            when (status) {
                is DriveClient.UploadProgress.Complete -> {
                    val remote = status.file
                    if (remote.id != attempt.id || remote.byteCount != bytes ||
                        (remote.sha256 != null && remote.sha256 != checksum) ||
                        properties.any { (name, value) -> remote.properties[name] != value }
                    ) {
                        journal.clearTicket(key)
                        throw DriveBackupDataException("Google Drive could not verify an uploaded backup file.")
                    }
                    journal.clearTicket(key)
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

    private suspend fun hashFile(file: File, buffer: ByteArray): String {
        val hash = sha256()
        val scope = currentCoroutineContext()
        file.inputStream().use { source ->
            while (true) {
                scope.ensureActive()
                val count = source.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().hexDigest()
    }

    private class UploadJournal(private val directory: File) {
        private val plan = AtomicFile(File(directory, "pending-snapshot.json"))
        private val legacyTicket = AtomicFile(File(directory, "upload-ticket.json"))
        private val tickets = File(directory, "uploads")

        fun plan(): ProjectSnapshot? = read(plan)
        fun ticket(key: String): UploadTicket? = read<UploadTicket>(ticketFile(key))?.takeIf { it.key == key }
            ?: read<UploadTicket>(legacyTicket)?.takeIf { it.key == key }
        fun savePlan(project: ProjectSnapshot): String {
            val hash = sha256()
            write(plan) { output -> json.encodeToStream(project, DigestOutputStream(output, hash)) }
            return hash.digest().hexDigest()
        }

        private fun ticketFile(key: String) = AtomicFile(File(tickets, "$key.json"))

        fun saveTicket(upload: UploadTicket) {
            if (!tickets.isDirectory && !tickets.mkdirs()) throw IOException("Could not save the upload session.")
            write(ticketFile(upload.key)) { it.write(json.encodeToString(upload).encodeToByteArray()) }
        }

        fun clearTicket(key: String) {
            ticketFile(key).delete()
            if (read<UploadTicket>(legacyTicket)?.key == key) legacyTicket.delete()
        }

        fun clear() {
            legacyTicket.delete()
            tickets.deleteRecursively()
            plan.delete()
            File(directory, "manifest.json").delete()
        }

        private inline fun <reified T> read(file: AtomicFile): T? = try {
            file.openRead().use { json.decodeFromStream<T>(it) }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: SerializationException) {
            // A damaged journal can be replaced from the current project and verified Drive files.
            file.delete()
            null
        }

        private fun write(file: AtomicFile, encode: (OutputStream) -> Unit) {
            val stream = file.startWrite()
            try {
                encode(stream)
                stream.fd.sync()
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        }
    }

    private companion object {
        const val FORMAT_VERSION = 1
        const val SNAPSHOT_SUFFIX = ".narratr.json"
        const val KIND = "narratrKind"
        const val PROJECT = "project"
        const val KEY = "key"
        const val CHECKSUM = "sha256"
        const val SNAPSHOT = "snapshot-v1"
        const val AUDIO = "audio-v1"
        val defaultFolderLock = Mutex()
        val defaultFolderMarker = KIND to "backup-folder-v1"
        val SHA256 = Regex("[0-9a-f]{64}")
        val json = Json { ignoreUnknownKeys = true }

        fun digest(bytes: ByteArray): String = sha256().digest(bytes).hexDigest()
    }
}

private class ManifestInput(
    private val input: InputStream,
    private var remaining: Long,
    private val checkActive: () -> Unit,
) : InputStream() {
    override fun read(): Int {
        checkActive()
        if (remaining == 0L) return -1
        val value = input.read()
        if (value < 0) throw DriveBackupDataException("The backup manifest is incomplete.")
        remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        checkActive()
        if (count == 0) return 0
        if (remaining == 0L) return -1
        val read = input.read(buffer, offset, minOf(remaining, count.toLong()).toInt())
        if (read < 0) throw DriveBackupDataException("The backup manifest is incomplete.")
        remaining -= read
        return read
    }

    fun verifyComplete() {
        checkActive()
        if (remaining != 0L || input.read() != -1) throw DriveBackupDataException("The backup manifest size changed.")
    }
}

internal class DriveAccountNameRequired(val accountId: String) : Exception()

internal class DriveSelectionChanged : Exception("The selected Drive folder changed.")
internal open class DriveBackupDataException(message: String, cause: Throwable? = null) : IOException(message, cause)
private class NewerBackupFormat : DriveBackupDataException("This backup needs a newer version of Narratr.")

@Serializable
private data class BackupManifest(val version: Int, val project: ProjectSnapshot, val audio: Map<String, BackupAudio>)

@Serializable
private data class BackupAudio(val id: String, val bytes: Long, val sha256: String)

@Serializable
private data class UploadTicket(val key: String, val id: String, val session: String?)

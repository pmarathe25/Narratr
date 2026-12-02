package dev.narratr.backup

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.narratr.data.ProjectRepository
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.syncDirectory
import dev.narratr.data.validateSnapshot
import dev.narratr.data.withoutLegacyCutVersions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

internal const val MAX_MANIFEST_BYTES = 64L * 1024 * 1024

internal fun localMedia(context: Context, relativePath: String): File {
    val root = context.filesDir.canonicalFile
    val file = File(root, relativePath).canonicalFile
    if (!file.toPath().startsWith(root.toPath()) || file == root) throw DriveBackupDataException("Invalid project audio path.")
    return file
}

internal fun chunkSizes(project: ProjectSnapshot): Map<String, Long> {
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


internal suspend fun restoreBackupAudio(
    context: Context,
    project: ProjectSnapshot,
    beforeCommit: suspend () -> Unit,
    keepProjectId: Boolean = false,
    repository: ProjectRepository = ProjectRepository.open(context),
    writeChunk: suspend (String, File) -> Unit,
): String? {
    val relativeDir = "takes/restored-${UUID.randomUUID()}"
    val directory = File(context.filesDir, relativeDir)
    if (!directory.mkdirs()) throw IOException("Could not create storage for the restored project.")
    var committed = false
    try {
        val paths = mutableMapOf<String, String>()
        for ((index, path) in chunkSizes(project).keys.withIndex()) {
            currentCoroutineContext().ensureActive()
            val name = "chunk-$index.pcm"
            writeChunk(path, File(directory, name))
            paths[path] = "$relativeDir/$name"
        }
        val copy = project.copy(takes = project.takes.map { take ->
            take.copy(chunks = take.chunks.map { it.copy(relativePath = paths.getValue(it.relativePath)) })
        })
        syncDirectory(directory)
        syncDirectory(checkNotNull(directory.parentFile))
        syncDirectory(context.filesDir)
        beforeCommit()
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val id = if (keepProjectId) repository.recoverProjectIfMissing(copy)
            else repository.restoreProject(copy, title = "${copy.title} (restored)").id
            committed = id != null
            id
        }
    } finally {
        if (!committed) directory.deleteRecursively()
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class ProjectBackupFile(private val context: Context) {
    // Magic, version, manifest length, JSON snapshot, PCM chunks in snapshot order, SHA-256 of all preceding bytes.
    private val magic = "NARRATR\n".encodeToByteArray()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun saveToDocument(projectId: String, uri: Uri) = withContext(Dispatchers.IO) {
        val size = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()
        if (size == 0L) {
            writeDocument(uri) { save(projectId, it) }
        } else {
            // The provider may return an existing document. Prepare the replacement before opening it for write.
            val staged = File.createTempFile("narratr-backup-", ".narratr", context.cacheDir)
            try {
                staged.outputStream().buffered().use { save(projectId, it) }
                staged.inputStream().use { input ->
                    val bytes = input.channel.size()
                    writeDocument(uri) { output -> copyExactly(input, output, bytes, ByteArray(64 * 1024)) }
                }
            } finally {
                staged.delete()
            }
        }
    }

    private suspend fun writeDocument(uri: Uri, write: suspend (OutputStream) -> Unit) {
        currentCoroutineContext().ensureActive()
        val descriptor = context.contentResolver.openFileDescriptor(uri, "w")
            ?: throw IOException("The selected provider could not open the backup file.")
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            try {
                // Existing regular files need truncation. A cloud provider can return a write-only pipe.
                if (descriptor.statSize > 0) output.channel.truncate(0)
                write(output)
            } catch (failure: Exception) {
                runCatching { descriptor.closeWithError("Incomplete Narratr backup") }
                throw failure
            }
        }
    }

    suspend fun save(projectId: String, output: OutputStream) = withContext(Dispatchers.IO) {
        val project = ProjectRepository.open(context).getProject(projectId) ?: throw IOException("This audiobook no longer exists.")
        validateSnapshot(project)
        val manifest = File.createTempFile("narratr-manifest-", ".json", context.cacheDir)
        try {
            manifest.outputStream().buffered().use { json.encodeToStream(project, it) }
            if (manifest.length() !in 1..MAX_MANIFEST_BYTES) throw IOException("This project's edit history is too large to back up.")
            val hash = MessageDigest.getInstance("SHA-256")
            val data = DataOutputStream(DigestOutputStream(output, hash))
            val buffer = ByteArray(64 * 1024)
            data.write(magic)
            data.writeInt(1)
            data.writeInt(manifest.length().toInt())
            manifest.inputStream().use { copyExactly(it, data, manifest.length(), buffer) }
            for ((path, size) in chunkSizes(project)) {
                val file = localMedia(context, path)
                if (!file.isFile || file.length() != size) throw IOException("A project's audio file is missing or incomplete.")
                file.inputStream().use { copyExactly(it, data, size, buffer) }
            }
            currentCoroutineContext().ensureActive()
            output.write(hash.digest())
            output.flush()
        } finally {
            manifest.delete()
        }
    }

    suspend fun restore(source: InputStream): String = withContext(Dispatchers.IO) {
        val hash = MessageDigest.getInstance("SHA-256")
        val hashed = DigestInputStream(source.buffered(), hash)
        val data = DataInputStream(hashed)
        val header = ByteArray(magic.size)
        data.readFully(header)
        if (!header.contentEquals(magic)) throw IOException("Choose a Narratr project backup (.narratr).")
        if (data.readInt() != 1) throw IOException("This project backup uses an unsupported version.")
        val length = data.readInt().toLong()
        if (length !in 1..MAX_MANIFEST_BYTES) throw IOException("The project backup has an invalid manifest length.")
        val buffer = ByteArray(64 * 1024)
        val manifest = File.createTempFile("narratr-manifest-", ".json", context.cacheDir)
        val project = try {
            manifest.outputStream().use { copyExactly(data, it, length, buffer) }
            manifest.inputStream().buffered().use { json.decodeFromStream<ProjectSnapshot>(it) }
                .withoutLegacyCutVersions().also(::validateSnapshot)
        } finally {
            manifest.delete()
        }
        val sizes = chunkSizes(project)
        restoreBackupAudio(context, project, beforeCommit = {
            val actual = hash.digest()
            hashed.on(false)
            val expected = ByteArray(actual.size)
            data.readFully(expected)
            if (!actual.contentEquals(expected) || data.read() != -1) throw IOException("The project backup failed its integrity check.")
        }) { path, target ->
            target.outputStream().use { file ->
                copyExactly(data, file, sizes.getValue(path), buffer)
                file.fd.sync()
            }
        } ?: error("A backup file must create a new project.")
    }

    private suspend fun copyExactly(input: InputStream, output: OutputStream, length: Long, buffer: ByteArray) {
        var remaining = length
        while (remaining > 0) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException("The project backup or its source audio is incomplete.")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
}

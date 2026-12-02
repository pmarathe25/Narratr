package dev.narratr.audio

import dev.narratr.backup.hexDigest
import dev.narratr.backup.sha256
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.WeakHashMap
import java.util.zip.CRC32

/** Disposable audio derivatives. Sharding bounds the directory work on a playback cache miss. */
internal class RenderDiskCache(cacheDir: File, project: String) {
    private val root = File(cacheDir, "audio-renders-v1")
    private val prefix = digest(project) + "-"

    @Volatile private var removed = false

    init {
        synchronized(lock) { sessions[this] = Unit }
    }

    private fun file(key: String): File =
        File(File(root, ((key.hashCode() and Int.MAX_VALUE) % SHARDS).toString()), prefix + key)

    fun read(key: String, minBytes: Int, maxBytes: Int = minBytes): ByteArray? {
        if (removed) return null
        val file = file(key)
        return try {
            val length = file.length() - Int.SIZE_BYTES
            if (length !in minBytes.toLong()..maxBytes.toLong()) return null
            DataInputStream(file.inputStream()).use { input ->
                val checksum = input.readInt()
                val bytes = ByteArray(length.toInt())
                input.readFully(bytes)
                if (checksum != CRC32().apply { update(bytes) }.value.toInt()) return null
                // Coarse LRU avoids a metadata write on each playback read.
                val now = System.currentTimeMillis()
                if (now - file.lastModified() > 3_600_000L) file.setLastModified(now)
                bytes
            }
        } catch (_: IOException) {
            null
        }
    }

    fun write(key: String, bytes: ByteArray) {
        val file = file(key)
        val dir = file.parentFile ?: return
        synchronized(lock) {
            if (removed) return
            try {
                if (!dir.isDirectory && !dir.mkdirs()) return
                val size = bytes.size + Int.SIZE_BYTES
                val budget = minOf(SHARD_BYTES, (dir.usableSpace - RESERVED_BYTES) / (4 * SHARDS))
                if (size > budget) return
                var available = remaining[dir] ?: 0L
                if (available < size) {
                    // A stopped process can leave an unpublished entry behind.
                    File(dir, "pending.tmp").delete()
                    val entries = dir.listFiles() ?: return
                    var used = entries.sumOf { it.length() }
                    if (used + size > budget) {
                        val byAge = entries.map { it to it.lastModified() }.sortedBy { it.second }
                        for ((entry) in byAge) {
                            val length = entry.length()
                            if (entry.delete()) used -= length
                            if (used + size <= budget * 7 / 8) break
                        }
                    }
                    available = budget - used
                    if (available < size) return
                }
                val temp = File(dir, "pending.tmp")
                try {
                    DataOutputStream(temp.outputStream()).use {
                        it.writeInt(CRC32().apply { update(bytes) }.value.toInt())
                        it.write(bytes)
                    }
                    Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    remaining[dir] = available - size
                } finally {
                    temp.delete()
                }
            } catch (_: IOException) {
                // A cache eviction or failed write must never interrupt the original render.
            }
        }
    }

    fun removeProject() = synchronized(lock) {
        // A waveform or playback render can still hold the previous project snapshot.
        sessions.keys.filter { it.root == root && it.prefix == prefix }.forEach { it.removed = true }
        for (dir in root.listFiles().orEmpty()) {
            dir.listFiles { _, name -> name.startsWith(prefix) }?.forEach { it.delete() }
            remaining.remove(dir)
        }
    }

    companion object {
        private const val SHARDS = 64
        private const val SHARD_BYTES = 32L * 1024 * 1024
        private const val RESERVED_BYTES = 256L * 1024 * 1024
        private val lock = Any()
        private val sessions = WeakHashMap<RenderDiskCache, Unit>()
        private val remaining = mutableMapOf<File, Long>()

        fun digest(input: String): String = sha256().digest(input.toByteArray(Charsets.UTF_8)).hexDigest()
    }
}

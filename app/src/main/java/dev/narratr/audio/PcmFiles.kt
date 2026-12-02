package dev.narratr.audio

import dev.narratr.data.SourceTake
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val AUDIO_BLOCK = 4096

/** Reads logical take frames across immutable PCM16-LE chunk files. */
internal class PcmFiles(filesDir: File, takes: List<SourceTake>, maxReadFrames: Int = AUDIO_BLOCK) : Closeable {
    private val root = filesDir.canonicalFile.toPath()
    private val takesById = takes.associate { it.id to TakeLayout(it) }
    private val bytes = ByteArray(maxReadFrames * 2)
    private val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    private var openPath: String? = null
    private var openFile: RandomAccessFile? = null

    fun find(id: String): SourceTake? = takesById[id]?.take

    operator fun get(id: String): SourceTake = requireNotNull(find(id)) {
        "Missing audio take $id"
    }

    fun read(take: SourceTake, start: Long, target: ShortArray, count: Int, targetOffset: Int = 0) {
        require(start >= 0 && count in 0..shorts.capacity() && targetOffset in 0..target.size - count)
        val starts = takesById.getValue(take.id).starts
        require(start <= starts.last() - count)
        if (count == 0) return
        var index = intervalAt(starts, start)
        var position = start
        var offset = 0
        while (offset < count) {
            val chunk = take.chunks[index]
            val frames = minOf((count - offset).toLong(), starts[index + 1] - position).toInt()
            if (frames > 0) {
                val file = file(chunk.relativePath)
                val byteOffset = Math.multiplyExact(position - starts[index], 2L)
                if (relativeOffset != byteOffset) file.seek(byteOffset)
                // A partial read can advance the underlying file before throwing.
                relativeOffset = -1L
                file.readFully(bytes, 0, frames * 2)
                relativeOffset = byteOffset + frames * 2L
                shorts.position(0)
                shorts.get(target, targetOffset + offset, frames)
                position += frames
                offset += frames
            }
            index++
        }
    }

    private var relativeOffset = 0L

    private fun file(relativePath: String): RandomAccessFile {
        if (openPath == relativePath) return checkNotNull(openFile)
        close()
        val path = root.resolve(relativePath).toFile().canonicalFile.toPath()
        require(path.startsWith(root) && path != root) { "Invalid audio chunk path" }
        return RandomAccessFile(path.toFile(), "r").also {
            openFile = it
            openPath = relativePath
        }
    }

    override fun close() {
        try {
            openFile?.close()
        } finally {
            openFile = null
            openPath = null
            relativeOffset = 0L
        }
    }

    private class TakeLayout(val take: SourceTake) {
        val starts by lazy(LazyThreadSafetyMode.NONE) {
            LongArray(take.chunks.size + 1).apply {
                take.chunks.forEachIndexed { index, chunk ->
                    this[index + 1] = Math.addExact(this[index], chunk.frameCount)
                }
            }
        }
    }
}

/** Finds the interval containing [frame] in a nondecreasing array of exclusive boundaries. */
internal fun intervalAt(boundaries: LongArray, frame: Long): Int {
    var low = 0
    var high = boundaries.lastIndex
    while (low + 1 < high) {
        val middle = low + (high - low) / 2
        if (boundaries[middle] <= frame) low = middle else high = middle
    }
    return low
}

package dev.narratr.export

import androidx.annotation.Keep
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MAX_ENCODE_FRAMES = 8192
private const val STAGED_MP3_PREFIX = "narratr-export-"
private const val STAGED_MP3_SUFFIX = ".mp3"
private val stagedMp3Name = Regex("${STAGED_MP3_PREFIX}[0-9]+\\.mp3")

// LAME 3.100 rewrites shared quantization tables when an encoder is initialized.
private val encoderLock = Mutex()

internal suspend fun encodeMp3(
    cacheDir: File,
    totalFrames: Long,
    ranges: List<Mp3Range>,
    renderMastered: suspend (emit: (ShortArray, Int) -> Unit) -> Unit,
    publish: (file: File, fileName: String?) -> Unit,
) = encoderLock.withLock {
    require(ranges.isNotEmpty() && ranges.last().endFrame == totalFrames)
    var precedingEnd = 0L
    for (range in ranges) {
        require(range.endFrame > precedingEnd)
        precedingEnd = range.endFrame
    }
    // No encoder is active under this lock, so a leftover stage belongs to a stopped process.
    cacheDir.listFiles { _, name -> stagedMp3Name.matches(name) }
        ?.forEach { if (it.isFile) it.delete() }
    val exportContext = currentCoroutineContext()
    var position = 0L
    var rangeIndex = 0
    var pending: StagedMp3? = null

    fun publishRange() {
        val current = checkNotNull(pending)
        pending = null
        current.use {
            exportContext.ensureActive()
            current.finish()
            publish(current.file, ranges[rangeIndex].fileName)
        }
        rangeIndex++
    }

    try {
        renderMastered { pcm, count ->
            require(count in 0..pcm.size) { "The renderer returned an invalid PCM buffer." }
            check(count <= totalFrames - position) { "The render exceeded the expected book length." }
            var offset = 0
            while (offset < count) {
                exportContext.ensureActive()
                val segmentRemaining = ranges[rangeIndex].endFrame - position
                if (segmentRemaining == 0L) {
                    publishRange()
                    continue
                }
                val frames = minOf((count - offset).toLong(), segmentRemaining, MAX_ENCODE_FRAMES.toLong())
                    .toInt()
                val current = pending ?: StagedMp3.create(cacheDir).also { pending = it }
                current.append(pcm, offset, frames)
                offset += frames
                position += frames
            }
        }
        check(position == totalFrames) { "The render ended before the expected book length." }
        publishRange()
    } finally {
        pending?.close()
    }
}

private class StagedMp3 private constructor(
    val file: File,
    private val output: RandomAccessFile,
    private val encoder: Long,
) : Closeable {
    // LAME asks for 1.25 bytes per PCM sample plus 7,200 bytes of headroom.
    private val mp3 = ByteArray(18_000)

    fun append(pcm: ShortArray, offset: Int, count: Int) {
        write(LameNative.encode(encoder, pcm, offset, count, mp3))
    }

    fun finish() {
        write(LameNative.flush(encoder, mp3))
        val tagBytes = LameNative.tag(encoder, mp3)
        if (tagBytes <= 0) throw IOException("LAME could not write the MP3 timing metadata.")
        // No ID3 tag precedes the reserved Info frame. Patch it on disk before copying to SAF.
        output.seek(0)
        write(tagBytes)
    }

    private fun write(size: Int) {
        if (size < 0) throw IOException("LAME failed to encode MP3 audio (code $size).")
        output.write(mp3, 0, size)
    }

    override fun close() {
        try {
            output.close()
        } finally {
            LameNative.close(encoder)
            file.delete()
        }
    }

    companion object {
        fun create(cacheDir: File): StagedMp3 {
            val file = File.createTempFile(STAGED_MP3_PREFIX, STAGED_MP3_SUFFIX, cacheDir)
            try {
                val encoder = LameNative.create()
                if (encoder == 0L) throw IOException("Could not initialize the LAME MP3 encoder.")
                try {
                    return StagedMp3(file, RandomAccessFile(file, "rw"), encoder)
                } catch (error: Exception) {
                    LameNative.close(encoder)
                    throw error
                }
            } catch (error: Throwable) {
                file.delete()
                throw error
            }
        }
    }
}

@Keep
internal object LameNative {
    init {
        System.loadLibrary("narratr_mp3")
    }

    external fun create(): Long
    external fun encode(handle: Long, pcm: ShortArray, offset: Int, count: Int, output: ByteArray): Int
    external fun flush(handle: Long, output: ByteArray): Int
    external fun tag(handle: Long, output: ByteArray): Int
    external fun close(handle: Long)
}

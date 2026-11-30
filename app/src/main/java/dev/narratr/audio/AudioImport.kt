package dev.narratr.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import dev.narratr.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID

/** Decode from a read-only document into the same immutable PCM format as microphone takes. */
internal suspend fun importAudio(context: Context, uri: Uri, repository: ProjectRepository): ProjectSnapshot =
    withContext(Dispatchers.IO) {
        val title = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotEmpty() } ?: "Imported audio"
        val id = UUID.randomUUID().toString()
        val stage = File(context.cacheDir, "import-$id")
        check(stage.mkdir()) { "Could not prepare the import" }
        val folder = File(context.filesDir, "recordings/$id")
        var published = false
        try {
            val job = currentCoroutineContext()
            fun decode(preferSoftware: Boolean) = ImportChunks(stage, id).use { chunks ->
                decodeAudio(context, uri, { job.ensureActive() }, preferSoftware, chunks::write)
                chunks.close()
                chunks.files
            }
            val files = try {
                decode(preferSoftware = false)
            } catch (hardware: HardwareDecoderFailure) {
                job.ensureActive()
                // Start from the original document and discard every chunk from the first decoder.
                check(stage.deleteRecursively() && stage.mkdir()) { "Could not restart the import" }
                try {
                    decode(preferSoftware = true)
                } catch (error: Exception) {
                    error.addSuppressed(hardware)
                    throw error
                }
            }
            require(files.isNotEmpty()) { "The file contains no audio" }
            folder.parentFile?.mkdirs()
            check(stage.renameTo(folder)) { "Could not save the imported audio" }
            // Validate after moving the files out of the evictable cache.
            check(files.all { chunk ->
                File(folder, chunk.relativePath.substringAfterLast('/')).length() == chunk.frameCount * 2
            }) { "An imported audio chunk is missing or incomplete" }
            withContext(NonCancellable) {
                repository.createProject(title, SourceTake(id, TakeKind.RECORDING, files, finished = true))
                    .also { published = true }
            }
        } finally {
            stage.deleteRecursively()
            if (!published) folder.deleteRecursively()
        }
    }

private class ImportChunks(private val directory: File, private val id: String) : AutoCloseable {
    val files = mutableListOf<PcmChunk>()
    private var output: FileOutputStream? = null
    private var bytes = 0
    private fun name() = "%012d.pcm".format(Locale.ROOT, files.size)

    fun write(data: ByteBuffer) {
        while (data.hasRemaining()) {
            val stream = output ?: FileOutputStream(File(directory, name())).also { output = it }
            val end = data.limit()
            data.limit(data.position() + minOf(end - data.position(), 4 * 1024 * 1024 - bytes))
            while (data.hasRemaining()) bytes += stream.channel.write(data)
            data.limit(end)
            if (bytes == 4 * 1024 * 1024) close()
        }
    }

    override fun close() {
        val stream = output ?: return
        output = null
        stream.use { it.fd.sync() }
        files += PcmChunk("recordings/$id/${name()}", bytes / 2L)
        bytes = 0
    }
}

private class HardwareDecoderFailure(cause: Exception) : IOException("Hardware audio decoder failed", cause)

private class UnsupportedDecodedAudio : IllegalArgumentException("Unsupported decoded audio format")

private fun findDecoder(format: MediaFormat, mime: String, matches: (MediaCodecInfo) -> Boolean): String? =
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
        if (info.isEncoder || info.isAlias || !matches(info)) return@firstOrNull false
        val type = info.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) } ?: return@firstOrNull false
        info.getCapabilitiesForType(type).isFormatSupported(format)
    }?.name

@OptIn(UnstableApi::class)
private fun decodeAudio(
    context: Context, uri: Uri, checkActive: () -> Unit, preferSoftware: Boolean, write: (ByteBuffer) -> Unit,
) {
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    var hardware = false
    try {
        extractor.setDataSource(context, uri, null)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: error("No supported audio track in this file")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
        val name = when {
            preferSoftware -> findDecoder(format, mime) { it.isSoftwareOnly }
            mime != MediaFormat.MIMETYPE_AUDIO_RAW -> findDecoder(format, mime) { it.isHardwareAccelerated }
            else -> null
        }
        hardware = name != null && !preferSoftware
        val codec = try {
            (name?.let(MediaCodec::createByCodecName) ?: MediaCodec.createDecoderByType(mime)).also {
                decoder = it
                it.configure(format, null, null, 0)
                it.start()
            }
        } catch (error: Exception) {
            if (hardware && (error is IOException || error is IllegalArgumentException || error is IllegalStateException)) {
                throw HardwareDecoderFailure(error)
            }
            throw error
        }
        var inputDone = false
        val info = MediaCodec.BufferInfo()
        var convert: MonoConverter? = null
        while (true) {
            checkActive()
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val buffer = requireNotNull(codec.getInputBuffer(input))
                    val count = extractor.readSampleData(buffer, 0)
                    inputDone = count < 0
                    codec.queueInputBuffer(input, 0, count.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                        if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (!inputDone) extractor.advance()
                }
            }
            val index = codec.dequeueOutputBuffer(info, 10_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                convert?.finish()
                convert = MonoConverter(codec.outputFormat, write)
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val buffer = requireNotNull(codec.getOutputBuffer(index))
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val converter = convert ?: MonoConverter(codec.outputFormat, write).also { convert = it }
                    converter.accept(buffer.order(ByteOrder.nativeOrder()))
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        convert?.finish()
    } catch (error: MediaCodec.CodecException) {
        if (hardware) throw HardwareDecoderFailure(error)
        throw error
    } catch (error: UnsupportedDecodedAudio) {
        if (hardware) throw HardwareDecoderFailure(error)
        throw error
    } finally {
        try {
            decoder?.release()
        } finally {
            extractor.release()
        }
    }
}

@OptIn(UnstableApi::class)
private class MonoConverter(format: MediaFormat, private val write: (ByteBuffer) -> Unit) {
    private val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    private val encoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
    private val mono = ByteBuffer.allocateDirect(AUDIO_BLOCK * 2).order(ByteOrder.nativeOrder())
    private val sonic = SonicAudioProcessor().apply {
        setOutputSampleRateHz(SAMPLE_RATE)
        configure(AudioProcessor.AudioFormat(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), 1, C.ENCODING_PCM_16BIT))
        flush()
    }
    init {
        if (channels <= 0 || (encoding != AudioFormat.ENCODING_PCM_FLOAT && encoding != AudioFormat.ENCODING_PCM_16BIT)) {
            throw UnsupportedDecodedAudio()
        }
    }
    fun accept(input: ByteBuffer) {
        if (channels == 1 && encoding == AudioFormat.ENCODING_PCM_16BIT && !sonic.isActive && input.remaining() % 2 == 0) {
            write(input)
            return
        }
        val frameBytes = channels * if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        while (input.remaining() >= frameBytes) {
            mono.clear()
            repeat(minOf(AUDIO_BLOCK, input.remaining() / frameBytes)) {
                var sum = 0.0
                repeat(channels) {
                    sum += if (encoding == AudioFormat.ENCODING_PCM_FLOAT) input.float * 32768.0 else input.short.toDouble()
                }
                mono.putShort((sum / channels).toInt().coerceIn(-32768, 32767).toShort())
            }
            mono.flip()
            if (sonic.isActive) {
                sonic.queueInput(mono)
                write(sonic.output)
            } else write(mono)
        }
    }
    fun finish() {
        if (sonic.isActive) {
            sonic.queueEndOfStream()
            write(sonic.output)
        }
        sonic.reset()
    }
}

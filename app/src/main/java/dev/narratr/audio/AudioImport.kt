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
            syncDirectory(folder)
            syncDirectory(checkNotNull(folder.parentFile))
            syncDirectory(context.filesDir)
            job.ensureActive()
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

private class UnsupportedDecodedAudio(message: String = "Unsupported decoded audio format") : IllegalArgumentException(message)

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
            var fedInput = false
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(0)
                if (input >= 0) {
                    val buffer = requireNotNull(codec.getInputBuffer(input))
                    val count = extractor.readSampleData(buffer, 0)
                    inputDone = count < 0
                    codec.queueInputBuffer(input, 0, count.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                        if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    fedInput = true
                    if (!inputDone) extractor.advance()
                }
            }
            // Fill the decoder pipeline without a timed wait for each input packet.
            val index = codec.dequeueOutputBuffer(info, if (fedInput) 0 else 10_000)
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
    private val sonic = SonicAudioProcessor().apply {
        setOutputSampleRateHz(SAMPLE_RATE)
        configure(AudioProcessor.AudioFormat(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), 1, C.ENCODING_PCM_16BIT))
        flush()
    }
    private val downmix = PcmDownmix(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
        format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)) { mono ->
        if (sonic.isActive) {
            sonic.queueInput(mono)
            write(sonic.output)
        } else write(mono)
    }

    fun accept(input: ByteBuffer) = downmix.accept(input)

    fun finish() {
        downmix.finish()
        if (sonic.isActive) {
            sonic.queueEndOfStream()
            write(sonic.output)
        }
        sonic.reset()
    }
}

/** Decoder output buffers can split interleaved frames at any byte. */
internal class PcmDownmix(private val channels: Int, private val encoding: Int, private val emit: (ByteBuffer) -> Unit) {
    private val sampleBytes = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
        else -> throw UnsupportedDecodedAudio()
    }
    init {
        if (channels <= 0) throw UnsupportedDecodedAudio()
    }

    private val frameBytes = Math.multiplyExact(channels, sampleBytes)
    private val partial = ByteBuffer.allocate(frameBytes).order(ByteOrder.LITTLE_ENDIAN)
    private val mono = ByteBuffer.allocateDirect(AUDIO_BLOCK * 2).order(ByteOrder.LITTLE_ENDIAN)

    fun accept(input: ByteBuffer) {
        input.order(ByteOrder.LITTLE_ENDIAN)
        val limit = input.limit()
        if (partial.position() != 0) {
            input.limit(input.position() + minOf(partial.remaining(), input.remaining()))
            partial.put(input)
            input.limit(limit)
            if (partial.hasRemaining()) return
            partial.flip()
            downmixFrames(partial)
            partial.clear()
        }
        val trailing = input.remaining() % frameBytes
        input.limit(limit - trailing)
        if (input.hasRemaining()) downmixFrames(input)
        input.limit(limit)
        partial.put(input)
    }

    private fun downmixFrames(input: ByteBuffer) {
        if (channels == 1 && encoding == AudioFormat.ENCODING_PCM_16BIT) {
            emit(input)
            return
        }
        while (input.hasRemaining()) {
            mono.clear()
            repeat(minOf(AUDIO_BLOCK, input.remaining() / frameBytes)) {
                var sum = 0.0
                repeat(channels) {
                    sum += when (encoding) {
                        AudioFormat.ENCODING_PCM_8BIT -> (((input.get().toInt() and 255) - 128) * 256).toDouble()
                        AudioFormat.ENCODING_PCM_16BIT -> input.short.toDouble()
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                            val low = input.short.toInt() and 0xffff
                            ((input.get().toInt() shl 16) or low) / 256.0
                        }
                        AudioFormat.ENCODING_PCM_32BIT -> input.int / 65536.0
                        else -> input.float * 32768.0
                    }
                }
                mono.putShort((sum / channels).toInt().coerceIn(-32768, 32767).toShort())
            }
            mono.flip()
            emit(mono)
        }
    }

    fun finish() {
        if (partial.position() != 0) throw UnsupportedDecodedAudio("Decoded audio ended inside a sample frame")
    }
}

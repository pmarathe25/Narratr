package dev.narratr.audio

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.*
import dev.narratr.export.Mp3Range
import dev.narratr.export.encodeMp3
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class AudioImportTest {
    @Test fun stereoWavStaysIntactThroughImportEditBypassAndRemoval() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = ProjectRepository.open(context)
        val file = File.createTempFile("narration", ".wav", context.cacheDir)
        val samples = ShortArray(44100) { ((it % 200 - 100) * 25).toShort() }
        val wav = wave(samples, 44100, channels = 2)
        file.writeBytes(wav)
        var id: String? = null
        try {
            val book = importAudio(context, Uri.fromFile(file), repo)
            id = book.id
            assertTrue(kotlin.math.abs(book.durationFrames - SAMPLE_RATE) <= 2)
            val source = File(context.filesDir, book.takes.single().chunks.single().relativePath)
            val originalPcm = source.readBytes()
            val range = TimelineLayout(book.timeline.spans).passage(2000, 10000)
            val effect = AudioEffect(EffectKind.TEMPO, range, .8)
            val edited = repo.changeEffect(book.id, effect)
            assertEquals(book.durationFrames + 2000, edited.durationFrames)
            val read = requireNotNull(repo.getProject(book.id))
            assertTrue(effect in read.timeline.effectRack())
            assertEquals(book.durationFrames, repo.changeEffect(book.id, effect.copy(enabled = false)).durationFrames)
            assertEquals(edited.durationFrames, repo.undo(book.id).durationFrames)
            assertEquals(book.durationFrames, repo.changeEffect(book.id, effect, remove = true).durationFrames)
            assertArrayEquals(originalPcm, source.readBytes())
            assertArrayEquals(wav, file.readBytes())
        } finally {
            id?.let { repo.deleteProject(it) }
            file.delete()
        }
        Unit
    }

    @Test fun nativeRateMonoImportPreservesEachSampleAcrossChunkBoundaries() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = ProjectRepository.open(context)
        val file = File.createTempFile("mono-narration", ".wav", context.cacheDir)
        val frames = 2 * 1024 * 1024 + 13
        val buffer = ByteBuffer.allocate(2 * AUDIO_BLOCK).order(ByteOrder.LITTLE_ENDIAN)
        fun sample(frame: Int) = (frame * 733).toShort()
        var id: String? = null
        try {
            file.outputStream().use { output ->
                output.write(waveHeader(2 * frames, SAMPLE_RATE, channels = 1))
                for (start in 0 until frames step AUDIO_BLOCK) {
                    buffer.clear()
                    repeat(minOf(AUDIO_BLOCK, frames - start)) { buffer.putShort(sample(start + it)) }
                    output.write(buffer.array(), 0, buffer.position())
                }
            }
            val book = importAudio(context, Uri.fromFile(file), repo)
            id = book.id
            assertEquals(frames.toLong(), book.durationFrames)
            val chunks = book.takes.single().chunks
            assertEquals(listOf(2L * 1024 * 1024, 13L), chunks.map { it.frameCount })
            var frame = 0
            for (chunk in chunks) {
                DataInputStream(File(context.filesDir, chunk.relativePath).inputStream().buffered()).use { input ->
                    var remaining = chunk.frameCount.toInt()
                    while (remaining > 0) {
                        val count = minOf(AUDIO_BLOCK, remaining)
                        input.readFully(buffer.array(), 0, count * 2)
                        buffer.clear()
                        repeat(count) {
                            val expected = sample(frame)
                            val actual = buffer.getShort()
                            if (actual != expected) assertEquals("Imported sample at frame $frame", expected, actual)
                            frame++
                        }
                        remaining -= count
                    }
                    assertEquals(-1, input.read())
                }
            }
            assertEquals(frames, frame)
        } finally {
            id?.let { repo.deleteProject(it) }
            file.delete()
        }
        Unit
    }

    @Test fun compressedAudioImportsAtTheWorkingRateWithItsPitchIntact() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = ProjectRepository.open(context)
        val file = File.createTempFile("compressed-narration", ".mp3", context.cacheDir)
        val samples = ShortArray(SAMPLE_RATE) { (10_000 * sin(2 * PI * 440 * it / SAMPLE_RATE)).toInt().toShort() }
        val frames = samples.size.toLong()
        var id: String? = null
        try {
            encodeMp3(context.cacheDir, frames, listOf(Mp3Range(frames, null)),
                renderMastered = { emit -> emit(samples, samples.size) },
                publish = { encoded, _ -> encoded.copyTo(file, overwrite = true) })
            val book = importAudio(context, Uri.fromFile(file), repo)
            id = book.id
            // Decoders may expose the MP3 encoder's priming and padding.
            assertTrue(book.durationFrames in (frames - 1152)..(frames + 3 * 1152))
            val input = ShortArray(AUDIO_BLOCK)
            PcmFiles(context.filesDir, book.takes).use { pcm ->
                pcm.read(book.takes.single(), SAMPLE_RATE / 2L, input, input.size)
            }
            val crossings = (1 until input.size).count { input[it - 1] <= 0 && input[it] > 0 }
            assertTrue("Expected 440 Hz in the imported samples, measured $crossings crossings", crossings in 36..39)
        } finally {
            id?.let { repo.deleteProject(it) }
            file.delete()
        }
        Unit
    }

    private fun wave(samples: ShortArray, sampleRate: Int, channels: Int): ByteArray {
        val dataBytes = samples.size * channels * 2
        return ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(waveHeader(dataBytes, sampleRate, channels))
            samples.forEach { sample -> repeat(channels) { putShort(sample) } }
        }.array()
    }

    private fun waveHeader(dataBytes: Int, sampleRate: Int, channels: Int): ByteArray {
        val frameBytes = channels * 2
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataBytes)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * frameBytes)
            putShort(frameBytes.toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(dataBytes)
        }.array()
    }
}

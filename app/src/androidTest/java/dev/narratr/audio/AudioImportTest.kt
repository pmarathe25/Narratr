package dev.narratr.audio

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
        val samples = ShortArray(2 * 1024 * 1024 + 13) { (it * 733).toShort() }
        val wav = wave(samples, SAMPLE_RATE, channels = 1)
        var id: String? = null
        try {
            file.writeBytes(wav)
            val book = importAudio(context, Uri.fromFile(file), repo)
            id = book.id
            assertEquals(samples.size.toLong(), book.durationFrames)
            val chunks = book.takes.single().chunks
            assertEquals(listOf(2L * 1024 * 1024, 13L), chunks.map { it.frameCount })
            var start = 44
            for (chunk in chunks) {
                val end = start + 2 * chunk.frameCount.toInt()
                assertArrayEquals(wav.copyOfRange(start, end), File(context.filesDir, chunk.relativePath).readBytes())
                start = end
            }
        } finally {
            id?.let { repo.deleteProject(it) }
            file.delete()
        }
        Unit
    }

    private fun wave(samples: ShortArray, sampleRate: Int, channels: Int): ByteArray {
        val frameBytes = channels * 2
        val dataBytes = samples.size * frameBytes
        return ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(capacity() - 8)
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
            samples.forEach { sample -> repeat(channels) { putShort(sample) } }
        }.array()
    }
}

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
        val wav = ByteBuffer.allocate(44 + samples.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(2); putInt(44100); putInt(44100 * 4)
            putShort(4); putShort(16); put("data".toByteArray()); putInt(samples.size * 4)
            samples.forEach { putShort(it); putShort(it) }
        }.array()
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
}

package dev.narratr

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.*
import dev.narratr.export.*
import java.io.File
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditedAudioExportTest {
    @Test
    fun editedPassageAcrossChunkAndSectionRendersAtRecordedPitchInBothMp3Modes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "audio-test-" + UUID.randomUUID()).apply { mkdir() }
        try {
            val second = SAMPLE_RATE.toLong()
            // The split is deliberately between two nonzero samples, inside the slowed phrase.
            val split = 8 * SAMPLE_RATE + 17
            val total = 16 * SAMPLE_RATE
            val pcm = ByteArray(total * 2)
            for (frame in 0 until total) {
                val frequency = if (frame < 14 * SAMPLE_RATE) 440.0 else 660.0
                val sample = (10_000 * sin(2 * PI * frequency * frame / SAMPLE_RATE)).toInt()
                pcm[2 * frame] = sample.toByte()
                pcm[2 * frame + 1] = (sample shr 8).toByte()
            }
            File(folder, "first.pcm").writeBytes(pcm.copyOfRange(0, 2 * split))
            File(folder, "second.pcm").writeBytes(pcm.copyOfRange(2 * split, pcm.size))
            File(folder, "unbroken.pcm").writeBytes(pcm)
            val take = SourceTake(
                "voice", TakeKind.RECORDING,
                listOf(PcmChunk("first.pcm", split.toLong()), PcmChunk("second.pcm", (total - split).toLong())),
                finished = true,
            )
            val source = TimelineState(
                spans = listOf(TimelineSpan(take.id, 0, total.toLong())),
                sections = listOf(Section("a", "Beginning", 0), Section("b", "Middle", 8 * second), Section("c", "Ending", 14 * second)),
                flags = listOf(ReviewFlag("f", "Listen", 15 * second)),
                listeningFrame = 15 * second,
            )
            val edited = TimelineEditor.tempo(source, 2 * second, 14 * second, 0.8)
            val book = ProjectSnapshot("test", "Reading", listOf(take), edited)
            assertEquals(19 * second, book.durationFrames)
            assertEquals(listOf(0L, 19 * second / 2, 17 * second), edited.sections.map { it.frame })
            assertEquals(18 * second, edited.flags.single().frame)
            assertEquals(18 * second, edited.listeningFrame)

            val renderer = AudioRenderer(folder)
            fun preview(project: ProjectSnapshot): ShortArray {
                val samples = ShortArray(SAMPLE_RATE)
                var written = 0
                renderer.render(project, 9 * second, 10 * second) { block, count ->
                    block.copyInto(samples, written, 0, count)
                    written += count
                }
                assertEquals(SAMPLE_RATE, written)
                return samples
            }
            val preview = preview(book)
            val contiguous = book.copy(takes = listOf(take.copy(chunks = listOf(PcmChunk("unbroken.pcm", total.toLong())))))
            assertArrayEquals(preview(contiguous), preview)
            val crossings = (1 until preview.size).count { preview[it - 1] <= 0 && preview[it] > 0 }
            assertTrue("Expected 440 Hz, measured $crossings", crossings in 436..444)

            val mastering = renderer.scanMastering(book)
            val render: suspend ((ShortArray, Int) -> Unit) -> Unit = { emit ->
                renderer.render(book, mastering = mastering, emit = emit)
            }
            val whole = File(folder, "Reading.mp3")
            Mp3Exporter(context).export(ExportDestination.WholeBook(Uri.fromFile(whole)), book.durationFrames, renderMastered = render)
            assertEquals(book.durationFrames, decodedLength(whole))

            val sections = edited.sections.map { ExportSection(it.title, it.frame) }
            val output = mutableListOf<Pair<String, Long>>()
            encodeMp3(folder, book.durationFrames, sectionMp3Ranges(book.durationFrames, sections), render) { file, name ->
                output += requireNotNull(name) to decodedLength(file)
            }
            assertEquals(listOf("001 - Beginning.mp3", "002 - Middle.mp3", "003 - Ending.mp3"), output.map { it.first })
            assertEquals(listOf(19 * second / 2, 15 * second / 2, 2 * second), output.map { it.second })
        } finally {
            folder.deleteRecursively()
        }
        Unit
    }

    @Test
    fun cancelAtTheEndOfEncodingLeavesTheSelectedDocumentIntact() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val document = File.createTempFile("cancel-export-", ".mp3", context.cacheDir)
        try {
            document.writeText("original contents")
            val exporter = Mp3Exporter(context) { throw CancellationException("Canceled before saving") }
            try {
                exporter.export(ExportDestination.WholeBook(Uri.fromFile(document)), SAMPLE_RATE.toLong()) { emit ->
                    emit(ShortArray(SAMPLE_RATE), SAMPLE_RATE)
                }
                fail("Expected export cancellation")
            } catch (_: CancellationException) {
                assertEquals("original contents", document.readText())
            }
        } finally {
            document.delete()
        }
        Unit
    }

    /** MPEG-1 mono Info header, followed by LAME's gapless encoder delay and end padding. */
    private fun decodedLength(file: File): Long {
        val bytes = ByteArray(256)
        java.io.DataInputStream(file.inputStream()).use { it.readFully(bytes) }
        val info = 21
        assertTrue(String(bytes, info, 4, Charsets.US_ASCII) in setOf("Info", "Xing"))
        fun uint(offset: Int): Long = (0..3).fold(0L) { value, i -> (value shl 8) or (bytes[offset + i].toLong() and 255) }
        val flags = uint(info + 4).toInt()
        assertTrue(flags and 1 != 0)
        val count = uint(info + 8)
        val lame = info + 8 + listOf(4, 4, 100, 4).mapIndexed { i, size -> if (flags and (1 shl i) != 0) size else 0 }.sum()
        val delay = ((bytes[lame + 21].toInt() and 255) shl 4) or ((bytes[lame + 22].toInt() and 255) shr 4)
        val padding = ((bytes[lame + 22].toInt() and 15) shl 8) or (bytes[lame + 23].toInt() and 255)
        return count * 1152 - delay - padding
    }
}

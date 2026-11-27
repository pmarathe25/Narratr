package dev.narratr.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Mp3RangesTest {
    @Test
    fun sectionsKeepOriginalNumbersAndSkipEmptyRanges() {
        assertEquals(
            listOf(Mp3Range(52_448, "001 - Introduction.mp3"), Mp3Range(97_003, "003 - Retake_ Part 2.mp3")),
            sectionMp3Ranges(
                97_003,
                listOf(
                    ExportSection("Introduction", 0),
                    ExportSection("Empty", 52_448),
                    ExportSection("Retake: Part 2", 52_448),
                    ExportSection("Waiting for narration", 97_003),
                ),
            ),
        )
    }

    @Test
    fun namesSortInBookOrderBeyondNineHundredNinetyNineSections() {
        val sections = List(1000) { ExportSection("Same title", it.toLong()) }
        val names = sectionMp3Ranges(1000, sections).map { checkNotNull(it.fileName) }
        assertEquals("0001 - Same title.mp3", names.first())
        assertEquals("1000 - Same title.mp3", names.last())
        assertEquals(names, names.sorted())
    }

    @Test
    fun limitsUtf8NamesWithoutSplittingAUnicodeCharacter() {
        assertEquals("Audiobook.mp3", wholeBookMp3Name(".. "))
        val title = "🚀".repeat(36)
        val fileName = wholeBookMp3Name(title)
        assertEquals("🚀".repeat(30) + ".mp3", fileName)
        assertTrue(fileName.toByteArray(Charsets.UTF_8).size <= 124)
    }
}

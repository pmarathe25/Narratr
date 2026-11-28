package dev.narratr.export

data class ExportSection(val title: String, val startFrame: Long)

internal data class Mp3Range(val endFrame: Long, val fileName: String?)

fun wholeBookMp3Name(title: String): String = "${safeMp3Title(title, "Audiobook")}.mp3"

internal fun sectionMp3Ranges(totalFrames: Long, sections: List<ExportSection>): List<Mp3Range> {
    require(totalFrames > 0 && sections.firstOrNull()?.startFrame == 0L) {
        "Sections must start at the beginning of the book."
    }
    val numberWidth = maxOf(3, sections.size.toString().length)
    return sections.mapIndexedNotNull { index, section ->
        val end = sections.getOrNull(index + 1)?.startFrame ?: totalFrames
        require(end in section.startFrame..totalFrames) {
            "Section starts must be ordered and within the book."
        }
        if (end == section.startFrame) {
            null
        } else {
            val number = (index + 1).toString().padStart(numberWidth, '0')
            val title = safeMp3Title(section.title, "Section")
            Mp3Range(end, "$number - $title.mp3")
        }
    }
}

private fun safeMp3Title(title: String, fallback: String): String {
    val sanitized = buildString(120) {
        var offset = 0
        var bytes = 0
        while (offset < title.length) {
            val start = offset
            val codePoint = title.codePointAt(start)
            offset += Character.charCount(codePoint)
            val character = title[start]
            val unsafe = character.isISOControl() || character in "/\\:*?\"<>|"
            if (isEmpty() && !unsafe && (character.isWhitespace() || character == '.')) continue
            val byteCount = when {
                unsafe || codePoint <= 0x7f -> 1
                codePoint <= 0x7ff -> 2
                codePoint <= 0xffff -> 3
                else -> 4
            }
            if (bytes + byteCount > 120) break
            if (unsafe) append('_') else append(title, start, offset)
            bytes += byteCount
        }
    }
    return sanitized.trimEnd { it.isWhitespace() || it == '.' }.ifEmpty { fallback }
}

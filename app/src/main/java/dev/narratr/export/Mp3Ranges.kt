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
    // Preserve Unicode characters while limiting bytes for folders backed by filesystems.
    val sanitized = title.map { character ->
        if (character.isISOControl() || character in "/\\:*?\"<>|") '_' else character
    }.joinToString("").trim { it.isWhitespace() || it == '.' }
    var offset = 0
    var bytes = 0
    while (offset < sanitized.length) {
        val codePoint = sanitized.codePointAt(offset)
        val byteCount = when {
            codePoint <= 0x7f -> 1
            codePoint <= 0x7ff -> 2
            codePoint <= 0xffff -> 3
            else -> 4
        }
        if (bytes + byteCount > 120) break
        bytes += byteCount
        offset += Character.charCount(codePoint)
    }
    return sanitized.substring(0, offset).trimEnd { it.isWhitespace() || it == '.' }
        .ifEmpty { fallback }
}

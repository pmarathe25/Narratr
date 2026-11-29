package dev.narratr.data

/** Translate only the part of a passage inside the switched take. Source-frame
 * coordinates are independent of tempo and remembered per version to avoid rounding drift. */
internal class TakePassages(private val old: TakeVersion, private val next: TakeVersion, initial: List<TakePassageLink>) {
    private fun raw(version: TakeVersion) = TimelineLayout(version.spans.map { TimelineSpan(it.takeId, it.sourceStart, it.sourceEnd) })
    private val source = raw(old)
    private val byTake = source.intersecting(0, source.duration).groupBy { it.span.takeId }
    private val target = raw(next)
    private val saved = initial.toMutableList()
    val links: List<TakePassageLink> get() = saved.toList()

    fun remap(scope: EffectScope): EffectScope {
        if (scope.passage.isEmpty()) return scope
        val output = mutableListOf<SourceRange>()
        fun append(part: SourceRange) {
            val previous = output.lastOrNull()
            if (previous?.takeId == part.takeId && previous.until == part.from) output[output.lastIndex] = previous.copy(until = part.until)
            else output += part
        }
        var from = -1L
        var until = -1L
        fun flush() {
            if (from < 0) return
            val range = mappedInterval(from, until)
            target.passage(range.from, range.until).passage.forEach(::append)
            from = -1L
            until = -1L
        }
        for (part in scope.passage) {
            var position = part.from
            for (piece in byTake[part.takeId].orEmpty()) {
                val a = maxOf(position, piece.span.sourceStart)
                val b = minOf(part.until, piece.span.sourceEnd)
                if (a >= b) continue
                if (position < a) {
                    flush()
                    append(part.copy(from = position, until = a))
                }
                val rawStart = piece.start + a - piece.span.sourceStart
                if (until != rawStart) flush()
                if (from < 0) from = rawStart
                until = rawStart + b - a
                position = b
            }
            if (position < part.until) {
                flush()
                append(part.copy(from = position))
            }
        }
        flush()
        return scope.copy(passage = output)
    }

    private fun mappedInterval(from: Long, until: Long): TakeSourceInterval {
        val current = TakeSourceInterval(from, until, source.duration)
        val index = saved.indexOfFirst { it.positions[old.id] == current }
        val known = saved.getOrNull(index)?.positions.orEmpty()
        known[next.id]?.takeIf { it.length == target.duration }?.let { return it }
        val a = TimelineEditor.proportionalFrame(from, target.duration, source.duration).coerceAtMost(target.duration - 1)
        val b = TimelineEditor.proportionalFrame(until, target.duration, source.duration).coerceAtLeast(a + 1)
        val result = TakeSourceInterval(a, b, target.duration)
        val link = TakePassageLink(known + (old.id to current) + (next.id to result))
        if (index == -1) saved += link else saved[index] = link
        return result
    }
}

package dev.narratr.data

import java.math.BigInteger
import kotlin.math.roundToLong

object TimelineEditor {
    fun tempo(timeline: TimelineState, start: Long, end: Long, rate: Double): TimelineState {
        require(rate in 0.5..2.0) { "Tempo must be between 0.5× and 2.0×" }
        val newRate = (rate * 1_000_000).roundToLong() / 1_000_000.0
        if (timeline.effects != null) {
            requireRange(timeline, start, end)
            val scope = TimelineLayout(timeline.spans).passage(start, end)
            return timeline.changeEffect(AudioEffect(EffectKind.TEMPO, scope, newRate))
        }
        return editSpans(timeline, start, end) { it.copy(rate = newRate, tempoEnabled = true) }
    }

    fun setTempoEnabled(timeline: TimelineState, start: Long, end: Long, enabled: Boolean): TimelineState {
        if (timeline.effects != null) return timeline.editRackRange(start, end, setOf(EffectKind.TEMPO)) { _, effect ->
            effect?.takeIf { it.value != 1.0 }?.copy(enabled = enabled)
        }
        return editSpans(timeline, start, end) { if (it.rate == 1.0) it else it.copy(tempoEnabled = enabled) }
    }

    fun setCleanupEnabled(timeline: TimelineState, start: Long, end: Long, enabled: Boolean): TimelineState {
        if (timeline.effects != null) return timeline.editRackRange(start, end, setOf(EffectKind.NOISE, EffectKind.RUMBLE)) { _, effect ->
            effect?.copy(enabled = enabled)
        }
        return editSpans(timeline, start, end, remapTiming = false) {
            it.copy(cleanupEnabled = if (enabled) null else false)
        }
    }

    private fun editSpans(
        timeline: TimelineState,
        start: Long,
        end: Long,
        remapTiming: Boolean = true,
        edit: (TimelineSpan) -> TimelineSpan,
    ): TimelineState {
        requireRange(timeline, start, end)
        val before = TimelineLayout(timeline.spans)
        val cutStart = before.snapToSourceFrame(start)
        val cutEnd = before.snapToSourceFrame(end)
        if (cutStart == cutEnd) return timeline

        val spans = before.splitAt(cutStart, cutEnd).map { piece ->
            if (piece.start < cutEnd && piece.end > cutStart) edit(piece.span)
            else piece.span
        }.coalesced()
        if (spans == timeline.spans) return timeline
        if (!remapTiming) return timeline.copy(spans = spans)
        return retime(timeline, before, spans)
    }

    internal fun retime(timeline: TimelineState, before: TimelineLayout, spans: List<TimelineSpan>): TimelineState {
        if (spans == timeline.spans) return timeline
        val after = TimelineLayout(spans)
        val joins = timeline.joins.map { it.copy(frame = after.mapFrame(before, it.frame)) }
        return remap(timeline, before, after, joins) { frame, anchor ->
            val mapped = after.frameOf(anchor)
            if (mapped != null) LocatedFrame(mapped, anchor) else {
                val fallback = after.mapFrame(before, frame)
                LocatedFrame(fallback, after.anchorAt(fallback))
            }
        }
    }

    fun gain(timeline: TimelineState, start: Long, end: Long, adjustmentDb: Double): TimelineState {
        requireRange(timeline, start, end)
        require(adjustmentDb in -12.0..12.0) { "Choose a gain adjustment between −12 and +12 dB" }
        if (adjustmentDb == 0.0) return timeline
        if (timeline.effects != null) return timeline.editRackRange(start, end, setOf(EffectKind.GAIN)) { kind, effect ->
            val current = effect?.takeIf { it.enabled }?.value ?: 0.0
            AudioEffect(kind, EffectScope(), current + adjustmentDb, gainBeforeMastering = effect?.gainBeforeMastering ?: true)
        }
        val layout = TimelineLayout(timeline.spans)
        val from = layout.snapToSourceFrame(start)
        val to = layout.snapToSourceFrame(end)
        require(from < to) { "Select a range containing source audio" }
        val spans = layout.splitAt(from, to).map { piece ->
            if (piece.start >= from && piece.end <= to) piece.span.copy(gainDb = piece.span.gainDb + adjustmentDb)
            else piece.span
        }
        return timeline.copy(spans = spans.coalesced())
    }

    fun retake(
        timeline: TimelineState,
        start: Long,
        end: Long,
        replacement: TimelineSpan,
        fadeFrames: Long = DEFAULT_FADE_FRAMES,
    ): TimelineState {
        require(replacement.rate == 1.0) { "A retake starts at its recorded pace" }
        require(fadeFrames >= 0L) { "Invalid crossfade length" }
        requireRange(timeline, start, end)
        return replaceAudio(timeline, start, end, listOf(replacement),
            listOf(TimelineJoin(0, fadeFrames), TimelineJoin(replacement.frameCount, fadeFrames)))
    }

    fun remove(timeline: TimelineState, start: Long, end: Long): TimelineState {
        requireRange(timeline, start, end)
        return replaceAudio(timeline, start, end, emptyList(), emptyList())
    }

    internal fun replaceAudio(
        timeline: TimelineState, start: Long, end: Long, replacement: List<TimelineSpan>, relativeJoins: List<TimelineJoin>,
    ): TimelineState {
        require(start >= 0L && start <= end && end <= timeline.durationFrames) { "Invalid timeline range" }
        if (start == end && replacement.isEmpty()) return timeline
        val before = TimelineLayout(timeline.spans)
        val cutStart = before.snapToSourceFrame(start)
        val cutEnd = before.snapToSourceFrame(end)
        require(cutStart < cutEnd || start == end) { "Select a range containing source audio" }

        val pieces = before.splitAt(cutStart, cutEnd)
        val spans = (pieces.filter { it.end <= cutStart }.map { it.span } +
            replacement + pieces.filter { it.start >= cutEnd }.map { it.span }).coalesced()
        val after = TimelineLayout(spans)
        val inserted = replacement.sumOf { it.frameCount }
        val replacementEnd = Math.addExact(cutStart, inserted)
        val delta = replacementEnd - cutEnd
        val joins = timeline.joins
            .filter { it.frame < cutStart || it.frame > cutEnd }
            .map { if (it.frame > cutEnd) it.copy(frame = it.frame + delta) else it }
            .toMutableList()
        joins += relativeJoins.map { it.copy(frame = cutStart + it.frame) }

        // Regions wholly inside the replaced audio return if that audio is restored by undo or take switching.
        val retained = timeline.takePlacements.filterValues {
            it.start < cutStart || it.end > cutEnd || (it.start == it.end && (it.start == cutStart || it.start == cutEnd))
        }
        return remap(timeline.copy(takePlacements = retained), before, after, joins) { frame, anchor ->
            when {
                frame < cutStart -> LocatedFrame(frame, anchor)
                frame == cutEnd && replacement.isEmpty() -> LocatedFrame(cutStart, after.anchorAt(cutStart))
                frame >= cutEnd -> LocatedFrame(frame + delta, anchor)
                else -> {
                    val newFrame = cutStart + proportionalFrame(
                        frame - cutStart, inserted, cutEnd - cutStart,
                    )
                    LocatedFrame(newFrame, after.anchorAt(newFrame))
                }
            }
        }
    }

    private fun requireRange(timeline: TimelineState, start: Long, end: Long) {
        require(start >= 0L && start < end && end <= timeline.durationFrames) { "Invalid timeline range" }
    }

    internal fun proportionalFrame(value: Long, scale: Long, divisor: Long): Long {
        val denominator = BigInteger.valueOf(divisor)
        return BigInteger.valueOf(value).multiply(BigInteger.valueOf(scale))
            .add(denominator.shiftRight(1)).divide(denominator).toLong()
    }

    private fun remap(
        state: TimelineState,
        before: TimelineLayout,
        after: TimelineLayout,
        joins: List<TimelineJoin>,
        map: (Long, SourcePosition?) -> LocatedFrame,
    ): TimelineState {
        val sectionPositions = mutableMapOf<String, SourcePosition>()
        val sections = state.sections.mapIndexed { index, section ->
            if (index == 0 && section.frame == 0L) section else {
                val position = map(section.frame, state.sectionPositions[section.id] ?: before.anchorAt(section.frame))
                position.anchor?.let { sectionPositions[section.id] = it }
                section.copy(frame = position.frame)
            }
        }.sortedBy { it.frame }
        val listening = map(state.listeningFrame, state.listeningPosition ?: before.anchorAt(state.listeningFrame))
        val placements = buildMap {
            for ((id, placement) in state.takePlacements) {
                val from = map(placement.start, before.anchorAt(placement.start)).frame
                val to = map(placement.end, before.anchorAt(placement.end)).frame
                if (from < to || placement.start == placement.end) put(id, placement.copy(start = from, end = to))
            }
        }
        return state.copy(
            spans = after.spans,
            joins = joins.filter { it.frame in 1 until after.duration }.distinctBy { it.frame }.sortedBy { it.frame },
            sections = sections,
            listeningFrame = listening.frame,
            sectionPositions = sectionPositions,
            listeningPosition = listening.anchor,
            takePlacements = placements,
        )
    }

    private data class LocatedFrame(val frame: Long, val anchor: SourcePosition?)
}

internal class TimelineLayout(val spans: List<TimelineSpan>) {
    private val placed: List<PlacedSpan> = buildList {
        var cursor = 0L
        for (span in spans) {
            val end = Math.addExact(cursor, span.frameCount)
            add(PlacedSpan(span, cursor, end))
            cursor = end
        }
    }
    internal val sourceIndex by lazy(LazyThreadSafetyMode.PUBLICATION) { SourceSpanIndex(placed) }

    val duration: Long = placed.lastOrNull()?.end ?: 0L

    private fun firstEndingAfter(frame: Long): Int {
        var low = 0
        var high = placed.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (frame < placed[middle].end) high = middle else low = middle + 1
        }
        return low
    }

    private fun containing(frame: Long): PlacedSpan? = placed.getOrNull(firstEndingAfter(frame)) ?: placed.lastOrNull()

    fun anchorAt(frame: Long): SourcePosition? {
        val position = containing(frame) ?: return null
        val localFrame = (frame - position.start).coerceIn(0L, position.span.frameCount)
        val sourceFrame = position.span.sourceAt(localFrame)
        return SourcePosition(
            position.span.takeId,
            sourceFrame,
            localFrame - position.span.outputOffset(sourceFrame),
            position.span.playbackRate,
        )
    }

    fun frameOf(anchor: SourcePosition?): Long? = anchor?.let { sourceIndex.frameOf(it) }

    fun mapFrame(from: TimelineLayout, frame: Long): Long = when (frame) {
        0L -> 0L
        from.duration -> duration
        else -> {
            val anchor = from.anchorAt(frame)
            if (frame in 0 until duration && anchor == anchorAt(frame)) frame
            else frameOf(anchor) ?: frame.coerceIn(0L, duration)
        }
    }

    fun snapToSourceFrame(frame: Long): Long {
        val position = containing(frame) ?: return frame
        return position.start + position.span.outputOffset(position.span.sourceAt(frame - position.start))
    }

    fun intersecting(start: Long, end: Long): List<PlacedSpan> {
        if (start >= end) return emptyList()
        return buildList {
            for (index in firstEndingAfter(start) until placed.size) {
                val position = placed[index]
                if (position.start >= end) break
                if (position.start < position.end) add(position)
            }
        }
    }

    fun splitAt(vararg cuts: Long): List<PlacedSpan> {
        if (cuts.isEmpty()) return placed
        val ordered = cuts.sortedArray()
        var index = 0
        return buildList {
            for (position in placed) {
                while (index < ordered.size && ordered[index] <= position.start) index++
                val span = position.span
                var start = span.sourceStart
                while (index < ordered.size && ordered[index] < position.end) {
                    val end = span.sourceAt(ordered[index++] - position.start)
                    if (end > start && end < span.sourceEnd) {
                        add(PlacedSpan(span.copy(sourceStart = start, sourceEnd = end),
                            position.start + span.outputOffset(start), position.start + span.outputOffset(end)))
                        start = end
                    }
                }
                add(if (start == span.sourceStart) position else PlacedSpan(span.copy(sourceStart = start),
                    position.start + span.outputOffset(start), position.end))
            }
        }
    }

    data class PlacedSpan(val span: TimelineSpan, val start: Long, val end: Long)
}

/** Source lookups also work on the pieces produced by splitting a timeline at section boundaries. */
internal class SourceSpanIndex(placed: List<TimelineLayout.PlacedSpan>) {
    private val byTake = placed.groupBy { it.span.takeId }.mapValues { TakeSpans(it.value) }

    private class TakeSpans(val pieces: List<TimelineLayout.PlacedSpan>) {
        // Repeated or reordered source material keeps its original timeline-order tie breaking.
        val ordered = (1 until pieces.size).all { pieces[it - 1].span.sourceEnd <= pieces[it].span.sourceStart }

        val sourceOrder = if (ordered) pieces else pieces.sortedBy { it.span.sourceStart }
        private val furthestEnds = if (ordered) null else LongArray(pieces.size).apply {
            var end = 0L
            for (i in indices) {
                end = maxOf(end, sourceOrder[i].span.sourceEnd)
                this[i] = end
            }
        }

        fun firstEndingAfter(source: Long): Int {
            var low = 0
            var high = pieces.size
            while (low < high) {
                val middle = low + (high - low) / 2
                val end = furthestEnds?.get(middle) ?: pieces[middle].span.sourceEnd
                if (end <= source) low = middle + 1 else high = middle
            }
            return low
        }
    }

    /** Visit every occurrence, in increasing source order even when the timeline repeats a take. */
    fun forSourceRange(range: SourceRange, visit: (TimelineLayout.PlacedSpan) -> Unit) {
        val take = byTake[range.takeId] ?: return
        val first = take.firstEndingAfter(range.from)
        for (i in first until take.sourceOrder.size) {
            val piece = take.sourceOrder[i]
            if (piece.span.sourceStart >= range.until) break
            if (piece.span.sourceEnd > range.from) visit(piece)
        }
    }

    fun frameOf(anchor: SourcePosition): Long? {
        val take = byTake[anchor.takeId] ?: return null
        val frame = anchor.sourceFrame
        val position = if (take.ordered) {
            val i = take.firstEndingAfter(frame)
            take.pieces.getOrNull(i)?.takeIf { frame >= it.span.sourceStart }
                ?: take.pieces.getOrNull(i - 1)?.takeIf { frame == it.span.sourceEnd }
        } else {
            take.pieces.firstOrNull { frame in it.span.sourceStart until it.span.sourceEnd }
                ?: take.pieces.lastOrNull { frame == it.span.sourceEnd }
        } ?: return null
        return position.start + position.span.anchoredOffset(anchor)
    }
}

/** Resolve one anchor without building an index for a historical edit. */
internal fun List<TimelineSpan>.frameOf(anchor: SourcePosition): Long? {
    var start = 0L
    var lastMatchingEnd: Long? = null
    for (span in this) {
        if (span.takeId == anchor.takeId) {
            if (anchor.sourceFrame in span.sourceStart until span.sourceEnd) return start + span.anchoredOffset(anchor)
            if (anchor.sourceFrame == span.sourceEnd) lastMatchingEnd = start + span.anchoredOffset(anchor)
        }
        start += span.frameCount
    }
    return lastMatchingEnd
}

private fun TimelineSpan.anchoredOffset(anchor: SourcePosition): Long {
    val offset = outputOffset(anchor.sourceFrame)
    if (playbackRate != anchor.referenceRate) return offset
    return offset + anchor.outputAdjustment.coerceIn(-offset, frameCount - offset)
}

internal fun List<TimelineSpan>.coalesced(): List<TimelineSpan> = buildList {
    for (span in this@coalesced) {
        val previous = lastOrNull()
        if (previous != null && previous.takeId == span.takeId &&
            previous.sourceEnd == span.sourceStart && previous.copy(sourceStart = span.sourceStart, sourceEnd = span.sourceEnd) == span
        ) {
            this[lastIndex] = previous.copy(sourceEnd = span.sourceEnd)
        } else {
            add(span)
        }
    }
}

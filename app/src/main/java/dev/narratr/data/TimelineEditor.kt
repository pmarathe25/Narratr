package dev.narratr.data

import java.math.BigInteger
import java.security.MessageDigest
import kotlin.math.roundToLong

object TimelineEditor {
    /** A stable identity for the source audio being replaced, across book timing and level edits. */
    internal fun retakePassage(timeline: TimelineState, start: Long, end: Long): RetakePassage? {
        if (start < 0L || end <= start || end > timeline.durationFrames) return null
        val layout = TimelineLayout(timeline.spans)
        val from = layout.snapToSourceFrame(start)
        val to = layout.snapToSourceFrame(end)
        if (from >= to) return null
        val source = layout.splitAt(from, to)
            .filter { it.start < to && it.end > from }
            .map { it.span.copy(rate = 1.0, gainDb = 0.0) }
            .coalesced()
        val digest = MessageDigest.getInstance("SHA-256")
        for (span in source) {
            // Length-prefix the ID because IDs in restored projects may contain separators.
            digest.update("${span.takeId.length}:${span.takeId}:${span.sourceStart}:${span.sourceEnd}\n".toByteArray(Charsets.UTF_8))
        }
        return RetakePassage(
            SourcePosition(source.first().takeId, source.first().sourceStart),
            SourcePosition(source.last().takeId, source.last().sourceEnd),
            digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) },
        )
    }

    fun tempo(timeline: TimelineState, start: Long, end: Long, rate: Double): TimelineState {
        require(rate in 0.5..2.0) { "Tempo must be between 0.5× and 2.0×" }
        requireRange(timeline, start, end)
        val newRate = (rate * 1_000_000).roundToLong() / 1_000_000.0
        val before = TimelineLayout(timeline.spans)
        val cutStart = before.snapToSourceFrame(start)
        val cutEnd = before.snapToSourceFrame(end)
        if (cutStart == cutEnd) return timeline

        val spans = before.splitAt(cutStart, cutEnd).map { piece ->
            if (piece.start < cutEnd && piece.end > cutStart) piece.span.copy(rate = newRate)
            else piece.span
        }.coalesced()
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

    fun retake(
        timeline: TimelineState,
        start: Long,
        end: Long,
        replacement: TimelineSpan,
        fadeFrames: Long = DEFAULT_FADE_FRAMES,
    ): TimelineState {
        requireRange(timeline, start, end)
        require(replacement.rate == 1.0) { "A retake starts at its recorded pace" }
        require(fadeFrames >= 0L) { "Invalid crossfade length" }
        val before = TimelineLayout(timeline.spans)
        val cutStart = before.snapToSourceFrame(start)
        val cutEnd = before.snapToSourceFrame(end)
        require(cutStart < cutEnd) { "Select a range containing source audio" }

        val pieces = before.splitAt(cutStart, cutEnd)
        val spans = pieces.filter { it.end <= cutStart }.map { it.span } +
            replacement + pieces.filter { it.start >= cutEnd }.map { it.span }
        val after = TimelineLayout(spans)
        val replacementEnd = Math.addExact(cutStart, replacement.frameCount)
        val delta = replacementEnd - cutEnd
        val joins = timeline.joins
            .filter { it.frame < cutStart || it.frame > cutEnd }
            .map { if (it.frame > cutEnd) it.copy(frame = it.frame + delta) else it }
            .toMutableList()
        if (cutStart > 0) joins += TimelineJoin(cutStart, fadeFrames)
        if (replacementEnd < after.duration) joins += TimelineJoin(replacementEnd, fadeFrames)

        return remap(timeline, before, after, joins) { frame, anchor ->
            when {
                frame < cutStart -> LocatedFrame(frame, anchor)
                frame >= cutEnd -> LocatedFrame(frame + delta, anchor)
                else -> {
                    val newFrame = cutStart + proportionalFrame(
                        frame - cutStart, replacement.frameCount, cutEnd - cutStart,
                    )
                    LocatedFrame(newFrame, after.anchorAt(newFrame))
                }
            }
        }
    }

    private fun requireRange(timeline: TimelineState, start: Long, end: Long) {
        require(start >= 0L && start < end && end <= timeline.durationFrames) { "Invalid timeline range" }
    }

    private fun proportionalFrame(value: Long, scale: Long, divisor: Long): Long {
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
        val flagPositions = mutableMapOf<String, SourcePosition>()
        val flags = state.flags.map { flag ->
            val position = map(flag.frame, state.flagPositions[flag.id] ?: before.anchorAt(flag.frame))
            position.anchor?.let { flagPositions[flag.id] = it }
            flag.copy(frame = position.frame)
        }.sortedBy { it.frame }
        val listening = map(state.listeningFrame, state.listeningPosition ?: before.anchorAt(state.listeningFrame))
        return state.copy(
            spans = after.spans,
            joins = joins.filter { it.frame in 1 until after.duration }.distinctBy { it.frame }.sortedBy { it.frame },
            sections = sections,
            flags = flags,
            listeningFrame = listening.frame,
            sectionPositions = sectionPositions,
            flagPositions = flagPositions,
            listeningPosition = listening.anchor,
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
    private val byTake = placed.groupBy { it.span.takeId }
    val duration: Long = placed.lastOrNull()?.end ?: 0L

    fun spanAt(frame: Long): PlacedSpan? =
        placed.firstOrNull { frame < it.end } ?: placed.lastOrNull()

    fun anchorAt(frame: Long): SourcePosition? {
        val position = spanAt(frame) ?: return null
        val localFrame = (frame - position.start).coerceIn(0L, position.span.frameCount)
        val sourceFrame = position.span.sourceAt(localFrame)
        return SourcePosition(
            position.span.takeId,
            sourceFrame,
            localFrame - position.span.outputOffset(sourceFrame),
            position.span.rate,
        )
    }

    fun frameOf(anchor: SourcePosition?, preferEnd: Boolean = false): Long? {
        anchor ?: return null
        val takeSpans = byTake[anchor.takeId].orEmpty()
        val preceding = if (preferEnd) takeSpans.lastOrNull { anchor.sourceFrame == it.span.sourceEnd } else null
        val position = preceding ?: takeSpans.firstOrNull { anchor.sourceFrame in it.span.sourceStart until it.span.sourceEnd }
            ?: takeSpans.lastOrNull { anchor.sourceFrame == it.span.sourceEnd }
            ?: return null
        val localFrame = position.span.outputOffset(anchor.sourceFrame)
        val adjustment = if (position.span.rate == anchor.referenceRate) anchor.outputAdjustment else 0L
        return position.start + (localFrame + adjustment).coerceIn(0L, position.span.frameCount)
    }

    fun mapFrame(from: TimelineLayout, frame: Long): Long = when (frame) {
        0L -> 0L
        from.duration -> duration
        else -> frameOf(from.anchorAt(frame)) ?: frame.coerceIn(0L, duration)
    }

    fun snapToSourceFrame(frame: Long): Long {
        val position = spanAt(frame) ?: return frame
        return position.start + position.span.outputOffset(position.span.sourceAt(frame - position.start))
    }

    fun splitAt(vararg cuts: Long): List<PlacedSpan> = buildList {
        for (position in placed) {
            val span = position.span
            val sourceCuts = cuts.filter { it > position.start && it < position.end }
                .map { span.sourceAt(it - position.start) }
            val boundaries = (listOf(span.sourceStart) + sourceCuts + span.sourceEnd).distinct()
            for ((start, end) in boundaries.zipWithNext()) {
                add(PlacedSpan(
                    span.copy(sourceStart = start, sourceEnd = end),
                    position.start + span.outputOffset(start),
                    position.start + span.outputOffset(end),
                ))
            }
        }
    }

    data class PlacedSpan(val span: TimelineSpan, val start: Long, val end: Long)
}

internal fun List<TimelineSpan>.coalesced(): List<TimelineSpan> = buildList {
    for (span in this@coalesced) {
        val previous = lastOrNull()
        if (previous != null && previous.takeId == span.takeId &&
            previous.sourceEnd == span.sourceStart && previous.rate == span.rate && previous.gainDb == span.gainDb
        ) {
            this[lastIndex] = previous.copy(sourceEnd = span.sourceEnd)
        } else {
            add(span)
        }
    }
}

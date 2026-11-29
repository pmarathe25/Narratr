package dev.narratr.data

import kotlinx.serialization.Serializable

@Serializable
enum class EffectKind { NORMALIZE, GAIN, TEMPO, NOISE, RUMBLE }

@Serializable
data class SourceRange(val takeId: String, val from: Long, val until: Long) {
    init { require(from >= 0 && until > from) }
}

/** A passage follows its source audio through cuts and changes of pace. */
@Serializable
data class EffectScope(val sectionId: String? = null, val passage: List<SourceRange> = emptyList()) {
    init { require(sectionId == null || passage.isEmpty()) }
    internal val priority get() = if (passage.isNotEmpty()) 2 else if (sectionId != null) 1 else 0
}

@Serializable
data class AudioEffect(
    val kind: EffectKind,
    val scope: EffectScope,
    val value: Double,
    val enabled: Boolean = true,
    val gainBeforeMastering: Boolean = false,
) {
    init {
        require(when (kind) {
            EffectKind.NORMALIZE -> value in -24.0..-14.0
            EffectKind.GAIN -> value.isFinite()
            EffectKind.TEMPO -> value in 0.5..2.0
            EffectKind.NOISE -> value == -1.0 || value in 0.0..1.0
            EffectKind.RUMBLE -> value in 0.0..<SAMPLE_RATE / 2.0
        })
    }
}

internal fun TimelineLayout.passage(start: Long, end: Long): EffectScope {
    val parts = mutableListOf<SourceRange>()
    for (piece in intersecting(start, end)) {
        val span = piece.span
        val from = span.sourceAt(maxOf(start, piece.start) - piece.start)
        val until = span.sourceAt(minOf(end, piece.end) - piece.start)
        if (from >= until) continue
        val last = parts.lastOrNull()
        if (last?.takeId == span.takeId && last.until == from) parts[parts.lastIndex] = last.copy(until = until)
        else parts += SourceRange(span.takeId, from, until)
    }
    require(parts.isNotEmpty()) { "Select a passage containing audio" }
    return EffectScope(passage = parts)
}

internal data class FrameInterval(val start: Long, val end: Long)

/** The full extent of a scope, independent of any narrower overrides. */
internal fun TimelineLayout.intervals(scope: EffectScope, sections: List<Section>): List<FrameInterval> {
    if (scope.passage.isEmpty()) {
        val index = sections.indexOfFirst { it.id == scope.sectionId }
        val from = sections.getOrNull(index)?.frame ?: 0L
        val until = if (scope.sectionId == null) duration else sections.getOrNull(index + 1)?.frame ?: duration
        return if (from < until) listOf(FrameInterval(from, until)) else emptyList()
    }
    val byTake = scope.passage.groupBy { it.takeId }
    return buildList {
        for (piece in intersecting(0, duration)) {
            for (part in byTake[piece.span.takeId].orEmpty()) {
                val from = maxOf(piece.span.sourceStart, part.from)
                val until = minOf(piece.span.sourceEnd, part.until)
                if (from >= until) continue
                val start = piece.start + piece.span.outputOffset(from)
                val end = piece.start + piece.span.outputOffset(until)
                if (start >= end) continue
                if (lastOrNull()?.end == start) this[lastIndex] = last().copy(end = end)
                else add(FrameInterval(start, end))
            }
        }
    }
}

internal fun TimelineState.effectRack(): List<AudioEffect> = effects ?: buildList {
    val book = EffectScope()
    normalizationLufs?.let { add(AudioEffect(EffectKind.NORMALIZE, book, it)) }
    fun addCleanup(scope: EffectScope, settings: CleanupSettings, inherited: CleanupSettings = CleanupSettings(),
                   bypass: Boolean = false) {
        fun addSetting(kind: EffectKind, value: Double, parent: Double) {
            if (!bypass && value == parent) return
            if (value != 0.0) add(AudioEffect(kind, scope, value, enabled = !bypass))
            else if (parent != 0.0) add(AudioEffect(kind, scope, parent, enabled = false))
        }
        fun noise(value: CleanupSettings) = if (value.automatic) -1.0 else value.noiseReduction
        addSetting(EffectKind.NOISE, noise(settings), noise(inherited))
        addSetting(EffectKind.RUMBLE, settings.rumbleHz, inherited.rumbleHz)
    }
    addCleanup(book, cleanup)
    for (section in sections) section.cleanup?.let { addCleanup(EffectScope(section.id), it, cleanup) }
    for (span in spans) {
        val scope = EffectScope(passage = listOf(SourceRange(span.takeId, span.sourceStart, span.sourceEnd)))
        if (span.rate != 1.0) add(AudioEffect(EffectKind.TEMPO, scope, span.rate, span.tempoEnabled))
        if (span.gainDb != 0.0) add(AudioEffect(EffectKind.GAIN, scope, span.gainDb, gainBeforeMastering = true))
    }
    // A 1.5 bypass covers both cleanup controls. Preserve the value of each configured
    // control so the first press of its switch restores the sound it previously had.
    if (spans.any { it.cleanupEnabled == false }) {
        val cuts = sections.map { it.frame }.toLongArray()
        for (piece in TimelineLayout(spans).splitAt(*cuts)) {
            val span = piece.span
            if (span.cleanupEnabled != false) continue
            val settings = sections.lastOrNull { it.frame <= piece.start }?.cleanup ?: cleanup
            val scope = EffectScope(passage = listOf(SourceRange(span.takeId, span.sourceStart, span.sourceEnd)))
            addCleanup(scope, settings, bypass = true)
        }
    }
}

internal fun TimelineState.changeEffect(effect: AudioEffect, remove: Boolean = false): TimelineState {
    val rack = effectRack().toMutableList()
    val index = rack.indexOfFirst { it.kind == effect.kind && it.scope == effect.scope }
    if (remove) {
        if (index < 0) return this
        rack.removeAt(index)
    } else {
        // A fresh adjustment should win throughout this passage, including portions
        // later edited by another passage of the same kind. Keep both edits reversible.
        val shadowed = index >= 0 && effect.scope.passage.isNotEmpty() && rack.subList(index + 1, rack.size).any { later ->
            later.kind == effect.kind && later.scope.passage.any { right ->
                effect.scope.passage.any { left ->
                    left.takeId == right.takeId && left.from < right.until && right.from < left.until
                }
            }
        }
        if (shadowed) rack.removeAt(index)
        if (shadowed || index < 0) rack += effect else rack[index] = effect
    }
    return copy(effects = rack).resolveRack()
}

internal data class ScopedEffect(val effect: AudioEffect, val mixed: Boolean = false)

/** Settings displayed in the rack. On a passage, account for every audible override in it. */
internal fun TimelineState.effectsFor(scope: EffectScope): Map<EffectKind, ScopedEffect> {
    val rack = effectRack()
    if (scope.passage.isEmpty()) {
        return rack.filter { it.scope == EffectScope() || it.scope == scope }
            .sortedBy { it.scope.priority }.associate { it.kind to ScopedEffect(it) }
    }

    val values = mutableMapOf<EffectKind, MutableSet<AudioEffect?>>()
    forEachEffectRegion(TimelineLayout(spans), rack, scope) { _, _, _, applicable ->
        for (kind in EffectKind.entries) values.getOrPut(kind) { mutableSetOf() }.add(applicable[kind]?.value)
    }
    return buildMap {
        for ((kind, settings) in values) {
            val representative = rack.find { it.kind == kind && it.scope == scope }
                ?: settings.firstOrNull { it != null } ?: continue
            put(kind, ScopedEffect(representative, settings.size > 1 || representative !in settings))
        }
    }
}

private fun EffectScope.contains(takeId: String, frame: Long): Boolean =
    passage.isEmpty() || passage.any { it.takeId == takeId && frame in it.from until it.until }

/** Split on the same source boundaries and use the same precedence for the rack and the audio. */
private inline fun TimelineState.forEachEffectRegion(
    layout: TimelineLayout,
    rack: List<AudioEffect>,
    within: EffectScope? = null,
    visit: (TimelineSpan, Long, Long, Map<EffectKind, IndexedValue<AudioEffect>>) -> Unit,
) {
    val ordered = rack.withIndex().sortedBy { it.value.scope.priority }
    val sectionCuts = if (rack.any { it.scope.sectionId != null }) sections.map { it.frame }.toLongArray() else longArrayOf()
    val cutsByTake = (rack.flatMap { it.scope.passage } + within?.passage.orEmpty()).groupBy { it.takeId }
        .mapValues { (_, parts) -> parts.flatMap { listOf(it.from, it.until) }.distinct().sorted() }
    for (piece in layout.splitAt(*sectionCuts)) {
        val span = piece.span
        val section = sections.lastOrNull { it.frame <= piece.start }?.id
        val cuts = cutsByTake[span.takeId].orEmpty().filter { it > span.sourceStart && it < span.sourceEnd }
        val boundaries = listOf(span.sourceStart) + cuts + span.sourceEnd
        for ((from, until) in boundaries.zipWithNext()) {
            if (within != null && !within.contains(span.takeId, from)) continue
            val applicable = ordered.filter { (_, effect) ->
                val scope = effect.scope
                (scope.sectionId == null || section == scope.sectionId) && scope.contains(span.takeId, from)
            }.associateBy { it.value.kind }
            visit(span, from, until, applicable)
        }
    }
}

/** Resolve narrow scopes last. Bypassed overrides retain their original settings in the rack. */
internal fun TimelineState.resolveRack(): TimelineState {
    val rack = effects ?: return this
    val layout = TimelineLayout(spans)
    val output = buildList {
        forEachEffectRegion(layout, rack) { span, from, until, applicable ->
            val active = applicable.filterValues { it.value.enabled }
            val noise = active[EffectKind.NOISE]?.value?.value ?: 0.0
            val cleanup = CleanupSettings(active[EffectKind.RUMBLE]?.value?.value ?: 0.0,
                noise.coerceAtLeast(0.0), automatic = noise == -1.0)
            val gain = active[EffectKind.GAIN]?.value
            add(span.copy(sourceStart = from, sourceEnd = until,
                rate = active[EffectKind.TEMPO]?.value?.value ?: 1.0, tempoEnabled = true,
                gainDb = span.matchGainDb + (gain?.value ?: 0.0),
                outputGainDb = gain?.takeUnless { it.gainBeforeMastering }?.value ?: 0.0,
                cleanupEnabled = null, processing = cleanup.takeIf { it.configured },
                normalizationIndex = active[EffectKind.NORMALIZE]?.index))
        }
    }.coalesced()
    return TimelineEditor.retime(this, layout, output)
}

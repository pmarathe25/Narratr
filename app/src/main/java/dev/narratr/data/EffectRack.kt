package dev.narratr.data

import java.util.TreeMap
import kotlinx.serialization.Serializable

@Serializable
enum class EffectKind { NORMALIZE, GAIN, TEMPO, NOISE, RUMBLE, EQUALIZER, COMPRESSOR, DEESSER }

internal const val NOISE_AUTO = -1.0
internal const val NOISE_SPEECH_ISOLATION = -2.0

val EQ_BAND_FREQUENCIES = listOf(100, 300, 1000, 3000, 8000)
internal val FLAT_EQ_BANDS_DB = List(EQ_BAND_FREQUENCIES.size) { 0.0 }

private fun validBands(bands: List<Double>) = bands.size == EQ_BAND_FREQUENCIES.size && bands.all { it in -12.0..12.0 }

@Serializable
data class VoiceSettings(
    val eqBandsDb: List<Double> = FLAT_EQ_BANDS_DB,
    val compression: Double = 0.0,
    val deEssing: Double = 0.0,
) {
    init {
        require(validBands(eqBandsDb) && compression in 0.0..1.0 && deEssing in 0.0..1.0)
    }

    internal val active get() = eqBandsDb.any { it != 0.0 } || compression > 0.0 || deEssing > 0.0
}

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
data class SelectionMarker(val scope: EffectScope, val number: Int)

internal fun TimelineState.markersForSelections(): List<SelectionMarker> = markersForScopes(passageScopes())

private fun TimelineState.passageScopes(): Set<EffectScope> = effectSelections.toMutableSet().apply {
    effectRack().forEach { if (it.scope.passage.isNotEmpty()) add(it.scope) }
}

private fun TimelineState.markersForScopes(scopes: Set<EffectScope>): List<SelectionMarker> {
    val retained = selectionMarkers.filter { it.scope in scopes }
    val known = retained.mapTo(mutableSetOf()) { it.scope }
    var next = selectionMarkers.maxOfOrNull { it.number } ?: 0
    return retained + scopes.filterNot { it in known }.map { SelectionMarker(it, ++next) }
}

internal fun TimelineState.withMarkerIdentities(): TimelineState {
    val scopes = passageScopes()
    val markers = markersForScopes(scopes)
    val selections = scopes.toList()
    if (selections == effectSelections && markers == selectionMarkers) return this
    return copy(effectSelections = selections, selectionMarkers = markers)
}

/** The last marker wins when multiple sections share a frame after a cut. */
internal fun List<Section>.sectionIndexAt(frame: Long): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = low + (high - low) / 2
        if (this[mid].frame <= frame) low = mid + 1 else high = mid
    }
    return low - 1
}

internal fun List<Section>.numberedSections(): List<Section> {
    if (all { it.markerNumber > 0 }) return this
    var next = maxOfOrNull { it.markerNumber } ?: 0
    return map { if (it.markerNumber > 0) it else it.copy(markerNumber = ++next) }
}

@Serializable
data class AudioEffect(
    val kind: EffectKind,
    val scope: EffectScope,
    val value: Double,
    val enabled: Boolean = true,
    val gainBeforeMastering: Boolean = false,
    val eqBandsDb: List<Double> = FLAT_EQ_BANDS_DB,
) {
    init {
        require(when (kind) {
            EffectKind.NORMALIZE -> value in -24.0..-14.0
            EffectKind.GAIN -> value.isFinite()
            EffectKind.TEMPO -> value in 0.5..2.0
            EffectKind.NOISE -> value == NOISE_AUTO || value == NOISE_SPEECH_ISOLATION || value in 0.0..1.0
            EffectKind.RUMBLE -> value in 0.0..<SAMPLE_RATE / 2.0
            EffectKind.EQUALIZER -> value == 0.0 && validBands(eqBandsDb)
            EffectKind.COMPRESSOR, EffectKind.DEESSER -> value in 0.0..1.0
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

@Serializable
internal data class FrameInterval(val start: Long, val end: Long)

/** The full extent of a scope, independent of any narrower overrides. */
internal fun TimelineLayout.intervals(scope: EffectScope, sections: List<Section>): List<FrameInterval> {
    if (scope.passage.isEmpty()) {
        val index = sections.indexOfFirst { it.id == scope.sectionId }
        if (scope.sectionId != null && index < 0) return emptyList()
        val from = sections.getOrNull(index)?.frame ?: 0L
        val until = if (scope.sectionId == null) duration else sections.getOrNull(index + 1)?.frame ?: duration
        return if (from < until) listOf(FrameInterval(from, until)) else emptyList()
    }
    // Retiming or switching to a shorter take can make source ranges share output frames.
    val matches = mutableListOf<FrameInterval>()
    for (part in scope.passage) sourceIndex.forSourceRange(part) { piece ->
        val span = piece.span
        val start = piece.start + span.outputOffset(maxOf(span.sourceStart, part.from))
        val end = piece.start + span.outputOffset(minOf(span.sourceEnd, part.until))
        if (start < end) matches += FrameInterval(start, end)
    }
    if (matches.size < 2) return matches
    matches.sortBy { it.start }
    return buildList {
        for (part in matches) {
            val previous = lastOrNull()
            if (previous != null && part.start <= previous.end) {
                if (part.end > previous.end) this[lastIndex] = previous.copy(end = part.end)
            } else add(part)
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
        addSetting(EffectKind.NOISE, settings.noiseEffectValue, inherited.noiseEffectValue)
        addSetting(EffectKind.RUMBLE, settings.rumbleHz, inherited.rumbleHz)
    }
    addCleanup(book, cleanup)
    for (section in sections) section.cleanup?.let { addCleanup(EffectScope(section.id), it, cleanup) }
    for (span in spans) {
        val scope = EffectScope(passage = listOf(SourceRange(span.takeId, span.sourceStart, span.sourceEnd)))
        if (span.rate != 1.0) add(AudioEffect(EffectKind.TEMPO, scope, span.rate, span.tempoEnabled))
        val adjustment = span.gainDb - span.matchGainDb
        if (adjustment != 0.0) add(AudioEffect(EffectKind.GAIN, scope, adjustment, gainBeforeMastering = true))
    }
    // A 1.5 bypass covers both cleanup controls. Preserve the value of each configured
    // control so the first press of its switch restores the sound it previously had.
    if (spans.any { it.cleanupEnabled == false }) {
        val cuts = sections.map { it.frame }.toLongArray()
        for (piece in TimelineLayout(spans).splitAt(*cuts)) {
            val span = piece.span
            if (span.cleanupEnabled != false) continue
            val settings = sections.getOrNull(sections.sectionIndexAt(piece.start))?.cleanup ?: cleanup
            val scope = EffectScope(passage = listOf(SourceRange(span.takeId, span.sourceStart, span.sourceEnd)))
            addCleanup(scope, settings, bypass = true)
        }
    }
}

internal fun TimelineState.changeEffect(effect: AudioEffect, remove: Boolean = false): TimelineState {
    // Normalize older matching overrides before changing a parent, while its old setting is still known.
    val original = effectRack()
    val inherited = inheritedRack(original)
    val baseline = retainInheritedPassages(original, inherited)
    val rack = inherited.toMutableList()
    val index = rack.indexOfFirst { it.kind == effect.kind && it.scope == effect.scope }
    if (remove) {
        if (index >= 0) rack.removeAt(index)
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
    val next = inheritedRack(rack)
    val kept = baseline.retainInheritedPassages(rack, next, known = original)
    if (next == original && kept === this && (effects != null || index < 0)) return this
    return kept.withMarkerIdentities().compileRack(next).withMarkerIdentities()
}

private fun AudioEffect.sameSetting(other: AudioEffect?) = other != null && kind == other.kind &&
    enabled == other.enabled && value == other.value &&
    (kind != EffectKind.GAIN || gainBeforeMastering == other.gainBeforeMastering) &&
    (kind != EffectKind.EQUALIZER || eqBandsDb == other.eqBandsDb)

/** Preserve each effective value when the original range-based API toggles or increments a mixed passage. */
internal fun TimelineState.editRackRange(start: Long, end: Long, kinds: Set<EffectKind>,
                                        edit: (EffectKind, AudioEffect?) -> AudioEffect?): TimelineState {
    require(start >= 0L && start < end && end <= durationFrames) { "Invalid timeline range" }
    val layout = TimelineLayout(spans)
    val scope = layout.passage(start, end)
    val rack = effectRack().filter { it.kind in kinds }
    val writes = linkedMapOf<AudioEffect, MutableList<SourceRange>>()
    forEachEffectRegion(layout, rack, scope) { piece, from, until, applicable ->
        for (kind in kinds) {
            val current = applicable[kind]?.value
            val next = edit(kind, current) ?: continue
            if (next.sameSetting(current)) continue
            val parts = writes.getOrPut(next.copy(scope = EffectScope())) { mutableListOf() }
            val last = parts.lastOrNull()
            if (last?.takeId == piece.span.takeId && last.until == from) parts[parts.lastIndex] = last.copy(until = until)
            else parts += SourceRange(piece.span.takeId, from, until)
        }
    }
    return writes.entries.fold(this) { state, (effect, parts) -> state.changeEffect(effect.copy(scope = EffectScope(passage = parts))) }
}

/** Each boundary records the value from that source frame until the next change. */
private class PassageValues<T : Any> {
    private val byTake = mutableMapOf<String, TreeMap<Long, T?>>()
    operator fun get(takeId: String) = byTake[takeId]

    fun put(parts: List<SourceRange>, value: T) {
        for (part in parts) {
            val changes = byTake.getOrPut(part.takeId) { TreeMap() }
            // Preserve the previous winner immediately after this half-open range.
            val after = changes.floorEntry(part.until)?.value
            changes.subMap(part.from, true, part.until, false).clear()
            changes[part.from] = value
            changes[part.until] = after
        }
    }
}

/** The effective settings of one kind, in book, section and passage precedence order. */
private class EffectLayers {
    var book: IndexedValue<AudioEffect>? = null
        private set
    val sections = mutableMapOf<String, IndexedValue<AudioEffect>>()
    private val passages = PassageValues<IndexedValue<AudioEffect>>()

    fun put(entry: IndexedValue<AudioEffect>) {
        val scope = entry.value.scope
        when {
            scope.sectionId != null -> sections[scope.sectionId] = entry
            scope.passage.isEmpty() -> book = entry
            else -> passages.put(scope.passage, entry)
        }
    }

    fun at(takeId: String, frame: Long, sectionId: String?): IndexedValue<AudioEffect>? =
        passages[takeId]?.floorEntry(frame)?.value ?: sections[sectionId] ?: book

    fun inherits(effect: AudioEffect, source: SourceSpanIndex, markers: List<Section>): Boolean =
        effect.scope.passage.all { part ->
            var coveredUntil = part.from
            var uniform = true
            val changes = passages[part.takeId]
            source.forSourceRange(part) { piece ->
                val from = maxOf(piece.span.sourceStart, part.from)
                val until = minOf(piece.span.sourceEnd, part.until)
                if (!uniform || from > coveredUntil) {
                    uniform = false
                    return@forSourceRange
                }
                val parent = if (sections.isEmpty()) book else {
                    val id = markers.getOrNull(markers.sectionIndexAt(piece.start))?.id
                    sections[id] ?: book
                }
                var frame = from
                while (frame < until) {
                    val setting = changes?.floorEntry(frame)?.value ?: parent
                    if (!effect.sameSetting(setting?.value)) {
                        uniform = false
                        return@forSourceRange
                    }
                    frame = changes?.higherKey(frame) ?: until
                }
                coveredUntil = maxOf(coveredUntil, until)
            }
            // Repeated audio must match in each section, and cannot fill a gap in the source.
            uniform && coveredUntil == part.until
        }
}

/** Keep bypasses explicit; drop enabled copies only when every source frame inherits that setting. */
private fun TimelineState.inheritedRack(rack: List<AudioEffect>): List<AudioEffect> {
    if (rack.size < 2) return rack
    val layout by lazy(LazyThreadSafetyMode.NONE) { TimelineLayout(spans) }
    val sectionIndex by lazy(LazyThreadSafetyMode.NONE) {
        SourceSpanIndex(layout.splitAt(*sections.map { it.frame }.toLongArray()))
    }
    val layers = mutableMapOf<EffectKind, EffectLayers>()
    val redundant = mutableSetOf<Int>()
    for (entry in rack.withIndex().sortedBy { it.value.scope.priority }) {
        val effect = entry.value
        val layer = layers.getOrPut(effect.kind) { EffectLayers() }
        val inherited = when {
            !effect.enabled || effect.scope.priority == 0 -> false
            effect.scope.sectionId != null -> effect.sameSetting(layer.book?.value)
            else -> layer.inherits(effect, if (layer.sections.isEmpty()) layout.sourceIndex else sectionIndex, sections)
        }
        if (inherited) redundant += entry.index else layer.put(entry)
    }
    return if (redundant.isEmpty()) rack else rack.filterIndexed { index, _ -> index !in redundant }
}

/** An existing effects-only range remains selectable after its last local setting becomes inherited. */
private fun TimelineState.retainInheritedPassages(before: List<AudioEffect>, after: List<AudioEffect>,
                                                  known: List<AudioEffect> = before): TimelineState {
    if (before === after) return this
    val remaining = after.mapTo(mutableSetOf()) { it.scope }
    val lost = before.map { it.scope }.distinct().filter { scope ->
        scope.passage.isNotEmpty() && scope !in remaining && scope !in effectSelections && known.any { it.scope == scope }
    }
    return if (lost.isEmpty()) this else withMarkerIdentities().copy(effectSelections = effectSelections + lost)
}

internal data class ScopedEffect(val effect: AudioEffect, val mixed: Boolean = false, val multipleOrigins: Boolean = false)

/** Settings displayed in the rack. On a passage, account for every audible override in it. */
internal fun TimelineState.effectsFor(scope: EffectScope): Map<EffectKind, ScopedEffect> {
    if (scope.passage.isEmpty()) {
        val parents = effectRack().filter { it.scope.priority == 0 || it.scope == scope }
        return inheritedRack(parents)
            .sortedBy { it.scope.priority }.associate { it.kind to ScopedEffect(it) }
    }

    val rack = inheritedRack(effectRack())
    val values = mutableMapOf<EffectKind, MutableSet<AudioEffect?>>()
    forEachEffectRegion(TimelineLayout(spans), rack, scope) { _, _, _, applicable ->
        for (kind in EffectKind.entries) values.getOrPut(kind) { mutableSetOf() }.add(applicable[kind]?.value)
    }
    return buildMap {
        for ((kind, settings) in values) {
            val representative = settings.firstOrNull { it?.scope == scope } ?: settings.firstOrNull { it != null } ?: continue
            val mixed = settings.any { !representative.sameSetting(it) }
            val levels = settings.filterNotNull().map { if (it.scope == scope) 3 else it.scope.priority }.distinct()
            put(kind, ScopedEffect(representative, mixed, multipleOrigins = !mixed && levels.size > 1))
        }
    }
}

/** Split on the same source boundaries and use the same precedence for the rack and the audio. */
private inline fun TimelineState.forEachEffectRegion(
    layout: TimelineLayout,
    rack: List<AudioEffect>,
    within: EffectScope? = null,
    visit: (TimelineLayout.PlacedSpan, Long, Long, Map<EffectKind, IndexedValue<AudioEffect>>) -> Unit,
) {
    val layers = mutableMapOf<EffectKind, EffectLayers>()
    for (entry in rack.withIndex()) layers.getOrPut(entry.value.kind) { EffectLayers() }.put(entry)
    val sectionCuts = if (rack.any { it.scope.sectionId != null }) sections.map { it.frame }.toLongArray() else longArrayOf()
    val cutsByTake = (rack.flatMap { it.scope.passage } + within?.passage.orEmpty()).groupBy { it.takeId }
        .mapValues { (_, parts) -> parts.flatMap { listOf(it.from, it.until) }.distinct().sorted() }
    val selection = within?.passage?.takeIf { it.isNotEmpty() }?.let { parts ->
        PassageValues<Unit>().apply { put(parts, Unit) }
    }
    for (piece in layout.splitAt(*sectionCuts)) {
        val span = piece.span
        val section = if (sectionCuts.isEmpty()) null else sections.getOrNull(sections.sectionIndexAt(piece.start))?.id
        val cuts = cutsByTake[span.takeId].orEmpty()
        val match = cuts.binarySearch(span.sourceStart)
        var index = if (match >= 0) match + 1 else -match - 1
        var from = span.sourceStart
        while (from < span.sourceEnd) {
            val until = minOf(span.sourceEnd, cuts.getOrElse(index++) { span.sourceEnd })
            if (selection == null || selection[span.takeId]?.floorEntry(from)?.value != null) {
                val applicable = buildMap {
                    for ((kind, layer) in layers) {
                        layer.at(span.takeId, from, section)?.let { put(kind, it) }
                    }
                }
                visit(piece, from, until, applicable)
            }
            from = until
        }
    }
}

internal enum class BandStyle { Plain, Enabled, Bypassed, Overridden }

internal data class SelectionEffectBand(val start: Long, val end: Long, val number: Int, val lane: Int, val style: BandStyle)

/** Place each selection on its own lane where it overlaps another. The fill follows audible effect precedence. */
internal fun TimelineState.selectionEffectBands(layout: TimelineLayout): List<SelectionEffectBand> {
    val markers = markersForSelections()
    if (markers.isEmpty()) return emptyList()
    val passages = effectRack().filter { it.scope.passage.isNotEmpty() }
    val local = passages.groupBy { it.scope }
    val audible = mutableMapOf<EffectScope, MutableList<Pair<FrameInterval, BandStyle>>>()
    if (passages.isNotEmpty()) forEachEffectRegion(layout, passages) { piece, from, until, applicable ->
        val start = piece.start + piece.span.outputOffset(from)
        val end = piece.start + piece.span.outputOffset(until)
        if (start < end) for ((scope, effects) in applicable.values.groupBy { it.value.scope }) {
            val style = if (effects.any { it.value.enabled }) BandStyle.Enabled else BandStyle.Bypassed
            audible.getOrPut(scope) { mutableListOf() }.add(FrameInterval(start, end) to style)
        }
    }
    val extents = markers.map { it to layout.intervals(it.scope, emptyList()) }.filter { it.second.isNotEmpty() }
        .sortedWith(compareBy({ it.second.first().start }, { it.first.number }))
    val laneEnds = mutableListOf<Long>()
    return buildList {
        for ((marker, intervals) in extents) {
            val available = laneEnds.indexOfFirst { it <= intervals.first().start }
            val lane = if (available >= 0) available else laneEnds.size.also { laneEnds += 0 }
            laneEnds[lane] = intervals.last().end
            val uncovered = when {
                marker.scope !in local -> BandStyle.Plain
                local.getValue(marker.scope).any { it.enabled } -> BandStyle.Overridden
                else -> BandStyle.Bypassed
            }
            fun append(from: Long, until: Long, style: BandStyle) {
                if (from >= until) return
                val last = lastOrNull()
                if (last != null && last.number == marker.number && last.end == from && last.style == style) {
                    this[lastIndex] = last.copy(end = until)
                } else add(SelectionEffectBand(from, until, marker.number, lane, style))
            }
            val wins = audible[marker.scope].orEmpty()
            var index = 0
            for (extent in intervals) {
                var cursor = extent.start
                while (index < wins.size && wins[index].first.start < extent.end) {
                    val (range, style) = wins[index++]
                    append(cursor, range.start, uncovered)
                    append(range.start, range.end, style)
                    cursor = range.end
                }
                append(cursor, extent.end, uncovered)
            }
        }
    }
}

/** Resolve narrow scopes last. Bypassed overrides retain their original settings in the rack. */
internal fun TimelineState.resolveRack(): TimelineState {
    val stored = effects ?: return withMarkerIdentities()
    val rack = inheritedRack(stored)
    return retainInheritedPassages(stored, rack).compileRack(rack).withMarkerIdentities()
}

private fun TimelineState.compileRack(rack: List<AudioEffect>): TimelineState {
    val layout = TimelineLayout(spans)
    var tempoChanged = false
    val output = buildList {
        forEachEffectRegion(layout, rack) { piece, from, until, applicable ->
            val span = piece.span
            val active = applicable.filterValues { it.value.enabled }
            val noise = active[EffectKind.NOISE]?.value?.value ?: 0.0
            val cleanup = CleanupSettings(active[EffectKind.RUMBLE]?.value?.value ?: 0.0,
                noise.coerceAtLeast(0.0), automatic = noise == NOISE_AUTO,
                speechIsolation = noise == NOISE_SPEECH_ISOLATION)
            val gain = active[EffectKind.GAIN]?.value
            val rate = active[EffectKind.TEMPO]?.value?.value ?: 1.0
            if (rate != span.playbackRate) tempoChanged = true
            val voice = VoiceSettings(active[EffectKind.EQUALIZER]?.value?.eqBandsDb ?: FLAT_EQ_BANDS_DB,
                active[EffectKind.COMPRESSOR]?.value?.value ?: 0.0, active[EffectKind.DEESSER]?.value?.value ?: 0.0)
            add(span.copy(sourceStart = from, sourceEnd = until,
                rate = rate, tempoEnabled = true,
                gainDb = span.matchGainDb + (gain?.value ?: 0.0),
                outputGainDb = gain?.takeUnless { it.gainBeforeMastering }?.value ?: 0.0,
                cleanupEnabled = null, processing = cleanup.takeIf { it.configured },
                voice = voice.takeIf { it.active },
                normalizationIndex = active[EffectKind.NORMALIZE]?.index))
        }
    }.coalesced()
    val updated = if (rack === effects) this else copy(effects = rack)
    return when {
        tempoChanged -> TimelineEditor.retime(updated, layout, output)
        output == spans -> updated
        else -> updated.copy(spans = output)
    }
}

/** Recompile indices and scope-based normalization only for saved racks that contained redundant overrides. */
internal fun ProjectSnapshot.restoreEffectInheritance(): ProjectSnapshot {
    fun restore(state: TimelineState): TimelineState {
        val stored = state.effects ?: return state.withMarkerIdentities()
        val rack = state.inheritedRack(stored)
        val edited = if (rack === stored) state else state.retainInheritedPassages(stored, rack).compileRack(rack)
        return edited.withMarkerIdentities()
    }
    val current = restore(timeline)
    val past = undo.map(::restore)
    val future = redo.map(::restore)
    return if (current === timeline && past == undo && future == redo) this else copy(timeline = current, undo = past, redo = future)
}

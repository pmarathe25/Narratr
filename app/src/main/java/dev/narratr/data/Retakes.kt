package dev.narratr.data

import kotlinx.serialization.Serializable

const val ORIGINAL_TAKE_VERSION = "original"

/** Edits reference immutable PCM. Join positions are relative to the start of the version. */
@Serializable
data class TakeVersion(
    val id: String,
    val spans: List<TimelineSpan>,
    val joins: List<TimelineJoin> = emptyList(),
    val levelMatched: Boolean = false,
    val sectionPositions: Map<String, SourcePosition> = emptyMap(),
)

@Serializable
data class TakeGroup(val id: String, val versions: List<TakeVersion>)

@Serializable
data class TakePlacement(val versionId: String, val start: Long, val end: Long,
                         val passageLinks: List<TakePassageLink> = emptyList())

@Serializable
data class TakePassageLink(val positions: Map<String, TakeSourceInterval>)

@Serializable
data class TakeSourceInterval(val from: Long, val until: Long, val length: Long)

data class TakeRegion(val id: String, val start: Long, val end: Long, val activeId: String, val versions: List<TakeVersion>)
data class TakePreview(val book: ProjectSnapshot, val start: Long, val end: Long)

private fun TakeGroup.locate(state: TimelineState, layout: TimelineLayout): TakePlacement? {
    state.takePlacements[id]?.let { return it }
    // Older undo states do not contain placements. Match the full ordered source passage,
    // so a neighboring clip, or one surviving fragment of a deleted region, cannot be substituted.
    for (version in versions.asReversed()) {
        val versionLayout = TimelineLayout(version.spans)
        if (versionLayout.duration == 0L) continue
        val scope = versionLayout.passage(0, versionLayout.duration)
        val extent = layout.intervals(scope, state.sections).singleOrNull() ?: continue
        if (layout.passage(extent.start, extent.end) == scope) return TakePlacement(version.id, extent.start, extent.end)
    }
    return null
}

fun ProjectSnapshot.takeRegions(): List<TakeRegion> {
    if (takeGroups.isEmpty()) return emptyList()
    val layout = TimelineLayout(timeline.spans)
    return takeGroups.filter { it.versions.size > 1 }.mapNotNull { group ->
        group.locate(timeline, layout)?.let { TakeRegion(group.id, it.start, it.end, it.versionId, group.versions) }
    }.sortedBy { it.start }
}

internal fun ProjectSnapshot.withTakeGroups(groups: List<TakeGroup>, pending: Map<String, String>, state: TimelineState = timeline): ProjectSnapshot {
    val ids = groups.mapTo(mutableSetOf()) { it.id }
    fun retain(t: TimelineState) = if (t.takePlacements.keys.all { it in ids }) t
        else t.copy(takePlacements = t.takePlacements.filterKeys { it in ids })
    return if (takeGroups.all { it.id in ids }) copy(takeGroups = groups, pendingRetakes = pending, timeline = state)
        else copy(takeGroups = groups, pendingRetakes = pending, timeline = retain(state), undo = undo.map(::retain), redo = redo.map(::retain))
}

private fun TimelineState.captureVersion(id: String, from: Long, to: Long): TakeVersion {
    val layout = TimelineLayout(spans)
    val clips = layout.splitAt(from, to).filter { it.start >= from && it.end <= to }.map { it.span }
    val markers = sections.filter { it.frame in from until to }.mapNotNull { section ->
        layout.anchorAt(section.frame)?.let { section.id to it }
    }.toMap()
    return TakeVersion(id, clips, joins.filter { it.frame in from..to }.map { it.copy(frame = it.frame - from) },
        sectionPositions = markers)
}

internal fun ProjectSnapshot.prepareTake(takeId: String, start: Long, end: Long): ProjectSnapshot {
    require(start >= 0L && start < end && end <= durationFrames) { "Select a passage to record" }
    val layout = TimelineLayout(timeline.spans)
    val from = layout.snapToSourceFrame(start)
    val to = layout.snapToSourceFrame(end)
    require(from < to) { "Choose a passage containing audio" }
    val existing = takeGroups.firstOrNull { group -> group.locate(timeline, layout)?.let { it.start == from && it.end == to } == true }
    val group = existing ?: TakeGroup(takeId, listOf(timeline.captureVersion(ORIGINAL_TAKE_VERSION, from, to)))
    val active = group.locate(timeline, layout) ?: TakePlacement(ORIGINAL_TAKE_VERSION, from, to)
    // A denied microphone request may have left an unclaimed target. Retain real recordings and the new request.
    val pending = pendingRetakes.filterKeys { candidate -> takes.any { it.id == candidate } } + (takeId to group.id)
    val groups = (if (existing == null) takeGroups + group else takeGroups)
        .filter { it.versions.size > 1 || it.id in pending.values }
    val placements = (timeline.takePlacements + (group.id to active)).filterKeys { key -> groups.any { it.id == key } }
    return withTakeGroups(groups, pending, timeline.copy(takePlacements = placements))
}

internal fun ProjectSnapshot.keepVersion(takeId: String, groupId: String, gainDb: Double, fadeFrames: Long,
                                         levelMatched: Boolean): ProjectSnapshot {
    val take = takes.first { it.id == takeId }
    require(take.kind == TakeKind.RETAKE && take.finished && take.frameCount > 0) { "Finish recording the take first" }
    require(fadeFrames >= 0 && gainDb.isFinite())
    val group = takeGroups.first { it.id == groupId }
    val previous = group.versions.firstOrNull { it.id == takeId }
    val clips = previous?.spans?.map { span -> span.copy(gainDb = span.gainDb - span.matchGainDb + gainDb, matchGainDb = gainDb) }
        ?: listOf(TimelineSpan(takeId, 0, take.frameCount, gainDb = gainDb, matchGainDb = gainDb))
    val version = (previous ?: TakeVersion(takeId, clips)).copy(spans = clips, levelMatched = levelMatched).withEdgeFades(fadeFrames)
    val versions = if (group.versions.any { it.id == takeId }) group.versions.map { if (it.id == takeId) version else it }
        else group.versions + version
    return copy(takeGroups = takeGroups.map { if (it.id == group.id) it.copy(versions = versions) else it },
        pendingRetakes = pendingRetakes - takeId)
}

internal fun TakeVersion.withEdgeFades(frames: Long): TakeVersion {
    require(frames >= 0L)
    val end = spans.sumOf { it.frameCount }
    return copy(joins = listOf(TimelineJoin(0, frames)) + joins.filter { it.frame in 1 until end } + TimelineJoin(end, frames))
}

/** The candidate is assembled by the exact edit used for activation; previews never change history or files. */
fun ProjectSnapshot.previewTake(regionId: String, versionId: String): TakePreview {
    return assembleTake(regionId, versionId, refresh = false)
}

internal fun ProjectSnapshot.assembleTake(regionId: String, versionId: String, refresh: Boolean): TakePreview {
    val group = takeGroups.first { it.id == regionId }
    val placement = requireNotNull(group.locate(timeline, TimelineLayout(timeline.spans))) { "This passage is no longer on the timeline" }
    val version = group.versions.first { it.id == versionId }
    if (placement.versionId == versionId && !refresh) return TakePreview(this, placement.start, placement.end)
    val current = timeline.captureVersion(placement.versionId, placement.start, placement.end)
    val mapper = TakePassages(current, version, placement.passageLinks)
    // Legacy passage gain/tempo is stored on clips. Materialize its rack only if
    // source-specific rules need to follow the passage onto another recording.
    val rack = timeline.effects ?: timeline.effectRack().takeIf { rules -> rules.any { it.scope.passage.isNotEmpty() } }
    val markers = timeline.withMarkerIdentities().selectionMarkers
    val scopes = (rack.orEmpty().map { it.scope } + timeline.savedSelections + markers.map { it.scope }).distinct().associateWith(mapper::remap)
    val remapped = timeline.copy(effects = rack?.map { it.copy(scope = scopes.getValue(it.scope)) },
        savedSelections = timeline.savedSelections.map { scopes.getValue(it) }.distinct(),
        selectionMarkers = markers.map { it.copy(scope = scopes.getValue(it.scope)) })
    var swapped = TimelineEditor.replaceAudio(remapped, placement.start, placement.end, version.spans, version.joins)
    val layout = TimelineLayout(swapped.spans)
    // Restore the exact anchors of sections inside the original. Integer scaling across
    // different take lengths would otherwise move a section on each round trip.
    val inside = timeline.sections.filter { it.frame in placement.start until placement.end }.map { it.id }.toSet()
    val anchors = version.sectionPositions.filterKeys { it in inside }
    if (anchors.isNotEmpty()) swapped = swapped.copy(sections = swapped.sections.map { section ->
        layout.frameOf(anchors[section.id])?.let { section.copy(frame = it) } ?: section
    }.sortedBy { it.frame }, sectionPositions = swapped.sectionPositions + anchors.filterKeys { it != swapped.sections.firstOrNull()?.id })
    val candidate = TakePlacement(version.id, placement.start, placement.start + version.spans.sumOf { it.frameCount }, mapper.links)
    swapped = swapped.copy(takePlacements = swapped.takePlacements + (group.id to candidate)).resolveRack()
    val range = swapped.takePlacements.getValue(group.id)
    return TakePreview(copy(timeline = swapped), range.start, range.end)
}

/** Pre-version projects still have the edit immediately before and after an accepted retake in undo/redo. */
internal fun ProjectSnapshot.recoverTakeGroups(): ProjectSnapshot {
    val known = takeGroups.flatMapTo(mutableSetOf()) { group -> group.versions.map { it.id } }
    val missing = takes.filter { it.kind == TakeKind.RETAKE && it.finished && it.id !in known }.map { it.id }.toSet()
    if (missing.isEmpty() || (undo.isEmpty() && redo.isEmpty())) return this
    var groups = takeGroups
    val history = undo + timeline + redo.asReversed()
    for ((before, after) in history.zipWithNext()) {
        val prior = before.spans.mapTo(mutableSetOf()) { it.takeId }
        val inserted = after.spans.map { it.takeId }.distinct().singleOrNull { it in missing && it !in prior && it !in known } ?: continue
        val first = after.spans.indexOfFirst { it.takeId == inserted }
        val last = after.spans.indexOfLast { it.takeId == inserted }
        if ((first..last).any { after.spans[it].takeId != inserted }) continue
        val layout = TimelineLayout(before.spans)
        val left = after.spans.getOrNull(first - 1)
        val right = after.spans.getOrNull(last + 1)
        val from = if (left == null) 0L else layout.frameOf(SourcePosition(left.takeId, left.sourceEnd)) ?: continue
        val to = if (right == null) layout.duration else layout.frameOf(SourcePosition(right.takeId, right.sourceStart)) ?: continue
        if (from >= to) continue
        val existing = groups.firstOrNull { it.locate(before, layout)?.let { p -> p.start == from && p.end == to } == true }
        val group = existing ?: TakeGroup(inserted, listOf(before.captureVersion(ORIGINAL_TAKE_VERSION, from, to)))
        val start = after.spans.take(first).sumOf { it.frameCount }
        val end = start + after.spans.subList(first, last + 1).sumOf { it.frameCount }
        val version = after.captureVersion(inserted, start, end).copy(levelMatched = true)
        groups = groups.filterNot { it.id == group.id } + group.copy(versions = group.versions + version)
        known += inserted
    }
    return if (groups == takeGroups) this else copy(takeGroups = groups)
}

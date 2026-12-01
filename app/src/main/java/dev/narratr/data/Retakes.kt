package dev.narratr.data

import kotlinx.serialization.Serializable

const val ORIGINAL_TAKE_VERSION = "original"
const val CUT_TAKE_VERSION = "cut"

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
data class TakeGroup(val id: String, val versions: List<TakeVersion>, val colorIndex: Int? = null,
                     val parent: TakeParent? = null)

@Serializable
data class TakeParent(val regionId: String, val versionId: String)

@Serializable
data class TakePlacement(val versionId: String, val start: Long, val end: Long,
                         val passageLinks: List<TakePassageLink> = emptyList(),
                         val pointOrder: Int = 0, val lastAudible: String? = null,
                         val contents: Map<String, TakeContents> = emptyMap())

/** Source clips, chapter anchors, and relative take-region boundaries displaced by a switch. */
@Serializable
data class TakeContents(val audio: TakeVersion, val regions: Map<String, TakePlacement> = emptyMap(),
                        val edgeFade: Long? = null, val matchGainDb: Double = 0.0)

@Serializable
data class TakePassageLink(val positions: Map<String, TakeSourceInterval>)

@Serializable
data class TakeSourceInterval(val from: Long, val until: Long, val length: Long)

data class TakeRegion(val id: String, val start: Long, val end: Long, val activeId: String, val versions: List<TakeVersion>,
                      val colorIndex: Int = 0, val parent: TakeParent? = null)
data class TakePreview(val book: ProjectSnapshot, val start: Long, val end: Long)

private fun TakeGroup.locate(state: TimelineState, layout: TimelineLayout): TakePlacement? {
    state.takePlacements[id]?.let { return it }
    if (parent != null) return null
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

private fun ProjectSnapshot.visibleTakePlacements(layout: TimelineLayout): Map<String, TakePlacement> {
    val groups = takeGroups.associateBy { it.id }
    val located = takeGroups.mapNotNull { group ->
        group.locate(timeline, layout)?.takeUnless { timeline.isTakeDeleted(group.id, it.versionId) }
            ?.let { group.id to it }
    }.toMap()
    return located.filterKeys { id ->
        var parent: TakeParent? = groups[id]?.parent ?: return@filterKeys true
        val visited = mutableSetOf(id)
        while (parent != null && visited.add(parent.regionId) && located[parent.regionId]?.versionId == parent.versionId) {
            parent = groups[parent.regionId]?.parent
        }
        parent == null
    }
}

private fun TimelineState.isTakeDeleted(groupId: String, versionId: String): Boolean =
    versionId in deletedTakeVersions[groupId].orEmpty() || versionId in deletedRetakes ||
        (versionId == CUT_TAKE_VERSION && groupId in deletedCutGroups)

private fun List<TakeGroup>.withTakeColors(): List<TakeGroup> {
    if (all { it.colorIndex != null }) return this
    var next = (mapNotNull { it.colorIndex }.maxOrNull() ?: -1) + 1
    return map { group -> if (group.colorIndex != null) group else group.copy(colorIndex = next++) }
}

fun ProjectSnapshot.takeRegions(): List<TakeRegion> {
    if (takeGroups.isEmpty()) return emptyList()
    val visible = visibleTakePlacements(TimelineLayout(timeline.spans))
    return takeGroups.withTakeColors().filter { it.versions.size > 1 }.mapNotNull { group ->
        val versions = group.versions.filterNot { timeline.isTakeDeleted(group.id, it.id) }
        if (versions.isEmpty() || versions.size == 1 && group.versions.all { it.id == ORIGINAL_TAKE_VERSION || it.id == CUT_TAKE_VERSION }) {
            return@mapNotNull null
        }
        visible[group.id]?.let {
            TakeRegion(group.id, it.start, it.end, it.versionId, versions, requireNotNull(group.colorIndex), group.parent)
        }
    }.sortedWith(compareBy({ it.start }, { timeline.takePlacements[it.id]?.pointOrder ?: 0 }))
}

private fun FrameInterval.contains(other: FrameInterval) = start <= other.start && end >= other.end
private fun FrameInterval.intersects(other: FrameInterval) =
    if (other.start == other.end) other.start > start && other.start < end
    else start < other.end && other.start < end

private val TakeRegion.range get() = FrameInterval(start, end)

internal sealed interface RetakeSelection {
    data class Ready(val range: FrameInterval, val regionId: String? = null, val parent: TakeParent? = null) : RetakeSelection
    data class Conflict(val regions: List<TakeRegion>, val uncovered: List<FrameInterval>) : RetakeSelection
}

internal fun ProjectSnapshot.resolveRetakeSelection(start: Long, end: Long, regionId: String? = null): RetakeSelection {
    require(start >= 0L && start <= end && end <= durationFrames) { "Select a passage to record" }
    val layout = TimelineLayout(timeline.spans)
    val range = FrameInterval(layout.snapToSourceFrame(start), layout.snapToSourceFrame(end))
    val regions = takeRegions()
    val exact = regions.filter { it.range == range }
    if (regionId != null) {
        require(exact.any { it.id == regionId }) { "This take region changed. Select it again." }
        return RetakeSelection.Ready(range, regionId)
    }
    if (exact.size == 1) return RetakeSelection.Ready(range, exact.single().id)
    if (exact.size > 1) return RetakeSelection.Conflict(exact, emptyList())
    require(range.start < range.end) { "Select a passage to record" }

    val overlapping = regions.filter { range.intersects(it.range) }
    val containing = overlapping.filter { it.range.contains(range) }
    val smallest = containing.minByOrNull { it.end - it.start }
    val ambiguousParents = smallest != null && containing.any {
        it.id != smallest.id && (!it.range.contains(smallest.range) || it.range == smallest.range)
    }
    val conflicts = overlapping.filter { it !in containing || ambiguousParents }
    if (conflicts.isEmpty()) {
        return RetakeSelection.Ready(range, parent = smallest?.let { TakeParent(it.id, it.activeId) })
    }
    val uncovered = buildList {
        var cursor = range.start
        for (region in conflicts) {
            val edge = region.start.coerceIn(range.start, range.end)
            if (cursor < edge) add(FrameInterval(cursor, edge))
            cursor = maxOf(cursor, region.end.coerceAtMost(range.end))
        }
        if (cursor < range.end) add(FrameInterval(cursor, range.end))
    }
    return RetakeSelection.Conflict(conflicts, uncovered.filter {
        layout.snapToSourceFrame(it.start) < layout.snapToSourceFrame(it.end)
    })
}

internal fun ProjectSnapshot.crossingTakeRegions(regionId: String): List<TakeRegion> {
    val regions = takeRegions()
    val range = regions.firstOrNull { it.id == regionId }?.range ?: return emptyList()
    return regions.filter { other ->
        val peer = other.range
        range.intersects(peer) && !range.contains(peer) && !peer.contains(range)
    }
}

internal enum class TakeDeletionBlock { LastTake, ActiveOverlap }

internal fun ProjectSnapshot.takeDeletionBlock(regionId: String?, versionId: String): TakeDeletionBlock? {
    if (regionId == null) return TakeDeletionBlock.LastTake.takeIf { versionId == ORIGINAL_TAKE_VERSION }
    val group = takeGroups.firstOrNull { it.id == regionId } ?: return null
    val available = group.versions.filterNot { timeline.isTakeDeleted(regionId, it.id) }
    val version = available.firstOrNull { it.id == versionId } ?: return null
    if (versionId != CUT_TAKE_VERSION && available.none {
            it.id != versionId && it.id != CUT_TAKE_VERSION && (version.spans.isEmpty() || it.spans.isNotEmpty())
        }
    ) return TakeDeletionBlock.LastTake
    val layout = TimelineLayout(timeline.spans)
    val placement = group.locate(timeline, layout) ?: return null
    if (placement.versionId != versionId) return null
    val overlapping = takeGroups.any { other ->
        other.id != regionId && other.locate(timeline, layout)?.let { peer ->
            when {
                // Adjacent legacy cuts can share a timestamp while retaining their original order.
                versionId == CUT_TAKE_VERSION && peer.versionId == CUT_TAKE_VERSION &&
                    placement.start == placement.end && peer.start == peer.end && placement.pointOrder != peer.pointOrder -> false
                placement.start == placement.end -> placement.start in peer.start..peer.end
                peer.start == peer.end -> peer.start in placement.start..placement.end
                else -> placement.start < peer.end && peer.start < placement.end
            }
        } == true
    }
    return TakeDeletionBlock.ActiveOverlap.takeIf { overlapping || placement.contents.values.any { it.regions.isNotEmpty() } }
}

internal fun ProjectSnapshot.removeRetake(takeId: String, regionId: String? = null): ProjectSnapshot {
    val group = takeGroups.firstOrNull { group ->
        (regionId == null || group.id == regionId) && group.versions.any { it.id == takeId }
    }
    if (takeId == CUT_TAKE_VERSION || takeId == ORIGINAL_TAKE_VERSION) {
        require(regionId != null && group != null) { "Choose the take region to edit" }
    } else require(takes.any { it.id == takeId && it.kind == TakeKind.RETAKE && it.finished }) {
        "Only finished takes can be deleted"
    }
    require(regionId == null || group != null) { "This take is no longer in the region" }
    if (takeId in timeline.deletedRetakes || (group != null && timeline.isTakeDeleted(group.id, takeId))) return this
    when (takeDeletionBlock(group?.id, takeId)) {
        TakeDeletionBlock.LastTake -> error("Keep at least one take for this passage.")
        TakeDeletionBlock.ActiveOverlap -> error("Use another take before deleting this overlapping take.")
        null -> Unit
    }
    val placement = group?.locate(timeline, TimelineLayout(timeline.spans))
    val remaining = group?.let { current ->
        current.versions.filter { it.id != takeId && !timeline.isTakeDeleted(current.id, it.id) }
    }.orEmpty()
    val fallback = remaining.firstOrNull { it.spans.isNotEmpty() } ?: remaining.firstOrNull()
    val updated = if (group != null && placement?.versionId == takeId && fallback != null) {
        previewTake(group.id, fallback.id).book.timeline
    } else timeline
    return withEdit(when (takeId) {
        CUT_TAKE_VERSION -> updated.copy(deletedCutGroups = updated.deletedCutGroups + requireNotNull(regionId))
        ORIGINAL_TAKE_VERSION -> {
            val id = requireNotNull(regionId)
            updated.copy(deletedTakeVersions = updated.deletedTakeVersions + (id to (updated.deletedTakeVersions[id].orEmpty() + takeId)))
        }
        else -> updated.copy(deletedRetakes = updated.deletedRetakes + takeId)
    })
}

internal fun ProjectSnapshot.withTakeGroups(groups: List<TakeGroup>, pending: Map<String, String>, state: TimelineState = timeline): ProjectSnapshot {
    val ids = groups.mapTo(mutableSetOf()) { it.id }
    val previousColors = takeGroups.withTakeColors().associate { it.id to it.colorIndex }
    val colored = groups.map { if (it.colorIndex != null) it else it.copy(colorIndex = previousColors[it.id]) }.withTakeColors()
    fun retain(t: TimelineState) = t.copy(takePlacements = t.takePlacements.filterKeys { it in ids },
        deletedCutGroups = t.deletedCutGroups.intersect(ids), deletedTakeVersions = t.deletedTakeVersions.filterKeys { it in ids })
    return if (takeGroups.all { it.id in ids }) copy(takeGroups = colored, pendingRetakes = pending, timeline = state)
        else copy(takeGroups = colored, pendingRetakes = pending, timeline = retain(state), undo = undo.map(::retain), redo = redo.map(::retain))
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

internal fun ProjectSnapshot.prepareRecordingTake(takeId: String, start: Long, end: Long, regionId: String? = null): ProjectSnapshot {
    val selection = resolveRetakeSelection(start, end, regionId) as? RetakeSelection.Ready
        ?: error("Choose a take region or select an uncovered passage before recording.")
    return prepareTake(takeId, selection.range.start, selection.range.end, selection.regionId, selection.parent)
}

internal fun ProjectSnapshot.prepareTake(takeId: String, start: Long, end: Long, regionId: String? = null,
                                        parent: TakeParent? = null): ProjectSnapshot {
    require(start >= 0L && start <= end && end <= durationFrames) { "Select a passage to record" }
    val layout = TimelineLayout(timeline.spans)
    val from = layout.snapToSourceFrame(start)
    val to = layout.snapToSourceFrame(end)
    val visible = visibleTakePlacements(layout)
    val matching = takeGroups.filter { group -> visible[group.id]?.let { it.start == from && it.end == to } == true }
    val existing = when {
        regionId != null -> matching.firstOrNull { it.id == regionId }
        from < to -> matching.firstOrNull()
        else -> matching.singleOrNull()
    }
    require((regionId == null && from < to) || existing != null) { "Choose a passage or a skipped take region" }
    val group = existing ?: TakeGroup(takeId, listOf(timeline.captureVersion(ORIGINAL_TAKE_VERSION, from, to)), parent = parent)
    val active = visible[group.id] ?: TakePlacement(ORIGINAL_TAKE_VERSION, from, to)
    // A denied microphone request may have left an unclaimed target. Retain real recordings and the new request.
    val pending = pendingRetakes.filterKeys { candidate -> takes.any { it.id == candidate } } + (takeId to group.id)
    val groups = (if (existing == null) takeGroups + group else takeGroups)
        .filter { it.versions.size > 1 || it.id in pending.values }
    val placements = (timeline.takePlacements + (group.id to active) +
        parent?.let { mapOf(it.regionId to visible.getValue(it.regionId)) }.orEmpty()).filterKeys { key -> groups.any { it.id == key } }
    return withTakeGroups(groups, pending, timeline.copy(takePlacements = placements))
}

internal fun ProjectSnapshot.cutTake(start: Long, end: Long, newGroupId: String): ProjectSnapshot {
    require(start < end) { "Select audio to cut" }
    val prepared = prepareTake(newGroupId, start, end)
    val groupId = prepared.pendingRetakes.getValue(newGroupId)
    val groups = prepared.takeGroups.map { group ->
        if (group.id == groupId && group.versions.none { it.id == CUT_TAKE_VERSION })
            group.copy(versions = group.versions + TakeVersion(CUT_TAKE_VERSION, emptyList(), levelMatched = true)) else group
    }
    val stored = prepared.copy(takeGroups = groups, pendingRetakes = prepared.pendingRetakes - newGroupId)
    val available = stored.copy(timeline = stored.timeline.copy(deletedCutGroups = stored.timeline.deletedCutGroups - groupId))
    return stored.withEdit(available.previewTake(groupId, CUT_TAKE_VERSION).book.timeline)
}

internal fun ProjectSnapshot.keepVersion(takeId: String, groupId: String, gainDb: Double, fadeFrames: Long,
                                         levelMatched: Boolean): ProjectSnapshot {
    val take = takes.first { it.id == takeId }
    require(take.kind == TakeKind.RETAKE && take.finished) { "Finish recording the take first" }
    require(fadeFrames >= 0 && gainDb.isFinite())
    val group = takeGroups.first { it.id == groupId }
    val previous = group.versions.firstOrNull { it.id == takeId }
    val clips = previous?.spans?.map { span -> span.copy(gainDb = span.gainDb - span.matchGainDb + gainDb, matchGainDb = gainDb) }
        ?: if (take.frameCount == 0L) emptyList() else listOf(TimelineSpan(takeId, 0, take.frameCount, gainDb = gainDb, matchGainDb = gainDb))
    val version = (previous ?: TakeVersion(takeId, clips)).copy(spans = clips, levelMatched = levelMatched || clips.isEmpty()).withEdgeFades(fadeFrames)
    val versions = if (group.versions.any { it.id == takeId }) group.versions.map { if (it.id == takeId) version else it }
        else group.versions + version
    return copy(takeGroups = takeGroups.map { if (it.id == group.id) it.copy(versions = versions) else it },
        pendingRetakes = pendingRetakes - takeId)
}

internal fun TakeVersion.withEdgeFades(frames: Long): TakeVersion {
    require(frames >= 0L)
    if (spans.isEmpty()) return this
    val end = spans.sumOf { it.frameCount }
    return copy(joins = listOf(TimelineJoin(0, frames)) + joins.filter { it.frame in 1 until end } + TimelineJoin(end, frames))
}

internal fun ProjectSnapshot.changeTakeFade(regionId: String, versionId: String, frames: Long): ProjectSnapshot {
    require(!timeline.isTakeDeleted(regionId, versionId) && frames >= 0)
    val group = takeGroups.first { it.id == regionId }
    require(group.versions.any { it.id == versionId && it.spans.isNotEmpty() })
    val groups = takeGroups.map { item ->
        if (item.id != regionId) item else item.copy(versions = item.versions.map { version ->
            if (version.id == versionId) version.withEdgeFades(frames) else version
        })
    }
    val placement = group.locate(timeline, TimelineLayout(timeline.spans))
    if (placement?.versionId != versionId) return copy(takeGroups = groups)
    return changePassageFade(placement.start, placement.end, frames).copy(takeGroups = groups)
}

internal fun ProjectSnapshot.changePassageFade(start: Long, end: Long, frames: Long): ProjectSnapshot {
    require(start >= 0 && end <= durationFrames && start < end && frames >= 0)
    val edges = setOf(start, end)
    val joins = timeline.joins.filterNot { it.frame in edges } +
        edges.filter { it in 1 until durationFrames }.map { TimelineJoin(it, frames) }
    return copy(timeline = timeline.copy(joins = joins.sortedBy { it.frame }))
}

/** The candidate is assembled by the exact edit used for activation; previews never change history or files. */
fun ProjectSnapshot.previewTake(regionId: String, versionId: String): TakePreview {
    return assembleTake(regionId, versionId, refresh = false)
}

internal fun ProjectSnapshot.assembleTake(regionId: String, versionId: String, refresh: Boolean): TakePreview {
    require(!timeline.isTakeDeleted(regionId, versionId)) { "This take was deleted" }
    if (takeGroups.firstOrNull { it.id == regionId }?.parent != null) {
        require(regionId in visibleTakePlacements(TimelineLayout(timeline.spans))) { "Switch to the parent take to use this correction." }
    }
    val preview = swapTake(regionId, versionId, refresh)
    if (preview.book === this || (timeline.deletedRetakes.isEmpty() && timeline.deletedCutGroups.isEmpty() &&
            timeline.deletedTakeVersions.isEmpty())) return preview
    var book = preview.book
    // Switching an outer passage can restore a saved placement of a nested take.
    while (true) {
        val deleted = book.timeline.takePlacements.entries
            .firstOrNull { (id, placement) -> book.timeline.isTakeDeleted(id, placement.versionId) } ?: break
        val group = book.takeGroups.firstOrNull { it.id == deleted.key }
        val versions = group?.versions.orEmpty().filterNot { book.timeline.isTakeDeleted(deleted.key, it.id) }
        val fallback = versions.firstOrNull { it.spans.isNotEmpty() } ?: versions.firstOrNull()
        book = if (fallback != null) book.swapTake(deleted.key, fallback.id, refresh = false).book
            else book.copy(timeline = book.timeline.copy(takePlacements = book.timeline.takePlacements - deleted.key))
    }
    if (book === preview.book) return preview
    val range = book.timeline.takePlacements[regionId]
    if (range != null) return TakePreview(book, range.start, range.end)
    val before = TimelineLayout(preview.book.timeline.spans)
    val after = TimelineLayout(book.timeline.spans)
    return TakePreview(book, after.mapFrame(before, preview.start), after.mapFrame(before, preview.end))
}

private fun ProjectSnapshot.swapTake(regionId: String, versionId: String, refresh: Boolean): TakePreview {
    val group = takeGroups.first { it.id == regionId }
    val placement = requireNotNull(group.locate(timeline, TimelineLayout(timeline.spans))) { "This passage is no longer on the timeline" }
    val requested = group.versions.first { it.id == versionId }
    if (placement.versionId == versionId && !refresh) return TakePreview(this, placement.start, placement.end)
    val children = takeGroups.groupBy { it.parent?.regionId }
    val nested = buildSet {
        val pending = ArrayDeque(listOf(regionId))
        while (pending.isNotEmpty()) {
            for (child in children[pending.removeFirst()].orEmpty()) {
                if (add(child.id)) pending.add(child.id)
            }
        }
    }
    val groupsById = takeGroups.associateBy { it.id }
    val ancestors = buildSet<String> {
        var parent = group.parent?.regionId
        while (parent != null && parent != regionId && add(parent)) parent = groupsById[parent]?.parent?.regionId
    }
    val point = placement.start == placement.end
    val contents = placement.contents.toMutableMap()
    val hasNestedAtPoint = point && nested.any { it in timeline.takePlacements }
    val current = if (!point || hasNestedAtPoint) {
        val definition = group.versions.first { it.id == placement.versionId }
        timeline.captureContents(regionId, placement, definition, nested, ancestors).also { contents[placement.versionId] = it }
    } else null
    val previous = if (point) contents[placement.lastAudible] else current
    val cached = contents[requested.id]
    if (point && requested.spans.isEmpty() && cached == null && !hasNestedAtPoint) {
        val updated = placement.copy(versionId = versionId)
        return TakePreview(copy(timeline = timeline.copy(takePlacements = timeline.takePlacements - nested + (regionId to updated))),
            placement.start, placement.end)
    }
    val target = if (cached != null && (!refresh || cached.regions.keys.any { it in nested })) cached.audioFor(requested)
        else requested
    val mapper = previous?.takeIf { target.spans.isNotEmpty() && it.audio.id != target.id }
        ?.let { TakePassages(it.audio, target, placement.passageLinks) }
    // A skipped passage keeps its source-scoped edits dormant. When a different recording
    // is inserted here, move those edits directly from the last audible recording to it.
    val rack = timeline.effects ?: timeline.effectRack().takeIf { rules -> rules.any { it.scope.passage.isNotEmpty() } }
    val markers = timeline.withMarkerIdentities().selectionMarkers
    val scopes = (rack.orEmpty().map { it.scope } + timeline.effectSelections + markers.map { it.scope }).distinct()
        .associateWith { mapper?.remap(it) ?: it }
    val remapped = timeline.copy(effects = rack?.map { it.copy(scope = scopes.getValue(it.scope)) },
        effectSelections = timeline.effectSelections.map { scopes.getValue(it) }.distinct(),
        selectionMarkers = markers.map { it.copy(scope = scopes.getValue(it.scope)) })
    val length = target.spans.sumOf { it.frameCount }
    val joins = if (point) insertionJoins(placement.start, target, length) else target.joins
    var swapped = TimelineEditor.replaceAudio(remapped, placement.start, placement.end, target.spans, joins)
    val peers = timeline.takePlacements.filterKeys { it != regionId && it !in ancestors }
    val placements = swapped.takePlacements.toMutableMap()
    // Separate co-located skips in their timeline order. Restoring B before A or A before B
    // must reconstruct A,B, even when both are at frame zero on a completely empty book.
    val leftPoints = peers.filterValues { it.start == placement.start && it.end == it.start &&
        (!point || it.pointOrder < placement.pointOrder) }.entries.sortedBy { it.value.pointOrder }
    val rightPoints = peers.filterValues { it.start == placement.end && it.end == it.start &&
        (!point || it.pointOrder >= placement.pointOrder) }.entries.sortedBy { it.value.pointOrder }
    for ((order, entry) in leftPoints.withIndex())
        placements[entry.key] = entry.value.copy(start = placement.start, end = placement.start, pointOrder = order)
    for ((order, entry) in rightPoints.withIndex())
        placements[entry.key] = entry.value.copy(start = placement.start + length, end = placement.start + length,
            pointOrder = if (length == 0L) leftPoints.size + 1 + order else order)
    if (point) for ((id, peer) in peers) {
        if (peer.start < placement.start && peer.end == placement.start) placements[id] = peer
    }
    placements.keys.removeAll(nested)
    if (cached != null) {
        val before = TimelineLayout(cached.audio.spans)
        val after = TimelineLayout(target.spans)
        fun frame(offset: Long) = placement.start + after.mapFrame(before, offset)
        for ((id, relative) in cached.regions) {
            if (id in ancestors) continue
            val surviving = placements[id]
            val hasStart = relative.start in 0..before.duration
            val hasEnd = relative.end in 0..before.duration
            if ((hasStart && hasEnd) || surviving != null) {
                placements[id] = (surviving ?: relative).copy(
                    start = if (hasStart) frame(relative.start) else requireNotNull(surviving).start,
                    end = if (hasEnd) frame(relative.end) else requireNotNull(surviving).end)
            }
        }
    }
    // An ancestor contains the replacement even when both placements share a boundary or are empty.
    val lengthChange = length - (placement.end - placement.start)
    for (id in ancestors) {
        val ancestor = timeline.takePlacements[id] ?: continue
        if (ancestor.start <= placement.start && ancestor.end >= placement.end) {
            placements[id] = ancestor.copy(end = ancestor.end + lengthChange)
        }
    }
    placements[group.id] = TakePlacement(target.id, placement.start, placement.start + length,
        mapper?.links ?: placement.passageLinks, leftPoints.size, if (point) placement.lastAudible else previous?.audio?.id, contents)
    if (length > 0 && previous != null) {
        val keepAtPoint = leftPoints.flatMap { (_, p) -> p.contents[p.lastAudible]?.audio?.sectionPositions.orEmpty().keys }.toSet()
        swapped = swapped.restoreChapters(timeline, placement, previous.audio, target, keepAtPoint)
    }
    swapped = swapped.copy(takePlacements = placements).resolveRack()
    val range = swapped.takePlacements.getValue(group.id)
    return TakePreview(copy(timeline = swapped), range.start, range.end)
}

/** A crossfade at a book edge is dormant until the neighboring skipped audio returns. */
private fun ProjectSnapshot.insertionJoins(point: Long, target: TakeVersion, length: Long): List<TimelineJoin> {
    val joins = target.joins.toMutableList()
    for (group in takeGroups) {
        val peer = timeline.takePlacements[group.id] ?: continue
        if (peer.start == peer.end || (peer.start != point && peer.end != point)) continue
        val edge = if (peer.end == point) 0L else length
        if (joins.any { it.frame == edge }) continue
        val definition = group.versions.first { it.id == peer.versionId }
        val audio = peer.contents[peer.versionId]?.audioFor(definition) ?: definition
        val peerEdge = if (peer.end == point) audio.spans.sumOf { it.frameCount } else 0L
        audio.joins.firstOrNull { it.frame == peerEdge }?.let { joins += it.copy(frame = edge) }
    }
    return joins
}

private fun TimelineState.captureContents(
    groupId: String, placement: TakePlacement, definition: TakeVersion, nested: Set<String>, ancestors: Set<String>,
): TakeContents {
    val from = placement.start
    val end = placement.end
    val regions = buildMap {
        for ((id, peer) in takePlacements) {
            if (id == groupId || id in ancestors || (id !in nested && (peer.start >= end || peer.end <= from))) continue
            if (peer.start < from && peer.end > end) continue
            val inside = peer.start >= from && peer.end <= end
            put(id, peer.copy(start = peer.start - from, end = peer.end - from,
                contents = if (inside) peer.contents else emptyMap()))
        }
    }
    return TakeContents(captureVersion(placement.versionId, from, end), regions,
        definition.joins.firstOrNull { it.frame == 0L }?.fadeFrames, definition.spans.firstOrNull()?.matchGainDb ?: 0.0)
}

private fun TakeContents.audioFor(definition: TakeVersion): TakeVersion {
    val fade = definition.joins.firstOrNull { it.frame == 0L }?.fadeFrames
    var saved = if (fade != null && fade != edgeFade) audio.withEdgeFades(fade) else audio
    val gain = definition.spans.firstOrNull()?.matchGainDb
    if (definition.id != ORIGINAL_TAKE_VERSION && gain != null && gain != matchGainDb) {
        saved = saved.copy(spans = saved.spans.map { span ->
            if (span.takeId == definition.id) span.copy(gainDb = span.gainDb + gain - span.matchGainDb, matchGainDb = gain) else span
        })
    }
    return saved
}

private fun TimelineState.restoreChapters(oldState: TimelineState, placement: TakePlacement, previous: TakeVersion,
                                          target: TakeVersion, keepAtPoint: Set<String>): TimelineState {
    val old = TimelineLayout(previous.spans)
    val next = TimelineLayout(target.spans)
    val layout = TimelineLayout(spans)
    val atPoint = oldState.sections.filter { it.frame == placement.start }.map { it.id }.toSet()
    val anchors = sectionPositions.toMutableMap()
    val restored = sections.mapIndexed { index, section ->
        if (index == 0 && section.frame == 0L) return@mapIndexed section
        val oldFrame = old.frameOf(previous.sectionPositions[section.id])
        val point = placement.start == placement.end
        val frame = when {
            point && section.id in atPoint && section.id in keepAtPoint -> placement.start
            oldFrame != null && (!point || section.id in atPoint) -> placement.start +
                (next.frameOf(target.sectionPositions[section.id]) ?: TimelineEditor.proportionalFrame(oldFrame, next.duration, old.duration))
            else -> return@mapIndexed section
        }
        layout.anchorAt(frame)?.let { anchors[section.id] = it }
        section.copy(frame = frame)
    }.sortedBy { it.frame }
    return copy(sections = restored, sectionPositions = anchors)
}

/** Pre-version projects still have the edit immediately before and after an accepted retake in undo/redo. */
internal fun ProjectSnapshot.recoverTakeGroups(): ProjectSnapshot {
    val known = takeGroups.flatMapTo(mutableSetOf()) { group -> group.versions.map { it.id } }
    val missing = takes.filter { it.kind == TakeKind.RETAKE && it.finished && it.id !in known }.map { it.id }.toSet()
    if (missing.isEmpty() || (undo.isEmpty() && redo.isEmpty())) return this
    var groups = takeGroups.withTakeColors()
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
    return if (groups == takeGroups) this else copy(takeGroups = groups.withTakeColors())
}

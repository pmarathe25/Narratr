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
data class TakeGroup(val id: String, val versions: List<TakeVersion>)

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

private fun TimelineState.isTakeDeleted(groupId: String, versionId: String): Boolean =
    versionId in deletedRetakes || (versionId == CUT_TAKE_VERSION && groupId in deletedCutGroups)

fun ProjectSnapshot.takeRegions(): List<TakeRegion> {
    if (takeGroups.isEmpty()) return emptyList()
    val layout = TimelineLayout(timeline.spans)
    return takeGroups.filter { it.versions.size > 1 }.mapNotNull { group ->
        val versions = group.versions.filterNot { timeline.isTakeDeleted(group.id, it.id) }
        if (versions.size < 2) return@mapNotNull null
        group.locate(timeline, layout)?.takeUnless { timeline.isTakeDeleted(group.id, it.versionId) }
            ?.let { TakeRegion(group.id, it.start, it.end, it.versionId, versions) }
    }.sortedWith(compareBy({ it.start }, { timeline.takePlacements[it.id]?.pointOrder ?: 0 }))
}

internal fun ProjectSnapshot.removeRetake(takeId: String, regionId: String? = null): ProjectSnapshot {
    val group = takeGroups.firstOrNull { group ->
        (regionId == null || group.id == regionId) && group.versions.any { it.id == takeId }
    }
    if (takeId == CUT_TAKE_VERSION) {
        require(regionId != null && group != null) { "Choose the take region to edit" }
    } else require(takes.any { it.id == takeId && it.kind == TakeKind.RETAKE && it.finished }) {
        "Only finished takes can be deleted"
    }
    require(regionId == null || group != null) { "This take is no longer in the region" }
    if (takeId in timeline.deletedRetakes || (group != null && timeline.isTakeDeleted(group.id, takeId))) return this
    val activeGroup = group?.takeIf { it.locate(timeline, TimelineLayout(timeline.spans))?.versionId == takeId }
    val updated = activeGroup?.let { previewTake(it.id, ORIGINAL_TAKE_VERSION).book.timeline } ?: timeline
    return withEdit(if (takeId == CUT_TAKE_VERSION) updated.copy(deletedCutGroups = updated.deletedCutGroups + requireNotNull(regionId))
        else updated.copy(deletedRetakes = updated.deletedRetakes + takeId))
}

internal fun ProjectSnapshot.withTakeGroups(groups: List<TakeGroup>, pending: Map<String, String>, state: TimelineState = timeline): ProjectSnapshot {
    val ids = groups.mapTo(mutableSetOf()) { it.id }
    fun retain(t: TimelineState) = t.copy(takePlacements = t.takePlacements.filterKeys { it in ids },
        deletedCutGroups = t.deletedCutGroups.intersect(ids))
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

internal fun ProjectSnapshot.prepareTake(takeId: String, start: Long, end: Long, regionId: String? = null): ProjectSnapshot {
    require(start >= 0L && start <= end && end <= durationFrames) { "Select a passage to record" }
    val layout = TimelineLayout(timeline.spans)
    val from = layout.snapToSourceFrame(start)
    val to = layout.snapToSourceFrame(end)
    val matching = takeGroups.filter { group -> group.locate(timeline, layout)?.let { it.start == from && it.end == to } == true }
    val existing = when {
        regionId != null -> matching.firstOrNull { it.id == regionId }
        from < to -> matching.firstOrNull()
        else -> matching.singleOrNull()
    }
    require((regionId == null && from < to) || existing != null) { "Choose a passage or a skipped take region" }
    val group = existing ?: TakeGroup(takeId, listOf(timeline.captureVersion(ORIGINAL_TAKE_VERSION, from, to)))
    val active = group.locate(timeline, layout) ?: TakePlacement(ORIGINAL_TAKE_VERSION, from, to)
    // A denied microphone request may have left an unclaimed target. Retain real recordings and the new request.
    val pending = pendingRetakes.filterKeys { candidate -> takes.any { it.id == candidate } } + (takeId to group.id)
    val groups = (if (existing == null) takeGroups + group else takeGroups)
        .filter { it.versions.size > 1 || it.id in pending.values }
    val placements = (timeline.takePlacements + (group.id to active)).filterKeys { key -> groups.any { it.id == key } }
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
    require(versionId != ORIGINAL_TAKE_VERSION && !timeline.isTakeDeleted(regionId, versionId) && frames >= 0)
    val group = takeGroups.first { it.id == regionId }
    require(group.versions.any { it.id == versionId && it.spans.isNotEmpty() })
    val groups = takeGroups.map { item ->
        if (item.id != regionId) item else item.copy(versions = item.versions.map { version ->
            if (version.id == versionId) version.withEdgeFades(frames) else version
        })
    }
    val placement = group.locate(timeline, TimelineLayout(timeline.spans))
    if (placement?.versionId != versionId) return copy(takeGroups = groups)
    val edges = setOf(placement.start, placement.end)
    val joins = timeline.joins.filterNot { it.frame in edges } +
        edges.filter { it in 1 until durationFrames }.map { TimelineJoin(it, frames) }
    return copy(takeGroups = groups, timeline = timeline.copy(joins = joins.sortedBy { it.frame }))
}

/** The candidate is assembled by the exact edit used for activation; previews never change history or files. */
fun ProjectSnapshot.previewTake(regionId: String, versionId: String): TakePreview {
    return assembleTake(regionId, versionId, refresh = false)
}

internal fun ProjectSnapshot.assembleTake(regionId: String, versionId: String, refresh: Boolean): TakePreview {
    require(!timeline.isTakeDeleted(regionId, versionId)) { "This take was deleted" }
    val preview = swapTake(regionId, versionId, refresh)
    if (preview.book === this || (timeline.deletedRetakes.isEmpty() && timeline.deletedCutGroups.isEmpty())) return preview
    var book = preview.book
    // Switching an outer passage can restore a saved placement of a nested take.
    while (true) {
        val deleted = book.timeline.takePlacements.entries
            .firstOrNull { (id, placement) -> book.timeline.isTakeDeleted(id, placement.versionId) } ?: break
        book = book.swapTake(deleted.key, ORIGINAL_TAKE_VERSION, refresh = false).book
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
    val point = placement.start == placement.end
    val contents = placement.contents.toMutableMap()
    val previous = if (point) contents[placement.lastAudible] else {
        val definition = group.versions.first { it.id == placement.versionId }
        timeline.captureContents(regionId, placement, definition).also { contents[placement.versionId] = it }
    }
    if (point && requested.spans.isEmpty()) {
        val updated = placement.copy(versionId = versionId)
        return TakePreview(copy(timeline = timeline.copy(takePlacements = timeline.takePlacements + (regionId to updated))),
            placement.start, placement.end)
    }
    val cached = contents[requested.id]
    val target = if (refresh || cached == null) requested else cached.audioFor(requested)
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
    val peers = timeline.takePlacements.filterKeys { it != regionId }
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
    if (cached != null && length > 0) {
        val before = TimelineLayout(cached.audio.spans)
        val after = TimelineLayout(target.spans)
        fun frame(offset: Long) = placement.start + after.mapFrame(before, offset)
        for ((id, relative) in cached.regions) {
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
    placements[group.id] = TakePlacement(target.id, placement.start, placement.start + length,
        mapper?.links ?: placement.passageLinks, leftPoints.size, previous?.audio?.id, contents)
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

private fun TimelineState.captureContents(groupId: String, placement: TakePlacement, definition: TakeVersion): TakeContents {
    val from = placement.start
    val end = placement.end
    val regions = buildMap {
        for ((id, peer) in takePlacements) {
            if (id == groupId || peer.start >= end || peer.end <= from) continue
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

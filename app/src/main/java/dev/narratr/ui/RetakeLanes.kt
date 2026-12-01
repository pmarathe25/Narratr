package dev.narratr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.R
import dev.narratr.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlin.math.roundToInt

internal val TakeInk = Color(0xFFF0BC95)

internal data class TakeMarker(val region: TakeRegion, val lane: Int) {
    val ink: Color get() = if (region.colorIndex == 0) TakeInk else selectionInk(region.colorIndex)
}

internal fun takeMarkers(regions: List<TakeRegion>): List<TakeMarker> {
    val laneEnds = mutableListOf<TakeRegion>()
    return regions.sortedBy { it.start }.map { region ->
        // Adjacent ranges can share a lane. A point at their boundary needs room for its pin.
        val lane = laneEnds.indexOfFirst { previous ->
            previous.end < region.start ||
                (previous.end == region.start && previous.start < previous.end && region.start < region.end)
        }
        if (lane >= 0) laneEnds[lane] = region else laneEnds += region
        TakeMarker(region, if (lane >= 0) lane else laneEnds.lastIndex)
    }
}

internal fun TakeRegion.isVisibleIn(window: WaveWindow): Boolean =
    if (start == end) start in window.start..window.end else start < window.end && end > window.start

internal fun List<TakeVersion>.versionNames(): Map<String, String> {
    val severalEmpty = count {
        it.id != ORIGINAL_TAKE_VERSION && it.id != CUT_TAKE_VERSION && it.spans.isEmpty()
    } > 1
    var number = 0
    return associate { version ->
        val name = when (version.id) {
            CUT_TAKE_VERSION -> "No audio"
            else -> {
                number++
                when {
                    version.id == ORIGINAL_TAKE_VERSION || version.spans.isNotEmpty() -> "Take $number"
                    severalEmpty -> "Empty take $number"
                    else -> "Empty take"
                }
            }
        }
        version.id to name
    }
}

private fun TakeRegion.pointLabel(): String = if (activeId == CUT_TAKE_VERSION) "Deleted audio" else "Empty take"

@Composable
internal fun TakesPanel(
    book: ProjectSnapshot,
    markers: List<TakeMarker>,
    originalRange: Selection,
    newestVersion: String?,
    selection: Selection?,
    cache: WaveformCache,
    model: StudioModel,
    enabled: Boolean,
    onUse: (String, String) -> Unit,
    onAttach: (SourceTake, Selection) -> Unit,
    onDelete: (String, String?) -> Unit,
    onPointTake: (TakeRegion) -> Unit,
) {
    val context = LocalContext.current
    val drafts = remember(book.takes, book.takeGroups, book.timeline.spans, book.timeline.takePlacements,
        book.timeline.deletedRetakes, book.timeline.deletedTakeVersions, book.timeline.deletedCutGroups,
        book.pendingRetakes, book.undo, book.redo) {
        val placed = book.revisions.flatMap { it.spans.asSequence() }.map { it.takeId }.toMutableSet()
        book.takeGroups.forEach { group -> group.versions.forEach { placed += it.id } }
        book.takes.filter {
            it.kind == TakeKind.RETAKE && it.finished &&
                it.id !in placed && it.id !in book.timeline.deletedRetakes
        }.map { take ->
            val range = savedRetakeRange(context, book, take.id)?.takeIf {
                take.id in book.pendingRetakes ||
                    runCatching { book.resolveRetakeSelection(it.start, it.end) }.getOrNull() is RetakeSelection.Ready
            }
            take to range
        }
    }
    LaunchedEffect(drafts) {
        for ((take, range) in drafts) if (range != null) {
            val gain = matchedGain(model, book, range, take)
            runCatching { model.repository.keepRetake(book.id, range.start, range.end, take.id, gain) }
                .onFailure { if (it is CancellationException) throw it else model.report(it.message) }
        }
    }
    val unassigned = drafts.filter { it.second == null }.map { it.first }
    val hasPassage = markers.isNotEmpty() || originalRange.length > 0
    val passageCount = if (hasPassage) markers.sumOf { it.region.versions.size }.coerceAtLeast(1) else 0
    val count = passageCount + unassigned.size
    if (count == 0) return
    val expanded by model.takesExpanded.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button) { model.setTakesExpanded(!expanded) }
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(Icons.Default.ArrowDropDown, null, Modifier.size(20.dp).rotate(if (expanded) 180f else 0f), tint = TakeInk)
        Text("Takes ($count)", color = TakeInk, style = MaterialTheme.typography.labelLarge)
    }
    if (!expanded) return
    val passages: List<TakeMarker?> = if (hasPassage) markers.ifEmpty { listOf(null) } else emptyList()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        passages.forEach { marker ->
            val region = marker?.region
            val range = region?.let { Selection(it.start, it.end) } ?: originalRange
            val ink = marker?.ink ?: TakeInk
            key(region?.id) {
                Column {
                    val time = if (region != null && range.length == 0L) "${region.pointLabel()} · ${range.timeLabel()}"
                        else range.timeLabel()
                    val parentTake = region?.parent?.let { parent ->
                        book.takeGroups.firstOrNull { it.id == parent.regionId }?.versions?.versionNames()?.get(parent.versionId)
                    }
                    val label = buildAnnotatedString {
                        append(time)
                        if (parentTake != null) withStyle(SpanStyle(color = MeterMuted)) { append(" · On $parentTake") }
                    }
                    val headingModifier = if (region != null && range.length == 0L) {
                        Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = "Select passage") { onPointTake(region) }
                    } else Modifier
                    Text(label, headingModifier.padding(bottom = 6.dp).semantics { heading() }, color = ink,
                        style = MaterialTheme.typography.labelMedium)
                    RegionVersions(book, region, range, ink, newestVersion, cache, model, enabled, onUse,
                        onDelete = { onDelete(it, region?.id) })
                }
            }
        }
    }
    SavedTakeShelf(unassigned, selection, enabled, onAttach, onDelete = { onDelete(it, null) })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RegionVersions(
    book: ProjectSnapshot,
    region: TakeRegion?,
    range: Selection,
    ink: Color,
    newestVersion: String?,
    cache: WaveformCache,
    model: StudioModel,
    enabled: Boolean,
    onUse: (String, String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val regionId = region?.id
    val versions = region?.versions ?: OriginalVersion
    val allVersions = book.takeGroups.firstOrNull { it.id == regionId }?.versions ?: versions
    val names = remember(allVersions) { allVersions.versionNames() }
    var editingVersion by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingVersion by rememberSaveable { mutableStateOf<String?>(null) }
    val listening = model.listening.collectAsStateWithLifecycle()
    val playingVersion by remember(book.id, regionId, listening) {
        derivedStateOf(structuralEqualityPolicy()) {
            (listening.value?.takeIf { it.projectId == book.id }?.takePreview as? TakePreview.Version)
                ?.takeIf { it.regionId == regionId }?.versionId
        }
    }
    DisposableEffect(book.id, regionId, range.takeIf { region == null }) {
        onDispose {
            val preview = model.listening.value?.takeIf { it.projectId == book.id }?.takePreview
            if (preview != null && preview.regionId == regionId) model.stopPlayback()
        }
    }
    val lane: @Composable (Int, TakeVersion, Boolean) -> Unit = { index, version, stackActions ->
        val label = names.getValue(version.id)
        val active = (region?.activeId ?: ORIGINAL_TAKE_VERSION) == version.id
        val source = book.takes.firstOrNull { it.id == version.id && it.kind == TakeKind.RETAKE }
        val partial = source?.interrupted == true
        val takePreview = TakePreview.Version(regionId, version.id)
        val playing = playingVersion == version.id
        val proposal = remember(book, regionId, range, version.id) {
            if (regionId == null) dev.narratr.data.TakePreview(book, range.start, range.end)
            else book.previewTake(regionId, version.id)
        }
        val audible = proposal.end > proposal.start
        val needsLevelMatch = regionId != null && source != null && audible && !version.levelMatched
        val ready = enabled && !needsLevelMatch
        val playingTake by remember(takePreview, proposal.start, listening) {
            derivedStateOf {
                listening.value?.let { it.projectId == book.id && it.takePreview == takePreview && !it.preparing && it.frame >= proposal.start } == true
            }
        }
        LaunchedEffect(version.id, version.levelMatched) {
            if (needsLevelMatch) {
                val reference = region.versions.firstOrNull { it.id != version.id && it.spans.isNotEmpty() }
                val base = reference?.let { book.previewTake(region.id, it.id) }
                val gain = if (base == null) 0.0 else matchedGain(model, base.book, Selection(base.start, base.end), source)
                val current = model.repository.getProject(book.id)?.takeRegions()?.find { it.id == regionId }
                if (current?.versions?.any { it.id == version.id && !it.levelMatched } == true) {
                    runCatching { model.repository.keepRetake(book.id, current.start, current.end, version.id, gain) }
                        .onFailure { if (it is CancellationException) throw it else model.report(it.message) }
                }
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(end = 7.dp), horizontalArrangement = Arrangement.End,
            itemVerticalAlignment = Alignment.CenterVertically) {
            val auditionAction = if (audible) Modifier.clickable(enabled = ready, role = Role.Button) {
                if (playing) model.stopPlayback()
                else model.play(proposal.book, (proposal.start - 3L * SAMPLE_RATE).coerceAtLeast(0L), proposal.end,
                    cleaned = true, preview = true, takePreview = takePreview)
            }.semantics { contentDescription = if (playing) "Stop $label" else "Play $label" }
            else Modifier.semantics(mergeDescendants = true) {}
            val auditionWidth = if (stackActions && audible) Modifier.fillMaxWidth()
                else Modifier.weight(1f)
            Row(auditionWidth.then(auditionAction).semantics {
                if (playing) stateDescription = if (playingTake) "Playing take" else "Lead-in"
                else if (active) stateDescription = "Active"
            }.background(if (playingTake) ink.copy(alpha = .12f) else Color.Transparent)
                .heightIn(min = 55.dp).padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (audible) Glyph(if (playing) R.drawable.overlay_pause else R.drawable.overlay_resume, tint = ink,
                    modifier = Modifier.size(13.dp))
                else Box(Modifier.width(13.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(7.dp).rotate(45f).background(ink))
                }
                Column {
                    Text(label, color = if (active) ink else Color.White, style = MaterialTheme.typography.labelLarge)
                    val detail = when {
                        playingTake -> "Playing take"
                        playing -> "Lead-in"
                        partial -> "Interrupted"
                        else -> clock(proposal.end - proposal.start, true)
                    }
                    Text(detail, color = if (playingTake) ink else if (partial) MeterLive else MeterMuted,
                        style = MaterialTheme.typography.labelSmall)
                }
                if (audible) LaneWaveform(proposal.book, proposal.start, proposal.end, cache,
                    if (active || playingTake) ink else MeterMuted, Modifier.weight(1f).height(28.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (active) {
                    Row(Modifier.widthIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally)) {
                        Glyph(R.drawable.overlay_check, tint = ink, modifier = Modifier.size(12.dp))
                        Text("Active", color = ink, style = MaterialTheme.typography.labelSmall)
                    }
                } else if (regionId != null) TextButton(enabled = ready,
                    modifier = Modifier.widthIn(min = 58.dp).semantics { contentDescription = "Use $label" },
                    onClick = { onUse(regionId, version.id) }) { Text("Use", color = if (ready) ink else MeterMuted) }
                if (audible) {
                    TakeActionIcon(R.drawable.ic_crossfade, "Crossfade for $label", ready) {
                        model.stopPlayback()
                        editingVersion = version.id
                    }
                }
                TakeActionIcon(R.drawable.ic_delete_project, "Delete $label", enabled) { deletingVersion = version.id }
            }
        }
        if (index < versions.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 9.dp),
            color = Color.White.copy(alpha = .09f))
    }
    val panel = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = .035f))
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stackActions = maxWidth < 300.dp
        if (versions.size <= 4) {
            Column(panel) {
                versions.forEachIndexed { index, version -> key(version.id) { lane(index, version, stackActions) } }
            }
        } else {
            val initial = versions.indexOfFirst { it.id == newestVersion }.takeIf { it >= 0 }
                ?: versions.indexOfFirst { it.id == region?.activeId }.coerceAtLeast(0)
            val list = rememberLazyListState(initialFirstVisibleItemIndex = initial)
            LaunchedEffect(newestVersion) {
                val index = versions.indexOfFirst { it.id == newestVersion }
                if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
            }
            LazyColumn(panel.heightIn(max = 250.dp), state = list) {
                itemsIndexed(versions, key = { _, version -> version.id }) { index, version ->
                    lane(index, version, stackActions)
                }
            }
        }
    }
    versions.find { it.id == editingVersion }?.let { version ->
        TakeJoinSettings(book, regionId, range, version, names.getValue(version.id), cache, model,
            onClose = { model.stopPlayback(); editingVersion = null })
    }
    versions.find { it.id == deletingVersion }?.let { version ->
        DeleteTakeDialog(names.getValue(version.id), active = version.id == region?.activeId,
            block = book.takeDeletionBlock(regionId, version.id),
            onDismiss = { deletingVersion = null },
            onDelete = { deletingVersion = null; onDelete(version.id) })
    }
}

private val OriginalVersion = listOf(TakeVersion(ORIGINAL_TAKE_VERSION, emptyList()))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TakeActionIcon(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(enabled = enabled, onClick = onClick, modifier = Modifier.size(48.dp),
            colors = IconButtonDefaults.iconButtonColors(contentColor = MeterMuted, disabledContentColor = MeterMuted.copy(alpha = .42f))) {
            Glyph(icon, label, modifier = Modifier.size(17.dp))
        }
    }
}

@Composable
private fun TakeJoinSettings(
    book: ProjectSnapshot,
    regionId: String?,
    range: Selection,
    version: TakeVersion,
    label: String,
    cache: WaveformCache,
    model: StudioModel,
    onClose: () -> Unit,
) {
    fun preview(project: ProjectSnapshot) = if (regionId != null) project.previewTake(regionId, version.id)
        else dev.narratr.data.TakePreview(project, range.start, range.end)
    val proposal = remember(book, regionId, range, version.id) { preview(book) }
    val currentFade = (if (regionId != null) version.joins.firstOrNull { it.frame == 0L }
        else book.timeline.joins.firstOrNull { it.frame == range.start || it.frame == range.end })?.fadeFrames ?: DEFAULT_FADE_FRAMES
    val initial = (currentFade * 1000f / SAMPLE_RATE).roundToInt().coerceIn(0, 50)
    var milliseconds by rememberSaveable(version.id, currentFade) { mutableIntStateOf(initial) }
    val fadeFrames = if (milliseconds == initial) currentFade else milliseconds * SAMPLE_RATE / 1000L
    val listening = model.listening.collectAsStateWithLifecycle()
    val playingJoin by remember(book.id, regionId, version.id, listening) {
        derivedStateOf {
            (listening.value?.takeIf { it.projectId == book.id }?.takePreview as? TakePreview.Join)
                ?.takeIf { it.regionId == regionId && it.versionId == version.id }
        }
    }
    fun previewJoin(first: Boolean) {
        if (playingJoin?.first == first) {
            model.stopPlayback()
            return
        }
        val edited = if (regionId != null) book.changeTakeFade(regionId, version.id, fadeFrames)
            else book.changePassageFade(range.start, range.end, fadeFrames)
        val audition = preview(edited)
        val edge = if (first) audition.start else audition.end
        val lead = 3L * SAMPLE_RATE
        model.play(audition.book, (edge - lead).coerceAtLeast(0), (edge + lead).coerceAtMost(audition.book.durationFrames),
            cleaned = true, preview = true, takePreview = TakePreview.Join(regionId, version.id, first))
    }
    AlertDialog(onDismissRequest = onClose, title = { Text(label) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Crossfade", Modifier.weight(1f), color = Muted, style = MaterialTheme.typography.labelLarge)
                Text("$milliseconds ms", color = Paper, style = MaterialTheme.typography.headlineSmall.copy(
                    fontFeatureSettings = "tnum"))
            }
            Slider(value = milliseconds.toFloat(), valueRange = 0f..50f, onValueChange = {
                if (playingJoin != null) model.stopPlayback()
                milliseconds = it.roundToInt()
            }, modifier = Modifier.semantics { contentDescription = "Crossfade milliseconds" })
            val firstJoin = proposal.start > 0
            val lastJoin = proposal.end < proposal.book.durationFrames
            if (proposal.end > proposal.start && (firstJoin || lastJoin)) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(PanelRaised),
                    verticalAlignment = Alignment.CenterVertically) {
                    JoinPlaybackButton(firstJoin, playingJoin?.first == true, "first", onClick = { previewJoin(true) })
                    LaneWaveform(proposal.book, proposal.start, proposal.end, cache, Accent, Modifier.weight(1f).height(32.dp))
                    JoinPlaybackButton(lastJoin, playingJoin?.first == false, "last", onClick = { previewJoin(false) })
                }
            }
        }
    }, confirmButton = {
        TextButton(onClick = {
            onClose()
            if (milliseconds != initial) model.action {
                if (regionId != null) model.repository.setTakeFade(book.id, regionId, version.id, fadeFrames)
                else model.repository.setPassageFade(book.id, range.start, range.end, fadeFrames)
            }
        }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JoinPlaybackButton(available: Boolean, playing: Boolean, edge: String, onClick: () -> Unit) {
    if (!available) {
        Spacer(Modifier.width(12.dp))
        return
    }
    val label = if (playing) "Stop $edge join" else "Play $edge join"
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick) {
            Glyph(if (playing) R.drawable.overlay_finish else R.drawable.overlay_resume, label, tint = Accent,
                modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun LaneWaveform(
    book: ProjectSnapshot, start: Long, end: Long, cache: WaveformCache, ink: Color, modifier: Modifier,
) {
    val key = remember(book, start, end) { cache.key(book, start, end) }
    var peaks by remember(key) { mutableStateOf<FloatArray?>(null) }
    LaunchedEffect(key) {
        peaks = try { cache.load(book, key) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }
    Canvas(modifier.semantics { contentDescription = "Take waveform" }) {
        val levels = peaks
        val mid = size.height / 2f
        drawLine(ink.copy(alpha = .32f), Offset(0f, mid), Offset(size.width, mid), 1.dp.toPx())
        if (levels == null || size.width == 0f) return@Canvas
        val cols = ceil(size.width / 3.dp.toPx()).toInt()
        for (i in 0 until cols) {
            val first = i * levels.size / cols
            val last = ((i + 1) * levels.size / cols).coerceAtLeast(first + 1)
            var peak = 0f
            for (j in first until last) peak = maxOf(peak, levels[j])
            val height = (sqrt(peak) * mid).coerceAtLeast(.6.dp.toPx())
            val x = (i + .5f) * size.width / cols
            drawLine(ink, Offset(x, mid - height), Offset(x, mid + height), 1.7.dp.toPx(), StrokeCap.Round)
        }
    }
}

internal suspend fun matchedGain(model: StudioModel, book: ProjectSnapshot, range: Selection, take: SourceTake): Double =
    try { runInterruptible(Dispatchers.Default) { model.renderer.estimateRetakeGain(book, range.start, range.end, take) } }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { 0.0 }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SavedTakeShelf(
    takes: List<SourceTake>,
    selection: Selection?,
    enabled: Boolean,
    onAttach: (SourceTake, Selection) -> Unit,
    onDelete: (String) -> Unit,
) {
    if (takes.isEmpty()) return
    var deletingTake by rememberSaveable { mutableStateOf<String?>(null) }
    Text("Saved takes", Modifier.padding(vertical = 6.dp), color = TakeInk, style = MaterialTheme.typography.labelLarge)
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 160.dp)) {
        itemsIndexed(takes, key = { _, take -> take.id }) { index, take ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Take ${index + 1} · ${clock(take.frameCount, true)}", Modifier.weight(1f),
                    color = MeterMuted, style = MaterialTheme.typography.labelMedium)
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                    tooltip = { PlainTooltip { Text(if (selection == null) "Select audio to attach" else "Attach to selection") } },
                    state = rememberTooltipState(),
                ) {
                    TextButton(enabled = enabled && selection != null, onClick = {
                        selection?.let { onAttach(take, it) }
                    }) { Text("Attach", color = if (enabled && selection != null) TakeInk else MeterMuted) }
                }
                TakeActionIcon(R.drawable.ic_delete_project, "Delete saved take ${index + 1}", enabled) { deletingTake = take.id }
            }
        }
    }
    val index = takes.indexOfFirst { it.id == deletingTake }
    if (index >= 0) {
        DeleteTakeDialog("saved take ${index + 1}", active = false, onDismiss = { deletingTake = null }, onDelete = {
            deletingTake = null
            onDelete(takes[index].id)
        })
    }
}

@Composable
private fun DeleteTakeDialog(label: String, active: Boolean, block: TakeDeletionBlock? = null, onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss,
        icon = { Glyph(R.drawable.ic_delete_project, tint = RecordingRed) },
        title = { Text(if (block == null) "Delete $label?" else "Keep $label") },
        text = {
            when (block) {
                TakeDeletionBlock.LastTake -> Text("Keep at least one take for this passage. To remove the passage, select it and use Cut.")
                TakeDeletionBlock.ActiveOverlap -> Text("This take is active and overlaps another region. Use a different take before deleting it.")
                null -> if (active) Text("Another take will become active.")
            }
        },
        confirmButton = {
            if (block == null) TextButton(onClick = onDelete) { Text("Delete", color = RecordingRed) }
            else TextButton(onClick = onDismiss) { Text("OK") }
        },
        dismissButton = { if (block == null) TextButton(onClick = onDismiss) { Text("Cancel") } })
}

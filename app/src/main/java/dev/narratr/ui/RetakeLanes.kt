package dev.narratr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.MoreVert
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TakeLanes(
    book: ProjectSnapshot,
    regions: List<TakeRegion>,
    window: WaveWindow,
    playhead: Long,
    expandedId: String?,
    newestVersion: String?,
    cache: WaveformCache,
    model: StudioModel,
    enabled: Boolean,
    onToggle: (String) -> Unit,
    onNavigate: (TakeRegion) -> Unit,
    onRecord: (Selection) -> Unit,
    onUse: (Long) -> Unit,
) {
    if (regions.isEmpty()) return
    val visible = remember(regions, window) { regions.filter { it.end > window.start && it.start < window.end } }
    val current = visible.find { it.id == expandedId } ?: visible.lastOrNull { playhead in it.start until it.end }
        ?: visible.firstOrNull()
    var browse by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (current != null) {
            val expanded = current.id == expandedId
            val action = if (expanded) "Collapse" else "Expand"
            Row(Modifier.weight(1f).clickable(role = Role.Button) { onToggle(current.id) }
                .semantics { contentDescription = "$action takes at ${clock(current.start, true)}" }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp).rotate(if (expanded) 0f else -90f), tint = TakeInk)
                Text("${current.versions.size} takes", color = TakeInk, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.weight(1f))
                Text("${clock(current.start, true)}–${clock(current.end, true)}", color = MeterMuted,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (current == null || regions.size > 1) {
            TextButton(onClick = { browse = true }, modifier = Modifier.semantics { contentDescription = "Browse take passages" }) {
                Text(if (regions.size == 1) "1 passage" else "${regions.size} passages", color = TakeInk)
            }
        }
    }
    if (current != null && expandedId == current.id) {
        key(current.id) { RegionVersions(book, current, newestVersion, cache, model, enabled, onRecord, onUse) }
    }
    if (browse) ModalBottomSheet(onDismissRequest = { browse = false }, containerColor = Panel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text("Take passages", Modifier.padding(horizontal = 20.dp, vertical = 6.dp), style = MaterialTheme.typography.headlineSmall)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp).padding(horizontal = 12.dp),
            state = rememberLazyListState(initialFirstVisibleItemIndex = regions.indexOf(current).coerceAtLeast(0))) {
            items(regions, key = { it.id }) { candidate ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { browse = false; onNavigate(candidate) }
                    .heightIn(min = 52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${clock(candidate.start, true)}–${clock(candidate.end, true)}", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    Text("${candidate.versions.size} takes", color = Accent, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun RegionVersions(
    book: ProjectSnapshot,
    region: TakeRegion,
    newestVersion: String?,
    cache: WaveformCache,
    model: StudioModel,
    enabled: Boolean,
    onRecord: (Selection) -> Unit,
    onUse: (Long) -> Unit,
) {
    val listening by model.listening.collectAsStateWithLifecycle()
    var audition by remember { mutableStateOf<String?>(null) }
    var selecting by remember { mutableStateOf(false) }
    DisposableEffect(region.id) {
        onDispose { if (audition != null && model.listening.value?.preview == true) model.stopPlayback() }
    }
    val initial = region.versions.indexOfFirst { it.id == newestVersion }.takeIf { it >= 0 }
        ?: region.versions.indexOfFirst { it.id == region.activeId }.coerceAtLeast(0)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = initial)
    LaunchedEffect(newestVersion) {
        val index = region.versions.indexOfFirst { it.id == newestVersion }
        if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 250.dp).clip(RoundedCornerShape(10.dp))
        .background(Color.White.copy(alpha = .035f)), state = list) {
        itemsIndexed(region.versions, key = { _, version -> version.id }) { index, version ->
            val original = version.id == ORIGINAL_TAKE_VERSION
            val label = if (original) "Original" else "Take ${index + 1}"
            val active = region.activeId == version.id
            val partial = !original && book.takes.firstOrNull { it.id == version.id }?.interrupted == true
            val playing = audition == version.id && listening?.preview == true
            val proposal = remember(book, region.id, version.id) { book.previewTake(region.id, version.id) }
            val ready = enabled && !selecting && (original || version.levelMatched)
            LaunchedEffect(version.id, version.levelMatched) {
                if (!original && !version.levelMatched) {
                    val take = book.takes.firstOrNull { it.id == version.id } ?: return@LaunchedEffect
                    val base = book.previewTake(region.id, ORIGINAL_TAKE_VERSION)
                    val gain = matchedGain(model, base.book, Selection(base.start, base.end), take)
                    val current = model.repository.getProject(book.id)?.takeRegions()?.find { it.id == region.id }
                    if (current?.versions?.any { it.id == version.id && !it.levelMatched } == true) {
                        runCatching { model.repository.keepRetake(book.id, current.start, current.end, version.id, gain) }
                            .onFailure { if (it is CancellationException) throw it else model.report(it.message) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(end = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(enabled = ready, role = Role.Button) {
                    if (playing) { model.stopPlayback(); audition = null }
                    else {
                        audition = version.id
                        model.play(proposal.book, proposal.start, proposal.end, cleaned = true, preview = true)
                    }
                }.semantics { contentDescription = if (playing) "Stop preview $label" else "Preview $label" }
                    .heightIn(min = 55.dp).padding(horizontal = 9.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Glyph(if (playing) R.drawable.overlay_pause else R.drawable.overlay_resume, tint = TakeInk,
                        modifier = Modifier.size(13.dp))
                    Column {
                        Text(label, color = if (active) TakeInk else Color.White, style = MaterialTheme.typography.labelLarge)
                        Text(if (partial) "Interrupted" else clock(proposal.end - proposal.start, true),
                            color = if (partial) MeterLive else MeterMuted, style = MaterialTheme.typography.labelSmall)
                    }
                    LaneWaveform(proposal.book, proposal.start, proposal.end, cache,
                        if (active || playing) TakeInk else MeterMuted, Modifier.weight(1f).height(28.dp))
                }
                if (active) {
                    Row(Modifier.widthIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally)) {
                        Glyph(R.drawable.overlay_check, tint = TakeInk, modifier = Modifier.size(12.dp))
                        Text("Active", color = TakeInk, style = MaterialTheme.typography.labelSmall)
                    }
                } else TextButton(enabled = ready, modifier = Modifier.widthIn(min = 58.dp).semantics { contentDescription = "Use $label" },
                    onClick = {
                        model.stopPlayback()
                        selecting = true
                        model.action {
                            try {
                                val updated = model.repository.selectTake(book.id, region.id, version.id)
                                updated.takeRegions().firstOrNull { it.id == region.id }?.let { onUse(it.start) }
                            } finally { selecting = false }
                        }
                    }) { Text("Use", color = if (ready) TakeInk else MeterMuted) }
            }
            if (index < region.versions.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 9.dp),
                color = Color.White.copy(alpha = .09f))
        }
    }
    var options by remember { mutableStateOf(false) }
    var editingVersion by rememberSaveable { mutableStateOf<String?>(null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = enabled && !selecting, onClick = { onRecord(Selection(region.start, region.end)) }) {
            Box(Modifier.size(8.dp).background(MeterLive, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text("Record another", color = MeterLive)
        }
        Spacer(Modifier.weight(1f))
        Box {
            IconButton(enabled = enabled, onClick = { options = true }) {
                Icon(Icons.Default.MoreVert, "Take options", tint = MeterMuted)
            }
            DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                if (region.start > 0) DropdownMenuItem(text = { Text("Play lead-in") }, onClick = {
                    options = false
                    model.play(book, (region.start - 3L * SAMPLE_RATE).coerceAtLeast(0), region.start, true, true)
                    audition = region.activeId
                })
                DropdownMenuItem(text = { Text("Join settings") }, onClick = {
                    options = false
                    model.stopPlayback()
                    editingVersion = region.activeId.takeUnless { it == ORIGINAL_TAKE_VERSION } ?: region.versions.last().id
                })
            }
        }
    }
    editingVersion?.let { versionId ->
        TakeJoinSettings(book, region, versionId, model, onChoose = { editingVersion = it },
            onClose = { model.stopPlayback(); editingVersion = null })
    }
}

@Composable
private fun TakeJoinSettings(
    book: ProjectSnapshot, region: TakeRegion, versionId: String, model: StudioModel,
    onChoose: (String) -> Unit, onClose: () -> Unit,
) {
    val index = region.versions.indexOfFirst { it.id == versionId }
    val version = region.versions.getOrNull(index) ?: return
    val proposal = remember(book, region.id, versionId) { book.previewTake(region.id, versionId) }
    val currentFade = version.joins.firstOrNull { it.frame == 0L }?.fadeFrames ?: DEFAULT_FADE_FRAMES
    var milliseconds by remember(versionId, currentFade) { mutableFloatStateOf(currentFade * 1000f / SAMPLE_RATE) }
    var choosing by remember { mutableStateOf(false) }
    val listening by model.listening.collectAsStateWithLifecycle()
    val lead = 3L * SAMPLE_RATE
    fun previewJoin(at: Long) {
        model.play(proposal.book, (at - lead).coerceAtLeast(0), (at + lead).coerceAtMost(proposal.book.durationFrames), true, true)
    }
    AlertDialog(onDismissRequest = onClose, title = { Text("Join settings") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (region.versions.size == 2) Text("Take ${index + 1}", color = Muted)
            else Box {
                TextButton(onClick = { choosing = true }) {
                    Text("Take ${index + 1}")
                    Icon(Icons.Default.ArrowDropDown, null, Modifier.size(17.dp))
                }
                if (choosing) Surface(shape = RoundedCornerShape(8.dp), tonalElevation = 2.dp,
                    modifier = Modifier.padding(top = 44.dp)) {
                    LazyColumn(Modifier.heightIn(max = 160.dp)) {
                        itemsIndexed(region.versions.drop(1), key = { _, it -> it.id }) { i, candidate ->
                            DropdownMenuItem(text = { Text("Take ${i + 2}") },
                                onClick = { choosing = false; model.stopPlayback(); onChoose(candidate.id) })
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Crossfade", Modifier.weight(1f))
                Text("${milliseconds.roundToInt()} ms", color = Accent)
            }
            Slider(value = milliseconds.coerceIn(0f, 50f), valueRange = 0f..50f, onValueChange = { milliseconds = it },
                modifier = Modifier.semantics { contentDescription = "Crossfade milliseconds" },
                onValueChangeFinished = {
                    model.stopPlayback()
                    val frames = milliseconds.roundToInt() * SAMPLE_RATE / 1000L
                    model.action { model.repository.setTakeFade(book.id, region.id, versionId, frames) }
                })
            if (listening?.preview == true) TextButton(onClick = model::stopPlayback) { Text("Stop preview") }
            else Row {
                if (proposal.start > 0) TextButton(onClick = { previewJoin(proposal.start) }) { Text("First join") }
                if (proposal.end < proposal.book.durationFrames) TextButton(onClick = { previewJoin(proposal.end) }) { Text("Last join") }
            }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text("Done") } })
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

private suspend fun matchedGain(model: StudioModel, book: ProjectSnapshot, range: Selection, take: SourceTake): Double =
    try { runInterruptible(Dispatchers.Default) { model.renderer.estimateRetakeGain(book, range.start, range.end, take) } }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { 0.0 }

@Composable
internal fun SavedTakeShelf(book: ProjectSnapshot, selection: Selection?,
                           model: StudioModel, enabled: Boolean, onSelectPassage: () -> Unit, onAttach: (String) -> Unit) {
    val context = LocalContext.current
    val drafts = remember(book.takes, book.takeGroups, book.timeline.spans, book.undo, book.redo) {
        val placed = book.revisions.flatMap { it.spans.asSequence() }.map { it.takeId }.toMutableSet()
        book.takeGroups.forEach { group -> group.versions.forEach { placed += it.id } }
        book.takes.filter { it.kind == TakeKind.RETAKE && it.finished && it.frameCount > 0 && it.id !in placed }
            .map { it to savedRetakeRange(context, book, it.id) }
    }
    LaunchedEffect(drafts) {
        for ((take, range) in drafts) if (range != null) {
            val gain = matchedGain(model, book, range, take)
            runCatching { model.repository.keepRetake(book.id, range.start, range.end, take.id, gain) }
                .onFailure { if (it is CancellationException) throw it else model.report(it.message) }
        }
    }
    val unassigned = drafts.filter { it.second == null }
    if (unassigned.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) {
        Icon(Icons.Default.ArrowDropDown, null, Modifier.size(16.dp), tint = TakeInk)
        Text("Saved takes", color = TakeInk)
    }
    if (open) {
        if (selection == null) TextButton(enabled = enabled, onClick = onSelectPassage) {
            Text("Select a passage", color = MeterInk)
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 160.dp)) {
            itemsIndexed(unassigned, key = { _, pair -> pair.first.id }) { index, (take, _) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Take ${index + 1} · ${clock(take.frameCount, true)}", Modifier.weight(1f),
                        color = MeterMuted, style = MaterialTheme.typography.labelMedium)
                    TextButton(enabled = enabled && selection != null, onClick = {
                        val range = selection ?: return@TextButton
                        model.action {
                            val gain = matchedGain(model, book, range, take)
                            model.repository.keepRetake(book.id, range.start, range.end, take.id, gain)
                            onAttach(take.id)
                        }
                    }) { Text("Attach take", color = TakeInk) }
                }
            }
        }
    }
}

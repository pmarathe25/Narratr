package dev.narratr.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.R
import dev.narratr.data.EffectScope
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.Section
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineLayout
import dev.narratr.data.intervals
import dev.narratr.data.effectRack
import dev.narratr.data.passage
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import java.util.UUID

private enum class Tool { GoTo, Range, Retake, Section, BrowseSections, TargetSection, Overlay }

private enum class EditorPage { Studio, Export, Settings }

private val SelectionSaver = Saver<Selection?, LongArray>(
    save = { selection -> selection?.let { longArrayOf(it.start, it.end) } },
    restore = { Selection(it[0], it[1]) },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Editor(
    book: ProjectSnapshot,
    capture: CaptureState,
    model: StudioModel,
    onBack: () -> Unit,
    onDrive: () -> Unit,
    onExport: (ProjectSnapshot, Boolean) -> Unit,
) {
    val id = book.id
    LifecycleResumeEffect(id) {
        RecordingService.visibleEditor.value = id
        onPauseOrDispose { RecordingService.visibleEditor.compareAndSet(id, null) }
    }
    val live = capture.takeIf { it.projectId == id && it.isActive }
    val separateTake = live != null && live.mode != CaptureMode.Append
    val emptyTimeline = remember(id, book.title) { ProjectSnapshot(id, book.title) }
    val displayBook = if (separateTake) emptyTimeline else book
    val timeline = displayBook.timeline
    val layout = remember(timeline.spans) { TimelineLayout(timeline.spans) }
    val total = maxOf(layout.duration, live?.positionFrames ?: 0)
    val sections = remember(timeline.sections, live?.sections) {
        (timeline.sections + live?.sections.orEmpty()).distinctBy { it.id }
    }
    val active by model.listening.collectAsStateWithLifecycle()
    val exporting by model.exporting.collectAsStateWithLifecycle()
    val playing = active?.takeIf { it.projectId == id && !it.preview }
    var reviewTakeId by rememberSaveable { mutableStateOf<String?>(null) }
    var tool by rememberSaveable { mutableStateOf<Tool?>(null) }
    var sectionToEdit by remember { mutableStateOf<Section?>(null) }
    val bookDuration = remember(book.timeline.spans) { book.durationFrames }
    var selection by rememberSaveable(id, stateSaver = SelectionSaver) { mutableStateOf(null) }
    var savedPassageIndex by rememberSaveable(id) { mutableStateOf<Int?>(null) }
    var zoom by rememberSaveable { mutableLongStateOf(DEFAULT_WINDOW) }
    var cursor by rememberSaveable(id, live?.takeId, timeline.spans) { mutableStateOf<Long?>(null) }
    var following by rememberSaveable(id, live?.takeId) { mutableStateOf(true) }
    var followPlayback by rememberSaveable { mutableStateOf(true) }
    var editingEffect by remember { mutableStateOf(false) }
    val inspecting = live != null && !following
    val position = (if (live != null && following) total else playing?.frame ?: cursor ?: timeline.listeningFrame)
        .coerceIn(0L, total)
    val width = if (live != null || total == 0L) zoom else minOf(zoom, total)
    var left by rememberSaveable { mutableLongStateOf((position - width / 2).coerceAtLeast(0)) }
    val start = if (live != null && following) (total - width * 4 / 5).coerceAtLeast(0)
        else left.coerceIn(0L, if (live == null) (total - width).coerceAtLeast(0) else total)
    val window = WaveWindow(start, width)
    val cache = remember { WaveformCache(model.renderer) }
    val projectExport = exporting?.takeIf { it.projectId == id }
    val canEdit = !capture.isActive && projectExport == null && !editingEffect
    val (startRecording, captureRequest) = rememberCaptureLauncher(id, model)
    val openPdf = rememberOpenPdf(model)
    var page by rememberSaveable { mutableStateOf(if (projectExport != null) EditorPage.Export else EditorPage.Studio) }
    val editingScroll = rememberLazyListState()
    val recoveredTake = remember(book.takes) {
        book.takes.lastOrNull { it.kind == TakeKind.RECORDING && it.finished }?.takeIf { it.interrupted }?.id
    }
    val savedTake = capture.takeId.takeIf {
        capture.projectId == id && capture.mode == CaptureMode.Append &&
            capture.phase == CapturePhase.Finished && capture.capturedFrames > 0
    } ?: recoveredTake.takeIf { !capture.isActive }
    val reviewFrame = remember(book.timeline.spans, savedTake) {
        savedTake?.let { takeId ->
            var frame = 0L
            for (span in book.timeline.spans) {
                if (span.takeId == takeId) return@remember frame
                frame += span.frameCount
            }
            null
        }
    }
    val availableSections = remember(book.timeline.sections, bookDuration) {
        book.timeline.sections.filterIndexed { i, section ->
            section.frame < (book.timeline.sections.getOrNull(i + 1)?.frame ?: bookDuration)
        }
    }
    var targetId by rememberSaveable { mutableStateOf<String?>(null) }
    var wholeBook by rememberSaveable { mutableStateOf(true) }
    val target = if (wholeBook) null else availableSections.find { it.id == targetId } ?: availableSections.firstOrNull()
    val targetEnd = target?.let { availableSections.getOrNull(availableSections.indexOf(it) + 1)?.frame } ?: bookDuration
    val targetRange = Selection(target?.frame ?: 0, targetEnd)
    val selectedRange = selection?.takeIf { it.end <= bookDuration }
    val effectsRange = selectedRange ?: targetRange
    val askForSample by model.promptForRoomTone.collectAsStateWithLifecycle()
    var preparing by rememberSaveable(stateSaver = CaptureRequestSaver) { mutableStateOf(null) }
    var sampleId by rememberSaveable { mutableStateOf<String?>(null) }
    var useOverlay by rememberSaveable { mutableStateOf(false) }
    var overlayTake by rememberSaveable { mutableStateOf<String?>(null) }
    val activity = LocalActivity.current
    val context = LocalContext.current

    fun launchTake(mode: CaptureMode, sample: String?) {
        val takeId = UUID.randomUUID().toString()
        if (mode == CaptureMode.Retake) selection?.let { rememberRetakeRange(context, id, takeId, book, it) }
        if (mode == CaptureMode.Append && useOverlay) overlayTake = takeId
        useOverlay = false
        preparing = null
        sampleId = null
        startRecording(mode, sample, takeId)
    }
    fun requestTake(mode: CaptureMode) {
        if (askForSample) {
            model.stopPlayback()
            sampleId = null
            preparing = mode
        } else launchTake(mode, null)
    }
    fun record(overlay: Boolean) {
        selection = null
        page = EditorPage.Studio
        useOverlay = overlay
        requestTake(CaptureMode.Append)
    }
    fun discardSample() {
        val draft = book.takes.firstOrNull { it.id == sampleId && it.finished }
        if (draft != null) model.action { RecordingService.discardDraft(context, id, draft.id) }
        sampleId = null
    }
    LaunchedEffect(live?.phase, live?.takeId, overlayTake) {
        if (overlayTake != null && live?.takeId == overlayTake && live?.phase == CapturePhase.Recording) {
            overlayTake = null
            activity?.moveTaskToBack(true)
        }
    }
    fun scrub(frame: Long) {
        if (playing != null) model.stopPlayback(savePosition = false)
        if (live != null && following) {
            left = start
            following = false
        }
        cursor = frame.coerceIn(0L, total)
    }
    fun seek(frame: Long, reveal: Boolean = false) {
        scrub(frame)
        if (reveal && frame !in start..window.end) left = (frame - width / 2).coerceAtLeast(0)
        if (live == null) model.remember(id, frame.coerceIn(0L, total))
    }
    fun goToMarker(frame: Long) {
        selection = null
        seek(frame, true)
        editingScroll.requestScrollToItem(0)
    }
    LaunchedEffect(playing != null) {
        if (playing != null) cursor = null
    }
    val frameOutsideWindow = playing?.frame?.takeIf { followPlayback && it !in start..window.end }
    LaunchedEffect(frameOutsideWindow) {
        frameOutsideWindow?.let { left = (it - width / 8).coerceAtLeast(0) }
    }
    fun remapSelection(result: ProjectSnapshot) {
        if (result.timeline.spans == timeline.spans) return
        val next = TimelineLayout(result.timeline.spans)
        selection = selectedRange?.let {
            val first = next.mapFrame(layout, it.start)
            val last = next.mapFrame(layout, it.end)
            if (last > first) Selection(first, last) else null
        }
        left = next.mapFrame(layout, start)
    }

    fun updateEffect(edit: suspend () -> ProjectSnapshot) {
        if (!canEdit) return
        editingEffect = true
        model.stopPlayback()
        model.action {
            try {
                remapSelection(edit())
            } finally {
                editingEffect = false
            }
        }
    }

    val currentSection = sections.lastOrNull { it.frame <= position }
    var passageMenu by remember { mutableStateOf(false) }
    val savedPassages = remember(timeline.effects, timeline.spans, layout) {
        timeline.effectRack().map { it.scope }.filter { it.passage.isNotEmpty() }.distinct().mapNotNull { scope ->
            val parts = layout.intervals(scope, timeline.sections)
            if (parts.isEmpty()) null else scope to Selection(parts.first().start, parts.last().end)
        }.distinct()
    }
    val effectScope = remember(selectedRange, layout, target, savedPassageIndex, savedPassages) {
        if (selectedRange == null) EffectScope(target?.id) else {
            savedPassageIndex?.let(savedPassages::getOrNull)?.takeIf { it.second == selectedRange }?.first
                ?: runCatching { layout.passage(selectedRange.start, selectedRange.end) }.getOrNull()
        }
    }
    val scopeLabel = selectedRange?.let { "${clock(it.start, true)}–${clock(it.end, true)}" } ?: target?.title ?: "Whole book"
    if (page == EditorPage.Settings) {
        RecordingSettings(model, onDrive) { page = EditorPage.Studio }
        return
    }
    BackHandler(enabled = page == EditorPage.Export) { page = EditorPage.Studio }
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (page == EditorPage.Export) page = EditorPage.Studio else onBack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, if (page == EditorPage.Export) "Studio" else "Audiobooks")
            }
            Text(if (page == EditorPage.Export) "Export" else book.title,
                Modifier.weight(1f).padding(vertical = 6.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = Paper, style = MaterialTheme.typography.titleLarge)
            if (page == EditorPage.Studio) {
                TextButton(onClick = { model.stopPlayback(); page = EditorPage.Export }) {
                    Glyph(R.drawable.ic_export, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Export")
                }
                IconButton(onClick = { model.stopPlayback(); page = EditorPage.Settings }) { Glyph(R.drawable.ic_settings, "Settings") }
            }
        }
        HorizontalDivider(color = FineLine)
        if (capture.isActive && live == null) capture.projectId?.let { activeBook ->
            TextButton(onClick = { model.open(activeBook) }) { Text("Return to recording in another audiobook") }
        }
        if (page == EditorPage.Export) {
            ExportPage(Modifier.weight(1f), book, enabled = canEdit, recording = capture.isActive,
                sectionCount = availableSections.size, model = model, onRecord = { record(false) },
                onExport = { sectionsOnly -> onExport(book, sectionsOnly) })
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = editingScroll,
            contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 18.dp)) {
            item {
                Surface(shape = RoundedCornerShape(18.dp), color = MeterFace, contentColor = MeterInk) {
                    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 12.dp)) {
                        val status = when {
                            live?.phase == CapturePhase.Starting -> "Starting"
                            inspecting -> "Inspecting audio"
                            live?.phase == CapturePhase.Paused -> "Paused"
                            live?.phase == CapturePhase.Saving -> "Saving"
                            live?.mode is CaptureMode.RoomTone -> "Room tone"
                            live?.mode == CaptureMode.Retake -> "Replacement"
                            live != null -> "Recording"
                            playing?.preparing == true -> "Preparing playback"
                            playing != null -> "Playing"
                            total == 0L -> "Ready to record"
                            else -> null
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (!separateTake && (sections.isNotEmpty() || total > 0)) {
                                Row(Modifier.weight(1f).clickable(
                                    role = Role.Button, onClickLabel = "Browse sections",
                                    onClick = { tool = Tool.BrowseSections },
                                ).semantics { contentDescription = "Sections" }.heightIn(min = 48.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Glyph(R.drawable.ic_section, tint = MeterMuted, modifier = Modifier.size(16.dp))
                                    Text(currentSection?.title ?: "Sections", Modifier.weight(1f, fill = false),
                                        color = MeterMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelLarge)
                                    Icon(Icons.Default.ArrowDropDown, null, Modifier.size(16.dp), tint = MeterMuted)
                                }
                            } else Spacer(Modifier.weight(1f))
                            if (live == null) {
                                val colors = IconButtonDefaults.iconButtonColors(contentColor = MeterInk,
                                    disabledContentColor = MeterMuted.copy(alpha = .42f))
                                IconButton(enabled = canEdit && book.undo.isNotEmpty(), colors = colors, onClick = {
                                    selection = null
                                    model.stopPlayback()
                                    model.action { model.repository.undo(id) }
                                }) { Icon(painterResource(R.drawable.ic_undo), "Undo", Modifier.size(19.dp)) }
                                IconButton(enabled = canEdit && book.redo.isNotEmpty(), colors = colors, onClick = {
                                    selection = null
                                    model.stopPlayback()
                                    model.action { model.repository.redo(id) }
                                }) { Icon(painterResource(R.drawable.ic_redo), "Redo", Modifier.size(19.dp)) }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(clock(position, true).dropLast(2), Modifier.clickable(enabled = total > 0, onClickLabel = "Go to time") { tool = Tool.GoTo }
                                .semantics { contentDescription = "Go to time" }.padding(vertical = 4.dp),
                                color = MeterInk, style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum", fontSize = 38.sp))
                            Spacer(Modifier.weight(1f))
                            Column(horizontalAlignment = Alignment.End) {
                                if (status != null) Text(status, color = if (live != null) MeterLive else MeterMuted,
                                    style = MaterialTheme.typography.labelMedium)
                                Text("/  ${clock(total)}", color = MeterMuted, fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        Waveform(displayBook, cache, window, total, position, live, sections, live != null && following,
                            selection = selectedRange.takeUnless { separateTake },
                            onSeek = { selection = selectedRange?.takeIf { range -> it in range.start until range.end }; seek(it, true) },
                            onWindow = { next ->
                                if (live != null && following) cursor = position
                                following = false
                                followPlayback = false
                                zoom = next.length
                                left = next.start
                            }, onSelect = if (!canEdit) null else { range ->
                                model.stopPlayback(savePosition = false)
                                cursor = range.start
                                savedPassageIndex = null
                                selection = range
                            })
                        if (live == null && selectedRange != null) FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(2.dp), itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = { tool = Tool.Range }) { Text(scopeLabel, color = MeterInk) }
                            TextButton(enabled = canEdit, onClick = { reviewTakeId = null; tool = Tool.Retake }) {
                                Text("Replace", color = MeterMuted)
                            }
                            TextButton(enabled = canEdit, onClick = {
                                selection = null
                                model.stopPlayback()
                                model.action { model.repository.removeRange(id, selectedRange.start, selectedRange.end) }
                            }) { Text("Cut", color = MeterMuted) }
                        }
                        if (inspecting) TextButton(onClick = { following = true; cursor = null }) { Text("Back to live", color = MeterInk) }
                    }
                }
                RecordingNotice(book, capture)
                if (live == null && reviewFrame != null) TextButton(onClick = { seek(reviewFrame, true); selection = null }) {
                    Text(if (savedTake == recoveredTake) "Review recovered take" else "Review take")
                }
                if (projectExport == null) SavedRetakeButton(book, capture) { range, takeId ->
                    model.stopPlayback(); selection = range; reviewTakeId = takeId; tool = Tool.Retake
                }
                if (live?.mode == CaptureMode.Append) TextButton(onClick = openPdf) { Text("Open PDF") }
            }
            if (live == null) item {
                EffectRack(book, effectScope, effectsRange, scopeLabel, canEdit, model,
                    onChange = { effect, remove -> updateEffect { model.repository.changeEffect(id, effect, remove) } },
                ) {
                    Box {
                        ScopeBar(if (selectedRange != null) 2 else if (target != null) 1 else 0,
                            canEdit, bookDuration > 0, availableSections.isNotEmpty(),
                            onBook = { selection = null; wholeBook = true },
                            onSection = { tool = Tool.TargetSection },
                            onSelection = { if (savedPassages.isEmpty()) tool = Tool.Range else passageMenu = true })
                        DropdownMenu(passageMenu, { passageMenu = false }) {
                            DropdownMenuItem(text = { Text("Set range") }, onClick = { passageMenu = false; tool = Tool.Range })
                            savedPassages.forEachIndexed { index, (_, range) ->
                                DropdownMenuItem(text = { Text("${clock(range.start, true)}–${clock(range.end, true)}") }, onClick = {
                                    passageMenu = false
                                    seek(range.start, true)
                                    savedPassageIndex = index
                                    selection = range
                                })
                            }
                        }
                    }
                }
            }
        }
        projectExport?.let { status ->
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp))
                Text(status.label, Modifier.weight(1f).padding(start = 10.dp))
                TextButton(onClick = model::cancelExport, enabled = !status.canceling) { Text("Cancel") }
            }
            status.fraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        }
        if (page == EditorPage.Studio || live != null) {
            HorizontalDivider(color = FineLine)
            RecorderTransport(live, inspecting, hasAudio = total > 0, playing = playing != null,
                canRecord = canEdit, canPlay = !capture.isActive && !editingEffect,
                playLabel = when {
                    selectedRange != null -> "Play selection"
                    target != null -> "Play section"
                    else -> "Play"
                },
                onPlay = {
                    if (playing != null) { cursor = playing.frame; model.stopPlayback() }
                    else {
                        val range = selectedRange ?: targetRange
                        val from = position.takeIf { it in range.start until range.end } ?: range.start
                        followPlayback = true
                        model.play(book, from, range.end, true, false)
                    }
                }, onRecord = { record(false) }, onOverlay = { tool = Tool.Overlay })
        }
    }

    fun closeTool() {
        if (model.listening.value?.preview == true) model.stopPlayback()
        tool = null
    }

    when (tool) {
        Tool.GoTo -> TimeDialog("Go to time", position, total, ::closeTool) {
            seek(it, true)
            closeTool()
        }
        Tool.Range -> RangeDialog(selection, position, total, ::closeTool) {
            seek(it.start, true)
            savedPassageIndex = null
            selection = it
            closeTool()
        }
        Tool.Retake -> selection?.let { selected ->
            RetakeDialog(book, selected, capture, captureRequest == CaptureMode.Retake || preparing == CaptureMode.Retake, model, ::requestTake, ::closeTool, initialDraftId = reviewTakeId) {
                selection = null
                closeTool()
            }
        }
        Tool.BrowseSections, Tool.TargetSection -> {
            val choosingTarget = tool == Tool.TargetSection
            val markers = if (choosingTarget) availableSections else sections
            SectionsSheet(
                markers = markers, selectedId = if (choosingTarget) target?.id else currentSection?.id,
                canEdit = canEdit, canAdd = canEdit && total > 0, onDismiss = ::closeTool,
                onSelect = { section ->
                    if (choosingTarget || !wholeBook) {
                        targetId = section.id
                        wholeBook = availableSections.none { it.id == section.id }
                    }
                    goToMarker(section.frame)
                    closeTool()
                },
                onAdd = { tool = Tool.Section },
                onRename = { section -> tool = null; sectionToEdit = section },
            )
        }
        Tool.Overlay -> OverlayDialog(live?.mode == CaptureMode.Append, { record(true) }, ::closeTool, model::report)
        Tool.Section -> SectionEntryDialog(position, total, ::closeTool) { title, frame ->
            model.action { model.repository.addSection(id, title, frame) }
            closeTool()
        }
        null -> Unit
    }

    sectionToEdit?.let { section ->
        TextEntryDialog(
            title = "Edit section",
            label = "Section title",
            confirmLabel = "Save",
            initial = section.title,
            onDismiss = { sectionToEdit = null },
            extra = if (section.id == timeline.sections.firstOrNull()?.id) null else {
                {
                    TextButton(onClick = {
                        sectionToEdit = null
                        model.action { model.repository.removeSection(id, section.id) }
                    }) { Text("Remove section") }
                }
            },
        ) { title ->
            sectionToEdit = null
            model.action { model.repository.renameSection(id, section.id, title) }
        }
    }

    preparing?.let { mode ->
        val sample = book.takes.find { it.id == sampleId }
        val ready = sample?.finished == true && !sample.interrupted && sample.frameCount >= RecordingService.BACKGROUND_SAMPLE_FRAMES
        val sampling = live?.takeIf { it.takeId == sampleId && it.mode == CaptureMode.RoomTone() }
        val waitingForSample = sampleId != null && capture.takeId == sampleId &&
            capture.phase == CapturePhase.Finished && capture.capturedFrames == RecordingService.BACKGROUND_SAMPLE_FRAMES && !ready
        val busy = captureRequest != null || capture.isActive || waitingForSample
        BackgroundSampleDialog(mode, sampling, ready, busy,
            error = if (sampleId != null && !ready && !busy) {
                when {
                    capture.projectId == id && capture.mode is CaptureMode.RoomTone && capture.takeId == sampleId && capture.message != null -> capture.message
                    capture.projectId == id && capture.mode is CaptureMode.RoomTone && capture.phase == CapturePhase.Finished && capture.takeId == null ->
                        "Background sample discarded. Try again or skip it for this take."
                    else -> "Sample unavailable. Try again or skip it for this take."
                }
            } else null,
            onSample = {
                discardSample()
                val next = UUID.randomUUID().toString()
                sampleId = next
                startRecording(CaptureMode.RoomTone(), null, next)
            },
            onStart = {
                val tone = sampleId.takeIf { ready }
                if (tone == null) discardSample()
                launchTake(mode, tone)
            },
            onDismiss = {
                discardSample()
                preparing = null
                useOverlay = false
            })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SectionsSheet(
    markers: List<Section>,
    selectedId: String?,
    canEdit: Boolean,
    canAdd: Boolean,
    onDismiss: () -> Unit,
    onSelect: (Section) -> Unit,
    onAdd: () -> Unit,
    onRename: (Section) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Panel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Sections", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, color = Paper)
                if (canAdd) TextButton(onClick = onAdd) {
                    Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                    Text("Add section")
                }
            }
            if (markers.isEmpty()) Text("No sections yet", Modifier.padding(vertical = 16.dp), color = Muted)
            else LazyColumn(state = rememberLazyListState(
                initialFirstVisibleItemIndex = markers.indexOfFirst { it.id == selectedId }.coerceAtLeast(0))) {
                items(markers, key = { it.id }) { section ->
                    SectionRow(section.title, section.frame, section.id == selectedId, { onSelect(section) },
                        "Edit ${section.title}", onAction = if (canEdit) ({ onRename(section) }) else null)
                }
            }
        }
    }
}

@Composable
private fun SectionRow(title: String, frame: Long, current: Boolean, onSeek: () -> Unit, action: String, onAction: (() -> Unit)?) {
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(if (current) PanelRaised else Panel),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).semantics { selected = current }
            .clickable(onClickLabel = "Go to ${clock(frame)}", onClick = onSeek)
            .heightIn(min = 54.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(18.dp).background(
                if (current) Accent else FineLine, CircleShape))
            Text(title, Modifier.weight(1f), color = if (current) Accent else Paper, maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(clock(frame), color = Muted, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
        }
        if (onAction != null) IconButton(onClick = onAction) {
            Icon(Icons.Default.Edit, action, tint = Muted, modifier = Modifier.size(17.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecorderTransport(
    live: CaptureState?,
    inspecting: Boolean,
    hasAudio: Boolean,
    playing: Boolean,
    canRecord: Boolean,
    canPlay: Boolean,
    playLabel: String,
    onPlay: () -> Unit,
    onRecord: () -> Unit,
    onOverlay: () -> Unit,
) {
    val context = LocalContext.current
    val recordable = live?.phase == CapturePhase.Recording || live?.phase == CapturePhase.Paused
    FlowRow(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (live?.mode == CaptureMode.Append) {
            IconButton(onClick = onOverlay) {
                Icon(painterResource(R.drawable.ic_floating_controls),
                    "Show overlay", Modifier.size(22.dp))
            }
        }
        if (live != null) {
            if (live.mode == CaptureMode.Append) Button(
                onClick = { RecordingService.command(context, CaptureCommand.NewSection) },
                enabled = recordable, modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) {
                Icon(painterResource(R.drawable.overlay_section), null, Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (inspecting) "Mark live" else "Section")
            }
            if (live.mode is CaptureMode.RoomTone) TextButton(
                onClick = { RecordingService.command(context, CaptureCommand.Cancel) }, enabled = recordable,
            ) { Text("Discard") }
            val paused = live.phase == CapturePhase.Paused
            TransportIcon(if (paused) R.drawable.overlay_resume else R.drawable.overlay_pause,
                if (paused) "Resume recording" else "Pause recording", recordable) { RecordingService.command(context, CaptureCommand.PauseResume) }
            TextButton(onClick = { RecordingService.command(context, CaptureCommand.Finish) },
                enabled = recordable, modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = RecordingRed)) {
                Icon(painterResource(R.drawable.overlay_finish), null, Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("Finish")
            }
        } else {
            if (hasAudio) {
                Button(onClick = onPlay, enabled = canPlay, modifier = Modifier.weight(1.1f).heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Paper, contentColor = Panel),
                    contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Glyph(if (playing) R.drawable.overlay_pause else R.drawable.overlay_resume, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(7.dp))
                    Text(if (playing) "Pause" else playLabel)
                }
            }
            val surface = if (hasAudio) PanelRaised else Paper
            val ink = if (hasAudio) Paper else Panel
            Row(Modifier.weight(1.2f).clip(CircleShape).background(surface), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(enabled = canRecord, role = Role.Button, onClick = onRecord)
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    Box(Modifier.size(10.dp).background(if (hasAudio) RecordingRed else MeterLive, CircleShape))
                    Text("Record", color = if (canRecord) ink else Muted,
                        style = MaterialTheme.typography.labelLarge)
                }
                Box(Modifier.width(1.dp).height(18.dp).background(ink.copy(alpha = .2f)))
                IconButton(onClick = onOverlay, enabled = canRecord) {
                    Icon(painterResource(R.drawable.ic_floating_controls), "Record with overlay",
                        Modifier.size(18.dp), tint = if (canRecord) ink else Muted)
                }
            }
        }
    }
}

@Composable
private fun TransportIcon(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Icon(painterResource(icon), label, Modifier.size(22.dp))
    }
}

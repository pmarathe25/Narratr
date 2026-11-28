package dev.narratr.ui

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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.sp
import dev.narratr.data.TakeKind
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.R
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.TimelineLayout
import dev.narratr.data.Section
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import java.util.UUID

private enum class Tool { GoTo, Range, Tempo, Volume, Retake, Cleanup, Section, Normalize, Settings, Overlay }

private enum class EditorPage(val label: String) { Record("Recording"), Edit("Edit & master"), Export("Export") }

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
    var page by rememberSaveable { mutableStateOf(if (projectExport != null) EditorPage.Export else EditorPage.Record) }
    val recordingScroll = rememberLazyListState()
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
    var wholeBook by rememberSaveable { mutableStateOf(false) }
    val target = if (wholeBook) null else availableSections.find { it.id == targetId } ?: availableSections.firstOrNull()
    val targetEnd = target?.let { availableSections.getOrNull(availableSections.indexOf(it) + 1)?.frame } ?: bookDuration
    val targetRange = Selection(target?.frame ?: 0, targetEnd)
    var effectRange by rememberSaveable(stateSaver = SelectionSaver) { mutableStateOf(null) }
    val selectedRange = selection?.takeIf { it.end <= bookDuration }
    val effectsRange = selectedRange ?: targetRange
    val cleanupTarget = if (selectedRange == null) target else availableSections.lastOrNull {
        it.frame <= selectedRange.start
    }?.takeIf { section ->
        selectedRange.end <= (availableSections.firstOrNull { it.frame > section.frame }?.frame ?: bookDuration)
    }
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
        page = EditorPage.Record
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
        if (page == EditorPage.Edit) editingScroll.requestScrollToItem(if (bookDuration > 0L) 1 else 0)
        else recordingScroll.requestScrollToItem(0)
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
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Audiobooks", tint = Accent)
            }
            Text(book.title, Modifier.weight(1f).padding(vertical = 8.dp), color = Paper, style = MaterialTheme.typography.titleLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            IconButton(enabled = canEdit && book.undo.isNotEmpty(), onClick = {
                selection = null
                model.stopPlayback()
                model.action { model.repository.undo(id) }
            }) { Icon(painterResource(R.drawable.ic_undo), "Undo") }
            IconButton(enabled = canEdit && book.redo.isNotEmpty(), onClick = {
                selection = null
                model.stopPlayback()
                model.action { model.repository.redo(id) }
            }) { Icon(painterResource(R.drawable.ic_redo), "Redo") }
        }
        if (capture.isActive && live == null) capture.projectId?.let { activeBook ->
            TextButton(onClick = { model.open(activeBook) }) { Text("Return to recording in another audiobook") }
        }
        TabRow(selectedTabIndex = page.ordinal) {
            EditorPage.entries.forEach { entry ->
                Tab(selected = page == entry, onClick = {
                    if (entry == EditorPage.Export) model.stopPlayback()
                    page = entry
                }, text = { Text(entry.label) })
            }
        }
        if (page == EditorPage.Export) {
            ExportPage(Modifier.weight(1f), book, enabled = canEdit, recording = capture.isActive,
                sectionCount = availableSections.size, model = model, onRecord = { record(false) },
                onExport = { sectionsOnly -> onExport(book, sectionsOnly) }, onDrive = onDrive)
        } else if (page == EditorPage.Edit && bookDuration == 0L && live == null) {
            Column(Modifier.weight(1f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (capture.isActive) "Recording in another audiobook" else "Record narration to begin editing.", color = Muted)
                Button(enabled = canEdit, onClick = { record(false) }) { Text("Record narration") }
            }
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth(),
            state = if (page == EditorPage.Edit) editingScroll else recordingScroll,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
            if (page == EditorPage.Edit && bookDuration > 0L) item {
                MasteringControls(availableSections, target, canEdit && selection == null, book.timeline.normalizationLufs,
                    onSelect = { targetId = it; wholeBook = it == null },
                    onNormalize = { tool = Tool.Normalize })
            }
            item {
                MaterialTheme(colorScheme = meterColors) {
                    Surface(shape = RoundedCornerShape(20.dp), color = MeterFace, contentColor = MeterInk) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            val status = when {
                                live?.phase == CapturePhase.Starting -> "Starting"
                                inspecting -> "Inspecting audio"
                                live?.phase == CapturePhase.Paused -> "Paused"
                                live?.phase == CapturePhase.Saving -> "Saving"
                                live?.mode is CaptureMode.RoomTone -> "Recording room tone"
                                live?.mode == CaptureMode.Retake -> "Recording replacement"
                                live != null -> "Recording"
                                total == 0L -> "Ready to record"
                                reviewFrame != null && page == EditorPage.Record -> if (savedTake == recoveredTake) "Recovered take" else "Take saved"
                                else -> null
                            }
                            if (status != null || inspecting) Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                if (status != null) {
                                    Box(Modifier.size(8.dp).background(
                                        if (live?.phase == CapturePhase.Recording) MeterLive else MeterMuted, CircleShape))
                                    Text(status, color = MeterMuted, style = MaterialTheme.typography.labelLarge)
                                }
                                Spacer(Modifier.weight(1f))
                                if (reviewFrame != null && page == EditorPage.Record && canEdit) TextButton(onClick = {
                                    seek(reviewFrame, true)
                                    selection = null
                                    targetId = availableSections.lastOrNull { it.frame <= reviewFrame }?.id
                                    wholeBook = false
                                    editingScroll.requestScrollToItem(0)
                                    page = EditorPage.Edit
                                }) { Text("Review take") }
                                if (inspecting) TextButton(modifier = Modifier.height(40.dp), onClick = { following = true; cursor = null }) {
                                    Text("Back to live")
                                }
                            }
                            val time = clock(position, true).dropLast(2)
                            val timeStyle = MaterialTheme.typography.displaySmall.copy(
                                fontSize = 44.sp, lineHeight = 50.sp, fontFeatureSettings = "tnum")
                            if (total > 0) {
                                TextButton(onClick = { tool = Tool.GoTo },
                                    modifier = Modifier.semantics { contentDescription = "Go to time" },
                                    contentPadding = PaddingValues(end = 8.dp)) {
                                    Text(time, color = MeterInk, style = timeStyle)
                                    Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = MeterMuted)
                                }
                            } else Text(time, color = MeterInk, style = timeStyle)
                            if (page == EditorPage.Edit && effectsRange.length > 0 && live == null) {
                                EffectsControls(timeline, layout, effectsRange, canEdit,
                                    onTempoSettings = { effectRange = effectsRange; tool = Tool.Tempo },
                                    onVolumeSettings = { effectRange = effectsRange; tool = Tool.Volume },
                                    onCleanupSettings = { effectRange = effectsRange; tool = Tool.Cleanup },
                                    onTempoToggle = { enabled -> updateEffect {
                                        model.repository.setTempoEnabled(id, effectsRange.start, effectsRange.end, enabled)
                                    } },
                                    onCleanupToggle = { enabled -> updateEffect {
                                        model.repository.setCleanupEnabled(id, effectsRange.start, effectsRange.end, enabled)
                                    } })
                            }
                            Waveform(displayBook, cache, window, total, position, live, sections, live != null && following,
                                selection = selectedRange.takeIf { page == EditorPage.Edit && !separateTake },
                                onSeek = {
                                    selection = selectedRange?.takeIf { range -> it in range.start until range.end }
                                    seek(it, true)
                                },
                                onWindow = { next ->
                                    if (live != null && following) cursor = position
                                    following = false
                                    followPlayback = false
                                    zoom = next.length
                                    left = next.start
                                },
                                onSelect = if (!canEdit || page != EditorPage.Edit) null else { range ->
                                    if (playing != null) model.stopPlayback(savePosition = false)
                                    cursor = range.start
                                    selection = range
                                })
                            if (canEdit && page == EditorPage.Edit && selectedRange == null) {
                                TextButton(onClick = { tool = Tool.Range }) { Text("Set range") }
                            }
                            if (canEdit && page == EditorPage.Edit) selectedRange?.let { range ->
                                FlowRow(verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { tool = Tool.Range }) { Text("${clock(range.start, true)}–${clock(range.end, true)}") }
                                    TextButton(onClick = { reviewTakeId = null; tool = Tool.Retake }) { Text("Replace") }
                                    TextButton(onClick = {
                                        selection = null
                                        model.stopPlayback()
                                        model.action { model.repository.removeRange(id, range.start, range.end) }
                                    }) { Text("Remove") }
                                    IconButton(onClick = { selection = null }) { Icon(Icons.Default.Close, "Clear range") }
                                }
                            }
                        }
                    }
                }
                if (projectExport == null) SavedRetakeButton(book, capture) { range, takeId ->
                    model.stopPlayback()
                    selection = range
                    reviewTakeId = takeId
                    page = EditorPage.Edit
                    tool = Tool.Retake
                }
                RecordingNotice(book, capture)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (page == EditorPage.Record) {
                        TextButton(onClick = { tool = Tool.Settings }) { Text("Recording settings") }
                        if (live?.mode == CaptureMode.Append) TextButton(onClick = openPdf) { Text("Open PDF") }
                    }
                }
            }
            if (!separateTake) item {
                Row(Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Sections", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.weight(1f))
                    if (canEdit && total > 0) IconButton(onClick = { tool = Tool.Section }) {
                        Icon(Icons.Default.Add, "Add section")
                    }
                }
            }
            items(if (live == null) sections else sections.asReversed(), key = { it.id }) { section ->
                SectionRow(section.title, section.frame, section.id == currentSection?.id, { goToMarker(section.frame) },
                    "Edit ${section.title}", onAction = if (canEdit) ({ sectionToEdit = section }) else null)
            }
        }
        HorizontalDivider(color = FineLine)
        projectExport?.let { status ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp))
                Text(status.label, Modifier.weight(1f))
                TextButton(onClick = model::cancelExport, enabled = !status.canceling) { Text("Cancel") }
            }
            status.fraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        }
        if (page != EditorPage.Export || live != null) RecorderTransport(
            live, inspecting = inspecting, hasAudio = total > 0, playing = playing != null,
            showRecord = page == EditorPage.Record, canRecord = canEdit && page == EditorPage.Record, canPlay = !capture.isActive && !editingEffect,
            playSelection = page == EditorPage.Edit && selectedRange != null,
            onPlay = {
                if (playing != null) {
                    cursor = playing.frame
                    model.stopPlayback()
                } else {
                    val range = selectedRange.takeIf { page == EditorPage.Edit } ?: Selection(0, total)
                    val from = position.takeIf { it in range.start until range.end } ?: range.start
                    followPlayback = true
                    model.play(book, from, range.end, true, false)
                }
            },
            onRecord = { record(false) },
            onOverlay = { tool = Tool.Overlay },
        )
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
            selection = it
            closeTool()
        }
        Tool.Tempo -> effectRange?.let { selected ->
            TempoDialog(book, selected, model, ::closeTool) {
                remapSelection(it)
                closeTool()
            }
        }
        Tool.Volume -> effectRange?.let { range ->
            VolumeDialog(book, range, model, ::closeTool)
        }
        Tool.Retake -> selection?.let { selected ->
            RetakeDialog(book, selected, capture, captureRequest == CaptureMode.Retake || preparing == CaptureMode.Retake, model, ::requestTake, ::closeTool, initialDraftId = reviewTakeId) {
                selection = null
                closeTool()
            }
        }
        Tool.Cleanup -> effectRange?.let { CleanupDialog(book, cleanupTarget, it, model, ::closeTool) }
        Tool.Normalize -> NormalizationDialog(book.timeline.normalizationLufs, ::closeTool) { lufs ->
            model.action { model.repository.setNormalization(id, lufs) }
            closeTool()
        }
        Tool.Settings -> RecordingSettings(model, ::closeTool)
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

@Composable
private fun SectionRow(title: String, frame: Long, current: Boolean, onSeek: () -> Unit, action: String, onAction: (() -> Unit)?) {
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(if (current) PanelRaised else Background),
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

private val meterColors = lightColorScheme(
    primary = MeterInk, onPrimary = MeterFace, surface = MeterFace, onSurface = MeterInk, onSurfaceVariant = MeterMuted,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecorderTransport(
    live: CaptureState?,
    inspecting: Boolean,
    hasAudio: Boolean,
    playing: Boolean,
    showRecord: Boolean,
    canRecord: Boolean,
    canPlay: Boolean,
    playSelection: Boolean,
    onPlay: () -> Unit,
    onRecord: () -> Unit,
    onOverlay: () -> Unit,
) {
    val context = LocalContext.current
    val recordable = live?.phase == CapturePhase.Recording || live?.phase == CapturePhase.Paused
    FlowRow(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (canRecord || live?.mode == CaptureMode.Append) {
            TextButton(onClick = onOverlay) {
                Icon(painterResource(R.drawable.ic_floating_controls), null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (live == null) "Record with overlay" else "Show overlay")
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
            if (hasAudio && playSelection) {
                TextButton(onClick = onPlay, enabled = canPlay) { Text(if (playing) "Pause" else "Play selection") }
            } else if (hasAudio) {
                TransportIcon(if (playing) R.drawable.overlay_pause else R.drawable.overlay_resume,
                    if (playing) "Pause playback" else "Play", canPlay, onPlay)
            }
            if (showRecord) Button(onClick = onRecord, enabled = canRecord, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = RecordingRed, contentColor = Background)) {
                Box(Modifier.size(12.dp).background(Background, CircleShape))
                Spacer(Modifier.width(9.dp))
                Text(if (hasAudio) "Record more" else "Record")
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

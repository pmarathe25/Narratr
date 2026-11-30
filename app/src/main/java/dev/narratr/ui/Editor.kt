package dev.narratr.ui

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import dev.narratr.data.numberedSections
import dev.narratr.data.markersForSelections
import dev.narratr.R
import dev.narratr.data.AudioEffect
import dev.narratr.data.EffectScope
import dev.narratr.data.CUT_TAKE_VERSION
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourcePosition
import dev.narratr.data.TakeRegion
import dev.narratr.data.TimelineLayout
import dev.narratr.data.intervals
import dev.narratr.data.effectRack
import dev.narratr.data.passage
import dev.narratr.data.takeRegions
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.util.UUID

private enum class Tool { GoTo, Overlay }

private enum class EditorPage { Studio, Export }

internal enum class ScopeTab { Book, Section, Selection }

private val PassageSaver = Saver<EffectScope?, String>(
    save = { it?.let { scope -> Json.encodeToString(EffectScope.serializer(), scope) } },
    restore = { Json.decodeFromString(EffectScope.serializer(), it) },
)

@Composable
internal fun Editor(
    book: ProjectSnapshot,
    capture: CaptureState,
    model: StudioModel,
    onBack: () -> Unit,
    onSettings: () -> Unit,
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
        (timeline.sections + live?.sections.orEmpty()).distinctBy { it.id }.numberedSections()
    }
    val listening = model.listening.collectAsStateWithLifecycle()
    val exporting by model.exporting.collectAsStateWithLifecycle()
    val playing = remember(id, listening) {
        derivedStateOf(structuralEqualityPolicy()) { listening.value?.takeIf { it.projectId == id && !it.preview } }
    }.value
    var newestVersion by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var recordedVersion by rememberSaveable(id) { mutableStateOf<String?>(null) }
    val regions = remember(book.takeGroups, book.timeline.spans, book.timeline.takePlacements) { book.takeRegions() }
    var tool by rememberSaveable { mutableStateOf<Tool?>(null) }
    var sectionToEdit by remember { mutableStateOf<Section?>(null) }
    var scopeToDelete by remember { mutableStateOf<EffectScope?>(null) }
    val bookDuration = remember(book.timeline.spans) { book.durationFrames }
    var tab by rememberSaveable(id) { mutableStateOf(ScopeTab.Book) }
    var selectedPassage by rememberSaveable(id, stateSaver = PassageSaver) { mutableStateOf(null) }
    var draftRange by remember(id) { mutableStateOf<Selection?>(null) }
    var zoom by rememberSaveable { mutableLongStateOf(DEFAULT_WINDOW) }
    var recordingZoom by rememberSaveable(id, live?.takeId) { mutableLongStateOf(DEFAULT_WINDOW) }
    var cursor by rememberSaveable(id, live?.takeId, timeline.spans) { mutableStateOf<Long?>(null) }
    var following by rememberSaveable(id, live?.takeId) { mutableStateOf(true) }
    var followPlayback by rememberSaveable { mutableStateOf(true) }
    var editingEffect by remember { mutableStateOf(false) }
    val inspecting = live != null && !following
    val position = (if (live != null && following) total else playing?.frame ?: cursor ?: timeline.listeningFrame)
        .coerceIn(0L, total)
    val takesAtPlayhead = remember(regions, position, total, live) {
        if (live != null) emptyList()
        else regions.filter { region ->
            position in region.start until region.end ||
                (position == region.end && (region.start == region.end || position == total))
        }
    }
    val width = if (live != null) recordingZoom else if (total == 0L) DEFAULT_WINDOW else minOf(zoom, total)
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
    val availableSections = remember(book.timeline.sections, bookDuration) {
        book.timeline.sections.filterIndexed { i, section ->
            section.frame < (book.timeline.sections.getOrNull(i + 1)?.frame ?: bookDuration)
        }
    }
    val sectionAtPlayhead = timeline.sections.lastOrNull { it.frame <= position }
    val target = sectionAtPlayhead.takeIf { tab == ScopeTab.Section }
    val targetEnd = target?.let { timeline.sections.getOrNull(timeline.sections.indexOf(it) + 1)?.frame } ?: bookDuration
    val targetRange = Selection(target?.frame ?: 0, targetEnd)
    val passageEffects = remember(timeline.spans, timeline.effects, timeline.sections, timeline.cleanup) {
        timeline.effectRack().filter { it.scope.passage.isNotEmpty() }.groupBy { it.scope }
    }
    val markerNumbers = remember(timeline.effectSelections, timeline.effects, timeline.selectionMarkers, passageEffects) {
        timeline.markersForSelections().associate { it.scope to it.number }
    }
    val savedPassages = remember(timeline.effectSelections, passageEffects, layout) {
        (timeline.effectSelections + passageEffects.keys).distinct().mapNotNull { scope ->
                layout.selectionFor(scope)?.let { scope to it }
            }.sortedWith(compareBy({ it.second.start }, { it.second.end }))
    }
    val passageRange = remember(selectedPassage, layout) { selectedPassage?.let(layout::selectionFor) }
    val selectedRange = (draftRange ?: passageRange).takeIf { tab == ScopeTab.Selection }
    val effectsRange = selectedRange ?: targetRange
    fun clearSelection() {
        draftRange = null
        if (selectedPassage !in markerNumbers) selectedPassage = null
        if (tab == ScopeTab.Selection) tab = ScopeTab.Book
    }
    fun chooseRange(range: Selection) {
        val scope = runCatching { layout.passage(range.start, range.end) }.getOrNull() ?: return
        tab = ScopeTab.Selection
        draftRange = null
        selectedPassage = scope
    }
    val askForSample by model.promptForRoomTone.collectAsStateWithLifecycle()
    var preparing by rememberSaveable(stateSaver = CaptureRequestSaver) { mutableStateOf(null) }
    var retakeStart by rememberSaveable(id) { mutableLongStateOf(0L) }
    var retakeEnd by rememberSaveable(id) { mutableLongStateOf(0L) }
    var retakeRegionId by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var registeringTake by remember { mutableStateOf(false) }
    var sampleId by rememberSaveable { mutableStateOf<String?>(null) }
    var overlayEnabled by rememberSaveable(id) { mutableStateOf(false) }
    var useOverlay by rememberSaveable { mutableStateOf(false) }
    var overlayTake by rememberSaveable { mutableStateOf<String?>(null) }
    val activity = LocalActivity.current
    val context = LocalContext.current

    fun launchTake(mode: CaptureMode, sample: String?) {
        val takeId = UUID.randomUUID().toString()
        val showOverlay = useOverlay && Settings.canDrawOverlays(context)
        useOverlay = false
        preparing = null
        sampleId = null
        fun start() {
            if (showOverlay) overlayTake = takeId
            startRecording(mode, sample, takeId, showOverlay)
        }
        if (mode == CaptureMode.Retake) {
            val start = retakeStart
            val end = retakeEnd
            val regionId = retakeRegionId
            registeringTake = true
            model.action {
                try {
                    model.repository.prepareRetake(id, takeId, start, end, regionId)
                    recordedVersion = takeId
                    start()
                } finally {
                    registeringTake = false
                }
            }
        } else start()
    }
    fun requestTake(mode: CaptureMode) {
        if (overlayEnabled && !Settings.canDrawOverlays(context)) {
            overlayEnabled = false
            tool = Tool.Overlay
            return
        }
        useOverlay = overlayEnabled
        if (askForSample) {
            model.stopPlayback()
            sampleId = null
            preparing = mode
        } else launchTake(mode, null)
    }
    fun recordVersion(range: Selection, regionId: String? = null) {
        retakeRegionId = regionId
        model.stopPlayback()
        retakeStart = range.start
        retakeEnd = range.end
        requestTake(CaptureMode.Retake)
    }
    fun record() {
        clearSelection()
        page = EditorPage.Studio
        requestTake(CaptureMode.Append)
    }
    fun discardSample() {
        val draft = book.takes.firstOrNull { it.id == sampleId && it.finished }
        if (draft != null) model.action { RecordingService.discardDraft(context, id, draft.id) }
        sampleId = null
    }
    LaunchedEffect(overlayTake, activity) {
        val takeId = overlayTake ?: return@LaunchedEffect
        RecordingService.state.first { it.takeId == takeId && it.phase == CapturePhase.Recording }
        overlayTake = null
        if (activity?.moveTaskToBack(true) != true) model.report("Switch to your reader to show the recording overlay.")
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
    LaunchedEffect(regions, recordedVersion, live?.takeId) {
        val recorded = recordedVersion ?: return@LaunchedEffect
        if (live == null) regions.firstOrNull { region -> region.versions.any { it.id == recorded } }?.let {
            newestVersion = recorded
            recordedVersion = null
            seek(it.start, true)
            editingScroll.requestScrollToItem(0)
        }
    }
    var reviewedTake by rememberSaveable(id) { mutableStateOf<String?>(null) }
    val pendingReview = book.pendingRecordingReview.takeIf { live == null && page == EditorPage.Studio }
    LifecycleResumeEffect(pendingReview) {
        if (pendingReview != null) {
            if (reviewedTake != pendingReview) {
                layout.frameOf(SourcePosition(pendingReview, 0L))?.let { frame ->
                    clearSelection()
                    tab = ScopeTab.Book
                    scrub(frame)
                    left = 0L
                    zoom = bookDuration
                    followPlayback = true
                    editingScroll.requestScrollToItem(0)
                }
                reviewedTake = pendingReview
            }
            model.action { model.repository.acknowledgeRecordingReview(id, pendingReview) }
        }
        onPauseOrDispose {}
    }
    fun goToMarker(frame: Long) {
        clearSelection()
        seek(frame)
    }
    fun selectSectionTab() {
        if (playing != null) seek(position)
        clearSelection()
        tab = ScopeTab.Section
    }
    LaunchedEffect(playing != null) {
        if (playing != null) cursor = null
    }
    val frameOutsideWindow = playing?.frame?.takeIf { followPlayback && it !in start..window.end }
    LaunchedEffect(frameOutsideWindow) {
        frameOutsideWindow?.let { left = (it - width / 8).coerceAtLeast(0) }
    }
    fun remapView(result: ProjectSnapshot) {
        if (result.timeline.spans == timeline.spans) return
        val next = TimelineLayout(result.timeline.spans)
        left = next.mapFrame(layout, start)
        if (tab == ScopeTab.Selection && selectedPassage?.let(next::selectionFor) == null) {
            selectedPassage = null
            clearSelection()
        }
    }

    fun updateEffect(onEdited: (ProjectSnapshot) -> Unit = ::remapView, edit: suspend () -> ProjectSnapshot) {
        if (!canEdit) return
        editingEffect = true
        model.stopPlayback()
        model.action {
            try {
                onEdited(edit())
            } finally {
                editingEffect = false
            }
        }
    }

    fun deleteSelectedAudio(range: Selection) {
        clearSelection()
        val previousCuts = regions.filter { it.activeId == CUT_TAKE_VERSION }.mapTo(mutableSetOf()) { it.id }
        updateEffect {
            val edited = model.repository.removeRange(id, range.start, range.end)
            val deletion = edited.takeRegions().firstOrNull { it.activeId == CUT_TAKE_VERSION && it.id !in previousCuts }
            if (deletion == null) edited else {
                newestVersion = CUT_TAKE_VERSION
                editingScroll.requestScrollToItem(0)
                model.repository.setListeningPosition(id, deletion.start)
            }
        }
    }

    fun playPause() {
        if (playing != null) {
            cursor = playing.frame
            model.stopPlayback()
        } else {
            val range = selectedRange ?: targetRange
            val from = position.takeIf { it in range.start until range.end } ?: range.start
            followPlayback = true
            model.play(book, from, range.end, true, false)
        }
    }

    val leadIn = remember(id, listening) {
        derivedStateOf(structuralEqualityPolicy()) {
            listening.value?.takeIf { it.projectId == id }?.takePreview as? TakePreview.LeadIn
        }
    }.value
    fun toggleLeadIn(region: TakeRegion) {
        val preview = TakePreview.LeadIn(region.id)
        if (leadIn == preview) model.stopPlayback()
        else {
            cursor = position
            val from = (region.start - 3L * SAMPLE_RATE).coerceAtLeast(0)
            model.play(book, from, region.start, cleaned = true, preview = true, takePreview = preview)
        }
    }

    fun useTake(regionId: String, versionId: String) {
        updateEffect(onEdited = { edited ->
            edited.takeRegions().firstOrNull { it.id == regionId }?.let {
                clearSelection()
                seek(it.start, true)
            }
        }) { model.repository.selectTake(id, regionId, versionId) }
    }

    val currentSection = sections.lastOrNull { it.frame <= position }
    val sectionControls: @Composable () -> Unit = {
        ScopeList("Section list", sections.size, sections.indexOfFirst { it.id == currentSection?.id }) { index ->
            val section = sections[index]
            ScopeRow(section.title, clock(section.frame), section.id == currentSection?.id,
                markerNumber = section.markerNumber, onChoose = { goToMarker(section.frame) }) {
                if (canEdit) {
                    IconButton(onClick = { sectionToEdit = section }) {
                        Icon(Icons.Default.Edit, "Rename ${section.title}", tint = Muted, modifier = Modifier.size(17.dp))
                    }
                    if (index > 0) IconButton(onClick = { scopeToDelete = EffectScope(section.id) }) {
                        Glyph(R.drawable.ic_delete_project, "Delete ${section.title}", tint = Muted, modifier = Modifier.size(17.dp))
                    }
                }
            }
        }
    }
    val effectScope = remember(tab, target, draftRange, selectedPassage, selectedRange, layout) {
        when (tab) {
            ScopeTab.Book -> EffectScope()
            ScopeTab.Section -> target?.let { EffectScope(it.id) }
            ScopeTab.Selection -> if (draftRange != null && selectedRange != null) {
                runCatching { layout.passage(selectedRange.start, selectedRange.end) }.getOrNull()
            } else selectedPassage.takeIf { selectedRange != null }
        }
    }
    val scopeLabel = selectedRange?.timeLabel() ?: target?.title ?: "Whole book"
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
            }
            IconButton(onClick = { model.stopPlayback(); onSettings() }) { Glyph(R.drawable.ic_settings, "Settings") }
        }
        HorizontalDivider(color = FineLine)
        if (capture.isActive && live == null) capture.projectId?.let { activeBook ->
            TextButton(onClick = { model.open(activeBook) }) { Text("Return to recording in another audiobook") }
        }
        if (page == EditorPage.Export) {
            ExportPage(Modifier.weight(1f), book, enabled = canEdit, recording = capture.isActive,
                sectionCount = availableSections.size, model = model, onRecord = ::record,
                onExport = { sectionsOnly -> onExport(book, sectionsOnly) })
            if (live != null) Surface(color = MeterFace, contentColor = MeterInk) {
                LiveTransport(live, inspecting, Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                    onOverlay = { tool = Tool.Overlay })
            }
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
                            total == 0L && regions.isNotEmpty() -> "No active audio"
                            total == 0L -> "Ready to record"
                            else -> null
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (!separateTake && (sections.isNotEmpty() || total > 0)) {
                                Row(Modifier.weight(1f).heightIn(min = 48.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Glyph(R.drawable.ic_section, tint = sectionInk(currentSection?.markerNumber ?: 1), modifier = Modifier.size(16.dp))
                                    Text(currentSection?.title ?: "Sections", Modifier.weight(1f, fill = false),
                                        color = MeterMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelLarge)
                                }
                            } else Spacer(Modifier.weight(1f))
                            if (live == null) {
                                val colors = IconButtonDefaults.iconButtonColors(contentColor = MeterInk,
                                    disabledContentColor = MeterMuted.copy(alpha = .42f))
                                IconButton(enabled = canEdit && total > 0 && sections.none { it.frame == position },
                                    colors = colors, onClick = {
                                        val frame = position
                                        model.action { model.repository.addSection(id, frame = frame) }
                                    }) { Glyph(R.drawable.overlay_section, "Mark new section", modifier = Modifier.size(20.dp)) }
                                IconButton(enabled = canEdit && book.undo.isNotEmpty(), colors = colors, onClick = {
                                    updateEffect { model.repository.undo(id) }
                                }) { Icon(painterResource(R.drawable.ic_undo), "Undo", Modifier.size(19.dp)) }
                                IconButton(enabled = canEdit && book.redo.isNotEmpty(), colors = colors, onClick = {
                                    updateEffect { model.repository.redo(id) }
                                }) { Icon(painterResource(R.drawable.ic_redo), "Redo", Modifier.size(19.dp)) }
                            }
                        }
                        RecorderTransport(live, inspecting,
                            hasAudio = total > 0, selection = selectedRange, playing = playing != null,
                            takes = takesAtPlayhead, leadIn = leadIn, overlayEnabled = overlayEnabled,
                            canEdit = canEdit && !registeringTake,
                            canPlay = !capture.isActive && !editingEffect && effectsRange.length > 0,
                            playLabel = when {
                                selectedRange != null -> "Play selection"
                                target != null -> "Play section"
                                else -> "Play"
                            },
                            onPlay = ::playPause,
                            onRecord = { if (selectedRange == null) record() else recordVersion(selectedRange) },
                            onRecordAnother = { region -> recordVersion(Selection(region.start, region.end), region.id) },
                            onLeadIn = ::toggleLeadIn,
                            onOverlay = {
                                when {
                                    live != null -> tool = Tool.Overlay
                                    overlayEnabled -> overlayEnabled = false
                                    Settings.canDrawOverlays(context) -> overlayEnabled = true
                                    else -> tool = Tool.Overlay
                                }
                            },
                            onDeleteSelection = { selectedRange?.let(::deleteSelectedAudio) },
                        )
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
                            onSeek = { frame ->
                                if (selectedRange != null && frame !in selectedRange.start until selectedRange.end) clearSelection()
                                seek(frame, true)
                            },
                            onWindow = { next ->
                                if (live != null && following) cursor = position
                                following = false
                                followPlayback = false
                                if (live == null) zoom = next.length else recordingZoom = next.length
                                left = next.start
                            }, onSelect = if (!canEdit) null else { range ->
                                model.stopPlayback(savePosition = false)
                                cursor = range.start
                                tab = ScopeTab.Selection
                                selectedPassage = null
                                draftRange = range
                            }, onSelectionFinished = ::chooseRange,
                            takeRegions = if (live == null) regions else emptyList(),
                            currentTakeIds = takesAtPlayhead.mapTo(mutableSetOf()) { it.id })
                        if (live == null) {
                            TakeLanes(book, takesAtPlayhead, newestVersion, cache, model, canEdit && !registeringTake,
                                onUse = ::useTake)
                            SavedTakeShelf(book, selectedRange, model, canEdit, onAttach = { recordedVersion = it })
                        }
                        if (inspecting) TextButton(onClick = { following = true; cursor = null }) { Text("Back to live", color = MeterInk) }
                    }
                }
                RecordingNotice(book, capture)
                if (live?.mode == CaptureMode.Append) TextButton(onClick = openPdf) { Text("Open PDF") }
            }
            if (live == null) item {
                EffectRack(book, effectScope, effectsRange, scopeLabel, canEdit, model,
                    onChange = { effect, remove -> updateEffect { model.repository.changeEffect(id, effect, remove) } },
                ) {
                    Column {
                        ScopeBar(tab, canEdit, bookDuration > 0, sections.isNotEmpty() || bookDuration > 0,
                            onBook = {
                                if (playing != null && tab != ScopeTab.Book) seek(position)
                                clearSelection()
                                tab = ScopeTab.Book
                            },
                            onSection = ::selectSectionTab,
                            onSelection = {
                                if (playing != null && tab != ScopeTab.Selection) seek(position)
                                tab = ScopeTab.Selection
                                if (draftRange == null && passageRange == null) {
                                    val nearby = savedPassages.firstOrNull { (_, range) -> position in range.start until range.end }
                                    selectedPassage = (nearby ?: savedPassages.firstOrNull())?.first
                                }
                            })
                        if (tab == ScopeTab.Section) {
                            sectionControls()
                        } else if (tab == ScopeTab.Selection) {
                            ScopeList("Selection list", savedPassages.size, savedPassages.indexOfFirst { it.first == selectedPassage }) { index ->
                                val (scope, range) = savedPassages[index]
                                ScopeRow(range.timeLabel(), null, scope == selectedPassage, markerNumber = markerNumbers.getValue(scope), effects = passageEffects[scope].orEmpty(), onChoose = {
                                    seek(range.start)
                                    draftRange = null
                                    selectedPassage = scope
                                }) {
                                    if (canEdit) IconButton(onClick = { scopeToDelete = scope }) {
                                        Glyph(R.drawable.ic_delete_project, "Delete selection ${range.timeLabel()}", tint = Muted, modifier = Modifier.size(17.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (!separateTake && tab == ScopeTab.Section) item { sectionControls() }
        }
        projectExport?.let { status ->
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp))
                Text(status.label, Modifier.weight(1f).padding(start = 10.dp))
                TextButton(onClick = model::cancelExport, enabled = !status.canceling) { Text("Cancel") }
            }
            status.fraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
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
        Tool.Overlay -> OverlayDialog(live != null, { overlayEnabled = true }, ::closeTool, model::report)
        null -> Unit
    }

    scopeToDelete?.let { scope ->
        val section = scope.sectionId
        val kind = if (section == null) "selection" else "section"
        ConfirmDialog("Delete $kind?", "This removes the $kind and its effects. The recording is kept.", "Delete",
            onDismiss = { scopeToDelete = null }) {
            scopeToDelete = null
            if (section == null && selectedPassage == scope) {
                selectedPassage = null
                draftRange = null
            }
            updateEffect {
                if (section == null) model.repository.removeSelection(id, scope)
                else model.repository.removeSection(id, section)
            }
        }
    }

    sectionToEdit?.let { section ->
        TextEntryDialog(
            title = "Rename section",
            label = "Section title",
            confirmLabel = "Save",
            initial = section.title,
            onDismiss = { sectionToEdit = null },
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
                startRecording(CaptureMode.RoomTone(), null, next, useOverlay)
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

private fun TimelineLayout.selectionFor(scope: EffectScope): Selection? {
    val parts = intervals(scope, emptyList())
    return if (parts.isEmpty()) null else Selection(parts.first().start, parts.last().end)
}

private fun Selection.timeLabel() = "${clock(start, true)}–${clock(end, true)}"

@Composable
private fun ScopeList(label: String, count: Int, currentIndex: Int, row: @Composable (Int) -> Unit) {
    if (count == 0) return
    val state = rememberLazyListState(initialFirstVisibleItemIndex = currentIndex.coerceAtLeast(0))
    LazyColumn(Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(max = 156.dp)
        .semantics { contentDescription = label }, state = state) {
        items(count) { row(it) }
    }
}

@Composable
private fun ScopeRow(title: String, time: String?, current: Boolean, onChoose: () -> Unit,
                     markerNumber: Int, effects: List<AudioEffect> = emptyList(), action: @Composable () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(if (current) PanelRaised else Panel),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).semantics { selected = current }
            .clickable(role = Role.Button, onClick = onChoose)
            .heightIn(min = 48.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val chapter = time != null
            val ink = if (chapter) sectionInk(markerNumber) else selectionInk(markerNumber)
            val active = effects.count { it.enabled }
            val bypassed = effects.isNotEmpty() && active == 0
            val identity = if (effects.isEmpty()) markerNumber.toString() else "$markerNumber FX"
            Surface(color = if (bypassed) Panel else ink, border = if (bypassed) BorderStroke(1.dp, Muted) else null,
                shape = if (chapter) RoundedCornerShape(2.dp, 6.dp, 6.dp, 0.dp) else RoundedCornerShape(5.dp)) {
                Text(identity, Modifier.semantics {
                    contentDescription = when {
                        chapter -> "Section marker $markerNumber"
                        effects.isEmpty() -> "Selection $markerNumber"
                        else -> "Selection $markerNumber, $active of ${effects.size} effects enabled"
                    }
                }.padding(horizontal = 6.dp, vertical = 2.dp), color = MeterFace, style = MaterialTheme.typography.labelSmall)
            }
            Text(title, Modifier.weight(1f), color = if (current) Accent else Paper, maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            if (time != null) Text(time, color = Muted, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
        }
        action()
    }
}

private val TransportButtonSize = 48.dp
private val TransportIconSize = 22.dp
private val TransportRecordDotSize = 12.dp

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun RecorderTransport(
    live: CaptureState?,
    inspecting: Boolean,
    hasAudio: Boolean,
    selection: Selection?,
    playing: Boolean,
    takes: List<TakeRegion>,
    leadIn: TakePreview.LeadIn?,
    overlayEnabled: Boolean,
    canEdit: Boolean,
    canPlay: Boolean,
    playLabel: String,
    onPlay: () -> Unit,
    onRecord: () -> Unit,
    onRecordAnother: (TakeRegion) -> Unit,
    onLeadIn: (TakeRegion) -> Unit,
    onOverlay: () -> Unit,
    onDeleteSelection: () -> Unit,
) {
    val bar = Modifier.fillMaxWidth()
    if (live == null) {
        val hasSelection = selection != null
        val leadInRegion = takes.firstOrNull { it.id == leadIn?.regionId }
        val leadIns = leadInRegion?.let(::listOf) ?: takes.filter { it.start > 0 }.distinctBy { it.start }
        val retakes = takes.filterNot { selection == Selection(it.start, it.end) }
        val horizontalSpacing = Arrangement.spacedBy(3.dp)
        val verticalSpacing = Arrangement.spacedBy(4.dp)
        FlowRow(bar, horizontalArrangement = horizontalSpacing, verticalArrangement = verticalSpacing,
            itemVerticalAlignment = Alignment.CenterVertically) {
            if (hasAudio) {
                FilledIconButton(onClick = onPlay, enabled = canPlay,
                    modifier = Modifier.size(TransportButtonSize),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Panel)) {
                    SelectionTransportGlyph(hasSelection) {
                        Glyph(if (playing) R.drawable.overlay_pause else R.drawable.overlay_resume,
                            if (playing) "Pause" else playLabel, modifier = Modifier.size(TransportIconSize))
                    }
                }
            }
            if (leadIns.isNotEmpty()) {
                val playingLeadIn = leadInRegion != null
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                    tooltip = { PlainTooltip { Text(if (playingLeadIn) "Stop lead-in playback" else "Play audio before the take") } },
                    state = rememberTooltipState(),
                ) {
                    TakeTransportButton(leadIns, if (playingLeadIn) "Stop lead-in" else "Play lead-in",
                        enabled = canEdit || playingLeadIn, onAction = onLeadIn) {
                        Glyph(if (playingLeadIn) R.drawable.overlay_finish else R.drawable.ic_play_lead_in,
                            modifier = Modifier.size(TransportIconSize))
                    }
                }
            }
            // Keep Delete beside the recording controls when they wrap.
            FlowRow(horizontalArrangement = horizontalSpacing, verticalArrangement = verticalSpacing) {
                Row(Modifier.clip(CircleShape).background(PanelRaised), verticalAlignment = Alignment.CenterVertically) {
                    val recordLabel = if (hasSelection) "Record take" else "Record at end"
                    Box(Modifier.size(TransportButtonSize)
                        .background(if (hasSelection && canEdit) Accent.copy(alpha = .15f) else Color.Transparent)
                        .clickable(enabled = canEdit, role = Role.Button, onClick = onRecord)
                        .semantics { contentDescription = recordLabel }, contentAlignment = Alignment.Center) {
                        RecordTransportGlyph(hasSelection,
                            dot = if (canEdit) RecordingRed else Paper.copy(alpha = .38f), brackets = if (canEdit) Paper else Muted)
                    }
                    TakeTransportButton(retakes, "Record another take", canEdit, onRecordAnother,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = Color.Transparent, contentColor = Paper,
                            disabledContainerColor = Color.Transparent, disabledContentColor = Muted,
                        )) {
                        Box(Modifier.size(28.dp)) {
                            val ink = LocalContentColor.current
                            Box(Modifier.align(Alignment.CenterStart).padding(start = 4.dp).size(TransportRecordDotSize)
                                .background(if (canEdit) RecordingRed else ink, CircleShape))
                            Icon(Icons.Default.Add, null, Modifier.align(Alignment.TopEnd).padding(end = 2.dp, top = 3.dp).size(12.dp))
                        }
                    }
                    Box(Modifier.width(1.dp).height(18.dp).background(Paper.copy(alpha = .2f)))
                    IconToggleButton(checked = overlayEnabled, onCheckedChange = { onOverlay() }, enabled = canEdit,
                        modifier = Modifier.size(TransportButtonSize), colors = IconButtonDefaults.iconToggleButtonColors(
                            contentColor = Paper, checkedContainerColor = Accent, checkedContentColor = Panel,
                            disabledContentColor = Muted)) {
                        Glyph(R.drawable.ic_floating_controls, "Floating recording controls", modifier = Modifier.size(TransportIconSize))
                    }
                }
                if (hasSelection) TransportIcon(R.drawable.ic_delete_project, "Delete selected audio", canEdit, onDeleteSelection)
            }
        }
    } else LiveTransport(live, inspecting, bar, onOverlay)
}

@Composable
private fun TakeTransportButton(takes: List<TakeRegion>, label: String, enabled: Boolean,
                                onAction: (TakeRegion) -> Unit,
                                colors: IconButtonColors = IconButtonDefaults.filledTonalIconButtonColors(),
                                content: @Composable () -> Unit) {
    if (takes.isEmpty()) return
    var choosing by remember(takes.map { it.id }) { mutableStateOf(false) }
    Box {
        FilledTonalIconButton(enabled = enabled, onClick = {
            val take = takes.singleOrNull()
            if (take == null) choosing = true else onAction(take)
        }, modifier = Modifier.size(TransportButtonSize).semantics { contentDescription = label }, colors = colors, content = content)
        DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
            val byTime = takes.groupBy { it.timeLabel() }
            for (take in takes) {
                val time = take.timeLabel()
                val sameTime = byTime.getValue(time)
                val title = if (sameTime.size == 1) time else "$time · Passage ${sameTime.indexOf(take) + 1}"
                DropdownMenuItem(text = { Text(title) }, onClick = {
                    choosing = false
                    onAction(take)
                })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveTransport(live: CaptureState, inspecting: Boolean, bar: Modifier, onOverlay: () -> Unit) {
    val context = LocalContext.current
    val recordable = live.phase == CapturePhase.Recording || live.phase == CapturePhase.Paused
    FlowRow(bar,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (live.mode == CaptureMode.Append || live.mode == CaptureMode.Retake) {
            IconButton(onClick = onOverlay, modifier = Modifier.size(TransportButtonSize)) {
                Icon(painterResource(R.drawable.ic_floating_controls),
                    "Show overlay", Modifier.size(TransportIconSize))
            }
        }
        if (live.mode == CaptureMode.Append) {
            Button(
                onClick = { RecordingService.command(context, CaptureCommand.NewSection) },
                enabled = recordable, modifier = Modifier.heightIn(min = TransportButtonSize),
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) {
                Icon(painterResource(R.drawable.overlay_section), null, Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (inspecting) "Mark live" else "Section")
            }
        } else TextButton(onClick = { RecordingService.command(context, CaptureCommand.Cancel) }, enabled = recordable,
            modifier = Modifier.heightIn(min = TransportButtonSize),
            colors = ButtonDefaults.textButtonColors(contentColor = MeterMuted)) {
            Text("Discard")
        }
        val paused = live.phase == CapturePhase.Paused
        TransportIcon(if (paused) R.drawable.overlay_resume else R.drawable.overlay_pause,
            if (paused) "Resume recording" else "Pause recording", recordable) { RecordingService.command(context, CaptureCommand.PauseResume) }
        TextButton(onClick = { RecordingService.command(context, CaptureCommand.Finish) },
            enabled = recordable, modifier = Modifier.heightIn(min = TransportButtonSize),
            colors = ButtonDefaults.textButtonColors(contentColor = MeterLive)) {
            Icon(painterResource(R.drawable.overlay_finish), null, Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("Finish")
        }
    }
}

@Composable
private fun RecordTransportGlyph(selected: Boolean, dot: Color, brackets: Color) {
    SelectionTransportGlyph(selected, brackets) {
        Box(Modifier.size(TransportRecordDotSize).background(dot, CircleShape))
    }
}

@Composable
private fun SelectionTransportGlyph(selected: Boolean, tint: Color = LocalContentColor.current, glyph: @Composable () -> Unit) {
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        if (selected) Glyph(R.drawable.ic_selection_brackets, tint = tint, modifier = Modifier.fillMaxSize())
        glyph()
    }
}

@Composable
private fun TransportIcon(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(TransportButtonSize)) {
        Icon(painterResource(icon), label, Modifier.size(TransportIconSize))
    }
}

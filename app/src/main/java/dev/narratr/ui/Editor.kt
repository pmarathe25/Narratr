package dev.narratr.ui

import android.Manifest
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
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
import dev.narratr.audio.RoomToneQuality
import dev.narratr.data.numberedSections
import dev.narratr.data.markersForSelections
import dev.narratr.R
import dev.narratr.data.AudioEffect
import dev.narratr.data.EffectScope
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.RetakeSelection
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourcePosition
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeRegion
import dev.narratr.data.sectionIndexAt
import dev.narratr.data.TimelineLayout
import dev.narratr.data.crossingTakeRegions
import dev.narratr.data.intervals
import dev.narratr.data.effectRack
import dev.narratr.data.passage
import dev.narratr.data.resolveRetakeSelection
import dev.narratr.data.takeRegions
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureRange
import dev.narratr.recording.CaptureState
import dev.narratr.recording.OverlayProject
import dev.narratr.recording.RecordingOverlayController
import dev.narratr.recording.RecordingService
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.util.UUID

private enum class Tool { GoTo, Overlay }

private enum class EditorPage { Studio, Export }
private enum class PassageAction(val nextStep: String) {
    Record("Then tap Record again."),
    Overlay("Then tap the overlay button again."),
    Attach("Then tap Attach again."),
}

private data class PassageChoiceRequest(val conflict: RetakeSelection.Conflict, val action: PassageAction)
private data class TakeSwitch(val regionId: String, val versionId: String, val overlaps: List<TakeRegion>)

internal enum class ScopeTab { Book, Section, Selection }

private val PassageSaver = Saver<EffectScope?, String>(
    save = { it?.let { scope -> Json.encodeToString(EffectScope.serializer(), scope) } },
    restore = { Json.decodeFromString(EffectScope.serializer(), it) },
)

@OptIn(ExperimentalLayoutApi::class)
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
    val regions = remember(book.takeGroups, book.timeline.spans, book.timeline.takePlacements,
        book.timeline.deletedRetakes, book.timeline.deletedTakeVersions) {
        book.takeRegions()
    }
    val markers = remember(regions) { takeMarkers(regions) }
    var tool by rememberSaveable { mutableStateOf<Tool?>(null) }
    var sectionToEdit by remember { mutableStateOf<Section?>(null) }
    var scopeToDelete by remember { mutableStateOf<EffectScope?>(null) }
    val bookDuration = remember(book.timeline.spans) { book.durationFrames }
    var tab by rememberSaveable(id) { mutableStateOf(ScopeTab.Book) }
    var selectedPassage by rememberSaveable(id, stateSaver = PassageSaver) { mutableStateOf(null) }
    var selectedRetakeRegion by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var crossingSelection by remember(id) { mutableStateOf<PassageChoiceRequest?>(null) }
    var crossingSwitch by remember(id) { mutableStateOf<TakeSwitch?>(null) }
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
    val takesAtPlayhead = remember(markers, position, total, live) {
        if (live != null) emptyList()
        else markers.filter { (region) ->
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
    val sectionIndex = timeline.sections.sectionIndexAt(position)
    val sectionAtPlayhead = timeline.sections.getOrNull(sectionIndex)
    val target = sectionAtPlayhead.takeIf { tab == ScopeTab.Section }
    val targetEnd = target?.let { timeline.sections.getOrNull(sectionIndex + 1)?.frame } ?: bookDuration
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
    val originalTakeRange = if (takesAtPlayhead.isEmpty()) {
        val gapStart = regions.asSequence().filter { it.end <= position }.maxOfOrNull { it.end } ?: 0L
        val gapEnd = regions.firstOrNull { it.start > position }?.start ?: bookDuration
        val scope = effectsRange.takeIf { position in it.start..it.end } ?: Selection(0L, bookDuration)
        Selection(maxOf(gapStart, scope.start), minOf(gapEnd, scope.end))
    } else effectsRange
    fun clearSelection() {
        draftRange = null
        selectedRetakeRegion = null
        if (selectedPassage !in markerNumbers) selectedPassage = null
        if (tab == ScopeTab.Selection) tab = ScopeTab.Book
    }
    fun chooseRange(range: Selection) {
        selectedRetakeRegion = null
        val scope = runCatching { layout.passage(range.start, range.end) }.getOrNull() ?: return
        tab = ScopeTab.Selection
        draftRange = null
        selectedPassage = scope
    }
    val askForSample by model.promptForRoomTone.collectAsStateWithLifecycle()
    var preparing by rememberSaveable(stateSaver = CaptureRequestSaver) { mutableStateOf(null) }
    var retakeStart by rememberSaveable(id) { mutableLongStateOf(0L) }
    var retakeEnd by rememberSaveable(id) { mutableLongStateOf(0L) }
    var retakeRegion by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var registeringTake by remember { mutableStateOf(false) }
    var sampleId by rememberSaveable { mutableStateOf<String?>(null) }
    val overlayProject by RecordingOverlayController.project.collectAsStateWithLifecycle()
    val overlayEnabled = overlayProject?.id == id
    var enteringOverlay by rememberSaveable(id) { mutableStateOf(false) }
    var useOverlay by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val activity = LocalActivity.current
    fun resolvePassage(range: Selection, action: PassageAction): RetakeSelection.Ready? {
        val target = runCatching { book.resolveRetakeSelection(range.start, range.end, selectedRetakeRegion) }
            .getOrElse { failure ->
                model.report(failure.message)
                return null
            }
        return when (target) {
            is RetakeSelection.Ready -> target
            is RetakeSelection.Conflict -> {
                model.stopPlayback()
                crossingSelection = PassageChoiceRequest(target, action)
                null
            }
        }
    }
    fun armOverlay() {
        val selection = selectedRange?.let { resolvePassage(it, PassageAction.Overlay) ?: return }
        enteringOverlay = true
        RecordingService.armOverlay(context, OverlayProject(id, book.title,
            selection?.let { CaptureRange(it.range.start, it.range.end, it.regionId) },
            promptForRoomTone = askForSample))
    }
    val overlayMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) armOverlay()
        else model.report("Allow microphone access to start recording from the overlay.")
    }

    fun leaveForOverlay() {
        if (activity?.moveTaskToBack(true) != true) model.report("Switch to your reader to show the recording overlay.")
    }

    fun prepareOverlay() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            armOverlay()
        } else if (selectedRange == null || resolvePassage(selectedRange, PassageAction.Overlay) != null) {
            overlayMicrophone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    LaunchedEffect(enteringOverlay) {
        if (enteringOverlay) {
            val ready = combine(RecordingOverlayController.project, RecordingService.readyOverlay) { project, prepared ->
                when {
                    project?.id != id -> false
                    prepared == id -> true
                    else -> null
                }
            }.filterNotNull().first()
            enteringOverlay = false
            if (ready) leaveForOverlay()
        }
    }

    fun launchTake(mode: CaptureMode, sample: String?) {
        val takeId = UUID.randomUUID().toString()
        val showOverlay = useOverlay && Settings.canDrawOverlays(context)
        useOverlay = false
        preparing = null
        sampleId = null
        fun start() = startRecording(mode, sample, takeId, showOverlay)
        if (mode == CaptureMode.Retake) {
            val start = retakeStart
            val end = retakeEnd
            val region = retakeRegion
            registeringTake = true
            model.action {
                try {
                    model.repository.prepareRetake(id, takeId, start, end, region)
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
            RecordingOverlayController.arm(null)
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
    fun recordVersion(range: Selection) {
        val target = resolvePassage(range, PassageAction.Record) ?: return
        model.stopPlayback()
        retakeStart = target.range.start
        retakeEnd = target.range.end
        retakeRegion = target.regionId
        requestTake(CaptureMode.Retake)
    }
    fun attachSavedTake(take: SourceTake, range: Selection) {
        val target = resolvePassage(range, PassageAction.Attach) ?: return
        model.action {
            val passage = Selection(target.range.start, target.range.end)
            val gain = matchedGain(model, book, passage, take)
            val updated = model.repository.keepRetake(id, passage.start, passage.end, take.id, gain, regionId = target.regionId)
            if (take.id !in updated.timeline.deletedRetakes) recordedVersion = take.id
        }
    }
    fun record() {
        clearSelection()
        page = EditorPage.Studio
        requestTake(CaptureMode.Append)
    }
    fun showOverlay() {
        when {
            !Settings.canDrawOverlays(context) -> {
                if (live != null || selectedRange == null || resolvePassage(selectedRange, PassageAction.Overlay) != null) {
                    tool = Tool.Overlay
                }
            }
            live?.takeId != null -> {
                RecordingService.enableOverlay(live.takeId)
                leaveForOverlay()
            }
            else -> prepareOverlay()
        }
    }
    fun discardSample() {
        val draft = book.takes.firstOrNull { it.id == sampleId && it.finished }
        if (draft != null) model.action { RecordingService.discardDraft(context, id, draft.id) }
        sampleId = null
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
    fun selectTakePassage(range: Selection, regionId: String?) {
        seek(range.start, reveal = true)
        if (range.length == 0L) {
            tab = ScopeTab.Selection
            selectedPassage = null
            draftRange = range
        } else chooseRange(range)
        selectedRetakeRegion = regionId
    }
    fun selectPointTake(region: TakeRegion) = selectTakePassage(Selection(region.start, region.end), region.id)
    fun openSavedSelection(scope: EffectScope, range: Selection, reveal: Boolean = false) {
        seek(range.start, reveal = reveal)
        tab = ScopeTab.Selection
        draftRange = null
        selectedRetakeRegion = null
        selectedPassage = scope
    }
    LaunchedEffect(capture.takeId, capture.overlayRetakeRange) {
        if (capture.projectId == id && capture.overlayRetakeRange != null && capture.takeId != null) {
            recordedVersion = capture.takeId
        }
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

    fun cutSelectedAudio(range: Selection) {
        clearSelection()
        updateEffect(onEdited = { edited ->
            remapView(edited)
            seek(layout.snapToSourceFrame(range.start), true)
        }) {
            model.repository.removeRange(id, range.start, range.end)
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

    fun switchTake(regionId: String, versionId: String, confirmedOverlaps: List<TakeRegion>) {
        val previous = regions.firstOrNull { it.id == regionId }
        updateEffect(onEdited = { edited ->
            remapView(edited)
            val next = TimelineLayout(edited.timeline.spans)
            val replacement = edited.takeRegions().firstOrNull { it.id == regionId }
            val mapped = if (previous != null && replacement != null &&
                (position in previous.start until previous.end || position == previous.start)
            ) {
                val sameAudio = layout.anchorAt(position)?.let(next::frameOf)?.takeIf { it in replacement.start until replacement.end }
                val offset = (position - previous.start).coerceAtMost((replacement.end - replacement.start - 1L).coerceAtLeast(0L))
                sameAudio ?: replacement.start + offset
            } else {
                next.mapFrame(layout, position)
            }
            cursor = mapped
            model.remember(id, mapped)
        }) { model.repository.selectTake(id, regionId, versionId, confirmedOverlaps) }
    }

    fun useTake(regionId: String, versionId: String) {
        val overlaps = book.crossingTakeRegions(regionId)
        if (overlaps.isEmpty()) switchTake(regionId, versionId, overlaps)
        else crossingSwitch = TakeSwitch(regionId, versionId, overlaps)
    }

    val currentSectionIndex = sections.sectionIndexAt(position)
    val currentSection = sections.getOrNull(currentSectionIndex)
    val sectionControls: @Composable () -> Unit = {
        ScopeList("Section list", sections.size, currentSectionIndex) { index ->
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
            IconButton(onClick = { model.stopPlayback(); onSettings() }) { Icon(Icons.Default.Settings, "Settings") }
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
                            playing?.estimatedLevel == true -> "Playing · estimated loudness"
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
                                IconButton(enabled = canEdit && total > 0 && currentSection?.frame != position,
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
                            canEdit = canEdit && !registeringTake && !enteringOverlay,
                            canPlay = !capture.isActive && !editingEffect && effectsRange.length > 0,
                            playLabel = when {
                                selectedRange != null -> "Play selection"
                                target != null -> "Play section"
                                else -> "Play"
                            },
                            onPlay = ::playPause,
                            onRecord = { if (selectedRange == null) record() else recordVersion(selectedRange) },
                            onCutSelection = { selectedRange?.let(::cutSelectedAudio) },
                            onOverlay = ::showOverlay,
                        )
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            itemVerticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = total > 0, role = Role.Button,
                                onClickLabel = "Go to time") { tool = Tool.GoTo }
                                .semantics { contentDescription = "Go to time" }.heightIn(min = 48.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(clock(position, true).dropLast(2), color = MeterInk,
                                    style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum", fontSize = 38.sp))
                                if (total > 0) Icon(Icons.Default.Edit, null, Modifier.size(16.dp), tint = MeterMuted)
                            }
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
                                selectedRetakeRegion = null
                                draftRange = range
                            }, onSelectionFinished = ::chooseRange,
                            onSavedSelection = { number ->
                                savedPassages.firstOrNull { markerNumbers[it.first] == number }?.let { (scope, range) ->
                                    openSavedSelection(scope, range, reveal = true)
                                }
                            },
                            takeMarkers = if (live == null) markers else emptyList(),
                            currentTakeIds = takesAtPlayhead.mapTo(mutableSetOf()) { it.region.id },
                            onPointTake = if (canEdit && !registeringTake && !enteringOverlay) ::selectPointTake else null)
                        if (live == null) {
                            TakesPanel(book, takesAtPlayhead, originalTakeRange, newestVersion, selectedRange,
                                cache, model, canEdit && !registeringTake,
                                onUse = ::useTake,
                                onAttach = ::attachSavedTake,
                                onDelete = { versionId, regionId ->
                                    updateEffect { model.repository.deleteRetake(id, versionId, regionId) }
                                }, onPointTake = ::selectPointTake)
                        }
                        if (inspecting) TextButton(onClick = { following = true; cursor = null }) { Text("Back to live", color = MeterInk) }
                    }
                }
                RecordingNotice(book, capture)
                if (live?.mode == CaptureMode.Append) TextButton(onClick = openPdf) { Text("Open PDF") }
            }
            if (live == null) item {
                EffectRack(book, effectScope, effectsRange, scopeLabel, canEdit, model,
                    onOpenAtPlayhead = {
                        if (playing != null) seek(position)
                        position
                    },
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
                                    openSavedSelection(scope, range)
                                }) {
                                    if (canEdit) IconButton(onClick = { scopeToDelete = scope }) {
                                        Glyph(R.drawable.ic_delete_project, "Delete saved selection ${range.timeLabel()}", tint = Muted, modifier = Modifier.size(17.dp))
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
            if (selectedRange != null && it !in selectedRange.start until selectedRange.end) clearSelection()
            seek(it, true)
            closeTool()
        }
        Tool.Overlay -> OverlayDialog(live != null, ::prepareOverlay, ::closeTool, model::report)
        null -> Unit
    }

    crossingSelection?.let { request ->
        CrossingSelectionDialog(request.conflict, book.takeGroups, request.action.nextStep, onDismiss = { crossingSelection = null }) { range, regionId ->
            crossingSelection = null
            selectTakePassage(range, regionId)
        }
    }
    crossingSwitch?.let { switch ->
        OverlappingTakeDialog(switch.overlaps, onDismiss = { crossingSwitch = null }) {
            crossingSwitch = null
            switchTake(switch.regionId, switch.versionId, switch.overlaps)
        }
    }

    scopeToDelete?.let { scope ->
        val section = scope.sectionId
        val kind = if (section == null) "selection" else "section"
        ConfirmDialog("Delete $kind?", "This removes the $kind and its effects. The recording is kept.", "Delete",
            onDismiss = { scopeToDelete = null }) {
            scopeToDelete = null
            if (section == null && selectedPassage == scope) {
                selectedPassage = null
                selectedRetakeRegion = null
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
        val sample = book.takes.find {
            it.id == sampleId && it.finished && !it.interrupted &&
                it.frameCount >= RecordingService.BACKGROUND_SAMPLE_FRAMES
        }
        var quality by remember(sample?.id) { mutableStateOf<RoomToneQuality?>(null) }
        LaunchedEffect(sample) {
            if (sample != null) quality = model.checkRoomTone(sample)
        }
        val ready = sample != null && quality != RoomToneQuality.UNAVAILABLE
        val checking = ready && quality == null
        val sampling = live?.takeIf { it.takeId == sampleId && it.mode == CaptureMode.RoomTone() }
        val waitingForSample = sampleId != null && capture.takeId == sampleId &&
            capture.phase == CapturePhase.Finished && capture.capturedFrames == RecordingService.BACKGROUND_SAMPLE_FRAMES && sample == null
        val busy = captureRequest != null || capture.isActive || waitingForSample || checking
        BackgroundSampleDialog(mode, sampling, ready, busy, checking, quality,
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

internal fun Selection.timeLabel() = if (start == end) clock(start, true) else "${clock(start, true)}–${clock(end, true)}"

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
    canEdit: Boolean,
    canPlay: Boolean,
    playLabel: String,
    onPlay: () -> Unit,
    onRecord: () -> Unit,
    onCutSelection: () -> Unit,
    onOverlay: () -> Unit,
) {
    val bar = Modifier.fillMaxWidth()
    if (live == null) {
        val hasSelection = selection != null
        val spacing = Arrangement.spacedBy(3.dp)
        Row(bar, horizontalArrangement = spacing, verticalAlignment = Alignment.CenterVertically) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = spacing, verticalArrangement = Arrangement.spacedBy(4.dp),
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
                RecordTransportButton(
                    hasSelection, canEdit, onRecord,
                    Modifier.clip(CircleShape).background(PanelRaised)
                        .background(if (hasSelection && canEdit) Accent.copy(alpha = .15f) else Color.Transparent),
                )
                if (selection != null && selection.length > 0L) {
                    val label = "Cut selected audio"
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                        tooltip = { PlainTooltip { Text(label) } },
                        state = rememberTooltipState(),
                    ) {
                        TransportIcon(R.drawable.ic_cut_audio, label, canEdit, onCutSelection)
                    }
                }
            }
            TooltipBox(
                positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                tooltip = { PlainTooltip { Text("Show overlay") } },
                state = rememberTooltipState(),
            ) {
                FilledTonalIconButton(
                    onClick = onOverlay, enabled = canEdit,
                    modifier = Modifier.size(TransportButtonSize),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = PanelRaised, contentColor = Paper,
                    ),
                ) {
                    Glyph(R.drawable.ic_floating_controls, "Floating recording controls", modifier = Modifier.size(TransportIconSize))
                }
            }
        }
    } else LiveTransport(live, inspecting, bar, onOverlay)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecordTransportButton(
    forSelection: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = if (forSelection) "Record take for selection" else "Record at end"
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        Box(modifier.size(TransportButtonSize).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
            val dot = if (enabled) RecordingRed else Paper.copy(alpha = .38f)
            SelectionTransportGlyph(forSelection, tint = if (enabled) Paper else Muted) {
                Box(Modifier.size(TransportRecordDotSize).background(dot, CircleShape))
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
private fun SelectionTransportGlyph(selected: Boolean, tint: Color = LocalContentColor.current, glyph: @Composable () -> Unit) {
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        if (selected) Glyph(R.drawable.ic_selection_brackets, tint = tint, modifier = Modifier.fillMaxSize())
        glyph()
    }
}

@Composable
internal fun TransportIcon(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(TransportButtonSize)) {
        Icon(painterResource(icon), label, Modifier.size(TransportIconSize))
    }
}

package dev.narratr.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.R
import dev.narratr.data.MarkerKind
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.export.ExportDestination
import dev.narratr.export.wholeBookMp3Name
import dev.narratr.recording.CaptureState
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private enum class Tool { GoTo, Range, Tempo, Retake, Cleanup, Section, Flag, Export }

private val SelectionSaver = Saver<Selection?, LongArray>(
    save = { selection -> selection?.let { longArrayOf(it.start, it.end) } },
    restore = { Selection(it[0], it[1]) },
)

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun Editor(
    book: ProjectSnapshot,
    capture: CaptureState,
    model: StudioModel,
    onBack: () -> Unit,
    onDrive: () -> Unit,
    snackbarHostState: SnackbarHostState,
) {
    val id = book.id
    val total = book.durationFrames
    val timeline = book.timeline
    val active by model.listening.collectAsStateWithLifecycle()
    val activeExport by model.exporting.collectAsStateWithLifecycle()
    val exporting = activeExport?.takeIf { it.projectId == id }
    val playing = active?.takeIf { it.projectId == id && !it.preview }
    var listenCleaned by rememberSaveable(id) { mutableStateOf(true) }
    var scrubFrame by remember { mutableStateOf<Long?>(null) }
    var resumeFrame by remember { mutableStateOf<Long?>(null) }
    var followPlayback by remember { mutableStateOf(true) }
    var pendingSeek by remember(timeline.spans) { mutableStateOf<Long?>(null) }
    val position = (scrubFrame ?: playing?.frame ?: pendingSeek ?: timeline.listeningFrame).coerceIn(0L, total)
    var projectMenu by remember { mutableStateOf(false) }
    var selecting by rememberSaveable(timeline.spans) { mutableStateOf(false) }
    var showFlags by rememberSaveable { mutableStateOf(false) }
    var tool by rememberSaveable { mutableStateOf<Tool?>(null) }
    var sectionToEdit by remember { mutableStateOf<Section?>(null) }
    val screenScope = rememberCoroutineScope()
    var removalNotice by remember { mutableStateOf<Job?>(null) }
    var selection by rememberSaveable(timeline.spans, stateSaver = SelectionSaver) { mutableStateOf(null) }
    var zoom by rememberSaveable { mutableLongStateOf(24L * SAMPLE_RATE) }
    val viewport = minOf(zoom, total)
    val maximumStart = (total - viewport).coerceAtLeast(0L)
    var viewportStart by rememberSaveable { mutableLongStateOf((position - viewport / 2).coerceIn(0L, maximumStart)) }
    val start = viewportStart.coerceIn(0L, maximumStart)
    val window = TimelineWindow(start, viewport)
    val end = window.end
    val cachedWaveform = remember { WaveformCache(model.renderer) }
    val canEdit = !capture.isActive && exporting == null
    val savedRetake = remember(book.takes, timeline.spans, book.undo) { book.savedRetakeRange() }
    val recordingLauncher = rememberCaptureLauncher(id, model)
    val startRecording = recordingLauncher.start
    val wholeFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mpeg")) { uri ->
        model.finishExportSelection(id, uri?.let { ExportDestination.WholeBook(it) })
    }
    val sectionFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        model.finishExportSelection(id, uri?.let { ExportDestination.Sections(it) })
    }

    // A transport tap can arrive before Room publishes the preceding seek.
    fun saveSeek(target: Long) {
        pendingSeek = target
        model.remember(id, target) { if (pendingSeek == target) pendingSeek = null }
    }

    LaunchedEffect(timeline.listeningFrame, pendingSeek, playing != null) {
        if (timeline.listeningFrame == pendingSeek || playing != null) pendingSeek = null
    }

    fun seek(frame: Long, reveal: Boolean = false) {
        model.stopPlayback()
        val target = frame.coerceIn(0L, total)
        if (reveal && target !in start..end) {
            viewportStart = (target - viewport / 2).coerceIn(0L, maximumStart)
        }
        saveSeek(target)
    }

    fun setWindow(value: TimelineWindow) {
        followPlayback = position in value.start..value.end
        zoom = value.length
        viewportStart = value.start
    }

    fun changeZoom(scale: Float) {
        val anchor = if (position in start..end && viewport > 0) {
            ((position - start).toDouble() / viewport).toFloat()
        } else 0.5f
        setWindow(window.transform(total, anchor, anchor, scale))
    }

    fun scrub(frame: Long) {
        if (scrubFrame == null) {
            resumeFrame = model.listening.value?.takeIf { it.projectId == id && !it.preview }?.frame
            if (resumeFrame != null) model.stopPlayback()
        }
        scrubFrame = frame
    }

    fun finishScrub(commit: Boolean) {
        val target = if (commit) scrubFrame else resumeFrame
        if (target != null) {
            if (commit) {
                followPlayback = true
                saveSeek(target)
            }
            if (resumeFrame != null && target < total && !capture.isActive) {
                model.play(book, target, total, listenCleaned, false)
            }
        }
        scrubFrame = null
        resumeFrame = null
    }

    LaunchedEffect(playing?.frame, viewport, maximumStart) {
        val frame = playing?.frame ?: return@LaunchedEffect
        if (followPlayback && scrubFrame == null && frame !in start..end) {
            viewportStart = (frame - viewport / 8).coerceIn(0L, maximumStart)
        }
    }
    fun removeMarker(kind: MarkerKind, markerId: String, label: String) {
        model.action {
            val undoIndex = when (kind) {
                MarkerKind.Section -> model.repository.removeSection(id, markerId)
                MarkerKind.Flag -> model.repository.removeFlag(id, markerId)
            }.undo.lastIndex
            removalNotice?.cancel()
            removalNotice = screenScope.launch {
                val noun = if (kind == MarkerKind.Section) "Section" else "Flag"
                val result = snackbarHostState.showSnackbar(
                    message = "$noun removed · $label", actionLabel = "Undo",
                    withDismissAction = true, duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    model.action { model.repository.restoreRemovedMarker(id, kind, markerId, undoIndex) }
                }
            }
        }
    }

    val showCleanupChoice = timeline.cleanup.enabled && total > 0L && !capture.isActive
    val cleanupSelector: @Composable () -> Unit = {
        CleanupPlaybackSelector(playing?.cleaned ?: listenCleaned) { cleaned ->
            listenCleaned = cleaned
            model.switchCleanup(id, cleaned, preview = false)
        }
    }
    val timelinePanel: @Composable (Boolean) -> Unit = { inlineCleanupChoice ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (total > 0) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.Center) {
                            TextButton(
                                onClick = { tool = Tool.GoTo },
                                modifier = Modifier.semantics {
                                    contentDescription = "Go to time, ${clock(position, true)} of ${clock(total)}"
                                },
                            ) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(clock(position, true), fontFamily = FontFamily.Monospace,
                                            style = MaterialTheme.typography.titleLarge)
                                        Icon(painterResource(R.drawable.studio_edit), null, Modifier.size(16.dp))
                                    }
                                    Text("of ${clock(total)}", color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            Row {
                                IconButton(enabled = viewport < minOf(total, 300L * SAMPLE_RATE),
                                    onClick = { changeZoom(.5f) }) {
                                    Icon(painterResource(R.drawable.studio_zoom_out), "Zoom out")
                                }
                                IconButton(enabled = viewport > SAMPLE_RATE / 4, onClick = { changeZoom(2f) }) {
                                    Icon(painterResource(R.drawable.studio_zoom_in), "Zoom in")
                                }
                            }
                        }
                    }
                    Waveform(
                        book, cachedWaveform, window, position, selection, selecting && canEdit,
                        onScrub = ::scrub,
                        onScrubEnd = ::finishScrub,
                        onSelect = { range ->
                            if (playing != null) model.stopPlayback()
                            selection = range.takeIf { it.length > 0 }
                        },
                        onTransform = ::setWindow,
                        onSeekTo = { target ->
                            scrub(target)
                            if (target !in start..end) viewportStart = (target - viewport / 2).coerceIn(0L, maximumStart)
                            finishScrub(true)
                        },
                        onGoToTime = { tool = Tool.GoTo },
                    )
                    if (total > 0) {
                        if (maximumStart > 0) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Slider(
                                    value = (position.toDouble() / total).toFloat(),
                                    onValueChange = {
                                        val target = (it.toDouble() * total).roundToLong()
                                        scrub(target)
                                        viewportStart = (target - viewport / 2).coerceIn(0L, maximumStart)
                                    },
                                    onValueChangeFinished = { finishScrub(true) },
                                    modifier = Modifier.semantics {
                                        contentDescription = "Seek through audiobook"
                                        stateDescription = "${clock(position, true)} of ${clock(total)}"
                                    },
                                )
                            }
                        }
                        Text(when {
                            selecting && canEdit -> "Drag across the passage to select it"
                            maximumStart > 0 -> "Drag to scrub · Move two fingers to pan or zoom"
                            else -> "Drag to scrub · Pinch to zoom"
                        }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    RecordingDetails(book, capture, model, onReviewRecovered = { seek(it, true) })
                    if (total > 0 && !capture.isActive) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 3.dp))
                        if (inlineCleanupChoice) cleanupSelector()
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.Center) {
                            FilterChip(selected = selecting, enabled = canEdit, onClick = {
                                selecting = !selecting
                                if (!selecting) selection = null
                            }, label = { Text("Select range") })
                            if (playing != null && canEdit) {
                                TextButton(onClick = {
                                    model.action {
                                        model.repository.addFlag(id, "Review ${timeline.flags.size + 1}", position)
                                        model.report("Flag added at ${clock(position, true)}.")
                                    }
                                }) { Text("Flag playhead") }
                            }
                            if (selecting) {
                                TextButton(onClick = { tool = Tool.Range }, enabled = canEdit) { Text("Enter times") }
                            } else {
                                TextButton(enabled = canEdit, onClick = {
                                    if (playing != null) seek(position)
                                    tool = Tool.Cleanup
                                }) { Text("Audio cleanup") }
                            }
                        }
                    }
                    selection?.let { selected ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text("${clock(selected.start, true)} – ${clock(selected.end, true)}",
                            color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(enabled = canEdit, onClick = { tool = Tool.Tempo }) { Text("Tempo") }
                            OutlinedButton(enabled = canEdit, onClick = { tool = Tool.Retake }) { Text("Retake") }
                            TextButton(onClick = { selection = null }) { Text("Clear") }
                        }
                    }
                }
            }
            exporting?.let { status -> ExportProgress(status, onCancel = { model.cancelExport(id) }) }
        }
    }

    val markers: LazyListScope.() -> Unit = {
        if (total > 0) {
            stickyHeader(key = "marker-tabs") {
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface),
                    verticalAlignment = Alignment.CenterVertically) {
                    SecondaryTabRow(selectedTabIndex = if (showFlags) 1 else 0, modifier = Modifier.weight(1f)) {
                        Tab(selected = !showFlags, onClick = { showFlags = false },
                            modifier = Modifier.semantics { stateDescription = if (timeline.sections.size == 1) "1 section" else "${timeline.sections.size} sections" },
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            text = { Text("Sections") })
                        Tab(selected = showFlags, onClick = { showFlags = true },
                            modifier = Modifier.semantics { stateDescription = if (timeline.flags.size == 1) "1 flag" else "${timeline.flags.size} flags" },
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            text = { Text("Flags") })
                    }
                    IconButton(enabled = canEdit, onClick = { tool = if (showFlags) Tool.Flag else Tool.Section }) {
                        Icon(painterResource(R.drawable.studio_add), if (showFlags) "Add flag" else "Add section")
                    }
                }
            }
            if (showFlags) {
                if (timeline.flags.isEmpty()) item {
                    Text("No review flags", color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
                }
                items(timeline.flags, key = { "flag-${it.id}" }) { flag ->
                    MarkerRow(flag.label, flag.frame, { seek(flag.frame, true) }, "Remove", canEdit) {
                        removeMarker(MarkerKind.Flag, flag.id, flag.label)
                    }
                }
            } else {
                items(timeline.sections, key = { "section-${it.id}" }) { section ->
                    MarkerRow(section.title, section.frame, { seek(section.frame, true) }, "Edit", canEdit) {
                        sectionToEdit = section
                    }
                }
            }
        }
    }

    val timelineList = rememberLazyListState()
    val clockHeight = with(LocalDensity.current) { 64.dp.roundToPx() }
    val timelineScrolled by remember(timelineList, clockHeight) {
        derivedStateOf { timelineList.firstVisibleItemIndex > 0 || timelineList.firstVisibleItemScrollOffset > clockHeight }
    }
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.widthIn(max = 1200.dp).fillMaxSize()) {
        val dualPane = total > 0L && maxWidth / fontScale >= 640.dp &&
            (maxWidth >= 840.dp || maxWidth > maxHeight * 1.4f)
        val transportLimit = maxHeight * .42f
        val inlineCleanupChoice = showCleanupChoice && transportLimit < (120 + 36 * fontScale).dp
        Column(Modifier.fillMaxSize()) {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.studio_back), "Back to audiobooks")
                    }
                },
                title = {
                    Text(book.title, modifier = Modifier.semantics { heading() },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontFamily = FontFamily.Serif, style = MaterialTheme.typography.headlineSmall)
                },
                actions = {
                    Box {
                        IconButton(onClick = { projectMenu = true }) {
                            Icon(painterResource(R.drawable.studio_more), "Project actions")
                        }
                        DropdownMenu(expanded = projectMenu, onDismissRequest = { projectMenu = false }) {
                            DropdownMenuItem(text = { Text("Go to time") }, enabled = total > 0, onClick = {
                                projectMenu = false
                                tool = Tool.GoTo
                            })
                            if (savedRetake != null) {
                                DropdownMenuItem(text = { Text("Resume saved retake") }, enabled = canEdit, onClick = {
                                    projectMenu = false
                                    seek(savedRetake.start, true)
                                    selecting = true
                                    selection = savedRetake
                                    tool = Tool.Retake
                                })
                            }
                            DropdownMenuItem(text = { Text("Undo last edit") }, enabled = canEdit && book.undo.isNotEmpty(),
                                onClick = {
                                    projectMenu = false
                                    model.stopPlayback()
                                    model.action { model.repository.undo(id) }
                                })
                            DropdownMenuItem(text = { Text("Export MP3") }, enabled = canEdit && activeExport == null && total > 0,
                                onClick = {
                                    projectMenu = false
                                    tool = Tool.Export
                                })
                            DropdownMenuItem(text = { Text("Backups") }, onClick = {
                                projectMenu = false
                                onDrive()
                            })
                            FloatingControlsMenuItem(model) { projectMenu = false }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                windowInsets = WindowInsets(0),
            )
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (dualPane) {
                    Row(Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        LazyColumn(state = timelineList, modifier = Modifier.weight(3f),
                            contentPadding = PaddingValues(vertical = 8.dp)) { item { timelinePanel(inlineCleanupChoice) } }
                        LazyColumn(modifier = Modifier.weight(2f), contentPadding = PaddingValues(vertical = 8.dp), content = markers)
                    }
                } else {
                    LazyColumn(
                        state = timelineList,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                    ) {
                        item(key = "timeline") { Column(Modifier.padding(bottom = 12.dp)) { timelinePanel(inlineCleanupChoice) } }
                        markers()
                    }
                }
                SnackbarHost(snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter))
            }
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = transportLimit).verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (timelineScrolled && total > 0L && !capture.isActive) {
                        Text("${clock(position)} of ${clock(total)}", style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    RecordingTools(book, capture, model, exporting == null, playing != null, onPlay = {
                        if (playing != null) model.stopPlayback()
                        else {
                            followPlayback = true
                            model.play(book, if (position == total) 0 else position, total, listenCleaned, false)
                        }
                    }, onStart = startRecording)
                    if (showCleanupChoice && !inlineCleanupChoice) cleanupSelector()
                }
            }
        }
    }

    fun closeTool() {
        if (active?.preview == true) model.stopPlayback()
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
        Tool.Tempo -> selection?.let { selected ->
            TempoDialog(book, selected, model, ::closeTool) {
                selection = null
                closeTool()
            }
        }
        Tool.Retake -> selection?.let { selected ->
            RetakeDialog(book, selected, capture, model, startRecording, ::closeTool) {
                selection = null
                closeTool()
            }
        }
        Tool.Cleanup -> CleanupDialog(book, position, capture, model, startRecording, ::closeTool)
        Tool.Section -> SectionEntryDialog(position, total, ::closeTool,
            occupiedFrames = timeline.sections.mapTo(mutableSetOf()) { it.frame }) { title, frame ->
            model.action { model.repository.addSection(id, title, frame) }
            closeTool()
        }
        Tool.Flag -> FlagDialog(position, timeline.flags.size + 1, ::closeTool) { label, frame ->
            model.action { model.repository.addFlag(id, label, frame) }
            closeTool()
        }
        Tool.Export -> ExportDialog(::closeTool, wholeBook = {
            closeTool()
            model.prepareExport(book)
            wholeFile.launch(wholeBookMp3Name(book.title))
        }, sections = {
            closeTool()
            model.prepareExport(book)
            sectionFolder.launch(null)
        })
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
                        removeMarker(MarkerKind.Section, section.id, section.title)
                    }) { Text("Remove section") }
                }
            },
        ) { title ->
            sectionToEdit = null
            model.action { model.repository.renameSection(id, section.id, title) }
        }
    }
    recordingLauncher.permissionDialog()
}

@Composable
private fun MarkerRow(
    title: String,
    frame: Long,
    onSeek: () -> Unit,
    action: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable(onClickLabel = "Go to ${clock(frame)}", onClick = onSeek),
        headlineContent = { Text(title, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(clock(frame, true), fontFamily = FontFamily.Monospace) },
        trailingContent = {
            TextButton(enabled = actionEnabled, onClick = onAction,
                modifier = Modifier.semantics { contentDescription = "$action $title" }) { Text(action) }
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
    )
}

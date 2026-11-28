package dev.narratr.ui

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import dev.narratr.R
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.key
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.ReviewFlag
import dev.narratr.data.Section
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService

private enum class Tool { GoTo, Range, Tempo, Retake, Cleanup, Section, Flag, Export }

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
    val displayBook = if (separateTake) remember(id) { ProjectSnapshot(id, book.title) } else book
    val timeline = displayBook.timeline
    val total = maxOf(remember(timeline.spans) { timeline.durationFrames }, live?.positionFrames ?: 0)
    val sections = remember(timeline.sections, live?.sections) {
        (timeline.sections + live?.sections.orEmpty()).distinctBy { it.id }
    }
    val active by model.listening.collectAsStateWithLifecycle()
    val exporting by model.exporting.collectAsStateWithLifecycle()
    val playing = active?.takeIf { it.projectId == id && !it.preview }
    var tool by rememberSaveable { mutableStateOf<Tool?>(null) }
    var sectionToEdit by remember { mutableStateOf<Section?>(null) }
    var flagToRemove by remember { mutableStateOf<ReviewFlag?>(null) }
    var selection by rememberSaveable(book.timeline.spans, stateSaver = SelectionSaver) { mutableStateOf(null) }
    var zoom by rememberSaveable { mutableLongStateOf(DEFAULT_WINDOW) }
    var cursor by key(id, live?.takeId) { rememberSaveable(timeline.spans) { mutableStateOf<Long?>(null) } }
    var following by key(id, live?.takeId) { rememberSaveable { mutableStateOf(true) } }
    val inspecting = live != null && !following
    val position = (if (live != null && following) total else playing?.frame ?: cursor ?: timeline.listeningFrame)
        .coerceIn(0L, total)
    val width = if (live != null || total == 0L) zoom else minOf(zoom, total)
    var left by rememberSaveable { mutableLongStateOf((position - width / 2).coerceAtLeast(0)) }
    val start = if (live != null && following) (total - width * 4 / 5).coerceAtLeast(0)
        else left.coerceIn(0L, if (live == null) (total - width).coerceAtLeast(0) else total)
    val window = WaveWindow(start, width)
    val cache = remember { WaveformCache(model.renderer) }
    val canEdit = !capture.isActive && exporting == null
    val (startRecording, captureRequest) = rememberCaptureLauncher(id, model)
    val openPdf = rememberOpenPdf(model)
    var menu by remember { mutableStateOf(false) }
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
    LaunchedEffect(playing != null) {
        if (playing != null) cursor = null
    }
    val frameOutsideWindow = playing?.frame?.takeIf { it !in start..window.end }
    LaunchedEffect(frameOutsideWindow) {
        frameOutsideWindow?.let { left = (it - width / 8).coerceAtLeast(0) }
    }
    val currentSection = sections.lastOrNull { it.frame <= position }
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Audiobooks", tint = Accent) }
            Text(book.title, Modifier.weight(1f).padding(vertical = 8.dp), color = Paper,
                style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Project tools") }
                DropdownMenu(menu, { menu = false }) {
                    fun choose(next: Tool) {
                        menu = false
                        tool = next
                    }
                    if (total > 0) {
                        MenuAction("Go to time") { choose(Tool.GoTo) }
                        if (canEdit) {
                            MenuAction("Set range") { choose(Tool.Range) }
                            MenuAction("Add review flag") { choose(Tool.Flag) }
                            MenuAction("Audio cleanup") { choose(Tool.Cleanup) }
                            MenuAction("Export MP3") { choose(Tool.Export) }
                        }
                    }
                    if (canEdit && book.undo.isNotEmpty()) MenuAction("Undo last edit") {
                        menu = false
                        model.stopPlayback()
                        model.action { model.repository.undo(id) }
                    }
                    RecordingMenuItems(book, capture, model, { menu = false }, openPdf)
                    MenuAction("Drive backup") {
                        menu = false
                        onDrive()
                    }
                }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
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
                                playing != null -> "Playing"
                                total == 0L -> "Ready to record"
                                else -> "Playhead"
                            }
                            Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                Box(Modifier.size(8.dp).background(if (live?.phase == CapturePhase.Recording) MeterLive else MeterMuted, CircleShape))
                                Text(status, color = MeterMuted, style = MaterialTheme.typography.labelLarge)
                                Spacer(Modifier.weight(1f))
                                if (inspecting) TextButton(onClick = { following = true; cursor = null }) {
                                    Text("Back to live")
                                }
                            }
                            Text(clock(position, true).dropLast(2), color = MeterInk,
                                style = MaterialTheme.typography.displaySmall.copy(fontSize = 44.sp, lineHeight = 50.sp,
                                    fontFeatureSettings = "tnum", letterSpacing = (-2).sp),
                                modifier = Modifier.padding(bottom = 10.dp))
                            Waveform(displayBook, cache, window, total, position, live, sections, live != null && following,
                                selection = selection.takeUnless { separateTake },
                                onScrub = ::scrub,
                                onSeek = { seek(it, true) },
                                onWindow = { next ->
                                    if (live != null && following) cursor = position
                                    following = false
                                    zoom = next.length
                                    left = next.start
                                },
                                onSelect = if (!canEdit) null else { range ->
                                    if (playing != null) model.stopPlayback()
                                    selection = range
                                })
                            if (canEdit) selection?.let {
                                FlowRow(verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { tool = Tool.Range }) { Text("${clock(it.start)}–${clock(it.end)}") }
                                    TextButton(onClick = { tool = Tool.Tempo }) { Text("Tempo") }
                                    TextButton(onClick = { tool = Tool.Retake }) { Text("Retake") }
                                    IconButton(onClick = { selection = null }) { Icon(Icons.Default.Close, "Clear range") }
                                }
                            }
                        }
                    }
                }
                RecordingNotice(book, capture)
                if (capture.isActive && live == null) Text("Recording in another audiobook", color = Muted)
                exporting?.let { status ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Text(status.label, Modifier.weight(1f))
                        TextButton(onClick = model::cancelExport) { Text("Cancel") }
                    }
                    status.fraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                }
            }
            if (!separateTake) item {
                Row(Modifier.fillMaxWidth().padding(top = 16.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Sections", style = MaterialTheme.typography.titleLarge)
                    Text(sections.size.toString(), Modifier.padding(start = 8.dp), color = Muted,
                        style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.weight(1f))
                    if (canEdit && total > 0) IconButton(onClick = { tool = Tool.Section }) {
                        Icon(Icons.Default.Add, "Add section")
                    }
                }
            }
            items(if (live == null) sections else sections.asReversed(), key = { "section-${it.id}" }) { section ->
                MarkerRow(section.title, section.frame, section.id == currentSection?.id, { seek(section.frame, true) },
                    "Edit ${section.title}", false, if (canEdit) ({ sectionToEdit = section }) else null)
            }
            if (timeline.flags.isNotEmpty()) {
                item { Text("Review flags", Modifier.padding(top = 18.dp, bottom = 4.dp), style = MaterialTheme.typography.titleLarge) }
                items(timeline.flags, key = { "flag-${it.id}" }) { flag ->
                    MarkerRow(flag.label, flag.frame, false, { seek(flag.frame, true) },
                        "Remove ${flag.label}", true, if (canEdit) ({ flagToRemove = flag }) else null)
                }
            }
        }
        HorizontalDivider(color = FineLine)
        RecorderTransport(
            live, inspecting = inspecting, hasAudio = total > 0, playing = playing != null, canRecord = canEdit, canPlay = !capture.isActive,
            onPlay = {
                if (playing != null) model.stopPlayback()
                else model.play(book, if (position == total) 0 else position, total, true, false)
            },
            onRecord = {
                selection = null
                startRecording(CaptureMode.Append)
            },
        )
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
            RetakeDialog(book, selected, capture, captureRequest == CaptureMode.Retake, model, startRecording, ::closeTool) {
                selection = null
                closeTool()
            }
        }
        Tool.Cleanup -> CleanupDialog(book, position, model, startRecording, ::closeTool)
        Tool.Section -> SectionEntryDialog(position, total, ::closeTool) { title, frame ->
            model.action { model.repository.addSection(id, title, frame) }
            closeTool()
        }
        Tool.Flag -> FlagDialog(position, timeline.flags.size + 1, ::closeTool) { label, frame ->
            model.action { model.repository.addFlag(id, label, frame) }
            closeTool()
        }
        Tool.Export -> ExportDialog(::closeTool, wholeBook = {
            closeTool()
            onExport(book, false)
        }, sections = {
            closeTool()
            onExport(book, true)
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
                        model.action { model.repository.removeSection(id, section.id) }
                    }) { Text("Remove section") }
                }
            },
        ) { title ->
            sectionToEdit = null
            model.action { model.repository.renameSection(id, section.id, title) }
        }
    }

    flagToRemove?.let { flag ->
        ConfirmDialog("Remove review flag?", flag.label, "Remove", { flagToRemove = null }) {
            flagToRemove = null
            model.action { model.repository.removeFlag(id, flag.id) }
        }
    }
}

@Composable
private fun MenuAction(label: String, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, onClick = onClick)
}

@Composable
private fun MarkerRow(title: String, frame: Long, current: Boolean, onSeek: () -> Unit, action: String, isFlag: Boolean, onAction: (() -> Unit)?) {
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(if (current) PanelRaised else Background),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).semantics { if (!isFlag) selected = current }
            .clickable(onClickLabel = "Go to ${clock(frame)}", onClick = onSeek)
            .heightIn(min = 54.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(18.dp).background(
                if (isFlag) RecordingRed else if (current) Accent else FineLine, CircleShape))
            Text(title, Modifier.weight(1f), color = if (current) Accent else Paper, maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(clock(frame), color = Muted, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
        }
        if (onAction != null) IconButton(onClick = onAction) {
            Icon(if (isFlag) Icons.Default.Close else Icons.Default.Edit, action, tint = Muted, modifier = Modifier.size(17.dp))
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
    canRecord: Boolean,
    canPlay: Boolean,
    onPlay: () -> Unit,
    onRecord: () -> Unit,
) {
    val context = LocalContext.current
    val recordable = live?.phase == CapturePhase.Recording || live?.phase == CapturePhase.Paused
    FlowRow(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                if (paused) "Resume" else "Pause", recordable) { RecordingService.command(context, CaptureCommand.PauseResume) }
            TextButton(onClick = { RecordingService.command(context, CaptureCommand.Finish) },
                enabled = recordable, modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = RecordingRed)) {
                Icon(painterResource(R.drawable.overlay_finish), null, Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("Finish")
            }
        } else {
            if (hasAudio) TransportIcon(if (playing) R.drawable.overlay_pause else R.drawable.overlay_resume,
                if (playing) "Pause" else "Play", canPlay, onPlay)
            Button(onClick = onRecord, enabled = canRecord, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = RecordingRed, contentColor = Background)) {
                Box(Modifier.size(12.dp).background(Background, CircleShape))
                Spacer(Modifier.width(9.dp))
                Text("Record")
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

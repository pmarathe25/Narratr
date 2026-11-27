package dev.narratr.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.ReviewFlag
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.export.ExportDestination
import dev.narratr.export.wholeBookMp3Name
import dev.narratr.recording.CaptureState
import kotlin.math.roundToLong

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
) {
    val id = book.id
    val total = book.durationFrames
    val timeline = book.timeline
    val active by model.listening.collectAsStateWithLifecycle()
    val exporting by model.exporting.collectAsStateWithLifecycle()
    val playing = active?.takeIf { it.projectId == id && !it.preview }
    val position = (playing?.frame ?: timeline.listeningFrame).coerceIn(0L, total)
    var tool by rememberSaveable { mutableStateOf<Tool?>(null) }
    var sectionToEdit by remember { mutableStateOf<Section?>(null) }
    var flagToRemove by remember { mutableStateOf<ReviewFlag?>(null) }
    var selection by rememberSaveable(timeline.spans, stateSaver = SelectionSaver) { mutableStateOf(null) }
    var zoom by rememberSaveable { mutableLongStateOf(24L * SAMPLE_RATE) }
    val viewport = minOf(zoom, total)
    val maximumStart = (total - viewport).coerceAtLeast(0L)
    var viewportStart by rememberSaveable { mutableLongStateOf((position - viewport / 2).coerceIn(0L, maximumStart)) }
    val start = viewportStart.coerceIn(0L, maximumStart)
    val end = start + viewport
    val cachedWaveform = remember { WaveformCache(model.renderer) }
    val canEdit = !capture.isActive && exporting == null
    val startRecording = rememberCaptureLauncher(id, model)
    val wholeFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mpeg")) { uri ->
        model.finishExportSelection(id, uri?.let { ExportDestination.WholeBook(it) })
    }
    val sectionFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        model.finishExportSelection(id, uri?.let { ExportDestination.Sections(it) })
    }

    fun seek(frame: Long, reveal: Boolean = false) {
        model.stopPlayback()
        val target = frame.coerceIn(0L, total)
        if (reveal && target !in start..end) {
            viewportStart = (target - viewport / 2).coerceIn(0L, maximumStart)
        }
        model.remember(id, target)
    }

    fun changeZoom(next: Long) {
        val center = if (position in start..end) position else start + viewport / 2
        zoom = next
        val newViewport = minOf(total, next)
        viewportStart = (center - newViewport / 2).coerceIn(0L, total - newViewport)
    }

    LaunchedEffect(playing?.frame, viewport, maximumStart) {
        val frame = playing?.frame ?: return@LaunchedEffect
        if (frame < start || frame > end) {
            viewportStart = (frame - viewport / 8).coerceIn(0L, maximumStart)
        }
    }
    LazyColumn(
        Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        item {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalArrangement = Arrangement.Center,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(onClick = onBack) { Text("‹ Audiobooks") }
                Row {
                    TextButton(onClick = onDrive) { Text("Drive backup") }
                    TextButton(onClick = { tool = Tool.Export }, enabled = canEdit && total > 0) { Text("Export") }
                }
            }
            Text(
                book.title,
                style = MaterialTheme.typography.headlineLarge,
                fontFamily = FontFamily.Serif,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item {
            Surface(shape = RoundedCornerShape(20.dp), color = Panel) {
                Column(
                    Modifier.fillMaxWidth().padding(13.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Timeline", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${clock(position, true)} / ${clock(total)}",
                            color = Accent,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Waveform(book, cachedWaveform, start, end, position, selection, { seek(it) }) { range ->
                        if (range.length > 0) {
                            if (playing != null) model.stopPlayback()
                            selection = range
                        }
                    }
                    if (total > 0) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            TextButton(enabled = start > 0, onClick = {
                                viewportStart = (start - viewport * 3 / 4).coerceAtLeast(0L)
                            }) { Text("‹ Earlier") }
                            TextButton(enabled = start < maximumStart, onClick = {
                                viewportStart = (start + viewport * 3 / 4).coerceAtMost(maximumStart)
                            }) { Text("Later ›") }
                            TextButton(enabled = zoom > SAMPLE_RATE, onClick = {
                                changeZoom((zoom / 2).coerceAtLeast(SAMPLE_RATE.toLong()))
                            }) { Text("Zoom +") }
                            TextButton(enabled = viewport < total && zoom < 300L * SAMPLE_RATE, onClick = {
                                changeZoom((zoom * 2).coerceAtMost(300L * SAMPLE_RATE))
                            }) { Text("Zoom −") }
                        }
                        if (maximumStart > 0) {
                            var scrub by remember { mutableStateOf<Float?>(null) }
                            Slider(
                                value = scrub ?: (start.toDouble() / maximumStart).toFloat(),
                                onValueChange = { scrub = it },
                                onValueChangeFinished = {
                                    scrub?.let { viewportStart = (it.toDouble() * maximumStart).roundToLong() }
                                    scrub = null
                                },
                                modifier = Modifier.padding(horizontal = 4.dp)
                                    .semantics { contentDescription = "Waveform window position" },
                            )
                            scrub?.let {
                                Text("Window starts at ${clock((it.toDouble() * maximumStart).roundToLong())}", color = Muted)
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Button(
                                enabled = !capture.isActive,
                                onClick = {
                                    if (playing != null) model.stopPlayback()
                                    else model.play(book, if (position == total) 0 else position, total, true, false)
                                },
                            ) { Text(if (playing == null) "Play" else "Pause") }
                            TextButton(onClick = { tool = Tool.GoTo }) { Text("Go to time") }
                            TextButton(onClick = { tool = Tool.Range }, enabled = canEdit) { Text("Set range") }
                            TextButton(
                                enabled = canEdit,
                                onClick = {
                                    model.action {
                                        model.repository.addFlag(id, "Review ${timeline.flags.size + 1}", position)
                                        model.report("Flag added at ${clock(position, true)}.")
                                    }
                                },
                            ) { Text("Flag playhead") }
                            TextButton(
                                enabled = canEdit && book.undo.isNotEmpty(),
                                onClick = {
                                    model.stopPlayback()
                                    model.action { model.repository.undo(id) }
                                },
                            ) { Text("Undo") }
                        }
                    }
                    selection?.let { selected ->
                        HorizontalDivider(color = FineLine)
                        Text(
                            "${clock(selected.start, true)}–${clock(selected.end, true)}  ·  ${elapsed(selected.length)}",
                            modifier = Modifier.padding(top = 5.dp),
                            color = Accent,
                            style = MaterialTheme.typography.labelLarge,
                            fontFamily = FontFamily.Monospace,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = canEdit, onClick = { tool = Tool.Tempo }) { Text("Tempo") }
                            OutlinedButton(enabled = canEdit, onClick = { tool = Tool.Retake }) { Text("Retake") }
                            TextButton(onClick = { selection = null }) { Text("Clear range") }
                        }
                    }
                }
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(Modifier.weight(1f)) {
                    RecordingTools(book, capture, model, startRecording)
                }
                if (total > 0) {
                    TextButton(enabled = canEdit, onClick = { tool = Tool.Cleanup }) { Text("Cleanup") }
                }
            }
            exporting?.let { status ->
                Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(status.label, color = Accent)
                    val fraction = status.fraction
                    if (fraction == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    }
                    TextButton(onClick = model::cancelExport) { Text("Cancel export") }
                }
            }
        }
        item {
            MarkerHeading("Sections", "Add section", canEdit && total > 0) { tool = Tool.Section }
        }
        items(timeline.sections, key = { "section-${it.id}" }) { section ->
            MarkerRow(section.title, section.frame, MarkerBlue, { seek(section.frame, true) }, "Edit", canEdit) {
                sectionToEdit = section
            }
        }
        item {
            MarkerHeading("Review flags", "Add flag", canEdit && total > 0) { tool = Tool.Flag }
            if (timeline.flags.isEmpty()) {
                Text("Add a flag at the playhead while listening.", color = Muted, style = MaterialTheme.typography.bodyMedium)
            }
        }
        items(timeline.flags, key = { "flag-${it.id}" }) { flag ->
            MarkerRow(flag.label, flag.frame, RecordingRed, { seek(flag.frame, true) }, "Remove", canEdit) {
                flagToRemove = flag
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
            extra = if (section.frame == 0L) null else {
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
private fun MarkerHeading(title: String, action: String, enabled: Boolean, onAdd: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        TextButton(onClick = onAdd, enabled = enabled) { Text(action) }
    }
}

@Composable
private fun MarkerRow(
    title: String,
    frame: Long,
    tone: androidx.compose.ui.graphics.Color,
    onSeek: () -> Unit,
    action: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
) {
    Surface(color = Panel, shape = RoundedCornerShape(12.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(modifier = Modifier.weight(1f), onClick = onSeek) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(clock(frame, true), color = tone, fontFamily = FontFamily.Monospace)
                    Text(title, color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            TextButton(onClick = onAction, enabled = actionEnabled) { Text(action) }
        }
    }
}

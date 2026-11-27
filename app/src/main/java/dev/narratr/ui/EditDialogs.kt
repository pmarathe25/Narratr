package dev.narratr.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.CleanupSettings
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.TimelineLayout
import dev.narratr.data.withRoomSample
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineEditor
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.ROOM_TONE_SECONDS
import dev.narratr.recording.RecordingService
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun TextEntryDialog(
    title: String,
    label: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    initial: String = "",
    extra: (@Composable () -> Unit)? = null,
    onConfirm: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            DialogColumn {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(label) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                extra?.invoke()
            }
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onConfirm(text.trim()) }) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun ConfirmDialog(title: String, message: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun TimeDialog(title: String, position: Long, duration: Long, onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    val initialFrame = rememberSaveable { position }
    val initialText = clock(initialFrame, true)
    var timestamp by rememberSaveable { mutableStateOf(initialText) }
    val input = if (timestamp == initialText) initialFrame else parseClock(timestamp)
    val frame = input?.takeIf { it in 0..duration }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            DialogColumn {
                TimestampField(timestamp, { timestamp = it }, "Book time", duration)
                TimeFormatHint()
            }
        },
        confirmButton = { TextButton(onClick = { frame?.let(onConfirm) }, enabled = frame != null) { Text("Go") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun RangeDialog(selection: Selection?, position: Long, duration: Long, onDismiss: () -> Unit, onConfirm: (Selection) -> Unit) {
    val beginning = rememberSaveable { selection?.start ?: position.coerceAtMost((duration - SAMPLE_RATE).coerceAtLeast(0)) }
    val ending = rememberSaveable { selection?.end ?: (beginning + SAMPLE_RATE).coerceAtMost(duration) }
    val initialStart = clock(beginning, true)
    val initialEnd = clock(ending, true)
    var start by rememberSaveable { mutableStateOf(initialStart) }
    var end by rememberSaveable { mutableStateOf(initialEnd) }
    val startFrame = if (start == initialStart) beginning else parseClock(start)
    val endFrame = if (end == initialEnd) ending else parseClock(end)
    val range = if (startFrame != null && endFrame != null && startFrame < endFrame && endFrame <= duration) {
        Selection(startFrame, endFrame)
    } else null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set waveform range") },
        text = {
            DialogColumn {
                TimestampField(start, { start = it }, "Start time", duration)
                TimestampField(
                    end, { end = it }, "End time", duration,
                    if (startFrame != null && endFrame != null && endFrame <= startFrame) "End must be later than start." else null,
                )
                TimeFormatHint()
                if (range != null) Text("Duration ${elapsed(range.length)}", style = MaterialTheme.typography.labelLarge)
            }
        },
        confirmButton = { TextButton(onClick = { range?.let(onConfirm) }, enabled = range != null) { Text("Set range") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun TimestampField(value: String, onChange: (String) -> Unit, label: String, duration: Long, problem: String? = null) {
    val frame = parseClock(value)
    val error = when {
        value.isBlank() -> null
        frame == null || frame > duration -> "Enter a time from 0:00 to ${clock(duration, true)}."
        else -> problem
    }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        isError = error != null,
        supportingText = error?.let { message -> { Text(message) } },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun TimeFormatHint() {
    Text("Use seconds, M:SS, or H:MM:SS.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SectionEntryDialog(
    position: Long,
    duration: Long,
    onDismiss: () -> Unit,
    occupiedFrames: Set<Long> = emptySet(),
    onConfirm: (String, Long) -> Unit,
) {
    var title by rememberSaveable { mutableStateOf("") }
    var atPlayhead by rememberSaveable { mutableLongStateOf(position) }
    var timestamp by rememberSaveable { mutableStateOf(clock(atPlayhead, true)) }
    var useExactPlayhead by rememberSaveable { mutableStateOf(true) }
    val frame = if (useExactPlayhead) atPlayhead else parseClock(timestamp)?.takeIf { it in 0..duration }

    val occupied = frame != null && frame in occupiedFrames
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New section") },
        text = {
            DialogColumn {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Section title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TimestampField(timestamp, {
                    timestamp = it
                    useExactPlayhead = it == clock(atPlayhead, true)
                }, "Start time", duration, if (occupied) "A section already starts here." else null)
                TimeFormatHint()
                TextButton(onClick = {
                    atPlayhead = position
                    timestamp = clock(position, true)
                    useExactPlayhead = true
                }) { Text("Use playhead") }
            }
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank() && frame != null && !occupied, onClick = { frame?.let { onConfirm(title.trim(), it) } }) {
                Text("Add section")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun FlagDialog(position: Long, number: Int, onDismiss: () -> Unit, onConfirm: (String, Long) -> Unit) {
    val frame = rememberSaveable { position }
    TextEntryDialog(
        title = "Review flag at ${clock(frame, true)}",
        label = "Flag label",
        confirmLabel = "Add flag",
        onDismiss = onDismiss,
        initial = "Review $number",
    ) { onConfirm(it, frame) }
}

@Composable
internal fun ExportDialog(onDismiss: () -> Unit, wholeBook: () -> Unit, sections: () -> Unit) {
    var details by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export MP3") },
        text = {
            DialogColumn {
                ExportChoice("Whole book", "Choose a name and location for one MP3.", wholeBook)
                ExportChoice("One MP3 per section", "Choose a folder. Empty sections are skipped.", sections)
                TextButton(onClick = { details = !details }) { Text(if (details) "Hide format details" else "Format details") }
                if (details) Text(
                    "48 kHz mono · 128 kbps · −19 LUFS integrated · −2 dBTP peak",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ExportChoice(title: String, destination: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(destination) },
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
internal fun TempoDialog(
    book: ProjectSnapshot,
    range: Selection,
    model: StudioModel,
    onDismiss: () -> Unit,
    onApplied: () -> Unit,
) {
    val currentRate = remember(book.timeline.spans, range) {
        var cursor = 0L
        val rates = book.timeline.spans.mapNotNull { span ->
            val next = cursor + span.frameCount
            val overlaps = cursor < range.end && next > range.start
            cursor = next
            span.rate.takeIf { overlaps }
        }
        rates.distinct().singleOrNull()
    }
    var slider by rememberSaveable { mutableFloatStateOf(currentRate?.toFloat() ?: 1f) }
    var chosen by rememberSaveable { mutableStateOf(false) }
    val rate = (slider * 100).roundToInt() / 100.0
    val proposal = remember(book.timeline, range, rate, chosen) {
        if (!chosen || rate == currentRate) null else runCatching { TimelineEditor.tempo(book.timeline, range.start, range.end, rate) }.getOrNull()
    }
    val proposedDuration = (proposal?.durationFrames ?: book.durationFrames) - book.durationFrames + range.length
    val recordedDuration = remember(book.timeline.spans, range) {
        runCatching { TimelineEditor.tempo(book.timeline, range.start, range.end, 1.0).durationFrames }
            .getOrDefault(book.durationFrames) - book.durationFrames + range.length
    }
    val listening by model.listening.collectAsStateWithLifecycle()
    val previewing = listening?.preview == true

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change tempo") },
        text = {
            DialogColumn(notice = { ModalNotice(model) }) {
                Text(
                    if (currentRate == null && !chosen) "Mixed speeds" else "%.2f× recorded speed".format(Locale.ROOT, rate),
                    style = MaterialTheme.typography.titleLarge,
                )
                Slider(
                    value = slider,
                    onValueChange = {
                        model.stopPlayback()
                        slider = it
                        chosen = true
                    },
                    valueRange = .5f..2f,
                    modifier = Modifier.semantics {
                        contentDescription = "Tempo"
                        stateDescription = if (currentRate == null && !chosen) "Mixed speeds" else "$rate times recorded speed"
                    },
                )
                Text("Current selection ${elapsed(range.length)}")
                if (proposal != null) Text("At this speed ${elapsed(proposedDuration)}")
                Text("Recorded duration ${elapsed(recordedDuration)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = {
                    model.stopPlayback()
                    slider = 1f
                    chosen = true
                }) { Text("Use recorded speed") }
                OutlinedButton(
                    enabled = proposal != null,
                    onClick = {
                        if (previewing) model.stopPlayback()
                        else if (proposal != null) {
                            val pre = 3L * SAMPLE_RATE
                            model.play(
                                book.copy(timeline = proposal),
                                (range.start - pre).coerceAtLeast(0),
                                (range.start + proposedDuration + pre).coerceAtMost(proposal.durationFrames),
                                true,
                                true,
                            )
                        }
                    },
                ) { Text(if (previewing) "Stop preview" else "Preview with context") }
            }
        },
        confirmButton = {
            TextButton(
                enabled = proposal != null,
                onClick = {
                    model.stopPlayback()
                    model.action {
                        model.repository.applyTempo(book.id, range.start, range.end, rate)
                        onApplied()
                    }
                },
            ) { Text("Apply tempo") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun CleanupDialog(
    book: ProjectSnapshot,
    playhead: Long,
    capture: CaptureState,
    model: StudioModel,
    onStart: (CaptureMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val auditionPosition = rememberSaveable { playhead }
    val passage = remember(book.timeline.spans, auditionPosition) {
        TimelineLayout(book.timeline.spans).spanAt(auditionPosition)
    }
    val target = book.takes.firstOrNull { it.id == passage?.span?.takeId && it.finished && it.kind != TakeKind.ROOM_TONE }
    var rumble by rememberSaveable { mutableFloatStateOf(book.timeline.cleanup.rumbleHz.toFloat()) }
    var noise by rememberSaveable { mutableFloatStateOf(book.timeline.cleanup.noiseReduction.toFloat()) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val drafts = remember(book.takes, target?.id) {
        book.takes.filter { target != null && it.pendingRoomSampleFor == target.id && it.finished && it.frameCount > 0L }
    }
    var removedId by rememberSaveable(target?.id) { mutableStateOf<String?>(null) }
    var lastSuggestedId by rememberSaveable(target?.id) { mutableStateOf<String?>(null) }
    var baseline by rememberSaveable { mutableStateOf<String?>(null) }
    var baselinePhase by rememberSaveable { mutableStateOf(CapturePhase.Idle) }
    var awaiting by rememberSaveable { mutableStateOf(false) }
    var recordingSeen by rememberSaveable { mutableStateOf(false) }
    var sampleError by rememberSaveable { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    var previewCleaned by rememberSaveable { mutableStateOf(true) }
    val listening by model.listening.collectAsStateWithLifecycle()
    val preview = listening?.takeIf { it.projectId == book.id && it.preview }
    val settings = CleanupSettings(rumbleHz = rumble.toDouble(), noiseReduction = noise.toDouble())
    val candidate = drafts.lastOrNull() ?: book.takes.firstOrNull { it.id == target?.roomToneTakeId }
    val sample = candidate?.takeUnless { it.id == removedId }
    val session = capture.takeIf {
        target != null && it.projectId == book.id && it.mode == CaptureMode.RoomTone(target.id, deferAssignment = true)
    }
    val pendingDraft = awaiting && session?.takeId != null && session.takeId != baseline &&
        session.phase in listOf(CapturePhase.Finished, CapturePhase.Interrupted) && drafts.none { it.id == session.takeId }
    LaunchedEffect(drafts.lastOrNull()?.id) {
        val newest = drafts.lastOrNull() ?: return@LaunchedEffect
        if (newest.id != lastSuggestedId) {
            lastSuggestedId = newest.id
            if (noise == 0f) noise = .65f
        }
        if (newest.id == session?.takeId) awaiting = false
    }
    LaunchedEffect(session?.phase, session?.takeId, awaiting) {
        if (!awaiting || session == null) return@LaunchedEffect
        if (session.isActive) {
            recordingSeen = true
            return@LaunchedEffect
        }
        if (!recordingSeen && session.takeId == baseline && session.phase == baselinePhase) return@LaunchedEffect
        if (session.phase == CapturePhase.Failed || session.takeId == null) {
            sampleError = session.message?.takeUnless { it == "Recording cancelled." }
            awaiting = false
        }
    }
    if (session?.isActive == true) {
        RoomSampleProgress(session)
        return
    }

    fun close() {
        if (applying || pendingDraft) return
        model.stopPlayback()
        applying = true
        model.action {
            try {
                for (draft in drafts) RecordingService.discardDraft(context, book.id, draft.id)
                onDismiss()
            } finally {
                applying = false
            }
        }
    }
    fun togglePreview() {
        if (preview != null) {
            model.stopPlayback()
            return
        }
        val span = passage ?: return
        val start = auditionPosition.coerceIn(span.start, maxOf(span.start, span.end - SAMPLE_RATE * 2L))
        val end = minOf(start + SAMPLE_RATE * 10L, span.end)
        val staged = if (target == null) book else book.withRoomSample(target.id, sample?.id)
        model.play(staged.copy(timeline = staged.timeline.copy(cleanup = settings)), start, end, previewCleaned, true)
    }

    AlertDialog(
        onDismissRequest = ::close,
        title = { Text("Audio cleanup") },
        text = {
            DialogColumn(notice = { ModalNotice(model) }) {
                val percent = (noise * 100).roundToInt()
                Text("Background noise reduction · $percent%")
                Slider(
                    value = noise,
                    onValueChange = {
                        model.stopPlayback()
                        noise = it
                    },
                    modifier = Modifier.semantics {
                        contentDescription = "Background noise reduction amount"
                        stateDescription = "$percent percent"
                    },
                )
                if (passage != null) {
                    Text("Preview at playhead", style = MaterialTheme.typography.titleSmall)
                    CleanupPlaybackSelector(preview?.cleaned ?: previewCleaned) { cleaned ->
                        previewCleaned = cleaned
                        model.switchCleanup(book.id, cleaned, preview = true)
                    }
                    OutlinedButton(onClick = ::togglePreview) {
                        Text(if (preview != null) "Stop preview" else "Play preview")
                    }
                }
                if (target != null) {
                    Text("Room noise", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            sample == null -> "Keep the microphone in place and stay quiet for $ROOM_TONE_SECONDS seconds."
                            sample.interrupted -> "Partial sample · ${elapsed(sample.frameCount)}"
                            else -> "Sample for this recording · ${elapsed(sample.frameCount)}"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    )
                    sampleError?.let {
                        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                    }
                    OutlinedButton(enabled = !capture.isActive && !pendingDraft && !applying, onClick = {
                        model.stopPlayback()
                        baseline = capture.takeId
                        baselinePhase = capture.phase
                        recordingSeen = false
                        sampleError = null
                        awaiting = true
                        onStart(CaptureMode.RoomTone(target.id, deferAssignment = true))
                    }) { Text(if (sample == null) "Record room noise" else "Record new sample") }
                }
                TextButton(onClick = { advanced = !advanced }) {
                    Text(if (advanced) "Hide advanced settings" else "Advanced settings")
                }
                if (advanced) {
                    Text(if (rumble < 1f) "Rumble filter off" else "Rumble filter ${rumble.roundToInt()} Hz")
                    Slider(
                        value = rumble,
                        onValueChange = {
                            model.stopPlayback()
                            rumble = it
                        },
                        valueRange = 0f..180f,
                        modifier = Modifier.semantics {
                            contentDescription = "Rumble filter frequency"
                            stateDescription = if (rumble < 1f) "Off" else "${rumble.roundToInt()} hertz"
                        },
                    )
                    if (sample != null) {
                        TextButton(onClick = {
                            model.stopPlayback()
                            removedId = sample.id
                        }) { Text("Remove room sample") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !applying && !pendingDraft, onClick = {
                applying = true
                model.stopPlayback()
                model.action {
                    try {
                        model.repository.applyCleanup(book.id, settings, target?.id, sample?.id)
                        for (draft in drafts) {
                            if (draft.id != sample?.id) RecordingService.discardDraft(context, book.id, draft.id)
                        }
                        onDismiss()
                    } finally {
                        applying = false
                    }
                }
            }) { Text("Apply cleanup") }
        },
        dismissButton = { TextButton(enabled = !applying && !pendingDraft, onClick = ::close) { Text("Cancel") } },
    )
}

@Composable
private fun RoomSampleProgress(capture: CaptureState) {
    val context = LocalContext.current
    val fraction = (capture.capturedFrames.toFloat() / (ROOM_TONE_SECONDS * SAMPLE_RATE)).coerceIn(0f, 1f)
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Sampling room noise") },
        text = {
            DialogColumn {
                Text(when (capture.phase) {
                    CapturePhase.Starting -> "Opening microphone…"
                    CapturePhase.Saving -> "Saving sample…"
                    CapturePhase.Paused -> "Sampling paused."
                    else -> "Stay quiet and keep the microphone in place."
                })
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text("${(capture.capturedFrames / SAMPLE_RATE).coerceAtMost(ROOM_TONE_SECONDS.toLong())} of ${ROOM_TONE_SECONDS} seconds",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
            }
        },
        confirmButton = {
            if (capture.phase == CapturePhase.Paused) {
                TextButton(onClick = { RecordingService.command(context, CaptureCommand.PauseResume) }) { Text("Resume") }
            }
        },
        dismissButton = {
            TextButton(enabled = capture.phase != CapturePhase.Saving, onClick = {
                RecordingService.command(context, CaptureCommand.Cancel)
            }) { Text("Discard sample") }
        },
    )
}

@Composable
private fun DialogColumn(notice: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { content() }
        notice?.invoke()
    }
}

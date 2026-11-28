package dev.narratr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.CleanupSettings
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineEditor
import dev.narratr.data.TimelineSpan
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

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
        text = { TimestampField(timestamp, { timestamp = it }, "Book time", duration) },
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
                TimestampField(end, { end = it }, "End time", duration)
                if (range != null) Text(elapsed(range.length), color = Accent)
            }
        },
        confirmButton = { TextButton(onClick = { range?.let(onConfirm) }, enabled = range != null) { Text("Set range") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun TimestampField(value: String, onChange: (String) -> Unit, label: String, duration: Long) {
    val frame = parseClock(value)
    val invalid = value.isNotBlank() && (frame == null || frame > duration)
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        isError = invalid,
        supportingText = {
            Text(if (invalid) "Enter a time from 0:00 to ${clock(duration, true)}." else "Use seconds, M:SS, or H:MM:SS.")
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun SectionEntryDialog(position: Long, duration: Long, onDismiss: () -> Unit, onConfirm: (String, Long) -> Unit) {
    var title by rememberSaveable { mutableStateOf("") }
    var atPlayhead by rememberSaveable { mutableLongStateOf(position) }
    var timestamp by rememberSaveable { mutableStateOf(clock(atPlayhead, true)) }
    var useExactPlayhead by rememberSaveable { mutableStateOf(true) }
    val frame = if (useExactPlayhead) atPlayhead else parseClock(timestamp)?.takeIf { it in 0..duration }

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
                TimestampField(timestamp, { timestamp = it; useExactPlayhead = false }, "Start time", duration)
                TextButton(onClick = {
                    atPlayhead = position
                    timestamp = clock(position, true)
                    useExactPlayhead = true
                }) { Text("Use playhead") }
            }
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank() && frame != null, onClick = { frame?.let { onConfirm(title.trim(), it) } }) {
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
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export MP3") },
        text = {
            DialogColumn {
                Text("48 kHz mono · 128 kbps")
                Text("Exports use book-wide mastering at −19 LUFS with a −2 dBTP ceiling.", color = Muted)
                Button(modifier = Modifier.fillMaxWidth(), onClick = wholeBook) { Text("Whole book") }
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = sections) { Text("One MP3 per section") }
                Text("Sections without narration are skipped.", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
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
        rates.distinct().singleOrNull() ?: 1.0
    }
    var slider by rememberSaveable { mutableFloatStateOf(currentRate.toFloat()) }
    val rate = (slider * 100).roundToInt() / 100.0
    val proposal = remember(book.timeline.spans, range, rate) {
        runCatching { TimelineEditor.tempo(book.timeline, range.start, range.end, rate) }.getOrNull()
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
            DialogColumn {
                Text("%.2f× recorded pace".format(Locale.ROOT, rate), color = Accent, style = MaterialTheme.typography.titleLarge)
                Slider(
                    value = slider,
                    onValueChange = { slider = it },
                    valueRange = .5f..2f,
                    modifier = Modifier.semantics { contentDescription = "Tempo multiplier" },
                )
                Text("Original ${elapsed(recordedDuration)} · Proposed ${elapsed(proposedDuration)}")
                Text("Current selection ${elapsed(range.length)}", color = Muted)
                TextButton(onClick = { slider = 1f }) { Text("Reset to 1.0×") }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RetakeDialog(
    book: ProjectSnapshot,
    range: Selection,
    capture: CaptureState,
    permissionPending: Boolean,
    model: StudioModel,
    onStart: (CaptureMode) -> Unit,
    onDismiss: () -> Unit,
    onApplied: () -> Unit,
) {
    val context = LocalContext.current
    var draftId by rememberSaveable { mutableStateOf<String?>(null) }
    var baseline by rememberSaveable { mutableStateOf<String?>(null) }
    var awaiting by rememberSaveable { mutableStateOf(false) }
    var heardLeadIn by rememberSaveable { mutableStateOf(range.start == 0L) }
    var fadeMs by rememberSaveable { mutableFloatStateOf(10f) }
    var gain by remember { mutableStateOf<Double?>(null) }
    var accepting by remember { mutableStateOf(false) }
    val active = capture.projectId == book.id && capture.mode == CaptureMode.Retake && capture.isActive
    val listening by model.listening.collectAsStateWithLifecycle()
    val previewing = listening?.preview == true
    val replacement = book.takes.firstOrNull { it.id == draftId && it.finished && it.frameCount > 0 }
    val recovered = remember(book.takes, book.timeline.spans, book.undo) {
        val used = (sequenceOf(book.timeline) + book.undo.asSequence())
            .flatMap { it.spans.asSequence() }.map { it.takeId }.toSet()
        book.takes.lastOrNull { it.kind == TakeKind.RETAKE && it.finished && it.frameCount > 0 && it.id !in used }
    }
    val fadeFrames = ((fadeMs / 1000f) * SAMPLE_RATE).roundToLong()
    val adjustment = gain
    val proposal = remember(book.timeline.spans, book.timeline.joins, range, replacement, adjustment, fadeFrames) {
        if (replacement != null && adjustment != null) runCatching {
            TimelineEditor.retake(
                book.timeline,
                range.start,
                range.end,
                TimelineSpan(replacement.id, 0L, replacement.frameCount, rate = 1.0, gainDb = adjustment),
                fadeFrames,
            )
        }.getOrNull() else null
    }

    LaunchedEffect(capture.phase, capture.projectId, capture.mode, capture.takeId, awaiting, permissionPending) {
        if (!awaiting || permissionPending) return@LaunchedEffect
        // The permission callback can start the service before the collected state catches up.
        val current = RecordingService.state.value
        if (current.projectId == book.id && current.mode == CaptureMode.Retake && current.takeId != baseline) {
            if (current.isActive) return@LaunchedEffect
            if (current.phase == CapturePhase.Finished || current.phase == CapturePhase.Interrupted) draftId = current.takeId
        }
        awaiting = false
    }
    LaunchedEffect(replacement?.id) {
        gain = null
        if (replacement != null) {
            gain = try {
                runInterruptible(Dispatchers.IO) {
                    model.renderer.estimateRetakeGain(book, range.start, range.end, replacement)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                model.report("Level matching could not be measured. Playback will use the captured level.")
                0.0
            }
        }
    }

    fun discard() {
        val saved = draftId ?: capture.takeId.takeIf {
            awaiting && capture.projectId == book.id && capture.mode == CaptureMode.Retake &&
                !capture.isActive && it != baseline
        }
        if (saved != null) model.action { RecordingService.discardDraft(context, book.id, saved) }
        draftId = null
        gain = null
    }

    fun close() {
        if (active) RecordingService.command(context, CaptureCommand.Cancel)
        discard()
        onDismiss()
    }

    fun preview(start: Long, end: Long) {
        val edited = proposal ?: return
        if (previewing) model.stopPlayback()
        else model.play(book.copy(timeline = edited), start.coerceAtLeast(0L), end.coerceAtMost(edited.durationFrames), true, true)
    }

    val lead = 3L * SAMPLE_RATE
    val secondJoin = range.start + (replacement?.frameCount ?: 0L)
    AlertDialog(
        onDismissRequest = { if (!active && !accepting) close() },
        title = { Text("Retake passage") },
        text = {
            DialogColumn {
                Text("${clock(range.start, true)}–${clock(range.end, true)} · ${elapsed(range.length)}")
                when {
                    active -> RetakeCaptureControls(capture)
                    replacement != null -> {
                        if (replacement.interrupted) {
                            Text("Only part of the replacement was saved.", color = RecordingRed)
                        }
                        Text("Replacement ${elapsed(replacement.frameCount)}", color = Accent)
                        Text(
                            gain?.let { "Level adjustment %+.1f dB".format(Locale.ROOT, it) } ?: "Matching nearby narration",
                            color = Muted,
                        )
                        Text("Join crossfade ${fadeMs.roundToInt()} ms")
                        Slider(
                            value = fadeMs,
                            onValueChange = { fadeMs = it },
                            valueRange = 0f..50f,
                            enabled = !accepting,
                            modifier = Modifier.semantics { contentDescription = "Crossfade milliseconds" },
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            if (previewing) {
                                OutlinedButton(onClick = model::stopPlayback) { Text("Stop preview") }
                            } else {
                                OutlinedButton(enabled = proposal != null && !accepting, onClick = { preview(range.start - lead, range.start + lead) }) {
                                    Text("First join")
                                }
                                OutlinedButton(enabled = proposal != null && !accepting, onClick = { preview(secondJoin - lead, secondJoin + lead) }) {
                                    Text("Second join")
                                }
                            }
                        }
                        TextButton(enabled = !accepting, onClick = {
                            model.stopPlayback()
                            discard()
                            heardLeadIn = range.start == 0L
                        }) { Text("Retry") }
                    }
                    else -> {
                        if (capture.projectId == book.id && capture.mode == CaptureMode.Retake &&
                            (capture.phase == CapturePhase.Interrupted || capture.phase == CapturePhase.Failed)) {
                            Text(capture.message ?: "The replacement did not finish.", color = RecordingRed)
                        } else {
                            Text("Listen to the lead-in, then record the replacement at your natural pace.", color = Muted)
                        }
                        if (range.start > 0) {
                            OutlinedButton(onClick = {
                                if (previewing) model.stopPlayback()
                                else {
                                    model.play(book, (range.start - lead).coerceAtLeast(0), range.start, true, true)
                                    heardLeadIn = true
                                }
                            }) { Text(if (previewing) "Stop lead-in" else "Play lead-in") }
                        }
                        Button(
                            enabled = heardLeadIn && !previewing && !capture.isActive && !awaiting,
                            onClick = {
                                baseline = capture.takeId
                                awaiting = true
                                onStart(CaptureMode.Retake)
                            },
                        ) { Text("Record replacement") }
                        if (!awaiting && recovered != null) {
                            TextButton(onClick = {
                                model.stopPlayback()
                                draftId = recovered.id
                            }) { Text("Use saved replacement · ${elapsed(recovered.frameCount)}") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!active) {
                TextButton(
                    enabled = proposal != null && gain != null && !accepting,
                    onClick = {
                        val take = replacement ?: return@TextButton
                        val level = gain ?: return@TextButton
                        accepting = true
                        model.stopPlayback()
                        model.action {
                            try {
                                model.repository.applyRetake(book.id, range.start, range.end, take.id, level, fadeFrames)
                                onApplied()
                            } finally {
                                accepting = false
                            }
                        }
                    },
                ) { Text("Accept retake") }
            }
        },
        dismissButton = {
            TextButton(
                onClick = ::close,
                enabled = !accepting && (!active || capture.phase != CapturePhase.Saving),
            ) { Text(if (active) "Discard recording" else "Cancel") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CleanupDialog(
    book: ProjectSnapshot,
    playhead: Long,
    model: StudioModel,
    onStart: (CaptureMode) -> Unit,
    onDismiss: () -> Unit,
) {
    var rumble by rememberSaveable { mutableFloatStateOf(book.timeline.cleanup.rumbleHz.toFloat()) }
    var noise by rememberSaveable { mutableFloatStateOf(book.timeline.cleanup.noiseReduction.toFloat()) }
    var roomToneFor by rememberSaveable { mutableStateOf<String?>(null) }
    val auditionPosition = rememberSaveable { playhead }
    val listening by model.listening.collectAsStateWithLifecycle()
    val previewing = listening?.preview == true
    val settings = CleanupSettings(rumbleHz = rumble.toDouble(), noiseReduction = noise.toDouble())
    val usedTakes = remember(book.timeline.spans, book.takes) {
        val sources = book.timeline.spans.map { it.takeId }.distinct()
        sources.mapNotNull { id -> book.takes.firstOrNull { take -> take.id == id && take.kind == TakeKind.RECORDING } }
    }

    fun audition(cleaned: Boolean) {
        val duration = book.durationFrames
        val start = auditionPosition.coerceAtMost((duration - SAMPLE_RATE * 2L).coerceAtLeast(0))
        val end = (start + SAMPLE_RATE * 10L).coerceAtMost(duration)
        val transient = book.copy(timeline = book.timeline.copy(cleanup = settings))
        model.play(transient, start, end, cleaned, true)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clean narration") },
        text = {
            DialogColumn {
                Text(if (rumble < 1f) "Rumble filter off" else "Rumble filter ${rumble.roundToInt()} Hz")
                Slider(
                    value = rumble,
                    onValueChange = { rumble = it },
                    valueRange = 0f..180f,
                    modifier = Modifier.semantics { contentDescription = "Rumble filter frequency" },
                )
                Text("Steady-noise reduction ${(noise * 100).roundToInt()}%")
                Slider(
                    value = noise,
                    onValueChange = { noise = it },
                    modifier = Modifier.semantics { contentDescription = "Steady-noise reduction amount" },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { audition(false) }) { Text("Original") }
                    OutlinedButton(onClick = { audition(true) }) { Text("Cleaned") }
                    if (previewing) TextButton(onClick = model::stopPlayback) { Text("Stop") }
                }
                if (usedTakes.isNotEmpty()) {
                    Text("Room tone", style = MaterialTheme.typography.titleMedium)
                    Text("Choose a recording session to capture a few seconds of its room sound.", color = Muted)
                    usedTakes.forEachIndexed { index: Int, take: SourceTake ->
                        FilterChip(
                            selected = roomToneFor == take.id,
                            onClick = { roomToneFor = take.id },
                            label = { Text("Session ${index + 1} · ${clock(take.frameCount)}${if (take.roomToneTakeId != null) " · Sampled" else ""}") },
                        )
                    }
                    val target = roomToneFor
                    if (target != null) {
                        OutlinedButton(onClick = {
                            onDismiss()
                            onStart(CaptureMode.RoomTone(target))
                        }) { Text("Record room tone") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                model.stopPlayback()
                model.action {
                    model.repository.setCleanup(book.id, settings)
                    onDismiss()
                }
            }) { Text("Apply cleanup") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DialogColumn(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

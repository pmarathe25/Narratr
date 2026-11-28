package dev.narratr.ui

import android.content.Context
import android.content.SharedPreferences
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
import androidx.compose.runtime.DisposableEffect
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
import dev.narratr.data.Section
import dev.narratr.data.SourcePosition
import dev.narratr.data.SourceTake
import dev.narratr.data.TimelineLayout
import dev.narratr.data.coalesced
import dev.narratr.data.withCleanup
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.revisions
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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

internal fun normalizationLabel(lufs: Double?) =
    lufs?.let { "MP3 target ${it.roundToInt()} LUFS · −2 dBTP ceiling" } ?: "MP3 normalization off"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NormalizationDialog(current: Double?, onDismiss: () -> Unit, onApply: (Double?) -> Unit) {
    var target by rememberSaveable { mutableStateOf(current) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Loudness normalization") },
        text = {
            DialogColumn {
                Text("Set one loudness target for the whole audiobook and its exported sections.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(null, -23.0, -19.0, -16.0).forEach { value ->
                        FilterChip(selected = target == value, onClick = { target = value },
                            label = { Text(value?.let { "${it.toInt()} LUFS" } ?: "Off") })
                    }
                }
                Text(normalizationLabel(target), color = Muted)
            }
        },
        confirmButton = { TextButton(onClick = { onApply(target) }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

private const val EFFECT_PREVIEW_FRAMES = 20L * SAMPLE_RATE

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EffectPreviewButtons(
    model: StudioModel,
    adjustment: Any,
    adjustedLabel: String,
    available: Boolean = true,
    onPlay: (adjusted: Boolean) -> Unit,
) {
    val listening by model.listening.collectAsStateWithLifecycle()
    val playing = listening?.preview == true
    var adjusted by rememberSaveable { mutableStateOf(false) }
    var lastPlayedAdjustment by remember { mutableStateOf(adjustment) }

    fun toggle(edited: Boolean) {
        if (playing && edited == adjusted) {
            model.stopPlayback()
        } else {
            adjusted = edited
            lastPlayedAdjustment = adjustment
            onPlay(edited)
        }
    }

    LaunchedEffect(adjustment, available) {
        if (adjusted && playing && adjustment != lastPlayedAdjustment) {
            // Rendering uses an immutable timeline. Replay the excerpt after the slider settles.
            delay(250)
            if (adjusted && model.listening.value?.preview == true && adjustment != lastPlayedAdjustment) {
                lastPlayedAdjustment = adjustment
                if (available) onPlay(true) else model.stopPlayback()
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { toggle(false) }) { Text(if (playing && !adjusted) "Stop original" else "Play original") }
        OutlinedButton(enabled = available, onClick = { toggle(true) }) {
            Text(if (playing && adjusted) "Stop preview" else adjustedLabel)
        }
    }
}

@Composable
internal fun VolumeDialog(book: ProjectSnapshot, range: Selection, model: StudioModel, onDismiss: () -> Unit) {
    var gain by rememberSaveable { mutableFloatStateOf(3f) }
    val db = gain.roundToInt()
    val label = "%+d dB".format(Locale.ROOT, db)
    val preview = remember(book.timeline, range, db) {
        runCatching { TimelineEditor.gain(book.timeline, range.start, range.end, db.toDouble()) }.getOrNull()
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Adjust volume") },
        text = {
            DialogColumn {
                Text("${clock(range.start, true)}–${clock(range.end, true)}")
                Text(label, color = Accent, style = MaterialTheme.typography.titleLarge)
                Slider(value = gain, onValueChange = { gain = it }, valueRange = -12f..12f, steps = 23,
                    modifier = Modifier.semantics { contentDescription = "Volume adjustment in decibels" })
                Text("Gain is relative to the current audio level. MP3 normalization sets the final book loudness.", color = Muted)
                EffectPreviewButtons(model, db, "Preview volume", available = preview != null) { adjusted ->
                    val source = if (adjusted && preview != null) book.copy(timeline = preview) else book
                    model.play(source, range.start, range.start + minOf(range.length, EFFECT_PREVIEW_FRAMES),
                        cleaned = true, preview = true)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = preview != null && db != 0, onClick = {
                model.stopPlayback()
                onDismiss()
                model.action { model.repository.adjustGain(book.id, range.start, range.end, db.toDouble()) }
            }) { Text("Apply $label") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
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
                EffectPreviewButtons(model, rate, "Preview tempo", available = proposal != null) { adjusted ->
                    val source = if (adjusted && proposal != null) book.copy(timeline = proposal) else book
                    val duration = if (adjusted) proposedDuration else range.length
                    val context = 3L * SAMPLE_RATE
                    val start = (range.start - context).coerceAtLeast(0L)
                    val end = minOf(range.start + duration + context, source.durationFrames, start + EFFECT_PREVIEW_FRAMES)
                    model.play(source, start, end, cleaned = true, preview = true)
                }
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

@Serializable
private data class RetakePassage(
    val first: SourcePosition,
    val last: SourcePosition,
    val audio: List<TimelineSpan>,
)

// Source ranges survive edits before the passage. Verify the audio between the endpoints too.
private fun TimelineLayout.passageAudio(range: Selection): List<TimelineSpan> {
    val start = snapToSourceFrame(range.start)
    val end = snapToSourceFrame(range.end)
    return splitAt(start, end).filter { it.start >= start && it.end <= end }
        .map { it.span.copy(rate = 1.0, gainDb = 0.0) }
        .coalesced()
}

private fun retakeBookmarksName(projectId: String) = "retake_passages_$projectId"
private fun retakeBookmarks(context: Context, projectId: String) =
    context.getSharedPreferences(retakeBookmarksName(projectId), Context.MODE_PRIVATE)

internal fun clearRetakeRanges(context: Context, projectId: String) {
    context.deleteSharedPreferences(retakeBookmarksName(projectId))
}

internal fun rememberRetakeRange(context: Context, projectId: String, takeId: String, book: ProjectSnapshot, range: Selection) {
    val layout = TimelineLayout(book.timeline.spans)
    if (range.start < 0L || range.start >= range.end || range.end > layout.duration) return
    val first = layout.anchorAt(range.start) ?: return
    val last = layout.anchorAt(range.end - 1) ?: return
    val passage = RetakePassage(first, last, layout.passageAudio(range))
    val preferences = retakeBookmarks(context, projectId)
    val editor = preferences.edit()
    // A denied microphone request can leave a bookmark without a take.
    val takes = book.takes.mapTo(mutableSetOf()) { it.id }
    preferences.all.keys.filterNot { it in takes }.forEach { editor.remove(it) }
    editor.putString(takeId, Json.encodeToString(passage)).apply()
}

internal fun savedRetakeRange(context: Context, book: ProjectSnapshot, takeId: String): Selection? {
    val saved = retakeBookmarks(context, book.id).getString(takeId, null) ?: return null
    val passage = runCatching { Json.decodeFromString<RetakePassage>(saved) }.getOrNull() ?: return null
    val layout = TimelineLayout(book.timeline.spans)
    val start = layout.frameOf(passage.first) ?: return null
    val last = layout.frameOf(passage.last) ?: return null
    if (start > last || last >= layout.duration) return null
    val range = Selection(start, last + 1)
    return range.takeIf { passage.audio.isNotEmpty() && layout.passageAudio(it) == passage.audio }
}

private fun ProjectSnapshot.savedReplacements(): List<SourceTake> {
    val used = revisions.flatMap { it.spans.asSequence() }.map { it.takeId }.toSet()
    return takes.asReversed().filter { it.kind == TakeKind.RETAKE && it.finished && it.frameCount > 0 && it.id !in used }
}

@Composable
internal fun SavedRetakeButton(book: ProjectSnapshot, capture: CaptureState, onReview: (Selection, String) -> Unit) {
    val context = LocalContext.current
    val active = capture.isActive && capture.projectId == book.id && capture.mode == CaptureMode.Retake
    val takeIds = remember(book.takes, book.timeline.spans, book.undo, book.redo, capture.isActive, active, capture.takeId) {
        when {
            active -> listOfNotNull(capture.takeId)
            capture.isActive -> emptyList()
            else -> book.savedReplacements().map { it.id }
        }
    }
    if (takeIds.isEmpty()) return
    var revision by remember { mutableLongStateOf(0L) }
    DisposableEffect(context, book.id) {
        val preferences = retakeBookmarks(context, book.id)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val candidates = remember(takeIds, book.timeline.spans, revision) {
        takeIds.map { it to savedRetakeRange(context, book, it) }
    }
    for ((takeId, range) in candidates) {
        if (range != null) {
            val label = if (active) "Return to replacement recording" else "Review saved replacement"
            TextButton(onClick = { onReview(range, takeId) }) {
                Text(if (candidates.size == 1) label else "$label · ${clock(range.start, true)}")
            }
        }
    }
    if (candidates.any { it.second == null } && !active) {
        Text("A saved replacement needs a passage. Select the audio and tap Replace to review it.", color = Muted)
    }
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
    initialDraftId: String? = null,
    onApplied: () -> Unit,
) {
    val context = LocalContext.current
    var draftId by rememberSaveable(initialDraftId) { mutableStateOf(initialDraftId) }
    var baseline by rememberSaveable { mutableStateOf<String?>(null) }
    var awaiting by rememberSaveable { mutableStateOf(false) }
    var fadeMs by rememberSaveable { mutableFloatStateOf(10f) }
    var gain by remember { mutableStateOf<Double?>(null) }
    var accepting by remember { mutableStateOf(false) }
    val active = capture.projectId == book.id && capture.mode == CaptureMode.Retake && capture.isActive
    val listening by model.listening.collectAsStateWithLifecycle()
    val previewing = listening?.preview == true
    val replacement = book.takes.firstOrNull { it.id == draftId && it.finished && it.frameCount > 0 }
    val recovered = remember(book.takes, book.timeline.spans, book.undo, book.redo) {
        book.savedReplacements()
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
    LaunchedEffect(replacement?.id, range, book.timeline.spans) {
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
        if (saved != null) model.action {
            RecordingService.discardDraft(context, book.id, saved)
            retakeBookmarks(context, book.id).edit().remove(saved).apply()
        }
        draftId = null
        gain = null
    }

    fun close() {
        if (active) RecordingService.command(context, CaptureCommand.Cancel)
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
                                OutlinedButton(enabled = !accepting, onClick = {
                                    model.play(book, range.start, range.end, cleaned = true, preview = true)
                                }) { Text("Play selected passage") }
                                OutlinedButton(enabled = proposal != null && !accepting, onClick = { preview(range.start, secondJoin) }) {
                                    Text("Play replacement")
                                }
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
                        }) { Text("Discard replacement") }
                    }
                    else -> {
                        if (capture.projectId == book.id && capture.mode == CaptureMode.Retake &&
                            (capture.phase == CapturePhase.Interrupted || capture.phase == CapturePhase.Failed)) {
                            Text(capture.message ?: "The replacement did not finish.", color = RecordingRed)
                        } else {
                            Text("Record the replacement at your natural pace. You can listen to the lead-in first.", color = Muted)
                        }
                        OutlinedButton(onClick = {
                            if (previewing) model.stopPlayback()
                            else model.play(book, range.start, range.end, cleaned = true, preview = true)
                        }) { Text(if (previewing) "Stop preview" else "Play selected passage") }
                        if (range.start > 0 && !previewing) {
                            OutlinedButton(onClick = {
                                model.play(book, (range.start - lead).coerceAtLeast(0), range.start, true, true)
                            }) { Text("Play lead-in") }
                        }
                        Button(
                            enabled = !previewing && !capture.isActive && !awaiting,
                            onClick = {
                                baseline = capture.takeId
                                awaiting = true
                                onStart(CaptureMode.Retake)
                            },
                        ) { Text("Record replacement") }
                        if (!awaiting) recovered.forEach { saved ->
                            TextButton(onClick = {
                                model.stopPlayback()
                                rememberRetakeRange(context, book.id, saved.id, book, range)
                                draftId = saved.id
                            }) { Text("Review saved replacement for this passage · ${elapsed(saved.frameCount)}") }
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
                                retakeBookmarks(context, book.id).edit().remove(take.id).apply()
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
            ) { Text(when {
                active -> "Discard recording"
                replacement != null -> "Keep for later"
                else -> "Cancel"
            }) }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CleanupDialog(
    book: ProjectSnapshot,
    section: Section?,
    range: Selection,
    model: StudioModel,
    onDismiss: () -> Unit,
) {
    val saved = section?.cleanup ?: book.timeline.cleanup
    var automatic by rememberSaveable { mutableStateOf(saved.automatic) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var rumble by rememberSaveable { mutableFloatStateOf(saved.rumbleHz.toFloat()) }
    var noise by rememberSaveable { mutableFloatStateOf(saved.noiseReduction.toFloat()) }
    val settings = if (automatic) CleanupSettings(automatic = true)
        else CleanupSettings(rumble.toDouble(), noise.toDouble())
    val start = range.start
    val previewFrames = minOf(range.length, EFFECT_PREVIEW_FRAMES)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Background noise") },
        text = {
            DialogColumn {
                Text("Apply to · ${section?.title ?: "Whole book"}")
                Text(if (automatic) "Automatic noise reduction" else "Manual noise reduction",
                    style = MaterialTheme.typography.titleMedium)
                Text("Automatic cleanup uses each take’s background sample. If you skip sampling, it estimates noise from quiet passages.", color = Muted)
                if (!automatic) TextButton(onClick = { automatic = true }) { Text("Use automatic cleanup") }
                Text("Preview ${clock(start, true)}–${clock(start + previewFrames, true)}")
                EffectPreviewButtons(model, settings, "Play cleaned") { adjusted ->
                    val source = if (adjusted) book.copy(timeline = book.timeline.withCleanup(settings, section?.id)) else book
                    model.play(source, start, start + previewFrames, cleaned = adjusted, preview = true)
                }
                TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced options" else "Advanced") }
                if (advanced) {
                    FilterChip(selected = !automatic, onClick = { automatic = !automatic }, label = { Text("Manual adjustment") })
                    if (!automatic) {
                        Text("Noise reduction ${(noise * 100).roundToInt()}%")
                        Slider(value = noise, onValueChange = { noise = it },
                            modifier = Modifier.semantics { contentDescription = "Noise reduction amount" })
                        Text(if (rumble < 1f) "Rumble filter off" else "Rumble filter ${rumble.roundToInt()} Hz")
                        Slider(value = rumble, onValueChange = { rumble = it }, valueRange = 0f..180f,
                            modifier = Modifier.semantics { contentDescription = "Rumble filter frequency" })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                model.stopPlayback()
                model.action {
                    model.repository.setCleanup(book.id, settings, section?.id)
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

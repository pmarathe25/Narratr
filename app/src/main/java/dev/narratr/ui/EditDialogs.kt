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
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourcePosition
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineEditor
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TimelineSpan
import dev.narratr.data.coalesced
import dev.narratr.data.resolveRack
import dev.narratr.data.revisions
import dev.narratr.recording.CaptureCommand
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
        supportingText = if (invalid) ({ Text("Enter a time from 0:00 to ${clock(duration, true)}.") }) else null,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EffectPreviewButtons(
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
    if (listening?.preparing == true) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { toggle(false) }) { Text(if (playing && !adjusted) "Stop" else "Bypassed") }
        OutlinedButton(enabled = available, onClick = { toggle(true) }) {
            Text(if (playing && adjusted) "Stop preview" else adjustedLabel)
        }
    }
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
        .map { TimelineSpan(it.span.takeId, it.span.sourceStart, it.span.sourceEnd) }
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
                TimelineSpan(replacement.id, 0L, replacement.frameCount, gainDb = adjustment,
                    matchGainDb = if (book.timeline.effects != null) adjustment else 0.0),
                fadeFrames,
            ).resolveRack()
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
    val secondJoin = range.start + (proposal?.spans?.filter { it.takeId == replacement?.id }?.sumOf { it.frameCount } ?: 0L)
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

@Composable
private fun DialogColumn(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

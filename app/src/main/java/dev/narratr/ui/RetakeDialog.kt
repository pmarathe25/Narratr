package dev.narratr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.TakeKind
import dev.narratr.data.SourceTake
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TimelineEditor
import dev.narratr.data.TimelineSpan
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
import kotlinx.coroutines.withContext

private fun ProjectSnapshot.unusedRetakes(): List<SourceTake> {
    val used = (sequenceOf(timeline) + undo.asSequence())
        .flatMap { it.spans.asSequence() }.map { it.takeId }.toSet()
    return takes.filter { it.kind == TakeKind.RETAKE && it.finished && it.frameCount > 0L && it.id !in used }
}

internal fun ProjectSnapshot.savedRetakeRange(): Selection? {
    val layout = TimelineLayout(timeline.spans)
    for (take in unusedRetakes().asReversed()) {
        val passage = take.retakePassage ?: continue
        val start = layout.frameOf(passage.start) ?: continue
        val end = layout.frameOf(passage.end, preferEnd = true) ?: continue
        if (TimelineEditor.retakePassage(timeline, start, end) == passage) return Selection(start, end)
    }
    return null
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RetakeDialog(
    book: ProjectSnapshot,
    range: Selection,
    capture: CaptureState,
    model: StudioModel,
    onStart: (CaptureMode) -> Unit,
    onDismiss: () -> Unit,
    onApplied: () -> Unit,
) {
    val context = LocalContext.current
    var baseline by rememberSaveable { mutableStateOf<String?>(null) }
    var baselinePhase by rememberSaveable { mutableStateOf(CapturePhase.Idle) }
    var recordingSeen by rememberSaveable { mutableStateOf(false) }
    var awaiting by rememberSaveable { mutableStateOf(false) }
    var fadeMs by rememberSaveable { mutableFloatStateOf(10f) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var showSaved by rememberSaveable { mutableStateOf(false) }
    var discardId by rememberSaveable { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    val passage = remember(book.timeline.spans, range) { TimelineEditor.retakePassage(book.timeline, range.start, range.end) }
    val session = capture.takeIf { it.projectId == book.id && it.mode is CaptureMode.Retake &&
        (it.mode.passage == null || it.mode.passage == passage) }
    val active = session?.isActive == true
    // The service can finish a retry before Room delivers its new take to the editor.
    val waitingForTake = awaiting && session?.takeId != null && session.takeId != baseline &&
        (session.phase == CapturePhase.Finished || session.phase == CapturePhase.Interrupted)
    val listening by model.listening.collectAsStateWithLifecycle()
    val playing = preview.takeIf { listening?.preview == true }
    val drafts = remember(book.takes, book.timeline.spans, book.undo, passage) {
        book.unusedRetakes().filter { it.retakePassage == null || it.retakePassage == passage }
    }
    var draftId by rememberSaveable(passage) {
        mutableStateOf(drafts.lastOrNull { it.retakePassage != null && it.retakePassage == passage }?.id)
    }
    var gain by remember(draftId) { mutableStateOf<Double?>(null) }
    val replacement = drafts.firstOrNull { it.id == draftId }
    val captured = drafts.firstOrNull { it.id == session?.takeId }
    val fadeFrames = ((fadeMs / 1000f) * SAMPLE_RATE).roundToLong()
    val adjustment = gain
    val proposal = remember(book.timeline, range, replacement, adjustment, fadeFrames) {
        if (replacement == null || adjustment == null) null else runCatching {
            TimelineEditor.retake(
                book.timeline, range.start, range.end,
                TimelineSpan(replacement.id, 0L, replacement.frameCount, gainDb = adjustment),
                fadeFrames,
            )
        }.getOrNull()
    }

    LaunchedEffect(session?.phase, session?.takeId, captured?.id, awaiting) {
        if (!awaiting || session == null) return@LaunchedEffect
        if (session.isActive) {
            recordingSeen = true
            return@LaunchedEffect
        }
        if (!recordingSeen && session.takeId == baseline && session.phase == baselinePhase) return@LaunchedEffect
        if (session.takeId != baseline && captured != null) {
            draftId = captured.id
            awaiting = false
            showSaved = false
        } else if (session.phase == CapturePhase.Failed || session.takeId == null) {
            session.message?.takeUnless { it == "Recording cancelled." }?.let(model::reportToolFailure)
            awaiting = false
        }
    }
    LaunchedEffect(replacement?.id) {
        if (replacement != null) {
            gain = try {
                withContext(Dispatchers.IO) {
                    model.renderer.estimateRetakeGain(book, range.start, range.end, replacement)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                model.reportToolFailure("Level matching could not be measured. Playback will use the captured level.")
                0.0
            }
        }
    }

    fun close() {
        if (active || applying) return
        model.stopPlayback()
        onDismiss()
    }

    fun record() {
        model.stopPlayback()
        baseline = capture.takeId
        baselinePhase = capture.phase
        recordingSeen = false
        awaiting = true
        onStart(CaptureMode.Retake(passage ?: return))
    }

    fun play(label: String, edited: ProjectSnapshot, start: Long, end: Long) {
        if (playing == label) {
            model.stopPlayback()
        } else {
            preview = label
            model.play(edited, start.coerceAtLeast(0L), end.coerceAtMost(edited.durationFrames), true, true)
        }
    }

    val windowWidth = LocalWindowInfo.current.containerSize.width
    val compact = with(LocalDensity.current) { windowWidth.toDp() < 600.dp }
    val lead = 3L * SAMPLE_RATE
    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = !compact),
    ) {
        Surface(
            modifier = if (compact) Modifier.fillMaxSize() else Modifier.widthIn(max = 580.dp).fillMaxWidth().heightIn(max = 660.dp),
            color = if (compact) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = if (compact) RectangleShape else MaterialTheme.shapes.extraLarge,
        ) {
            Column(
                modifier = (if (compact) Modifier.safeDrawingPadding() else Modifier).padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Retake passage", modifier = Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(onClick = ::close, enabled = !active && !applying) { Text("Close") }
                }
                Column(
                    Modifier.weight(1f, fill = compact).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("${clock(range.start, true)}–${clock(range.end, true)} · ${elapsed(range.length)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    when {
                        active -> {
                            CaptureControls(capture)
                            TextButton(enabled = capture.phase != CapturePhase.Saving, onClick = { discardId = capture.takeId }) {
                                Text("Discard recording")
                            }
                        }
                        waitingForTake -> Text("Preparing take…", style = MaterialTheme.typography.bodyLarge)
                        replacement != null -> {
                            Text("Review take · ${elapsed(replacement.frameCount)}", style = MaterialTheme.typography.titleMedium)
                            if (replacement.interrupted) Text("Recording was interrupted. The captured audio is available.",
                                color = MaterialTheme.colorScheme.error)
                            val edited = proposal?.let { book.copy(timeline = it) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val second = range.start + replacement.frameCount
                                if (range.start > 0L) {
                                    OutlinedButton(enabled = edited != null && !applying, onClick = {
                                        if (edited != null) play("start", edited, range.start - lead, range.start + lead)
                                    }) { Text(if (playing == "start") "Stop first join" else "Play first join") }
                                }
                                if (range.end < book.durationFrames) {
                                    OutlinedButton(enabled = edited != null && !applying, onClick = {
                                        if (edited != null) play("end", edited, second - lead, second + lead)
                                    }) { Text(if (playing == "end") "Stop second join" else "Play second join") }
                                }
                                if (range.start == 0L && range.end == book.durationFrames) {
                                    OutlinedButton(enabled = edited != null && !applying, onClick = {
                                        if (edited != null) play("take", edited, 0, edited.durationFrames)
                                    }) { Text(if (playing == "take") "Stop take" else "Play take") }
                                }
                            }
                            TextButton(onClick = { advanced = !advanced }) {
                                Text(if (advanced) "Hide join settings" else "Join settings")
                            }
                            if (advanced) {
                                Text(adjustment?.let { "Matched level %+.1f dB".format(Locale.ROOT, it) } ?: "Matching nearby narration…")
                                Text("Crossfade ${fadeMs.roundToInt()} ms")
                                Slider(
                                    value = fadeMs,
                                    onValueChange = {
                                        model.stopPlayback()
                                        fadeMs = it
                                    },
                                    valueRange = 0f..50f,
                                    enabled = !applying,
                                    modifier = Modifier.semantics {
                                        contentDescription = "Join crossfade"
                                        stateDescription = "${fadeMs.roundToInt()} milliseconds"
                                    },
                                )
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(enabled = !capture.isActive && !applying, onClick = ::record) { Text("Record another take") }
                                TextButton(enabled = !applying, onClick = { discardId = replacement.id }) { Text("Discard take") }
                            }
                        }
                        else -> {
                            if (range.start > 0L) OutlinedButton(onClick = { play("lead", book, range.start - lead, range.start) }) {
                                Text(if (playing == "lead") "Stop lead-in" else "Play lead-in")
                            }
                        }
                    }
                    val others = drafts.withIndex().filter { it.value.id != draftId }
                    if (!active && !waitingForTake && others.isNotEmpty()) {
                        TextButton(onClick = { showSaved = !showSaved }) {
                            Text(if (showSaved) "Hide saved takes" else "Saved takes (${others.size})")
                        }
                        if (showSaved) for ((index, take) in others.reversed()) {
                            OutlinedButton(onClick = {
                                model.stopPlayback()
                                draftId = take.id
                                awaiting = false
                                showSaved = false
                            }) { Text(if (take.retakePassage == null) "Unassigned take ${index + 1} · ${elapsed(take.frameCount)}"
                                else "Take ${index + 1} · ${elapsed(take.frameCount)}") }
                        }
                    }
                }
                ModalNotice(model)
                if (!active && !waitingForTake) {
                    if (replacement == null) {
                        Button(enabled = !capture.isActive && passage != null, onClick = ::record, modifier = Modifier.fillMaxWidth()) {
                            Text("Record replacement")
                        }
                    } else {
                        Button(enabled = proposal != null && !applying, onClick = {
                            val level = gain ?: return@Button
                            applying = true
                            model.stopPlayback()
                            model.action {
                                try {
                                    model.repository.applyRetake(book.id, range.start, range.end, replacement.id, level, fadeFrames)
                                    onApplied()
                                } finally {
                                    applying = false
                                }
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("Accept retake") }
                    }
                }
            }
        }
    }
    discardId?.let { id ->
        val recording = active && capture.takeId == id
        ConfirmDialog(
            title = if (recording) "Discard recording?" else "Discard this take?",
            message = "This will permanently delete the replacement audio.",
            action = "Discard",
            onDismiss = { discardId = null },
        ) {
            discardId = null
            model.stopPlayback()
            if (recording) {
                RecordingService.command(context, CaptureCommand.Cancel)
            } else {
                applying = true
                model.action {
                    try {
                        RecordingService.discardDraft(context, book.id, id)
                        if (draftId == id) draftId = null
                    } finally {
                        applying = false
                    }
                }
            }
        }
    }
}

package dev.narratr.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourcePosition
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TimelineSpan
import dev.narratr.data.coalesced
import kotlinx.coroutines.delay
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

@Composable
private fun DialogColumn(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

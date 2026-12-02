package dev.narratr.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.RetakeSelection
import dev.narratr.data.SourcePosition
import dev.narratr.data.TakeGroup
import dev.narratr.data.TakeRegion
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

private data class PassageOption(val range: Selection, val detail: String, val regionId: String? = null)

@Composable
internal fun CrossingSelectionDialog(
    conflict: RetakeSelection.Conflict,
    groups: List<TakeGroup>,
    nextStep: String,
    onDismiss: () -> Unit,
    onSelect: (Selection, String?) -> Unit,
) {
    val options = remember(conflict, groups) {
        val namesByGroup by lazy { groups.associate { it.id to it.versions.versionNames() } }
        val existing = conflict.regions.groupBy { Selection(it.start, it.end) }.flatMap { (range, regions) ->
            val names = regions.map { region ->
                if (regions.size == 1) "Existing passage"
                else {
                    val active = namesByGroup[region.id]?.get(region.activeId) ?: "Existing passage"
                    val parent = region.parent?.let { namesByGroup[it.regionId]?.get(it.versionId) }
                    if (parent == null) active else "$active · On $parent"
                }
            }
            regions.mapIndexed { index, region ->
                val name = names[index]
                val detail = if (names.indexOf(name) == names.lastIndexOf(name)) name else "Passage ${index + 1} · $name"
                PassageOption(range, detail, region.id)
            }
        }
        val new = conflict.uncovered.map { PassageOption(Selection(it.start, it.end), "New passage") }
        (existing + new).sortedBy { it.range.start }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose a passage") },
        text = {
            DialogColumn {
                Text(nextStep)
                Column {
                    options.forEach { option ->
                        PassageChoice(option.range, option.detail) { onSelect(option.range, option.regionId) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Adjust selection") } },
    )
}

@Composable
private fun PassageChoice(range: Selection, detail: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(range.timeLabel(), color = Paper, style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
                Text(detail, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint = Muted)
        }
    }
}

@Composable
internal fun OverlappingTakeDialog(overlaps: List<TakeRegion>, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Switch take?") },
        text = {
            DialogColumn {
                Text("You may hear different audio where the takes overlap.")
                overlaps.forEach {
                    Text(Selection(it.start, it.end).timeLabel(), color = Paper,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Switch take") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun TimeDialog(title: String, position: Long, duration: Long, onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    val initialFrame = rememberSaveable { position }
    val initialText = clock(initialFrame, true)
    var timestamp by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initialText, selection = TextRange(0, initialText.length)))
    }
    val input = if (timestamp.text == initialText) initialFrame else parseClock(timestamp.text)
    val frame = input?.takeIf { it in 0..duration }
    val invalid = timestamp.text.isNotBlank() && frame == null
    val field = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(timestamp, onValueChange = { timestamp = it },
                modifier = Modifier.fillMaxWidth().focusRequester(field),
                label = { Text("Book time") }, singleLine = true, isError = invalid,
                supportingText = {
                    Text(if (invalid) "Enter a time from 0:00 to ${clock(duration, true)}."
                        else "Enter seconds or a timestamp, such as 1:23:45.")
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { frame?.let(onConfirm) }))
            LaunchedEffect(Unit) { field.requestFocus() }
        },
        confirmButton = { TextButton(onClick = { frame?.let(onConfirm) }, enabled = frame != null) { Text("Go") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EffectPlaybackButtons(
    model: StudioModel,
    adjustment: Any,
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

    LaunchedEffect(adjustment) {
        if (adjusted && playing && adjustment != lastPlayedAdjustment) {
            // Rendering uses an immutable timeline. Replay the excerpt after the slider settles.
            delay(250)
            if (adjusted && model.listening.value?.preview == true && adjustment != lastPlayedAdjustment) {
                lastPlayedAdjustment = adjustment
                onPlay(true)
            }
        }
    }
    if (listening?.preparing == true) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
    if (playing && listening?.estimatedLevel == true) Text("Preview uses estimated loudness", style = MaterialTheme.typography.labelSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { toggle(true) }) {
            Text(if (playing && adjusted) "Stop" else "Play with effect")
        }
        OutlinedButton(onClick = { toggle(false) }) {
            Text(if (playing && !adjusted) "Stop" else "Play without effect")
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

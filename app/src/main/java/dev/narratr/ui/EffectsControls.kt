package dev.narratr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TimelineState

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EffectsControls(
    timeline: TimelineState,
    layout: TimelineLayout,
    range: Selection,
    enabled: Boolean,
    onTempoSettings: () -> Unit,
    onVolumeSettings: () -> Unit,
    onCleanupSettings: () -> Unit,
    onTempoToggle: (Boolean) -> Unit,
    onCleanupToggle: (Boolean) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val spans = remember(layout, range) { layout.intersecting(range.start, range.end) }
    val tempo = remember(spans) {
        effectState(spans.filter { it.span.rate != 1.0 }.map { it.span.tempoEnabled })
    }
    val cleanup = remember(spans, range, timeline.sections, timeline.cleanup) {
        val configured = if (timeline.sections.isEmpty()) {
            listOf(range).filter { timeline.cleanup.configured }
        } else {
            timeline.sections.mapIndexedNotNull { index, section ->
                val start = maxOf(section.frame, range.start)
                val end = minOf(timeline.sections.getOrNull(index + 1)?.frame ?: layout.duration, range.end)
                if (start < end && (section.cleanup ?: timeline.cleanup).configured) Selection(start, end) else null
            }
        }
        effectState(spans.filter { span -> configured.any { it.start < span.end && it.end > span.start } }
            .map { it.span.cleanupEnabled != false })
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton(onClick = { menu = true }, enabled = enabled) { Text("Effects") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Tempo settings") }, onClick = { menu = false; onTempoSettings() })
                DropdownMenuItem(text = { Text("Volume") }, onClick = { menu = false; onVolumeSettings() })
                DropdownMenuItem(text = { Text("Background noise") }, onClick = { menu = false; onCleanupSettings() })
            }
        }
        if (tempo != null) EffectChip("Tempo", tempo, enabled, onTempoToggle)
        if (cleanup != null) EffectChip("Cleanup", cleanup, enabled, onCleanupToggle)
    }
}

private enum class EffectState(val label: String) { On("On"), Off("Off"), Mixed("Mixed") }

private fun effectState(values: List<Boolean>): EffectState? = when {
    values.isEmpty() -> null
    values.all { it } -> EffectState.On
    values.none { it } -> EffectState.Off
    else -> EffectState.Mixed
}

@Composable
private fun EffectChip(label: String, state: EffectState, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    FilterChip(
        selected = state == EffectState.On,
        onClick = { onToggle(state != EffectState.On) },
        enabled = enabled,
        label = { Text(if (state == EffectState.Mixed) "$label · Mixed" else label) },
        modifier = Modifier.semantics { stateDescription = state.label },
    )
}

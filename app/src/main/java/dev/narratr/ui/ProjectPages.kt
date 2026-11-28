package dev.narratr.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ExportPage(
    modifier: Modifier,
    book: ProjectSnapshot,
    enabled: Boolean,
    recording: Boolean,
    sectionCount: Int,
    model: StudioModel,
    onRecord: () -> Unit,
    onExport: (sectionsOnly: Boolean) -> Unit,
    onDrive: () -> Unit,
) {
    val context = LocalContext.current
    val exporting by model.exporting.collectAsStateWithLifecycle()
    val lastExports by model.lastExports.collectAsStateWithLifecycle()
    val files = lastExports[book.id].orEmpty()
    val canExport = enabled && exporting == null
    var showFiles by remember(files) { mutableStateOf(false) }
    val duration = remember(book.timeline.spans) { book.durationFrames }
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("Export MP3", style = MaterialTheme.typography.titleLarge) }
        if (files.isNotEmpty()) {
            item {
                Text("Last export", style = MaterialTheme.typography.titleMedium)
                if (files.size > 1) TextButton(onClick = { showFiles = !showFiles }) {
                    Text(if (showFiles) "Hide files" else "Show ${files.size} files")
                }
            }
            if (files.size == 1 || showFiles) itemsIndexed(files, key = { _, uri -> uri.toString() }) { index, uri ->
                var name by remember(uri) { mutableStateOf<String?>(null) }
                LaunchedEffect(uri) {
                    name = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                                if (it.moveToFirst()) it.getString(0) else null
                            }
                        }.getOrNull()
                    }
                }
                TextButton(onClick = {
                    val open = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "audio/mpeg")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    try {
                        context.startActivity(open)
                    } catch (_: ActivityNotFoundException) {
                        model.report("Install an audio player to open this MP3.")
                    } catch (_: SecurityException) {
                        model.report("Open this MP3 from the location where you saved it.")
                    }
                }) {
                    Icon(Icons.Default.PlayArrow, contentDescription = "Open")
                    Text(name ?: "MP3 ${index + 1}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            item { HorizontalDivider(color = FineLine) }
        }
        if (recording) {
            item { Text("Finish the recording to export your audio.") }
        } else if (duration == 0L) {
            item { Text("Record narration before saving an MP3.") }
            if (enabled) item { Button(onClick = onRecord) { Text("Record narration") } }
        } else {
            item {
                Text("${clock(duration, precise = duration < SAMPLE_RATE)} · 48 kHz mono · 128 kbps", color = Muted)
                Text(normalizationLabel(book.timeline.normalizationLufs), color = Muted)
            }
            exporting?.takeIf { it.projectId != book.id }?.let { other ->
                item { Text("You can export this audiobook when the export of ${other.projectTitle} finishes.") }
            }
            item {
                Button(enabled = canExport, onClick = { onExport(false) }) { Text("Whole book") }
                Text("Choose a filename and save location.", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            if (sectionCount > 0) item {
                OutlinedButton(enabled = canExport, onClick = { onExport(true) }) { Text("One MP3 per section") }
                val count = if (sectionCount == 1) "1 numbered MP3" else "$sectionCount numbered MP3s"
                Text("Choose a folder for $count.", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
        }
        item { TextButton(onClick = onDrive) { Text("Drive backup") } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MasteringControls(
    sections: List<Section>,
    selected: Section?,
    hasAudio: Boolean,
    enabled: Boolean,
    lufs: Double?,
    onSelect: (String?) -> Unit,
    onCleanup: () -> Unit,
    onTempo: () -> Unit,
    onVolume: () -> Unit,
    onNormalize: () -> Unit,
) {
    Text("Section effects", style = MaterialTheme.typography.titleLarge)
    SectionPicker(sections, selected, onSelect)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(enabled = hasAudio && enabled, onClick = onCleanup) { Text("Background noise") }
        OutlinedButton(enabled = hasAudio && enabled, onClick = onVolume) { Text("Volume") }
        OutlinedButton(enabled = hasAudio && enabled, onClick = onTempo) { Text("Tempo") }
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = FineLine)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(normalizationLabel(lufs), Modifier.weight(1f), color = Muted)
        TextButton(enabled = enabled, onClick = onNormalize) { Text("Normalization") }
    }
}

@Composable
private fun SectionPicker(sections: List<Section>, selected: Section?, onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text("Apply to · ${selected?.title ?: "Whole book"}")
            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem(text = { Text("Whole book") }, onClick = { onSelect(null); expanded = false })
            sections.forEach { section ->
                DropdownMenuItem(text = { Text("${section.title} · ${clock(section.frame)}") },
                    onClick = { onSelect(section.id); expanded = false })
            }
        }
    }
}

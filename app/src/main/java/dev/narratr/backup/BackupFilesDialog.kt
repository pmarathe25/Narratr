package dev.narratr.backup

import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.narratr.data.ProjectRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupFilesDialog(projectId: String?, onDismiss: () -> Unit, onRestored: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val summaries by remember(context) { ProjectRepository.open(context).observeProjectSummaries() }
        .collectAsState(initial = emptyList())
    var choosingProject by rememberSaveable { mutableStateOf(false) }
    var savingProject by rememberSaveable { mutableStateOf<String?>(null) }
    var documentStatus by remember { mutableStateOf<String?>(null) }
    var documentJob by remember { mutableStateOf<Job?>(null) }
    fun transfer(status: String, action: suspend () -> Unit) {
        error = null
        documentStatus = status
        documentJob = scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                documentStatus = null
                throw cancelled
            } catch (failure: Exception) {
                documentStatus = null
                error = failure.localizedMessage ?: "Couldn’t transfer the backup file."
            } finally {
                documentJob = null
            }
        }
    }
    val saveDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = savingProject
        savingProject = null
        if (uri != null && id != null) transfer("Saving…") {
            withContext(Dispatchers.IO) {
                val descriptor = context.contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IOException("The selected provider could not open the backup file.")
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                    try {
                        // Cloud providers can return a write-only pipe. Existing regular files need truncation.
                        if (descriptor.statSize > 0) output.channel.truncate(0)
                        ProjectBackupFile(context).save(id, output)
                    } catch (failure: Exception) {
                        runCatching { descriptor.closeWithError("Incomplete Narratr backup") }
                        throw failure
                    }
                }
            }
            documentStatus = "Backup saved."
        }
    }
    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) transfer("Restoring…") {
            val id = withContext(Dispatchers.IO) {
                val source = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("The selected provider could not open the backup file.")
                source.use { ProjectBackupFile(context).restore(it) }
            }
            onRestored(id)
        }
    }
    fun saveFile(id: String) {
        choosingProject = false
        savingProject = id
        val name = summaries.find { it.id == id }?.title?.take(120)?.replace('/', '-') ?: "Audiobook"
        saveDocument.launch("$name.narratr")
    }
    if (choosingProject) {
        AlertDialog(onDismissRequest = { choosingProject = false }, title = { Text("Choose an audiobook") },
            text = {
                LazyColumn {
                    items(summaries, key = { it.id }) { project ->
                        TextButton(onClick = { saveFile(project.id) }) { Text(project.title) }
                    }
                }
            }, confirmButton = { TextButton(onClick = { choosingProject = false }) { Text("Cancel") } })
    }
    AlertDialog(
        onDismissRequest = { if (documentJob == null) onDismiss() },
        title = { Text("Backup files") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        val id = projectId ?: summaries.singleOrNull()?.id
                        if (id != null) saveFile(id) else choosingProject = true
                    }, enabled = documentJob == null && summaries.isNotEmpty()) { Text("Save backup file") }
                    TextButton(onClick = { openDocument.launch(arrayOf("*/*")) },
                        enabled = documentJob == null) { Text("Open backup file") }
                }
                documentStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (documentJob != null) TextButton(onClick = { documentJob?.cancel() }) { Text("Cancel") }
            else TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

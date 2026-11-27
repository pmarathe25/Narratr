package dev.narratr.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun ExportProgress(status: ExportStatus, onCancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(status.label, style = MaterialTheme.typography.labelLarge)
        val bar = Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics {
            contentDescription = "Export progress for ${status.projectTitle}"
        }
        if (status.fraction == null) {
            LinearProgressIndicator(modifier = bar)
        } else {
            LinearProgressIndicator(progress = { status.fraction }, modifier = bar)
        }
        if (status.canCancel) {
            TextButton(onClick = onCancel, modifier = Modifier.semantics {
                contentDescription = "Cancel export for ${status.projectTitle}"
            }) { Text("Cancel export") }
        }
    }
}

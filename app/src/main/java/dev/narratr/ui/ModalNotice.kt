package dev.narratr.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID

/** Keep an editing error visible in the dialog that owns the action, including across rotation. */
@Composable
internal fun ModalNotice(model: StudioModel) {
    val id = rememberSaveable { UUID.randomUUID().toString() }
    DisposableEffect(id, model) {
        model.attachTool(id)
        onDispose { model.detachTool(id) }
    }
    val notice by model.toolNotice.collectAsStateWithLifecycle()
    notice?.takeIf { it.toolId == id }?.let { error ->
        Text(
            error.message,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

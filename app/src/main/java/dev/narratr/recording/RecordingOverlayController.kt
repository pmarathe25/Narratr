package dev.narratr.recording

import android.content.Context
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.narratr.MainActivity
import dev.narratr.audio.RoomToneQuality
import dev.narratr.data.SAMPLE_RATE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class OverlayProject(
    val id: String,
    val title: String,
    val selection: CaptureRange? = null,
    val promptForRoomTone: Boolean = false,
)

internal data class OverlayRoomTone(
    val project: OverlayProject,
    val takeId: String?,
    val quality: RoomToneQuality? = null,
    val error: String? = null,
) {
    val usable: Boolean get() = takeId != null && quality != null && quality != RoomToneQuality.UNAVAILABLE
}

internal enum class OverlayStart { Take, RoomTone, DiscardSample }

internal class RecordingOverlayController(private val context: Context, scope: CoroutineScope) {
    private val overlay = RecordingOverlay(context, onStart = ::start, onControl = ::control)

    init {
        scope.launch {
            val appVisible = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
                .map { it.isAtLeast(Lifecycle.State.STARTED) }.distinctUntilChanged()
            val captures = RecordingService.state.distinctUntilChangedBy { capture ->
                Triple(capture.takeId, capture.phase, capture.capturedFrames / SAMPLE_RATE to capture.sections.lastOrNull()?.id)
            }
            val ready = combine(project, RecordingService.readyOverlay) { armed, id -> armed?.takeIf { it.id == id } }
            var outsideProject: String? = null
            combine(appVisible, ready, RecordingService.overlayTake, captures, RecordingService.overlayRoomTone) {
                    visible, armed, take, capture, sample ->
                if (!visible && armed != null) outsideProject = armed.id
                when {
                    visible -> {
                        overlay.close()
                        if (armed != null && armed.id == outsideProject) arm(null)
                        outsideProject = null
                    }
                    capture.isActive && capture.takeId == take -> overlay.update(capture)
                    !capture.isActive && armed != null -> overlay.ready(armed, sample?.takeIf { it.project == armed })
                    else -> overlay.close()
                }
            }.collect { }
        }
    }

    fun reposition() = overlay.reposition()

    private fun start(id: String, action: OverlayStart) {
        if (project.value?.id != id || RecordingService.state.value.isActive) return
        RecordingService.startFromOverlay(id, action)
    }

    private fun control(command: CaptureCommand, takeId: String) {
        val active = RecordingService.state.value
        if (!active.isActive || active.takeId != takeId) return
        if (command == CaptureCommand.Finish || command == CaptureCommand.Cancel && active.mode == CaptureMode.Retake) {
            // Open the audiobook while the overlay window is still visible.
            runCatching { context.startActivity(MainActivity.projectIntent(context, active.projectId)) }
                .onFailure { Log.w("RecordingOverlay", "Could not reopen the recording project", it) }
        }
        RecordingService.controlFromOverlay(command, takeId)
    }

    companion object {
        private val armedProject = MutableStateFlow<OverlayProject?>(null)
        val project = armedProject.asStateFlow()

        fun arm(project: OverlayProject?) {
            armedProject.value = project
        }
    }
}

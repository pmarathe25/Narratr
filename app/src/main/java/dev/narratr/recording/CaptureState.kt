package dev.narratr.recording

import dev.narratr.data.Section

data class CaptureRange(val start: Long, val end: Long, val regionId: String? = null)

sealed interface CaptureMode {
    data object Append : CaptureMode
    data object Retake : CaptureMode
    data class RoomTone(val recordingTakeId: String? = null) : CaptureMode
}

enum class CaptureCommand { PauseResume, NewSection, Finish, Cancel }

enum class CapturePhase { Idle, Starting, Recording, Paused, Saving, Finished, Interrupted, Failed }

data class CaptureState(
    val projectId: String? = null,
    val takeId: String? = null,
    val mode: CaptureMode? = null,
    val phase: CapturePhase = CapturePhase.Idle,
    val capturedFrames: Long = 0,
    val startFrame: Long = 0,
    val message: String? = null,
    val peaks: LivePeaks? = null,
    val sections: List<Section> = emptyList(),
    val roomToneTakeId: String? = null,
    val overlayRetakeRange: CaptureRange? = null,
) {
    val positionFrames: Long get() = startFrame + capturedFrames
    val isActive: Boolean get() = when (phase) {
        CapturePhase.Starting, CapturePhase.Recording, CapturePhase.Paused, CapturePhase.Saving -> true
        else -> false
    }
}

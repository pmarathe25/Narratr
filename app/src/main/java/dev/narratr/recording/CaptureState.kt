package dev.narratr.recording

import dev.narratr.data.RetakePassage

internal const val ROOM_TONE_SECONDS = 5

sealed interface CaptureMode {
    data object Append : CaptureMode
    data class Retake(val passage: RetakePassage? = null) : CaptureMode
    data class RoomTone(val recordingTakeId: String, val deferAssignment: Boolean = false) : CaptureMode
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
) {
    val positionFrames: Long get() = startFrame + capturedFrames
    val isActive: Boolean get() = when (phase) {
        CapturePhase.Starting, CapturePhase.Recording, CapturePhase.Paused, CapturePhase.Saving -> true
        else -> false
    }
}

package dev.narratr.recording

import android.content.Context
import androidx.annotation.StringRes
import dev.narratr.R

internal val CaptureState.statusLabel: Int
    @StringRes get() = when (phase) {
        CapturePhase.Starting -> R.string.capture_status_starting
        CapturePhase.Paused -> R.string.capture_status_paused
        CapturePhase.Saving -> R.string.capture_status_saving
        CapturePhase.Recording -> when (mode) {
            is CaptureMode.Retake -> R.string.capture_status_retake
            is CaptureMode.RoomTone -> R.string.capture_status_room
            else -> R.string.capture_status_recording
        }
        else -> R.string.capture_status_stopped
    }

internal val CaptureMode?.finishLabel: Int
    @StringRes get() = when (this) {
        is CaptureMode.Retake -> R.string.capture_finish_retake
        is CaptureMode.RoomTone -> R.string.capture_finish_sample
        else -> R.string.capture_finish
    }

internal val CaptureState.pauseLabel: Int
    @StringRes get() = if (phase == CapturePhase.Paused) R.string.capture_resume else R.string.capture_pause

internal fun CaptureState.elapsedLabel(context: Context): String =
    context.getString(R.string.capture_elapsed, elapsed(capturedFrames))

internal fun CaptureState.statusAndTime(context: Context): String =
    context.getString(R.string.capture_status_and_time, context.getString(statusLabel), elapsedLabel(context))

internal fun CaptureState.showsFloatingControls(appVisible: Boolean, overlayAllowed: Boolean): Boolean =
    !appVisible && overlayAllowed && mode == CaptureMode.Append &&
        (phase == CapturePhase.Recording || phase == CapturePhase.Paused || phase == CapturePhase.Saving)

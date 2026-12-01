package dev.narratr

import android.app.Application
import android.content.res.Configuration
import android.util.Log
import dev.narratr.backup.DriveBackup
import dev.narratr.recording.RecordingOverlayController
import dev.narratr.recording.RecordingService
import dev.narratr.data.ProjectRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class NarratrApplication : Application() {
    private lateinit var recordingOverlay: RecordingOverlayController

    override fun onCreate() {
        super.onCreate()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        recordingOverlay = RecordingOverlayController(this, scope)
        scope.launch(Dispatchers.IO) {
            try {
                RecordingService.recover(this@NarratrApplication)
                ProjectRepository.open(this@NarratrApplication).cleanupDeletedAudio()
            } catch (error: Exception) {
                Log.e("Narratr", "Could not recover the interrupted session", error)
            }
            DriveBackup.scheduleRecovery(this@NarratrApplication)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { recordingOverlay.reposition() }
    }
}

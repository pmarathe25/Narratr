package dev.narratr

import android.app.Application
import android.util.Log
import dev.narratr.backup.DriveBackup
import dev.narratr.recording.RecordingService
import dev.narratr.data.ProjectRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class NarratrApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                RecordingService.recover(this@NarratrApplication)
                ProjectRepository.open(this@NarratrApplication).cleanupDeletedAudio()
            } catch (error: Exception) {
                Log.e("Narratr", "Could not recover the interrupted session", error)
            }
            DriveBackup.scheduleRecovery(this@NarratrApplication)
        }
    }
}

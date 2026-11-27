package dev.narratr

import android.app.Application
import android.util.Log
import dev.narratr.recording.RecordingService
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
            } catch (error: Exception) {
                Log.e("Narratr", "Could not recover the interrupted session", error)
            }
        }
    }
}

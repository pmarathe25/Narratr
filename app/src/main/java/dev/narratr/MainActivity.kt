package dev.narratr

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import dev.narratr.ui.NarratrApp
import dev.narratr.ui.NarratrTheme
import dev.narratr.ui.StudioModel

class MainActivity : ComponentActivity() {
    private val studio by lazy { ViewModelProvider(this)[StudioModel::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val model = studio
        if (savedInstanceState == null) openNotificationProject(intent)
        setContent { NarratrTheme { NarratrApp(model) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openNotificationProject(intent)
    }

    override fun onStop() {
        if (!isChangingConfigurations) studio.stopPlayback()
        super.onStop()
    }

    private fun openNotificationProject(intent: Intent) {
        intent.getStringExtra(OPEN_PROJECT)?.let(studio::openExisting)
    }

    private companion object {
        const val OPEN_PROJECT = "dev.narratr.OPEN_PROJECT"
    }
}

package dev.narratr

import android.content.Context
import android.content.Intent
import android.net.Uri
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
        if (savedInstanceState != null) {
            model.open(savedInstanceState.getString(PROJECT_ID))
        } else {
            openRequestedProject(intent)
        }
        setContent { NarratrTheme { NarratrApp(model) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openRequestedProject(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(PROJECT_ID, studio.projectId.value)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (!isChangingConfigurations) studio.stopPlayback()
        super.onStop()
    }

    private fun openRequestedProject(intent: Intent) {
        intent.getStringExtra(OPEN_PROJECT)?.let(studio::openExisting)
    }

    internal companion object {
        private const val PROJECT_ID = "projectId"
        private const val OPEN_PROJECT = "dev.narratr.OPEN_PROJECT"

        fun projectIntent(context: Context, projectId: String?) = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply {
                if (projectId != null) {
                    putExtra(OPEN_PROJECT, projectId)
                    data = Uri.Builder().scheme("narratr").authority("project").appendPath(projectId).build()
                }
            }
    }
}

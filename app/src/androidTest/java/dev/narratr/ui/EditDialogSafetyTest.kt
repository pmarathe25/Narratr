package dev.narratr.ui

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import dev.narratr.MainActivity
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class EditDialogSafetyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ui.runOnUiThread { ViewModelProvider(ui.activity)[StudioModel::class.java] }

    private fun open(snapshot: ProjectSnapshot): ProjectSnapshot {
        val studio = model
        val book = runBlocking { studio.repository.restoreProject(snapshot) }
        ui.runOnUiThread { studio.open(book.id) }
        ui.waitUntil(15_000) { runCatching { ui.onNodeWithContentDescription("Project actions").assertExists() }.isSuccess }
        return book
    }

    @Test
    fun rangeErrorsAndMixedSpeedsRequireAnExplicitChoice() {
        val rate = SAMPLE_RATE.toLong()
        val file = File.createTempFile("tempo-", ".pcm", ui.activity.filesDir)
        RandomAccessFile(file, "rw").use { it.setLength(rate * 8) }
        val voice = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(file.name, rate * 4)), finished = true)
        val timeline = TimelineState(
            spans = listOf(TimelineSpan(voice.id, 0, rate * 2), TimelineSpan(voice.id, rate * 2, rate * 4, rate = 2.0)),
            sections = listOf(Section("intro", "Opening", 0)),
        )
        val book = open(ProjectSnapshot("fixture", "Mixed speeds fixture", listOf(voice), timeline))
        ui.onNodeWithText("Select range").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Enter times").performSemanticsAction(SemanticsActions.OnClick)
        val end = ui.onNodeWithText("End time")
        end.performTextReplacement("0")
        ui.onNodeWithText("End must be later than start.").assertExists()
        ui.onNode(hasText("Set range") and isNotEnabled()).assertExists()
        end.performTextReplacement("3")
        ui.onNodeWithText("Set range").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Tempo").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Mixed speeds").assertExists()
        ui.onNode(hasText("Apply tempo") and isNotEnabled()).assertExists()
        ui.onNodeWithText("Use recorded speed").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNode(hasText("Apply tempo") and isEnabled()).assertExists()
        ui.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
        val repository = model.repository
        assertEquals(timeline.spans, runBlocking { repository.getProject(book.id)!!.timeline.spans })
    }

}

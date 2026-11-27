package dev.narratr.backup

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import dev.narratr.MainActivity
import dev.narratr.ui.StudioModel
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test

class BackupsNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun selectedTabAndOriginatingBookSurviveActivityRecreation() {
        val studio = ui.runOnUiThread { ViewModelProvider(ui.activity)[StudioModel::class.java] }
        val book = runBlocking { studio.repository.createProject("Navigation ${UUID.randomUUID()}") }
        ui.runOnUiThread { studio.open(book.id) }
        ui.waitUntil(10_000) {
            ui.onAllNodesWithContentDescription("Project actions").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Project actions").performClick()
        ui.onNodeWithText("Backups").performClick()
        ui.onNodeWithText("Back up").assertIsSelected()
        val backups = ui.runOnUiThread { ViewModelProvider(ui.activity)[BackupsModel::class.java] }
        val initialDestination = backups.destination
        ui.onNodeWithText("Restore").performClick()
        assertEquals(BackupsTab.Restore, studio.backupsTab.value)
        ui.activityRule.scenario.recreate()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Restore").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Restore").assertIsSelected()
        val retained = ui.runOnUiThread { ViewModelProvider(ui.activity)[BackupsModel::class.java] }
        assertSame(backups, retained)
        assertEquals(initialDestination, retained.destination)
        ui.onNodeWithContentDescription("Navigate up").performClick()
        ui.onNodeWithContentDescription("Project actions").assertExists()
        assertEquals(book.id, studio.projectId.value)
    }
}

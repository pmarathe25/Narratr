package dev.narratr.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WaveformGestureTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pinchStaysAnchoredAcrossMovesAndScrubCommitsOnLift() {
        val book = ProjectSnapshot("book", "Book")
        val capture = CaptureState(book.id, "take", CaptureMode.Append, CapturePhase.Recording,
            capturedFrames = SAMPLE_RATE * 20L)
        val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        var window by mutableStateOf(WaveWindow(SAMPLE_RATE * 3L, SAMPLE_RATE * 12L))
        var preview by mutableStateOf(-1L)
        val seeks = mutableListOf<Long>()
        var selections = 0
        compose.setContent {
            val cache = remember { WaveformCache(AudioRenderer(files)) }
            Column {
                Waveform(book, cache, window, capture.capturedFrames, preview, capture, emptyList(), false,
                    null, { preview = it }, { seeks.add(it) }, { window = it }, { selections++ })
            }
        }
        val wave = compose.onNodeWithContentDescription("Waveform,", substring = true)
        wave.performTouchInput {
            down(0, Offset(width * .4f, centerY))
            down(1, Offset(width * .6f, centerY))
            updatePointerTo(0, Offset(width * .35f, centerY))
            updatePointerTo(1, Offset(width * .65f, centerY))
            move()
        }
        compose.waitForIdle()
        wave.performTouchInput {
            updatePointerTo(0, Offset(width * .3f, centerY))
            updatePointerTo(1, Offset(width * .7f, centerY))
            move()
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertEquals(6.0, window.length.toDouble() / SAMPLE_RATE, .01)
            assertEquals(9.0, window.frame(.5f).toDouble() / SAMPLE_RATE, .01)
            assertTrue(seeks.isEmpty())
        }
        wave.performTouchInput {
            down(Offset(width * .2f, centerY))
            moveTo(Offset(width * .75f, centerY))
        }
        compose.runOnIdle {
            assertEquals(window.frame(.75f).toDouble(), preview.toDouble(), 10.0)
            assertTrue(seeks.isEmpty())
        }
        wave.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(listOf(preview), seeks)
            assertEquals(0, selections)
        }
    }
}

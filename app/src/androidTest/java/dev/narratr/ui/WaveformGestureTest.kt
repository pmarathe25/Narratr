package dev.narratr.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.AudioEffect
import dev.narratr.data.CUT_TAKE_VERSION
import dev.narratr.data.TakeRegion
import dev.narratr.data.EffectKind
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.data.changeEffect
import dev.narratr.data.passage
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

    @Test fun pointTakesAtTimelineEdgesSelectTheTappedRegionAndOtherTapsSeek() {
        val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val book = ProjectSnapshot("points", "Point takes")
        var duration by mutableLongStateOf(0L)
        var coincident by mutableStateOf(false)
        val sought = mutableListOf<Long>()
        val selected = mutableListOf<Pair<String, Long>>()
        compose.setContent {
            val point = TakeRegion(if (duration == 0L) "empty" else "end", duration, duration, CUT_TAKE_VERSION, emptyList())
            val points = if (coincident) listOf(point, point.copy(id = "another")) else listOf(point)
            Column {
                Waveform(book, remember { WaveformCache(AudioRenderer(files)) }, WaveWindow(0, maxOf(duration, DEFAULT_WINDOW)),
                    duration, 0L, null, emptyList(), false, null, { sought += it }, {}, null,
                    takeMarkers = takeMarkers(points), onPointTake = { selected += it.id to it.start })
            }
        }
        compose.onNodeWithContentDescription("Waveform").performTouchInput {
            down(Offset(40.dp.toPx(), height - 40.dp.toPx()))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf("empty" to 0L), selected)
            duration = DEFAULT_WINDOW
        }
        val wave = compose.onNodeWithContentDescription("Waveform,", substring = true)
        wave.performTouchInput {
            down(Offset(width - 40.dp.toPx(), height - 40.dp.toPx()))
            up()
            down(Offset(width * .25f, height - 10.dp.toPx()))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf("empty" to 0L, "end" to DEFAULT_WINDOW), selected)
            assertEquals(listOf(DEFAULT_WINDOW / 4), sought)
            coincident = true
        }
        wave.performTouchInput {
            down(Offset(width - 2.dp.toPx(), height - 20.dp.toPx()))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf("empty" to 0L, "end" to DEFAULT_WINDOW, "another" to DEFAULT_WINDOW), selected)
            assertEquals(listOf(DEFAULT_WINDOW / 4), sought)
        }
    }

    @Test fun theVisiblePartOfAVeryShortTakeMarkerSeeksInsideTheTake() {
        val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val book = ProjectSnapshot("short-take", "Short take")
        val window = WaveWindow(0, DEFAULT_WINDOW)
        val start = window.frame(.5f)
        val take = TakeRegion("take", start, start + 1, "active", emptyList())
        val sought = mutableListOf<Long>()
        compose.setContent {
            Column {
                Waveform(book, remember { WaveformCache(AudioRenderer(files)) }, window, window.end,
                    0, null, emptyList(), false, null, { sought += it }, {}, null, takeMarkers = takeMarkers(listOf(take)))
            }
        }
        val wave = compose.onNodeWithContentDescription("Waveform,", substring = true)
        wave.performTouchInput {
            val mark = centerX + 1.dp.toPx()
            down(Offset(mark, height - 2.dp.toPx()))
            up()
            down(Offset(mark, centerY))
            up()
        }
        compose.runOnIdle {
            assertEquals(start, sought[0])
            assertTrue(sought[1] > take.end)
        }
    }

    @Test fun overlappingTakeMarkersUseSeparateLanesAndHitTheirOwnSpots() {
        val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val book = ProjectSnapshot("overlap", "Overlapping takes")
        val window = WaveWindow(0, DEFAULT_WINDOW)
        val range = TakeRegion("range", window.frame(.25f), window.frame(.75f), "active", emptyList())
        val point = TakeRegion("point", window.frame(.5f), window.frame(.5f), CUT_TAKE_VERSION, emptyList(), colorIndex = 1)
        val shortRange = TakeRegion("short", point.start, point.start + 2, "active", emptyList(), colorIndex = 2)
        val markers = takeMarkers(listOf(range, point, shortRange))
        assertEquals(listOf(0, 1, 2), markers.map { it.lane })
        assertEquals(3, markers.map { it.ink }.distinct().size)
        assertEquals(markers.drop(1).map { it.ink }, takeMarkers(listOf(point, shortRange)).map { it.ink })
        val sought = mutableListOf<Long>()
        compose.setContent {
            Column {
                Waveform(book, remember { WaveformCache(AudioRenderer(files)) }, window, window.end,
                    0, null, emptyList(), false, null, { sought += it }, {}, null, takeMarkers = markers)
            }
        }
        compose.onNodeWithContentDescription("Waveform,", substring = true).performTouchInput {
            val nearPoint = centerX + 4.dp.toPx()
            down(Offset(nearPoint, height - 20.dp.toPx()))
            up()
            down(Offset(nearPoint, height - 2.dp.toPx()))
            up()
            down(Offset(centerX + 1.dp.toPx(), height - 26.dp.toPx()))
            up()
        }
        compose.runOnIdle {
            assertEquals(point.start, sought[0])
            assertTrue(sought[1] > point.start && sought[1] < range.end)
            assertEquals(shortRange.end - 1, sought[2])
        }
    }

    @Test fun inspectingLiveAudioRestoresPositionAndMarkMode() {
        val restore = StateRestorationTester(compose)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = StudioModel(app)
        val book = ProjectSnapshot("inspect", "Recording")
        val capture = CaptureState(book.id, "take", CaptureMode.Append, CapturePhase.Recording,
            capturedFrames = SAMPLE_RATE * 60L)
        restore.setContent {
            Editor(book, capture, model, onBack = {}, onSettings = {}, onExport = { _, _ -> })
        }
        val wave = compose.onNodeWithContentDescription("Waveform,", substring = true)
        wave.performSemanticsAction(SemanticsActions.SetProgress) { it(.25f) }
        compose.onNodeWithText("0:15.0").assertExists()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("0:15.0").assertExists()
        compose.onNodeWithText("Mark live").assertExists()
        compose.onNodeWithText("Back to live").assertExists()
    }

    @Test fun rulerSelectsInEitherDirectionWithoutSeekingOrHolding() {
        val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val window = WaveWindow(SAMPLE_RATE * 2L, SAMPLE_RATE * 8L)
        var selected by mutableStateOf<Selection?>(null)
        val finished = mutableListOf<Selection>()
        compose.setContent {
            Column {
                Waveform(ProjectSnapshot("p", "Passage"), remember { WaveformCache(AudioRenderer(files)) },
                    window, window.end, 0, null, emptyList(), false, selected,
                    { error("Unexpected seek") }, {}, { selected = it }, { finished += it })
            }
        }
        val ruler = compose.onNodeWithContentDescription("Timeline ruler")
        val rulerHeight = ruler.fetchSemanticsNode().size.height
        for ((from, to) in listOf(.25f to .75f, .75f to .25f)) {
            compose.runOnIdle { selected = null }
            ruler.performTouchInput {
                down(Offset(width * from, centerY))
                moveTo(Offset(width * to, centerY))
                up()
            }
            compose.runOnIdle { assertEquals(Selection(window.frame(.25f), window.frame(.75f)), selected) }
            compose.onNodeWithContentDescription("Selection start 0:04.000").assertIsDisplayed()
            compose.onNodeWithContentDescription("Selection end 0:08.000").assertIsDisplayed()
            assertEquals(rulerHeight, ruler.fetchSemanticsNode().size.height)
        }
        ruler.performTouchInput {
            down(Offset(width * .75f + 1f, centerY))
            moveTo(Offset(width * .875f, centerY))
            up()
        }
        compose.runOnIdle { assertEquals(Selection(window.frame(.25f), window.frame(.875f)), selected) }
        ruler.performTouchInput {
            down(Offset(width * .25f - 1f, centerY))
            moveTo(Offset(width * .125f, centerY))
            up()
        }
        compose.runOnIdle {
            assertEquals(Selection(window.frame(.125f), window.frame(.875f)), selected)
            assertEquals(4, finished.size)
            assertEquals(selected, finished.last())
            selected = Selection(5L * SAMPLE_RATE, 5L * SAMPLE_RATE + SAMPLE_RATE / 100)
        }
        val start = compose.onNodeWithContentDescription("Selection start 0:05.000").fetchSemanticsNode().boundsInRoot
        val end = compose.onNodeWithContentDescription("Selection end 0:05.010").fetchSemanticsNode().boundsInRoot
        assertTrue(start.right < end.left)
        compose.runOnIdle { selected = Selection(SAMPLE_RATE.toLong(), 4L * SAMPLE_RATE) }
        compose.onNodeWithText("‹ 0:01").assertIsDisplayed()
        compose.onNodeWithContentDescription("Selection end 0:04.000").assertIsDisplayed()
    }

    @Test fun overlappingSelectionBandsKeepTheirNumbersAndAllLanesAreReachable() {
        val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val duration = 10L * SAMPLE_RATE
        val timeline = TimelineState(spans = listOf(TimelineSpan("voice", 0, duration)))
        val layout = TimelineLayout(timeline.spans)
        val ranges = (1..4).map { layout.passage(it.toLong() * SAMPLE_RATE, duration) }
        val marked = timeline.copy(effectSelections = ranges)
            .changeEffect(AudioEffect(EffectKind.GAIN, ranges.first(), 2.0))
            .changeEffect(AudioEffect(EffectKind.NOISE, ranges[1], 0.5, enabled = false))
        val book = ProjectSnapshot("book", "Overlaps", timeline = marked)
        val opened = mutableListOf<Int>()
        compose.setContent {
            Column {
                Waveform(book, remember { WaveformCache(AudioRenderer(files)) }, WaveWindow(0, duration),
                    duration, 0, null, emptyList(), false, null, {}, {}, {},
                    onSavedSelection = { opened += it })
            }
        }
        val ruler = compose.onNodeWithContentDescription("Timeline ruler")
        fun expect(text: String) = ruler.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text))
        expect("Selection 1, effects enabled. Selection 2, effects off. Selection 3, saved range")
        ruler.performTouchInput {
            down(Offset(centerX, height - 19.dp.toPx()))
            up()
        }
        compose.onNodeWithContentDescription("Show 1 more selection").performClick()
        expect("Selection 4, saved range")
        ruler.performTouchInput {
            down(Offset(centerX, height - 6.dp.toPx()))
            up()
        }
        compose.runOnIdle { assertEquals(listOf(2, 4), opened) }
        compose.onNodeWithContentDescription("Show 3 more selections").performClick()
        expect("Selection 1, effects enabled. Selection 2, effects off. Selection 3, saved range")
    }

    @Test fun pinchStaysAnchoredAndOneFingerDragOnlyPans() {
        val book = ProjectSnapshot("book", "Book")
        val capture = CaptureState(book.id, "take", CaptureMode.Append, CapturePhase.Recording,
            capturedFrames = SAMPLE_RATE * 20L)
        val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        var window by mutableStateOf(WaveWindow(SAMPLE_RATE * 3L, SAMPLE_RATE * 12L))
        var playhead by mutableStateOf(SAMPLE_RATE * 9L)
        val seeks = mutableListOf<Long>()
        var selection by mutableStateOf<Selection?>(null)
        compose.setContent {
            val cache = remember { WaveformCache(AudioRenderer(files)) }
            Column {
                Waveform(book, cache, window, capture.capturedFrames, playhead, capture, emptyList(), false,
                    selection, { playhead = it; seeks.add(it) }, { window = it }, { selection = it })
            }
        }
        val wave = compose.onNodeWithContentDescription("Waveform,", substring = true)
        val overview = compose.onNodeWithContentDescription("Waveform overview")
        overview.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Showing 0:03 to 0:15 of 0:20"))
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
        val beforeDrag = window
        wave.performTouchInput {
            down(Offset(width * .2f, centerY))
            moveTo(Offset(width * .75f, centerY))
        }
        compose.runOnIdle {
            assertEquals(beforeDrag.pan(.55f, capture.capturedFrames).start.toDouble(), window.start.toDouble(), 10.0)
            assertEquals(SAMPLE_RATE * 9L, playhead)
            assertTrue(seeks.isEmpty())
        }
        wave.performTouchInput { up() }
        compose.runOnIdle {
            assertTrue(seeks.isEmpty())
            assertEquals(null, selection)
        }
        wave.performTouchInput {
            down(Offset(width * .5f, centerY))
            up()
        }
        compose.runOnIdle { assertEquals(listOf(window.frame(.5f)), seeks) }

        compose.runOnIdle {
            assertEquals(null, selection)
            window = WaveWindow(0L, capture.capturedFrames)
        }
        overview.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Entire waveform"))
    }
}

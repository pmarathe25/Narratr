package dev.narratr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.recording.CaptureState
import dev.narratr.recording.PEAK_FRAMES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sqrt

private const val PEAK_COUNT = 420

internal class WaveformCache(private val renderer: AudioRenderer) {
    private val windows = object : LinkedHashMap<WindowKey, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WindowKey, FloatArray>?): Boolean = size > 12
    }

    fun key(book: ProjectSnapshot, start: Long, end: Long) = WindowKey(
        book.id, book.timeline.spans, book.timeline.joins, book.timeline.cleanup, book.timeline.sections, book.takes, start, end,
    )

    suspend fun load(book: ProjectSnapshot, key: WindowKey): FloatArray {
        synchronized(windows) { windows[key] }?.let { return it }
        val start = key.start
        val end = key.end
        if (end <= start) return FloatArray(PEAK_COUNT)
        val peaks = withContext(Dispatchers.Default) {
            val scope = currentCoroutineContext()
            val result = FloatArray(PEAK_COUNT)
            val duration = end - start
            val whole = duration / PEAK_COUNT
            val remainder = duration % PEAK_COUNT
            val boundaries = LongArray(PEAK_COUNT) { index ->
                val bins = index + 1
                whole * bins + (remainder * bins + PEAK_COUNT - 1) / PEAK_COUNT
            }
            var relativeFrame = 0L
            var bin = 0
            var peak = 0
            renderer.render(book, start, end, checkActive = { scope.ensureActive() }) { samples, count ->
                var offset = 0
                while (offset < count) {
                    val frames = (boundaries[bin] - relativeFrame).coerceIn(0L, (count - offset).toLong()).toInt()
                    for (index in offset until offset + frames) peak = maxOf(peak, abs(samples[index].toInt()))
                    offset += frames
                    relativeFrame += frames
                    if (relativeFrame >= boundaries[bin] && bin < result.lastIndex) {
                        result[bin++] = peak / 32768f
                        peak = 0
                    }
                }
            }
            result[bin] = peak / 32768f
            result
        }
        synchronized(windows) { windows[key] = peaks }
        return peaks
    }

    data class WindowKey(
        val projectId: String,
        val spans: List<dev.narratr.data.TimelineSpan>,
        val joins: List<dev.narratr.data.TimelineJoin>,
        val cleanup: dev.narratr.data.CleanupSettings,
        val sections: List<Section>,
        val takes: List<dev.narratr.data.SourceTake>,
        val start: Long,
        val end: Long,
    )
}

private data class WaveformData(val start: Long, val end: Long, val peaks: FloatArray)

@Composable
internal fun Waveform(
    book: ProjectSnapshot,
    cache: WaveformCache,
    window: WaveWindow,
    total: Long,
    playhead: Long,
    capture: CaptureState?,
    sections: List<Section>,
    following: Boolean,
    selection: Selection?,
    onScrub: (Long) -> Unit,
    onSeek: (Long) -> Unit,
    onWindow: (WaveWindow) -> Unit,
    onSelect: ((Selection) -> Unit)?,
) {
    val (start, length) = window
    val end = window.end
    // Keep the saved part of a moving live window cached while new peaks arrive.
    val savedDuration = remember(book.timeline.spans) { book.durationFrames }
    val savedEnd = minOf(end, savedDuration, capture?.startFrame ?: Long.MAX_VALUE)
    val savedStart = if (following) (savedEnd - length).coerceAtLeast(0) else minOf(start, savedEnd)
    val key = remember(book, savedStart, savedEnd) { cache.key(book, savedStart, savedEnd) }
    var wave by remember(book.timeline.spans, book.timeline.cleanup, book.timeline.joins) { mutableStateOf<WaveformData?>(null) }
    var failed by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key) {
        if (savedEnd > savedStart) {
            try {
                wave = WaveformData(savedStart, savedEnd, cache.load(book, key))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    val measured = wave
    val loading = !failed && start < savedEnd && (measured == null || measured.start > start || measured.end < savedEnd)
    var showLoading by remember(loading) { mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (loading) {
            delay(200)
            showLoading = true
        }
    }
    val currentPlayhead = rememberUpdatedState(playhead)
    val currentSelection = rememberUpdatedState(selection)
    val currentWindow by rememberUpdatedState(window)
    val duration by rememberUpdatedState(total)
    val scrub by rememberUpdatedState(onScrub)
    val seek by rememberUpdatedState(onSeek)
    val transform by rememberUpdatedState(onWindow)
    val select by rememberUpdatedState(onSelect)

    TimeRuler(window, total, selection, onSelect)
    Box(Modifier.fillMaxWidth().height(124.dp).clip(RoundedCornerShape(5.dp)).background(MeterInk.copy(alpha = .045f))) {
        Box(
            Modifier.fillMaxSize()
                .semantics {
                    contentDescription = "Waveform, ${clock(start)} to ${clock(end)}"
                    if (total > 0) {
                        stateDescription = clock(playhead, true)
                        progressBarRangeInfo = ProgressBarRangeInfo((playhead.toDouble() / total).toFloat().coerceIn(0f, 1f), 0f..1f)
                        setProgress { fraction ->
                            seek((total * fraction.coerceIn(0f, 1f).toDouble()).roundToLong())
                            true
                        }
                        val anchor = if (playhead in start..end) ((playhead - start).toDouble() / length).toFloat() else .5f
                        fun zoom(scale: Float): Boolean {
                            val next = window.transform(scale, anchor, anchor, maxOf(total, end))
                            transform(next)
                            return next != window
                        }
                        customActions = listOf(
                            CustomAccessibilityAction("Zoom in") { zoom(2f) },
                            CustomAccessibilityAction("Zoom out") { zoom(.5f) },
                        )
                    }
                }
                .pointerInput(book.id, capture?.takeId) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        var view = currentWindow
                        var dragging = false
                        var multiTouch = false
                        var selecting = false
                        var lastScrub: Long? = null
                        val width = size.width.coerceAtLeast(1).toFloat()
                        do {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.count { it.pressed }
                            if (event.changes.any { it.isConsumed }) break
                            if (pressed >= 2) {
                                if (!multiTouch) lastScrub?.let { seek(it) }
                                multiTouch = true
                                val before = event.calculateCentroid(useCurrent = false)
                                val after = event.calculateCentroid()
                                if (before.x.isFinite() && after.x.isFinite()) {
                                    view = view.transform(event.calculateZoom(), before.x / width, after.x / width,
                                        maxOf(duration, view.end))
                                    transform(view)
                                }
                                event.changes.forEach { it.consume() }
                            } else if (!multiTouch) {
                                val finger = event.changes.first()
                                val delta = finger.position - down.position
                                if (!dragging && abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) > abs(delta.x)) break
                                if (!dragging && abs(delta.x) > viewConfiguration.touchSlop) {
                                    dragging = true
                                    selecting = select != null && finger.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                                }
                                if (dragging || !finger.pressed) {
                                    val target = view.frame(finger.position.x / width).coerceAtMost(duration)
                                    if (selecting) {
                                        val range = Selection.between(view.frame(down.position.x / width).coerceAtMost(duration), target)
                                        if (range.length > 0) select?.invoke(range)
                                    } else if (finger.pressed) {
                                        scrub(target)
                                        lastScrub = target
                                    } else seek(target)
                                    finger.consume()
                                }
                            }
                        } while (pressed > 0)
                    }
                }
                .drawWithCache {
                    fun x(frame: Long) = ((frame - start).toDouble() / length * size.width).toFloat()
                    val mid = size.height / 2
                    val stride = 3.dp.toPx()
                    val savedPath = Path()
                    val livePath = Path()
                    val stroke = Stroke(stride * .62f, cap = StrokeCap.Round)
                    val saved = measured
                    val live = capture?.peaks
                    val columns = kotlin.math.ceil(size.width / stride).toInt()
                    for (column in 0 until columns) {
                        val left = window.frame(column.toFloat() / columns)
                        val right = window.frame((column + 1f) / columns)
                        if (left >= total) break
                        var level = 0f
                        val hasSaved = saved != null && right > saved.start && left < saved.end
                        if (hasSaved) {
                            val scale = saved.peaks.size.toDouble() / (saved.end - saved.start)
                            val first = ((left - saved.start) * scale).toInt().coerceAtLeast(0)
                            val last = kotlin.math.ceil((right - saved.start) * scale).toInt().coerceAtMost(saved.peaks.size)
                            for (i in first until last) level = maxOf(level, saved.peaks[i])
                        }
                        val inTake = capture != null && right > capture.startFrame
                        if (live != null && inTake) {
                            val first = ((left - capture.startFrame).coerceAtLeast(0) / PEAK_FRAMES).toInt()
                            val last = minOf(live.size.toLong(), (right - capture.startFrame + PEAK_FRAMES - 1) / PEAK_FRAMES).toInt()
                            for (i in first until last) level = maxOf(level, live[i])
                        }
                        if (!hasSaved && (!inTake || live == null)) continue
                        val height = (sqrt(level) * mid * .84f).coerceAtLeast(1.dp.toPx())
                        val at = (column + .5f) * size.width / columns
                        val path = if (inTake) livePath else savedPath
                        path.moveTo(at, mid - height)
                        path.lineTo(at, mid + height)
                    }
                    onDrawBehind {
                        repeat(33) { step ->
                            val at = size.width * step / 32
                            val major = step % 4 == 0
                            val tick = (if (major) 7.dp else 3.dp).toPx()
                            if (major) drawLine(MeterMuted.copy(alpha = .16f), Offset(at, 0f), Offset(at, size.height))
                            drawLine(MeterMuted, Offset(at, 0f), Offset(at, tick))
                            drawLine(MeterMuted, Offset(at, size.height - tick), Offset(at, size.height))
                        }
                        drawLine(MeterMuted.copy(alpha = .55f), Offset(0f, mid), Offset(size.width, mid))
                        currentSelection.value?.let {
                            val left = x(it.start).coerceIn(0f, size.width)
                            val right = x(it.end).coerceIn(0f, size.width)
                            if (right > left) drawRect(MeterInk.copy(alpha = .18f), Offset(left, 0f), Size(right - left, size.height))
                        }
                        drawPath(savedPath, MeterInk, style = stroke)
                        drawPath(livePath, MeterLive, style = stroke)
                        for (section in sections) {
                            if (section.frame in start..end) {
                                val at = x(section.frame)
                                drawLine(MeterInk, Offset(at, 0f), Offset(at, 16.dp.toPx()), 2.dp.toPx())
                            }
                        }
                        for (flag in book.timeline.flags) {
                            if (flag.frame in start..end) drawCircle(MeterLive, 3.dp.toPx(), Offset(x(flag.frame), size.height - 8.dp.toPx()))
                        }
                        val playhead = currentPlayhead.value
                        if (total > 0 && playhead in start..end) {
                            val at = x(playhead).coerceIn(1f, (size.width - 1f).coerceAtLeast(1f))
                            drawLine(MeterInk, Offset(at, 0f), Offset(at, size.height), 1.5.dp.toPx())
                            drawCircle(MeterInk, 4.dp.toPx(), Offset(at, 3.dp.toPx()))
                        }
                    }
                },
        )
        if (showLoading) CircularProgressIndicator(
            Modifier.align(Alignment.Center).size(20.dp).semantics { contentDescription = "Loading waveform" },
            strokeWidth = 2.dp,
        )
        if (failed) Text("Waveform unavailable", Modifier.align(Alignment.Center), color = MeterLive)
    }
}

@Composable
private fun TimeRuler(window: WaveWindow, total: Long, selection: Selection?, onSelect: ((Selection) -> Unit)?) {
    val select by rememberUpdatedState(onSelect)
    val view by rememberUpdatedState(window)
    val duration by rememberUpdatedState(total)
    val currentSelection by rememberUpdatedState(selection)
    val enabled = onSelect != null && total > 0
    val gesture = if (!enabled) Modifier else Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val bounds = view
            val width = size.width.coerceAtLeast(1).toFloat()
            fun distanceTo(frame: Long): Float {
                if (frame !in bounds.start..bounds.end) return Float.POSITIVE_INFINITY
                val x = ((frame - bounds.start).toDouble() / bounds.length * width).toFloat()
                return abs(x - down.position.x)
            }
            val anchor = currentSelection?.let { range ->
                val left = distanceTo(range.start)
                val right = distanceTo(range.end)
                when {
                    minOf(left, right) > 18.dp.toPx() -> null
                    left <= right -> range.end
                    else -> range.start
                }
            } ?: bounds.frame(down.position.x / width).coerceAtMost(duration)
            fun update(x: Float) {
                val range = Selection.between(anchor, bounds.frame(x / width).coerceAtMost(duration))
                if (range.length > 0) select?.invoke(range)
            }
            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            update(drag.position.x)
            horizontalDrag(drag.id) { change ->
                update(change.position.x)
                change.consume()
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
        .background(MeterInk.copy(alpha = .08f)).semantics { contentDescription = "Timeline ruler" }.then(gesture)
        .drawWithCache {
            fun x(frame: Long) = ((frame - window.start).toDouble() / window.length * size.width).toFloat().coerceIn(0f, size.width)
            onDrawBehind {
                if (selection != null) {
                    val left = x(selection.start)
                    drawRect(MeterInk.copy(alpha = .18f), Offset(left, 0f), Size(x(selection.end) - left, size.height))
                }
                repeat(17) { tick ->
                    val at = size.width * tick / 16
                    val height = if (tick % 4 == 0) 10.dp.toPx() else 5.dp.toPx()
                    drawLine(MeterMuted, Offset(at, size.height - height), Offset(at, size.height))
                }
                fun handle(frame: Long) {
                    if (frame in window.start..window.end) {
                        val at = x(frame)
                        drawLine(MeterInk, Offset(at, 0f), Offset(at, size.height), 2.dp.toPx())
                        drawCircle(MeterInk, 4.dp.toPx(), Offset(at, size.height - 6.dp.toPx()))
                    }
                }
                selection?.let {
                    handle(it.start)
                    handle(it.end)
                }
            }
        }) {
        Row(Modifier.fillMaxWidth().align(Alignment.Center).padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween) {
            for (frame in listOf(window.start, window.frame(.5f), window.end)) {
                Text(clock(frame, precise = window.length < 4L * SAMPLE_RATE),
                    color = MeterInk, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

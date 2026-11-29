package dev.narratr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.BandStyle
import dev.narratr.data.SelectionEffectBand
import dev.narratr.data.selectionEffectBands
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TakeRegion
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

private const val PEAK_COUNT = 840
private const val EXACT_PEAK_WINDOW = 90L * SAMPLE_RATE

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
            if (end - start > EXACT_PEAK_WINDOW) {
                return@withContext renderer.waveformOverview(book, start, end, PEAK_COUNT) { scope.ensureActive() }
            }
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
    onSeek: (Long) -> Unit,
    onWindow: (WaveWindow) -> Unit,
    onSelect: ((Selection) -> Unit)?,
    onSelectionFinished: (Selection) -> Unit = {},
    takeRegions: List<TakeRegion> = emptyList(),
    expandedRegion: String? = null,
    onTakeRegion: (String) -> Unit = {},
    onChooseTakePoint: (Long) -> Unit = {},
) {
    val (start, length) = window
    val end = window.end
    // Keep the saved part of a moving live window cached while new peaks arrive.
    val savedDuration = remember(book.timeline.spans) { book.durationFrames }
    val savedLimit = minOf(savedDuration, capture?.startFrame ?: Long.MAX_VALUE)
    val visibleSavedEnd = minOf(end, savedLimit)
    // Reuse adjacent peaks during a drag and only fetch again when crossing a bucket.
    val padding = (length / 2).coerceIn(1L, DEFAULT_WINDOW)
    val bucket = start / padding * padding
    val savedStart = if (following) (visibleSavedEnd - length).coerceAtLeast(0)
        else (bucket - padding).coerceIn(0L, savedLimit)
    val savedEnd = if (following) visibleSavedEnd else minOf(savedLimit, bucket + length + 2 * padding)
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
    val loading = !failed && start < visibleSavedEnd &&
        (measured == null || measured.start > start || measured.end < visibleSavedEnd)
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
    val visibleRegions = remember(takeRegions, window) { takeRegions.filter { it.isVisibleIn(window) } }
    val pointFrames = remember(visibleRegions) { visibleRegions.filter { it.start == it.end }.groupBy { it.start } }
    val hitRegions by rememberUpdatedState(visibleRegions)
    val choosePoint by rememberUpdatedState(onChooseTakePoint)
    val openRegion by rememberUpdatedState(onTakeRegion)
    val seek by rememberUpdatedState(onSeek)
    val transform by rememberUpdatedState(onWindow)
    val layout = remember(book.timeline.spans) { TimelineLayout(book.timeline.spans) }
    val visibleSpans = remember(layout, window) { layout.intersecting(start, end) }

    val flagMeasurer = rememberTextMeasurer()
    val bands = remember(layout, book.timeline.effects, book.timeline.sections, book.timeline.cleanup,
        book.timeline.effectSelections, book.timeline.selectionMarkers) {
        book.timeline.selectionEffectBands(layout)
    }
    val visibleBands = remember(bands, window) { bands.filter { it.start < window.end && it.end > window.start } }
    val emptyEdit = total == 0L && capture == null && visibleRegions.isNotEmpty()
    TimeRuler(window, total, selection, onSelect, onSelectionFinished, visibleBands, emptyEdit)
    Box(Modifier.fillMaxWidth().height(124.dp).clip(RoundedCornerShape(5.dp)).background(MeterInk.copy(alpha = .045f))) {
        Box(
            Modifier.fillMaxSize()
                .semantics {
                    contentDescription = if (total > 0) "Waveform, ${clock(start)} to ${clock(end)}" else "Waveform"
                    val actions = mutableListOf<CustomAccessibilityAction>()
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
                        actions += CustomAccessibilityAction("Zoom in") { zoom(2f) }
                        actions += CustomAccessibilityAction("Zoom out") { zoom(.5f) }
                    }
                    pointFrames.minByOrNull { abs(it.key - playhead) }?.let { (frame, points) ->
                        actions += CustomAccessibilityAction("Open takes at ${clock(frame, true)}") {
                            if (points.size == 1) openRegion(points.first().id) else choosePoint(frame)
                            true
                        }
                    }
                    customActions = actions
                }
                .pointerInput(book.id, capture?.takeId) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (duration == 0L && hitRegions.isEmpty()) return@awaitEachGesture
                        val initial = currentWindow
                        var view = initial
                        var dragging = false
                        var multiTouch = false
                        val width = size.width.coerceAtLeast(1).toFloat()
                        do {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.count { it.pressed }
                            if (event.changes.any { it.isConsumed }) break
                            if (pressed >= 2) {
                                multiTouch = true
                                val before = event.calculateCentroid(useCurrent = false)
                                val after = event.calculateCentroid()
                                if (duration != 0L && before.x.isFinite() && after.x.isFinite()) {
                                    val next = view.transform(event.calculateZoom(), before.x / width, after.x / width,
                                        maxOf(duration, view.end))
                                    if (next != view) {
                                        view = next
                                        transform(view)
                                    }
                                }
                                event.changes.forEach { it.consume() }
                            } else if (!multiTouch) {
                                val finger = event.changes.first()
                                val delta = finger.position - down.position
                                if (!dragging && abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) > abs(delta.x)) break
                                if (!dragging && abs(delta.x) > viewConfiguration.touchSlop) {
                                    dragging = true
                                }
                                if (dragging || !finger.pressed) {
                                    if (dragging) {
                                        if (duration == 0L) break
                                        val next = initial.pan(delta.x / width, maxOf(duration, initial.end))
                                        if (next != view) {
                                            view = next
                                            transform(view)
                                        }
                                    } else {
                                        val frame = initial.frame(finger.position.x / width).coerceAtMost(duration)
                                        val bottom = size.height - down.position.y
                                        val points = if (bottom <= 48.dp.toPx()) {
                                            val target = minOf(48.dp.toPx(), width)
                                            hitRegions.filter { it.start == it.end }.mapNotNull { region ->
                                                val at = ((region.start - initial.start).toDouble() / initial.length * width).toFloat()
                                                val edge = (at - target / 2f).coerceIn(0f, width - target)
                                                if (finger.position.x in edge..(edge + target)) region to abs(finger.position.x - at) else null
                                            }
                                        } else emptyList()
                                        val point = points.minByOrNull { it.second }?.first
                                        val bracket = if (point == null && bottom <= 24.dp.toPx())
                                            hitRegions.filter { frame in it.start until it.end }.minByOrNull { it.end - it.start }
                                        else null
                                        when {
                                            point != null && points.count { it.first.start == point.start } > 1 -> choosePoint(point.start)
                                            point != null -> openRegion(point.id)
                                            bracket != null -> openRegion(bracket.id)
                                            duration != 0L -> seek(frame)
                                        }
                                    }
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
                    val radius = 4.5.dp.toPx()
                    val pointHead = Path().apply {
                        moveTo(0f, -radius)
                        lineTo(radius, 0f)
                        lineTo(0f, radius)
                        lineTo(-radius, 0f)
                        close()
                    }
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
                    val flags = sections.filter { it.frame in start..end }.map { chapter ->
                        chapter to flagMeasurer.measure(AnnotatedString(chapter.markerNumber.toString()),
                            TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    }
                    onDrawBehind {
                        repeat(9) { step ->
                            val at = size.width * step / 8
                            drawLine(MeterMuted.copy(alpha = .16f), Offset(at, 0f), Offset(at, size.height))
                        }
                        drawLine(MeterMuted.copy(alpha = .55f), Offset(0f, mid), Offset(size.width, mid))
                        for (band in visibleBands) {
                            val left = x(maxOf(start, band.start))
                            val right = x(minOf(end, band.end))
                            if (band.style == BandStyle.Enabled) drawRect(selectionInk(band.number).copy(alpha = .065f), Offset(left, 0f), Size(right - left, size.height))
                        }
                        currentSelection.value?.let {
                            val left = x(it.start).coerceIn(0f, size.width)
                            val right = x(it.end).coerceIn(0f, size.width)
                            if (right > left) drawRect(MeterInk.copy(alpha = .18f), Offset(left, 0f), Size(right - left, size.height))
                        }
                        drawPath(savedPath, MeterInk, style = stroke)
                        drawPath(livePath, MeterLive, style = stroke)
                        flags.forEachIndexed { index, (chapter, number) ->
                            val ink = sectionInk(chapter.markerNumber)
                            val at = x(chapter.frame)
                            val room = (flags.getOrNull(index + 1)?.first?.let { x(it.frame) } ?: size.width) - at
                            val width = minOf(room, number.size.width + 8.dp.toPx()).coerceAtLeast(1.dp.toPx())
                            drawLine(ink, Offset(at, 0f), Offset(at, 20.dp.toPx()), 2.dp.toPx())
                            drawRect(ink, Offset(at, 0f), Size(width - 1.dp.toPx(), number.size.height.toFloat()))
                            if (width > number.size.width + 3.dp.toPx()) drawText(number, color = MeterFace,
                                topLeft = Offset(at + 3.dp.toPx(), 0f))
                        }
                        for ((span, left, right) in visibleSpans) {
                            val from = x(left).coerceAtLeast(0f)
                            val to = x(right).coerceAtMost(size.width)
                            if (span.rate != 1.0) {
                                val tone = if (span.tempoEnabled) MeterLive else MeterLive.copy(alpha = .35f)
                                drawLine(tone, Offset(from, 1.dp.toPx()), Offset(to, 1.dp.toPx()), 2.dp.toPx())
                            }
                            if (span.cleanupEnabled == false) {
                                drawLine(MeterMuted, Offset(from, 4.dp.toPx()), Offset(to, 4.dp.toPx()), 2.dp.toPx())
                            }
                        }
                        val playhead = currentPlayhead.value
                        if (total > 0 && playhead in start..end) {
                            val at = x(playhead).coerceIn(1f, (size.width - 1f).coerceAtLeast(1f))
                            drawLine(MeterInk, Offset(at, 0f), Offset(at, size.height), 1.5.dp.toPx())
                            drawCircle(MeterInk, 4.dp.toPx(), Offset(at, 3.dp.toPx()))
                        }
                        for (region in visibleRegions) {
                            val left = x(region.start).coerceAtLeast(0f)
                            val right = x(region.end).coerceAtMost(size.width)
                            val ink = if (region.id == expandedRegion) TakeInk else TakeInk.copy(alpha = .8f)
                            val base = size.height - 2.dp.toPx()
                            if (region.start == region.end) {
                                val at = left.coerceIn(0f, size.width)
                                val center = at.coerceIn(minOf(radius, size.width / 2), maxOf(size.width - radius, size.width / 2))
                                val head = base - 12.dp.toPx()
                                drawLine(ink, Offset(at, base), Offset(at, head), 2.dp.toPx())
                                drawLine(ink, Offset(at, head), Offset(center, head), 2.dp.toPx())
                                translate(center, head) { drawPath(pointHead, ink) }
                                continue
                            }
                            drawLine(ink, Offset(left, base), Offset(maxOf(right, left + 2.dp.toPx()), base), 2.dp.toPx())
                            if (region.start >= start) drawLine(ink, Offset(left, base - 6.dp.toPx()), Offset(left, base), 2.dp.toPx())
                            if (region.end <= end) drawLine(ink, Offset(right, base - 6.dp.toPx()), Offset(right, base), 2.dp.toPx())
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
    if (total > 0) WaveformOverview(window, total)
}

@Composable
private fun TimeRuler(window: WaveWindow, total: Long, selection: Selection?, onSelect: ((Selection) -> Unit)?,
                      onSelectionFinished: (Selection) -> Unit, bands: List<SelectionEffectBand>, emptyEdit: Boolean) {
    val measurer = rememberTextMeasurer()
    val finish by rememberUpdatedState(onSelectionFinished)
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
            var finalRange: Selection? = null
            fun update(x: Float) {
                val range = Selection.between(anchor, bounds.frame(x / width).coerceAtMost(duration))
                if (range.length > 0) {
                    finalRange = range
                    select?.invoke(range)
                }
            }
            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            update(drag.position.x)
            val completed = horizontalDrag(drag.id) { change ->
                update(change.position.x)
                change.consume()
            }
            if (completed) finalRange?.let(finish)
        }
    }
    val lanes = remember(bands) { bands.map { it.lane }.distinct().sorted() }
    var page by remember(lanes) { mutableStateOf(0) }
    val visibleLanes = lanes.drop(page * 3).take(3)
    val pageBands = remember(bands, visibleLanes) { bands.filter { it.lane in visibleLanes } }
    val hiddenCount = remember(bands, visibleLanes) { bands.filterNot { it.lane in visibleLanes }.distinctBy { it.number }.size }
    val laneHeight = with(LocalDensity.current) { maxOf(13.dp, 11.sp.toDp()) }
    val trackHeight = laneHeight * visibleLanes.size
    Box(Modifier.fillMaxWidth().height(maxOf(48.dp, 32.dp + trackHeight)).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
        .background(MeterInk.copy(alpha = .08f)).semantics {
            contentDescription = "Timeline ruler"
            if (pageBands.isNotEmpty()) stateDescription = pageBands.groupBy { it.number }.entries.take(12).joinToString(". ") { (number, segments) ->
                val states = segments.map { it.style }.distinct().joinToString(", ") {
                    when (it) {
                        BandStyle.Plain -> "saved range"
                        BandStyle.Enabled -> "effects enabled"
                        BandStyle.Bypassed -> "effects bypassed"
                        BandStyle.Overridden -> "effects overridden"
                    }
                }
                "Selection $number, $states"
            }
        }.then(gesture)
        .drawWithCache {
            fun x(frame: Long) = ((frame - window.start).toDouble() / window.length * size.width).toFloat().coerceIn(0f, size.width)
            val type = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold)
            val labels = pageBands.map { band ->
                val text = if (band.style == BandStyle.Plain) "${band.number}" else "${band.number} FX"
                band to measurer.measure(AnnotatedString(text), type)
            }
            val dotted = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx()))
            onDrawBehind {
                if (selection != null) {
                    val left = x(selection.start)
                    drawRect(MeterInk.copy(alpha = .18f), Offset(left, 0f), Size(x(selection.end) - left, size.height))
                }
                repeat(if (emptyEdit) 1 else 17) { tick ->
                    val at = size.width * tick / 16
                    val height = if (tick % 4 == 0) 10.dp.toPx() else 5.dp.toPx()
                    drawLine(MeterMuted, Offset(at, size.height - height), Offset(at, size.height))
                }
                for ((band, label) in labels) {
                    val left = x(band.start)
                    val width = (x(band.end) - left - 1.dp.toPx()).coerceAtLeast(1.dp.toPx())
                    val top = size.height - trackHeight.toPx() + visibleLanes.indexOf(band.lane) * laneHeight.toPx()
                    val height = laneHeight.toPx() - 1.dp.toPx()
                    val origin = Offset(left, top)
                    val area = Size(width, height)
                    val ink = selectionInk(band.number)
                    when (band.style) {
                        BandStyle.Enabled -> drawRect(ink, origin, area)
                        BandStyle.Plain -> drawLine(ink, Offset(left, top + height), Offset(left + width, top + height))
                        BandStyle.Bypassed, BandStyle.Overridden -> {
                            drawRect(MeterFace, origin, area)
                            drawRect(ink, origin, area, style = Stroke(1.dp.toPx(),
                                pathEffect = dotted.takeIf { band.style == BandStyle.Overridden }))
                        }
                    }
                    if (width > label.size.width + 5.dp.toPx()) drawText(label,
                        color = if (band.style == BandStyle.Enabled) MeterFace else ink,
                        topLeft = Offset(left + 3.dp.toPx(), top + (height - label.size.height) / 2))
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
        Row(Modifier.fillMaxWidth().align(Alignment.TopCenter).height(if (lanes.isEmpty()) 48.dp else 32.dp).padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            val ticks = if (emptyEdit) listOf(0L) else listOf(window.start, window.frame(.5f), window.end)
            for (frame in ticks) {
                if (frame == window.frame(.5f) && hiddenCount > 0) {
                    Text("+$hiddenCount ›", Modifier.clip(RoundedCornerShape(6.dp)).background(MeterFace)
                        .clickable(role = Role.Button, onClickLabel = "Show more selection lanes") {
                            page = (page + 1) % ((lanes.size + 2) / 3)
                        }.semantics { contentDescription = if (hiddenCount == 1) "Show 1 more selection" else "Show $hiddenCount more selections" }.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = MeterInk, style = MaterialTheme.typography.labelMedium)
                } else Text(clock(frame, precise = window.length < 4L * SAMPLE_RATE),
                    color = MeterInk, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun WaveformOverview(window: WaveWindow, total: Long) {
    val from = (window.start.toDouble() / total).coerceIn(0.0, 1.0)
    val to = (window.end.toDouble() / total).coerceIn(from, 1.0)
    Canvas(Modifier.padding(top = 5.dp).fillMaxWidth().height(3.dp)
        .semantics {
            contentDescription = "Waveform overview"
            stateDescription = if (from == 0.0 && to == 1.0) "Entire waveform"
            else "Showing ${clock(window.start)} to ${clock(minOf(window.end, total))} of ${clock(total)}"
        },
    ) {
        val radius = CornerRadius(size.height / 2)
        val visibleWidth = ((to - from) * size.width).toFloat().coerceIn(minOf(size.width, size.height), size.width)
        val left = (from * size.width).toFloat().coerceAtMost(size.width - visibleWidth)
        drawRoundRect(MeterInk.copy(alpha = .18f), cornerRadius = radius)
        drawRoundRect(if (from == 0.0 && to == 1.0) MeterMuted.copy(alpha = .3f) else MeterInk, topLeft = Offset(left, 0f), size = Size(visibleWidth, size.height), cornerRadius = radius)
    }
}

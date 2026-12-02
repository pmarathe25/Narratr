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
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.layout.Layout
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.coalesced
import dev.narratr.data.CleanupSettings
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.BandStyle
import dev.narratr.data.SelectionEffectBand
import dev.narratr.data.selectionEffectBands
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TimelineJoin
import dev.narratr.data.TimelineSpan
import dev.narratr.data.SourceTake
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
private val TakeMarkerMinWidth = 2.dp
private val TakeLaneSpacing = 12.dp
private val TakeLaneInset = 2.dp
private val TakePointStem = 6.dp

private fun Density.hitTakeMarker(
    markers: List<TakeMarker>, window: WaveWindow, width: Float, tapX: Float, bottom: Float, frame: Long,
): TakeRegion? {
    fun x(at: Long) = ((at - window.start).toDouble() / window.length * width).toFloat()
    fun aboveLane(lane: Int) = bottom - (TakeLaneInset + TakeLaneSpacing * lane).toPx()
    val direct = markers.asSequence().filter { (region, lane) ->
        val above = aboveLane(lane)
        val left = x(maxOf(region.start, window.start))
        if (region.start == region.end) {
            abs(tapX - left) <= 8.dp.toPx() && above in -3.dp.toPx()..(TakePointStem + 6.dp).toPx()
        } else {
            above in -3.dp.toPx()..6.dp.toPx() &&
                tapX >= left && tapX < maxOf(x(region.end), left + TakeMarkerMinWidth.toPx())
        }
    }.minWithOrNull(compareBy<TakeMarker> { (region, lane) ->
        val center = if (region.start == region.end) TakePointStem.toPx() else 0f
        abs(aboveLane(lane) - center)
    }.thenBy { (region) -> if (frame in region.start..region.end) 0 else 1 })?.region
    if (direct != null) return direct

    // Keep a larger touch target for pins when the tap missed the marker drawn on every lane.
    val target = minOf(48.dp.toPx(), width)
    return markers.asSequence().filter { (region, lane) ->
        val edge = (x(region.start) - target / 2f).coerceIn(0f, width - target)
        region.start == region.end && tapX in edge..(edge + target) && aboveLane(lane) in -10.dp.toPx()..46.dp.toPx()
    }.minByOrNull { (region, lane) ->
        abs(tapX - x(region.start)) + abs(aboveLane(lane) - TakePointStem.toPx())
    }?.region
}

internal class WaveformCache(private val renderer: AudioRenderer) {
    private val windows = object : LinkedHashMap<WindowKey, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WindowKey, FloatArray>?): Boolean = size > 12
    }

    fun key(book: ProjectSnapshot, start: Long, end: Long) =
        WindowKey(source(book, end - start > EXACT_PEAK_WINDOW), start, end)

    fun source(book: ProjectSnapshot, overview: Boolean): Source {
        val timeline = book.timeline
        if (overview) {
            val spans = timeline.spans.map {
                TimelineSpan(it.takeId, it.sourceStart, it.sourceEnd, rate = it.playbackRate, gainDb = it.gainDb)
            }.coalesced()
            return Source(book.id, spans, emptyList(), null, emptyList(), book.takes)
        }
        val legacy = timeline.effects == null
        val sections = if (legacy && timeline.sections.any { it.cleanup != null }) {
            timeline.sections.map { it.frame to it.cleanup }
        } else emptyList()
        return Source(book.id, timeline.spans, timeline.joins, timeline.cleanup.takeIf { legacy }, sections, book.takes)
    }

    suspend fun load(book: ProjectSnapshot, key: WindowKey): FloatArray {
        synchronized(windows) { windows[key] }?.let { return it }
        val start = key.start
        val end = key.end
        if (end <= start) return FloatArray(PEAK_COUNT)
        val peaks = withContext(Dispatchers.Default) {
            val scope = currentCoroutineContext()
            if (end - start > EXACT_PEAK_WINDOW) {
                val overview = book.copy(timeline = book.timeline.copy(spans = key.source.spans))
                return@withContext renderer.waveformOverview(overview, start, end, PEAK_COUNT) { scope.ensureActive() }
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

    data class WindowKey(val source: Source, val start: Long, val end: Long)

    data class Source(
        val projectId: String,
        val spans: List<TimelineSpan>,
        val joins: List<TimelineJoin>,
        val legacyCleanup: CleanupSettings?,
        val legacySections: List<Pair<Long, CleanupSettings?>>,
        val takes: List<SourceTake>,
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
    onSavedSelection: (Int) -> Unit = {},
    takeMarkers: List<TakeMarker> = emptyList(),
    currentTakeIds: Set<String> = emptySet(),
    onPointTake: ((TakeRegion) -> Unit)? = null,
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
    val overview = savedEnd - savedStart > EXACT_PEAK_WINDOW
    val source = remember(book.id, book.takes, book.timeline.spans, book.timeline.joins, book.timeline.cleanup,
        book.timeline.sections, book.timeline.effects == null, overview) { cache.source(book, overview) }
    val key = remember(source, savedStart, savedEnd) { WaveformCache.WindowKey(source, savedStart, savedEnd) }
    var wave by remember(key.source) { mutableStateOf<WaveformData?>(null) }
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
    val visibleMarkers = remember(takeMarkers, window) { takeMarkers.filter { it.region.isVisibleIn(window) } }
    val takeStarts = remember(visibleMarkers, start) { visibleMarkers.map { maxOf(it.region.start, start) }.distinct() }
    val hitMarkers by rememberUpdatedState(visibleMarkers)
    val extraLanes = remember(takeMarkers) { ((takeMarkers.maxOfOrNull { it.lane } ?: 0) - 3).coerceAtLeast(0) }
    val seek by rememberUpdatedState(onSeek)
    val selectPointTake by rememberUpdatedState(onPointTake)
    val transform by rememberUpdatedState(onWindow)
    val layout = remember(book.timeline.spans) { TimelineLayout(book.timeline.spans) }
    val visibleSpans = remember(layout, window) { layout.intersecting(start, end) }

    val flagMeasurer = rememberTextMeasurer()
    val bands = remember(layout, book.timeline.effects, book.timeline.sections, book.timeline.cleanup,
        book.timeline.effectSelections, book.timeline.selectionMarkers) {
        book.timeline.selectionEffectBands(layout)
    }
    val visibleBands = remember(bands, window) { bands.filter { it.start < window.end && it.end > window.start } }
    val emptyEdit = total == 0L && capture == null && visibleMarkers.isNotEmpty()
    TimeRuler(window, total, selection, onSelect, onSelectionFinished, onSavedSelection, visibleBands, emptyEdit)
    Box(Modifier.fillMaxWidth().height(124.dp + TakeLaneSpacing * extraLanes)
        .clip(RoundedCornerShape(5.dp)).background(MeterInk.copy(alpha = .045f))) {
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
                    takeStarts.sortedBy { abs(it - playhead) }.take(3).forEach { frame ->
                        actions += CustomAccessibilityAction("Go to takes at ${clock(frame, true)}") {
                            seek(frame)
                            true
                        }
                    }
                    customActions = actions
                }
                .pointerInput(book.id, capture?.takeId) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (duration == 0L && hitMarkers.isEmpty()) return@awaitEachGesture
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
                                        val hit = hitTakeMarker(hitMarkers, initial, width, finger.position.x, size.height - down.position.y, frame)
                                        when {
                                            hit == null -> if (duration != 0L) seek(frame)
                                            hit.start != hit.end -> seek(frame.coerceIn(hit.start, hit.end - 1))
                                            else -> selectPointTake?.invoke(hit) ?: seek(hit.start)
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
                            level = maxOf(level, live.peakIn(first, last))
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
                        for (marker in visibleMarkers) {
                            val (region, lane) = marker
                            val left = x(region.start).coerceAtLeast(0f)
                            val right = x(region.end).coerceAtMost(size.width)
                            val ink = if (region.id in currentTakeIds) marker.ink else marker.ink.copy(alpha = .8f)
                            val base = size.height - (TakeLaneInset + TakeLaneSpacing * lane).toPx()
                            if (region.start == region.end) {
                                val at = left.coerceIn(0f, size.width)
                                val center = at.coerceIn(minOf(radius, size.width / 2), maxOf(size.width - radius, size.width / 2))
                                val head = base - TakePointStem.toPx()
                                drawLine(ink, Offset(at, base), Offset(at, head), 2.dp.toPx())
                                drawLine(ink, Offset(at, head), Offset(center, head), 2.dp.toPx())
                                translate(center, head) { drawPath(pointHead, ink) }
                                continue
                            }
                            drawLine(ink, Offset(left, base), Offset(maxOf(right, left + TakeMarkerMinWidth.toPx()), base), 2.dp.toPx())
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
                      onSelectionFinished: (Selection) -> Unit, onSavedSelection: (Int) -> Unit,
                      bands: List<SelectionEffectBand>, emptyEdit: Boolean) {
    val measurer = rememberTextMeasurer()
    val finish by rememberUpdatedState(onSelectionFinished)
    val select by rememberUpdatedState(onSelect)
    val view by rememberUpdatedState(window)
    val duration by rememberUpdatedState(total)
    val currentSelection by rememberUpdatedState(selection)
    val openSelection by rememberUpdatedState(onSavedSelection)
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
    val currentBands by rememberUpdatedState(pageBands)
    val currentLanes by rememberUpdatedState(visibleLanes)
    val tap = if (!enabled || pageBands.isEmpty()) Modifier else Modifier.pointerInput(laneHeight) {
        awaitEachGesture {
            awaitFirstDown()
            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
            val frame = view.frame(up.position.x / size.width.coerceAtLeast(1))
            val lanesAtTap = currentLanes
            val trackTop = size.height - laneHeight.toPx() * lanesAtTap.size
            val lane = if (up.position.y >= trackTop) lanesAtTap.getOrNull(((up.position.y - trackTop) / laneHeight.toPx()).toInt())
                else null
            val hits = currentBands.filter { frame in it.start until it.end }
            val band = hits.firstOrNull { it.lane == lane } ?: hits.firstOrNull() ?: return@awaitEachGesture
            up.consume()
            openSelection(band.number)
        }
    }
    Box(Modifier.fillMaxWidth().height(maxOf(48.dp, 32.dp + trackHeight)).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
        .background(MeterInk.copy(alpha = .08f)).semantics {
            contentDescription = "Timeline ruler"
            if (pageBands.isNotEmpty()) stateDescription = pageBands.groupBy { it.number }.entries.take(12).joinToString(". ") { (number, segments) ->
                val states = segments.map { it.style }.distinct().joinToString(", ") {
                    when (it) {
                        BandStyle.Plain -> "saved range"
                        BandStyle.Enabled -> "effects enabled"
                        BandStyle.Bypassed -> "effects off"
                        BandStyle.Overridden -> "effects overridden"
                    }
                }
                "Selection $number, $states"
            }
            if (enabled) customActions = pageBands.map { it.number }.distinct().take(12).map { number ->
                CustomAccessibilityAction("Go to selection $number") { openSelection(number); true }
            }
        }.then(gesture).then(tap)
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
        RulerLabels(window, selection, emptyEdit, hiddenCount,
            Modifier.fillMaxWidth().align(Alignment.TopCenter).height(if (lanes.isEmpty()) 48.dp else 32.dp),
            onPage = { page = (page + 1) % ((lanes.size + 2) / 3) })
    }
}

@Composable
private fun RulerLabels(window: WaveWindow, selection: Selection?, emptyEdit: Boolean, hiddenCount: Int,
                        modifier: Modifier, onPage: () -> Unit) {
    val middle = window.frame(.5f)
    val ticks = if (emptyEdit) listOf(0L) else listOf(window.start, middle, window.end)
    val frameLabels = ticks.filter { hiddenCount == 0 || it != middle }
    val endpoints = selection?.let { listOf("Selection start" to it.start, "Selection end" to it.end) }.orEmpty()
    val precise = window.length < 4L * SAMPLE_RATE
    Layout(modifier = modifier, content = {
        for ((label, frame) in endpoints) {
            val time = clock(frame, precise = true)
            val shortTime = time.removeSuffix(".000")
            val text = when {
                frame < window.start -> "‹ $shortTime"
                frame > window.end -> "$shortTime ›"
                else -> shortTime
            }
            Text(text,
                Modifier.clip(RoundedCornerShape(4.dp)).background(MeterInk)
                    .semantics { contentDescription = "$label $time" }.padding(horizontal = 4.dp, vertical = 2.dp),
                color = MeterFace, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (hiddenCount > 0) {
            Text("+$hiddenCount ›", Modifier.clip(RoundedCornerShape(6.dp)).background(MeterFace)
                .clickable(role = Role.Button, onClickLabel = "Show more selection lanes", onClick = onPage)
                .semantics { contentDescription = if (hiddenCount == 1) "Show 1 more selection" else "Show $hiddenCount more selections" }
                .padding(horizontal = 8.dp, vertical = 4.dp), color = MeterInk, style = MaterialTheme.typography.labelMedium,
                maxLines = 1)
        }
        for (frame in frameLabels) Text(clock(frame, precise), color = MeterInk,
            style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val padding = minOf(4.dp.roundToPx(), width / 2)
        val gap = minOf(4.dp.roundToPx(), (width - padding * 2) / 4)
        val availableWidth = width - padding * 2
        val loose = constraints.copy(minWidth = 0, minHeight = 0, maxWidth = availableWidth)
        fun x(frame: Long): Int {
            val offset = frame.coerceIn(window.start, window.end) - window.start
            return (offset.toDouble() / window.length * width).roundToLong().toInt()
        }
        val pager = if (hiddenCount > 0) measurables[endpoints.size].measure(loose.copy(maxWidth = availableWidth / 3)) else null
        // Reserve room at the end for effect-lane paging while the selection times are shown.
        val edgeRight = width - padding - (pager?.let { it.width + gap } ?: 0)
        val edgeSpace = (edgeRight - padding).coerceAtLeast(0)
        val edges = measurables.take(endpoints.size).map {
            it.measure(loose.copy(maxWidth = ((edgeSpace - gap) / 2).coerceAtLeast(0)))
        }
        val positions = edges.mapIndexed { index, chip ->
            (x(endpoints[index].second) - chip.width / 2).coerceIn(padding, (edgeRight - chip.width).coerceAtLeast(padding))
        }.toMutableList()
        if (edges.size == 2 && positions[1] < positions[0] + edges[0].width + gap) {
            // Keep a short range's labels apart and center the pair over the selection.
            val pairWidth = edges[0].width + gap + edges[1].width
            val center = (x(endpoints[0].second) + x(endpoints[1].second)) / 2
            positions[0] = (center - pairWidth / 2).coerceIn(padding, (edgeRight - pairWidth).coerceAtLeast(padding))
            positions[1] = positions[0] + edges[0].width + gap
        }
        val labels = measurables.takeLast(frameLabels.size).map { it.measure(loose) }
        layout(width, height) {
            val occupied = mutableListOf<IntRange>()
            for ((index, chip) in edges.withIndex()) {
                chip.place(positions[index], (height - chip.height) / 2)
                occupied += positions[index] until (positions[index] + chip.width)
            }
            if (pager != null) {
                val left = if (edges.isEmpty()) (width - pager.width) / 2 else width - padding - pager.width
                pager.place(left, (height - pager.height) / 2)
                occupied += left until (left + pager.width)
            }
            for ((index, label) in labels.withIndex()) {
                val left = (x(frameLabels[index]) - label.width / 2).coerceIn(padding, width - padding - label.width)
                if (occupied.none { left < it.last + 1 + gap && left + label.width + gap > it.first }) {
                    label.place(left, (height - label.height) / 2)
                    occupied += left until (left + label.width)
                }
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

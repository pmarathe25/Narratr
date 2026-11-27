package dev.narratr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.narratr.R
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val PEAK_COUNT = 420

internal class WaveformCache(private val renderer: AudioRenderer) {
    private val windows = object : LinkedHashMap<WindowKey, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WindowKey, FloatArray>?): Boolean = size > 12
    }

    fun key(book: ProjectSnapshot, start: Long, end: Long) = WindowKey(
        book.id, book.timeline.spans, book.timeline.joins, book.timeline.cleanup, book.takes, start, end,
    )

    suspend fun load(book: ProjectSnapshot, key: WindowKey, start: Long, end: Long): FloatArray {
        synchronized(windows) { windows[key] }?.let { return it }
        if (end <= start) return FloatArray(PEAK_COUNT)
        val peaks = withContext(Dispatchers.Default) {
            val scope = currentCoroutineContext()
            val result = FloatArray(PEAK_COUNT)
            val framesPerBin = (end - start).toDouble() / PEAK_COUNT
            var relativeFrame = 0L
            renderer.render(book, start, end, checkActive = { scope.ensureActive() }) { samples, count ->
                for (index in 0 until count) {
                    val bin = (relativeFrame / framesPerBin).toInt().coerceAtMost(PEAK_COUNT - 1)
                    val level = abs(samples[index].toInt()) / 32768f
                    if (level > result[bin]) result[bin] = level
                    relativeFrame++
                }
            }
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
        val takes: List<dev.narratr.data.SourceTake>,
        val start: Long,
        val end: Long,
    )
}

private data class WaveformData(val window: TimelineWindow, val peaks: FloatArray)

@Composable
internal fun Waveform(
    book: ProjectSnapshot,
    cache: WaveformCache,
    window: TimelineWindow,
    playhead: Long,
    selection: Selection?,
    selecting: Boolean,
    onScrub: (Long) -> Unit,
    onScrubEnd: (Boolean) -> Unit,
    onSelect: (Selection) -> Unit,
    onTransform: (TimelineWindow) -> Unit,
    onSeekTo: (Long) -> Unit,
    onGoToTime: () -> Unit,
) {
    val start = window.start
    val end = window.end
    val length = window.length.coerceAtLeast(1)
    val key = cache.key(book, start, end)
    var wave by remember(book.id, key.spans, key.joins, key.takes, key.cleanup) { mutableStateOf<WaveformData?>(null) }
    var failed by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key) {
        if (window.length == 0L) return@LaunchedEffect
        // Keep projecting the previous peaks while a pinch or pan is in progress.
        if (wave != null) delay(90)
        try {
            wave = WaveformData(window, cache.load(book, key, start, end))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            failed = true
        }
    }
    val currentWindow by rememberUpdatedState(window)
    val scrub by rememberUpdatedState(onScrub)
    val finish by rememberUpdatedState(onScrubEnd)
    val select by rememberUpdatedState(onSelect)
    val transform by rememberUpdatedState(onTransform)
    val shape = MaterialTheme.shapes.medium
    val colors = MaterialTheme.colorScheme
    val duration = book.durationFrames
    val keyStep = (length / 10).coerceIn(SAMPLE_RATE / 100L, SAMPLE_RATE.toLong())
    var focused by remember { mutableStateOf(false) }
    fun pan(forward: Boolean): Boolean {
        val shifted = window.pan(duration, forward)
        if (shifted == window) return false
        onTransform(shifted)
        return true
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(136.dp)
            .clip(shape)
            .background(colors.surface)
            .then(if (focused) Modifier.border(2.dp, colors.primary, shape) else Modifier),
    ) {
        Canvas(
            Modifier.fillMaxSize()
                .semantics {
                    contentDescription = "Waveform from ${clock(start, true)} to ${clock(end, true)}"
                    if (duration > 0L) {
                        val seconds = duration.toFloat() / SAMPLE_RATE
                        progressBarRangeInfo = ProgressBarRangeInfo(playhead.toFloat() / SAMPLE_RATE, 0f..seconds)
                        stateDescription = buildString {
                            append("${clock(playhead, true)} of ${clock(duration, true)}")
                            selection?.let { append(", selected ${clock(it.start, true)} to ${clock(it.end, true)}") }
                        }
                        setProgress { value ->
                            onSeekTo((value.coerceIn(0f, seconds).toDouble() * SAMPLE_RATE).roundToLong().coerceIn(0, duration))
                            true
                        }
                        customActions = buildList {
                            add(CustomAccessibilityAction("Go to time") {
                                onGoToTime()
                                true
                            })
                            if (start > 0) add(CustomAccessibilityAction("Earlier window") { pan(false) })
                            if (end < duration) add(CustomAccessibilityAction("Later window") { pan(true) })
                        }
                    }
                }
                .onFocusChanged { focused = it.isFocused }
                .onKeyEvent { event ->
                    if (duration == 0L || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionLeft -> onSeekTo(playhead - minOf(keyStep, playhead))
                        Key.DirectionRight -> onSeekTo(playhead + minOf(keyStep, duration - playhead))
                        Key.MoveHome -> onSeekTo(0L)
                        Key.MoveEnd -> onSeekTo(duration)
                        Key.PageUp -> return@onKeyEvent pan(false)
                        Key.PageDown -> return@onKeyEvent pan(true)
                        Key.Enter -> onGoToTime()
                        else -> return@onKeyEvent false
                    }
                    true
                }
                .focusable(enabled = duration > 0)
                .pointerInput(book.id, book.durationFrames, selecting) {
                    if (book.durationFrames == 0L) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        var view = currentWindow
                        fun fraction(x: Float) = (x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val anchor = view.frameAt(fraction(down.position.x))
                        var dragging = false
                        var pinched = false
                        var scrubbing = false
                        try {
                            do {
                                val event = awaitPointerEvent()
                                if (event.changes.any { it.isConsumed }) break
                                val fingers = event.changes.count { it.pressed }
                                val pointer = event.changes.first()
                                when {
                                    fingers >= 2 -> {
                                        if (scrubbing) {
                                            finish(false)
                                            scrubbing = false
                                        }
                                        pinched = true
                                        if (event.changes.count { it.pressed && it.previousPressed } >= 2) {
                                            val from = fraction(event.calculateCentroid(useCurrent = false).x)
                                            val to = fraction(event.calculateCentroid(useCurrent = true).x)
                                            view = view.transform(book.durationFrames, from, to, event.calculateZoom())
                                            transform(view)
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                    pinched -> event.changes.forEach { it.consume() }
                                    else -> {
                                        val travel = pointer.position - down.position
                                        if (!dragging && abs(travel.y) > viewConfiguration.touchSlop &&
                                            abs(travel.y) > abs(travel.x)) break
                                        dragging = dragging || abs(travel.x) > viewConfiguration.touchSlop
                                        if (dragging || !pointer.pressed) {
                                            val frame = view.frameAt(fraction(pointer.position.x))
                                            if (selecting && dragging) {
                                                select(Selection.between(anchor, frame))
                                            } else {
                                                scrubbing = true
                                                scrub(frame)
                                            }
                                            pointer.consume()
                                        }
                                        if (!pointer.pressed && scrubbing) {
                                            finish(true)
                                            scrubbing = false
                                        }
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                        } finally {
                            if (scrubbing) finish(false)
                        }
                    }
                },
        ) {
            fun x(frame: Long) = ((frame - start).toDouble() / length * size.width).toFloat()
            selection?.let {
                val left = x(it.start).coerceIn(0f, size.width)
                val right = x(it.end).coerceIn(0f, size.width)
                if (right > left) {
                    drawRect(colors.primary.copy(alpha = .15f), Offset(left, 0f), Size(right - left, size.height))
                    for (frame in listOf(it.start, it.end)) {
                        if (frame in start..end) {
                            drawLine(colors.primary, Offset(x(frame), 0f), Offset(x(frame), size.height), 2.dp.toPx())
                        }
                    }
                }
            }
            val mid = size.height / 2
            repeat(5) { step ->
                val position = size.width * (step / 4f)
                drawLine(colors.outlineVariant.copy(alpha = .55f), Offset(position, 0f), Offset(position, size.height))
            }
            drawLine(colors.outlineVariant, Offset(0f, mid), Offset(size.width, mid))
            wave?.let { data ->
                val peaks = data.peaks
                val spacing = (data.window.length.toDouble() / length * size.width / peaks.size).toFloat()
                val left = x(data.window.start)
                for (index in peaks.indices) {
                    val position = left + (index + .5f) * spacing
                    if (position + spacing < 0 || position - spacing > size.width) continue
                    val level = (peaks[index] * mid * .94f).coerceAtLeast(0.55f)
                    drawLine(
                        colors.onSurface.copy(alpha = .65f),
                        Offset(position, mid - level),
                        Offset(position, mid + level),
                        spacing.coerceAtLeast(.7f),
                    )
                }
            }
            for (section in book.timeline.sections) {
                if (section.frame in start..end) {
                    val position = x(section.frame)
                    drawLine(colors.tertiary, Offset(position, 0f), Offset(position, 19.dp.toPx()), 2.dp.toPx())
                }
            }
            for (flag in book.timeline.flags) {
                if (flag.frame in start..end) {
                    val position = x(flag.frame)
                    drawCircle(colors.error, 3.5.dp.toPx(), Offset(position, size.height - 9.dp.toPx()))
                }
            }
            if (end > start && playhead in start..end) {
                val position = x(playhead).coerceIn(2.dp.toPx(), (size.width - 2.dp.toPx()).coerceAtLeast(2.dp.toPx()))
                drawLine(colors.primary, Offset(position, 1.dp.toPx()), Offset(position, size.height), 2.dp.toPx())
                drawCircle(colors.primary, 4.dp.toPx(), Offset(position, 5.dp.toPx()))
            }
        }
        when {
            book.durationFrames == 0L -> Text(
                "Your recording will appear here",
                modifier = Modifier.align(Alignment.Center),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            failed -> Text("Waveform unavailable", Modifier.align(Alignment.Center), color = colors.error)
            wave == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
    // Audio time runs left to right, matching the waveform, touch input and arrow keys.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                if (length < duration) {
                    IconButton(onClick = { pan(false) }, enabled = start > 0) {
                        Icon(painterResource(R.drawable.studio_chevron), "Earlier window")
                    }
                }
                Text(clock(start, precise = length < 2L * SAMPLE_RATE), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
            }
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End) {
                Text(clock(end, precise = length < 2L * SAMPLE_RATE), color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium)
                if (length < duration) {
                    IconButton(onClick = { pan(true) }, enabled = end < duration) {
                        Icon(painterResource(R.drawable.studio_chevron), "Later window", Modifier.rotate(180f))
                    }
                }
            }
        }
    }
}

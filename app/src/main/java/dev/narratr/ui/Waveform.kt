package dev.narratr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.narratr.audio.AudioRenderer
import dev.narratr.data.ProjectSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToLong

private const val PEAK_COUNT = 420

internal class WaveformCache(private val renderer: AudioRenderer) {
    private val windows = object : LinkedHashMap<WindowKey, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WindowKey, FloatArray>?): Boolean = size > 12
    }

    fun key(book: ProjectSnapshot, start: Long, end: Long) = WindowKey(
        book.id, book.timeline.spans, book.timeline.joins, book.timeline.cleanup, book.takes, start, end,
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
        val takes: List<dev.narratr.data.SourceTake>,
        val start: Long,
        val end: Long,
    )
}

private data class WaveformData(val peaks: FloatArray? = null, val error: String? = null)

@Composable
internal fun Waveform(
    book: ProjectSnapshot,
    cache: WaveformCache,
    start: Long,
    end: Long,
    playhead: Long,
    selection: Selection?,
    onSeek: (Long) -> Unit,
    onSelect: (Selection) -> Unit,
) {
    val length = (end - start).coerceAtLeast(1L)
    val key = remember(book.id, book.timeline.spans, book.timeline.joins, book.timeline.cleanup, book.takes, start, end) {
        cache.key(book, start, end)
    }
    var wave by remember(key) { mutableStateOf(WaveformData()) }
    LaunchedEffect(key) {
        wave = try {
            WaveformData(peaks = cache.load(book, key))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            WaveformData(error = "Waveform unavailable")
        }
    }
    val seek by rememberUpdatedState(onSeek)
    val select by rememberUpdatedState(onSelect)
    val currentPlayhead = rememberUpdatedState(playhead)
    val currentSelection = rememberUpdatedState(selection)
    val peaks = wave.peaks
    val sections = book.timeline.sections
    val flags = book.timeline.flags
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(136.dp)
            .clip(shape)
            .background(Background),
    ) {
        Box(
            Modifier.fillMaxSize()
                .semantics {
                    contentDescription =
                        "Waveform from ${clock(start)} to ${clock(end)}. Use Go to time or Set range for precise navigation."
                }
                .pointerInput(start, end) {
                    detectTapGestures { at ->
                        if (end > start) {
                            seek(start + (length * (at.x / size.width).coerceIn(0f, 1f).toDouble()).roundToLong())
                        }
                    }
                }
                .pointerInput(start, end) {
                    var anchor = 0L
                    var x = 0f
                    fun frame(at: Float) =
                        start + (length * (at / size.width).coerceIn(0f, 1f).toDouble()).roundToLong()
                    detectHorizontalDragGestures(
                        onDragStart = { at ->
                            x = at.x
                            anchor = frame(x)
                        },
                    ) { event, amount ->
                        event.consume()
                        if (end > start) {
                            x += amount
                            select(Selection.between(anchor, frame(x)))
                        }
                    }
                }
                .drawWithCache {
                    val width = size.width
                    val height = size.height
                    val mid = height / 2
                    val markerWidth = 2.dp.toPx()
                    fun x(frame: Long) = ((frame - start).toDouble() / length * width).toFloat()

                    val grid = Path().apply {
                        repeat(5) { step ->
                            val position = width * (step / 4f)
                            moveTo(position, 0f)
                            lineTo(position, height)
                        }
                    }
                    val spacing = if (peaks == null) 0f else width / peaks.size
                    val waveform = peaks?.let {
                        Path().apply {
                            for (index in it.indices) {
                                val position = (index + .5f) * spacing
                                val level = (it[index] * mid * .94f).coerceAtLeast(.55f)
                                moveTo(position, mid - level)
                                lineTo(position, mid + level)
                            }
                        }
                    }
                    val sectionMarkers = Path().apply {
                        val bottom = 19.dp.toPx()
                        for (section in sections) if (section.frame in start..end) {
                            val position = x(section.frame)
                            moveTo(position, 0f)
                            lineTo(position, bottom)
                        }
                    }
                    val flagMarkers = Path().apply {
                        val radius = 3.5.dp.toPx()
                        val y = height - 9.dp.toPx()
                        for (flag in flags) if (flag.frame in start..end) {
                            val position = x(flag.frame)
                            addOval(Rect(position - radius, y - radius, position + radius, y + radius))
                        }
                    }
                    val gridStroke = Stroke()
                    val waveformStroke = Stroke(spacing.coerceAtLeast(.7f))
                    val markerStroke = Stroke(markerWidth)
                    onDrawBehind {
                        currentSelection.value?.let {
                            val left = x(it.start).coerceIn(0f, width)
                            val right = x(it.end).coerceIn(0f, width)
                            if (right > left) {
                                drawRect(Accent.copy(alpha = .15f), Offset(left, 0f), Size(right - left, height))
                                if (it.start in start..end) drawLine(Accent, Offset(left, 0f), Offset(left, height), markerWidth)
                                if (it.end in start..end) drawLine(Accent, Offset(right, 0f), Offset(right, height), markerWidth)
                            }
                        }
                        drawPath(grid, FineLine.copy(alpha = .55f), style = gridStroke)
                        drawLine(FineLine, Offset(0f, mid), Offset(width, mid))
                        if (waveform != null) drawPath(waveform, Paper.copy(alpha = .65f), style = waveformStroke)
                        drawPath(sectionMarkers, MarkerBlue, style = markerStroke)
                        drawPath(flagMarkers, RecordingRed)
                        val frame = currentPlayhead.value
                        if (end > start && frame in start..end) {
                            val position = x(frame).coerceIn(markerWidth, (width - markerWidth).coerceAtLeast(markerWidth))
                            drawLine(Accent, Offset(position, 1.dp.toPx()), Offset(position, height), markerWidth)
                            drawCircle(Accent, 4.dp.toPx(), Offset(position, 5.dp.toPx()))
                        }
                    }
                },
        )
        when {
            end == start -> Text(
                "Your recording will appear here",
                modifier = Modifier.align(Alignment.Center),
                color = Muted,
                style = MaterialTheme.typography.bodyMedium,
            )
            wave.error != null -> Text(wave.error.orEmpty(), Modifier.align(Alignment.Center), color = RecordingRed)
            peaks == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(clock(start), color = Muted, style = MaterialTheme.typography.labelMedium)
        Text(clock(end), color = Muted, style = MaterialTheme.typography.labelMedium)
    }
}

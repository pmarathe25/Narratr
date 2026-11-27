package dev.narratr.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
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
    val key = cache.key(book, start, end)
    var wave by remember(key) { mutableStateOf(WaveformData()) }
    LaunchedEffect(key) {
        wave = try {
            WaveformData(peaks = cache.load(book, key, start, end))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            WaveformData(error = "Waveform unavailable")
        }
    }
    val seek by rememberUpdatedState(onSeek)
    val select by rememberUpdatedState(onSelect)
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(136.dp)
            .clip(shape)
            .background(Background),
    ) {
        Canvas(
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
                },
        ) {
            fun x(frame: Long) = ((frame - start).toDouble() / length * size.width).toFloat()
            selection?.let {
                val left = x(it.start).coerceIn(0f, size.width)
                val right = x(it.end).coerceIn(0f, size.width)
                if (right > left) {
                    drawRect(Accent.copy(alpha = .15f), Offset(left, 0f), Size(right - left, size.height))
                    for (frame in listOf(it.start, it.end)) {
                        if (frame in start..end) {
                            drawLine(Accent, Offset(x(frame), 0f), Offset(x(frame), size.height), 2.dp.toPx())
                        }
                    }
                }
            }
            val mid = size.height / 2
            repeat(5) { step ->
                val position = size.width * (step / 4f)
                drawLine(FineLine.copy(alpha = .55f), Offset(position, 0f), Offset(position, size.height))
            }
            drawLine(FineLine, Offset(0f, mid), Offset(size.width, mid))
            wave.peaks?.let { peaks ->
                val spacing = size.width / peaks.size
                for (index in peaks.indices) {
                    val position = (index + .5f) * spacing
                    val level = (peaks[index] * mid * .94f).coerceAtLeast(0.55f)
                    drawLine(
                        Paper.copy(alpha = .65f),
                        Offset(position, mid - level),
                        Offset(position, mid + level),
                        spacing.coerceAtLeast(.7f),
                    )
                }
            }
            for (section in book.timeline.sections) {
                if (section.frame in start..end) {
                    val position = x(section.frame)
                    drawLine(MarkerBlue, Offset(position, 0f), Offset(position, 19.dp.toPx()), 2.dp.toPx())
                }
            }
            for (flag in book.timeline.flags) {
                if (flag.frame in start..end) {
                    val position = x(flag.frame)
                    drawCircle(RecordingRed, 3.5.dp.toPx(), Offset(position, size.height - 9.dp.toPx()))
                }
            }
            if (end > start && playhead in start..end) {
                val position = x(playhead).coerceIn(2.dp.toPx(), (size.width - 2.dp.toPx()).coerceAtLeast(2.dp.toPx()))
                drawLine(Accent, Offset(position, 1.dp.toPx()), Offset(position, size.height), 2.dp.toPx())
                drawCircle(Accent, 4.dp.toPx(), Offset(position, 5.dp.toPx()))
            }
        }
        when {
            book.durationFrames == 0L -> Text(
                "Your recording will appear here",
                modifier = Modifier.align(Alignment.Center),
                color = Muted,
                style = MaterialTheme.typography.bodyMedium,
            )
            wave.error != null -> Text(wave.error.orEmpty(), Modifier.align(Alignment.Center), color = RecordingRed)
            wave.peaks == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(clock(start), color = Muted, style = MaterialTheme.typography.labelMedium)
        Text(clock(end), color = Muted, style = MaterialTheme.typography.labelMedium)
    }
}

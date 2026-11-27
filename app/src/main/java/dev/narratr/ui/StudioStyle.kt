package dev.narratr.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import dev.narratr.data.SAMPLE_RATE
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

internal val Background = Color(0xFF141618)
internal val Panel = Color(0xFF202327)
internal val PanelRaised = Color(0xFF2B3035)
internal val Paper = Color(0xFFF3EEE6)
internal val Muted = Color(0xFFB9B7B3)
internal val Accent = Color(0xFFFDCA83)
internal val FineLine = Color(0xFF45484C)
internal val RecordingRed = Color(0xFFFFA995)
internal val MarkerBlue = Color(0xFFAFC8F7)

@Composable
fun NarratrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color(0xFF342206),
            primaryContainer = Color(0xFF59401F),
            onPrimaryContainer = Color(0xFFFFE1B9),
            background = Background,
            onBackground = Paper,
            surface = Panel,
            onSurface = Paper,
            surfaceVariant = PanelRaised,
            onSurfaceVariant = Muted,
            outline = Color(0xFF888B8F),
            outlineVariant = FineLine,
            error = RecordingRed,
        ),
        content = content,
    )
}

internal fun clock(frames: Long, precise: Boolean = false): String {
    val millis = frames.coerceAtLeast(0L) / (SAMPLE_RATE / 1000)
    val totalSeconds = millis / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds / 60) % 60
    val seconds = totalSeconds % 60
    val base = if (hours > 0) "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, seconds)
    else "%d:%02d".format(Locale.ROOT, minutes, seconds)
    return if (precise) base + ".%03d".format(Locale.ROOT, millis % 1000) else base
}

internal fun parseClock(value: String): Long? {
    val pieces = value.trim().split(':')
    if (pieces.isEmpty() || pieces.size > 3 || pieces.any { it.isEmpty() }) return null
    if (pieces.dropLast(1).any { it.any { ch -> !ch.isDigit() } }) return null
    if (!pieces.last().matches(Regex("[0-9]+(\\.[0-9]+)?"))) return null
    return runCatching {
        var seconds = BigDecimal.ZERO
        for ((index, piece) in pieces.withIndex()) {
            val component = BigDecimal(piece)
            if (index > 0 && component >= BigDecimal.valueOf(60)) return null
            seconds = seconds * BigDecimal.valueOf(60) + component
        }
        (seconds * BigDecimal.valueOf(SAMPLE_RATE.toLong())).setScale(0, RoundingMode.HALF_UP).longValueExact()
    }.getOrNull()
}

internal fun elapsed(frames: Long): String =
    "%.2f s".format(Locale.ROOT, frames.toDouble() / SAMPLE_RATE)

internal data class Selection(val start: Long, val end: Long) {
    val length get() = end - start

    companion object {
        fun between(a: Long, b: Long): Selection = Selection(minOf(a, b), maxOf(a, b))
    }
}

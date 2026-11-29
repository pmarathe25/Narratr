package dev.narratr.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.narratr.R
import dev.narratr.data.SAMPLE_RATE
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

internal val Background = Color(0xFFF6F5EF)
internal val Panel = Color(0xFFFFFEF9)
internal val PanelRaised = Color(0xFFEAE9DF)
internal val Paper = Color(0xFF242923)
internal val Muted = Color(0xFF5E655C)
internal val Accent = Color(0xFF53663A)
internal val FineLine = Color(0xFFD8DBCF)
internal val RecordingRed = Color(0xFFAB4831)
internal val MeterFace = Color(0xFF242C27)
internal val MeterInk = Color(0xFFDCF28B)
internal val MeterMuted = Color(0xFFAABAA9)
private val selectionInks = listOf(Color(0xFF87D5C9), Color(0xFFC1AEED), Color(0xFFEBC97E),
    Color(0xFF96C0E9), Color(0xFFE1ACC2), Color(0xFFB6CDA6))
private val sectionInks = listOf(Color(0xFFAFC5DF), Color(0xFFD6AEC6), Color(0xFFC1CBA8),
    Color(0xFFD1BFE2), Color(0xFFE0C997), Color(0xFFACCEC6))

internal fun selectionInk(number: Int) = selectionInks[(number.coerceAtLeast(1) - 1) % selectionInks.size]
internal fun sectionInk(number: Int) = sectionInks[(number.coerceAtLeast(1) - 1) % sectionInks.size]
internal val MeterLive = Color(0xFFFF9C77)

@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private val StudioSans = FontFamily(
    *listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { weight ->
        Font(R.font.dm_sans, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    }.toTypedArray(),
)
private val base = Typography()
private val StudioType = Typography(
    displaySmall = base.displaySmall.copy(fontFamily = StudioSans, fontWeight = FontWeight.SemiBold, letterSpacing = (-1.5).sp),
    headlineLarge = base.headlineLarge.copy(fontFamily = StudioSans, fontWeight = FontWeight.SemiBold, letterSpacing = (-1).sp),
    headlineMedium = base.headlineMedium.copy(fontFamily = StudioSans, fontWeight = FontWeight.SemiBold, letterSpacing = (-.7).sp),
    headlineSmall = base.headlineSmall.copy(fontFamily = StudioSans, fontWeight = FontWeight.SemiBold),
    titleLarge = base.titleLarge.copy(fontFamily = StudioSans, fontWeight = FontWeight.Medium, letterSpacing = (-.6).sp),
    titleMedium = base.titleMedium.copy(fontFamily = StudioSans, fontWeight = FontWeight.SemiBold),
    titleSmall = base.titleSmall.copy(fontFamily = StudioSans),
    bodyLarge = base.bodyLarge.copy(fontFamily = StudioSans),
    bodyMedium = base.bodyMedium.copy(fontFamily = StudioSans),
    bodySmall = base.bodySmall.copy(fontFamily = StudioSans),
    labelLarge = base.labelLarge.copy(fontFamily = StudioSans, fontWeight = FontWeight.SemiBold),
    labelMedium = base.labelMedium.copy(fontFamily = StudioSans),
    labelSmall = base.labelSmall.copy(fontFamily = StudioSans),
)

@Composable
fun NarratrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        typography = StudioType,
        colorScheme = lightColorScheme(
            primary = Accent, onPrimary = Color.White,
            primaryContainer = PanelRaised, onPrimaryContainer = Accent,
            secondary = Accent, secondaryContainer = PanelRaised, onSecondaryContainer = Paper,
            background = Background, onBackground = Paper,
            surface = Panel, onSurface = Paper, surfaceTint = Accent,
            surfaceDim = Background, surfaceBright = PanelRaised,
            surfaceContainerLowest = Background, surfaceContainerLow = Panel,
            surfaceContainer = Panel, surfaceContainerHigh = PanelRaised,
            surfaceContainerHighest = PanelRaised, surfaceVariant = PanelRaised, onSurfaceVariant = Muted,
            outline = Muted, outlineVariant = FineLine, error = RecordingRed,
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

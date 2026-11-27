package dev.narratr.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.text.font.FontFamily
import dev.narratr.R
import dev.narratr.data.SAMPLE_RATE
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

private val studioTypography = Typography().let { type ->
    type.copy(
        displaySmall = type.displaySmall.copy(fontFamily = FontFamily.Serif),
        headlineLarge = type.headlineLarge.copy(fontFamily = FontFamily.Serif),
    )
}

@Composable
fun NarratrTheme(content: @Composable () -> Unit) {
    val surface = colorResource(R.color.narratr_surface)
    val onSurface = colorResource(R.color.narratr_on_surface)
    val primary = colorResource(R.color.narratr_primary)
    val high = colorResource(R.color.narratr_surface_container_high)
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = primary,
            onPrimary = colorResource(R.color.narratr_on_primary),
            primaryContainer = colorResource(R.color.narratr_primary_container),
            onPrimaryContainer = colorResource(R.color.narratr_on_primary_container),
            inversePrimary = colorResource(R.color.narratr_inverse_primary),
            secondary = colorResource(R.color.narratr_secondary),
            onSecondary = colorResource(R.color.narratr_on_secondary),
            secondaryContainer = colorResource(R.color.narratr_secondary_container),
            onSecondaryContainer = colorResource(R.color.narratr_on_secondary_container),
            tertiary = colorResource(R.color.narratr_tertiary),
            onTertiary = colorResource(R.color.narratr_on_tertiary),
            tertiaryContainer = colorResource(R.color.narratr_tertiary_container),
            onTertiaryContainer = colorResource(R.color.narratr_on_tertiary_container),
            error = colorResource(R.color.narratr_error),
            onError = colorResource(R.color.narratr_on_error),
            errorContainer = colorResource(R.color.narratr_error_container),
            onErrorContainer = colorResource(R.color.narratr_on_error_container),
            background = surface,
            onBackground = onSurface,
            surface = surface,
            onSurface = onSurface,
            surfaceVariant = high,
            onSurfaceVariant = colorResource(R.color.narratr_on_surface_variant),
            surfaceTint = primary,
            surfaceDim = surface,
            surfaceBright = colorResource(R.color.narratr_surface_bright),
            surfaceContainerLowest = colorResource(R.color.narratr_surface_container_lowest),
            surfaceContainerLow = colorResource(R.color.narratr_surface_container_low),
            surfaceContainer = colorResource(R.color.narratr_surface_container),
            surfaceContainerHigh = high,
            surfaceContainerHighest = colorResource(R.color.narratr_surface_container_highest),
            inverseSurface = colorResource(R.color.narratr_inverse_surface),
            inverseOnSurface = colorResource(R.color.narratr_inverse_on_surface),
            outline = colorResource(R.color.narratr_outline),
            outlineVariant = colorResource(R.color.narratr_outline_variant),
            scrim = Color.Black,
        ),
        shapes = Shapes(medium = RoundedCornerShape(dimensionResource(R.dimen.narratr_corner_medium))),
        typography = studioTypography,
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

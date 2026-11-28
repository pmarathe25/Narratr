package dev.narratr.ui

import dev.narratr.data.SAMPLE_RATE
import kotlin.math.roundToLong

internal const val DEFAULT_WINDOW = 12L * SAMPLE_RATE

internal data class WaveWindow(val start: Long, val length: Long) {
    val end get() = start + length

    fun frame(fraction: Float) = start + (length * fraction.coerceIn(0f, 1f).toDouble()).roundToLong()

    fun transform(scale: Float, from: Float, to: Float, extent: Long): WaveWindow {
        val maximum = minOf(300L * SAMPLE_RATE, extent.coerceAtLeast(1L))
        val width = (length / scale.toDouble()).roundToLong().coerceIn(minOf(SAMPLE_RATE.toLong(), maximum), maximum)
        val left = frame(from) - (width * to.toDouble()).roundToLong()
        return WaveWindow(left.coerceIn(0L, extent - width), width)
    }
}

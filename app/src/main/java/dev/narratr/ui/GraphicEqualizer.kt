package dev.narratr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.narratr.data.EQ_BAND_FREQUENCIES
import kotlin.math.roundToInt

@Composable
internal fun GraphicEqualizer(gains: List<Double>, onBand: (Int, Double) -> Unit, onReset: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(MeterFace, RoundedCornerShape(14.dp)).padding(horizontal = 8.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Gain (dB)", Modifier.weight(1f), color = MeterMuted, style = MaterialTheme.typography.labelMedium)
            TextButton(enabled = gains.any { it != 0.0 }, onClick = onReset) {
                Text("Reset", color = if (gains.any { it != 0.0 }) MeterInk else MeterMuted)
            }
        }
        Row {
            EQ_BAND_FREQUENCIES.forEachIndexed { index, hz ->
                val gain = gains[index].roundToInt()
                val readout = if (gain > 0) "+$gain" else gain.toString()
                val frequency = if (hz < 1000) "$hz Hz" else "${hz / 1000} kHz"
                val change by rememberUpdatedState<(Int) -> Unit> { value -> onBand(index, value.coerceIn(-12, 12).toDouble()) }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(readout, color = MeterInk, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                    Canvas(Modifier.fillMaxWidth().height(124.dp)
                        .semantics {
                            contentDescription = frequency
                            stateDescription = "$readout dB"
                            progressBarRangeInfo = ProgressBarRangeInfo(gain.toFloat(), -12f..12f, 23)
                            setProgress { change(it.roundToInt()); true }
                        }
                        .onKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) false
                            else when (event.key) {
                                Key.DirectionUp, Key.DirectionRight -> { change(gain + 1); true }
                                Key.DirectionDown, Key.DirectionLeft -> { change(gain - 1); true }
                                else -> false
                            }
                        }
                        .focusable()
                        .pointerInput(hz) {
                            val pad = 9.dp.toPx()
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                fun setAt(y: Float) = change((12f - 24f * (y - pad) / (size.height - 2 * pad)).roundToInt())
                                down.consume()
                                setAt(down.position.y)
                                do {
                                    val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    if (pointer.isConsumed) break
                                    setAt(pointer.position.y)
                                    pointer.consume()
                                } while (pointer.pressed)
                            }
                        }) {
                        val pad = 9.dp.toPx()
                        val x = size.width / 2
                        val y = pad + (12 - gain) / 24f * (size.height - 2 * pad)
                        val centerLine = size.height / 2
                        for (tick in 0..4) {
                            val level = pad + tick / 4f * (size.height - 2 * pad)
                            drawLine(MeterMuted.copy(alpha = if (tick == 2) .47f else .16f),
                                Offset(0f, level), Offset(size.width, level), 1.dp.toPx())
                        }
                        drawLine(MeterMuted.copy(alpha = .55f), Offset(x, pad), Offset(x, size.height - pad), 2.dp.toPx())
                        drawLine(MeterInk, Offset(x, centerLine), Offset(x, y), 3.dp.toPx())
                        val thumb = Size(22.dp.toPx(), 7.dp.toPx())
                        drawRoundRect(MeterInk, Offset(x - thumb.width / 2, y - thumb.height / 2), thumb,
                            androidx.compose.ui.geometry.CornerRadius(thumb.height / 2))
                    }
                    Text(frequency, color = MeterMuted, maxLines = 1, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

package dev.narratr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Scalable cassette illustration for the empty shelf. */
@Composable
internal fun TapeArtwork(modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val ink = Color(0xFF263029)
        val moss = Color(0xFF84936C)
        val cream = Color(0xFFF0F2D8)
        drawRect(Brush.linearGradient(listOf(Color(0xFFDFE8BD), Color(0xFFB5C797)), Offset.Zero, Offset(w, h)))
        val pitch = 15.dp.toPx()
        for (x in 0..(w / pitch).toInt()) for (y in 0..(h / pitch).toInt())
            drawCircle(ink.copy(alpha = .18f), .7.dp.toPx(), Offset(x * pitch, y * pitch))
        val scale = minOf(w / 295f, h / 170f)
        withTransform({
            translate(w / 2, h / 2)
            scale(scale, scale, Offset.Zero)
            rotate(-9f, Offset.Zero)
        }) {
            fun rect(x: Float, y: Float, width: Float, height: Float, r: Float, color: Color) =
                drawRoundRect(color, Offset(x, y), Size(width, height), CornerRadius(r))
            // Offset molded edge and a paper label wrapped around both spools.
            rect(-100f, -52f, 211f, 123f, 10f, moss.copy(alpha = .32f))
            rect(-106f, -59f, 211f, 126f, 10f, Color(0xFF141D16))
            rect(-106f, -64f, 211f, 124f, 10f, ink)
            drawRoundRect(moss.copy(alpha = .7f), Offset(-103f, -61f), Size(205f, 118f), CornerRadius(8f), style = Stroke(1f))
            rect(-95f, -53f, 189f, 83f, 6f, cream)
            rect(-89f, -47f, 16f, 13f, 2f, ink)
            drawLine(cream, Offset(-85f, -37f), Offset(-81f, -45f), 1.4f)
            drawLine(cream, Offset(-81f, -45f), Offset(-77f, -37f), 1.4f)
            drawLine(cream, Offset(-84f, -40f), Offset(-79f, -40f), 1.2f)
            for (i in 0..1) drawLine(moss, Offset(-64f, -44f + 7f*i), Offset(84f, -44f + 7f*i), 1f)
            rect(-95f, -21f, 189f, 39f, 0f, Color(0xFFB7CC84))
            for (i in 0..2) rect(-95f, 19f + i * 3f, 189f, 1.5f, 0f, moss)
            rect(-68f, -16f, 136f, 32f, 16f, ink)
            rect(-30f, -8f, 60f, 16f, 2f, Color(0xFF727D62))
            rect(-24f, -5f, 48f, 10f, 1f, Color(0xFF41413A))
            for (cx in listOf(-51f, 51f)) {
                drawCircle(cream, 12.8f, Offset(cx, 0f))
                drawCircle(ink, 7f, Offset(cx, 0f))
                repeat(6) {
                    val angle = it * PI / 3
                    drawLine(cream, Offset(cx + (5*cos(angle)).toFloat(), (5*sin(angle)).toFloat()),
                        Offset(cx + (9*cos(angle)).toFloat(), (9*sin(angle)).toFloat()), 3f)
                }
            }
            val base = Path().apply { moveTo(-65f, 58f); lineTo(-58f, 36f); lineTo(58f, 36f); lineTo(65f, 58f); close() }
            drawPath(base, Color(0xFF394239))
            for (x in listOf(-47f, 47f)) drawCircle(Color(0xFF121A15), 4f, Offset(x, 49f))
            for (x in listOf(-30f, 30f)) rect(x - 3f, 45f, 6f, 6f, 1f, Color(0xFF18211A))
            for (x in listOf(-98f, 97f)) for (y in listOf(-56f, 51f)) {
                drawCircle(moss, 2.4f, Offset(x, y))
                rotate(35f, Offset(x, y)) { drawLine(ink, Offset(x - 1.5f, y), Offset(x + 1.5f, y), 1f) }
            }
        }
    }
}

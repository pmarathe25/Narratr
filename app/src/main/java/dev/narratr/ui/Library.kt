package dev.narratr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.narratr.R
import dev.narratr.data.ProjectSummary
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState

@Composable
internal fun Library(
    books: List<ProjectSummary>?,
    capture: CaptureState,
    onOpen: (String) -> Unit,
    onCreate: () -> Unit,
    onDrive: () -> Unit,
) {
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_narratr), null, Modifier.size(30.dp), tint = Color.Unspecified)
            Spacer(Modifier.width(9.dp))
            Text("Narratr", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Paper)
            TextButton(onClick = onDrive) { Text("Drive backups") }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
            item {
                Text("Audiobooks", Modifier.padding(top = 24.dp, bottom = 16.dp),
                    style = MaterialTheme.typography.displaySmall, color = Paper)
            }
            if (books == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (books.isEmpty()) item {
                Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(18.dp)).padding(22.dp)) {
                    Text("Your library is empty", style = MaterialTheme.typography.titleLarge, color = Paper)
                    Text("Record your first audiobook or restore a Drive backup.",
                        Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, color = Muted)
                }
            }
            itemsIndexed(books.orEmpty(), key = { _, book -> book.id }) { index, book ->
                val recent = index == 0
                Surface(onClick = { onOpen(book.id) }, shape = RoundedCornerShape(if (recent) 20.dp else 10.dp),
                    color = if (recent) Panel else Background, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = if (recent) 14.dp else 4.dp,
                        vertical = if (recent) 16.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        BookCover(book.id, Modifier.width(if (recent) 86.dp else 50.dp).aspectRatio(.72f))
                        Column(Modifier.weight(1f).padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (recent) Text("Latest project", style = MaterialTheme.typography.labelMedium, color = Accent)
                            Text(book.title, style = if (recent) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                                maxLines = 3, overflow = TextOverflow.Ellipsis, color = Paper)
                            val live = capture.takeIf { it.projectId == book.id && it.mode == CaptureMode.Append && it.isActive }
                            val summary = if (live != null) {
                                val phase = when (live.phase) {
                                    CapturePhase.Paused -> "Paused"
                                    CapturePhase.Saving -> "Saving"
                                    CapturePhase.Starting -> "Starting"
                                    else -> "Recording"
                                }
                                "$phase  ·  ${clock(maxOf(book.durationFrames, live.positionFrames))}"
                            } else {
                                val count = book.sectionCount
                                "${clock(book.durationFrames)}  ·  $count ${if (count == 1) "section" else "sections"}"
                            }
                            Text(summary, color = if (live != null) RecordingRed else Muted, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if (recent) Spacer(Modifier.height(9.dp))
                else if (index < books.orEmpty().lastIndex) HorizontalDivider(color = FineLine)
            }
        }
        Button(onClick = onCreate, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).heightIn(min = 52.dp)) {
            Icon(Icons.Default.Add, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text("New audiobook")
        }
    }
}

private val jackets = listOf(
    Color(0xFFC1DCBD) to Color(0xFF235649), Color(0xFFF2AB93) to Color(0xFF8F352E),
    Color(0xFFBFC9E7) to Color(0xFF49527F), Color(0xFFE8CA94) to Color(0xFF775837),
    Color(0xFFAACFD4) to Color(0xFF315C69), Color(0xFFD6B5CD) to Color(0xFF754665),
)

@Composable
private fun BookCover(id: String, modifier: Modifier) {
    val hash = id.hashCode()
    val (ground, ink) = jackets[Math.floorMod(hash, jackets.size)]
    Canvas(modifier.clip(RoundedCornerShape(3.dp, 6.dp, 6.dp, 3.dp)).background(ground)) {
        val w = size.width
        val h = size.height
        when (Math.floorMod(hash / jackets.size, 3)) {
            0 -> repeat(8) { band ->
                val y = h * (band * .16f - .12f)
                val ridge = Path().apply {
                    moveTo(-w * .1f, y)
                    cubicTo(w * .35f, y - h * .28f, w * .7f, y + h * .32f, w * 1.1f, y + h * .08f)
                }
                drawPath(ridge, ink, style = Stroke(w * .075f))
            }
            1 -> repeat(10) { ring ->
                drawCircle(ink, w * (.12f + ring * .16f), Offset(w * .45f, h * .96f), style = Stroke(w * .055f))
            }
            else -> {
                drawCircle(ink, w * .22f, Offset(w * .62f, h * .24f))
                repeat(7) { band ->
                    val y = h * (.65f + band * .115f)
                    drawLine(ink, Offset(0f, y), Offset(w, y - h * .30f), w * .08f)
                }
            }
        }
        drawRect(Color.Black.copy(alpha = .17f), size = size.copy(width = w * .09f))
        drawLine(ground.copy(alpha = .6f), Offset(w * .09f, 0f), Offset(w * .09f, h))
    }
}

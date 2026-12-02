package dev.narratr.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.narratr.R
import dev.narratr.data.ProjectSummary
import dev.narratr.recording.CaptureMode
import dev.narratr.recording.CapturePhase
import dev.narratr.recording.CaptureState

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Library(
    books: List<ProjectSummary>?,
    capture: CaptureState,
    exportingId: String?,
    onDelete: (String) -> Unit,
    onSettings: () -> Unit,
    onOpen: (String) -> Unit,
    onCreate: () -> Unit,
    onImport: () -> Unit = {},
    importing: Boolean = false,
) {
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }
    val activeId = capture.projectId.takeIf { capture.isActive }
    val interrupted = capture.mode == CaptureMode.Append && capture.phase == CapturePhase.Interrupted
    val featuredId = activeId ?: capture.projectId.takeIf { interrupted }
    val ordered = remember(books, featuredId) {
        val all = books.orEmpty()
        val featured = if (featuredId == null) -1 else all.indexOfFirst { it.id == featuredId }
        if (featured <= 0) all else all.toMutableList().apply { add(0, removeAt(featured)) }
    }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val searchText = query.trim()
    val matches = remember(ordered, searchText) {
        if (searchText.isEmpty()) ordered else ordered.filter { it.title.contains(searchText, ignoreCase = true) }
    }
    val libraryScroll = rememberLazyListState()
    val searchScroll = rememberLazyListState()
    val field = remember { FocusRequester() }
    var focusSearch by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun closeSearch() {
        focus.clearFocus()
        query = ""
        searching = false
        focusSearch = false
    }
    BackHandler(enabled = searching, onBack = ::closeSearch)
    LaunchedEffect(searching, focusSearch) {
        if (searching && focusSearch) {
            field.requestFocus()
            focusSearch = false
        }
    }
    deletingId?.takeUnless { it == activeId || it == exportingId }?.let { id -> books?.find { it.id == id } }?.let { book ->
        ConfirmDialog("Delete audiobook?", "Delete “${book.title}” and its recordings from this device? This cannot be undone.",
            "Delete", { deletingId = null }) {
            deletingId = null
            onDelete(book.id)
        }
    }
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (searching) {
                IconButton(onClick = ::closeSearch) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close search") }
                OutlinedTextField(query, onValueChange = {
                    query = it
                    searchScroll.requestScrollToItem(0)
                }, modifier = Modifier.weight(1f).focusRequester(field), singleLine = true,
                    label = { Text("Search audiobooks") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    trailingIcon = if (query.isNotEmpty()) ({
                        IconButton(onClick = {
                            query = ""
                            searchScroll.requestScrollToItem(0)
                            field.requestFocus()
                        }) { Icon(Icons.Default.Close, "Clear search") }
                    }) else null)
            } else {
                Icon(painterResource(R.drawable.ic_narratr), null, Modifier.size(30.dp), tint = Color.Unspecified)
                Spacer(Modifier.width(9.dp))
                Text("Narratr", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Paper)
                if (!books.isNullOrEmpty()) IconButton(onClick = {
                    focusSearch = true
                    searching = true
                }) { Icon(Icons.Default.Search, "Search audiobooks") }
                IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings") }
            }
        }
        if (books == null) {
            Column(Modifier.weight(1f)) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        } else LazyColumn(Modifier.weight(1f), state = if (searching) searchScroll else libraryScroll,
            contentPadding = PaddingValues(bottom = 12.dp)) {
            if (!searching) item {
                Text("Audiobooks", Modifier.padding(top = 24.dp, bottom = 16.dp),
                    style = MaterialTheme.typography.displaySmall, color = Paper)
            }
            if (searching && matches.isEmpty()) item {
                Text("No matching audiobooks", Modifier.padding(vertical = 20.dp), color = Muted)
            } else if (books.isEmpty()) item {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Panel)) {
                    TapeArtwork(Modifier.fillMaxWidth().aspectRatio(1.7f))
                    Column(Modifier.fillMaxWidth().padding(20.dp)) {
                        Text("Your first audiobook", style = MaterialTheme.typography.headlineSmall, color = Paper)
                        LibraryActions(importing, onImport, onCreate)
                    }
                }
            }
            itemsIndexed(matches, key = { _, book -> book.id }) { index, book ->
                val recent = book.id == ordered.firstOrNull()?.id && (!searching || book.id == featuredId)
                val live = capture.takeIf { it.projectId == book.id && it.isActive }
                val wasInterrupted = interrupted && capture.projectId == book.id
                val canDelete = live == null && book.id != exportingId
                Surface(shape = RoundedCornerShape(if (recent) 20.dp else 10.dp),
                    color = if (recent) Panel else Background, modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).combinedClickable(
                            onClick = { onOpen(book.id) },
                            onClickLabel = if (live != null) "Return to recording" else "Open audiobook",
                            onLongClickLabel = "Delete project",
                            onLongClick = if (canDelete) ({ deletingId = book.id }) else null,
                        ).padding(horizontal = if (recent) 14.dp else 4.dp,
                            vertical = if (recent) 16.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            BookCover(book.id, Modifier.width(if (recent) 86.dp else 50.dp).aspectRatio(.72f))
                            Column(Modifier.weight(1f).padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (recent) Text(when {
                                    live != null -> "Return to recording"
                                    wasInterrupted -> "Recording interrupted"
                                    else -> "Latest project"
                                }, style = MaterialTheme.typography.labelMedium, color = if (wasInterrupted) RecordingRed else Accent)
                                Text(book.title, style = if (recent) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis, color = Paper)
                                val summary = if (live != null) {
                                    val subject = when (live.mode) {
                                        is CaptureMode.RoomTone -> "Background sample"
                                        CaptureMode.Retake -> "Replacement"
                                        else -> "Narration"
                                    }
                                    val phase = when (live.phase) {
                                        CapturePhase.Paused -> "paused"
                                        CapturePhase.Saving -> "saving"
                                        CapturePhase.Starting -> "starting"
                                        else -> "recording"
                                    }
                                    "$subject $phase  ·  ${clock(live.capturedFrames)}"
                                } else if (book.id == exportingId) {
                                    "Exporting MP3"
                                } else {
                                    val count = book.sectionCount
                                    "${clock(book.durationFrames)}  ·  $count ${if (count == 1) "section" else "sections"}"
                                }
                                Text(summary, color = if (live != null) RecordingRed else Muted, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (canDelete) IconButton(onClick = { deletingId = book.id }) {
                            Icon(painterResource(R.drawable.ic_delete_project), "Delete ${book.title}", tint = Muted)
                        }
                    }
                }
                if (recent) Spacer(Modifier.height(9.dp))
                else if (index < matches.lastIndex) HorizontalDivider(color = FineLine)
            }
        }
        if (searching || books?.isEmpty() != true) LibraryActions(importing, onImport, onCreate)
    }
}

@Composable
private fun LibraryActions(importing: Boolean, onImport: () -> Unit, onCreate: () -> Unit) {
    if (importing) LinearProgressIndicator(Modifier.fillMaxWidth())
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        androidx.compose.material3.OutlinedButton(onClick = onImport, enabled = !importing,
            modifier = Modifier.weight(1f).heightIn(min = 50.dp), contentPadding = PaddingValues(horizontal = 8.dp)) {
            Glyph(R.drawable.ic_import, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(7.dp))
            Text(if (importing) "Importing…" else "Import audio")
        }
        Button(onClick = onCreate, enabled = !importing, modifier = Modifier.weight(1.2f).heightIn(min = 50.dp),
            contentPadding = PaddingValues(horizontal = 8.dp),
            colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = Paper, contentColor = Panel)) {
            Icon(Icons.Default.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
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

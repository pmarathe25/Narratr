package dev.narratr.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.narratr.backup.BackupsScreen
import dev.narratr.backup.BackupsTab
import dev.narratr.data.ProjectSnapshot
import dev.narratr.recording.CaptureState
import dev.narratr.recording.RecordingService

@Composable
internal fun NarratrApp(model: StudioModel) {
    val selected by model.projectId.collectAsStateWithLifecycle()
    val currentBook by model.currentBook.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val editorState = key(selected) { rememberSaveableStateHolder() }
    val exporting by model.exporting.collectAsStateWithLifecycle()
    val notice by model.notice.collectAsStateWithLifecycle()
    val capture by RecordingService.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val backupsTab by model.backupsTab.collectAsStateWithLifecycle()
    var newProject by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(notice) {
        val message = notice ?: return@LaunchedEffect
        snackbar.showSnackbar(message)
        if (model.notice.value == message) model.report(null)
    }

    Scaffold(
        snackbarHost = {
            if (selected == null || backupsTab != null) SnackbarHost(snackbar)
        },
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val id = selected
            val current = currentBook?.takeIf { it.id == id }
            val tab = backupsTab
            BackHandler(enabled = id != null && tab == null) { model.open(null) }
            if (id != null && current == null) {
                LoadingAudiobooks()
            } else if (tab != null) {
                BackupsScreen(
                    project = current,
                    tab = tab,
                    onTabChange = model::showBackups,
                    onBack = { model.showBackups(null) },
                    onRestored = model::open,
                )
            } else if (id == null) {
                val books by model.library.collectAsStateWithLifecycle()
                val library = books
                if (library == null) {
                    LoadingAudiobooks()
                } else {
                    Library(
                        library, listState, capture, exporting,
                        onOpen = model::open,
                        onCreate = { newProject = true },
                        onBackups = { model.showBackups(BackupsTab.Backup) },
                        onRestore = { model.showBackups(BackupsTab.Restore) },
                        onCancelExport = model::cancelExport,
                    )
                }
            } else if (current != null) {
                editorState.SaveableStateProvider(id) {
                    Editor(current, capture, model, { model.open(null) }, {
                        model.showBackups(BackupsTab.Backup)
                    }, snackbarHostState = snackbar)
                }
            }
        }
    }

    if (newProject) {
        TextEntryDialog(
            title = "New audiobook",
            label = "Project title",
            confirmLabel = "Create",
            onDismiss = { newProject = false },
        ) { title ->
            newProject = false
            model.create(title)
        }
    }
}

@Composable
private fun LoadingAudiobooks() {
    CircularProgressIndicator(
        Modifier.padding(24.dp).semantics { contentDescription = "Loading audiobooks" },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Library(
    books: List<ProjectSnapshot>,
    listState: LazyListState,
    capture: CaptureState,
    exporting: ExportStatus?,
    onOpen: (String) -> Unit,
    onCreate: () -> Unit,
    onBackups: () -> Unit,
    onRestore: () -> Unit,
    onCancelExport: (String) -> Unit,
) {
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
        TopAppBar(
            title = {
                Text("Narratr", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
            },
            actions = { TextButton(onClick = onBackups) { Text("Backups") } },
            windowInsets = WindowInsets(0, 0, 0, 0),
        )
        LazyColumn(
            Modifier.fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Text(
                    "Audiobooks",
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.displaySmall,
                )
                if (books.isNotEmpty()) {
                    Button(onClick = onCreate, modifier = Modifier.padding(top = 12.dp)) { Text("New audiobook") }
                }
            }
            if (books.isEmpty()) {
                item {
                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Start your first audiobook", style = MaterialTheme.typography.titleLarge,
                                fontFamily = FontFamily.Serif)
                            Button(onClick = onCreate) { Text("New audiobook") }
                            TextButton(onClick = onRestore) { Text("Restore from Drive") }
                        }
                    }
                }
            }
            items(books, key = { it.id }) { book ->
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column {
                        Column(
                            Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Open audiobook") {
                                onOpen(book.id)
                            }.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(book.title, style = MaterialTheme.typography.titleLarge)
                            val sections = book.timeline.sections.size
                            Text(
                                if (capture.isActive && capture.projectId == book.id) "Recording session active"
                                else "${clock(book.durationFrames)}  ·  $sections ${if (sections == 1) "section" else "sections"}",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (exporting?.projectId == book.id) {
                            ExportProgress(exporting, onCancel = { onCancelExport(book.id) })
                        }
                    }
                }
            }
        }
    }
}

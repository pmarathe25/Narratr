package dev.narratr.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.narratr.audio.AudioRenderer
import dev.narratr.audio.TimelinePlayback
import dev.narratr.backup.BackupsTab
import dev.narratr.data.ProjectRepository
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.export.ExportDestination
import dev.narratr.export.ExportSection
import dev.narratr.export.Mp3Exporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class StudioModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    val repository = ProjectRepository.open(app)
    val renderer = AudioRenderer(app.filesDir)
    val library = repository.observeProjects().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val projectId = savedState.getStateFlow<String?>("projectId", null)
    val backupsTab = savedState.getStateFlow<BackupsTab?>("backupsTab", null)
    @OptIn(ExperimentalCoroutinesApi::class)
    val currentBook = projectId.flatMapLatest { id ->
        if (id == null) flowOf(null) else repository.observeProject(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val playbackEngine = TimelinePlayback(renderer)
    private var playbackGeneration = 0L
    private val mutableListening = MutableStateFlow<PlaybackStatus?>(null)
    val listening = mutableListening.asStateFlow()
    private val mutableNotice = MutableStateFlow<String?>(null)
    val notice = mutableNotice.asStateFlow()
    private var editingTool: String? = null
    private val mutableToolNotice = MutableStateFlow<ToolNotice?>(null)
    val toolNotice = mutableToolNotice.asStateFlow()

    fun attachTool(id: String) {
        editingTool = id
        if (mutableToolNotice.value?.toolId != id) mutableToolNotice.value = null
    }

    fun detachTool(id: String) {
        if (editingTool == id) editingTool = null
    }

    fun reportToolFailure(message: String) {
        val id = editingTool
        if (id == null) report(message) else mutableToolNotice.value = ToolNotice(id, message)
    }
    private val mutableExport = MutableStateFlow<ExportStatus?>(null)
    val exporting = mutableExport.asStateFlow()
    private var exportJob: Job? = null
    private var pendingExport: ProjectSnapshot? = null

    fun open(id: String?) {
        showBackups(null)
        if (id == projectId.value) return
        stopPlayback()
        savedState["projectId"] = id
    }

    fun showBackups(tab: BackupsTab?) {
        if (tab != null) stopPlayback()
        savedState["backupsTab"] = tab
    }

    fun create(title: String) = action {
        open(repository.createProject(title).id)
    }

    fun openExisting(id: String) = action {
        if (repository.getProject(id) != null) open(id)
    }

    fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                reportToolFailure(failure.message ?: "This action could not be completed.")
            }
        }
    }

    fun report(message: String?) {
        mutableNotice.value = message
    }

    fun play(book: ProjectSnapshot, start: Long, end: Long, cleaned: Boolean, preview: Boolean) {
        stopPlayback()
        if (end <= start) return
        val generation = ++playbackGeneration
        var lastSaved = start
        mutableListening.value = PlaybackStatus(book.id, start, preview, cleaned)
        try {
            playbackEngine.start(
                book = book,
                start = start,
                endExclusive = end,
                cleaned = cleaned,
                onPosition = { frame ->
                    viewModelScope.launch {
                        if (playbackGeneration == generation) {
                            mutableListening.value = mutableListening.value?.copy(frame = frame)
                            if (!preview && frame - lastSaved >= SAMPLE_RATE * 15L) {
                                lastSaved = frame
                                remember(book.id, frame)
                            }
                        }
                    }
                },
                onDone = { failure ->
                    viewModelScope.launch {
                        if (playbackGeneration == generation) {
                            val finalFrame = mutableListening.value?.frame ?: start
                            mutableListening.value = null
                            if (!preview) remember(book.id, if (failure == null) end else finalFrame)
                            if (failure != null) reportToolFailure(failure.message ?: "Playback ended unexpectedly.")
                        }
                    }
                },
            )
        } catch (failure: Exception) {
            mutableListening.value = null
            reportToolFailure(failure.message ?: "Playback could not start.")
        }
    }

    fun switchCleanup(projectId: String, cleaned: Boolean, preview: Boolean) {
        val active = mutableListening.value ?: return
        if (active.projectId != projectId || active.preview != preview || active.cleaned == cleaned) return
        playbackEngine.setCleaned(cleaned)
        mutableListening.value = active.copy(cleaned = cleaned)
    }

    fun stopPlayback() {
        val active = mutableListening.value
        playbackGeneration++
        mutableListening.value = null
        playbackEngine.stop()
        if (active != null && !active.preview) remember(active.projectId, active.frame)
    }

    fun remember(id: String, frame: Long, onFailure: () -> Unit = {}) = action {
        try {
            repository.setListeningPosition(id, frame)
        } catch (failure: Exception) {
            onFailure()
            throw failure
        }
    }

    fun prepareExport(book: ProjectSnapshot) {
        pendingExport = book
    }

    fun finishExportSelection(projectId: String, destination: ExportDestination?) {
        val snapshot = pendingExport?.takeIf { it.id == projectId }
        pendingExport = null
        if (destination != null) action {
            val book = snapshot ?: repository.getProject(projectId)
            if (book != null) export(book, destination)
        }
    }

    private fun export(book: ProjectSnapshot, destination: ExportDestination) {
        mutableExport.value?.let { current ->
            report("An export is already running for ${current.projectTitle}.")
            return
        }
        stopPlayback()
        val starting = ExportStatus(book.id, book.title, "Measuring loudness", null)
        mutableExport.value = starting
        exportJob = viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val exporter = Mp3Exporter(context) {
                    withContext(Dispatchers.Main.immediate) {
                        mutableExport.value = starting.copy(label = "Saving MP3", canCancel = false)
                    }
                }
                val files: List<Uri> = exporter.export(
                    destination = destination,
                    totalFrames = book.durationFrames,
                    sections = book.timeline.sections.map { ExportSection(it.title, it.frame) },
                ) { emit ->
                    withContext(Dispatchers.IO) {
                        val scope = currentCoroutineContext()
                        val profile = renderer.scanMastering(book, checkActive = { scope.ensureActive() })
                        val encoding = starting.copy(label = "Encoding MP3", fraction = 0f)
                        mutableExport.value = encoding
                        var encoded = 0L
                        var lastPercent = 0
                        renderer.render(book, mastering = profile, checkActive = { scope.ensureActive() }) { data, count ->
                            emit(data, count)
                            encoded += count
                            val percent = (100.0 * encoded / book.durationFrames).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                mutableExport.value = encoding.copy(fraction = percent / 100f)
                                lastPercent = percent
                            }
                        }
                    }
                }
                val filesLabel = if (files.size == 1) "one MP3" else "${files.size} MP3 files"
                report("Exported $filesLabel for ${book.title}.")
            } catch (_: CancellationException) {
                report("Export canceled for ${book.title}.")
            } catch (failure: Exception) {
                report("Could not export ${book.title}. ${failure.message.orEmpty()}".trim())
            } finally {
                mutableExport.value = null
            }
        }
    }

    fun cancelExport(projectId: String) {
        val status = mutableExport.value ?: return
        if (status.projectId == projectId && status.canCancel) exportJob?.cancel()
    }

    override fun onCleared() {
        playbackEngine.stop()
    }
}

internal data class ToolNotice(val toolId: String, val message: String)
internal data class PlaybackStatus(val projectId: String, val frame: Long, val preview: Boolean, val cleaned: Boolean)
internal data class ExportStatus(
    val projectId: String,
    val projectTitle: String,
    val label: String,
    val fraction: Float?,
    val canCancel: Boolean = true,
)

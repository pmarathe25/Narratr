package dev.narratr.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.narratr.audio.AudioRenderer
import dev.narratr.audio.TimelinePlayback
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class StudioModel(app: Application) : AndroidViewModel(app) {
    val repository = ProjectRepository.open(app)
    val renderer = AudioRenderer(app.filesDir)
    val library = repository.observeProjectSummaries()

    private val selectedProject = MutableStateFlow<String?>(null)
    val projectId: StateFlow<String?> = selectedProject.asStateFlow()

    private val playbackEngine = TimelinePlayback(app, renderer)
    private var playbackGeneration = 0L
    private val mutableListening = MutableStateFlow<PlaybackStatus?>(null)
    val listening = mutableListening.asStateFlow()
    private val mutableNotice = MutableStateFlow<String?>(null)
    val notice = mutableNotice.asStateFlow()
    private val mutableExport = MutableStateFlow<ExportStatus?>(null)
    val exporting = mutableExport.asStateFlow()
    private var exportJob: Job? = null
    private var pendingExport: ProjectSnapshot? = null

    fun open(id: String?) {
        if (id == selectedProject.value) return
        stopPlayback()
        selectedProject.value = id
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
                report(failure.message ?: "This action could not be completed.")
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
        mutableListening.value = PlaybackStatus(book.id, start, preview)
        try {
            playbackEngine.start(
                book = book,
                start = start,
                endExclusive = end,
                cleaned = cleaned,
                transient = preview,
                onPosition = { frame ->
                    viewModelScope.launch {
                        if (playbackGeneration == generation) {
                            mutableListening.value = PlaybackStatus(book.id, frame, preview)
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
                            if (failure != null) report(failure.message ?: "Playback ended unexpectedly.")
                        }
                    }
                },
            )
        } catch (failure: Exception) {
            mutableListening.value = null
            report(failure.message ?: "Playback could not start.")
        }
    }

    fun stopPlayback(savePosition: Boolean = true) {
        val active = mutableListening.value
        playbackGeneration++
        mutableListening.value = null
        playbackEngine.stop()
        if (savePosition && active != null && !active.preview) remember(active.projectId, active.frame)
    }

    fun remember(id: String, frame: Long) = action {
        repository.setListeningPosition(id, frame)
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
        if (exportJob?.isCompleted == false) return
        stopPlayback()
        val totalFrames = book.durationFrames
        mutableExport.value = ExportStatus("Measuring loudness", null)
        exportJob = viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val files: List<Uri> = Mp3Exporter(context).export(
                    destination = destination,
                    totalFrames = totalFrames,
                    sections = book.timeline.sections.map { ExportSection(it.title, it.frame) },
                ) { emit ->
                    withContext(Dispatchers.IO) {
                        val scope = currentCoroutineContext()
                        var encoded = 0L
                        var lastReported = 0L
                        val reportInterval = maxOf(SAMPLE_RATE / 5L, totalFrames / 200)
                        renderer.renderMastered(
                            book, checkActive = { scope.ensureActive() },
                            onMeasured = { mutableExport.value = ExportStatus("Encoding MP3", 0f) },
                        ) { data, count ->
                            emit(data, count)
                            encoded += count
                            if (encoded - lastReported >= reportInterval || encoded == totalFrames) {
                                lastReported = encoded
                                mutableExport.value = ExportStatus("Encoding MP3", (encoded.toDouble() / totalFrames).toFloat())
                            }
                        }
                    }
                }
                report(if (files.size == 1) "Exported one MP3." else "Exported ${files.size} MP3 files.")
            } catch (_: CancellationException) {
                report("Export canceled.")
            } catch (failure: Exception) {
                report(failure.message ?: "Export could not finish.")
            } finally {
                mutableExport.value = null
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
    }

    override fun onCleared() {
        playbackEngine.stop()
    }
}

internal data class PlaybackStatus(val projectId: String, val frame: Long, val preview: Boolean)
internal data class ExportStatus(val label: String, val fraction: Float?)

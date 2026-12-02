package dev.narratr.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.narratr.audio.AudioRenderer
import dev.narratr.audio.TimelinePlayback
import dev.narratr.audio.inspectRoomTone
import dev.narratr.data.AudioEffect
import dev.narratr.data.TimelineLayout
import dev.narratr.data.changeEffect
import dev.narratr.data.ProjectRepository
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.export.ExportDestination
import dev.narratr.export.ExportSection
import dev.narratr.export.Mp3Exporter
import dev.narratr.recording.RecordingOverlayController
import dev.narratr.recording.RecordingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val EFFECT_PREVIEW_FRAMES = SAMPLE_RATE * 20L

internal class StudioModel(app: Application) : AndroidViewModel(app) {
    val repository = ProjectRepository.open(app)
    val renderer = AudioRenderer(app)
    val library = repository.observeProjectSummaries()

    private val selectedProject = MutableStateFlow<String?>(null)
    val projectId: StateFlow<String?> = selectedProject.asStateFlow()
    private val mutableTakesExpanded = MutableStateFlow(false)
    val takesExpanded = mutableTakesExpanded.asStateFlow()

    fun setTakesExpanded(expanded: Boolean) {
        mutableTakesExpanded.value = expanded
    }

    private val playbackEngine = TimelinePlayback(app, renderer)
    private var playbackGeneration = 0L
    private var previewPreparation: Job? = null
    private val mutableListening = MutableStateFlow<PlaybackStatus?>(null)
    val listening = mutableListening.asStateFlow()
    private val mutableNotice = MutableStateFlow<String?>(null)
    val notice = mutableNotice.asStateFlow()
    private val mutableExport = MutableStateFlow<ExportStatus?>(null)
    val exporting = mutableExport.asStateFlow()
    private val mutableLastExports = MutableStateFlow<Map<String, List<Uri>>>(emptyMap())
    val lastExports = mutableLastExports.asStateFlow()
    private var exportJob: Job? = null
    private var pendingExport: ProjectSnapshot? = null

    fun open(id: String?) {
        if (id == selectedProject.value) return
        stopPlayback()
        if (RecordingOverlayController.project.value?.id != id) RecordingOverlayController.arm(null)
        selectedProject.value = id
    }

    private val preferences = app.getSharedPreferences("recording_settings", android.content.Context.MODE_PRIVATE)
    private val mutablePrompt = MutableStateFlow(preferences.getBoolean("prompt_for_room_tone", true))
    val promptForRoomTone = mutablePrompt.asStateFlow()

    fun setPromptForRoomTone(enabled: Boolean) {
        preferences.edit().putBoolean("prompt_for_room_tone", enabled).apply()
        mutablePrompt.value = enabled
    }

    suspend fun checkRoomTone(take: SourceTake) =
        inspectRoomTone(getApplication<Application>().filesDir, take, RecordingService.BACKGROUND_SAMPLE_FRAMES)

    fun deleteProject(id: String) = action {
        val capture = RecordingService.state.value
        check(!(capture.isActive && capture.projectId == id)) { "Finish recording before deleting this project." }
        check(exporting.value?.projectId != id) { "Finish exporting before deleting this project." }
        repository.deleteProject(id)
        clearRetakeRanges(getApplication<Application>(), id)
        mutableLastExports.update { it - id }
        if (selectedProject.value == id) open(null)
    }

    private val mutableImport = MutableStateFlow(false)
    val importing = mutableImport.asStateFlow()

    fun importAudio(uri: Uri) = action {
        if (!mutableImport.compareAndSet(false, true)) return@action
        try {
            open(dev.narratr.audio.importAudio(getApplication(), uri, repository).id)
        } finally {
            mutableImport.value = false
        }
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

    fun previewEffect(book: ProjectSnapshot, effect: AudioEffect, range: Selection) {
        stopPlayback()
        mutableListening.value = PlaybackStatus(book.id, range.start, preview = true, preparing = true)
        previewPreparation = viewModelScope.launch {
            try {
                val (preview, excerpt) = withContext(Dispatchers.Default) {
                    val edit = book.timeline.changeEffect(effect)
                    val before = TimelineLayout(book.timeline.spans)
                    val after = TimelineLayout(edit.spans)
                    val start = after.mapFrame(before, range.start)
                    val end = after.mapFrame(before, range.end)
                    book.copy(timeline = edit) to Selection(start, start + (end - start).coerceIn(0, EFFECT_PREVIEW_FRAMES))
                }
                previewPreparation = null
                play(preview, excerpt.start, excerpt.end, cleaned = true, preview = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                previewPreparation = null
                mutableListening.value = null
                report(failure.message ?: "Could not prepare the effect preview.")
            }
        }
    }

    fun play(book: ProjectSnapshot, start: Long, end: Long, cleaned: Boolean, preview: Boolean, takePreview: TakePreview? = null) {
        stopPlayback()
        if (end <= start) return
        val generation = ++playbackGeneration
        var lastSaved = start
        val playback = PlaybackStatus(book.id, start, preview, preparing = true, takePreview = takePreview)
        mutableListening.value = playback
        try {
            playbackEngine.start(
                book = book,
                start = start,
                endExclusive = end,
                cleaned = cleaned,
                transient = preview,
                onReady = {
                    viewModelScope.launch {
                        if (playbackGeneration == generation) mutableListening.update { it?.copy(preparing = false) }
                    }
                },
                onPosition = { frame ->
                    viewModelScope.launch {
                        if (playbackGeneration == generation) {
                            mutableListening.value = playback.copy(frame = frame, preparing = false,
                                estimatedLevel = playbackEngine.estimatedLevel)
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
        previewPreparation?.cancel()
        previewPreparation = null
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
        check(exporting.value == null) { "An export is already in progress." }
        stopPlayback()
        val totalFrames = book.durationFrames
        val measuring = if (book.timeline.effects == null) book.timeline.normalizationLufs != null
            else book.timeline.spans.any { it.normalizationIndex != null }
        mutableExport.value = ExportStatus(book.id, book.title,
            if (measuring) "Measuring loudness" else "Encoding MP3", null)
        fun progress(fraction: Float) {
            mutableExport.update { status ->
                if (status == null || status.canceling) status else status.copy(label = "Encoding MP3", fraction = fraction)
            }
        }
        exportJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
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
                            onMeasured = { progress(0f) },
                        ) { data, count ->
                            emit(data, count)
                            encoded += count
                            if (encoded - lastReported >= reportInterval || encoded == totalFrames) {
                                lastReported = encoded
                                progress((encoded.toDouble() / totalFrames).toFloat())
                            }
                        }
                    }
                }
                mutableLastExports.update { it + (book.id to files) }
                val count = if (files.size == 1) "one MP3" else "${files.size} MP3 files"
                report("Exported ${book.title} to $count.")
            } catch (_: CancellationException) {
                report("Canceled the export of ${book.title}.")
            } catch (failure: Exception) {
                report(failure.message ?: "Export could not finish.")
            } finally {
                mutableExport.value = null
            }
        }
    }

    fun cancelExport() {
        mutableExport.update { it?.copy(label = "Canceling export…", fraction = null, canceling = true) }
        exportJob?.cancel()
    }

    override fun onCleared() {
        playbackEngine.stop()
    }
}

internal data class PlaybackStatus(
    val projectId: String,
    val frame: Long,
    val preview: Boolean,
    val preparing: Boolean = false,
    val estimatedLevel: Boolean = false,
    val takePreview: TakePreview? = null,
)

internal sealed interface TakePreview {
    val regionId: String?

    data class Version(override val regionId: String?, val versionId: String) : TakePreview
    data class Join(override val regionId: String?, val versionId: String, val first: Boolean) : TakePreview
}
internal data class ExportStatus(
    val projectId: String,
    val projectTitle: String,
    val label: String,
    val fraction: Float?,
    val canceling: Boolean = false,
)

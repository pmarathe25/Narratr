package dev.narratr.recording

import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectRepository
import dev.narratr.data.RetakePassage
import kotlinx.serialization.json.Json
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.Section
import dev.narratr.data.TakeKind
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID

private const val CHUNK_FRAMES = SAMPLE_RATE * 60
private const val SYNC_INTERVAL_FRAMES = SAMPLE_RATE * 2
private const val STORAGE_RESERVE_BYTES = 4L * 1024 * 1024

private class LowRecordingStorage : IOException("Storage is running low.")

/** One journal per take. A promoted PCM chunk is never opened for writing again. */
internal class CaptureJournal private constructor(
    val directory: File,
    private var metadata: Metadata,
) {
    private val manifest = AtomicFile(File(directory, "capture.json"))
    private var output: FileOutputStream? = null
    private var chunkIndex = 0L
    private var framesInChunk = 0
    private var nextSyncFrame = SYNC_INTERVAL_FRAMES.toLong()
    var capturedFrames = 0L
        private set

    val projectId: String get() = metadata.projectId
    val takeId: String get() = metadata.takeId

    fun write(samples: ShortArray, count: Int, bytes: ByteArray) {
        var offset = 0
        while (offset < count) {
            if (output == null) {
                ensureStorage()
                output = FileOutputStream(chunkFile(chunkIndex, "part"))
                syncDirectory(directory)
            }
            val frames = minOf(count - offset, CHUNK_FRAMES - framesInChunk)
            for (index in 0 until frames) {
                val sample = samples[offset + index].toInt()
                bytes[2 * index] = sample.toByte()
                bytes[2 * index + 1] = (sample shr 8).toByte()
            }
            output!!.write(bytes, 0, frames * 2)
            offset += frames
            framesInChunk += frames
            capturedFrames += frames
            if (framesInChunk == CHUNK_FRAMES) sealChunk()
            if (capturedFrames >= nextSyncFrame) {
                output?.fd?.sync()
                nextSyncFrame = capturedFrames + SYNC_INTERVAL_FRAMES
                ensureStorage()
            }
        }
    }

    fun sealChunk() {
        val stream = output ?: return
        output = null
        stream.use { it.fd.sync() }
        promote(chunkFile(chunkIndex, "part"), alreadySynced = true)
        chunkIndex++
        framesInChunk = 0
    }

    fun addSection() {
        val marker = Cue(
            id = UUID.randomUUID().toString(),
            title = "Section ${metadata.nextSectionNumber + metadata.cues.size}",
            frame = capturedFrames,
        )
        // Sync the open chunk before making the cue durable.
        output?.fd?.sync()
        update(metadata.copy(cues = metadata.cues + marker))
    }

    fun updateBoundary(startFrame: Long, nextSectionNumber: Int) {
        if (startFrame != metadata.startFrame || nextSectionNumber != metadata.nextSectionNumber) {
            update(metadata.copy(startFrame = startFrame, nextSectionNumber = nextSectionNumber))
        }
    }

    fun finish(message: String?, cancel: Boolean) {
        if (cancel) {
            // Write this first so a crash while disposing cannot resurrect a cancelled draft.
            update(metadata.copy(discard = true))
            closeOutput()
            return
        }
        var stopMessage = message
        try {
            sealChunk()
        } catch (failure: Exception) {
            stopMessage = stopMessage ?: failure.localizedMessage ?: "The recording file could not be saved."
            closeOutput()
        }
        update(metadata.copy(completed = true, message = stopMessage))
    }

    fun closeOutput() {
        val stream = output
        output = null
        runCatching { stream?.close() }
    }

    private fun ensureStorage() {
        if (directory.usableSpace < STORAGE_RESERVE_BYTES + SYNC_INTERVAL_FRAMES * 2) {
            throw LowRecordingStorage()
        }
    }

    suspend fun publish(repository: ProjectRepository): CaptureState {
        val initialState = CaptureState(projectId, takeId, metadata.mode, startFrame = metadata.startFrame)
        if (metadata.discard) {
            if (repository.getProject(projectId) != null) repository.discardTake(projectId, takeId)
            removeDirectory()
            return initialState.copy(takeId = null, phase = CapturePhase.Finished, message = "Recording cancelled.")
        }

        // The partial file may contain complete frames written just before a process or storage failure.
        directory.listFiles().orEmpty().filter { it.name.matches(partPattern) }.sortedBy(File::getName)
            .forEach { promote(it) }
        val files = directory.listFiles().orEmpty().filter { it.name.matches(pcmPattern) }.sortedBy(File::getName)
        val frames = files.sumOf { it.length() / 2 }
        val message = metadata.message ?: if (!metadata.completed) "Recording stopped unexpectedly." else null
        if (repository.getProject(projectId) == null) {
            removeDirectory()
            return initialState.copy(takeId = null, phase = CapturePhase.Failed, message = "Project was removed.")
        }
        if (frames == 0L) {
            repository.discardTake(projectId, takeId)
            removeDirectory()
            return initialState.copy(
                takeId = null,
                phase = if (message == null) CapturePhase.Finished else CapturePhase.Interrupted,
                message = message ?: "No audio was captured.",
            )
        }

        val mode = metadata.mode
        repository.beginTake(projectId, takeId, mode.takeKind, (mode as? CaptureMode.Retake)?.passage, mode.pendingRoomSampleFor)
        val chunks = files.map { PcmChunk("recordings/$takeId/${it.name}", it.length() / 2) }
        val sections = metadata.cues.map { Section(id = it.id, title = it.title, frame = it.frame.coerceAtMost(frames)) }
        repository.commitTake(projectId, takeId, chunks, sections, interrupted = message != null)
        if (mode is CaptureMode.RoomTone && !mode.deferAssignment) {
            repository.assignRoomTone(projectId, mode.recordingTakeId, takeId)
        }
        manifest.delete()
        syncDirectory(directory)
        return initialState.copy(
            phase = if (message == null) CapturePhase.Finished else CapturePhase.Interrupted,
            capturedFrames = frames,
            message = message,
        )
    }

    private fun chunkFile(index: Long, suffix: String) = File(directory, "%012d.%s".format(Locale.ROOT, index, suffix))

    private fun promote(part: File, alreadySynced: Boolean = false) {
        val length = part.length()
        val wholeFrames = length - length % 2
        if (wholeFrames == 0L) {
            if (!part.delete()) throw IOException("Could not remove an empty recording chunk.")
        } else {
            if (!alreadySynced || wholeFrames != length) RandomAccessFile(part, "rw").use {
                if (wholeFrames != length) it.setLength(wholeFrames)
                it.fd.sync()
            }
            val sealed = File(directory, part.nameWithoutExtension + ".pcm")
            if (sealed.exists() || !part.renameTo(sealed)) throw IOException("Could not save a recording chunk.")
        }
        syncDirectory(directory)
    }

    private fun update(newMetadata: Metadata) {
        val stream = manifest.startWrite()
        try {
            stream.write(newMetadata.toJson().toString().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            manifest.finishWrite(stream)
        } catch (failure: Exception) {
            manifest.failWrite(stream)
            throw failure
        }
        metadata = newMetadata
        syncDirectory(directory)
    }

    private fun removeDirectory() {
        // Keep the journal until all audio is removed, so an incomplete cleanup can be retried.
        directory.listFiles().orEmpty().filter { !it.name.startsWith("capture.json") }.forEach {
            if (!it.delete()) throw IOException("Could not remove a recording chunk.")
        }
        manifest.delete()
        if (!directory.delete()) throw IOException("Could not remove the recording directory.")
        syncDirectory(directory.parentFile!!)
    }

    private data class Cue(val id: String, val title: String, val frame: Long)

    private data class Metadata(
        val projectId: String,
        val takeId: String,
        val mode: CaptureMode,
        val startFrame: Long,
        val nextSectionNumber: Int,
        val cues: List<Cue> = emptyList(),
        val completed: Boolean = false,
        val message: String? = null,
        val discard: Boolean = false,
    ) {
        fun toJson() = JSONObject().apply {
            put("projectId", projectId)
            put("takeId", takeId)
            put("mode", mode.takeKind.name)
            if (mode is CaptureMode.Retake && mode.passage != null) {
                put("retakePassage", Json.encodeToString(RetakePassage.serializer(), mode.passage))
            }
            if (mode is CaptureMode.RoomTone) {
                put("recordingTakeId", mode.recordingTakeId)
                put("deferAssignment", mode.deferAssignment)
            }
            put("startFrame", startFrame)
            put("nextSectionNumber", nextSectionNumber)
            put("completed", completed)
            put("discard", discard)
            put("message", message)
            put("cues", JSONArray().apply {
                for (cue in cues) put(JSONObject().apply {
                    put("id", cue.id)
                    put("title", cue.title)
                    put("frame", cue.frame)
                })
            })
        }

        companion object {
            fun read(json: JSONObject): Metadata = with(json) {
                val kind = TakeKind.valueOf(getString("mode"))
                val mode = when (kind) {
                    TakeKind.RECORDING -> CaptureMode.Append
                    TakeKind.RETAKE -> CaptureMode.Retake(if (isNull("retakePassage")) null else
                        Json.decodeFromString(RetakePassage.serializer(), getString("retakePassage")))
                    TakeKind.ROOM_TONE -> CaptureMode.RoomTone(getString("recordingTakeId"), optBoolean("deferAssignment"))
                }
                val cues = getJSONArray("cues")
                Metadata(
                    projectId = getString("projectId"),
                    takeId = getString("takeId"),
                    mode = mode,
                    startFrame = getLong("startFrame"),
                    nextSectionNumber = getInt("nextSectionNumber"),
                    cues = List(cues.length()) { index ->
                        val cue = cues.getJSONObject(index)
                        Cue(cue.getString("id"), cue.getString("title"), cue.getLong("frame"))
                    },
                    completed = optBoolean("completed"),
                    message = if (isNull("message")) null else getString("message"),
                    discard = optBoolean("discard"),
                )
            }
        }
    }

    companion object {
        private val pcmPattern = Regex("[0-9]{12}\\.pcm")
        private val partPattern = Regex("[0-9]{12}\\.part")

        fun create(files: File, state: CaptureState, nextSectionNumber: Int): CaptureJournal {
            val takeId = requireNotNull(state.takeId)
            val parent = File(files, "recordings")
            if (!parent.isDirectory && !parent.mkdir()) throw IOException("Could not create the recordings folder.")
            syncDirectory(files)
            val directory = File(parent, takeId)
            if (!directory.mkdir()) throw IOException("Could not create the take folder.")
            syncDirectory(parent)
            val metadata = Metadata(requireNotNull(state.projectId), takeId, requireNotNull(state.mode), state.startFrame, nextSectionNumber)
            return CaptureJournal(directory, metadata).apply { update(metadata) }
        }

        fun pendingDirectories(files: File): List<File> = File(files, "recordings").listFiles().orEmpty()
            .filter { it.isDirectory && (File(it, "capture.json").isFile || File(it, "capture.json.bak").isFile) }
            .sortedBy { File(it, "capture.json").lastModified() }

        fun read(directory: File): CaptureJournal {
            val json = JSONObject(AtomicFile(File(directory, "capture.json")).readFully().toString(Charsets.UTF_8))
            val metadata = Metadata.read(json)
            check(directory.name == metadata.takeId) { "Recording journal is in the wrong folder." }
            return CaptureJournal(directory, metadata)
        }

        /** Identify a finished local take's dedicated folder without following links or a pending journal. */
        fun ownedFinishedDirectory(files: File, takeId: String, paths: Set<String>): File? {
            if (paths.isEmpty() || runCatching { UUID.fromString(takeId).toString() }.getOrNull() != takeId) return null
            val parent = File(files.canonicalFile, "recordings")
            val directory = File(parent, takeId)
            if (directory.canonicalFile != directory) return null
            val children = directory.listFiles() ?: return null
            if (children.any { !it.name.matches(pcmPattern) || it.canonicalFile != it || !it.isFile }) return null
            val expected = children.map { "recordings/$takeId/${it.name}" }.toSet()
            return directory.takeIf { expected == paths }
        }

        private fun syncDirectory(directory: File) {
            val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(descriptor)
            } finally {
                Os.close(descriptor)
            }
        }
    }
}

internal val CaptureMode.takeKind: TakeKind get() = when (this) {
    CaptureMode.Append -> TakeKind.RECORDING
    is CaptureMode.Retake -> TakeKind.RETAKE
    is CaptureMode.RoomTone -> TakeKind.ROOM_TONE
}

internal val CaptureMode.pendingRoomSampleFor: String?
    get() = (this as? CaptureMode.RoomTone)?.takeIf { it.deferAssignment }?.recordingTakeId

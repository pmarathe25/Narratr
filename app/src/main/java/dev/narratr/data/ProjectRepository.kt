package dev.narratr.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import dev.narratr.audio.RenderDiskCache
import dev.narratr.backup.DriveBackup
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.lang.ref.WeakReference
import java.util.Enumeration
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

internal data class ProjectSummary(val id: String, val title: String, val durationFrames: Long, val sectionCount: Int)

@OptIn(ExperimentalSerializationApi::class)
class ProjectRepository internal constructor(
    private val context: Context,
    private val database: ProjectDatabase,
) {
    private val dao = database.projects()
    @Volatile private var cachedSnapshot: CachedSnapshot? = null

    fun observeProjects(): Flow<List<ProjectSnapshot>> =
        dao.observeProjects().distinctUntilChanged().map { listProjects() }.distinctUntilChanged().flowOn(Dispatchers.IO)

    internal fun observeProjectSummaries(): Flow<List<ProjectSummary>> = dao.observeProjects()
        .distinctUntilChanged()
        .map { rows -> rows.mapNotNull { it.summary() ?: backfillSummary(it.id) } }
        .distinctUntilChanged().flowOn(Dispatchers.IO)

    fun observeProject(id: String): Flow<ProjectSnapshot?> =
        dao.observeProject(id).distinctUntilChanged().map { getProject(id) }.distinctUntilChanged().flowOn(Dispatchers.IO)

    suspend fun listProjects(): List<ProjectSnapshot> = database.withTransaction {
        dao.projects().map { read(it) }
    }

    internal suspend fun listProjectIds(): List<String> = dao.projectIds()

    suspend fun getProject(id: String): ProjectSnapshot? = database.withTransaction {
        dao.project(id)?.let { read(it) }
    }

    private suspend fun backfillSummary(id: String): ProjectSummary? = database.withTransaction {
        val row = dao.project(id) ?: return@withTransaction null
        row.summary() ?: read(row).toRow(row.updatedAt).also { dao.putProject(it) }.summary()
    }

    suspend fun createProject(title: String, importedTake: SourceTake? = null): ProjectSnapshot {
        val project = ProjectSnapshot(
            id = newId(),
            title = label(title),
            takes = listOfNotNull(importedTake),
            timeline = TimelineState(
                spans = listOfNotNull(importedTake?.let { TimelineSpan(it.id, 0, it.frameCount) }),
                sections = listOf(Section(newId(), "Introduction", 0L, markerNumber = 1)),
                cleanup = CleanupSettings(rumbleHz = 80.0, automatic = true),
            ),
        )
        cache(project, database.withTransaction { write(project) })
        DriveBackup.enqueueAutomatic(context, project.id)
        return project
    }

    suspend fun deleteProject(id: String) {
        database.withTransaction {
            val row = dao.project(id) ?: return@withTransaction
            val project = read(row)
            check(project.takes.all { it.finished }) { "Finish the recording before deleting this project." }
            val files = project.takes.flatMap { take -> take.chunks.map { it.relativePath } }
                .filter { projectAudioPath.matches(it) }.map(::PendingAudioDeletion)
            dao.queueAudioDeletions(files)
            dao.recordDeletedProject(DeletedProject(id))
            dao.deleteProject(id)
        }
        withContext(Dispatchers.IO) { RenderDiskCache(context.cacheDir, id).removeProject() }
        cleanupDeletedAudio()
    }

    /** Pending paths survive a crash between removing a library entry and unlinking its PCM. */
    internal suspend fun cleanupDeletedAudio() = database.withTransaction {
        val pending = dao.pendingAudioPaths()
        if (pending.isEmpty()) return@withTransaction
        val unused = pending.toMutableSet()
        for (remaining in dao.projects()) {
            val saved = cachedSnapshot?.takeIf { it.id == remaining.id && it.updatedAt == remaining.updatedAt }?.project?.get()
            val takes = saved?.takes ?: readSnapshot(remaining.id).takes
            takes.forEach { take -> take.chunks.forEach { unused.remove(it.relativePath) } }
            if (unused.isEmpty()) break
        }
        val root = context.filesDir.canonicalFile
        val finished = pending.filter { path ->
            if (path !in unused || !projectAudioPath.matches(path)) return@filter true
            val file = File(root, path)
            when {
                file.canonicalFile != file || !file.exists() -> true
                file.isFile && file.delete() -> {
                    file.parentFile?.delete()
                    true
                }
                else -> false
            }
        }
        finished.chunked(500).forEach { dao.finishAudioDeletions(it) }
    }

    suspend fun restoreProject(snapshot: ProjectSnapshot, title: String = snapshot.title): ProjectSnapshot {
        val restored = prepareRestoredProject(snapshot, newId(), title)
        cache(restored, database.withTransaction { write(restored) })
        DriveBackup.enqueueAutomatic(context, restored.id)
        return restored
    }

    internal suspend fun canRecoverProject(id: String): Boolean = dao.canRecoverProject(id)

    internal suspend fun recoverProjectIfMissing(snapshot: ProjectSnapshot): String? {
        val restored = prepareRestoredProject(snapshot, snapshot.id, snapshot.title)
        val updatedAt = database.withTransaction {
            if (!dao.canRecoverProject(restored.id)) return@withTransaction null
            write(restored)
        } ?: return null
        cache(restored, updatedAt)
        return restored.id
    }

    private fun prepareRestoredProject(snapshot: ProjectSnapshot, id: String, title: String): ProjectSnapshot {
        var restored = snapshot.withoutLegacyCutVersions().also(::validateSnapshot)
            .recoverTakeGroups().restoreEffectInheritance().copy(id = id, title = label(title))
        for (take in restored.takes.filterNot { it.finished }) {
            restored = restored.finish(take.id, interrupted = true)
        }
        return restored
    }

    suspend fun setListeningPosition(id: String, frame: Long): ProjectSnapshot {
        val (project, updatedAt) = database.withTransaction {
            val row = requireNotNull(dao.project(id)) { "Project no longer exists" }
            val previous = read(row)
            val timeline = previous.timeline
            val position = frame.coerceIn(0L, timeline.durationFrames)
            if (position == timeline.listeningFrame) return@withTransaction previous to row.updatedAt
            val anchor = TimelineLayout(timeline.spans).anchorAt(position)
            val takeIndex = anchor?.let { source -> previous.takes.indexOfFirst { it.id == source.takeId } }
                ?.takeIf { it >= 0 }
            val playheads = mutableListOf(ProjectPlayhead(
                id, CURRENT_TIMELINE, position, takeIndex, anchor?.sourceFrame ?: 0L,
                anchor?.outputAdjustment ?: 0L, anchor?.referenceRate ?: 1.0,
            ))
            fun updatePosition(state: TimelineState, revision: Int): TimelineState {
                val previousFrame = anchor?.let(state.spans::frameOf)
                return if (previousFrame == null || (state.listeningFrame == previousFrame && state.listeningPosition == anchor)) {
                    state
                } else {
                    playheads += playheads[0].copy(revision = revision, frame = previousFrame)
                    state.copy(listeningFrame = previousFrame, listeningPosition = anchor)
                }
            }
            val undo = previous.undo.mapIndexed { i, state -> updatePosition(state, i) }
            val redo = previous.redo.mapIndexed { i, state -> updatePosition(state, -2 - i) }
            val time = nextUpdate(row.updatedAt)
            dao.putPlayheads(playheads)
            dao.touchProject(id, time)
            previous.copy(timeline = timeline.copy(listeningFrame = position, listeningPosition = anchor), undo = undo, redo = redo) to time
        }
        cache(project, updatedAt)
        return project
    }

    suspend fun addSection(id: String, title: String? = null, frame: Long? = null): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            val state = project.timeline
            val position = frame ?: state.durationFrames
            require(position in 0L..state.durationFrames) { "Section lies outside the timeline" }
            if (title == null && state.sections.any { it.frame == position }) return@mutate project
            val name = title?.let(::label) ?: generateSequence(state.sections.size + 1) { it + 1 }
                .map { "Section $it" }.first { candidate -> state.sections.none { it.title == candidate } }
            val section = Section(newId(), name, position)
            project.withEdit(state.withSection(section, TimelineLayout(state.spans).anchorAt(position)).resolveRack())
        }

    suspend fun renameSection(id: String, sectionId: String, title: String): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            val name = label(title)
            val updated = project.timeline.sections.map { if (it.id == sectionId) it.copy(title = name) else it }
            project.withEdit(project.timeline.copy(sections = updated))
        }

    suspend fun removeSection(id: String, sectionId: String): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            val state = project.timeline
            require(state.sections.firstOrNull()?.id != sectionId) { "The first section starts at zero" }
            project.withEdit(state.copy(
                sections = state.sections.numberedSections().filterNot { it.id == sectionId },
                sectionPositions = state.sectionPositions - sectionId,
                effects = state.effects?.filterNot { it.scope.sectionId == sectionId },
            ).resolveRack())
        }

    suspend fun setCleanup(id: String, cleanup: CleanupSettings, sectionId: String? = null): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.withEdit(project.timeline.withCleanup(cleanup, sectionId))
        }

    suspend fun setNormalization(id: String, targetLufs: Double?): ProjectSnapshot =
        mutate(id, backup = true) { it.withEdit(it.timeline.withNormalization(targetLufs)) }

    internal suspend fun removeSelection(id: String, scope: EffectScope): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            require(scope.passage.isNotEmpty())
            project.requireIdleRecording()
            val timeline = project.timeline.withMarkerIdentities()
            val remaining = timeline.copy(effectSelections = timeline.effectSelections - scope)
            val rack = timeline.effectRack()
            val edited = if (rack.any { it.scope == scope }) {
                remaining.copy(effects = rack.filterNot { it.scope == scope }).resolveRack()
            } else remaining
            project.withEdit(edited.withMarkerIdentities())
        }

    internal suspend fun changeEffect(id: String, effect: AudioEffect, remove: Boolean = false): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.withEdit(project.timeline.changeEffect(effect, remove))
        }

    suspend fun applyTempo(id: String, start: Long, end: Long, rate: Double): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.withEdit(TimelineEditor.tempo(project.timeline, start, end, rate))
        }

    suspend fun setTempoEnabled(id: String, start: Long, end: Long, enabled: Boolean): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.withEdit(TimelineEditor.setTempoEnabled(project.timeline, start, end, enabled))
        }

    suspend fun setCleanupEnabled(id: String, start: Long, end: Long, enabled: Boolean): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.withEdit(TimelineEditor.setCleanupEnabled(project.timeline, start, end, enabled))
        }

    suspend fun adjustGain(id: String, start: Long, end: Long, adjustmentDb: Double): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.withEdit(TimelineEditor.gain(project.timeline, start, end, adjustmentDb))
        }

    suspend fun removeRange(id: String, start: Long, end: Long): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.withEdit(TimelineEditor.remove(project.timeline, start, end))
        }

    suspend fun prepareRetake(id: String, takeId: String, start: Long, end: Long, regionId: String? = null): ProjectSnapshot =
        mutate(id) { it.prepareRecordingTake(takeId, start, end, regionId) }

    suspend fun keepRetake(id: String, start: Long, end: Long, takeId: String, gainDb: Double = 0.0,
                           fadeFrames: Long = DEFAULT_FADE_FRAMES, regionId: String? = null): ProjectSnapshot = mutate(id, backup = true) { project ->
        if (takeId in project.timeline.deletedRetakes) project else project.storeRetake(start, end, takeId, gainDb, fadeFrames, regionId)
    }

    suspend fun selectTake(id: String, regionId: String, versionId: String, confirmedOverlaps: List<TakeRegion> = emptyList()): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            require(project.crossingTakeRegions(regionId) == confirmedOverlaps) { "The overlapping passages changed. Review the switch again." }
            project.withEdit(project.previewTake(regionId, versionId).book.timeline)
        }

    suspend fun deleteRetake(id: String, takeId: String, regionId: String? = null): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.removeRetake(takeId, regionId)
        }

    suspend fun setTakeFade(id: String, regionId: String, versionId: String, fadeFrames: Long): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            val updated = project.changeTakeFade(regionId, versionId, fadeFrames)
            project.withEdit(updated.timeline).copy(takeGroups = updated.takeGroups)
        }

    suspend fun setPassageFade(id: String, start: Long, end: Long, fadeFrames: Long): ProjectSnapshot = mutate(id, backup = true) { project ->
        project.requireIdleRecording()
        project.withEdit(project.changePassageFade(start, end, fadeFrames).timeline)
    }

    suspend fun applyRetake(
        id: String,
        start: Long,
        end: Long,
        takeId: String,
        gainDb: Double = 0.0,
        fadeFrames: Long = DEFAULT_FADE_FRAMES,
    ): ProjectSnapshot = mutate(id, backup = true) { project ->
        project.requireIdleRecording()
        val stored = project.storeRetake(start, end, takeId, gainDb, fadeFrames)
        val group = stored.takeGroups.first { group -> group.versions.any { it.id == takeId } }
        stored.withEdit(stored.previewTake(group.id, takeId).book.timeline)
    }

    suspend fun setJoinFade(id: String, frame: Long, fadeFrames: Long): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            require(fadeFrames >= 0L) { "Invalid crossfade length" }
            val joins = project.timeline.joins.map { if (it.frame == frame) it.copy(fadeFrames = fadeFrames) else it }
            project.withEdit(project.timeline.copy(joins = joins))
        }

    suspend fun undo(id: String): ProjectSnapshot = mutate(id, backup = true) { project ->
        project.requireIdleRecording()
        val previous = project.undo.lastOrNull() ?: return@mutate project
        project.copy(timeline = previous, undo = project.undo.dropLast(1), redo = project.redo + project.timeline)
    }

    suspend fun redo(id: String): ProjectSnapshot = mutate(id, backup = true) { project ->
        project.requireIdleRecording()
        val next = project.redo.lastOrNull() ?: return@mutate project
        project.copy(timeline = next, redo = project.redo.dropLast(1), undo = project.undo + project.timeline)
    }

    suspend fun beginTake(projectId: String, takeId: String, kind: TakeKind, roomToneTakeId: String? = null): ProjectSnapshot =
        mutate(projectId) { project ->
            val existing = project.takes.firstOrNull { it.id == takeId }
            if (existing != null) {
                require(existing.kind == kind) { "Take ID already belongs to another recording mode" }
                return@mutate project
            }
            require(project.takes.all { it.finished }) { "Another take is active in this project" }
            require(takeId.isNotBlank()) { "A take ID is required" }
            if (roomToneTakeId != null) {
                val sample = project.requireTake(roomToneTakeId)
                require(kind != TakeKind.ROOM_TONE && sample.kind == TakeKind.ROOM_TONE &&
                    sample.finished && !sample.interrupted && sample.frameCount > 0) { "Background sample is unavailable" }
            }
            project.copy(takes = project.takes + SourceTake(takeId, kind, roomToneTakeId = roomToneTakeId))
        }

    suspend fun appendTakeChunk(projectId: String, takeId: String, chunk: PcmChunk): ProjectSnapshot =
        appendTakeChunks(projectId, takeId, listOf(chunk))

    suspend fun appendTakeChunks(projectId: String, takeId: String, chunks: List<PcmChunk>): ProjectSnapshot =
        mutate(projectId) { it.appendChunks(takeId, chunks).publishSections(takeId) }

    suspend fun addTakeSection(
        projectId: String,
        takeId: String,
        title: String,
        sourceFrame: Long,
        sectionId: String = newId(),
    ): ProjectSnapshot = addTakeSections(projectId, takeId, listOf(Section(sectionId, title, sourceFrame)))

    suspend fun addTakeSections(projectId: String, takeId: String, sections: List<Section>): ProjectSnapshot =
        mutate(projectId) { it.queueSections(takeId, sections).publishSections(takeId) }

    suspend fun finishTake(projectId: String, takeId: String, interrupted: Boolean = false): ProjectSnapshot =
        mutate(projectId, backup = true, backupOnReplay = true) { it.finish(takeId, interrupted) }

    suspend fun acknowledgeRecordingReview(projectId: String, takeId: String): ProjectSnapshot =
        mutate(projectId) { project ->
            if (project.pendingRecordingReview == takeId) project.copy(pendingRecordingReview = null) else project
        }

    suspend fun commitTake(
        projectId: String,
        takeId: String,
        chunks: List<PcmChunk>,
        sections: List<Section>,
        interrupted: Boolean = false,
        roomToneFor: String? = null,
        repairLegacyRoomToneLink: Boolean = false,
    ): ProjectSnapshot = mutate(projectId, backup = true, backupOnReplay = true) { project ->
        val completed = project.appendChunks(takeId, chunks).queueSections(takeId, sections).finish(takeId, interrupted)
        if (roomToneFor == null) return@mutate completed
        val take = completed.requireTake(takeId)
        require(take.kind == TakeKind.ROOM_TONE && take.frameCount > 0L) { "Select a recorded room-tone sample" }
        val recording = completed.takes.firstOrNull { it.id == roomToneFor && it.kind != TakeKind.ROOM_TONE }
            ?: return@mutate completed
        if (project.requireTake(takeId).finished && (!repairLegacyRoomToneLink || recording.roomToneTakeId != null)) {
            return@mutate completed
        }
        completed.replaceTake(recording.copy(roomToneTakeId = takeId))
    }

    suspend fun assignRoomTone(projectId: String, recordingTakeId: String, roomToneTakeId: String?): ProjectSnapshot =
        mutate(projectId, backup = true) { project ->
            val recording = project.requireTake(recordingTakeId)
            require(recording.kind != TakeKind.ROOM_TONE) { "Select a narration take" }
            if (roomToneTakeId != null) {
                val sample = project.requireTake(roomToneTakeId)
                require(sample.kind == TakeKind.ROOM_TONE && sample.finished && sample.frameCount > 0) {
                    "Select a recorded room-tone sample"
                }
            }
            project.replaceTake(recording.copy(roomToneTakeId = roomToneTakeId))
        }

    suspend fun discardTake(id: String, takeId: String): ProjectSnapshot {
        var cleanup = false
        val result = mutate(id, backup = true) { project ->
            val take = project.takes.firstOrNull { it.id == takeId } ?: return@mutate project
            require(project.takeGroups.none { group -> group.versions.any { version -> version.id == takeId || version.spans.any { it.takeId == takeId } } } &&
                project.revisions.none { state -> takeId in state.deletedRetakes || state.spans.any { it.takeId == takeId } } &&
                project.takes.none { it.roomToneTakeId == takeId }
            ) { "The take is still used by this project" }
            val paths = take.chunks.map { it.relativePath }.filter { projectAudioPath.matches(it) }
            if (paths.isNotEmpty()) {
                dao.queueAudioDeletions(paths.map(::PendingAudioDeletion))
                cleanup = true
            }
            val pending = project.pendingRetakes - takeId
            val groups = project.takeGroups.filter { it.versions.size > 1 || it.id in pending.values }
            project.withTakeGroups(groups, pending).copy(
                takes = project.takes.filterNot { it.id == takeId },
                pendingSections = project.pendingSections.filterNot { it.takeId == takeId },
            )
        }
        if (cleanup) cleanupDeletedAudio()
        return result
    }

    private suspend fun mutate(
        id: String,
        backup: Boolean = false,
        backupOnReplay: Boolean = false,
        operation: suspend (ProjectSnapshot) -> ProjectSnapshot,
    ): ProjectSnapshot {
        val (project, updatedAt, changed) = database.withTransaction {
            val row = requireNotNull(dao.project(id)) { "Project no longer exists" }
            val previous = read(row)
            val updated = operation(previous)
            val changed = previous != updated
            val time = if (changed) write(updated, row.updatedAt) else row.updatedAt
            Triple(updated, time, changed)
        }
        cache(project, updatedAt)
        if (backup && (changed || backupOnReplay)) DriveBackup.enqueueAutomatic(context, id)
        return project
    }

    private suspend fun read(row: ProjectRow): ProjectSnapshot {
        cachedSnapshot?.takeIf { it.id == row.id && it.updatedAt == row.updatedAt }?.project?.get()?.let { return it }
        val snapshot = readSnapshot(row.id).withoutLegacyCutVersions().recoverTakeGroups().restoreEffectInheritance()
        val playheads = dao.playheads(row.id)
        var result = snapshot
        if (playheads.isNotEmpty()) {
            val undo = snapshot.undo.toMutableList()
            val redo = snapshot.redo.toMutableList()
            var timeline = snapshot.timeline
            for (playhead in playheads) {
                val anchor = playhead.takeIndex?.let { takeIndex ->
                    SourcePosition(
                        snapshot.takes[takeIndex].id, playhead.sourceFrame,
                        playhead.outputAdjustment, playhead.referenceRate,
                    )
                }
                if (playhead.revision == CURRENT_TIMELINE) {
                    timeline = timeline.copy(listeningFrame = playhead.frame, listeningPosition = anchor)
                } else {
                    // Positive revisions index undo. Redo starts at -2, after the current timeline (-1).
                    val history = if (playhead.revision >= 0) undo else redo
                    val index = if (playhead.revision >= 0) playhead.revision else -2 - playhead.revision
                    history[index] = history[index].copy(listeningFrame = playhead.frame, listeningPosition = anchor)
                }
            }
            result = snapshot.copy(timeline = timeline, undo = undo, redo = redo)
        }
        cache(result, row.updatedAt)
        return result
    }

    private fun cache(project: ProjectSnapshot, updatedAt: Long) {
        cachedSnapshot = CachedSnapshot(project.id, updatedAt, WeakReference(project))
    }

    private data class CachedSnapshot(val id: String, val updatedAt: Long, val project: WeakReference<ProjectSnapshot>)

    private suspend fun readSnapshot(id: String): ProjectSnapshot {
        val scope = currentCoroutineContext()
        return dao.snapshotParts(id).use { cursor ->
            val parts = object : Enumeration<InputStream> {
                private var available = cursor.moveToFirst()
                override fun hasMoreElements() = available
                override fun nextElement(): InputStream {
                    scope.ensureActive()
                    val bytes = cursor.getBlob(0)
                    available = cursor.moveToNext()
                    return bytes.inputStream()
                }
            }
            json.decodeFromStream(ProjectSnapshot.serializer(), SequenceInputStream(parts))
        }
    }

    private suspend fun write(project: ProjectSnapshot, previousUpdate: Long = 0L): Long {
        val updatedAt = nextUpdate(previousUpdate)
        dao.putProject(project.toRow(updatedAt))
        dao.deleteSnapshotParts(project.id)
        // Structural edits serialize the latest listening positions into the snapshot atomically.
        dao.deletePlayheads(project.id)
        val scope = currentCoroutineContext()
        var part = 0
        val output = SnapshotOutput { bytes ->
            scope.ensureActive()
            dao.putSnapshotPart(ProjectSnapshotPart(project.id, part++, bytes))
        }
        json.encodeToStream(ProjectSnapshot.serializer(), project, output)
        output.finishPart()
        return updatedAt
    }

    private fun nextUpdate(previous: Long) = maxOf(System.currentTimeMillis(), previous + 1)

    private class SnapshotOutput(private val storePart: (ByteArray) -> Unit) : OutputStream() {
        private var buffer = ByteArray(4096)
        private var size = 0

        override fun write(value: Int) {
            ensureSpace()
            buffer[size++] = value.toByte()
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var position = offset
            val end = offset + length
            while (position < end) {
                ensureSpace()
                val count = minOf(end - position, buffer.size - size)
                bytes.copyInto(buffer, size, position, position + count)
                size += count
                position += count
            }
        }

        private fun ensureSpace() {
            if (size < buffer.size) return
            if (size == PART_SIZE) finishPart() else buffer = buffer.copyOf(buffer.size * 2)
        }

        fun finishPart() {
            if (size == 0) return
            val payload = if (size == PART_SIZE) buffer else buffer.copyOf(size)
            storePart(payload)
            size = 0
        }
    }

    companion object {
        private val projectAudioPath = Regex("""(?:recordings/[a-f0-9-]{36}/[0-9]{12}|takes/restored-[a-f0-9-]{36}/chunk-[0-9]+)\.pcm""")
        private const val PART_SIZE = 64 * 1024
        private const val CURRENT_TIMELINE = -1
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile
        private var instance: ProjectRepository? = null

        fun open(context: Context): ProjectRepository = instance ?: synchronized(this) {
            instance ?: run {
                val application = context.applicationContext
                val database = Room.databaseBuilder(application, ProjectDatabase::class.java, "narratr.db")
                    .addMigrations(PROJECT_SUMMARIES_MIGRATION, PROJECT_PLAYHEADS_MIGRATION, PROJECT_DELETION_MIGRATION,
                        DELETED_PROJECTS_MIGRATION)
                    .build()
                ProjectRepository(application, database).also { instance = it }
            }
        }
    }
}

private fun ProjectSnapshot.toRow(updatedAt: Long): ProjectRow {
    // Keep even a pasted book-length title small enough for a library row.
    val displayTitle = if (title.length <= 1024) title else {
        val end = if (title[1022].isHighSurrogate()) 1022 else 1023
        title.substring(0, end) + "…"
    }
    return ProjectRow(id, updatedAt, displayTitle, durationFrames, timeline.sections.size)
}

private fun ProjectRow.summary(): ProjectSummary? {
    return ProjectSummary(id, title ?: return null, durationFrames ?: return null, sectionCount ?: return null)
}

private fun newId() = UUID.randomUUID().toString()

private fun label(value: String): String = value.trim().also { require(it.isNotEmpty()) { "Enter a name" } }

private fun TimelineState.withSection(section: Section, anchor: SourcePosition?): TimelineState = copy(
    sections = (sections.numberedSections() + section).numberedSections().sortedBy { it.frame },
    sectionPositions = if (anchor == null) sectionPositions else sectionPositions + (section.id to anchor),
)

internal fun ProjectSnapshot.withEdit(edited: TimelineState): ProjectSnapshot =
    if (timeline == edited) this else copy(timeline = edited.withMarkerIdentities(), undo = undo + timeline, redo = emptyList())

private fun ProjectSnapshot.storeRetake(start: Long, end: Long, takeId: String, gainDb: Double, fadeFrames: Long,
                                        regionId: String? = null): ProjectSnapshot {
    val existing = takeGroups.firstOrNull { group -> group.versions.any { it.id == takeId } }
    val prepared = if (existing != null || takeId in pendingRetakes) this else prepareRecordingTake(takeId, start, end, regionId)
    val groupId = existing?.id ?: prepared.pendingRetakes.getValue(takeId)
    val updated = prepared.keepVersion(takeId, groupId, gainDb, fadeFrames, levelMatched = true)
    return if (existing != null && updated != this && takeRegions().any { it.id == groupId && it.activeId == takeId })
        updated.withEdit(updated.assembleTake(groupId, takeId, refresh = true).book.timeline) else updated
}

private fun ProjectSnapshot.requireTake(takeId: String): SourceTake =
    requireNotNull(takes.firstOrNull { it.id == takeId }) { "Take does not exist" }

private fun ProjectSnapshot.replaceTake(take: SourceTake): ProjectSnapshot =
    copy(takes = takes.map { if (it.id == take.id) take else it })

private fun ProjectSnapshot.requireIdleRecording() {
    check(takes.none { !it.finished && it.kind == TakeKind.RECORDING }) { "Finish the recording before editing timing" }
}

private fun ProjectSnapshot.appendChunks(takeId: String, chunks: List<PcmChunk>): ProjectSnapshot {
    val take = requireTake(takeId)
    val existing = take.chunks.associateByTo(mutableMapOf()) { it.relativePath }
    val fresh = chunks.filter { chunk ->
        val previous = existing.putIfAbsent(chunk.relativePath, chunk)
        require(previous == null || previous == chunk) { "An existing PCM chunk changed" }
        previous == null
    }
    if (fresh.isEmpty()) return this
    check(!take.finished) { "This take has already finished" }
    val otherFiles = takes.asSequence().filter { it.id != takeId }
        .flatMap { it.chunks.asSequence() }.map { it.relativePath }.toHashSet()
    require(fresh.none { it.relativePath in otherFiles }) { "PCM chunk already belongs to another take" }
    val longerTake = take.copy(chunks = take.chunks + fresh)
    val updated = replaceTake(longerTake)
    if (take.kind != TakeKind.RECORDING) return updated
    val newSpan = TimelineSpan(takeId, take.frameCount, longerTake.frameCount)
    fun append(state: TimelineState) = state.copy(spans = (state.spans + newSpan).coalesced()).resolveRack()
    return updated.copy(timeline = append(timeline), undo = undo.map(::append), redo = emptyList())
}

private fun ProjectSnapshot.queueSections(takeId: String, sections: List<Section>): ProjectSnapshot {
    if (sections.isEmpty()) return this
    val take = requireTake(takeId)
    require(take.kind == TakeKind.RECORDING) { "Sections belong to book recording sessions" }
    val knownIds = recordedSectionIds.toMutableSet().apply {
        addAll(timeline.sections.map { it.id })
        addAll(pendingSections.map { it.section.id })
    }
    val pending = sections.mapNotNull { section ->
        require(section.id.isNotBlank() && section.frame >= 0L) { "Invalid recording section" }
        if (!knownIds.add(section.id)) null else PendingTakeSection(takeId, section.copy(title = label(section.title)))
    }
    return copy(pendingSections = pendingSections + pending)
}

private fun ProjectSnapshot.publishSections(takeId: String): ProjectSnapshot {
    if (pendingSections.none { it.takeId == takeId }) return this
    val take = requireTake(takeId)
    val count = take.frameCount
    val (ready, pending) = pendingSections.partition {
        it.takeId == takeId && (take.finished || it.section.frame <= count)
    }
    if (ready.isEmpty()) return this

    fun publish(state: TimelineState): TimelineState {
        val layout = TimelineLayout(state.spans)
        val sections = state.sections.numberedSections().toMutableList()
        val positions = state.sectionPositions.toMutableMap()
        var highestNumber = sections.maxOfOrNull { it.markerNumber } ?: 0
        for ((_, section) in ready) {
            val anchor = SourcePosition(takeId, section.frame.coerceAtMost(count))
            val number = section.markerNumber.takeIf { it > 0 } ?: (highestNumber + 1)
            highestNumber = maxOf(highestNumber, number)
            sections += section.copy(frame = layout.frameOf(anchor) ?: layout.duration, markerNumber = number)
            if (count > 0L) positions[section.id] = anchor
        }
        sections.sortBy { it.frame }
        return state.copy(sections = sections, sectionPositions = positions).resolveRack()
    }

    return copy(
        timeline = publish(timeline),
        undo = undo.map(::publish),
        redo = emptyList(),
        pendingSections = pending,
        recordedSectionIds = recordedSectionIds + ready.map { it.section.id },
    )
}

private fun ProjectSnapshot.finish(takeId: String, interrupted: Boolean): ProjectSnapshot {
    val take = requireTake(takeId)
    if (take.finished) return publishSections(takeId)
    val completed = replaceTake(take.copy(finished = true, interrupted = interrupted)).publishSections(takeId)
    val groupId = completed.pendingRetakes[takeId]
    if (groupId != null && take.kind == TakeKind.RETAKE)
        return completed.keepVersion(takeId, groupId, 0.0, DEFAULT_FADE_FRAMES, levelMatched = false)
    if (interrupted || take.kind != TakeKind.RECORDING || take.frameCount == 0L) return completed
    val anchor = SourcePosition(takeId, 0L)
    val start = completed.timeline.spans.frameOf(anchor) ?: return completed
    return completed.copy(
        timeline = completed.timeline.copy(listeningFrame = start, listeningPosition = anchor),
        pendingRecordingReview = takeId,
    )
}

internal fun validateSnapshot(snapshot: ProjectSnapshot) {
    val takeById = snapshot.takes.associateBy { it.id }
    require(takeById.size == snapshot.takes.size && takeById.keys.none { it.isBlank() }) { "Invalid take IDs" }
    val chunkPaths = mutableSetOf<String>()
    for (take in snapshot.takes) {
        require(take.chunks.all { chunkPaths.add(it.relativePath) }) { "Duplicate PCM paths" }
        val roomToneId = take.roomToneTakeId ?: continue
        val roomTone = takeById[roomToneId]
        require(take.kind != TakeKind.ROOM_TONE && roomTone?.kind == TakeKind.ROOM_TONE) { "Invalid room-tone reference" }
    }
    val pendingIds = mutableSetOf<String>()
    val groups = snapshot.takeGroups.associateBy { it.id }
    require(groups.size == snapshot.takeGroups.size && snapshot.pendingRetakes.values.all { it in groups }) { "Invalid retake groups" }
    val verifiedParents = mutableSetOf<String>()
    for (group in snapshot.takeGroups) {
        if (group.parent != null && group.id !in verifiedParents) {
            val chain = mutableSetOf<String>()
            var id: String? = group.id
            while (id != null && id !in verifiedParents) {
                require(chain.add(id)) { "Cyclic parent take" }
                id = groups[id]?.parent?.regionId
            }
            verifiedParents += chain
        }
        group.parent?.let { parent ->
            require(parent.regionId != group.id && groups[parent.regionId]?.versions?.any { it.id == parent.versionId } == true) {
                "Invalid parent take"
            }
        }
        require(group.colorIndex == null || group.colorIndex >= 0) { "Invalid take region color" }
        require(group.versions.firstOrNull()?.id == ORIGINAL_TAKE_VERSION &&
            group.versions.map { it.id }.distinct().size == group.versions.size) { "Invalid take versions" }
        for (version in group.versions) {
            require((version.spans.isNotEmpty() ||
                takeById[version.id]?.let { it.kind == TakeKind.RETAKE && it.finished && it.frameCount == 0L } == true) && version.spans.all { span ->
                val source = takeById[span.takeId]
                source != null && source.kind != TakeKind.ROOM_TONE && span.sourceEnd <= source.frameCount
            }) { "A take version has no source audio" }
            val length = version.spans.fold(0L) { total, span -> Math.addExact(total, span.frameCount) }
            require(version.joins.all { it.frame in 0..length }) { "Invalid take version crossfade" }
        }
    }
    require(snapshot.pendingSections.all {
        takeById[it.takeId]?.kind == TakeKind.RECORDING && it.section.frame >= 0L &&
            it.section.id.isNotBlank() && pendingIds.add(it.section.id)
    }) { "Invalid pending recording section" }
    for (state in snapshot.revisions) {
        require(state.deletedRetakes.all { takeById[it]?.let { take -> take.kind == TakeKind.RETAKE && take.finished } == true }) {
            "Invalid deleted take"
        }
        require(state.deletedTakeVersions.all { (id, versions) -> groups[id]?.versions?.map { it.id }?.containsAll(versions) == true }) {
            "Invalid deleted take version"
        }
        for (span in state.spans) {
            if (state.effects != null && span.normalizationIndex != null) {
                require(state.effects.getOrNull(span.normalizationIndex)?.kind == EffectKind.NORMALIZE) {
                    "A timeline clip has an invalid normalization effect"
                }
            }
            val take = takeById[span.takeId]
            require(take != null && span.sourceEnd <= take.frameCount && take.kind != TakeKind.ROOM_TONE) {
                "A timeline clip has no source audio"
            }
        }
        val duration = state.durationFrames
        require(state.takePlacements.all { (key, placement) ->
            placement.start >= 0 && placement.start <= placement.end && placement.end <= duration &&
                groups[key]?.versions?.any { it.id == placement.versionId } == true
        }) { "Invalid take placement" }
        require(state.sections.firstOrNull()?.frame == 0L) { "Timeline has no opening section" }
        require(validMarkers(state.sections, duration, Section::id, Section::frame) &&
            state.sections.none { it.id in pendingIds }
        ) { "Invalid timeline markers" }
        require(state.joins.all { it.frame in 1 until duration } && state.listeningFrame in 0L..duration) {
            "Timeline contains positions outside its duration"
        }
    }
}

private inline fun <T> validMarkers(markers: List<T>, duration: Long, id: (T) -> String, frame: (T) -> Long): Boolean {
    val ids = mutableSetOf<String>()
    var previous = 0L
    for (marker in markers) {
        val position = frame(marker)
        val key = id(marker)
        if (position !in previous..duration || key.isBlank() || !ids.add(key)) return false
        previous = position
    }
    return true
}

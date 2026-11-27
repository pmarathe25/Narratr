package dev.narratr.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import dev.narratr.backup.DriveBackup
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.UUID

internal enum class MarkerKind { Section, Flag }

class ProjectRepository private constructor(
    private val context: Context,
    private val database: ProjectDatabase,
) {
    private val dao = database.projects()

    fun observeProjects(): Flow<List<ProjectSnapshot>> =
        dao.observeProjects().map { listProjects() }.distinctUntilChanged()

    fun observeProject(id: String): Flow<ProjectSnapshot?> =
        dao.observeProject(id).map { getProject(id) }.distinctUntilChanged()

    suspend fun listProjects(): List<ProjectSnapshot> = database.withTransaction {
        dao.projects().map { read(it.id) }
    }

    suspend fun getProject(id: String): ProjectSnapshot? = database.withTransaction {
        dao.project(id)?.let { read(id) }
    }

    suspend fun createProject(title: String): ProjectSnapshot {
        val project = ProjectSnapshot(
            id = newId(),
            title = label(title),
            timeline = TimelineState(sections = listOf(Section(newId(), "Introduction", 0L))),
        )
        database.withTransaction { write(project) }
        return project
    }

    suspend fun restoreProject(snapshot: ProjectSnapshot, title: String = snapshot.title): ProjectSnapshot {
        validateSnapshot(snapshot)
        var restored = snapshot.copy(id = newId(), title = label(title))
        for (take in restored.takes.filterNot { it.finished }) {
            restored = restored.finish(take.id, interrupted = true)
        }
        database.withTransaction { write(restored) }
        return restored
    }

    suspend fun setListeningPosition(id: String, frame: Long): ProjectSnapshot = mutate(id) { project ->
        val state = project.timeline
        val position = frame.coerceIn(0L, state.durationFrames)
        if (position == state.listeningFrame) return@mutate project
        val anchor = TimelineLayout(state.spans).anchorAt(position)
        project.copy(
            timeline = state.copy(listeningFrame = position, listeningPosition = anchor),
            undo = project.undo.map { previous ->
                val previousFrame = TimelineLayout(previous.spans).frameOf(anchor)
                if (previousFrame == null) previous else previous.copy(
                    listeningFrame = previousFrame,
                    listeningPosition = anchor,
                )
            },
        )
    }

    suspend fun addSection(id: String, title: String, frame: Long? = null): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            val state = project.timeline
            val position = frame ?: state.durationFrames
            require(position in 0L..state.durationFrames) { "Section lies outside the timeline" }
            require(state.sections.none { it.frame == position }) { "A section already starts at this time" }
            val section = Section(newId(), label(title), position)
            project.withEdit(state.withSection(section, TimelineLayout(state.spans).anchorAt(position)))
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
            project.withEdit(state.withoutMarker(MarkerKind.Section, sectionId))
        }

    suspend fun addFlag(id: String, label: String, frame: Long): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            val state = project.timeline
            require(frame in 0L..state.durationFrames) { "Review flag lies outside the timeline" }
            val flag = ReviewFlag(newId(), label.trim(), frame)
            val anchor = TimelineLayout(state.spans).anchorAt(frame)
            project.withEdit(state.copy(
                flags = (state.flags + flag).sortedBy { it.frame },
                flagPositions = if (anchor == null) state.flagPositions else state.flagPositions + (flag.id to anchor),
            ))
        }

    suspend fun removeFlag(id: String, flagId: String): ProjectSnapshot = mutate(id, backup = true) { project ->
        val state = project.timeline
        project.withEdit(state.withoutMarker(MarkerKind.Flag, flagId))
    }

    /** Reverse this marker removal without reverting edits made while the snackbar was visible. */
    internal suspend fun restoreRemovedMarker(id: String, kind: MarkerKind, markerId: String, undoIndex: Int): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            val state = project.timeline
            fun TimelineState.containsMarker() = when (kind) {
                MarkerKind.Section -> sections.any { it.id == markerId }
                MarkerKind.Flag -> flags.any { it.id == markerId }
            }
            if (state.containsMarker()) return@mutate project
            val previous = project.undo.getOrNull(undoIndex) ?: return@mutate project
            if (!previous.containsMarker() || project.undo.asSequence().drop(undoIndex + 1).any { it.containsMarker() }) {
                return@mutate project
            }
            // Seeking and subsequent cleanup edits can update cursor and restore metadata in history.
            val after = project.undo.getOrNull(undoIndex + 1) ?: state
            val before = previous.copy(listeningFrame = after.listeningFrame, listeningPosition = after.listeningPosition,
                previousRoomSamples = after.previousRoomSamples)
            if (before.withoutMarker(kind, markerId) != after) return@mutate project
            if (undoIndex == project.undo.lastIndex) {
                return@mutate project.copy(timeline = before, undo = project.undo.dropLast(1))
            }

            fun restoreFrame(frame: Long, anchor: SourcePosition?): Long {
                if (previous.spans == state.spans) return frame
                val original = anchor ?: TimelineLayout(previous.spans).anchorAt(frame)
                return TimelineLayout(state.spans).frameOf(original)
                    ?: error("The audio for this marker is no longer on the timeline")
            }
            val restored = when (kind) {
                MarkerKind.Section -> {
                    val section = previous.sections.first { it.id == markerId }
                    val frame = restoreFrame(section.frame, previous.sectionPositions[markerId])
                    val originalNeighbors = previous.sections.filter { it.frame == section.frame }.map { it.id }
                    check(state.sections.none { it.frame == frame && it.id !in originalNeighbors }) {
                        "Another section now starts at this time"
                    }
                    state.withSection(section.copy(frame = frame), TimelineLayout(state.spans).anchorAt(frame))
                }
                MarkerKind.Flag -> {
                    val flag = previous.flags.first { it.id == markerId }
                    val frame = restoreFrame(flag.frame, previous.flagPositions[markerId])
                    val anchor = TimelineLayout(state.spans).anchorAt(frame)
                    state.copy(
                        flags = (state.flags + flag.copy(frame = frame)).sortedBy { it.frame },
                        flagPositions = if (anchor == null) state.flagPositions else state.flagPositions + (markerId to anchor),
                    )
                }
            }
            project.withEdit(restored)
        }

    suspend fun setCleanup(id: String, cleanup: CleanupSettings): ProjectSnapshot =
        mutate(id, backup = true) { it.withEdit(it.timeline.copy(cleanup = cleanup)) }

    suspend fun applyCleanup(
        id: String,
        settings: CleanupSettings,
        targetId: String?,
        sampleId: String?,
    ): ProjectSnapshot = mutate(id, backup = true) { project ->
        val edited = if (targetId == null) project else project.withRoomSample(targetId, sampleId)
        val updatedTimeline = project.timeline.copy(cleanup = settings)
        if (edited == project) return@mutate project.withEdit(updatedTimeline)
        val previous = project.timeline.copy(previousRoomSamples = mapOf(
            requireNotNull(targetId) to project.requireTake(targetId).roomToneTakeId,
        ))
        edited.copy(timeline = updatedTimeline, undo = project.undo + previous)
    }

    suspend fun applyTempo(id: String, start: Long, end: Long, rate: Double): ProjectSnapshot =
        mutate(id, backup = true) { project ->
            project.requireIdleRecording()
            project.withEdit(TimelineEditor.tempo(project.timeline, start, end, rate))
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
        val take = project.requireTake(takeId)
        require(take.kind == TakeKind.RETAKE && take.finished && take.frameCount > 0L) {
            "Finish recording the replacement before applying it"
        }
        require((project.undo + project.timeline).none { state -> state.spans.any { it.takeId == takeId } }) {
            "This replacement has already been used"
        }
        require(take.retakePassage == null ||
            take.retakePassage == TimelineEditor.retakePassage(project.timeline, start, end)
        ) { "This take belongs to a different passage" }
        val replacement = TimelineSpan(takeId, 0L, take.frameCount, gainDb = gainDb)
        project.withEdit(TimelineEditor.retake(project.timeline, start, end, replacement, fadeFrames))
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
        val restored = previous.previousRoomSamples.entries.fold(project) { snapshot, (take, sample) ->
            snapshot.withRoomSample(take, sample)
        }
        restored.copy(timeline = previous.copy(previousRoomSamples = emptyMap()), undo = project.undo.dropLast(1))
    }

    suspend fun beginTake(
        projectId: String,
        takeId: String,
        kind: TakeKind,
        retakePassage: RetakePassage? = null,
        pendingRoomSampleFor: String? = null,
    ): ProjectSnapshot = mutate(projectId) { project ->
        val existing = project.takes.firstOrNull { it.id == takeId }
        if (existing != null) {
            require(existing.kind == kind && existing.retakePassage == retakePassage) {
                "Take ID already belongs to another recording"
            }
            return@mutate project
        }
        require(project.takes.all { it.finished }) { "Another take is active in this project" }
        require(takeId.isNotBlank()) { "A take ID is required" }
        require(retakePassage == null || kind == TakeKind.RETAKE) { "Only a replacement has a selected passage" }
        if (pendingRoomSampleFor != null) {
            require(kind == TakeKind.ROOM_TONE && project.requireTake(pendingRoomSampleFor).kind != TakeKind.ROOM_TONE)
        }
        project.copy(takes = project.takes + SourceTake(takeId, kind,
            retakePassage = retakePassage, pendingRoomSampleFor = pendingRoomSampleFor))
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

    suspend fun commitTake(
        projectId: String,
        takeId: String,
        chunks: List<PcmChunk>,
        sections: List<Section>,
        interrupted: Boolean = false,
    ): ProjectSnapshot = mutate(projectId, backup = true, backupOnReplay = true) {
        it.appendChunks(takeId, chunks).queueSections(takeId, sections).finish(takeId, interrupted)
    }

    suspend fun assignRoomTone(projectId: String, recordingTakeId: String, roomToneTakeId: String?): ProjectSnapshot =
        mutate(projectId, backup = true) { it.withRoomSample(recordingTakeId, roomToneTakeId) }

    suspend fun discardTake(id: String, takeId: String): ProjectSnapshot = mutate(id) { project ->
        if (project.takes.none { it.id == takeId }) return@mutate project
        require((project.undo + project.timeline).none { state -> state.spans.any { it.takeId == takeId } } &&
            project.takes.none { it.roomToneTakeId == takeId || it.pendingRoomSampleFor == takeId } &&
            project.undo.none { takeId in it.previousRoomSamples || takeId in it.previousRoomSamples.values }
        ) { "The take is still used by this project" }
        project.copy(
            takes = project.takes.filterNot { it.id == takeId },
            pendingSections = project.pendingSections.filterNot { it.takeId == takeId },
        )
    }

    private suspend fun mutate(
        id: String,
        backup: Boolean = false,
        backupOnReplay: Boolean = false,
        operation: (ProjectSnapshot) -> ProjectSnapshot,
    ): ProjectSnapshot {
        val (project, changed) = database.withTransaction {
            val row = requireNotNull(dao.project(id)) { "Project no longer exists" }
            val previous = read(id)
            val updated = operation(previous)
            val changed = previous != updated
            if (changed) write(updated, row.updatedAt)
            updated to changed
        }
        if (backup && (changed || backupOnReplay)) DriveBackup.enqueueAutomatic(context, id)
        return project
    }

    private suspend fun read(id: String): ProjectSnapshot {
        val bytes = ByteArrayOutputStream()
        for (part in dao.snapshotParts(id)) bytes.write(part.bytes)
        return json.decodeFromString(ProjectSnapshot.serializer(), bytes.toString(Charsets.UTF_8.name()))
    }

    private suspend fun write(project: ProjectSnapshot, previousUpdate: Long = 0L) {
        val bytes = json.encodeToString(ProjectSnapshot.serializer(), project).toByteArray(Charsets.UTF_8)
        val parts = buildList {
            var offset = 0
            while (offset < bytes.size) {
                val end = offset + minOf(bytes.size - offset, PART_SIZE)
                add(ProjectSnapshotPart(project.id, size, bytes.copyOfRange(offset, end)))
                offset = end
            }
        }
        dao.putProject(ProjectRow(project.id, maxOf(System.currentTimeMillis(), previousUpdate + 1)))
        dao.deleteSnapshotParts(project.id)
        dao.putSnapshotParts(parts)
    }

    companion object {
        private const val PART_SIZE = 64 * 1024
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile
        private var instance: ProjectRepository? = null

        fun open(context: Context): ProjectRepository = instance ?: synchronized(this) {
            instance ?: run {
                val application = context.applicationContext
                val database = Room.databaseBuilder(application, ProjectDatabase::class.java, "narratr.db").build()
                ProjectRepository(application, database).also { instance = it }
            }
        }
    }
}

private fun newId() = UUID.randomUUID().toString()

private fun label(value: String): String = value.trim().also { require(it.isNotEmpty()) { "Enter a name" } }

private fun TimelineState.withoutMarker(kind: MarkerKind, id: String) = when (kind) {
    MarkerKind.Section -> copy(sections = sections.filterNot { it.id == id }, sectionPositions = sectionPositions - id)
    MarkerKind.Flag -> copy(flags = flags.filterNot { it.id == id }, flagPositions = flagPositions - id)
}

private fun TimelineState.withSection(section: Section, anchor: SourcePosition?): TimelineState = copy(
    sections = (sections + section).sortedBy { it.frame },
    sectionPositions = if (anchor == null) sectionPositions else sectionPositions + (section.id to anchor),
)

private fun ProjectSnapshot.withEdit(edited: TimelineState): ProjectSnapshot =
    if (timeline == edited) this else copy(timeline = edited, undo = undo + timeline)

private fun ProjectSnapshot.requireTake(takeId: String): SourceTake =
    requireNotNull(takes.firstOrNull { it.id == takeId }) { "Take does not exist" }

internal fun ProjectSnapshot.withRoomSample(recordingTakeId: String, roomToneTakeId: String?): ProjectSnapshot {
    val recording = requireTake(recordingTakeId)
    require(recording.kind != TakeKind.ROOM_TONE) { "Select a narration take" }
    if (roomToneTakeId != null) {
        val sample = requireTake(roomToneTakeId)
        require(sample.pendingRoomSampleFor == null || sample.pendingRoomSampleFor == recordingTakeId) {
            "This room sample belongs to a different recording"
        }
        require(sample.kind == TakeKind.ROOM_TONE && sample.finished && sample.frameCount > 0) {
            "Select a recorded room-tone sample"
        }
    }
    val linked = replaceTake(recording.copy(roomToneTakeId = roomToneTakeId))
    val sample = roomToneTakeId?.let(::requireTake)
    return if (sample?.pendingRoomSampleFor == null) linked else linked.replaceTake(sample.copy(pendingRoomSampleFor = null))
}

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
    fun append(state: TimelineState) = state.copy(spans = (state.spans + newSpan).coalesced())
    return updated.copy(timeline = append(timeline), undo = undo.map(::append))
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
        return ready.fold(state) { current, pendingSection ->
            val anchor = SourcePosition(takeId, pendingSection.section.frame.coerceAtMost(count))
            val frame = layout.frameOf(anchor) ?: layout.duration
            current.withSection(pendingSection.section.copy(frame = frame), if (count == 0L) null else anchor)
        }
    }

    return copy(
        timeline = publish(timeline),
        undo = undo.map(::publish),
        pendingSections = pending,
        recordedSectionIds = recordedSectionIds + ready.map { it.section.id },
    )
}

private fun ProjectSnapshot.finish(takeId: String, interrupted: Boolean): ProjectSnapshot {
    val take = requireTake(takeId)
    return (if (take.finished) this else replaceTake(take.copy(finished = true, interrupted = interrupted)))
        .publishSections(takeId)
}

private fun validateSnapshot(snapshot: ProjectSnapshot) {
    val takeById = snapshot.takes.associateBy { it.id }
    require(takeById.size == snapshot.takes.size && takeById.keys.none { it.isBlank() }) { "Invalid take IDs" }
    val chunkPaths = snapshot.takes.flatMap { it.chunks }.map { it.relativePath }
    require(chunkPaths.toSet().size == chunkPaths.size) { "Duplicate PCM paths" }
    val takeLengths = takeById.mapValues { it.value.frameCount }
    for (take in snapshot.takes) {
        take.pendingRoomSampleFor?.let { target ->
            require(take.kind == TakeKind.ROOM_TONE && takeById[target]?.let { it.kind != TakeKind.ROOM_TONE } == true) {
                "Invalid pending room sample"
            }
        }
        val roomToneId = take.roomToneTakeId ?: continue
        val roomTone = takeById[roomToneId]
        require(take.kind != TakeKind.ROOM_TONE && roomTone?.kind == TakeKind.ROOM_TONE) { "Invalid room-tone reference" }
    }
    for (state in snapshot.undo + snapshot.timeline) {
        require(state.previousRoomSamples.all { (target, sample) ->
            takeById[target]?.let { it.kind != TakeKind.ROOM_TONE } == true &&
                (sample == null || takeById[sample]?.kind == TakeKind.ROOM_TONE)
        }) { "Invalid room sample in edit history" }
        for (span in state.spans) {
            require(span.sourceEnd <= (takeLengths[span.takeId] ?: -1L) &&
                takeById[span.takeId]?.kind != TakeKind.ROOM_TONE) { "A timeline clip has no source audio" }
        }
        val duration = state.durationFrames
        require(state.sections.firstOrNull()?.frame == 0L) { "Timeline has no opening section" }
        require(state.sections.all { it.frame in 0L..duration } && state.flags.all { it.frame in 0L..duration } &&
            state.joins.all { it.frame in 1 until duration } && state.listeningFrame in 0L..duration) {
            "Timeline contains positions outside its duration"
        }
    }
    require(snapshot.pendingSections.all { takeById[it.takeId]?.kind == TakeKind.RECORDING && it.section.frame >= 0L }) {
        "A pending section has no recording session"
    }
}

package dev.narratr.data

import kotlin.math.roundToLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

const val SAMPLE_RATE = 48_000
const val DEFAULT_FADE_FRAMES = 480L
private const val RATE_SCALE = 1_000_000L

@Serializable
data class PcmChunk(val relativePath: String, val frameCount: Long) {
    init {
        require(relativePath.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
            '\\' !in relativePath && '\u0000' !in relativePath) { "Invalid PCM path" }
        require(frameCount > 0) { "A PCM chunk must contain audio" }
    }
}

@Serializable
enum class TakeKind { RECORDING, RETAKE, ROOM_TONE }

@Serializable
data class SourceTake(
    val id: String,
    val kind: TakeKind,
    val chunks: List<PcmChunk> = emptyList(),
    val finished: Boolean = false,
    val interrupted: Boolean = false,
    val roomToneTakeId: String? = null,
) {
    @Transient
    val frameCount: Long = chunks.fold(0L) { frames, chunk -> Math.addExact(frames, chunk.frameCount) }
}

@Serializable
data class TimelineSpan(
    val takeId: String,
    val sourceStart: Long,
    val sourceEnd: Long,
    val rate: Double = 1.0,
    val gainDb: Double = 0.0,
    val tempoEnabled: Boolean = true,
    val cleanupEnabled: Boolean? = null,
    val processing: CleanupSettings? = null,
    val normalizationIndex: Int? = null,
    val matchGainDb: Double = 0.0,
    val outputGainDb: Double = 0.0,
    val voice: VoiceSettings? = null,
) {
    init {
        require(sourceStart >= 0L && sourceEnd > sourceStart) { "Invalid source range" }
        require(rate in 0.5..2.0) { "Tempo must be between 0.5× and 2.0×" }
        require(gainDb.isFinite() && outputGainDb.isFinite() && matchGainDb.isFinite()) { "Gain must be finite" }
    }

    @Transient
    private val divisor = (playbackRate * RATE_SCALE).roundToLong()

    internal val playbackRate: Double get() = if (tempoEnabled) rate else 1.0

    // Share one rounding phase across a take so splitting a span never changes its duration.
    @Transient
    private val phase = ((sourceStart % divisor) * RATE_SCALE + divisor / 2) % divisor

    @Transient
    val frameCount: Long = outputOffset(sourceEnd)

    internal fun outputOffset(source: Long): Long {
        val delta = source - sourceStart
        if (divisor == RATE_SCALE) return delta
        return Math.addExact(
            Math.multiplyExact(delta / divisor, RATE_SCALE),
            ((delta % divisor) * RATE_SCALE + phase) / divisor,
        )
    }

    internal fun sourceAt(outputFrame: Long): Long {
        val frame = outputFrame.coerceIn(0L, frameCount)
        if (divisor == RATE_SCALE) return sourceStart + frame
        if (frame == 0L) return sourceStart
        if (frame == frameCount) return sourceEnd
        // Invert the rounded offset, splitting the product to keep long recordings within Long range.
        val previous = frame - 1
        val remainder = (previous % RATE_SCALE + 1) * divisor - phase
        val source = sourceStart + previous / RATE_SCALE * divisor + (remainder + RATE_SCALE - 1) / RATE_SCALE
        return if (frame - outputOffset(source - 1) < outputOffset(source) - frame) source - 1 else source
    }
}

@Serializable
data class TimelineJoin(val frame: Long, val fadeFrames: Long) {
    init {
        require(frame >= 0L && fadeFrames >= 0L) { "Invalid join" }
    }
}

@Serializable
data class Section(val id: String, val title: String, val frame: Long, val cleanup: CleanupSettings? = null,
                   val markerNumber: Int = 0)

@Serializable
data class CleanupSettings(
    val rumbleHz: Double = 0.0,
    val noiseReduction: Double = 0.0,
    val automatic: Boolean = false,
    val speechIsolation: Boolean = false,
) {
    internal val configured: Boolean get() = rumbleHz > 0 || noiseEffectValue != 0.0
    internal val noiseEffectValue: Double get() = when {
        speechIsolation -> NOISE_SPEECH_ISOLATION
        automatic -> NOISE_AUTO
        else -> noiseReduction
    }

    init {
        require(rumbleHz >= 0.0 && rumbleHz < SAMPLE_RATE / 2.0) { "Invalid rumble frequency" }
        require(noiseReduction in 0.0..1.0) { "Noise reduction must be between zero and one" }
    }
}

@Serializable
data class SourcePosition(
    val takeId: String,
    val sourceFrame: Long,
    val outputAdjustment: Long = 0L,
    val referenceRate: Double = 1.0,
)

@Serializable
data class TimelineState(
    val spans: List<TimelineSpan> = emptyList(),
    val joins: List<TimelineJoin> = emptyList(),
    val sections: List<Section> = emptyList(),
    val listeningFrame: Long = 0L,
    val cleanup: CleanupSettings = CleanupSettings(),
    val sectionPositions: Map<String, SourcePosition> = emptyMap(),
    val listeningPosition: SourcePosition? = null,
    val normalizationLufs: Double? = -19.0,
    val effects: List<AudioEffect>? = null,
    // A selection joins the project when a passage effect is edited.
    val effectSelections: List<EffectScope> = emptyList(),
    val selectionMarkers: List<SelectionMarker> = emptyList(),
    val takePlacements: Map<String, TakePlacement> = emptyMap(),
    // The recordings and version definitions remain available to undo and to other passages that use their audio.
    val deletedRetakes: Set<String> = emptySet(),
    val deletedTakeVersions: Map<String, Set<String>> = emptyMap(),
) {
    init {
        require(normalizationLufs == null || normalizationLufs in -24.0..-14.0) { "Invalid normalization target" }
    }

    val durationFrames: Long by lazy(LazyThreadSafetyMode.PUBLICATION) {
        spans.fold(0L) { frames, span -> Math.addExact(frames, span.frameCount) }
    }
}

@Serializable
data class PendingTakeSection(val takeId: String, val section: Section)

@Serializable
data class ProjectSnapshot(
    val id: String,
    val title: String,
    val takes: List<SourceTake> = emptyList(),
    val timeline: TimelineState = TimelineState(),
    val undo: List<TimelineState> = emptyList(),
    val pendingSections: List<PendingTakeSection> = emptyList(),
    val recordedSectionIds: Set<String> = emptySet(),
    val redo: List<TimelineState> = emptyList(),
    val pendingRecordingReview: String? = null,
    val takeGroups: List<TakeGroup> = emptyList(),
    val pendingRetakes: Map<String, String> = emptyMap(),
) {
    val durationFrames: Long get() = timeline.durationFrames
}

internal val ProjectSnapshot.revisions: Sequence<TimelineState>
    get() = sequenceOf(timeline) + undo.asSequence() + redo.asSequence()

internal fun TimelineState.withCleanup(settings: CleanupSettings, sectionId: String?): TimelineState {
    val updated = if (sectionId == null) copy(cleanup = settings, sections = sections.map { it.copy(cleanup = null) })
    else {
        require(sections.any { it.id == sectionId }) { "Section no longer exists" }
        copy(sections = sections.map { section ->
            if (section.id == sectionId) section.copy(cleanup = settings.takeUnless { it == cleanup }) else section
        })
    }
    val rack = effects ?: return updated
    val scope = EffectScope(sectionId)
    val kinds = setOf(EffectKind.NOISE, EffectKind.RUMBLE)
    // The original whole-book control also reset section cleanup; passage bypasses still belong to their ranges.
    val kept = rack.filterNot { it.kind in kinds && it.scope.passage.isEmpty() && (sectionId == null || it.scope == scope) }
    val noise = settings.noiseEffectValue
    val controls = buildList {
        for ((kind, value) in listOf(EffectKind.NOISE to noise, EffectKind.RUMBLE to settings.rumbleHz)) {
            if (value != 0.0) add(AudioEffect(kind, scope, value))
            else if (sectionId != null) kept.lastOrNull { it.kind == kind && it.scope == EffectScope() && it.enabled }
                ?.let { add(it.copy(scope = scope, enabled = false)) }
        }
    }
    return updated.copy(effects = kept + controls).resolveRack()
}

internal fun TimelineState.withNormalization(targetLufs: Double?): TimelineState {
    val updated = copy(normalizationLufs = targetLufs)
    val rack = effects ?: return updated
    val existing = rack.firstOrNull { it.kind == EffectKind.NORMALIZE && it.scope == EffectScope() }
    return if (targetLufs != null) updated.changeEffect(AudioEffect(EffectKind.NORMALIZE, EffectScope(), targetLufs))
        else if (existing != null) updated.changeEffect(existing, remove = true) else updated
}

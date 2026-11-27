package dev.narratr.data

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.roundToLong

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
    val retakePassage: RetakePassage? = null,
    val pendingRoomSampleFor: String? = null,
) {
    val frameCount: Long
        get() = chunks.fold(0L) { frames, chunk -> Math.addExact(frames, chunk.frameCount) }
}

@Serializable
data class TimelineSpan(
    val takeId: String,
    val sourceStart: Long,
    val sourceEnd: Long,
    val rate: Double = 1.0,
    val gainDb: Double = 0.0,
) {
    init {
        require(sourceStart >= 0L && sourceEnd > sourceStart) { "Invalid source range" }
        require(rate in 0.5..2.0) { "Tempo must be between 0.5× and 2.0×" }
        require(gainDb.isFinite()) { "Gain must be finite" }
    }

    val frameCount: Long get() = outputOffset(sourceEnd)

    internal fun outputOffset(source: Long): Long {
        val divisor = (rate * RATE_SCALE).roundToLong()
        val delta = source - sourceStart
        // Share one rounding phase across a take so splitting a span never changes its duration.
        val phase = ((sourceStart % divisor) * RATE_SCALE + divisor / 2) % divisor
        return Math.addExact(
            Math.multiplyExact(delta / divisor, RATE_SCALE),
            ((delta % divisor) * RATE_SCALE + phase) / divisor,
        )
    }

    internal fun sourceAt(outputFrame: Long): Long {
        val frame = outputFrame.coerceIn(0L, frameCount)
        if (frame == 0L) return sourceStart
        if (frame == frameCount) return sourceEnd
        var left = sourceStart
        var right = sourceEnd
        while (left < right) {
            val middle = left + (right - left) / 2
            if (outputOffset(middle) < frame) left = middle + 1 else right = middle
        }
        return if (left > sourceStart && abs(outputOffset(left - 1) - frame) < abs(outputOffset(left) - frame)) {
            left - 1
        } else {
            left
        }
    }
}

@Serializable
data class TimelineJoin(val frame: Long, val fadeFrames: Long) {
    init {
        require(frame >= 0L && fadeFrames >= 0L) { "Invalid join" }
    }
}

@Serializable
data class Section(val id: String, val title: String, val frame: Long)

@Serializable
data class ReviewFlag(val id: String, val label: String, val frame: Long)

@Serializable
data class CleanupSettings(val rumbleHz: Double = 0.0, val noiseReduction: Double = 0.0) {
    val enabled: Boolean get() = rumbleHz > 0 || noiseReduction > 0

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
data class RetakePassage(val start: SourcePosition, val end: SourcePosition, val sourceKey: String)

@Serializable
data class TimelineState(
    val spans: List<TimelineSpan> = emptyList(),
    val joins: List<TimelineJoin> = emptyList(),
    val sections: List<Section> = emptyList(),
    val flags: List<ReviewFlag> = emptyList(),
    val listeningFrame: Long = 0L,
    val cleanup: CleanupSettings = CleanupSettings(),
    val sectionPositions: Map<String, SourcePosition> = emptyMap(),
    val flagPositions: Map<String, SourcePosition> = emptyMap(),
    val listeningPosition: SourcePosition? = null,
    // Only undo entries for an applied sample edit carry its previous take association.
    val previousRoomSamples: Map<String, String?> = emptyMap(),
) {
    val durationFrames: Long
        get() = spans.fold(0L) { frames, span -> Math.addExact(frames, span.frameCount) }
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
) {
    val durationFrames: Long get() = timeline.durationFrames
}

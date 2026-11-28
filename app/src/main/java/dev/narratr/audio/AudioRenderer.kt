package dev.narratr.audio

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.narratr.data.CleanupSettings
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TimelineSpan
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow

/** The frame-coordinate renderer used by playback, previews, waveform reads and exports. */
@OptIn(UnstableApi::class)
class AudioRenderer(private val filesDir: File) {
    /** The output array is valid for the duration of [emit]. */
    fun render(
        book: ProjectSnapshot,
        start: Long = 0,
        endExclusive: Long = book.durationFrames,
        cleaned: Boolean = true,
        mastering: MasteringProfile? = null,
        checkActive: () -> Unit = {},
        emit: (ShortArray, Int) -> Unit,
    ) {
        require(start in 0..endExclusive && endExclusive <= book.durationFrames)
        if (start == endExclusive) return
        val active = {
            checkActive()
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Audio rendering stopped")
        }
        RenderSession(filesDir, book, cleaned, active).use { session ->
            session.renderPcm(start, endExclusive, mastering, emit)
        }
    }

    /** Measure the assembled, cleaned book once and reuse this profile for every export mode. */
    fun scanMastering(book: ProjectSnapshot, checkActive: () -> Unit = {}): MasteringProfile =
        RenderSession(filesDir, book, true, checkActive).use { it.scanMastering() }

    /** Keep source layouts, buffers, and cleanup profiles across every pass of one export. */
    internal fun renderMastered(
        book: ProjectSnapshot,
        checkActive: () -> Unit,
        onMeasured: () -> Unit,
        emit: (ShortArray, Int) -> Unit,
    ) {
        RenderSession(filesDir, book, true, checkActive).use { session ->
            val profile = book.timeline.normalizationLufs?.let { session.scanMastering() }
            onMeasured()
            session.renderPcm(0, book.durationFrames, profile, emit)
        }
    }

    /** Match the replacement to active speech in the surrounding six seconds. */
    fun estimateRetakeGain(
        book: ProjectSnapshot,
        start: Long,
        endExclusive: Long,
        retake: SourceTake,
    ): Double {
        require(start in 0..endExclusive && endExclusive <= book.durationFrames)
        val surroundings = SpeechLevel()
        val replacement = SpeechLevel()
        val takes = if (book.takes.any { it.id == retake.id }) book.takes else book.takes + retake
        RenderSession(filesDir, book.copy(takes = takes), true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Level matching stopped")
        }.use { session ->
            val context = 3L * SAMPLE_RATE
            session.render((start - context).coerceAtLeast(0), start, surroundings::accept)
            session.render(endExclusive, endExclusive + minOf(context, book.durationFrames - endExclusive), surroundings::accept)
            val excerpt = 15L * SAMPLE_RATE
            session.useSectionAt(start)
            session.source(retake, 0, minOf(retake.frameCount, excerpt), replacement::accept)
            if (retake.frameCount > excerpt) {
                session.source(retake, maxOf(excerpt, retake.frameCount - excerpt), retake.frameCount, replacement::accept)
            }
        }
        val originalEnergy = surroundings.energy()
        val newEnergy = replacement.energy()
        if (originalEnergy == 0.0 || newEnergy == 0.0) return 0.0
        return (10 * log10(originalEnergy / newEnergy)).coerceIn(-12.0, 12.0)
    }
}

@OptIn(UnstableApi::class)
private class RenderSession(
    filesDir: File,
    book: ProjectSnapshot,
    private val cleaned: Boolean,
    private val checkActive: () -> Unit,
) : AutoCloseable {
    private val files = PcmFiles(filesDir, book.takes)
    private val timeline = book.timeline
    private val sectionBoundaries = if (cleaned && timeline.sections.any { it.cleanup != null })
        timeline.sections.map { it.frame }.toLongArray() else LongArray(0)
    private var cleanup = effectiveCleanup(timeline.cleanup)
    private fun effectiveCleanup(settings: CleanupSettings) =
        settings.takeIf { cleaned && it.configured }

    private val roomProfiles = mutableMapOf<String, DoubleArray?>()
    private val automaticProfiles = mutableMapOf<String, DoubleArray?>()
    private val spans = book.timeline.spans
    private val starts = LongArray(spans.size + 1).apply {
        spans.forEachIndexed { index, span -> this[index + 1] = Math.addExact(this[index], span.frameCount) }
    }
    private val duration = starts.last()
    private val joins = book.timeline.joins.sortedBy { it.frame }.let { sorted ->
        sorted.mapIndexedNotNull { index, join ->
            val previous = sorted.getOrNull(index - 1)?.frame ?: 0L
            val next = sorted.getOrNull(index + 1)?.frame ?: duration
            val left = (join.frame - previous) / if (index == 0) 1L else 2L
            val right = (next - join.frame) / if (index == sorted.lastIndex) 1L else 2L
            val width = minOf(join.fadeFrames, left, right, SAMPLE_RATE / 2L)
            if (width <= 0) null else Join(join.frame, width.toInt())
        }
    }
    private val intermediate = ShortArray(AUDIO_BLOCK)
    private val sourceBuffer by lazy(LazyThreadSafetyMode.NONE) { FloatArray(AUDIO_BLOCK) }
    private val fadeBuffer by lazy(LazyThreadSafetyMode.NONE) { FloatArray(AUDIO_BLOCK) }
    private val tempoInput by lazy(LazyThreadSafetyMode.NONE) {
        ByteBuffer.allocateDirect(AUDIO_BLOCK * 2).order(ByteOrder.nativeOrder())
    }
    private var fadeSamples = FloatArray(0)
    private var tempo: Tempo? = null
    private var tempoSpan = -1

    fun scanMastering(): MasteringProfile = measureMastering(timeline.normalizationLufs ?: -19.0) { emit -> render(0, duration, emit) }

    fun renderPcm(start: Long, end: Long, mastering: MasteringProfile?, emit: (ShortArray, Int) -> Unit) {
        val buffer by lazy(LazyThreadSafetyMode.NONE) { ShortArray(AUDIO_BLOCK) }
        if (mastering?.useLimiter != true) {
            val gain = (mastering?.gain ?: 1f) * (mastering?.correction ?: 1f)
            render(start, end, { samples, count ->
                val pcm = buffer
                for (index in 0 until count) pcm[index] = pcm16(samples[index] * gain)
                emit(pcm, count)
            }, raw = emit.takeIf { gain == 1f })
            return
        }

        val block = LIMIT_BLOCK.toLong()
        var position = ((start / block - 2).coerceAtLeast(0)) * block
        val alignedEnd = end + minOf(duration - end, 2 * block - end % block)
        val limiter = MasteringStream(mastering.gain) { samples, count ->
            val from = (start - position).coerceIn(0, count.toLong()).toInt()
            val to = (end - position).coerceIn(0, count.toLong()).toInt()
            if (from < to) {
                val pcm = buffer
                for (index in from until to) pcm[index - from] = pcm16(samples[index] * mastering.correction)
                emit(pcm, to - from)
            }
            position += count
        }
        render(position, alignedEnd, limiter::accept)
        limiter.finish()
    }

    fun render(start: Long, end: Long, emit: (FloatArray, Int) -> Unit, raw: ((ShortArray, Int) -> Unit)? = null) {
        var cursor = start
        while (cursor < end) {
            val section = sectionIndex(cursor)
            useSection(section)
            val stop = minOf(end, sectionBoundaries.getOrNull(section + 1) ?: end)
            renderSection(cursor, stop, emit, raw)
            cursor = stop
        }
    }

    private fun sectionIndex(frame: Long): Int {
        var low = 0
        var high = sectionBoundaries.size
        while (low < high) {
            val mid = low + (high - low) / 2
            if (sectionBoundaries[mid] <= frame) low = mid + 1 else high = mid
        }
        return low - 1
    }

    fun useSectionAt(frame: Long) = useSection(sectionIndex(frame))

    private fun useSection(index: Int) {
        val next = effectiveCleanup(timeline.sections.getOrNull(index)?.cleanup ?: timeline.cleanup)
        if (next == cleanup) return
        cleanup = next
        roomProfiles.clear()
        automaticProfiles.clear()
        tempoSpan = -1
    }

    private fun renderSection(start: Long, end: Long, emit: (FloatArray, Int) -> Unit, raw: ((ShortArray, Int) -> Unit)?) {
        var cursor = start
        var index = firstJoinAfter(start)
        while (cursor < end && index < joins.size) {
            val join = joins[index++]
            if (join.start >= end) break
            if (cursor < join.start) base(cursor, join.start, raw, emit)
            fade(join, maxOf(cursor, join.start), minOf(end, join.end), emit)
            cursor = join.end
        }
        if (cursor < end) base(cursor, end, raw, emit)
    }

    private fun firstJoinAfter(frame: Long): Int {
        var low = 0
        var high = joins.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (joins[middle].end <= frame) low = middle + 1 else high = middle
        }
        return low
    }

    private fun base(start: Long, end: Long, raw: ((ShortArray, Int) -> Unit)? = null, emit: (FloatArray, Int) -> Unit) {
        var cursor = start
        while (cursor < end) {
            val index = intervalAt(starts, cursor)
            val span = spans[index]
            val take = files[span.takeId]
            val localStart = cursor - starts[index]
            val stop = minOf(end, starts[index + 1])
            val localEnd = stop - starts[index]
            val cleanSpan = cleanup != null && (span.cleanupEnabled != false)
            if (raw != null && !cleanSpan && span.playbackRate == 1.0 && span.gainDb == 0.0) {
                var sourceFrame = span.sourceStart + localStart
                val sourceEnd = span.sourceStart + localEnd
                while (sourceFrame < sourceEnd) {
                    checkActive()
                    val count = minOf(AUDIO_BLOCK.toLong(), sourceEnd - sourceFrame).toInt()
                    files.read(take, sourceFrame, intermediate, count)
                    raw(intermediate, count)
                    sourceFrame += count
                }
                cursor = stop
                continue
            }
            val gain = 10.0.pow(span.gainDb / 20).toFloat()
            val adjusted: (FloatArray, Int) -> Unit = { samples, count ->
                if (gain != 1f) for (i in 0 until count) samples[i] *= gain
                emit(samples, count)
            }
            if (span.playbackRate == 1.0) {
                source(take, span.sourceStart + localStart, span.sourceStart + localEnd, adjusted, cleanSpan)
            } else {
                if (tempoSpan != index) {
                    tempo = tempo(span, take)
                    tempoSpan = index
                }
                checkNotNull(tempo).render(localStart, localEnd, adjusted)
            }
            cursor = stop
        }
    }

    fun source(
        take: SourceTake,
        start: Long,
        end: Long,
        emit: (FloatArray, Int) -> Unit,
        cleanupEnabled: Boolean = true,
    ) {
        if (start == end) return
        val processor = cleanup?.takeIf { cleanupEnabled }?.let { Cleanup(it, noiseProfile(take)) }
        val values = sourceBuffer
        // Warm filter and envelope state from preceding source samples on a seek.
        var cursor = if (processor == null) start else (start - SAMPLE_RATE / 2L).coerceAtLeast(0)
        while (cursor < end) {
            checkActive()
            val count = minOf(AUDIO_BLOCK.toLong(), end - cursor).toInt()
            files.read(take, cursor, intermediate, count)
            val skip = (start - cursor).coerceIn(0, count.toLong()).toInt()
            for (index in 0 until count) {
                val input = normalized(intermediate[index])
                val output = processor?.process(input) ?: input
                if (index >= skip) values[index - skip] = output
            }
            if (count > skip) emit(values, count - skip)
            cursor += count
        }
    }

    private fun noiseProfile(take: SourceTake): DoubleArray? {
        val settings = cleanup ?: return null
        if (!settings.automatic && settings.noiseReduction == 0.0) return null
        val roomToneId = take.roomToneTakeId
        if (roomToneId != null) {
            if (roomToneId in roomProfiles) return roomProfiles[roomToneId]
            val tone = files[roomToneId]
            val end = minOf(tone.frameCount, 15L * SAMPLE_RATE)
            // A chair movement or a tap during the sample should not set the level for a whole take.
            val profile = if (settings.automatic) quietProfile(tone, end, settings.rumbleHz, percentile = 0.5)
                else measureNoise(tone, 0, end, settings.rumbleHz)
            roomProfiles[roomToneId] = profile
            return profile
        }
        if (take.id in automaticProfiles) return automaticProfiles[take.id]
        // Cap the estimate when there is no room sample to protect takes containing continuous speech.
        val ceilings = doubleArrayOf(0.013, 0.009, 0.006)
        val profile = quietProfile(take, take.frameCount, settings.rumbleHz, percentile = 0.2)?.also { floor ->
            for (band in floor.indices) floor[band] = floor[band].coerceAtMost(ceilings[band])
        }
        automaticProfiles[take.id] = profile
        return profile
    }

    private fun quietProfile(take: SourceTake, duration: Long, rumbleHz: Double, percentile: Double): DoubleArray? {
        val sampleFrames = minOf(SAMPLE_RATE / 20L, duration)
        val last = duration - sampleFrames
        val starts = (0..15).map { last / 15 * it }.distinct()
        val measurements = starts.mapNotNull { measureNoise(take, it, it + sampleFrames, rumbleHz) }
        if (measurements.isEmpty()) return null
        val rank = (measurements.size * percentile).toInt()
        return DoubleArray(3) { band -> measurements.map { it[band] }.sorted()[rank] }
    }

    private fun measureNoise(take: SourceTake, start: Long, end: Long, rumbleHz: Double): DoubleArray? {
        val measurement = RoomToneMeasurement(rumbleHz)
        var cursor = start
        while (cursor < end) {
            checkActive()
            val count = minOf(AUDIO_BLOCK.toLong(), end - cursor).toInt()
            files.read(take, cursor, intermediate, count)
            for (index in 0 until count) measurement.add(intermediate[index])
            cursor += count
        }
        return measurement.floor()
    }

    private fun tempo(span: TimelineSpan, take: SourceTake): Tempo {
        val cleanSpan = cleanup != null && (span.cleanupEnabled != false)
        return Tempo(
            rate = span.playbackRate,
            sourceFrames = span.sourceEnd - span.sourceStart,
            editedFrames = span.frameCount,
            sourceAt = { span.sourceAt(it) - span.sourceStart },
            // A high-pass filter can overshoot before Sonic's PCM16 conversion.
            inputScale = if (cleanSpan) 0.5f else 1f,
            inputBuffer = tempoInput,
        ) { from, to, sink ->
            source(take, span.sourceStart + from, span.sourceStart + to, sink, cleanSpan)
        }
    }

    private fun fade(join: Join, start: Long, end: Long, emit: (FloatArray, Int) -> Unit) {
        if (fadeSamples.size < join.width * 2) fadeSamples = FloatArray(join.width * 2)
        val samples = fadeSamples
        var offset = 0
        base(join.start, join.end) { values, count ->
            values.copyInto(samples, offset, 0, count)
            offset += count
        }
        val leftIndex = intervalAt(starts, join.center - 1)
        val rightIndex = intervalAt(starts, join.center)
        val incoming = handle(rightIndex, join.center, join.width, before = true)
        val outgoing = handle(leftIndex, join.center, join.width, before = false)
        // When neither take has a handle, use only a short boundary-sample blend.
        val fallback = if (incoming.isEmpty() && outgoing.isEmpty()) minOf(join.width, SAMPLE_RATE / 500) else 0
        val left = maxOf(incoming.size, fallback)
        val right = maxOf(outgoing.size, fallback)
        val blendStart = join.width - left
        val blendEnd = join.width + right
        val output = fadeBuffer
        var position = start
        while (position < end) {
            val count = minOf(AUDIO_BLOCK.toLong(), end - position).toInt()
            for (index in 0 until count) {
                val frame = (position + index - join.start).toInt()
                output[index] = if (frame in blendStart until blendEnd) {
                    val phase = (frame - blendStart) / maxOf(1, left + right - 1).toDouble()
                    val weight = ((1 - cos(PI * phase)) / 2).toFloat()
                    val before = if (frame < join.width) samples[frame] else
                        outgoing.getOrElse(frame - join.width) { samples[join.width - 1] }
                    val after = if (frame >= join.width) samples[frame] else
                        incoming.getOrElse(frame - blendStart) { samples[join.width] }
                    before + weight * (after - before)
                } else {
                    samples[frame]
                }
            }
            emit(output, count)
            position += count
        }
    }

    private fun handle(index: Int, center: Long, width: Int, before: Boolean): FloatArray {
        val span = spans[index]
        val take = files[span.takeId]
        val cut = span.sourceAt(center - starts[index])
        val sourceWidth = ceil(width * span.playbackRate).toLong() + 1
        val context = if (span.playbackRate == 1.0) 0L else SAMPLE_RATE / 10L
        val sourceStart = (cut - if (before) sourceWidth else context).coerceAtLeast(0L)
        val sourceEnd = cut + minOf(take.frameCount - cut, if (before) context else sourceWidth)
        if ((before && sourceStart == cut) || (!before && sourceEnd == cut)) return FloatArray(0)
        val handleSpan = span.copy(sourceStart = sourceStart, sourceEnd = sourceEnd)
        val anchor = handleSpan.outputOffset(cut)
        val first = if (before) (anchor - width).coerceAtLeast(0L) else anchor
        val last = if (before) anchor else anchor + minOf(width.toLong(), handleSpan.frameCount - anchor)
        val result = FloatArray((last - first).toInt())
        val gain = 10.0.pow(span.gainDb / 20).toFloat()
        var count = 0
        val collect: (FloatArray, Int) -> Unit = { values, frames ->
            for (frame in 0 until frames) result[count++] = values[frame] * gain
        }
        if (span.playbackRate == 1.0) {
            source(take, sourceStart + first, sourceStart + last, collect, span.cleanupEnabled != false)
        } else {
            tempo(handleSpan, take).render(first, last, collect)
        }
        return result
    }

    override fun close() = files.close()

    private data class Join(val center: Long, val width: Int) {
        val start: Long get() = center - width
        val end: Long get() = center + width
    }
}

private class SpeechLevel {
    private val blocks = mutableListOf<Double>()
    private var sum = 0.0
    private var frames = 0

    fun accept(samples: FloatArray, count: Int) {
        for (index in 0 until count) {
            sum += samples[index].toDouble() * samples[index]
            frames++
            if (frames == SAMPLE_RATE / 20) {
                blocks += sum / frames
                sum = 0.0
                frames = 0
            }
        }
    }

    fun energy(): Double {
        if (frames > 0) blocks += sum / frames
        val peak = blocks.maxOrNull() ?: return 0.0
        val threshold = maxOf(0.00001, peak / 100)
        val active = blocks.filter { it >= threshold }
        return if (active.isEmpty()) 0.0 else active.average()
    }
}

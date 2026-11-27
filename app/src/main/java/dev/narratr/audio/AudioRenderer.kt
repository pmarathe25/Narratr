package dev.narratr.audio

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TimelineSpan
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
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
        val buffer = ShortArray(AUDIO_BLOCK)
        val active = {
            checkActive()
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Audio rendering stopped")
        }
        RenderSession(filesDir, book, cleaned, active).use { session ->
            val limitFrames = mastering?.takeIf { it.useLimiter }?.let { LIMIT_BLOCK.toLong() } ?: 0L
            val alignedStart = if (limitFrames == 0L) start else
                (start / limitFrames * limitFrames - limitFrames * 2).coerceAtLeast(0)
            val alignedEnd = if (limitFrames == 0L || endExclusive == book.durationFrames) endExclusive else
                endExclusive + minOf(
                    book.durationFrames - endExclusive,
                    2 * limitFrames - endExclusive % limitFrames,
                )
            var position = alignedStart
            val output: (FloatArray, Int) -> Unit = { samples, count ->
                val next = position + count
                val from = (start - position).coerceIn(0, count.toLong()).toInt()
                val to = (endExclusive - position).coerceIn(0, count.toLong()).toInt()
                if (from < to) {
                    val correction = mastering?.correction ?: 1f
                    for (index in from until to) buffer[index - from] = pcm16(samples[index] * correction)
                    emit(buffer, to - from)
                }
                position = next
            }
            val master = mastering?.let { MasteringStream(it, output) }
            session.render(alignedStart, alignedEnd, master?.let { it::accept } ?: output)
            master?.finish()
        }
    }

    /** Switch cleanup at the first frame the audio output has yet to accept. */
    internal fun renderPlayback(
        book: ProjectSnapshot,
        start: Long,
        end: Long,
        choice: AtomicBoolean,
        write: (ShortArray, Int, Int) -> Int,
    ) {
        val buffer = ShortArray(AUDIO_BLOCK)
        // Keep each mode's tempo windows and measured room profiles for repeated comparisons.
        val sessions = mutableMapOf<Boolean, RenderSession>()
        var nextFrame = start
        fun checkChoice(cleaned: Boolean) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (choice.get() != cleaned) throw CleanupChanged()
        }
        try {
            while (nextFrame < end) {
                val cleaned = choice.get()
                val session = sessions.getOrPut(cleaned) {
                    RenderSession(filesDir, book, cleaned) { checkChoice(cleaned) }
                }
                try {
                    session.render(nextFrame, end) { samples, count ->
                        for (i in 0 until count) buffer[i] = pcm16(samples[i])
                        var offset = 0
                        while (offset < count) {
                            checkChoice(cleaned)
                            val accepted = write(buffer, offset, count - offset)
                            offset += accepted
                            nextFrame += accepted
                        }
                    }
                    check(nextFrame == end) { "Playback rendered an incomplete passage" }
                } catch (_: CleanupChanged) {
                    // Drop pending samples. The same AudioTrack keeps playing its queued audio.
                }
            }
        } finally {
            sessions.values.forEach { it.close() }
        }
    }

    private class CleanupChanged : RuntimeException()

    /** Measure the assembled, cleaned book once and reuse this profile for every export mode. */
    fun scanMastering(book: ProjectSnapshot, checkActive: () -> Unit = {}): MasteringProfile =
        measureMastering { emit ->
            RenderSession(filesDir, book, true, checkActive).use {
                it.render(0, book.durationFrames, emit)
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
    private val book: ProjectSnapshot,
    cleaned: Boolean,
    private val checkActive: () -> Unit,
) : AutoCloseable {
    private val files = PcmFiles(filesDir, book.takes)
    private val cleanup = book.timeline.cleanup.takeIf { cleaned && it.enabled }
    private val roomProfiles = mutableMapOf<String, DoubleArray?>()
    private val spans = book.timeline.spans
    private val starts = LongArray(spans.size + 1).apply {
        spans.forEachIndexed { index, span -> this[index + 1] = Math.addExact(this[index], span.frameCount) }
    }
    private val joins = book.timeline.joins.sortedBy { it.frame }.let { sorted ->
        sorted.mapIndexedNotNull { index, join ->
            val previous = sorted.getOrNull(index - 1)?.frame ?: 0L
            val next = sorted.getOrNull(index + 1)?.frame ?: book.durationFrames
            val left = (join.frame - previous) / if (index == 0) 1L else 2L
            val right = (next - join.frame) / if (index == sorted.lastIndex) 1L else 2L
            val width = minOf(join.fadeFrames, left, right, SAMPLE_RATE / 2L)
            if (width <= 0) null else Join(join.frame, width.toInt())
        }
    }
    private val intermediate = ShortArray(AUDIO_BLOCK)
    private var tempo: Tempo? = null
    private var tempoSpan = -1

    fun render(start: Long, end: Long, emit: (FloatArray, Int) -> Unit) {
        var cursor = start
        var index = firstJoinAfter(start)
        while (cursor < end && index < joins.size) {
            val join = joins[index++]
            if (join.start >= end) break
            if (cursor < join.start) base(cursor, join.start, emit)
            fade(join, maxOf(cursor, join.start), minOf(end, join.end), emit)
            cursor = join.end
        }
        if (cursor < end) base(cursor, end, emit)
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

    private fun base(start: Long, end: Long, emit: (FloatArray, Int) -> Unit) {
        var cursor = start
        while (cursor < end) {
            val index = intervalAt(starts, cursor)
            val span = spans[index]
            val take = files[span.takeId]
            val localStart = cursor - starts[index]
            val stop = minOf(end, starts[index + 1])
            val localEnd = stop - starts[index]
            val gain = 10.0.pow(span.gainDb / 20).toFloat()
            val adjusted: (FloatArray, Int) -> Unit = { samples, count ->
                if (gain != 1f) for (i in 0 until count) samples[i] *= gain
                emit(samples, count)
            }
            if (span.rate == 1.0) {
                source(take, span.sourceStart + localStart, span.sourceStart + localEnd, adjusted)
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

    fun source(take: SourceTake, start: Long, end: Long, emit: (FloatArray, Int) -> Unit) {
        if (start == end) return
        val processor = cleanup?.let { Cleanup(it, noiseProfile(take)) }
        val strength = cleanup?.noiseReduction ?: 0.0
        if (processor != null && strength > 0.0) {
            SpeechDenoiser(strength.toFloat()).use { denoiser ->
                renderSpeech(take, start, end, processor, denoiser, emit)
            }
            return
        }
        val values = FloatArray(AUDIO_BLOCK)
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

    private fun renderSpeech(
        take: SourceTake,
        start: Long,
        end: Long,
        prefilter: Cleanup,
        denoiser: SpeechDenoiser,
        emit: (FloatArray, Int) -> Unit,
    ) {
        val hop = SpeechDenoiser.FRAME
        val frame = FloatArray(hop)
        val sourceLength = take.frameCount
        // Align hops to the take, warm recurrent state before a seek and read two
        // hops ahead to compensate synthesis latency, including at EOF.
        var cursor = (start / hop * hop - SAMPLE_RATE / 2).coerceAtLeast(0)
        while (cursor - SpeechDenoiser.DELAY < end) {
            checkActive()
            val count = (sourceLength - cursor).coerceIn(0, hop.toLong()).toInt()
            if (count > 0) files.read(take, cursor, intermediate, count)
            for (i in 0 until count) frame[i] = prefilter.process(normalized(intermediate[i]))
            frame.fill(0f, count)
            denoiser.apply(frame)
            val outputStart = cursor - SpeechDenoiser.DELAY
            val from = (start - outputStart).coerceIn(0, hop.toLong()).toInt()
            val to = (end - outputStart).coerceIn(0, hop.toLong()).toInt()
            if (from < to) {
                if (from > 0) frame.copyInto(frame, 0, from, to)
                emit(frame, to - from)
            }
            cursor += hop
        }
    }

    private fun noiseProfile(take: SourceTake): DoubleArray? {
        val settings = cleanup ?: return null
        if (settings.noiseReduction == 0.0) return null
        val roomToneId = take.roomToneTakeId ?: return null
        if (roomToneId in roomProfiles) return roomProfiles[roomToneId]
        val tone = files[roomToneId]
        val end = minOf(tone.frameCount, 15L * SAMPLE_RATE)
        return measureNoise(tone, 0, end, settings.rumbleHz).also { roomProfiles[roomToneId] = it }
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

    private fun tempo(span: TimelineSpan, take: SourceTake): Tempo =
        Tempo(
            rate = span.rate,
            sourceFrames = span.sourceEnd - span.sourceStart,
            editedFrames = span.frameCount,
            sourceAt = { span.sourceAt(it) - span.sourceStart },
            // A high-pass filter can overshoot before Sonic's PCM16 conversion.
            inputScale = if (cleanup == null) 1f else 0.5f,
        ) { from, to, sink ->
            source(take, span.sourceStart + from, span.sourceStart + to, sink)
        }

    private fun fade(join: Join, start: Long, end: Long, emit: (FloatArray, Int) -> Unit) {
        val samples = FloatArray(join.width * 2)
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
        val output = FloatArray(AUDIO_BLOCK)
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
        val sourceWidth = ceil(width * span.rate).toLong() + 1
        val context = if (span.rate == 1.0) 0L else SAMPLE_RATE / 10L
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
        if (span.rate == 1.0) {
            source(take, sourceStart + first, sourceStart + last, collect)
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

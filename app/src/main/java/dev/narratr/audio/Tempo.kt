package dev.narratr.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import dev.narratr.data.SAMPLE_RATE
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TEMPO_WINDOW = 2L * SAMPLE_RATE
private const val TEMPO_FADE = SAMPLE_RATE / 100
private const val TEMPO_CONTEXT = SAMPLE_RATE / 10

/**
 * Independently seekable Sonic windows, with overlapping context and a short blend.
 * Their boundaries are set by the edited frame coordinate, independent of file chunks
 * and of the caller's requested read range.
 */
@UnstableApi
internal class Tempo(
    private val rate: Double,
    private val sourceFrames: Long,
    private val editedFrames: Long,
    private val sourceAt: (Long) -> Long,
    private val inputScale: Float,
    private val inputBuffer: ByteBuffer,
    private val checkActive: () -> Unit = {},
    private val disk: RenderDiskCache? = null,
    private val cacheKey: String? = null,
    private val read: (Long, Long, (FloatArray, Int) -> Unit) -> Unit,
) {
    private var previous: Window? = null
    private var current: Window? = null
    private val buffer = FloatArray(AUDIO_BLOCK)
    private val processor = SonicAudioProcessor().apply {
        setSpeed(rate.toFloat())
        configure(AudioProcessor.AudioFormat(SAMPLE_RATE, 1, C.ENCODING_PCM_16BIT))
    }

    fun render(start: Long, end: Long, emit: (FloatArray, Int) -> Unit) {
        var position = start
        while (position < end) {
            checkActive()
            val block = position / TEMPO_WINDOW
            val window = window(block)
            val blockStart = block * TEMPO_WINDOW
            val boundary = blockStart + minOf(TEMPO_WINDOW, editedFrames - blockStart)
            val count = minOf(AUDIO_BLOCK.toLong(), end - position, boundary - position).toInt()
            val blendEnd = if (boundary < editedFrames) boundary else Long.MAX_VALUE
            val blendStart = if (blendEnd != Long.MAX_VALUE) blendEnd - TEMPO_FADE else Long.MAX_VALUE
            val next = if (position + count > blendStart) window(block + 1) else null
            for (index in 0 until count) {
                val frame = position + index
                val outgoing = window[frame]
                buffer[index] = if (next != null && frame >= blendStart) {
                    val weight = (frame - blendStart + 1).toFloat() / TEMPO_FADE
                    outgoing + weight * (next[frame] - outgoing)
                } else {
                    outgoing
                }
            }
            emit(buffer, count)
            position += count
        }
    }

    private fun window(index: Long): Window {
        current?.takeIf { it.index == index }?.let { return it }
        previous?.takeIf { it.index == index }?.let {
            previous = current
            current = it
            return it
        }
        val blockStart = index * TEMPO_WINDOW
        val start = (blockStart - TEMPO_CONTEXT).coerceAtLeast(0)
        val end = blockStart + minOf(editedFrames - blockStart, TEMPO_WINDOW + TEMPO_CONTEXT)
        val sourceStart = sourceBoundary(start)
        val sourceEnd = sourceBoundary(end).coerceIn(sourceStart + 1, sourceFrames)
        val expected = (end - start).toInt()
        var samples = previous?.samples?.takeIf { it.size >= expected + AUDIO_BLOCK }
            ?: ShortArray(expected + AUDIO_BLOCK)
        fun rememberWindow(size: Int) = Window(index, start, expected, samples, size, 1f / inputScale).also {
            previous = current
            current = it
        }
        val key = "$cacheKey-$index"
        if (cacheKey != null) disk?.read(key, 2, samples.size * 2)?.let { bytes ->
            if (bytes.size % 2 == 0) {
                val size = bytes.size / 2
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples, 0, size)
                return rememberWindow(size)
            }
        }
        var size = 0
        processor.flush()
        val active = processor.isActive
        fun drain() {
            val output = processor.output.asShortBuffer()
            val count = output.remaining()
            if (size + count > samples.size) samples = samples.copyOf(maxOf(size + count, samples.size * 2))
            output.get(samples, size, count)
            size += count
        }
        read(sourceStart, sourceEnd) { values, count ->
            if (active) {
                inputBuffer.clear()
                for (frame in 0 until count) inputBuffer.putShort(pcm16(values[frame] * inputScale))
                inputBuffer.flip()
                processor.queueInput(inputBuffer)
                drain()
            } else {
                if (size + count > samples.size) samples = samples.copyOf(maxOf(size + count, samples.size * 2))
                for (frame in 0 until count) samples[size++] = pcm16(values[frame] * inputScale)
            }
        }
        if (active) {
            processor.queueEndOfStream()
            drain()
        }
        // Sonic can return no frames for tiny excerpts at fast rates.
        if (size == 0) {
            read(sourceStart, sourceStart + 1) { values, _ ->
                samples[0] = pcm16(values[0] * inputScale)
                size = 1
            }
        }
        if (cacheKey != null) {
            val bytes = ByteBuffer.allocate(size * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asShortBuffer().put(samples, 0, size)
            disk?.write(key, bytes.array())
        }
        return rememberWindow(size)
    }

    private fun sourceBoundary(frame: Long): Long =
        if (frame == editedFrames) sourceFrames else sourceAt(frame).coerceIn(0, sourceFrames - 1)

    private class Window(
        val index: Long,
        private val start: Long,
        private val expected: Int,
        val samples: ShortArray,
        private val size: Int,
        private val outputGain: Float,
    ) {
        operator fun get(frame: Long): Float {
            val offset = (frame - start).toInt()
            if (size == expected) return normalized(samples[offset]) * outputGain
            // Match the timeline duration exactly, distributing Sonic's small EOS rounding error.
            val mapped = if (expected <= 1) 0.0 else offset.toDouble() * (size - 1) / (expected - 1)
            val left = mapped.toInt()
            val right = minOf(left + 1, size - 1)
            val weight = (mapped - left).toFloat()
            val sample = normalized(samples[left]) + weight * (normalized(samples[right]) - normalized(samples[left]))
            return sample * outputGain
        }
    }
}

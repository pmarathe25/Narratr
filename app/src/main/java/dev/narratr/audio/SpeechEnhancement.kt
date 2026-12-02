package dev.narratr.audio

import dev.narratr.data.SourceTake
import kotlin.math.log10

private const val SPEECH_RENDER_BLOCK = 384 * DEEP_FILTER_FRAME
private const val HISTORY = 144 * DEEP_FILTER_FRAME
private const val OVERLAP = 8 * DEEP_FILTER_FRAME

internal fun speechIsolationMix(calibrated: Boolean): Float = if (calibrated) 0.30f else 0.45f

/** Estimate how much broadband noise remains after the steady filter, without running inference. */
internal fun automaticSpeechIsolationMix(
    frames: Long,
    calibrated: Boolean,
    read: (Long, FloatArray) -> Unit,
): Float {
    val starts = roomProbeStarts(frames)
    if (starts.size < 3) return 0f
    val samples = FloatArray(ROOM_PROBE_FRAMES)
    val hopPower = DoubleArray(ROOM_PROBE_FRAMES / DEEP_FILTER_FRAME)
    val noiseLevels = mutableListOf<Double>()
    val staticLevels = mutableListOf<Double>()
    for (start in starts) {
        read(start, samples)
        hopPower.fill(0.0)
        var roughness = 0.0
        var previous = samples[0].toDouble()
        for (index in samples.indices) {
            val sample = samples[index].toDouble()
            val difference = sample - previous
            hopPower[index / DEEP_FILTER_FRAME] += sample * sample
            roughness += difference * difference
            previous = sample
        }
        val power = hopPower.sum()
        if (power <= 0.0 || roughness < power * 0.15) continue
        // A steady noise floor changes less within a probe than speech onsets and endings.
        hopPower.sort()
        if (hopPower[13] <= 2.3 * hopPower[2]) {
            val level = 10.0 * log10(power / samples.size)
            noiseLevels += level
            if (roughness >= power * 0.8) staticLevels += level
        }
    }
    val level = noiseLevels.repeatedFloor() ?: return 0f
    val threshold = if (calibrated) -58.0 else -62.0
    val mix = speechIsolationMix(calibrated) * ((level - threshold) / 14.0).coerceIn(0.0, 1.0).toFloat()
    if (mix == 0f) return 0f
    // Several steady, high-frequency windows provide stronger evidence of residual microphone static.
    val staticFloor = staticLevels.repeatedFloor() ?: return mix
    val staticThreshold = if (calibrated) -55.0 else -56.0
    val extraMix = if (calibrated) 0.25f else 0.35f
    return mix + extraMix * ((staticFloor - staticThreshold) / 17.0).coerceIn(0.0, 1.0).toFloat()
}

private fun MutableList<Double>.repeatedFloor(): Double? {
    if (size < 3) return null
    sort()
    return this[size / 3]
}

/** Fixed source coordinates make a preview, a seek and an export use the same model history. */
internal class SpeechEnhancement(
    private val model: DeepFilterEngine,
    private val checkActive: () -> Unit,
) : AutoCloseable {
    private data class BlockKey(val takeId: String, val rumbleHz: Double, val start: Long)

    private val blocks = object : LinkedHashMap<BlockKey, Block>(3, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BlockKey, Block>?) = size > 3
    }
    private val input = FloatArray(AUDIO_BLOCK)
    private val output = FloatArray(AUDIO_BLOCK)
    private var active: Block? = null

    fun render(
        take: SourceTake,
        rumbleHz: Double,
        start: Long,
        end: Long,
        buffer: FloatArray,
        reader: (Long) -> (Long, FloatArray, Int) -> Unit,
        emit: (FloatArray, Int) -> Unit,
    ) {
        fun block(at: Long, required: Int): FloatArray =
            blocks.getOrPut(BlockKey(take.id, rumbleHz, at)) { Block(at, take.frameCount, reader) }.fillTo(required)
        var cursor = start
        while (cursor < end) {
            checkActive()
            val blockStart = cursor / SPEECH_RENDER_BLOCK * SPEECH_RENDER_BLOCK
            val offset = (cursor - blockStart).toInt()
            val count = minOf(buffer.size.toLong(), end - cursor, (SPEECH_RENDER_BLOCK - offset).toLong()).toInt()
            val blend = if (blockStart > 0) minOf(count, (OVERLAP - offset).coerceAtLeast(0)) else 0
            val previous = if (blend > 0)
                block(blockStart - SPEECH_RENDER_BLOCK, SPEECH_RENDER_BLOCK + offset + blend) else null
            val current = block(blockStart, offset + count)
            current.copyInto(buffer, 0, offset, offset + count)
            if (previous != null) {
                for (index in 0 until blend) {
                    val frame = offset + index
                    val tail = previous[SPEECH_RENDER_BLOCK + frame]
                    val weight = frame.toFloat() / (OVERLAP - 1)
                    buffer[index] = tail + (buffer[index] - tail) * weight
                }
            }
            emit(buffer, count)
            cursor += count
        }
    }

    private inner class Block(
        private val start: Long,
        private val takeEnd: Long,
        private val reader: (Long) -> (Long, FloatArray, Int) -> Unit,
    ) {
        private val samples = FloatArray(minOf((SPEECH_RENDER_BLOCK + OVERLAP).toLong(), takeEnd - start).toInt())
        private val end = start + samples.size
        private var filled = 0
        private var position = 0L
        private lateinit var read: (Long, FloatArray, Int) -> Unit

        fun fillTo(required: Int): FloatArray {
            if (filled >= required) return samples
            if (active !== this) {
                model.reset()
                active = this
                filled = 0
                position = (start - HISTORY).coerceAtLeast(0)
                read = reader(position)
            }
            while (filled < required) {
                checkActive()
                val needed = end + DEEP_FILTER_DELAY - position
                val frames = minOf(AUDIO_BLOCK.toLong(),
                    (needed + DEEP_FILTER_FRAME - 1) / DEEP_FILTER_FRAME * DEEP_FILTER_FRAME).toInt()
                val available = (takeEnd - position).coerceIn(0, frames.toLong()).toInt()
                if (available > 0) read(position, input, available)
                input.fill(0f, fromIndex = available, toIndex = frames)
                model.process(input, output, frames)
                val outputStart = position - DEEP_FILTER_DELAY
                val from = maxOf(start, outputStart)
                val to = minOf(end, outputStart + frames)
                if (from < to) {
                    filled = (to - start).toInt()
                    output.copyInto(samples, (from - start).toInt(), (from - outputStart).toInt(),
                        (to - outputStart).toInt())
                }
                position += frames
            }
            return samples
        }
    }

    override fun close() = model.close()
}

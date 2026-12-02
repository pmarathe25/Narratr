package dev.narratr.audio

import android.media.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PcmDownmixTest {
    @Test fun stereoImportsKeepChannelAlignmentForEveryDecoderPacketSize() {
        val samples = listOf(-24576, -16384, 16384, -8192, 8192, 24576)
        for (encoding in listOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_8BIT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT)) {
            val bytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> bytes.put((128 + sample / 256).toByte())
                AudioFormat.ENCODING_PCM_16BIT -> bytes.putShort(sample.toShort())
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> bytes.put(0).putShort(sample.toShort())
                AudioFormat.ENCODING_PCM_32BIT -> bytes.putInt(sample shl 16)
                else -> bytes.putFloat(sample / 32768f)
            }
            val size = bytes.position()
            for (packet in 1..size) {
                val output = mutableListOf<Short>()
                val converter = PcmDownmix(2, encoding) { while (it.hasRemaining()) output += it.short }
                for (offset in 0 until size step packet) {
                    converter.accept(ByteBuffer.wrap(bytes.array(), offset, minOf(packet, size - offset)))
                }
                converter.finish()
                assertArrayEquals(shortArrayOf(-20480, 4096, 16384), output.toShortArray())
            }
        }
    }

    @Test fun splitMonoSamplesSurviveAndTruncatedAudioIsReported() {
        val output = mutableListOf<Short>()
        val converter = PcmDownmix(1, AudioFormat.ENCODING_PCM_16BIT) { while (it.hasRemaining()) output += it.short }
        converter.accept(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
        converter.accept(ByteBuffer.wrap(byteArrayOf(4, 5, 6, 7)))
        assertArrayEquals(shortArrayOf(513, 1027, 1541), output.toShortArray())
        assertThrows(IllegalArgumentException::class.java) { converter.finish() }
    }
}

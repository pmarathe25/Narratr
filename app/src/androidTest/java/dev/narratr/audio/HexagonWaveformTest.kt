package dev.narratr.audio

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class HexagonWaveformTest {
    @Test fun packagesAHexagonSharedObjectInTheApp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val header = ByteArray(20)
        context.assets.open("hexagon/libnarratr_waveform_skel.so").use {
            DataInputStream(it).readFully(header)
        }
        assertArrayEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 1, 1), header.copyOf(6))
        val elf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(3, elf.getShort(16).toInt()) // ET_DYN
        assertEquals(164, elf.getShort(18).toInt()) // EM_HEXAGON
    }

    @Test fun comparesWaveformOutputsAndTimingsOnSnapdragon() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("requireHexagon") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cpu = checkNotNull(HexagonWaveform.cpuProcessor()) { "ARM64 NEON is unavailable" }
        val directory = checkNotNull(context.cacheDir).resolve("waveform-${System.nanoTime()}")
        check(directory.mkdir())
        try {
            checkNotNull(HexagonWaveform.withDsp(context) { dsp ->
                compareBatches(cpu, dsp)
                compareOverview(directory, cpu, dsp)
            }) { "This app build and device could not open a Hexagon session" }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun compareBatches(cpu: WaveformPeaks, dsp: WaveformPeaks) {
        val random = Random(240)
        for (windows in 1..WAVEFORM_BATCH_SIZE) {
            val samples = ShortArray(windows * FRAMES_PER_SLICE) { frame ->
                (random.nextInt(-32768, 32768) shr ((frame / FRAMES_PER_SLICE) % 12)).toShort()
            }
            samples[random.nextInt(samples.size)] = Short.MIN_VALUE
            val expected = IntArray(windows) { window ->
                val offset = window * FRAMES_PER_SLICE
                samplePeak(samples, offset, offset + FRAMES_PER_SLICE)
            }
            for (backend in listOf(cpu, dsp)) {
                val peaks = IntArray(windows) { -1 }
                assertTrue("Batch of $windows windows failed", backend(samples, windows, peaks))
                assertArrayEquals(expected, peaks)
            }
        }
    }

    private fun compareOverview(directory: File, cpu: WaveformPeaks, dsp: WaveformPeaks) {
        val frames = 120L * SAMPLE_RATE
        val split = frames / 2 + 23
        val take = SourceTake(
            "voice", TakeKind.RECORDING,
            listOf(writePcm(directory, "first.pcm", split, 3201), writePcm(directory, "second.pcm", frames - split, 7919)),
            finished = true,
        )
        val edited = TimelineState(spans = listOf(
            TimelineSpan(take.id, 0, split - 13, gainDb = -2.0),
            TimelineSpan(take.id, split - 13, split + 13),
            TimelineSpan(take.id, split + 13, frames, rate = 1.2, gainDb = 1.0),
        ))
        val book = ProjectSnapshot("waveform", "Waveform", listOf(take), edited)
        val renderer = AudioRenderer(directory)
        fun overview(backend: WaveformPeaks?) =
            renderer.waveformOverview(book, 0, book.durationFrames, 840, backend) {}
        val expected = overview(null)
        val cpuTimes = LongArray(9)
        val dspTimes = LongArray(9)
        fun elapsed(backend: WaveformPeaks): Long {
            val start = System.nanoTime()
            val output = overview(backend)
            val time = System.nanoTime() - start
            assertArrayEquals(expected, output, 0f)
            return time
        }
        val strictDsp: WaveformPeaks = { samples, windows, peaks ->
            val backend = if (windows == WAVEFORM_BATCH_SIZE) dsp else cpu
            assertTrue("Batch failed during the Hexagon overview", backend(samples, windows, peaks))
            true
        }
        for (trial in -3 until cpuTimes.size) {
            val cpuTime: Long
            val dspTime: Long
            if (trial % 2 == 0) {
                cpuTime = elapsed(cpu)
                dspTime = elapsed(strictDsp)
            } else {
                dspTime = elapsed(strictDsp)
                cpuTime = elapsed(cpu)
            }
            if (trial >= 0) {
                cpuTimes[trial] = cpuTime
                dspTimes[trial] = dspTime
            }
        }
        cpuTimes.sort()
        dspTimes.sort()
        Log.i("NarratrHexagonTest", "Overview ns CPU median=${cpuTimes[4]} worst=${cpuTimes.last()} " +
            "Hexagon median=${dspTimes[4]} worst=${dspTimes.last()}")
        if (InstrumentationRegistry.getArguments().getString("requireSpeedup") == "true") {
            assertTrue("Hexagon must improve median overview time without increasing the worst time",
                dspTimes[4] <= cpuTimes[4] * 9 / 10 && dspTimes.last() <= cpuTimes.last())
        }
    }

    private fun writePcm(directory: File, name: String, frames: Long, multiplier: Int): PcmChunk {
        val block = ByteBuffer.allocate(AUDIO_BLOCK * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(AUDIO_BLOCK) { block.putShort((it * multiplier).toShort()) }
        val bytes = block.array()
        File(directory, name).outputStream().buffered().use { output ->
            var remaining = frames
            while (remaining > 0) {
                val count = minOf(remaining, AUDIO_BLOCK.toLong()).toInt()
                output.write(bytes, 0, count * 2)
                remaining -= count
            }
        }
        return PcmChunk(name, frames)
    }
}

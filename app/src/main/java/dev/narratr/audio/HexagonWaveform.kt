package dev.narratr.audio

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

@Keep
internal object HexagonWaveform {
    private const val MODULE = "libnarratr_waveform_skel.so"
    private const val TIMING_TRIALS = 9
    private val preparation = AtomicBoolean()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessionLock = ReentrantLock()
    @Volatile private var session = 0L
    private val cpuAvailable by lazy {
        System.getProperty("os.arch") == "aarch64" && try {
            System.loadLibrary("narratr_dsp")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun processor(context: Context): WaveformPeaks? {
        val cpu = cpuProcessor() ?: return null
        if (preparation.compareAndSet(false, true)) {
            background.launch {
                val handle = openSession(context)
                if (handle != 0L) {
                    var retained = false
                    try {
                        val dsp: WaveformPeaks = { samples, windows, peaks -> checkedMeasure(handle, samples, windows, peaks) }
                        retained = dspBeatsCpu(cpu, dsp)
                        if (retained) session = handle
                    } finally {
                        if (!retained) close(handle)
                    }
                }
            }
        }
        return ::measureBest
    }

    internal fun cpuProcessor(): WaveformPeaks? = if (cpuAvailable) ::measureCpu else null

    /** Runs a forced device comparison with its own session, including on devices where the DSP is slower. */
    internal fun <T> withDsp(context: Context, compare: (WaveformPeaks) -> T): T? {
        if (!cpuAvailable) return null
        val handle = openSession(context)
        if (handle == 0L) return null
        try {
            return compare { samples, windows, peaks -> checkedMeasure(handle, samples, windows, peaks) }
        } finally {
            close(handle)
        }
    }

    @Synchronized
    private fun openSession(context: Context): Long {
        val source = try {
            context.assets.open("hexagon/$MODULE")
        } catch (_: IOException) {
            return 0
        }
        source.use { asset ->
            try {
                val directory = File(context.codeCacheDir, "hexagon")
                if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Could not prepare the DSP directory")
                val module = File(directory, MODULE)
                val temporary = File.createTempFile("waveform-", ".so", directory)
                try {
                    temporary.outputStream().use { output ->
                        if (!temporary.setReadOnly()) throw IOException("Could not protect the DSP module")
                        asset.copyTo(output)
                    }
                    if (!temporary.renameTo(module)) throw IOException("Could not stage the DSP module")
                } finally {
                    temporary.delete()
                }
                return openFrom(directory)
            } catch (error: IOException) {
                Log.i("Narratr", "Could not prepare Hexagon waveform processing", error)
            } catch (error: ErrnoException) {
                Log.i("Narratr", "Could not set the Hexagon module search path", error)
            } catch (_: UnsatisfiedLinkError) {
                return 0
            }
        }
        return 0
    }

    private fun openFrom(directory: File): Long {
        val key = if (Os.getenv("DSP_LIBRARY_PATH") != null) "DSP_LIBRARY_PATH" else "ADSP_LIBRARY_PATH"
        val previous = Os.getenv(key)
        val search = listOfNotNull(directory.absolutePath, previous).joinToString(";")
        Os.setenv(key, search, true)
        try {
            return open()
        } finally {
            try {
                if (previous == null) Os.unsetenv(key) else Os.setenv(key, previous, true)
            } catch (error: ErrnoException) {
                Log.i("Narratr", "Could not restore the Hexagon module search path", error)
            }
        }
    }

    private fun measureBest(samples: ShortArray, windows: Int, peaks: IntArray): Boolean {
        if (windows == WAVEFORM_BATCH_SIZE && session != 0L && sessionLock.tryLock()) {
            try {
                val handle = session
                if (handle != 0L) {
                    if (checkedMeasure(handle, samples, windows, peaks)) return true
                    session = 0
                    close(handle)
                    Log.i("Narratr", "Hexagon waveform processing stopped. Using CPU peaks.")
                }
            } finally {
                sessionLock.unlock()
            }
        }
        return measureCpu(samples, windows, peaks)
    }

    private fun checkedMeasure(handle: Long, samples: ShortArray, windows: Int, peaks: IntArray): Boolean =
        measure(handle, samples, windows, peaks) && (0 until windows).all { peaks[it] in 0..32768 }

    private fun dspBeatsCpu(cpu: WaveformPeaks, dsp: WaveformPeaks): Boolean {
        val windows = WAVEFORM_BATCH_SIZE
        val samples = ShortArray(windows * FRAMES_PER_SLICE) { index ->
            val window = index / FRAMES_PER_SLICE
            (((index * 3877).toShort().toInt()) shr (window % 8)).toShort()
        }
        samples[0] = Short.MIN_VALUE
        samples.fill(0, FRAMES_PER_SLICE, FRAMES_PER_SLICE * 2)
        val expected = IntArray(windows) { window ->
            val offset = window * FRAMES_PER_SLICE
            samplePeak(samples, offset, offset + FRAMES_PER_SLICE)
        }
        val cpuTimes = LongArray(TIMING_TRIALS)
        val dspTimes = LongArray(TIMING_TRIALS)
        val peaks = IntArray(windows)
        fun elapsed(backend: WaveformPeaks): Long {
            peaks.fill(-1)
            val start = System.nanoTime()
            val success = backend(samples, windows, peaks)
            val elapsed = System.nanoTime() - start
            return if (success && peaks.contentEquals(expected)) elapsed else -1
        }
        for (trial in -3 until TIMING_TRIALS) {
            val cpuTime: Long
            val dspTime: Long
            if (trial % 2 == 0) {
                cpuTime = elapsed(cpu)
                dspTime = elapsed(dsp)
            } else {
                dspTime = elapsed(dsp)
                cpuTime = elapsed(cpu)
            }
            if (cpuTime < 0 || dspTime < 0) {
                Log.i("Narratr", "Hexagon waveform check did not match the CPU reference")
                return false
            }
            if (trial >= 0) {
                cpuTimes[trial] = cpuTime
                dspTimes[trial] = dspTime
            }
        }
        cpuTimes.sort()
        dspTimes.sort()
        val middle = TIMING_TRIALS / 2
        val enabled = dspTimes[middle] <= cpuTimes[middle] * 9 / 10 && dspTimes.last() <= cpuTimes.last()
        Log.i("Narratr", "Waveform backend ${if (enabled) "Hexagon" else "CPU"} selected " +
            "(median CPU ${cpuTimes[middle]} ns, Hexagon ${dspTimes[middle]} ns)")
        return enabled
    }

    private external fun open(): Long
    private external fun measure(handle: Long, samples: ShortArray, windows: Int, peaks: IntArray): Boolean
    private external fun measureCpu(samples: ShortArray, windows: Int, peaks: IntArray): Boolean
    private external fun close(handle: Long)
}

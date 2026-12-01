package dev.narratr.audio

import android.content.Context
import android.content.res.AssetManager
import android.util.Log

internal const val DEEP_FILTER_FRAME = 512
internal const val DEEP_FILTER_DELAY = 3 * DEEP_FILTER_FRAME

internal class DeepFilterEngine private constructor() : AutoCloseable {
    private var handle = 0L

    fun reset() = nativeReset(handle.also { check(it != 0L) })

    fun process(input: FloatArray, output: FloatArray, frames: Int) {
        check(handle != 0L)
        require(frames in 0..minOf(input.size, output.size) && frames % DEEP_FILTER_FRAME == 0)
        nativeProcess(handle, input, output, frames)
    }

    override fun close() {
        if (handle != 0L) {
            nativeClose(handle)
            handle = 0L
        }
    }

    private external fun nativeOpen(assets: AssetManager): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(handle: Long, input: FloatArray, output: FloatArray, frames: Int)
    private external fun nativeClose(handle: Long)

    companion object {
        private const val TAG = "NarratrSpeech"

        fun open(context: Context): DeepFilterEngine? {
            if (!DenoiseNative.available) return null
            val engine = DeepFilterEngine()
            engine.handle = engine.nativeOpen(context.assets)
            if (engine.handle != 0L) return engine
            Log.w(TAG, "Speech isolation model unavailable")
            return null
        }
    }
}

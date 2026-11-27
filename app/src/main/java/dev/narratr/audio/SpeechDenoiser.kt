package dev.narratr.audio

/** Owns the recurrent state of one continuous 48 kHz mono source read. */
internal class SpeechDenoiser(private val strength: Float) : AutoCloseable {
    private var handle = create().also { check(it != 0L) { "Could not initialize speech cleanup" } }

    fun apply(frame: FloatArray) {
        check(handle != 0L && frame.size == FRAME)
        process(handle, frame, strength)
    }

    override fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0
    }

    private external fun create(): Long
    private external fun process(handle: Long, samples: FloatArray, strength: Float)
    private external fun destroy(handle: Long)

    companion object {
        const val FRAME = 480
        const val DELAY = 2 * FRAME

        init { System.loadLibrary("narratr_denoise") }
    }
}

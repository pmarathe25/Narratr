package dev.narratr.audio

import androidx.annotation.Keep

@Keep
internal object DenoiseNative {
    val available: Boolean by lazy {
        try {
            System.loadLibrary("narratr_speech")
            true
        } catch (_: LinkageError) {
            false
        }
    }

    external fun transformFft(
        real: FloatArray,
        imaginary: FloatArray,
        cosines: FloatArray,
        sines: FloatArray,
        inverse: Boolean,
    ): Boolean
}

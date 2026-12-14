package com.serdarkavri.upchord.playback.audio

import android.util.Log

/**
 * Native Rust DSP bridge (`libupchord_dsp.so`).
 *
 * Accelerates the hot-path 4x oversampled 16-tap windowed-sinc true-peak
 * detector on Android phones (ARM64/ARMv7/x86_64) with zero allocations.
 * When the native library is absent (e.g. JVM unit tests), callers fall back
 * seamlessly to the identical Kotlin implementation.
 */
internal object RustDsp {
    private const val TAG = "RustDsp"

    val available: Boolean = runCatching {
        System.loadLibrary("upchord_dsp")
        true
    }.getOrElse { error ->
        Log.d(TAG, "libupchord_dsp unavailable, using Kotlin fallback: ${error.message}")
        false
    }

    val version: String? = if (available) {
        runCatching { nativeVersion() }.getOrNull()
    } else {
        null
    }

    fun truePeakBlock(
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        outPeaks: FloatArray,
    ): Boolean {
        if (!available || frameCount <= 0 || channels <= 0) return false
        return nativeTruePeakBlock(samples, frameCount, channels, outPeaks)
    }

    @JvmStatic
    private external fun nativeTruePeakBlock(
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        outPeaks: FloatArray,
    ): Boolean

    @JvmStatic
    private external fun nativeVersion(): String
}

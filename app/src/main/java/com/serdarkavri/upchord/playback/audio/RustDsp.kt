package com.serdarkavri.upchord.playback.audio

import android.util.Log
import com.serdarkavri.upchord.data.DebugLog

/**
 * Native Rust DSP bridge (`libupchord_dsp.so`).
 *
 * Accelerates:
 * 1) 4x oversampled 16-tap windowed-sinc true-peak detection
 * 2) Trapezoidal State-Variable Filter equalizer sub-blocks
 * 3) Stateful Audio Enhancer (AI Neural Clean & Punchy, Noise Reduction, De-Crackle/DC Blocker, Audio Booster)
 * 4) Real-time AI Track Forensics Analyzer (spectral & micro-dynamic AI content detector)
 *
 * Falls back transparently to Kotlin when the native library is absent (e.g. JVM unit tests).
 */
internal object RustDsp {
    private const val TAG = "RustDsp"

    val available: Boolean = runCatching {
        System.loadLibrary("upchord_dsp")
        true
    }.getOrElse { error ->
        Log.d(TAG, "libupchord_dsp unavailable, using Kotlin fallback: ${error.message}")
        DebugLog.d(TAG, "libupchord_dsp unavailable, using Kotlin fallback")
        false
    }

    val version: String? = if (available) {
        runCatching { nativeVersion() }.getOrNull().also { ver ->
            DebugLog.d(TAG, "libupchord_dsp loaded (${ver ?: "unknown"})")
        }
    } else {
        null
    }

    fun logHeaderLine(
        noiseReduction: Boolean,
        deCrackle: Boolean,
        boostDb: Int,
        aiCleanPunchy: Boolean = false,
        aiBlock: Boolean = false,
    ): String {
        val engine = if (available) (version ?: "native") else "kotlin-fallback"
        return "rustDsp: loaded=$available ($engine) | ai=$aiCleanPunchy | aiBlock=$aiBlock | nr=$noiseReduction | decrackle=$deCrackle | boost=+${boostDb}dB"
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

    @Suppress("LongParameterList")
    fun eqSvfSubBlock(
        samples: FloatArray,
        frameOffset: Int,
        subBlock: Int,
        channels: Int,
        totalSlots: Int,
        activeSlots: IntArray,
        activeCount: Int,
        coeffA1: FloatArray,
        coeffA2: FloatArray,
        coeffA3: FloatArray,
        mixInput: FloatArray,
        mixBand: FloatArray,
        mixLow: FloatArray,
        state: FloatArray,
        channelGain: FloatArray,
    ): Boolean {
        if (!available || subBlock <= 0 || channels <= 0) return false
        return nativeEqSvfSubBlock(
            samples, frameOffset, subBlock, channels, totalSlots,
            activeSlots, activeCount, coeffA1, coeffA2, coeffA3,
            mixInput, mixBand, mixLow, state, channelGain,
        )
    }

    fun createEnhancer(): Long = if (available) nativeEnhancerCreate() else 0L

    fun destroyEnhancer(handle: Long) {
        if (available && handle != 0L) nativeEnhancerDestroy(handle)
    }

    fun resetEnhancer(handle: Long, sampleRate: Int) {
        if (available && handle != 0L) nativeEnhancerReset(handle, sampleRate)
    }

    @Suppress("LongParameterList")
    fun processEnhancer(
        handle: Long,
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        noiseReduction: Boolean,
        deCrackle: Boolean,
        boostDb: Int,
        aiCleanPunchy: Boolean,
    ): Boolean {
        if (!available || handle == 0L || frameCount <= 0 || channels <= 0) return false
        return nativeEnhancerProcess(
            handle,
            samples,
            frameCount,
            channels,
            noiseReduction,
            deCrackle,
            boostDb,
            aiCleanPunchy,
        )
    }

    fun createAiDetector(): Long = if (available) nativeAiDetectorCreate() else 0L

    fun destroyAiDetector(handle: Long) {
        if (available && handle != 0L) nativeAiDetectorDestroy(handle)
    }

    fun resetAiDetector(handle: Long, sampleRate: Int) {
        if (available && handle != 0L) nativeAiDetectorReset(handle, sampleRate)
    }

    fun feedAiDetector(
        handle: Long,
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
    ): Int {
        if (!available || handle == 0L || frameCount <= 0 || channels <= 0) return -1
        return nativeAiDetectorFeed(handle, samples, frameCount, channels)
    }

    /**
     * Feeds PCM into the Rust 1024-pt FFT AI & AI Cover forensics analyzer and writes:
     * `[0] = combinedScore`, `[1] = coverScore`, `[2] = genScore`, `[3] = vocalWindows`.
     */
    fun feedAiDetectorDetailed(
        handle: Long,
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        outMetrics: IntArray,
    ): Boolean {
        if (!available || handle == 0L || frameCount <= 0 || channels <= 0 || outMetrics.size < 4) return false
        return nativeAiDetectorFeedDetailed(handle, samples, frameCount, channels, outMetrics)
    }

    fun encodeBeamPacket(
        videoId: String,
        title: String,
        artist: String,
        artworkUrl: String,
        positionMs: Long,
        localEndpoint: String = "",
    ): ByteArray? {
        if (available) {
            return runCatching {
                nativeBeamEncode(videoId, title, artist, artworkUrl, positionMs, localEndpoint)
            }.getOrNull()
        }
        val flags = if (localEndpoint.isBlank()) 0 else 1
        return "$flags\u001F$positionMs\u001F$videoId\u001F$title\u001F$artist\u001F$artworkUrl\u001F$localEndpoint"
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeBeamPacket(packet: ByteArray): String? {
        if (packet.isEmpty()) return null
        if (available) {
            return runCatching { nativeBeamDecode(packet) }.getOrNull()
        }
        return packet.toString(Charsets.UTF_8)
    }

    @JvmStatic
    private external fun nativeTruePeakBlock(
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        outPeaks: FloatArray,
    ): Boolean

    @JvmStatic
    private external fun nativeEqSvfSubBlock(
        samples: FloatArray,
        frameOffset: Int,
        subBlock: Int,
        channels: Int,
        totalSlots: Int,
        activeSlots: IntArray,
        activeCount: Int,
        coeffA1: FloatArray,
        coeffA2: FloatArray,
        coeffA3: FloatArray,
        mixInput: FloatArray,
        mixBand: FloatArray,
        mixLow: FloatArray,
        state: FloatArray,
        channelGain: FloatArray,
    ): Boolean

    @JvmStatic
    private external fun nativeEnhancerCreate(): Long

    @JvmStatic
    private external fun nativeEnhancerDestroy(handle: Long)

    @JvmStatic
    private external fun nativeEnhancerReset(handle: Long, sampleRate: Int)

    @JvmStatic
    private external fun nativeEnhancerProcess(
        handle: Long,
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        noiseReduction: Boolean,
        deCrackle: Boolean,
        boostDb: Int,
        aiCleanPunchy: Boolean,
    ): Boolean

    @JvmStatic
    private external fun nativeAiDetectorCreate(): Long

    @JvmStatic
    private external fun nativeAiDetectorDestroy(handle: Long)

    @JvmStatic
    private external fun nativeAiDetectorReset(handle: Long, sampleRate: Int)

    @JvmStatic
    private external fun nativeAiDetectorFeed(
        handle: Long,
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
    ): Int

    @JvmStatic
    private external fun nativeAiDetectorFeedDetailed(
        handle: Long,
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        outMetrics: IntArray,
    ): Boolean

    @JvmStatic
    private external fun nativeBeamEncode(
        videoId: String,
        title: String,
        artist: String,
        artworkUrl: String,
        positionMs: Long,
        localEndpoint: String,
    ): ByteArray?

    @JvmStatic
    private external fun nativeBeamDecode(packet: ByteArray): String?

    @JvmStatic
    private external fun nativeVersion(): String
}

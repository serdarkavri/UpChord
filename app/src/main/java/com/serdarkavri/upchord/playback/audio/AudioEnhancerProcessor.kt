package com.serdarkavri.upchord.playback.audio

import com.serdarkavri.upchord.data.settings.AppSettings

/**
 * Rust-backed real-time audio enhancer and AI track forensics stage in [DspChain]:
 * - AI Clean & Punchy: 48 kHz pure-Rust neural GRU denoiser (nnnoiseless) + psychoacoustic punch/clarity mastering
 * - Adaptive dual-band noise reduction (hiss + broadband soft-knee expander)
 * - De-crackle / de-click impulse suppressor + DC-offset blocker
 * - Audio Booster (0..+12 dB glided gain + soft-knee mastering compressor + analog tanh ceiling)
 * - Read-only Rust AI Track Forensics tap (feeds [AiSongGuard] without modifying a single audio sample)
 *
 * Self-bypasses without modifying any sample when all audio-shaping controls are off,
 * preserving UpChord's bit-exact passthrough guarantee.
 */
class AudioEnhancerProcessor : FloatAudioProcessor {
    private var handle: Long = 0L
    private var aiDetectorHandle: Long = 0L
    private val aiMetrics = IntArray(4)
    private var sampleRate: Int = 0
    private var channelCount: Int = 0

    var isActive: Boolean = false
        private set

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        if (handle == 0L && RustDsp.available) {
            handle = RustDsp.createEnhancer()
        }
        RustDsp.resetEnhancer(handle, sampleRate)
        if (aiDetectorHandle != 0L) {
            RustDsp.resetAiDetector(aiDetectorHandle, sampleRate)
        }
    }

    /** Called on gapless track transition so AI forensics starts fresh for the incoming song. */
    fun onStreamBoundary() {
        if (aiDetectorHandle != 0L && sampleRate > 0) {
            RustDsp.resetAiDetector(aiDetectorHandle, sampleRate)
        }
    }

    override fun process(block: AudioBlock) {
        val frames = block.frameCount
        if (frames <= 0 || channelCount < 1 || sampleRate <= 0) return

        // Read-only AI song forensics tap (runs before any DSP shaping, never mutates samples).
        if (AppSettings.rustAiBlockEnabled.value && RustDsp.available) {
            if (aiDetectorHandle == 0L) {
                aiDetectorHandle = RustDsp.createAiDetector()
                RustDsp.resetAiDetector(aiDetectorHandle, sampleRate)
            }
            if (RustDsp.feedAiDetectorDetailed(
                    handle = aiDetectorHandle,
                    samples = block.samples,
                    frameCount = frames,
                    channels = channelCount,
                    outMetrics = aiMetrics,
                )
            ) {
                AiSongGuard.publishAudioMetrics(
                    combined = aiMetrics[0],
                    cover = aiMetrics[1],
                    generative = aiMetrics[2],
                    vocalWindows = aiMetrics[3],
                )
            }
        }

        val nr = AppSettings.rustNoiseReduction.value
        val decrackle = AppSettings.rustDeCrackle.value
        val boostDb = AppSettings.rustAudioBoostDb.value.coerceIn(0, 12)
        val aiCleanPunchy = AppSettings.rustAiCleanPunchy.value

        if (!nr && !decrackle && !aiCleanPunchy && boostDb == 0) {
            isActive = false
            return
        }
        isActive = true

        if (handle == 0L && RustDsp.available) {
            handle = RustDsp.createEnhancer()
            RustDsp.resetEnhancer(handle, sampleRate)
        }
        RustDsp.processEnhancer(
            handle = handle,
            samples = block.samples,
            frameCount = frames,
            channels = channelCount,
            noiseReduction = nr,
            deCrackle = decrackle,
            boostDb = boostDb,
            aiCleanPunchy = aiCleanPunchy,
        )
    }

    override fun flush() {
        RustDsp.resetEnhancer(handle, sampleRate)
        if (aiDetectorHandle != 0L) {
            RustDsp.resetAiDetector(aiDetectorHandle, sampleRate)
        }
    }

    override fun reset() {
        sampleRate = 0
        channelCount = 0
        isActive = false
        if (handle != 0L) {
            RustDsp.destroyEnhancer(handle)
            handle = 0L
        }
        if (aiDetectorHandle != 0L) {
            RustDsp.destroyAiDetector(aiDetectorHandle)
            aiDetectorHandle = 0L
        }
    }
}

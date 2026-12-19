package com.serdarkavri.upchord.playback.audio

import android.os.SystemClock
import com.serdarkavri.upchord.ui.player.LiveAudioSpectrum
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Live 16-band logarithmic FFT spectrum & beat energy bridge fed by Rust
 * (`libupchord_dsp.so`) when Settings › Sound › Rust Live Spectrum is enabled.
 *
 * Throttles UI StateFlow emissions to ~30 Hz and skips FFT/array work whenever
 * no UI surface (Dynamic Island, System Island glyph, or AGSL mesh) is actively
 * observing, eliminating background CPU and allocation overhead when the screen
 * is off.
 */
internal object RustSpectrumFeed {
    const val BAND_COUNT = 16
    const val OUT_LENGTH = 18
    private const val MIN_PUBLISH_INTERVAL_MS = 33L
    private const val GLYPH_ACTIVE_WINDOW_MS = 6_000L
    private const val PULSE_EPSILON = 0.015f
    private val GLYPH_LEVELS = charArrayOf('▁', '▂', '▃', '▄', '▅', '▆', '▇', '█')

    private val lastPublishAtMs = AtomicLong(0L)
    private val lastGlyphReadAtMs = AtomicLong(0L)

    private val _bands = MutableStateFlow(FloatArray(BAND_COUNT))
    val bands: StateFlow<FloatArray> = _bands.asStateFlow()

    /** Three normalized bars `[bass, mid, treble]` in `0.18f..1f` for the Dynamic Island capsule. */
    private val _islandBars3 = MutableStateFlow(floatArrayOf(0.25f, 0.25f, 0.25f))
    val islandBars3: StateFlow<FloatArray> = _islandBars3.asStateFlow()

    /** Four normalized bars `[sub, bass, vocal, treble]` for Android 16 System Island glyphs. */
    @Volatile
    private var latestBars4 = floatArrayOf(0.15f, 0.15f, 0.15f, 0.15f)

    private val _bassPulse = MutableStateFlow(0f)
    val bassPulse: StateFlow<Float> = _bassPulse.asStateFlow()

    private fun nowMs(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(System.currentTimeMillis())

    private fun hasRecentGlyphConsumer(now: Long): Boolean {
        val last = lastGlyphReadAtMs.get()
        return last != 0L && (now - last) < GLYPH_ACTIVE_WINDOW_MS
    }

    /**
     * Returns true when at least one visual consumer is currently observing the
     * live spectrum. [AudioEnhancerProcessor] uses this to bypass the 1024-pt
     * Rust FFT completely while the screen is off or no visual surface is active.
     */
    fun hasActiveObservers(): Boolean {
        if (_bands.subscriptionCount.value > 0 ||
            _islandBars3.subscriptionCount.value > 0 ||
            _bassPulse.subscriptionCount.value > 0 ||
            LiveAudioSpectrum.bassPulse.subscriptionCount.value > 0 ||
            LiveAudioSpectrum.hasRecentConsumer()
        ) {
            return true
        }
        return hasRecentGlyphConsumer(nowMs())
    }

    fun publish(raw18: FloatArray) {
        if (raw18.size < OUT_LENGTH) return
        val now = nowMs()
        val prev = lastPublishAtMs.get()
        if (now - prev < MIN_PUBLISH_INTERVAL_MS) return
        if (!lastPublishAtMs.compareAndSet(prev, now)) return

        val needBands = _bands.subscriptionCount.value > 0
        val needBars3 = _islandBars3.subscriptionCount.value > 0
        val needGlyph = hasRecentGlyphConsumer(now)
        val needLocalPulse = _bassPulse.subscriptionCount.value > 0
        val needSharedPulse =
            LiveAudioSpectrum.bassPulse.subscriptionCount.value > 0 ||
                LiveAudioSpectrum.hasRecentConsumer()

        if (!needBands && !needBars3 && !needGlyph && !needLocalPulse && !needSharedPulse) return

        if (needBands) {
            _bands.value = FloatArray(BAND_COUNT) { raw18[it].coerceIn(0f, 1f) }
        }

        if (needBars3 || needGlyph) {
            val bass = ((raw18[0].coerceIn(0f, 1f) + raw18[1].coerceIn(0f, 1f) +
                raw18[2].coerceIn(0f, 1f) + raw18[3].coerceIn(0f, 1f)) * 0.25f).coerceIn(0f, 1f)
            val lowMid = ((raw18[4].coerceIn(0f, 1f) + raw18[5].coerceIn(0f, 1f) +
                raw18[6].coerceIn(0f, 1f) + raw18[7].coerceIn(0f, 1f)) * 0.25f).coerceIn(0f, 1f)
            val highMid = ((raw18[8].coerceIn(0f, 1f) + raw18[9].coerceIn(0f, 1f) +
                raw18[10].coerceIn(0f, 1f) + raw18[11].coerceIn(0f, 1f)) * 0.25f).coerceIn(0f, 1f)
            val treble = ((raw18[12].coerceIn(0f, 1f) + raw18[13].coerceIn(0f, 1f) +
                raw18[14].coerceIn(0f, 1f) + raw18[15].coerceIn(0f, 1f)) * 0.25f).coerceIn(0f, 1f)

            if (needGlyph) {
                latestBars4 = floatArrayOf(bass, lowMid, highMid, treble)
            }
            if (needBars3) {
                _islandBars3.value = floatArrayOf(
                    (0.18f + bass * 0.82f).coerceIn(0.18f, 1f),
                    (0.18f + ((lowMid + highMid) * 0.5f) * 0.82f).coerceIn(0.18f, 1f),
                    (0.18f + treble * 0.82f).coerceIn(0.18f, 1f),
                )
            }
        }

        if (needLocalPulse || needSharedPulse) {
            val pulse = raw18[16].coerceIn(0f, 1f)
            if (needLocalPulse && abs(_bassPulse.value - pulse) >= PULSE_EPSILON) {
                _bassPulse.value = pulse
            }
            if (needSharedPulse && abs(LiveAudioSpectrum.bassPulse.value - pulse) >= PULSE_EPSILON) {
                LiveAudioSpectrum.bassPulse.value = pulse
            }
        }
    }

    /** Formats current 4-band Rust FFT energy as a 4-character equalizer bar string for System Island. */
    fun liveEqGlyph(): String {
        lastGlyphReadAtMs.set(nowMs())
        val bars = latestBars4
        val chars = CharArray(4) { i ->
            val level = bars[i].coerceIn(0f, 1f)
            val idx = (level * (GLYPH_LEVELS.size - 1)).toInt().coerceIn(0, GLYPH_LEVELS.size - 1)
            GLYPH_LEVELS[idx]
        }
        return String(chars)
    }

    fun reset() {
        latestBars4 = floatArrayOf(0.15f, 0.15f, 0.15f, 0.15f)
        _bands.value = FloatArray(BAND_COUNT)
        _islandBars3.value = floatArrayOf(0.25f, 0.25f, 0.25f)
        _bassPulse.value = 0f
        LiveAudioSpectrum.bassPulse.value = 0f
    }
}

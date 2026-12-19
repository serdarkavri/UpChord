package com.serdarkavri.upchord.ui.player

import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight shared live-audio pulse feed populated by `:app`'s Rust 1024-pt
 * FFT spectrum engine when enabled in Settings › Sound. Read inside draw
 * lambdas so AGSL mesh backdrops breathe with real bass beats without forcing
 * Compose recomposition.
 */
object LiveAudioSpectrum {
    val enabled = MutableStateFlow(false)
    val bassPulse = MutableStateFlow(0f)

    private val lastPulseReadAtNanos = AtomicLong(0L)

    /** Reads [bassPulse] and marks the draw-phase consumer as recently active. */
    fun readBassPulse(): Float {
        lastPulseReadAtNanos.set(System.nanoTime())
        return bassPulse.value
    }

    /** True while a draw loop (e.g. AGSL mesh) has polled [readBassPulse] within [windowMs]. */
    fun hasRecentConsumer(windowMs: Long = 2_000L): Boolean {
        val last = lastPulseReadAtNanos.get()
        if (last == 0L) return false
        return (System.nanoTime() - last) < windowMs * 1_000_000L
    }
}

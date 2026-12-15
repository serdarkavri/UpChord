package com.serdarkavri.upchord.playback.audio

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Two-layer AI-generated track guard:
 * 1) Instant metadata pre-filter (word-boundary safe: catches explicit AI covers, Suno/Udio, RVC, etc.)
 * 2) Pure-Rust real-time spectral & micro-dynamic forensics score (0..100) fed from [AudioEnhancerProcessor]
 *
 * Includes a consecutive-skip cap so an all-AI playlist can never enter an infinite skip loop.
 */
internal object AiSongGuard {
    const val METADATA_SCORE = 95
    const val AUDIO_SKIP_THRESHOLD = 86
    private const val MAX_CONSECUTIVE_SKIPS = 5

    private val EXPLICIT_AI_REGEX = Regex(
        pattern = """(?i)(?:\b(?:ai\s+cover|ai\s+version|ai\s+generated|ai\s+song|ai\s+music|ai\s+remix|yapay\s+zeka|suno\s*ai|udio\s*ai|made\s+with\s+suno|made\s+with\s+udio|rvc\s+cover|rvc\s+v2|diff-svc|voice\s+clone|by\s+ai)\b|[\(\[\{]\s*ai\s*[\)\]\}])""",
    )

    data class Verdict(
        val reason: String,
        val score: Int,
    )

    private val currentTrackId = AtomicReference<String?>(null)
    private val latestAudioScore = AtomicInteger(-1)
    private val consecutiveSkips = AtomicInteger(0)
    private val lastSkippedId = AtomicReference<String?>(null)

    fun metadataScore(title: String, artist: String, album: String?): Int {
        val combined = buildString {
            append(title)
            append(' ')
            append(artist)
            if (!album.isNullOrBlank()) {
                append(' ')
                append(album)
            }
        }
        return if (EXPLICIT_AI_REGEX.containsMatchIn(combined)) METADATA_SCORE else 0
    }

    fun onTrackChanged(videoId: String?) {
        val prev = currentTrackId.getAndSet(videoId)
        if (prev != videoId) {
            latestAudioScore.set(-1)
        }
    }

    fun publishAudioScore(score: Int) {
        if (score in 0..100) {
            latestAudioScore.set(score)
        }
    }

    fun currentAudioScore(): Int = latestAudioScore.get()

    fun resetSkipStreak() {
        consecutiveSkips.set(0)
    }

    /**
     * Evaluates the currently playing track. Returns a non-null [Verdict] when
     * the track should be skipped, or null if clean / still analyzing / skip cap reached.
     */
    fun evaluateForSkip(
        videoId: String,
        title: String,
        artist: String,
        album: String?,
        positionMs: Long,
    ): Verdict? {
        if (videoId.isBlank()) return null
        if (lastSkippedId.get() == videoId) return null
        if (consecutiveSkips.get() >= MAX_CONSECUTIVE_SKIPS) return null

        val meta = metadataScore(title, artist, album)
        if (meta >= METADATA_SCORE) {
            return Verdict(reason = "metadata", score = meta)
        }

        // Only evaluate Rust audio forensics for the active track after initial analysis settles.
        if (currentTrackId.get() == videoId) {
            val audio = latestAudioScore.get()
            if (audio >= AUDIO_SKIP_THRESHOLD) {
                return Verdict(reason = "rust-audio", score = audio)
            }
            // If track has played cleanly past 12 s without tripping, reset consecutive skip streak.
            if (positionMs > 12_000L && audio in 0 until AUDIO_SKIP_THRESHOLD) {
                consecutiveSkips.set(0)
            }
        }
        return null
    }

    fun markSkipped(videoId: String) {
        lastSkippedId.set(videoId)
        consecutiveSkips.incrementAndGet()
    }
}

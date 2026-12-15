package com.serdarkavri.upchord.playback.audio

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Three-layer AI-generated track guard:
 * 1) Instant metadata & search pre-filter (word-boundary safe: catches explicit AI titles, channels, Suno/Udio, Turkish & English labels)
 * 2) YouTube video description disclosure check (catches channels that disclose Suno/Udio/AI only in the video description)
 * 3) Pure-Rust real-time spectral & micro-dynamic forensics score (0..100) fed from [AudioEnhancerProcessor]
 *
 * Remembers detected AI track IDs in-session so going back or re-opening a blocked track
 * never bypasses the blocker while enabled, while using a short transition debounce and
 * consecutive-skip cap to prevent infinite skip loops.
 */
internal object AiSongGuard {
    const val METADATA_SCORE = 95
    const val DESCRIPTION_SCORE = 92
    const val AUDIO_SKIP_THRESHOLD_BALANCED = 84
    const val AUDIO_SKIP_THRESHOLD_STRICT = 70
    private const val MAX_CONSECUTIVE_SKIPS = 5
    private const val ACTION_DEBOUNCE_MS = 1_500L

    private val EXPLICIT_AI_REGEX = Regex(
        pattern = """(?i)(?:\b(?:ai\s+cover|ai\s+version|ai\s+generated|ai\s+song|ai\s+songs|ai\s+music|ai\s+remix|ai\s+track|ai\s+vocal|ai\s+vocals|ai\s+singer|ai\s+artist|ai\s+band|ai\s+mashup|futuristic\s+ai|made\s+with\s+ai|created\s+with\s+ai|generated\s+by\s+ai|by\s+ai|yapay\s+zeka|yapay\s+zekâ|yapay\s+ses|yz\s+cover|yz\s+şarkı|yz\s+sarki|yz\s+müzik|yz\s+muzik|ai\s+şarkı|ai\s+sarki|ai\s+müzik|ai\s+muzik|ai\s+türkü|ai\s+turku|suno|suno\s*ai|udio|udio\s*ai|riffusion|musicgen|boomy|mubert|aiva|made\s+with\s+suno|made\s+with\s+udio|rvc\s+cover|rvc\s+v2|diff-svc|voice\s+clone)\b|[\(\[\{]\s*ai\s*[\)\]\}]|#(?:aimusic|aisong|aicover|suno|sunoai|udio|yapayzeka)\b)""",
    )

    private val DESCRIPTION_AI_REGEX = Regex(
        pattern = """(?i)(?:\b(?:suno|suno\.ai|suno\.com|udio|udio\.ai|udio\.com|riffusion|musicgen|boomy|mubert|aiva|ai\s+süreci|ai\s+sureci|ai\s+teknolojisi|ai\s+is\s+used|generated\s+(?:with|by|using)\s+ai|made\s+with\s+(?:suno|udio|ai)|created\s+with\s+(?:suno|udio|ai)|yapay\s+zeka|yapay\s+zekâ|rvc\s+v2|diff-svc|voice\s+clone)\b|#(?:aimusic|aisong|aicover|suno|sunoai|udio|yapayzeka)\b)""",
    )

    data class Verdict(
        val reason: String,
        val score: Int,
    )

    private val currentTrackId = AtomicReference<String?>(null)
    private val latestAudioScore = AtomicInteger(-1)
    private val consecutiveSkips = AtomicInteger(0)
    private val lastActionVideoId = AtomicReference<String?>(null)
    private val lastActionAtMs = AtomicLong(0L)
    private val blockedTracks = ConcurrentHashMap<String, Verdict>()
    private val descriptionChecked = ConcurrentHashMap.newKeySet<String>()
    private val descriptionScores = ConcurrentHashMap<String, Int>()

    fun isExplicitAiText(vararg fields: String?): Boolean {
        val combined = buildString {
            for (field in fields) {
                if (!field.isNullOrBlank()) {
                    if (isNotEmpty()) append(' ')
                    append(field)
                }
            }
        }
        return combined.isNotEmpty() && EXPLICIT_AI_REGEX.containsMatchIn(combined)
    }

    fun metadataScore(title: String, artist: String, album: String?): Int =
        if (isExplicitAiText(title, artist, album)) METADATA_SCORE else 0

    fun descriptionScore(description: String?): Int =
        if (!description.isNullOrBlank() && DESCRIPTION_AI_REGEX.containsMatchIn(description)) {
            DESCRIPTION_SCORE
        } else {
            0
        }

    fun claimDescriptionCheck(videoId: String): Boolean {
        if (videoId.isBlank()) return false
        if (descriptionChecked.size >= 256) {
            descriptionChecked.clear()
            descriptionScores.clear()
        }
        return descriptionChecked.add(videoId)
    }

    fun publishDescription(videoId: String, description: String?) {
        if (videoId.isBlank()) return
        descriptionScores[videoId] = descriptionScore(description)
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
     * the track should be skipped/paused, or null if clean / still analyzing / skip cap reached.
     */
    fun evaluateForSkip(
        videoId: String,
        title: String,
        artist: String,
        album: String?,
        positionMs: Long,
        strict: Boolean = false,
    ): Verdict? {
        if (videoId.isBlank()) return null
        val now = SystemClock.elapsedRealtime()
        if (lastActionVideoId.get() == videoId && (now - lastActionAtMs.get()) < ACTION_DEBOUNCE_MS) {
            return null
        }
        if (consecutiveSkips.get() >= MAX_CONSECUTIVE_SKIPS) return null

        blockedTracks[videoId]?.let { return it }

        val meta = metadataScore(title, artist, album)
        if (meta >= METADATA_SCORE) {
            return Verdict(reason = "metadata", score = meta)
        }

        val desc = descriptionScores[videoId] ?: 0
        if (desc >= DESCRIPTION_SCORE) {
            return Verdict(reason = "description", score = desc)
        }

        val threshold = if (strict) AUDIO_SKIP_THRESHOLD_STRICT else AUDIO_SKIP_THRESHOLD_BALANCED
        if (currentTrackId.get() == videoId) {
            val audio = latestAudioScore.get()
            if (audio >= threshold) {
                return Verdict(reason = "rust-audio", score = audio)
            }
            if (positionMs > 12_000L && audio in 0 until threshold) {
                consecutiveSkips.set(0)
            }
        }
        return null
    }

    fun markBlocked(videoId: String, verdict: Verdict) {
        if (blockedTracks.size >= 256) {
            blockedTracks.clear()
        }
        blockedTracks[videoId] = verdict
        lastActionVideoId.set(videoId)
        lastActionAtMs.set(SystemClock.elapsedRealtime())
        consecutiveSkips.incrementAndGet()
    }
}

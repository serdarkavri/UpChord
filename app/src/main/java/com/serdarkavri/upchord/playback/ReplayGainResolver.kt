package com.serdarkavri.upchord.playback

import android.content.Context
import android.net.Uri
import com.serdarkavri.upchord.data.tags.ReplayGainTags
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Reads a local file's ReplayGain tag once and keeps the answer where the
 * audio thread can reach it.
 *
 * [cachedMb] is what `LoudnessProcessor`'s gain provider calls, on the audio
 * thread, so it must stay a plain map read: no file, no lock, no `Context`.
 * Everything that touches disk happens on the executor this owns.
 *
 * A file with no tag, an unreadable one, and a stream URL all end up in
 * [absent]: the first two cost one read for the session, and the last one is
 * refused before it is scheduled at all.
 */
class ReplayGainResolver(private val context: Context) {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "upchord-replaygain").apply { isDaemon = true }
    }

    /** mediaId -> normalization gain in millibels, already clamped. */
    private val gains = ConcurrentHashMap<String, Int>()

    private val absent = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** Null when the file has not been read yet, or carries no usable figure. */
    fun cachedMb(mediaId: String): Int? = gains[mediaId]

    fun request(mediaId: String?, uri: Uri?) {
        val id = mediaId?.takeIf { it.isNotBlank() } ?: return
        val source = uri ?: return
        if (source.scheme != "content" && source.scheme != "file") return
        if (gains.containsKey(id) || id in absent) return
        if (!inFlight.add(id)) return
        executor.execute {
            try {
                val gain = runCatching {
                    context.contentResolver.openInputStream(source)?.use { ReplayGainTags.read(it) }
                }.getOrNull()?.gainDb
                val millibels = gain?.let(::normalizationMillibels)
                if (millibels != null) {
                    gains[id] = millibels
                } else {
                    absent.add(id)
                }
            } finally {
                inFlight.remove(id)
            }
        }
    }

    fun shutdown() {
        executor.shutdownNow()
        gains.clear()
        absent.clear()
        inFlight.clear()
    }

    companion object {
        /**
         * Bounds inherited from the YouTube normalization figure, so a local
         * and a streamed track can never be corrected by different amounts for
         * the same loudness.
         */
        const val MIN_GAIN_MB = -1_500
        const val MAX_GAIN_MB = 300

        /** ReplayGain is the gain to apply; millibels are what the limiter stage speaks. */
        fun normalizationMillibels(gainDb: Float): Int =
            (gainDb * 100f).roundToInt().coerceIn(MIN_GAIN_MB, MAX_GAIN_MB)
    }
}

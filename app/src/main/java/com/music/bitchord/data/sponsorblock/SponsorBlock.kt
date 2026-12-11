package com.music.bitchord.data.sponsorblock

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.settings.AppSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** One skip segment of a video, in the player's own milliseconds. */
@Serializable
data class SponsorBlockSegment(
    val startMs: Long,
    val endMs: Long,
    val category: String,
)

/**
 * SponsorBlock skip segments, fetched from the community API and cached on disk.
 *
 * The browser extension's job, done for the player: when [skipTargetAt] reports
 * that the playhead stands in a flagged segment, the caller seeks past its end.
 * The cache outlives the process — six minutes is the API's own guidance — and
 * a video can be whitelisted, which turns skipping off for that upload alone.
 */
object SponsorBlock {

    private const val API_URL = "https://sponsor.ajay.app/api/skipSegments"
    private const val CACHE_TTL_MS = 6 * 60 * 1_000L
    private const val MAX_CACHE_ENTRIES = 500
    private const val CACHE_FILE = "sponsor_block.json"
    private const val PREFS_FILE = "sponsor_block"
    private const val KEY_WHITELIST = "whitelist"

    /** What the extension skips by default, minus the categories nobody asked for here. */
    private val categories = listOf(
        "sponsor",
        "selfpromo",
        "interaction",
        "intro",
        "outro",
        "preview",
        "music_offtopic",
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient(OkHttp)
    private val lock = Mutex()

    private var prefs: SharedPreferences? = null
    private var file: File? = null
    private var cache: MutableMap<String, CacheEntry>? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        file = File(context.filesDir, CACHE_FILE)
    }

    /** Whether skipping is off for [videoId] alone. */
    fun isWhitelisted(videoId: String): Boolean =
        prefs?.getStringSet(KEY_WHITELIST, emptySet())?.contains(videoId) == true

    fun setWhitelisted(videoId: String, whitelisted: Boolean) {
        val stored = prefs ?: return
        val current = stored.getStringSet(KEY_WHITELIST, emptySet())?.toMutableSet() ?: return
        if (whitelisted) current += videoId else current -= videoId
        stored.edit().putStringSet(KEY_WHITELIST, current).apply()
    }

    /**
     * The end of the segment [positionMs] falls in, or null when it falls in
     * none — or when skipping is off.
     */
    suspend fun skipTargetAt(videoId: String, positionMs: Long): Long? {
        if (!AppSettings.sponsorBlockEnabled.value || isWhitelisted(videoId)) return null
        val segments = segmentsFor(videoId)
        return segments.firstOrNull { positionMs >= it.startMs && positionMs < it.endMs }?.endMs
    }

    /** [videoId]'s segments, from the fresh cache or the API. */
    suspend fun segmentsFor(videoId: String): List<SponsorBlockSegment> = lock.withLock {
        val now = System.currentTimeMillis()
        val cached = cache().get(videoId)
        if (cached != null && now - cached.updatedAt < CACHE_TTL_MS) return@withLock cached.segments
        val fetched = try {
            fetch(videoId)
        } catch (_: Exception) {
            // A failed fetch falls back to whatever was cached, as stale as it
            // may be: the alternative is skipping nothing at all.
            return@withLock cached?.segments.orEmpty()
        }
        val entries = cache()
        entries[videoId] = CacheEntry(fetched, now)
        if (entries.size > MAX_CACHE_ENTRIES) {
            entries.entries
                .sortedBy { it.value.updatedAt }
                .take(entries.size - MAX_CACHE_ENTRIES)
                .forEach { entries.remove(it.key) }
        }
        persist(entries)
        fetched
    }

    private suspend fun fetch(videoId: String): List<SponsorBlockSegment> = withContext(Dispatchers.IO) {
        val response = http.get(API_URL) {
            parameter("videoID", videoId)
            parameter("categories", json.encodeToString(categories))
        }
        if (!response.status.isSuccess()) return@withContext emptyList()
        json.decodeFromString<List<RawEntry>>(response.bodyAsText())
            .flatMap { it.segments }
            .mapNotNull { raw ->
                if (raw.segment.size != 2) return@mapNotNull null
                val startMs = (raw.segment[0] * 1_000).toLong()
                val endMs = (raw.segment[1] * 1_000).toLong()
                if (endMs - startMs < 1_000L) null else SponsorBlockSegment(startMs, endMs, raw.category)
            }
    }

    private suspend fun cache(): MutableMap<String, CacheEntry> {
        cache?.let { return it }
        val loaded: Map<String, CacheEntry> = withContext(Dispatchers.IO) {
            val stored = file?.takeIf { it.exists() } ?: return@withContext emptyMap()
            runCatching { json.decodeFromString<Map<String, CacheEntry>>(stored.readText()) }.getOrDefault(emptyMap())
        }
        val entries = HashMap(loaded)
        cache = entries
        return entries
    }

    private suspend fun persist(entries: Map<String, CacheEntry>) {
        withContext(Dispatchers.IO) {
            val target = file ?: return@withContext
            runCatching {
                val temp = File(target.parentFile, "${target.name}.tmp")
                temp.writeText(json.encodeToString(entries))
                if (!temp.renameTo(target)) temp.delete()
            }
        }
    }

    @Serializable
    private data class CacheEntry(
        val segments: List<SponsorBlockSegment>,
        val updatedAt: Long,
    )

    @Serializable
    private data class RawEntry(
        @SerialName("segments") val segments: List<RawSegment> = emptyList(),
    )

    @Serializable
    private data class RawSegment(
        @SerialName("category") val category: String = "",
        /** `[start, end]`, in seconds. */
        @SerialName("segment") val segment: List<Double> = emptyList(),
    )
}

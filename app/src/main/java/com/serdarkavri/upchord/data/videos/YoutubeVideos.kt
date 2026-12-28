package com.serdarkavri.upchord.data.videos

import android.util.Log
import com.serdarkavri.upchord.data.ContentFilter
import com.serdarkavri.upchord.data.Http
import com.serdarkavri.upchord.data.SearchRanking
import com.serdarkavri.upchord.data.innertube.Innertube
import com.serdarkavri.upchord.data.model.PlaybackSourceType
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale

/**
 * Every kind of video on YouTube, for the Videos tab.
 *
 * YouTube Music's own search can only be narrowed to music videos, so this asks
 * youtube.com's search for plain videos instead. It is an anonymous request: no
 * account, no cookie of the user's own. The homepage and trending feeds come
 * back empty without one, which is why the tab is built on search — a handful
 * of ready-made queries stand in for a feed.
 *
 * A result is turned into a [Song] with [Song.isVideo] set and plays through
 * the same path as any other video: the player resolves the stream from the
 * video id alone.
 */
object YoutubeVideos {

    private const val TAG = "YoutubeVideos"
    private const val SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
    private const val BROWSE_URL = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false"

    /**
     * The web client's version. YouTube answers older ones for a long while, so
     * this is not kept current; it only has to look like a browser.
     */
    private const val CLIENT_VERSION = "2.20251201.01.00"

    /**
     * Search's "Type: Video" filter, which leaves out channels, playlists and
     * movies, so every row of the answer is something that plays.
     */
    private const val VIDEOS_ONLY = "EgIQAQ=="

    /** Search's "Type: Channel" filter for matching YouTube creator channels. */
    private const val CHANNELS_ONLY = "EgIQAg=="

    /** YouTube WEB browse params selecting a channel's Videos tab. */
    private const val CHANNEL_VIDEOS_TAB_PARAMS = "EgZ2aWRlb3PyBgQKAjoA"

    /** Browse id prefix routing a DetailPage to a full YouTube channel videos feed. */
    const val CHANNEL_PAGE_PREFIX = "ytchannel:"

    private val JSON_TYPE = "application/json".toMediaType()

    /**
     * The queue source id of a list played from the Videos tab, carried on
     * every row of it through [Song.playbackSourceId].
     */
    const val QUEUE_SOURCE_ID = "videos"

    /**
     * Whether [song] was queued from the Videos tab.
     *
     * Such a video is an ordinary YouTube upload, not a music video standing
     * for a song: there is no catalogue track to look for and no better source
     * to race for it, so it plays straight from YouTube and shows its picture
     * whatever "Prefer music-only version" says.
     */
    fun isFromVideosTab(song: Song): Boolean =
        song.isVideo &&
            song.playbackSourceType == PlaybackSourceType.SEARCH &&
            song.playbackSourceId == QUEUE_SOURCE_ID

    /** One page of results and where the next one starts, or null at the end. */
    data class Page(val videos: List<Song>, val continuation: String?)

    /** A YouTube creator channel matched by a Videos-tab search. */
    data class ChannelHit(
        val channelId: String,
        val name: String,
        val avatarUrl: String?,
        val subscriberCount: String?,
    )

    /** A YouTube channel's metadata and uploaded videos page. */
    data class ChannelPage(
        val channelId: String,
        val name: String?,
        val avatarUrl: String?,
        val subscriberCount: String?,
        val description: String?,
        val videos: List<Song>,
        val continuation: String?,
    )

    /**
     * The first page for [query], or the page [continuation] points to. A
     * continuation stands in for the query, so [query] is ignored with one.
     */
    suspend fun search(query: String, continuation: String? = null): Result<Page> =
        withContext(Dispatchers.IO) {
            runCatching {
                val locale = Locale.getDefault()
                val region = AppSettings.contentCountryCode.value
                    .trim()
                    .uppercase(Locale.ROOT)
                    .takeIf { it.length == 2 }
                    ?: locale.country.takeIf { it.isNotBlank() }
                val preferredLang = Innertube.currentAudioLanguage
                val langTag = preferredLang.takeIf { it.isNotBlank() }
                    ?: locale.toLanguageTag().takeUnless { it == "und" }
                    ?: "en"
                val body = requestBody(query, continuation, locale, region, langTag).toString()
                val request = Request.Builder()
                    .url(SEARCH_URL)
                    .header("Origin", "https://www.youtube.com")
                    .header("Accept-Language", "$langTag;q=0.9,en;q=0.5")
                    // Without it a request from the EU is sent to a consent
                    // page instead of the results.
                    .header("Cookie", "SOCS=CAI")
                    .post(body.toRequestBody(JSON_TYPE))
                    .build()
                Http.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                    val page = parse(response.body?.string().orEmpty())
                    if (continuation == null && query.isNotBlank()) {
                        page.copy(videos = SearchRanking.rankVideos(query, page.videos))
                    } else {
                        page
                    }
                }
            }.onFailure {
                // A search that was dropped for a newer one is not a failure.
                if (it is CancellationException) throw it
                Log.w(TAG, "video search failed: ${it.message}")
            }
        }

    /**
     * Fetches and interleaves results for a custom user category made up of one or more topics.
     */
    suspend fun searchTopics(topics: List<String>): Result<Page> = withContext(Dispatchers.IO) {
        val cleaned = topics.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(4)
        if (cleaned.isEmpty()) return@withContext Result.success(Page(emptyList(), null))
        if (cleaned.size == 1) return@withContext search(cleaned.first())
        val pages = cleaned.mapNotNull { topic -> search(topic).getOrNull() }
        if (pages.isEmpty()) return@withContext Result.failure(java.io.IOException("No results"))
        val merged = ArrayList<Song>()
        val seen = HashSet<String>()
        val maxLen = pages.maxOf { it.videos.size }
        for (i in 0 until maxLen) {
            for (p in pages) {
                val item = p.videos.getOrNull(i) ?: continue
                if (seen.add(item.videoId)) merged.add(item)
            }
        }
        Result.success(Page(merged, pages.firstOrNull()?.continuation))
    }

    internal fun requestBody(
        query: String,
        continuation: String?,
        locale: Locale,
        regionOverride: String? = null,
        languageOverride: String? = null,
    ): JsonObject =
        buildJsonObject {
            put("context", buildJsonObject {
                put("client", buildJsonObject {
                    put("clientName", "WEB")
                    put("clientVersion", CLIENT_VERSION)
                    put("hl", languageOverride?.takeIf { it.isNotBlank() } ?: locale.toLanguageTag().takeUnless { it == "und" } ?: "en")
                    val gl = regionOverride?.takeIf { it.isNotBlank() } ?: locale.country
                    if (gl.isNotBlank()) put("gl", gl)
                })
            })
            if (continuation != null) {
                put("continuation", continuation)
            } else {
                put("query", query)
                put("params", VIDEOS_ONLY)
            }
        }

    /**
     * The videos in a search answer, in the order YouTube ranked them, and the
     * token for the page after it.
     *
     * The answer wraps its rows differently for a first page and for a
     * continuation, so instead of following either path this collects every
     * `videoRenderer` wherever it sits. Rows without a length are live streams
     * and premieres: they have no stream to play yet or no end to reach, so
     * they are left out, as is anything with no id or title.
     */
    internal fun parse(body: String): Page {
        val root = Json.parseToJsonElement(body)
        val videos = ArrayList<Song>()
        var continuation: String? = null
        val seen = HashSet<String>()

        fun visit(element: JsonElement) {
            when (element) {
                is JsonObject -> for ((key, value) in element) {
                    when (key) {
                        "videoRenderer" -> (value as? JsonObject)?.let(::song)?.let { song ->
                            if (seen.add(song.videoId)) videos.add(song)
                        }
                        "continuationItemRenderer" -> if (continuation == null) {
                            continuation = value.jsonObject["continuationEndpoint"]
                                ?.jsonObject?.get("continuationCommand")
                                ?.jsonObject?.get("token")
                                ?.jsonPrimitive?.contentOrNull
                        }
                        else -> visit(value)
                    }
                }
                is JsonArray -> element.forEach(::visit)
                else -> Unit
            }
        }
        visit(root)
        return Page(videos, continuation)
    }

    /** Searches YouTube (Type: Channel) for the best matching creator channel. */
    suspend fun findChannel(query: String): Result<ChannelHit?> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@runCatching null
            val locale = Locale.getDefault()
            val region = AppSettings.contentCountryCode.value
                .trim()
                .uppercase(Locale.ROOT)
                .takeIf { it.length == 2 }
                ?: locale.country.takeIf { it.isNotBlank() }
            val preferredLang = Innertube.currentAudioLanguage
            val langTag = preferredLang.takeIf { it.isNotBlank() }
                ?: locale.toLanguageTag().takeUnless { it == "und" }
                ?: "en"
            val body = buildJsonObject {
                put("context", buildJsonObject {
                    put("client", buildJsonObject {
                        put("clientName", "WEB")
                        put("clientVersion", CLIENT_VERSION)
                        put("hl", langTag)
                        if (!region.isNullOrBlank()) put("gl", region)
                    })
                })
                put("query", trimmed)
                put("params", CHANNELS_ONLY)
            }.toString()
            val request = Request.Builder()
                .url(SEARCH_URL)
                .header("Origin", "https://www.youtube.com")
                .header("Accept-Language", "$langTag;q=0.9,en;q=0.5")
                .header("Cookie", "SOCS=CAI")
                .post(body.toRequestBody(JSON_TYPE))
                .build()
            Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                parseFirstChannel(response.body?.string().orEmpty())
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "channel search failed: ${it.message}")
        }
    }

    /** Resolves a channel name to its YouTube `UC...` channel id, or null. */
    suspend fun findChannelId(name: String): Result<String?> = findChannel(name).map { it?.channelId }

    /**
     * Fetches a YouTube channel's uploaded videos feed (not its YouTube Music
     * artist catalogue) so creator channels show all of their videos.
     */
    suspend fun fetchChannelVideos(channelId: String, continuation: String? = null): Result<ChannelPage> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanId = channelId.removePrefix(CHANNEL_PAGE_PREFIX).trim()
                val locale = Locale.getDefault()
                val region = AppSettings.contentCountryCode.value
                    .trim()
                    .uppercase(Locale.ROOT)
                    .takeIf { it.length == 2 }
                    ?: locale.country.takeIf { it.isNotBlank() }
                val preferredLang = Innertube.currentAudioLanguage
                val langTag = preferredLang.takeIf { it.isNotBlank() }
                    ?: locale.toLanguageTag().takeUnless { it == "und" }
                    ?: "en"
                val body = buildJsonObject {
                    put("context", buildJsonObject {
                        put("client", buildJsonObject {
                            put("clientName", "WEB")
                            put("clientVersion", CLIENT_VERSION)
                            put("hl", langTag)
                            if (!region.isNullOrBlank()) put("gl", region)
                        })
                    })
                    if (continuation != null) {
                        put("continuation", continuation)
                    } else {
                        put("browseId", cleanId)
                        put("params", CHANNEL_VIDEOS_TAB_PARAMS)
                    }
                }.toString()
                val request = Request.Builder()
                    .url(BROWSE_URL)
                    .header("Origin", "https://www.youtube.com")
                    .header("Accept-Language", "$langTag;q=0.9,en;q=0.5")
                    .header("Cookie", "SOCS=CAI")
                    .post(body.toRequestBody(JSON_TYPE))
                    .build()
                Http.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                    parseChannelPage(cleanId, response.body?.string().orEmpty())
                }
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "channel videos fetch failed: ${it.message}")
            }
        }

    internal fun parseFirstChannel(body: String): ChannelHit? {
        if (body.isBlank()) return null
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() ?: return null
        var hit: ChannelHit? = null
        fun visit(el: JsonElement) {
            if (hit != null) return
            when (el) {
                is JsonObject -> for ((k, v) in el) {
                    if (k == "channelRenderer" && v is JsonObject) {
                        val id = v["channelId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("UC") }
                        val title = text(v["title"])?.takeIf { it.isNotBlank() }
                        if (id != null && title != null) {
                            val thumbs = v["thumbnail"]?.jsonObject?.get("thumbnails")?.jsonArray
                            val rawAvatar = thumbs?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                            val avatar = rawAvatar?.let { if (it.startsWith("//")) "https:$it" else it }
                            val sub = text(v["subscriberCountText"]) ?: text(v["videoCountText"])
                            hit = ChannelHit(channelId = id, name = title, avatarUrl = avatar, subscriberCount = sub)
                            return
                        }
                    } else {
                        visit(v)
                    }
                }
                is JsonArray -> el.forEach(::visit)
                else -> Unit
            }
        }
        visit(root)
        return hit
    }

    internal fun parseChannelPage(channelId: String, body: String): ChannelPage {
        val root = Json.parseToJsonElement(body)
        var channelName: String? = null
        var avatarUrl: String? = null
        var subscriberCount: String? = null
        var description: String? = null
        val videos = ArrayList<Song>()
        val seen = HashSet<String>()
        var continuation: String? = null

        fun normalizeUrl(u: String?): String? =
            u?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.startsWith("//")) "https:$it" else it }

        // First pass: extract channel metadata (title, avatar, description, subscriber count).
        fun visitMeta(el: JsonElement) {
            when (el) {
                is JsonObject -> for ((k, v) in el) {
                    when (k) {
                        "channelMetadataRenderer" -> (v as? JsonObject)?.let { meta ->
                            if (channelName == null) channelName = meta["title"]?.jsonPrimitive?.contentOrNull
                            if (description == null) description = meta["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            if (avatarUrl == null) {
                                val thumbs = meta["avatar"]?.jsonObject?.get("thumbnails")?.jsonArray
                                avatarUrl = normalizeUrl(thumbs?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull)
                            }
                        }
                        "c4TabbedHeaderRenderer" -> (v as? JsonObject)?.let { hdr ->
                            if (channelName == null) channelName = hdr["title"]?.jsonPrimitive?.contentOrNull
                            if (subscriberCount == null) subscriberCount = text(hdr["subscriberCountText"])
                            if (avatarUrl == null) {
                                val thumbs = hdr["avatar"]?.jsonObject?.get("thumbnails")?.jsonArray
                                avatarUrl = normalizeUrl(thumbs?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull)
                            }
                        }
                        "pageHeaderRenderer" -> (v as? JsonObject)?.let { hdr ->
                            if (channelName == null) channelName = hdr["pageTitle"]?.jsonPrimitive?.contentOrNull
                            visitMeta(v)
                        }
                        "contentMetadataViewModel" -> (v as? JsonObject)?.let { vm ->
                            if (subscriberCount == null) {
                                val rows = vm["metadataRows"] as? JsonArray
                                rows?.forEach { row ->
                                    val parts = (row as? JsonObject)?.get("metadataParts") as? JsonArray
                                    parts?.forEach { part ->
                                        val txt = (part as? JsonObject)?.get("text")
                                            ?.let { it as? JsonObject }
                                            ?.get("content")?.jsonPrimitive?.contentOrNull
                                        if (subscriberCount == null && !txt.isNullOrBlank() &&
                                            !txt.startsWith("@") && txt.any { it.isDigit() }
                                        ) {
                                            subscriberCount = txt
                                        }
                                    }
                                }
                            }
                        }
                        else -> visitMeta(v)
                    }
                }
                is JsonArray -> el.forEach(::visitMeta)
                else -> Unit
            }
        }
        visitMeta(root)

        // Second pass: collect all channel videos (richItemRenderer.videoRenderer / gridVideoRenderer) & continuation.
        fun visitVideos(el: JsonElement) {
            when (el) {
                is JsonObject -> for ((k, v) in el) {
                    when (k) {
                        "videoRenderer", "gridVideoRenderer" -> (v as? JsonObject)?.let { r ->
                            song(r, fallbackArtist = channelName, fallbackArtistId = channelId)?.let { s ->
                                if (seen.add(s.videoId)) videos.add(s)
                            }
                        }
                        "continuationItemRenderer" -> if (continuation == null) {
                            continuation = (v as? JsonObject)?.get("continuationEndpoint")
                                ?.let { it as? JsonObject }?.get("continuationCommand")
                                ?.let { it as? JsonObject }?.get("token")
                                ?.jsonPrimitive?.contentOrNull
                        }
                        else -> visitVideos(v)
                    }
                }
                is JsonArray -> el.forEach(::visitVideos)
                else -> Unit
            }
        }
        visitVideos(root)

        return ChannelPage(
            channelId = channelId,
            name = channelName,
            avatarUrl = avatarUrl,
            subscriberCount = subscriberCount,
            description = description,
            videos = videos,
            continuation = continuation,
        )
    }

    private fun song(
        renderer: JsonObject,
        fallbackArtist: String? = null,
        fallbackArtistId: String? = null,
    ): Song? {
        val id = renderer["videoId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val title = text(renderer["title"])?.takeIf { it.isNotBlank() } ?: return null
        val length = text(renderer["lengthText"]) ?: overlayDuration(renderer) ?: return null
        val thumbnails = renderer["thumbnail"]?.jsonObject?.get("thumbnails")?.jsonArray
        val rawThumb = thumbnails?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        val normalizedThumb = rawThumb?.let { if (it.startsWith("//")) "https:$it" else it }
            ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        return Song(
            videoId = id,
            title = title,
            artist = text(renderer["ownerText"]) ?: text(renderer["longBylineText"]) ?: fallbackArtist.orEmpty(),
            artistId = extractChannelId(renderer) ?: fallbackArtistId,
            // The largest one the row offers; a video's own frame, so it is 16:9.
            thumbnailUrl = normalizedThumb,
            durationText = length,
            isVideo = true,
        )
    }

    private fun extractChannelId(renderer: JsonObject): String? {
        fun fromTextObj(el: JsonElement?): String? {
            val runs = (el as? JsonObject)?.get("runs") as? JsonArray ?: return null
            for (run in runs) {
                val browseId = (run as? JsonObject)?.get("navigationEndpoint")
                    ?.let { it as? JsonObject }
                    ?.get("browseEndpoint")
                    ?.let { it as? JsonObject }
                    ?.get("browseId")
                    ?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("UC") }
                if (browseId != null) return browseId
            }
            return null
        }
        return fromTextObj(renderer["ownerText"]) ?: fromTextObj(renderer["longBylineText"])
    }

    private fun overlayDuration(renderer: JsonObject): String? {
        val overlays = renderer["thumbnailOverlays"] as? JsonArray ?: return null
        for (item in overlays) {
            val ts = (item as? JsonObject)?.get("thumbnailOverlayTimeStatusRenderer") as? JsonObject ?: continue
            val style = ts["style"]?.jsonPrimitive?.contentOrNull
            if (style.equals("LIVE", ignoreCase = true) || style.equals("UPCOMING", ignoreCase = true)) {
                return null
            }
            val label = text(ts["text"])?.takeIf { it.any(Char::isDigit) }
            if (label != null) return label
        }
        return null
    }

    /** A YouTube text object, which is either one string or a list of runs. */
    private fun text(element: JsonElement?): String? {
        val obj = element as? JsonObject ?: return null
        obj["simpleText"]?.jsonPrimitive?.contentOrNull?.let { return it }
        val runs = obj["runs"] as? JsonArray ?: return null
        return runs.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            .ifEmpty { null }
    }
}

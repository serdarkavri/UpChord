package com.serdarkavri.upchord.data

import android.content.Context
import android.content.SharedPreferences
import com.serdarkavri.upchord.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The songs and videos the listener saved to look at again: the Library's
 * Saved folder. Nothing is downloaded; a record is only what is needed to draw
 * the row and play the track, so a saved item costs a few hundred bytes.
 *
 * In memory as a [StateFlow], on disk as one JSON document written off the main
 * thread. The newest save is first.
 */
object SavedSongs {
    /** Under `local:` like the other device folders, in a segment of its own. */
    const val BROWSE_ID = "local:saved"

    private const val PREF_NAME = "upchord_saved_songs"
    private const val KEY_SONGS = "songs_json"

    private lateinit var prefs: SharedPreferences
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val _songs = MutableStateFlow<List<Song>>(emptyList())
    val songs: StateFlow<List<Song>> = _songs.asStateFlow()

    private val _ids = MutableStateFlow<Set<String>>(emptySet())

    /** The saved [Song.videoId]s, for a bookmark to be drawn without a scan. */
    val ids: StateFlow<Set<String>> = _ids.asStateFlow()

    fun init(context: Context) {
        if (this::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        publish(read(prefs.getString(KEY_SONGS, null)))
    }

    fun isSaved(videoId: String): Boolean = videoId in _ids.value

    /** Saves [song] when it is not saved yet, removes it when it is. Returns whether it is saved now. */
    fun toggle(song: Song): Boolean = synchronized(lock) {
        val current = _songs.value
        val saved = current.none { it.videoId == song.videoId }
        publish(if (saved) listOf(song) + current else current.filterNot { it.videoId == song.videoId })
        persist()
        saved
    }

    fun remove(videoId: String) = synchronized(lock) {
        publish(_songs.value.filterNot { it.videoId == videoId })
        persist()
    }

    private fun publish(songs: List<Song>) {
        _songs.value = songs
        _ids.value = songs.mapTo(HashSet()) { it.videoId }
    }

    private fun persist() {
        if (!this::prefs.isInitialized) return
        val json = write(_songs.value)
        io.launch { prefs.edit().putString(KEY_SONGS, json).apply() }
    }

    internal fun write(songs: List<Song>): String {
        val array = JSONArray()
        for (song in songs) {
            array.put(
                JSONObject()
                    .put("id", song.videoId)
                    .put("title", song.title)
                    .put("artist", song.artist)
                    .put("thumb", song.thumbnailUrl ?: JSONObject.NULL)
                    .put("duration", song.durationText ?: JSONObject.NULL)
                    .put("artistId", song.artistId ?: JSONObject.NULL)
                    .put("albumId", song.albumId ?: JSONObject.NULL)
                    .put("albumName", song.albumName ?: JSONObject.NULL)
                    .put("video", song.isVideo),
            )
        }
        return array.toString()
    }

    internal fun read(json: String?): List<Song> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id").ifEmpty { return@mapNotNull null }
                Song(
                    videoId = id,
                    title = item.optString("title"),
                    artist = item.optString("artist"),
                    thumbnailUrl = item.optStringOrNull("thumb"),
                    durationText = item.optStringOrNull("duration"),
                    artistId = item.optStringOrNull("artistId"),
                    albumId = item.optStringOrNull("albumId"),
                    albumName = item.optStringOrNull("albumName"),
                    isVideo = item.optBoolean("video", false),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun JSONObject.optStringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name).ifEmpty { null }
}

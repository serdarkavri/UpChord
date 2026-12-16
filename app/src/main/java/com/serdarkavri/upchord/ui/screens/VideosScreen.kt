package com.serdarkavri.upchord.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.SongInfoRepository
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.data.model.UiState
import com.serdarkavri.upchord.data.model.playingRowMatcher
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.data.videos.YoutubeVideos
import com.serdarkavri.upchord.playback.audio.AiSongGuard
import com.serdarkavri.upchord.ui.components.MessageState
import com.serdarkavri.upchord.ui.components.ROW_DIVIDER_INSET
import com.serdarkavri.upchord.ui.components.SongRow
import com.serdarkavri.upchord.ui.components.songListSkeleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * What the Videos tab is showing and how to get more of it.
 *
 * Held above the screen, at the top of the app, so leaving for another tab and
 * coming back finds the same list at the same place instead of searching
 * again. It is not saved across the process: a list of search results is not
 * worth restoring.
 */
@Stable
class VideosState(private val scope: CoroutineScope) {

    /** What is typed in the search field. */
    var field by mutableStateOf("")

    /** The query behind [list], or null before the first one has been made. */
    var shown by mutableStateOf<String?>(null)
        private set

    /** An empty success is "no results"; an error is a failed request. */
    var list by mutableStateOf<UiState<List<Song>>>(UiState.Loading)
        private set

    /** Whether the next page is being fetched, for the spinner at the foot. */
    var loadingMore by mutableStateOf(false)
        private set

    private var continuation: String? = null
    private var moreFailed = false
    private var job: Job? = null
    private var aiVerifyJob: Job? = null

    /**
     * Replaces the list with the results for [query]. A search in flight is
     * dropped rather than allowed to land on top of this one.
     */
    fun open(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        job?.cancel()
        aiVerifyJob?.cancel()
        shown = trimmed
        list = UiState.Loading
        loadingMore = false
        continuation = null
        moreFailed = false
        job = scope.launch {
            YoutubeVideos.search(trimmed).fold(
                onSuccess = { page ->
                    continuation = page.continuation
                    val filtered = page.videos.filterNot(AiSongGuard::shouldHideFromDiscovery)
                    list = UiState.Success(filtered)
                    verifySuspiciousVideos(trimmed, filtered)
                },
                onFailure = { list = UiState.Error(it.message.orEmpty()) },
            )
        }
    }

    /** Searches again for the same query, after a failure. */
    fun retry() {
        shown?.let(::open)
    }

    /**
     * Appends the next page, if there is one and nothing else is loading. A
     * page that fails is not asked for again until the list is replaced, or
     * every frame of a scroll would repeat the request.
     */
    fun loadMore() {
        val token = continuation ?: return
        val current = (list as? UiState.Success)?.data ?: return
        if (loadingMore || moreFailed) return
        loadingMore = true
        val query = shown
        job = scope.launch {
            YoutubeVideos.search("", token).fold(
                onSuccess = { page ->
                    // The list may have been replaced while this was out.
                    if (shown != query) return@fold
                    continuation = page.continuation
                    val known = current.mapTo(HashSet()) { it.videoId }
                    val added = page.videos
                        .filter { known.add(it.videoId) }
                        .filterNot(AiSongGuard::shouldHideFromDiscovery)
                    list = UiState.Success(current + added)
                    if (query != null) verifySuspiciousVideos(query, added)
                },
                onFailure = { moreFailed = true },
            )
            loadingMore = false
        }
    }

    private fun verifySuspiciousVideos(query: String, videos: List<Song>) {
        if (!AppSettings.rustAiBlockEnabled.value) return
        val strict = AppSettings.rustAiBlockStrict.value
        val candidates = videos.filter { song ->
            AiSongGuard.isSuspiciousCoverCandidate(song.title, song.artist) || strict
        }.take(6)
        if (candidates.isEmpty()) return

        aiVerifyJob?.cancel()
        aiVerifyJob = scope.launch {
            val gate = Semaphore(3)
            val flagged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            coroutineScope {
                for (song in candidates) {
                    launch {
                        gate.withPermit {
                            val signals = SongInfoRepository.fetchAiSignals(song.videoId)
                            if (AiSongGuard.evaluateWatchSignals(song.videoId, signals) != null) {
                                flagged.add(song.videoId)
                            }
                        }
                    }
                }
            }
            if (flagged.isEmpty() || shown != query) return@launch
            val current = (list as? UiState.Success)?.data ?: return@launch
            val cleaned = current.filterNot { it.videoId in flagged || AiSongGuard.shouldHideFromDiscovery(it) }
            if (cleaned.size != current.size) {
                list = UiState.Success(cleaned)
            }
        }
    }
}

/**
 * Videos from all of YouTube, with a row of subjects to start from and a
 * search field up in the bar to go anywhere else.
 *
 * Rows are the app's own [SongRow] with 16:9 pictures, so a video can be
 * queued, saved, hidden and shared like anything else in the app. Tapping one
 * plays it with the rest of the list behind it, which makes the list a feed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideosScreen(
    state: VideosState,
    listState: LazyListState,
    onSongClick: (List<Song>, Int) -> Unit,
    onSongLongPress: (Song) -> Unit,
    onSongSwipe: (Song) -> Unit,
    contentPadding: PaddingValues,
    currentSong: Song? = null,
    isPlaying: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // A subject's name is also what it searches for, so it reads in the
    // listener's language and finds videos in it.
    val subjects = listOf(
        stringResource(R.string.videos_trending),
        stringResource(R.string.videos_music),
        stringResource(R.string.videos_gaming),
        stringResource(R.string.videos_news),
        stringResource(R.string.videos_sports),
        stringResource(R.string.videos_podcasts),
    )
    LaunchedEffect(Unit) {
        if (state.shown == null) state.open(subjects.first())
    }

    val list = state.list
    val videos = (list as? UiState.Success)?.data
    val nearEnd by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - LOAD_MORE_AHEAD
        }
    }
    LaunchedEffect(nearEnd, videos?.size) {
        if (nearEnd && videos?.isNotEmpty() == true) state.loadMore()
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item(key = "videos:subjects") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(bottom = 8.dp),
            ) {
                items(subjects) { subject ->
                    FilterChip(
                        // Typing a search of one's own deselects the subject.
                        selected = state.field.isEmpty() && state.shown == subject,
                        onClick = {
                            state.field = ""
                            state.open(subject)
                        },
                        label = { Text(subject) },
                    )
                }
            }
        }

        when (list) {
            is UiState.Loading -> songListSkeleton(count = 10, keyPrefix = "skeleton:videos")

            is UiState.Error -> item(key = "videos:message") {
                MessageState(
                    message = stringResource(R.string.couldnt_load_tracks),
                    actionLabel = stringResource(R.string.try_again),
                    onAction = state::retry,
                )
            }

            is UiState.Success -> {
                val rows = list.data
                if (rows.isEmpty()) {
                    item(key = "videos:empty") {
                        MessageState(message = stringResource(R.string.no_results))
                    }
                } else {
                    val isCurrentRow = playingRowMatcher(rows, currentSong)
                    // Keyed on the position as well as the id: the list is
                    // deduplicated on the id, but a key that could ever repeat
                    // is one bad answer from a crash.
                    items(
                        count = rows.size,
                        key = { "${rows[it].videoId}:$it" },
                    ) { index ->
                        val song = rows[index]
                        SongRow(
                            song = song,
                            onClick = { onSongClick(rows, index) },
                            onLongPress = { onSongLongPress(song) },
                            onSwipeToQueue = { onSongSwipe(song) },
                            isCurrent = isCurrentRow(song),
                            isPlaying = isCurrentRow(song) && isPlaying,
                            searchPlayingStyle = true,
                        )
                        if (index < rows.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = ROW_DIVIDER_INSET),
                                thickness = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                        }
                    }
                    if (state.loadingMore) {
                        item(key = "videos:more") {
                            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** How many rows from the end of the list the next page is asked for. */
private const val LOAD_MORE_AHEAD = 6

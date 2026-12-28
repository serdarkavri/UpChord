package com.serdarkavri.upchord.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import coil3.compose.AsyncImage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.serdarkavri.upchord.data.ContentFilter
import com.serdarkavri.upchord.data.CustomVideoCategory
import java.util.UUID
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

    /** The query or custom category key behind [list], or null before the first one has been made. */
    var shown by mutableStateOf<String?>(null)
        private set

    /** Active custom category topics when a user-created category chip is selected. */
    var activeTopics by mutableStateOf<List<String>?>(null)
        private set

    /** An empty success is "no results"; an error is a failed request. */
    var list by mutableStateOf<UiState<List<Song>>>(UiState.Loading)
        private set

    /** Whether the next page is being fetched, for the spinner at the foot. */
    var loadingMore by mutableStateOf(false)
        private set

    /** Matching YouTube channel card shown at the top of user search results. */
    var matchedChannel by mutableStateOf<YoutubeVideos.ChannelHit?>(null)
        private set

    private var continuation: String? = null
    private var moreFailed = false
    private var job: Job? = null
    private var channelJob: Job? = null
    private var aiVerifyJob: Job? = null

    /**
     * Replaces the list with the results for [query]. A search in flight is
     * dropped rather than allowed to land on top of this one.
     */
    fun open(query: String, isUserSearch: Boolean = false) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        job?.cancel()
        channelJob?.cancel()
        aiVerifyJob?.cancel()
        shown = trimmed
        activeTopics = null
        matchedChannel = null
        list = UiState.Loading
        loadingMore = false
        continuation = null
        moreFailed = false
        if (isUserSearch) {
            channelJob = scope.launch {
                val hit = YoutubeVideos.findChannel(trimmed).getOrNull()
                if (shown == trimmed && hit != null) {
                    matchedChannel = hit
                }
            }
        }
        job = scope.launch {
            YoutubeVideos.search(trimmed).fold(
                onSuccess = { page ->
                    continuation = page.continuation
                    // General YouTube video search must not run music-spam AiSongGuard,
                    // which otherwise false-positives tech/creator channels 1-2s after load.
                    val filtered = page.videos.filterNot { ContentFilter.shouldHideSong(it) }
                    list = UiState.Success(filtered)
                },
                onFailure = { list = UiState.Error(it.message.orEmpty()) },
            )
        }
    }

    /** Opens a user-created custom category backed by one or more selected topics. */
    fun openCustomCategory(category: CustomVideoCategory) {
        val key = "custom:${category.id}"
        job?.cancel()
        channelJob?.cancel()
        aiVerifyJob?.cancel()
        shown = key
        activeTopics = category.topics
        matchedChannel = null
        list = UiState.Loading
        loadingMore = false
        continuation = null
        moreFailed = false
        job = scope.launch {
            YoutubeVideos.searchTopics(category.topics).fold(
                onSuccess = { page ->
                    continuation = page.continuation
                    val filtered = page.videos.filterNot { ContentFilter.shouldHideSong(it) }
                    list = UiState.Success(filtered)
                },
                onFailure = { list = UiState.Error(it.message.orEmpty()) },
            )
        }
    }

    /** Searches again for the same query or custom category. */
    fun retry() {
        val topics = activeTopics
        val key = shown ?: return
        if (topics != null && key.startsWith("custom:")) {
            openCustomCategory(CustomVideoCategory(key.removePrefix("custom:"), key, topics))
        } else {
            open(key)
        }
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
                        .filterNot { ContentFilter.shouldHideSong(it) }
                    list = UiState.Success(current + added)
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
    onChannelClick: (channelId: String, name: String, avatarUrl: String?, subscriberCount: String?) -> Unit = { _, _, _, _ -> },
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
    val customCategories by AppSettings.customVideoCategories.collectAsStateWithLifecycle()
    val countryCode by AppSettings.contentCountryCode.collectAsStateWithLifecycle()
    val blockedKeywords by AppSettings.contentBlockedKeywords.collectAsStateWithLifecycle()
    val keywordFilterOn by AppSettings.contentKeywordFilterEnabled.collectAsStateWithLifecycle()
    var editingCategory by remember { mutableStateOf<CustomVideoCategory?>(null) }
    var showCreateCategory by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (state.shown == null) state.open(subjects.first())
    }
    var lastFilterSig by remember { mutableStateOf(Triple(countryCode, keywordFilterOn, blockedKeywords)) }
    LaunchedEffect(countryCode, keywordFilterOn, blockedKeywords) {
        val sig = Triple(countryCode, keywordFilterOn, blockedKeywords)
        if (sig != lastFilterSig) {
            lastFilterSig = sig
            if (state.shown != null) state.retry()
        }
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
                items(customCategories, key = { "custom:${it.id}" }) { cat ->
                    val selected = state.field.isEmpty() && state.shown == "custom:${cat.id}"
                    FilterChip(
                        selected = selected,
                        onClick = {
                            state.field = ""
                            state.openCustomCategory(cat)
                        },
                        label = { Text(cat.name) },
                        trailingIcon = {
                            IconButton(
                                onClick = { editingCategory = cat },
                                modifier = Modifier.size(18.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Tune,
                                    contentDescription = stringResource(R.string.videos_edit_category),
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        },
                    )
                }
                item(key = "videos:add_category") {
                    AssistChip(
                        onClick = { showCreateCategory = true },
                        label = { Text(stringResource(R.string.videos_add_category)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }
            }
        }

        val channel = state.matchedChannel
        if (channel != null && state.field.isNotBlank()) {
            item(key = "videos:channel:${channel.channelId}") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            onChannelClick(
                                channel.channelId,
                                channel.name,
                                channel.avatarUrl,
                                channel.subscriberCount,
                            )
                        },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (!channel.avatarUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = channel.avatarUrl,
                                contentDescription = channel.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.PlayCircleOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = channel.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append(stringResource(R.string.videos_channel))
                                    channel.subscriberCount?.takeIf { it.isNotBlank() }?.let {
                                        append(" • ")
                                        append(it)
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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

    if (showCreateCategory || editingCategory != null) {
        val target = editingCategory
        CustomVideoCategoryDialog(
            initial = target,
            onSave = { saved ->
                AppSettings.upsertCustomVideoCategory(saved)
                state.field = ""
                state.openCustomCategory(saved)
                showCreateCategory = false
                editingCategory = null
            },
            onDelete = target?.let { cat ->
                {
                    AppSettings.deleteCustomVideoCategory(cat.id)
                    if (state.shown == "custom:${cat.id}") {
                        state.open(subjects.first())
                    }
                    editingCategory = null
                }
            },
            onDismiss = {
                showCreateCategory = false
                editingCategory = null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun CustomVideoCategoryDialog(
    initial: CustomVideoCategory?,
    onSave: (CustomVideoCategory) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var selectedTopics by remember(initial) { mutableStateOf(initial?.topics.orEmpty().toList()) }
    var customTopicInput by remember(initial) { mutableStateOf("") }
    var topicFilter by remember(initial) { mutableStateOf("") }

    val availableTopics = remember(topicFilter, selectedTopics) {
        val combined = (ContentFilter.CURATED_VIDEO_TOPICS + selectedTopics).distinct()
        val q = topicFilter.trim()
        if (q.isEmpty()) combined else combined.filter { it.contains(q, ignoreCase = true) }
    }

    fun addCustomTopic() {
        val cleaned = customTopicInput.trim()
        if (cleaned.isNotEmpty() && selectedTopics.none { it.equals(cleaned, ignoreCase = true) }) {
            selectedTopics = selectedTopics + cleaned
        }
        customTopicInput = ""
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initial == null) R.string.videos_create_category_title else R.string.videos_edit_category_title,
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.videos_category_name_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = customTopicInput,
                        onValueChange = {
                            customTopicInput = it
                            topicFilter = it
                        },
                        singleLine = true,
                        label = { Text(stringResource(R.string.videos_category_topics_hint)) },
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = ::addCustomTopic,
                        enabled = customTopicInput.isNotBlank(),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = stringResource(R.string.add),
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.videos_category_pick_topics),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    availableTopics.forEach { topic ->
                        val picked = selectedTopics.any { it.equals(topic, ignoreCase = true) }
                        FilterChip(
                            selected = picked,
                            onClick = {
                                selectedTopics = if (picked) {
                                    selectedTopics.filterNot { it.equals(topic, ignoreCase = true) }
                                } else {
                                    selectedTopics + topic
                                }
                            },
                            label = { Text(topic) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.trim().isNotEmpty(),
                onClick = {
                    val trimmedName = name.trim()
                    val topics = selectedTopics.ifEmpty { listOf(trimmedName) }
                    onSave(
                        CustomVideoCategory(
                            id = initial?.id ?: UUID.randomUUID().toString(),
                            name = trimmedName,
                            topics = topics,
                        ),
                    )
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        },
    )
}

/** How many rows from the end of the list the next page is asked for. */
private const val LOAD_MORE_AHEAD = 6

package com.serdarkavri.upchord.ui.player

import android.content.Context
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.metrolist.innertubex.extraction.StreamResolveException
import com.serdarkavri.upchord.data.Http
import com.serdarkavri.upchord.data.TrackLog
import com.serdarkavri.upchord.data.innertube.InnerTubeXResolver
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.playback.ChunkedDataSource
import com.serdarkavri.upchord.playback.MusicOnlyPlayback
import com.serdarkavri.upchord.playback.RefusalFailsFast
import com.serdarkavri.upchord.playback.audio.RustDsp
import com.serdarkavri.upchord.playback.toSong
import com.serdarkavri.upchord.ui.rememberIsForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A music video's picture, the way the web player's videoDeck plays one: a
 * second ExoPlayer, video only and silent, held to the main player's clock.
 *
 * The audio is untouched — it stays in [com.serdarkavri.upchord.playback.PlaybackService]
 * with everything that runs on it (the cache, the EQ, crossfade, Listen
 * Together) — and stays the clock. The picture follows it: its rate nudged a
 * few percent for small drift, a seek for a large one. It streams only while a
 * surface wants it, so a music video playing with the screen off or the player
 * shut costs no more data than the song.
 *
 * Surfaces take turns holding the one decoder, the last one mounted in front —
 * the full player over the mini player, the landscape player over either — as
 * only one of them is ever on screen at a time.
 */
@OptIn(UnstableApi::class)
object MusicVideoEngine {

    private const val TAG = "MusicVideo"

    /** Past this the picture jumps to the audio; under it, its rate is nudged gently. */
    private const val SEEK_DRIFT_MS = 650L
    private const val IGNORE_DRIFT_MS = 75L
    private const val SETTLE_DRIFT_MS = 40L
    private const val SYNC_EVERY_MS = 400L

    /** No second seek inside this, while the first is still landing. */
    private const val SEEK_COOLDOWN_MS = 2_000L

    /** How long the picture outlives its last surface: a rotation, a sheet reopened. */
    private const val RELEASE_GRACE_MS = 4_000L

    /** Bounded ranges, for the same reason as the audio — see [ChunkedDataSource]. */
    private const val CHUNK_BYTES = 2L * 1024 * 1024

    /** Thread-safe snapshot of the main player's playhead for live AI subtitle tracking. */
    @Volatile
    var lastKnownPositionMs: Long = 0L
        private set

    private var nudgingSpeed = false

    /** A googlevideo URL lives about six hours; a resolved stream is reused well inside that. */
    private const val STREAM_TTL_MS = 60 * 60 * 1000L

    private val scope = MainScope()

    private var controller: Player? = null
    private var player: ExoPlayer? = null
    private var smoothRenderer: MotionSmoothRenderer? = null
    private var boundInputSurface: android.view.Surface? = null
    private class Surface(val view: TextureView, val priority: Int)

    private val surfaces = ArrayList<Surface>()

    /** The surface entry in front: the highest priority, the latest of equals. */
    private fun topSurface(): Surface? = surfaces.lastOrNull { s -> surfaces.none { it.priority > s.priority } }

    /** The surface in front: the highest priority, the latest of equals. */
    private fun top(): TextureView? = topSurface()?.view

    /** Human-readable MEMC status for the UpChord diagnostic log header. */
    fun smoothStatus(): String =
        smoothRenderer?.statusSummary ?: if (AppSettings.videoSmooth60Fps.value) "standby" else "off"

    private fun shouldUseSmooth(surface: Surface?): Boolean =
        surface != null && surface.priority >= 1 && AppSettings.videoSmooth60Fps.value && RustDsp.available

    private fun fallbackFromSmooth() {
        val exo = player ?: return
        smoothRenderer?.let {
            it.setOutputTextureView(null)
            it.release()
        }
        smoothRenderer = null
        boundInputSurface = null
        exo.clearVideoSurface()
        top()?.let { view ->
            exo.setVideoTextureView(view)
            repaint()
        }
    }

    private fun bindTopSurface(exo: ExoPlayer) {
        val target = topSurface()
        if (target == null) {
            smoothRenderer?.setOutputTextureView(null)
            boundInputSurface = null
            exo.clearVideoSurface()
            return
        }
        if (shouldUseSmooth(target)) {
            val renderer = smoothRenderer ?: MotionSmoothRenderer(
                onFrameDrawn = { drawnView ->
                    if (top() === drawnView && loadedId != null) {
                        _frameOn.value = drawnView
                        _shownVideoId.value = loadedId
                        true
                    } else {
                        false
                    }
                },
                onOutputSurfaceError = {
                    TrackLog.w(TAG, "video: MEMC output surface failed; falling back to direct TextureView", about = loadedId)
                    fallbackFromSmooth()
                },
            ).also { smoothRenderer = it }
            val input = renderer.inputSurface
            if (input != null) {
                // Only re-attach ExoPlayer's Surface when the underlying MEMC input Surface changed;
                // kicking MediaCodec off the same Surface on TextureView swaps stalls frames and
                // leaves the loading spinner stuck.
                if (boundInputSurface !== input) {
                    exo.clearVideoSurface()
                    exo.setVideoSurface(input)
                    boundInputSurface = input
                }
                exo.videoFormat?.let { fmt ->
                    if (fmt.width > 0 && fmt.height > 0) renderer.setVideoSize(fmt.width, fmt.height)
                    if (fmt.frameRate > 0f) renderer.setSourceFrameRate(fmt.frameRate)
                }
                renderer.setOutputTextureView(target.view)
                renderer.setPlaying(exo.playWhenReady)
                TrackLog.d(TAG, "video: MEMC 60fps surface active (${exo.videoFormat?.width ?: 0}x${exo.videoFormat?.height ?: 0} @ ${exo.videoFormat?.frameRate ?: 0f}fps)", about = loadedId)
                return
            }
            // EGL init failed on this device — tear down and fall back to direct TextureView.
            renderer.release()
            smoothRenderer = null
            boundInputSurface = null
        } else {
            smoothRenderer?.let {
                it.setOutputTextureView(null)
                it.release()
                smoothRenderer = null
            }
            boundInputSurface = null
        }
        exo.setVideoTextureView(target.view)
    }

    /** The video loaded (or loading) into [player]. */
    private var loadedId: String? = null
    private var loadJob: Job? = null
    private var syncJob: Job? = null
    private var releaseJob: Job? = null
    private var lastSeekAt = 0L
    private var seekStartedAt = 0L

    /** How far ahead of the audio a seek is aimed: what the last one took to land. */
    private var seekLeadMs = 250L

    /** Resolved streams by video: the stream, the height it was asked at, and when. */
    private val streams = LinkedHashMap<String, Triple<InnerTubeXResolver.VideoStream, Int, Long>>()

    /** Pictures asked for by [prefetch] and not yet taken by [load], with the height asked at. */
    private val prefetching = HashMap<String, Pair<Int, Deferred<InnerTubeXResolver.VideoStream?>>>()

    /**
     * Tracks with no picture to show, so a track change back to one doesn't ask
     * again — until the session changes, which can open an age gate.
     */
    private val noPicture = HashSet<String>()

    /** Videos the age gate stopped, asked as age-restricted from the start. */
    private val ageGated = HashSet<String>()

    /** Clients whose picture googlevideo refused mid-playback, by video. */
    private val refused = HashMap<String, MutableSet<String>>()

    /** The client that minted the loaded picture, for [refused]. */
    private var loadedProfile: String? = null

    init {
        // Signing in is what opens an age gate, so every "no picture" verdict
        // and every URL minted for the old session is owed a fresh ask.
        scope.launch {
            InnerTubeXResolver.sessionGeneration.drop(1).collect {
                noPicture.clear()
                streams.clear()
                refused.clear()
                refresh()
            }
        }
        scope.launch {
            AppSettings.preferMusicOnly.drop(1).collect { refresh() }
        }
        scope.launch {
            AppSettings.videoSmooth60Fps.drop(1).collect {
                player?.let { exo ->
                    bindTopSurface(exo)
                    repaint()
                }
            }
        }
    }

    private val _shownVideoId = MutableStateFlow<String?>(null)

    /** The video whose frames are on screen now, once its first one has landed. */
    val shownVideoId: StateFlow<String?> = _shownVideoId.asStateFlow()

    private val _frameOn = MutableStateFlow<TextureView?>(null)

    /** The surface the last frame was drawn to. */
    internal val frameOn: StateFlow<TextureView?> = _frameOn.asStateFlow()

    private val _quality = MutableStateFlow(MusicVideoQualityUi())

    /** The heights the loaded video offers, the held one, and the one on screen. */
    val quality: StateFlow<MusicVideoQualityUi> = _quality.asStateFlow()

    private var prefs: android.content.SharedPreferences? = null

    /** What the loaded stream was asked for, so a failed high one can step down once. */
    private var loadedCap = 0

    /** Videos whose held height wouldn't decode here, played at [AUTO_HEIGHT] instead. */
    private val stepDown = HashSet<String>()

    private val _playing = MutableStateFlow(false)

    /** Whether the audio the picture follows is playing — what keeps the screen awake. */
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _aspect = MutableStateFlow(16f / 9f)

    /** The picture's width over its height. */
    val aspect: StateFlow<Float> = _aspect.asStateFlow()

    private val controllerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = refresh()
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _playing.value = isPlaying
            sync()
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) = sync()
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            lastKnownPositionMs = newPosition.positionMs.coerceAtLeast(0L)
            // A seek on the audio: follow it at once rather than on the next tick.
            lastSeekAt = 0L
            sync()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            _frameOn.value = top()
            _shownVideoId.value = loadedId
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val width = videoSize.width * videoSize.pixelWidthHeightRatio
            if (width > 0f && videoSize.height > 0) {
                _aspect.value = width / videoSize.height
                _quality.value = _quality.value.copy(activeHeight = videoSize.height)
                smoothRenderer?.setVideoSize(videoSize.width, videoSize.height)
                player?.videoFormat?.frameRate?.takeIf { it > 0f }?.let { fps ->
                    smoothRenderer?.setSourceFrameRate(fps)
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                if (seekStartedAt > 0L) {
                    val took = System.currentTimeMillis() - seekStartedAt
                    seekLeadMs = ((seekLeadMs + took) / 2).coerceIn(0L, 1_500L)
                    seekStartedAt = 0L
                }
                player?.let { smoothRenderer?.setPlaying(it.playWhenReady) }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val id = loadedId ?: return
            TrackLog.w(TAG, "video: playback failed at ${loadedCap}p (${error.errorCodeName})", about = id)
            streams.remove(id)
            // googlevideo turned this client's URL away: the next client in
            // InnerTubeX's catalog gets a turn, as the audio's probe does.
            val profile = loadedProfile
            if (profile != null && isRefusal(error)) {
                val skip = refused.getOrPut(id) { HashSet() }
                if (skip.add(profile) && skip.size <= MAX_REFUSED_CLIENTS) {
                    TrackLog.w(TAG, "video: $profile refused; asking the next client", about = id)
                    InnerTubeXResolver.onVideoRefused()
                    load(id)
                    return
                }
            }
            // Above 1080p YouTube serves VP9 and AV1, which not every phone
            // decodes: one more try on the H.264 ladder before giving up.
            if (loadedCap > AUTO_HEIGHT && stepDown.add(id)) {
                load(id)
                return
            }
            noPicture += id
            unload()
        }
    }

    /** The app's MediaController, whose position the picture follows. Main thread. */
    fun attach(controller: Player?) {
        if (this.controller === controller) return
        this.controller?.removeListener(controllerListener)
        this.controller = controller
        controller?.addListener(controllerListener)
        _playing.value = controller?.isPlaying == true
        refresh()
    }

    /**
     * Puts the picture on [view] until the returned release is called, unless
     * a surface of higher [priority] holds it — the full player's outranks the
     * mini player's, whichever was mounted last. Main thread.
     */
    internal fun claim(view: TextureView, priority: Int): () -> Unit {
        releaseJob?.cancel()
        surfaces.removeAll { it.view === view }
        surfaces += Surface(view, priority)
        val app = view.context.applicationContext
        if (prefs == null) {
            prefs = app.getSharedPreferences("music_video", Context.MODE_PRIVATE).also { stored ->
                val held = stored.getInt(KEY_QUALITY, 0).takeIf { it > 0 }
                _quality.value = _quality.value.copy(held = held)
            }
        }
        val exo = ensurePlayer(app)
        if (top() === view) {
            _frameOn.value = null
            bindTopSurface(exo)
            repaint()
        }
        refresh()
        return release@{
            val wasTop = top() === view
            surfaces.removeAll { it.view === view }
            if (!wasTop) return@release
            if (_frameOn.value === view) _frameOn.value = null
            val next = top()
            if (next != null) {
                bindTopSurface(exo)
                repaint()
            } else {
                syncJob?.cancel()
                syncJob = null
                exo.playWhenReady = false
                // Tear down the MEMC input Surface on backgrounding so MediaCodec never
                // re-attaches to a disconnected SurfaceTexture BufferQueue on resume.
                smoothRenderer?.let {
                    it.setOutputTextureView(null)
                    it.release()
                }
                smoothRenderer = null
                boundInputSurface = null
                exo.clearVideoSurface()
                releaseJob = scope.launch {
                    delay(RELEASE_GRACE_MS)
                    if (surfaces.isEmpty()) unload()
                }
            }
        }
    }

    private fun ensurePlayer(context: Context): ExoPlayer = player ?: ExoPlayer.Builder(context)
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 15_000,
                    /* maxBufferMs = */ 45_000,
                    /* bufferForPlaybackMs = */ 1_500,
                    /* bufferForPlaybackAfterRebufferMs = */ 2_500,
                )
                .build(),
        )
        .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ false)
        .setHandleAudioBecomingNoisy(false)
        .build()
        .apply {
            volume = 0f
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            addListener(playerListener)
        }
        .also { player = it }

    /**
     * Asks again whether the playing track wants its picture, after something
     * other than a track change has answered differently: a Videos tab video
     * turned into sound, or back. Main thread.
     */
    fun pictureChoiceChanged() = refresh()

    /** A paused decoder handed a new surface draws nothing until asked to. */
    private fun repaint() {
        val exo = player ?: return
        if (!exo.playWhenReady && exo.playbackState != Player.STATE_IDLE) {
            exo.seekTo(exo.currentPosition)
        }
    }

    /** The track the picture should be of: the controller's, when it is a music video. */
    private fun wanted(): Song? {
        val song = controller?.currentMediaItem?.toSong() ?: return null
        return song.takeIf {
            it.isVideo && it.videoId !in noPicture &&
                MusicOnlyPlayback.showsPicture(it)
        }
    }

    /**
     * Starts resolving [videoId]'s picture now, before its track is current.
     *
     * [load] otherwise asks only once the audio has become the current item and
     * a surface wants a picture, so a video tapped in a list waited for its
     * audio to be resolved and then for its picture, one after the other. The
     * answer lands in [streams], or is waited on by a [load] that starts before
     * it has. A failure here is not remembered: [load] asks again in its own
     * way. Main thread.
     */
    fun prefetch(videoId: String) {
        if (videoId in noPicture) return
        val cap = capFor(videoId)
        if (cachedStream(videoId, cap) != null || prefetching[videoId]?.first == cap) return
        prefetching.values.removeAll { it.second.isCompleted }
        prefetching[videoId] = cap to scope.async {
            try {
                resolve(videoId, cap)?.also { streams[videoId] = Triple(it, cap, System.currentTimeMillis()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.d(TAG, "video: early picture lookup failed: ${e.message}", about = videoId)
                null
            }
        }
    }

    private fun refresh() {
        val song = if (surfaces.isEmpty()) null else wanted()
        if (song == null) {
            // The picture is kept through the grace period after its last
            // surface goes; a track change to one with none drops it now.
            if (surfaces.isNotEmpty() || wanted()?.videoId != loadedId) unload()
            return
        }
        if (song.videoId == loadedId) {
            val exo = player
            if (exo != null && exo.playbackState == Player.STATE_IDLE && loadJob?.isActive != true) {
                load(song.videoId)
                return
            }
            if (_frameOn.value == null && exo != null && exo.playbackState != Player.STATE_IDLE) {
                val audio = controller
                val targetPos = (audio?.currentPosition ?: exo.currentPosition).coerceAtLeast(0L)
                val lead = if (audio?.isPlaying == true) seekLeadMs else 0L
                seek(exo, targetPos + lead)
            }
            sync()
            startSync()
            return
        }
        load(song.videoId)
    }

    /**
     * Holds the picture at [height] from now on, or lets it choose with null —
     * the web player's quality box. The playing video reloads at once, at the
     * moment the audio is at.
     */
    fun setQuality(height: Int?) {
        prefs?.edit()?.apply {
            if (height == null) remove(KEY_QUALITY) else putInt(KEY_QUALITY, height)
        }?.apply()
        _quality.value = _quality.value.copy(held = height)
        val id = loadedId ?: return
        streams.remove(id)
        stepDown.remove(id)
        load(id)
    }

    /** The height asked for: the held one, else what Auto opens at for this connection. */
    private fun capFor(videoId: String): Int {
        val metered = AppSettings.meteredConnection.value == true
        val auto = if (metered) METERED_HEIGHT else AUTO_HEIGHT
        val held = _quality.value.held ?: return auto
        return if (videoId in stepDown) minOf(held, AUTO_HEIGHT) else held
    }

    /** A refusal from googlevideo itself, as opposed to a decoder or network failure. */
    private fun isRefusal(error: PlaybackException): Boolean =
        generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .any { it.responseCode in REFUSAL_CODES }

    /**
     * [videoId]'s picture, asked plainly and then — when that found nothing —
     * as age-restricted, which InnerTubeX needs told: see
     * [InnerTubeXResolver.extractVideo]. A video that needed it is asked that
     * way from the start next time.
     */
    private suspend fun resolve(videoId: String, cap: Int): InnerTubeXResolver.VideoStream? {
        val skip = refused[videoId].orEmpty().toSet()
        if (videoId !in ageGated) {
            val plain = try {
                withContext(Dispatchers.IO) {
                    InnerTubeXResolver.extractVideo(
                        videoId,
                        cap,
                        skip,
                        visionOsFirst = AppSettings.videoViaVisionOs.value,
                    )
                }
            } catch (e: StreamResolveException) {
                if (e.reason !in ESCALATED_REASONS) throw e
                null
            }
            if (plain != null) return plain
            TrackLog.d(TAG, "video: nothing asked plainly; asking as age-restricted", about = videoId)
        }
        return withContext(Dispatchers.IO) {
            InnerTubeXResolver.extractVideo(videoId, cap, skip, ageRestricted = true)
        }?.also { ageGated += videoId }
    }

    private fun load(videoId: String) {
        unload()
        loadedId = videoId
        val cap = capFor(videoId)
        loadedCap = cap
        loadJob = scope.launch {
            val stream = try {
                cachedStream(videoId, cap)
                    ?: prefetching.remove(videoId)?.takeIf { it.first == cap }?.second?.await()
                    ?: resolve(videoId, cap)?.also { streams[videoId] = Triple(it, cap, System.currentTimeMillis()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StreamResolveException) {
                TrackLog.w(TAG, "video: no picture (${e.reason}): ${e.message}", about = videoId)
                if (loadedId != videoId) return@launch
                loadedId = null
                // Settled until something changes it: the age gate by a sign-in
                // (which clears [noPicture]), the rest not at all. A network
                // failure is asked again on the next surface or track change.
                if (e.reason != StreamResolveException.Reason.NETWORK) noPicture += videoId
                return@launch
            } catch (e: Exception) {
                // Not remembered as pictureless: the next surface or track
                // change asks again.
                TrackLog.w(TAG, "video: couldn't resolve the picture: ${e.message}", about = videoId)
                if (loadedId == videoId) loadedId = null
                return@launch
            }
            if (loadedId != videoId) return@launch
            // A catalogue track's "video" is its cover held still; nothing to show.
            if (stream == null || stream.aspect < MIN_VIDEO_ASPECT) {
                noPicture += videoId
                loadedId = null
                return@launch
            }
            val exo = player ?: return@launch
            val upstream = OkHttpDataSource.Factory(Http.client)
                .setDefaultRequestProperties(stream.headers)
            val source = ProgressiveMediaSource.Factory(ChunkedDataSource.Factory(upstream, CHUNK_BYTES))
                .setLoadErrorHandlingPolicy(RefusalFailsFast)
                .createMediaSource(MediaItem.fromUri(stream.url))
            if (stream.aspect > 0f) _aspect.value = stream.aspect
            _quality.value = _quality.value.copy(heights = stream.heights, activeHeight = stream.height)
            loadedProfile = stream.profileId
            val start = controller?.currentPosition?.coerceAtLeast(0L) ?: 0L
            lastKnownPositionMs = start
            smoothRenderer?.resetForTrack()
            exo.setMediaSource(source, start + seekLeadMs)
            val playingNow = controller?.isPlaying == true
            exo.playWhenReady = playingNow
            smoothRenderer?.setPlaying(playingNow)
            exo.prepare()
            lastSeekAt = System.currentTimeMillis()
            seekStartedAt = lastSeekAt
            startSync()
        }
    }

    private fun cachedStream(videoId: String, cap: Int): InnerTubeXResolver.VideoStream? {
        val (stream, askedFor, at) = streams[videoId] ?: return null
        if (askedFor != cap || System.currentTimeMillis() - at > STREAM_TTL_MS) {
            streams.remove(videoId)
            return null
        }
        return stream
    }

    private fun unload() {
        loadJob?.cancel()
        loadJob = null
        syncJob?.cancel()
        syncJob = null
        loadedId = null
        loadedProfile = null
        _shownVideoId.value = null
        _frameOn.value = null
        _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
        nudgingSpeed = false
        // Stop ExoPlayer BEFORE resetting MEMC so no trailing frame from the
        // previous video can land in SurfaceTexture after resetForTrack().
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        smoothRenderer?.resetForTrack()
        if (surfaces.isEmpty()) {
            smoothRenderer?.release()
            smoothRenderer = null
            boundInputSurface = null
        }
        while (streams.size > 8) streams.remove(streams.keys.first())
    }

    private fun startSync() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            while (isActive) {
                sync()
                delay(SYNC_EVERY_MS)
            }
        }
    }

    /** Holds the picture to the audio: same play state, same rate, the same moment. */
    private fun sync() {
        val audio = controller ?: return
        val exo = player ?: return
        if (loadedId == null || exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED) return
        val speed = audio.playbackParameters.speed
        val audioPos = audio.currentPosition
        lastKnownPositionMs = audioPos.coerceAtLeast(0L)
        val now = System.currentTimeMillis()
        if (!audio.isPlaying) {
            exo.playWhenReady = false
            smoothRenderer?.setPlaying(false)
            nudgingSpeed = false
            setSpeed(exo, speed, forceExact = true)
            // Paused: the exact frame, so a scrub shows where it lands.
            if (abs(exo.currentPosition - audioPos) > 40L && now - lastSeekAt > 120L) seek(exo, audioPos)
            return
        }
        exo.playWhenReady = true
        smoothRenderer?.setPlaying(true)
        if (exo.playbackState == Player.STATE_BUFFERING) return
        // MEMC buffers 1 source frame (~33ms) to interpolate between prev and curr;
        // aim 1 frame ahead so lip-sync stays locked to the audio clock.
        val memcLeadMs = if (smoothRenderer != null) 33L else 0L
        val drift = exo.currentPosition - (audioPos + memcLeadMs)
        if (abs(drift) > SEEK_DRIFT_MS) {
            if (now - lastSeekAt > SEEK_COOLDOWN_MS) seek(exo, audioPos + seekLeadMs)
            return
        }
        // Hysteresis deadband avoids micro-stuttering MediaCodec's frame release pacing
        // from normal ±25ms MediaController Binder IPC position jitter.
        if (abs(drift) > IGNORE_DRIFT_MS) {
            nudgingSpeed = true
        } else if (abs(drift) < SETTLE_DRIFT_MS) {
            nudgingSpeed = false
        }
        if (nudgingSpeed) {
            val nudge = (-drift / 1500f).coerceIn(-0.05f, 0.05f)
            setSpeed(exo, speed * (1f + nudge))
        } else {
            setSpeed(exo, speed, forceExact = true)
        }
    }

    private fun seek(exo: ExoPlayer, positionMs: Long) {
        lastSeekAt = System.currentTimeMillis()
        seekStartedAt = lastSeekAt
        nudgingSpeed = false
        smoothRenderer?.resetHistory()
        exo.seekTo(positionMs.coerceAtLeast(0L))
    }

    private fun setSpeed(exo: ExoPlayer, speed: Float, forceExact: Boolean = false) {
        val threshold = if (forceExact) 0.002f else 0.015f
        if (abs(exo.playbackParameters.speed - speed) > threshold) {
            exo.playbackParameters = PlaybackParameters(speed)
        }
    }

    /** Narrower than this is a cover held still, not a picture worth showing. */
    private const val MIN_VIDEO_ASPECT = 1.2f

    /** Where Auto opens, as on the web player: the top of YouTube's H.264 ladder. */
    private const val AUTO_HEIGHT = 1080
    private const val METERED_HEIGHT = 480
    private const val KEY_QUALITY = "quality"

    /** The same as the audio's: googlevideo's ways of refusing a URL. */
    private val REFUSAL_CODES = setOf(403, 404, 410)

    /** How many refused clients a picture is worth before it's given up — the audio's three. */
    private const val MAX_REFUSED_CLIENTS = 3

    /**
     * What the plain ask fails with when the age gate is why: InnerTubeX names
     * the gate only when no client answered at all, and otherwise reports the
     * clients that answered without a picture as no playable stream.
     */
    private val ESCALATED_REASONS = setOf(
        StreamResolveException.Reason.AGE_RESTRICTED,
        StreamResolveException.Reason.NO_PLAYABLE_STREAM,
    )
}

/**
 * Where the playing music video shows: [videoId]'s picture, fitted into or
 * cropped to these bounds. Shows nothing until a frame of that video has
 * landed here, so a caller keeps its still artwork underneath and the picture
 * fades in over it. Holds the picture only while the app is on screen.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun AndroidMusicVideo(
    videoId: String,
    fit: Boolean,
    onRenderedChanged: (Boolean) -> Unit,
    modifier: Modifier,
    /** Which surface wins when two are mounted: the full player's, over the mini player's. */
    priority: Int = 1,
    /**
     * Claims the picture even when the activity is not RESUMED — the PiP
     * window is a paused-but-visible activity, which [rememberIsForeground]
     * deliberately reports as not on screen.
     */
    forceForeground: Boolean = false,
) {
    val foreground = rememberIsForeground()
    var view by remember { mutableStateOf<TextureView?>(null) }
    DisposableEffect(view, foreground, priority, forceForeground) {
        val target = view
        val release = if (target != null && (foreground || forceForeground)) {
            MusicVideoEngine.claim(target, priority)
        } else {
            null
        }
        onDispose { release?.invoke() }
    }

    // Use lifecycle-agnostic collectAsState so PiP surfaces (forceForeground = true)
    // still receive frameOn/shown updates even when OEMs briefly drop lifecycle below STARTED.
    val shown by MusicVideoEngine.shownVideoId.collectAsState()
    val frameOn by MusicVideoEngine.frameOn.collectAsState()
    val aspect by MusicVideoEngine.aspect.collectAsState()
    val rendered = view != null && frameOn === view && shown == videoId
    val playing by MusicVideoEngine.playing.collectAsState()

    // A video being watched keeps the screen awake, as any video player does —
    // only while it plays, and only on the surface its frames are reaching.
    val awake = rendered && playing
    LaunchedEffect(view, awake) { view?.keepScreenOn = awake }

    val report by rememberUpdatedState(onRenderedChanged)
    LaunchedEffect(rendered) { report(rendered) }
    DisposableEffect(Unit) { onDispose { report(false) } }

    val alpha by animateFloatAsState(
        targetValue = if (rendered) 1f else 0f,
        animationSpec = tween(durationMillis = 320),
        label = "musicVideoAlpha",
    )

    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context ->
                TextureView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    // Blend rather than punch a hole: the still art stays
                    // visible underneath for the length of the fade.
                    isOpaque = false
                    this.alpha = 0f
                    view = this
                }
            },
            update = { it.alpha = alpha },
            onRelease = { if (view === it) view = null },
            // The picture at its own shape: letterboxed into the bounds, or
            // overflowing them and cropped by the clip above.
            modifier = Modifier.layout { measurable, constraints ->
                val width = constraints.maxWidth
                val height = if (constraints.hasBoundedHeight) {
                    constraints.maxHeight
                } else {
                    (width / aspect).roundToInt()
                }
                val boundsAspect = width.toFloat() / height.coerceAtLeast(1)
                val wider = boundsAspect > aspect
                val (w, h) = if (wider == fit) {
                    (height * aspect).roundToInt() to height
                } else {
                    width to (width / aspect).roundToInt()
                }
                val placeable = measurable.measure(Constraints.fixed(w.coerceAtLeast(1), h.coerceAtLeast(1)))
                layout(width, height) {
                    placeable.place((width - w) / 2, (height - h) / 2)
                }
            },
        )
    }
}

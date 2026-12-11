package com.music.bitchord.ui.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.MusicOnlyPlayback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/** The surface that keeps the picture while the app is in a window of its own. */
private const val PIP_PRIORITY = 100

/** Android's own bounds for a PiP window's aspect ratio. */
private const val MIN_PIP_ASPECT = 0.42f
private const val MAX_PIP_ASPECT = 2.39f

/**
 * Picture-in-Picture for a music video's picture.
 *
 * The audio stays where it always is, in [com.music.bitchord.playback.PlaybackService],
 * so leaving the app mid-video keeps playing either way. What this adds is the
 * picture: while a video with a picture is the now-playing item, the activity
 * hands itself to the system when the user goes home, and the PiP window draws
 * nothing but that picture. Android 12+ enters on its own
 * ([PictureInPictureParams.Builder.setAutoEnterEnabled]); older releases ask
 * from [Activity.onUserLeaveHint].
 */
object PictureInPicture {

    private var activity: WeakReference<Activity>? = null

    /** Whether the item that is playing has a picture a PiP window could draw. */
    private var eligible = false

    /** The last parameters handed to the activity, so a tick does not re-post them. */
    private var applied: Pair<Boolean, Rational>? = null

    private val _inPictureInPicture = MutableStateFlow(false)

    /** Whether the activity is running in a PiP window now. */
    val inPictureInPicture: StateFlow<Boolean> = _inPictureInPicture.asStateFlow()

    private val _videoId = MutableStateFlow<String?>(null)

    /** The video whose picture the PiP window should draw, or null when there is none. */
    val videoId: StateFlow<String?> = _videoId.asStateFlow()

    fun attach(activity: Activity) {
        this.activity = WeakReference(activity)
    }

    fun detach(activity: Activity) {
        if (this.activity?.get() !== activity) return
        this.activity = null
        eligible = false
        applied = null
        _videoId.value = null
        _inPictureInPicture.value = false
    }

    /**
     * The now-playing item, reported by the composition whenever it changes.
     * Main thread.
     */
    fun update(song: Song?) {
        val picture = song?.takeIf { it.isVideo && MusicOnlyPlayback.showsPicture(it.videoId) }
        _videoId.value = picture?.videoId
        val host = activity?.get()
        eligible = picture != null && host != null &&
            host.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        applyParams()
    }

    /** A leave the auto-enter switch does not cover: API 30 and below. */
    fun onUserLeaveHint() {
        if (!eligible || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        activity?.get()?.enterPictureInPictureMode(params())
    }

    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        _inPictureInPicture.value = isInPictureInPictureMode
    }

    private fun applyParams() {
        val host = activity?.get() ?: return
        val ratio = aspectRatio(MusicVideoEngine.aspect.value)
        val key = eligible to ratio
        if (key == applied) return
        applied = key
        host.setPictureInPictureParams(params(ratio))
    }

    private fun params(ratio: Rational = aspectRatio(MusicVideoEngine.aspect.value)): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(ratio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(eligible).setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun aspectRatio(aspect: Float): Rational {
        val safe = aspect.coerceIn(MIN_PIP_ASPECT, MAX_PIP_ASPECT)
        return if (safe >= 1f) {
            Rational(1_000, (1_000 / safe).roundToInt().coerceAtLeast(1))
        } else {
            Rational((1_000 * safe).roundToInt().coerceAtLeast(1), 1_000)
        }
    }
}

/**
 * What the PiP window draws: the video's picture alone, on black, filling the
 * window the system sizes from the same aspect ratio.
 */
@Composable
internal fun PictureInPictureVideo(videoId: String) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidMusicVideo(
            videoId = videoId,
            fit = true,
            onRenderedChanged = {},
            modifier = Modifier.fillMaxSize(),
            priority = PIP_PRIORITY,
            forceForeground = true,
        )
    }
}

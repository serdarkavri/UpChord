package com.serdarkavri.upchord.ui.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.C
import com.serdarkavri.upchord.MainActivity
import com.serdarkavri.upchord.PhoneSkin
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.TrackLog
import com.serdarkavri.upchord.playback.PlayerDeepLink
import com.serdarkavri.upchord.widget.MediaWidgetActions
import com.serdarkavri.upchord.widget.MediaWidgetSnapshot
import kotlin.math.abs

/**
 * The phone's own Dynamic Island, where the phone needs a Live Update for it.
 *
 * Most phones build their island from the media session and its notification,
 * as they do for YouTube Music, and get nothing from here (see [wanted]).
 * OriginOS (vivo, iQOO) did not show UpChord in its island at all from the
 * media session alone; on Android 16 it takes a promoted ongoing notification,
 * an Android 16 Live Update, so on those phones one is posted beside the media
 * notification. The chip shows the song; the notification counts down the
 * rest of it on its own clock, so nothing has to be re-posted while it plays.
 *
 * Only posted when something on it changed. Each post is logged with whether
 * the system will promote it, so Copy log (Settings > Other) says why a phone
 * shows no island.
 */
internal object IslandLiveUpdate {
    private const val TAG = "IslandLiveUpdate"
    private const val CHANNEL_ID = "dynamic_island_live"
    private const val NOTIFICATION_ID = 0x15A4D
    private const val REQUEST_OPEN = 7_301
    private const val ART_PX = 256

    /** How far the expected end may drift (a seek, a stall) before the countdown is re-posted. */
    private const val DRIFT_MS = 3_000L

    private var postedKey: String? = null
    private var postedEnd = 0L
    private var artUrl: String? = null
    private var art: Bitmap? = null

    /** Whether this Android has Live Updates at all. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 36

    /**
     * Whether the system island needs the Live Update on this phone: OriginOS
     * on Android 16+. Elsewhere the media session is the island, and a second
     * notification beside it only added a card unlike the phone's own player.
     */
    val wanted: Boolean get() = supported && PhoneSkin.isVivo

    /** Whether the Live Update is currently posted. */
    val isPosted: Boolean get() = postedKey != null

    /** Whether notifications are on for the app. */
    fun notificationsEnabled(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** Whether the listener lets UpChord's notifications be promoted to a status bar chip. */
    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.areNotificationsEnabled() && manager.canPostPromotedNotifications()
    }

    /** The system screen where Live Updates are allowed for this app. */
    fun promotionSettingsIntent(context: Context): Intent {
        val action = if (Build.VERSION.SDK_INT >= 36) {
            Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS
        } else {
            Settings.ACTION_APP_NOTIFICATION_SETTINGS
        }
        return Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }

    /** Posts or updates the Live Update for [track]. Cheap when nothing changed. */
    suspend fun show(context: Context, track: MediaWidgetSnapshot) {
        if (Build.VERSION.SDK_INT < 36) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val player = IslandPlayer.current()
        val remaining = if (player != null && track.isPlaying) {
            val duration = player.duration
            if (duration != C.TIME_UNSET && duration > 0L) (duration - player.currentPosition).coerceAtLeast(0L) else null
        } else {
            null
        }
        val end = remaining?.let { System.currentTimeMillis() + it } ?: 0L
        val key = listOf(
            track.mediaId,
            track.title,
            track.artist,
            track.artworkUrl,
            track.isPlaying,
            track.hasPrevious,
            track.hasNext,
            remaining != null,
        ).joinToString("|")
        if (key == postedKey && (end == 0L || abs(end - postedEnd) < DRIFT_MS)) return
        ensureChannel(context, manager)
        if (track.artworkUrl != artUrl) {
            // Set only once loaded: cancelled halfway, the next call tries again.
            val loaded = track.artworkUrl?.let { IslandArtwork.bitmap(context, it, ART_PX) }
            art = loaded
            artUrl = track.artworkUrl
        }
        try {
            val notification = build(context, track, art, end)
            manager.notify(NOTIFICATION_ID, notification)
            if (postedKey == null) {
                TrackLog.i(
                    TAG,
                    "posted on ${PhoneSkin.describe()}: promotable=${notification.hasPromotableCharacteristics()} " +
                        "allowed=${manager.canPostPromotedNotifications()}",
                )
            }
            postedKey = key
            postedEnd = end
        } catch (error: Exception) {
            TrackLog.w(TAG, "Could not post the Live Update", error)
        }
    }

    fun hide(context: Context) {
        if (postedKey == null && cleared) return
        clear(context)
    }

    /** Whether an earlier process's Live Update has been taken down yet. */
    private var cleared = false

    /** Takes the Live Update down, whether or not this process posted it. */
    fun clear(context: Context) {
        cleared = true
        postedKey = null
        postedEnd = 0L
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }

    @RequiresApi(36)
    private fun build(context: Context, track: MediaWidgetSnapshot, art: Bitmap?, end: Long): Notification {
        val title = track.title.ifBlank { context.getString(R.string.app_name) }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title)
            .setContentText(track.artist)
            .setCategory(Notification.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setContentIntent(openPlayer(context))
            // What the status bar chip says: the song, as much of it as fits.
            .setShortCriticalText(title)
            .setRequestPromotedOngoing(true)
        if (end > 0L) {
            builder.setWhen(end)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        } else {
            builder.setShowWhen(false)
        }
        art?.let { builder.setLargeIcon(Icon.createWithBitmap(it)) }
        builder.addAction(
            action(context, R.drawable.ic_widget_previous, R.string.island_previous, MediaWidgetActions.ACTION_PREVIOUS),
        )
        builder.addAction(
            if (track.isPlaying) {
                action(context, R.drawable.ic_widget_pause, R.string.island_pause, MediaWidgetActions.ACTION_TOGGLE)
            } else {
                action(context, R.drawable.ic_widget_play, R.string.island_play, MediaWidgetActions.ACTION_TOGGLE)
            },
        )
        builder.addAction(
            action(context, R.drawable.ic_widget_next, R.string.island_next_track, MediaWidgetActions.ACTION_NEXT),
        )
        return builder.build()
    }

    private fun action(context: Context, icon: Int, label: Int, action: String): Notification.Action =
        Notification.Action.Builder(
            Icon.createWithResource(context, icon),
            context.getString(label),
            MediaWidgetActions.pendingIntent(context, action),
        ).build()

    private fun openPlayer(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(PlayerDeepLink.EXTRA_OPEN_PLAYER, true)
        return PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.island_live_channel),
                // Silent, but not the lowest importance: a channel at
                // IMPORTANCE_MIN is never promoted to a chip.
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.island_live_channel_description)
                setShowBadge(false)
            },
        )
    }
}

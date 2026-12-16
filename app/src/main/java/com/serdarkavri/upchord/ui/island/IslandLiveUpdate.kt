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
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.C
import com.serdarkavri.upchord.MainActivity
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.playback.PlayerDeepLink
import com.serdarkavri.upchord.widget.MediaWidgetActions
import com.serdarkavri.upchord.widget.MediaWidgetSnapshot
import kotlin.math.abs

/**
 * The phone's own Dynamic Island: an Android 16+ Live Update.
 *
 * A promoted ongoing notification is what the system shows as a chip in the
 * status bar (and, on Galaxy phones, in the Now Bar); how it looks is the
 * system's business, which is the point of choosing it. The chip shows the song;
 * the notification counts down the rest of it on its own clock, so nothing has
 * to be re-posted while it plays.
 *
 * It is posted only while the app is in the background, as UpChord's own island
 * is, and only when something on it changed.
 */
internal object IslandLiveUpdate {
    private const val TAG = "IslandLiveUpdate"
    private const val CHANNEL_ID = "dynamic_island_live"
    private const val NOTIFICATION_ID = 0x15A4D
    private const val REQUEST_OPEN = 7_301
    private const val ART_PX = 256

    /** How far the expected end may drift (a seek, a stall) before the countdown is re-posted. */
    private const val DRIFT_MS = 3_000L

    private val EQ_FRAMES = arrayOf("▂▆▄▇", "▆▃▇▅", "▄▇▂▆", "▇▅▆▃")
    private const val EQ_PAUSED = "▁▁▁▁"

    private var postedKey: String? = null
    private var postedEnd = 0L
    private var eqStep = 0
    private var artUrl: String? = null
    private var art: Bitmap? = null

    /** Whether this Android has Live Updates at all. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 36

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
    suspend fun show(context: Context, track: MediaWidgetSnapshot, showTimer: Boolean = false) {
        if (Build.VERSION.SDK_INT < 36) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val player = IslandPlayer.current()
        val remaining = if (showTimer && player != null && track.isPlaying) {
            val duration = player.duration
            if (duration != C.TIME_UNSET && duration > 0L) (duration - player.currentPosition).coerceAtLeast(0L) else null
        } else {
            null
        }
        val end = remaining?.let { System.currentTimeMillis() + it } ?: 0L
        val eqGlyph = if (!showTimer) {
            if (track.isPlaying) {
                if (com.serdarkavri.upchord.data.settings.AppSettings.rustLiveSpectrum.value) {
                    com.serdarkavri.upchord.playback.audio.RustSpectrumFeed.liveEqGlyph()
                } else {
                    val frame = EQ_FRAMES[eqStep % EQ_FRAMES.size]
                    eqStep = (eqStep + 1) % EQ_FRAMES.size
                    frame
                }
            } else {
                EQ_PAUSED
            }
        } else {
            null
        }
        val key = listOf(
            track.mediaId,
            track.title,
            track.artist,
            track.artworkUrl,
            track.isPlaying,
            track.hasPrevious,
            track.hasNext,
            showTimer,
            remaining != null,
            eqGlyph.orEmpty(),
        ).joinToString("|")
        if (key == postedKey && (!showTimer || end == 0L || abs(end - postedEnd) < DRIFT_MS)) return
        ensureChannel(context, manager)
        if (track.artworkUrl != artUrl) {
            // Set only once loaded: cancelled halfway, the next call tries again.
            val loaded = track.artworkUrl?.let { IslandArtwork.bitmap(context, it, ART_PX) }
            art = loaded
            artUrl = track.artworkUrl
        }
        try {
            manager.notify(NOTIFICATION_ID, build(context, track, art, end, eqGlyph))
            postedKey = key
            postedEnd = end
        } catch (error: Exception) {
            Log.w(TAG, "Could not post the Live Update", error)
        }
    }

    fun hide(context: Context) {
        if (postedKey == null) return
        clear(context)
    }

    /** Takes the Live Update down, whether or not this process posted it. */
    fun clear(context: Context) {
        postedKey = null
        postedEnd = 0L
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }

    @RequiresApi(36)
    private fun build(
        context: Context,
        track: MediaWidgetSnapshot,
        art: Bitmap?,
        end: Long,
        eqGlyph: String?,
    ): Notification {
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
            // What the status bar chip says: subtle equalizer bars (default) or the song title.
            .setShortCriticalText(eqGlyph ?: title)
            .setRequestPromotedOngoing(true)
        if (eqGlyph == null && end > 0L) {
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

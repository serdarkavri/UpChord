package com.serdarkavri.upchord.ui.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.res.ResourcesCompat
import androidx.media3.common.C
import androidx.palette.graphics.Palette
import com.serdarkavri.upchord.MainActivity
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.playback.PlayerDeepLink
import com.serdarkavri.upchord.playback.audio.RustSpectrumFeed
import com.serdarkavri.upchord.widget.MediaWidgetActions
import com.serdarkavri.upchord.widget.MediaWidgetSnapshot
import kotlin.math.abs

/**
 * Android 16+ System Dynamic Island (Promoted Ongoing Live Update) with full
 * customization:
 * - Design style: System (Plain), Material 3 Expressive, UpChord Vivid, Minimal
 * - Chip indicator: Equalizer (live Rust FFT or animated), Remaining timer, Music note wave, Title
 * - Action buttons: Full (Prev/Play/Next), Compact (Play/Pause), None
 * - Accent color: System default, Album artwork Palette, Custom color
 * - Album artwork presentation: Hidden, Rounded square, Circle / Vinyl, UpChord Framed
 */
internal object IslandLiveUpdate {
    const val STYLE_SYSTEM = 0
    const val STYLE_EXPRESSIVE = 1
    const val STYLE_UPCHORD = 2
    const val STYLE_MINIMAL = 3

    const val INDICATOR_EQUALIZER = 0
    const val INDICATOR_TIMER = 1
    const val INDICATOR_NOTE = 2
    const val INDICATOR_TITLE = 3

    const val BUTTONS_FULL = 0
    const val BUTTONS_PLAY_ONLY = 1
    const val BUTTONS_NONE = 2

    const val COLOR_SYSTEM = 0
    const val COLOR_ALBUM = 1
    const val COLOR_CUSTOM = 2

    const val ART_HIDDEN = 0
    const val ART_ROUNDED = 1
    const val ART_CIRCLE = 2
    const val ART_UPCHORD = 3

    data class Options(
        val style: Int = STYLE_SYSTEM,
        val indicator: Int = INDICATOR_EQUALIZER,
        val buttons: Int = BUTTONS_FULL,
        val colorMode: Int = COLOR_ALBUM,
        val customColor: Int = 0xFFFA2D48.toInt(),
        val artStyle: Int = ART_ROUNDED,
        val dynamicPlus: Boolean = false,
    )

    private const val TAG = "IslandLiveUpdate"
    private const val CHANNEL_ID = "upchord_live_island"
    private const val NOTIFICATION_ID = 7_301
    private const val REQUEST_OPEN = 7_301
    private const val ART_PX = 256
    private const val DRIFT_MS = 3_000L
    private const val MAX_CHIP_TITLE_CHARS = 7
    private val CHIP_BRACKET_RE = Regex("""\s*[(\[].*?[)\]]\s*""")

    private val EQ_FRAMES = arrayOf("▂▆▄▇", "▆▃▇▅", "▄▇▂▆", "▇▅▆▃")
    private val PLUS_EQ_FRAMES = arrayOf("▁▄▇▅▂", "▄▇▃▆▄", "▆▂▅▇▃", "▃▆▇▄▅")
    private val NOTE_FRAMES = arrayOf("♪ ▂▆▄", "♫ ▆▃▇", "♪ ▄▇▂", "♫ ▇▅▆")
    private const val EQ_PAUSED = "▁▁▁▁"
    private const val NOTE_PAUSED = "♪ ▁▁▁"

    private var postedKey: String? = null
    private var postedEnd = 0L
    private var eqStep = 0
    private var rawArtUrl: String? = null
    private var rawArt: Bitmap? = null
    private var cachedArtKey: String? = null
    private var styledArt: Bitmap? = null
    private var artAccentColor: Int? = null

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
    suspend fun show(context: Context, track: MediaWidgetSnapshot, options: Options) {
        if (Build.VERSION.SDK_INT < 36) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val player = IslandPlayer.current()
        val showTimer = !options.dynamicPlus && options.indicator == INDICATOR_TIMER
        val durationMs = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0L }
        val positionMs = player?.currentPosition?.coerceAtLeast(0L)
        val remaining = if (showTimer && durationMs != null && positionMs != null && track.isPlaying) {
            (durationMs - positionMs).coerceAtLeast(0L)
        } else {
            null
        }
        val progressSec = if (options.dynamicPlus && durationMs != null && positionMs != null) {
            (positionMs / 1_000L).toInt().coerceAtLeast(0) to (durationMs / 1_000L).toInt().coerceAtLeast(1)
        } else {
            null
        }
        val end = remaining?.let { System.currentTimeMillis() + it } ?: 0L
        val chipText: String? = when {
            options.dynamicPlus -> if (track.isPlaying) {
                if (AppSettings.rustLiveSpectrum.value) {
                    RustSpectrumFeed.liveEqGlyph()
                } else {
                    val frame = PLUS_EQ_FRAMES[eqStep % PLUS_EQ_FRAMES.size]
                    eqStep = (eqStep + 1) % PLUS_EQ_FRAMES.size
                    frame
                }
            } else {
                EQ_PAUSED
            }
            options.indicator == INDICATOR_TIMER -> null
            options.indicator == INDICATOR_TITLE -> compactChipTitle(track.title, context.getString(R.string.app_name))
            options.indicator == INDICATOR_NOTE -> if (track.isPlaying) {
                if (AppSettings.rustLiveSpectrum.value) {
                    "♪ ${RustSpectrumFeed.liveEqGlyph().take(3)}"
                } else {
                    val frame = NOTE_FRAMES[eqStep % NOTE_FRAMES.size]
                    eqStep = (eqStep + 1) % NOTE_FRAMES.size
                    frame
                }
            } else {
                NOTE_PAUSED
            }
            else -> if (track.isPlaying) {
                if (AppSettings.rustLiveSpectrum.value) {
                    RustSpectrumFeed.liveEqGlyph()
                } else {
                    val frame = EQ_FRAMES[eqStep % EQ_FRAMES.size]
                    eqStep = (eqStep + 1) % EQ_FRAMES.size
                    frame
                }
            } else {
                EQ_PAUSED
            }
        }
        val key = listOf(
            track.mediaId,
            track.title,
            track.artist,
            track.artworkUrl,
            track.isPlaying,
            track.isLiked,
            track.hasPrevious,
            track.hasNext,
            options.style,
            options.indicator,
            options.buttons,
            options.colorMode,
            options.customColor,
            options.artStyle,
            options.dynamicPlus,
            remaining != null,
            progressSec?.first ?: -1,
            progressSec?.second ?: -1,
            chipText.orEmpty(),
        ).joinToString("|")
        val artUrl = track.artworkUrl?.takeIf { it.isNotBlank() }
        val wantsArt = options.dynamicPlus || options.artStyle != ART_HIDDEN
        val missingArt = wantsArt && artUrl != null && rawArt == null
        if (!missingArt && key == postedKey && (!showTimer || end == 0L || abs(end - postedEnd) < DRIFT_MS)) return
        ensureChannel(context, manager)

        if (artUrl != rawArtUrl || (wantsArt && artUrl != null && rawArt == null)) {
            val loaded = artUrl?.let { IslandArtwork.bitmap(context, it, ART_PX) }
            rawArt = loaded
            // Keep rawArtUrl unset if the bitmap fetch failed transiently so the next heartbeat retries.
            rawArtUrl = if (loaded != null || artUrl == null) artUrl else null
            cachedArtKey = null
            styledArt = null
            artAccentColor = loaded?.let(::extractAccentColor)
        }

        val resolvedAccent: Int? = when {
            options.dynamicPlus -> artAccentColor ?: options.customColor
            options.colorMode == COLOR_ALBUM -> artAccentColor
            options.colorMode == COLOR_CUSTOM -> options.customColor
            else -> null
        }

        val artKey = "${options.dynamicPlus}:${options.artStyle}:${resolvedAccent ?: options.customColor}"
        if (cachedArtKey != artKey) {
            styledArt = rawArt?.let {
                if (options.dynamicPlus) {
                    styleArtworkDynamicPlus(context, it)
                } else {
                    styleArtwork(it, options.artStyle, resolvedAccent ?: options.customColor)
                }
            }
            cachedArtKey = artKey
        }

        try {
            manager.notify(
                NOTIFICATION_ID,
                build(context, track, styledArt, end, chipText, options, resolvedAccent, progressSec),
            )
            postedKey = if (wantsArt && artUrl != null && styledArt == null) null else key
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

    private fun extractAccentColor(bitmap: Bitmap): Int? = runCatching {
        val palette = Palette.from(bitmap).maximumColorCount(12).generate()
        palette.getVibrantColor(
            palette.getLightVibrantColor(
                palette.getDominantColor(Color.TRANSPARENT),
            ),
        ).takeIf { it != Color.TRANSPARENT }
    }.getOrNull()

    private fun styleArtwork(source: Bitmap, artStyle: Int, accentColor: Int): Bitmap? {
        if (artStyle == ART_HIDDEN) return null
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val rect = Rect(0, 0, size, size)
        val rectF = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val clipPath = Path().apply {
            when (artStyle) {
                ART_CIRCLE -> addOval(rectF, Path.Direction.CW)
                ART_UPCHORD -> addRoundRect(rectF, size * 0.14f, size * 0.14f, Path.Direction.CW)
                else -> addRoundRect(rectF, size * 0.24f, size * 0.24f, Path.Direction.CW)
            }
        }
        canvas.save()
        canvas.clipPath(clipPath)
        val srcLeft = (source.width - size) / 2
        val srcTop = (source.height - size) / 2
        val srcRect = Rect(srcLeft, srcTop, srcLeft + size, srcTop + size)
        canvas.drawBitmap(source, srcRect, rect, paint)
        canvas.restore()

        if (artStyle == ART_UPCHORD) {
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (size * 0.045f).coerceAtLeast(3f)
                color = (accentColor and 0x00FFFFFF) or (0xCC shl 24)
            }
            val inset = border.strokeWidth * 0.5f
            val borderRect = RectF(inset, inset, size - inset, size - inset)
            canvas.drawRoundRect(borderRect, size * 0.14f, size * 0.14f, border)
        } else if (artStyle == ART_CIRCLE) {
            // Subtle vinyl center hole cue for circle art
            val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
                color = 0x55000000
            }
            canvas.drawCircle(size * 0.5f, size * 0.5f, size * 0.08f, hole)
        }
        return out
    }

    /** Dynamic+ artwork: rounded square cover with a mini red UpChord logo badge in the bottom-right corner. */
    private fun styleArtworkDynamicPlus(context: Context, source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val rect = Rect(0, 0, size, size)
        val rectF = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val clipPath = Path().apply {
            addRoundRect(rectF, size * 0.22f, size * 0.22f, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        val srcLeft = (source.width - size) / 2
        val srcTop = (source.height - size) / 2
        canvas.drawBitmap(source, Rect(srcLeft, srcTop, srcLeft + size, srcTop + size), rect, paint)
        canvas.restore()

        // Mini circular UpChord badge in the bottom-right corner
        val badgeR = size * 0.17f
        val cx = size - badgeR - size * 0.03f
        val cy = size - badgeR - size * 0.03f
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF141418.toInt() }
        canvas.drawCircle(cx, cy, badgeR + size * 0.025f, ring)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFA2D48.toInt() }
        canvas.drawCircle(cx, cy, badgeR, fill)
        runCatching { ResourcesCompat.getDrawable(context.resources, R.drawable.ic_logo, null) }
            .getOrNull()
            ?.let { logo ->
                val iconHalf = (badgeR * 0.58f).toInt().coerceAtLeast(4)
                logo.setTint(Color.WHITE)
                logo.setBounds(
                    (cx - iconHalf).toInt(),
                    (cy - iconHalf).toInt(),
                    (cx + iconHalf).toInt(),
                    (cy + iconHalf).toInt(),
                )
                logo.draw(canvas)
            }
        return out
    }

    @RequiresApi(36)
    private fun build(
        context: Context,
        track: MediaWidgetSnapshot,
        art: Bitmap?,
        end: Long,
        chipText: String?,
        options: Options,
        accentColor: Int?,
        progressSec: Pair<Int, Int>? = null,
    ): Notification {
        val title = track.title.ifBlank { context.getString(R.string.app_name) }
        val subtitle = if (options.style == STYLE_MINIMAL) "" else track.artist
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setCategory(Notification.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setContentIntent(openPlayer(context))
            .setRequestPromotedOngoing(true)

        val criticalText = chipText ?: if (end > 0L) null else if (track.isPlaying) "♪" else EQ_PAUSED
        if (criticalText != null) {
            builder.setShortCriticalText(criticalText)
        }

        if (accentColor != null) {
            builder.setColor(accentColor)
        }
        // Android 16/17 Live Updates must NOT call setColorized(true): doing so causes
        // Notification.hasPromotableCharacteristics() to return false and silently prevents
        // promotion to the status bar / OEM Atomic Island / Now Bar chip.
        if ((options.dynamicPlus || options.style == STYLE_UPCHORD) && track.artist.isNotBlank()) {
            builder.setSubText(if (options.dynamicPlus) "Dynamic+" else "UpChord")
        }

        if (progressSec != null) {
            builder.setProgress(progressSec.second, progressSec.first.coerceAtMost(progressSec.second), false)
        }

        if (chipText == null && end > 0L) {
            builder.setWhen(end)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        } else {
            builder.setShowWhen(false)
        }

        if (art != null && (options.dynamicPlus || options.artStyle != ART_HIDDEN)) {
            builder.setLargeIcon(Icon.createWithBitmap(art))
        }

        if (options.dynamicPlus) {
            val likeIcon = if (track.isLiked) R.drawable.ic_widget_star_filled else R.drawable.ic_widget_star
            builder.addAction(
                action(context, likeIcon, R.string.like, MediaWidgetActions.ACTION_LIKE),
            )
            builder.addAction(
                action(context, R.drawable.ic_widget_previous, R.string.island_previous, MediaWidgetActions.ACTION_PREVIOUS),
            )
            builder.addAction(playPauseAction(context, track.isPlaying))
            builder.addAction(
                action(context, R.drawable.ic_widget_next, R.string.island_next_track, MediaWidgetActions.ACTION_NEXT),
            )
        } else {
            when (options.buttons) {
                BUTTONS_FULL -> {
                    builder.addAction(
                        action(context, R.drawable.ic_widget_previous, R.string.island_previous, MediaWidgetActions.ACTION_PREVIOUS),
                    )
                    builder.addAction(playPauseAction(context, track.isPlaying))
                    builder.addAction(
                        action(context, R.drawable.ic_widget_next, R.string.island_next_track, MediaWidgetActions.ACTION_NEXT),
                    )
                }
                BUTTONS_PLAY_ONLY -> {
                    builder.addAction(playPauseAction(context, track.isPlaying))
                }
                BUTTONS_NONE -> Unit
            }
        }

        return builder.build()
    }

    private fun playPauseAction(context: Context, isPlaying: Boolean): Notification.Action =
        if (isPlaying) {
            action(context, R.drawable.ic_widget_pause, R.string.island_pause, MediaWidgetActions.ACTION_TOGGLE)
        } else {
            action(context, R.drawable.ic_widget_play, R.string.island_play, MediaWidgetActions.ACTION_TOGGLE)
        }

    private fun action(context: Context, icon: Int, label: Int, action: String): Notification.Action =
        Notification.Action.Builder(
            Icon.createWithResource(context, icon),
            context.getString(label),
            MediaWidgetActions.pendingIntent(context, action),
        ).build()

    /**
     * Keeps the status-bar chip compact and uniform across songs so long titles
     * never stretch the System Dynamic Island across the status bar.
     */
    private fun compactChipTitle(raw: String, fallback: String): String {
        val cleaned = raw
            .replace(CHIP_BRACKET_RE, "")
            .trim()
            .ifBlank { fallback.trim() }
        if (cleaned.length <= MAX_CHIP_TITLE_CHARS) return cleaned
        return cleaned.take(MAX_CHIP_TITLE_CHARS - 1).trimEnd() + "…"
    }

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
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.island_live_channel_description)
                setShowBadge(false)
            },
        )
    }
}

package com.serdarkavri.upchord.ui.lockscreen

import android.app.Application
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.ui.island.DynamicIsland
import com.serdarkavri.upchord.ui.island.IslandArtwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Dynamically sets the device's Lock Screen / Home Screen wallpaper to the
 * currently playing track's full-resolution album artwork, and automatically
 * restores the user's original wallpaper when playback ends, pauses for an
 * idle grace window, or when the feature is turned off.
 */
object AlbumWallpaperController {
    const val TARGET_LOCK = 0
    const val TARGET_HOME = 1
    const val TARGET_BOTH = 2

    private const val PREFS_NAME = "upchord_album_wallpaper"
    private const val KEY_ACTIVE = "wp_active"
    private const val KEY_APPLIED_FLAGS = "wp_applied_flags"
    private const val FILE_USER_BACKUP = "upchord_wp_backup_user.jpg"
    private const val FILE_AUTO_HOME = "upchord_wp_backup_home.jpg"
    private const val FILE_AUTO_LOCK = "upchord_wp_backup_lock.jpg"

    private const val PAUSE_RESTORE_DELAY_MS = 4_000L
    private const val ENDED_RESTORE_DELAY_MS = 500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var app: Application? = null
    private var watcherJob: Job? = null
    private var pendingRestoreJob: Job? = null
    private var applyJob: Job? = null

    private var lastAppliedKey: String? = null

    private val _hasOriginalBackup = MutableStateFlow(false)
    val hasOriginalBackup: StateFlow<Boolean> = _hasOriginalBackup.asStateFlow()

    fun init(application: Application) {
        if (app != null) return
        app = application
        refreshBackupState(application)

        // Recover immediately if a previous session was killed while dynamic wallpaper was active
        if (isDynamicActive(application) && !DynamicIsland.currentTrack.value.isPlaying) {
            scope.launch { restoreOriginalInternal(application) }
        }

        watcherJob = scope.launch {
            combine(
                AppSettings.albumWallpaperEnabled,
                AppSettings.albumWallpaperTarget,
                AppSettings.albumWallpaperBlur,
                DynamicIsland.currentTrack,
            ) { enabled, target, blur, track ->
                StateSnapshot(enabled, target, blur, track.hasTrack, track.isPlaying, track.artworkUrl)
            }.collect { state ->
                handleState(application, state)
            }
        }
    }

    private data class StateSnapshot(
        val enabled: Boolean,
        val target: Int,
        val blur: Boolean,
        val hasTrack: Boolean,
        val isPlaying: Boolean,
        val artworkUrl: String?,
    )

    fun refreshBackupState(context: Context) {
        _hasOriginalBackup.value = hasAnyBackup(context)
    }

    fun hasAnyBackup(context: Context): Boolean {
        val dir = context.filesDir
        return File(dir, FILE_USER_BACKUP).exists() ||
            File(dir, FILE_AUTO_HOME).exists() ||
            File(dir, FILE_AUTO_LOCK).exists()
    }

    /**
     * Saves a user-chosen image from Android's Photo Picker as the original
     * wallpaper backup (required on Android 13+ where reading the current
     * system wallpaper is restricted for non-system apps).
     */
    fun saveUserOriginalWallpaper(context: Context, uri: Uri, onComplete: (Boolean) -> Unit = {}) {
        scope.launch {
            val ok = runCatching {
                val input = context.contentResolver.openInputStream(uri) ?: return@runCatching false
                val decoded = input.use { BitmapFactory.decodeStream(it) } ?: return@runCatching false
                val outFile = File(context.filesDir, FILE_USER_BACKUP)
                FileOutputStream(outFile).use { fos ->
                    decoded.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                }
                decoded.recycle()
                true
            }.getOrDefault(false)
            refreshBackupState(context)
            withContext(Dispatchers.Main) { onComplete(ok) }
        }
    }

    /** Attempts an automatic silent backup on Android versions/devices that allow reading the wallpaper. */
    fun tryAutoBackup(context: Context) {
        scope.launch {
            tryAutoBackupInternal(context)
            refreshBackupState(context)
        }
    }

    /** Immediately restores the backed-up original wallpaper. */
    fun restoreNow(context: Context) {
        pendingRestoreJob?.cancel()
        applyJob?.cancel()
        lastAppliedKey = null
        scope.launch {
            restoreOriginalInternal(context)
        }
    }

    /**
     * Called when PlaybackService is stopped or swiped away from Recents so the
     * lock screen wallpaper never stays stuck on the last album cover.
     */
    fun onPlaybackStopped(context: Context) {
        if (!isDynamicActive(context)) return
        pendingRestoreJob?.cancel()
        applyJob?.cancel()
        lastAppliedKey = null
        scope.launch {
            restoreOriginalInternal(context)
        }
    }

    private fun handleState(context: Context, state: StateSnapshot) {
        if (!state.enabled) {
            pendingRestoreJob?.cancel()
            applyJob?.cancel()
            lastAppliedKey = null
            if (isDynamicActive(context)) {
                scope.launch { restoreOriginalInternal(context) }
            }
            return
        }

        if (state.hasTrack && state.isPlaying && !state.artworkUrl.isNullOrBlank()) {
            pendingRestoreJob?.cancel()
            val fullResUrl = lockScreenFullResArtworkUrl(state.artworkUrl) ?: state.artworkUrl
            val key = "$fullResUrl|${state.target}|${state.blur}"
            if (key == lastAppliedKey && isDynamicActive(context)) return

            applyJob?.cancel()
            applyJob = scope.launch {
                applyTrackArtwork(context, fullResUrl, state.target, state.blur, key)
            }
        } else if (isDynamicActive(context)) {
            applyJob?.cancel()
            pendingRestoreJob?.cancel()
            val waitMs = if (state.hasTrack) PAUSE_RESTORE_DELAY_MS else ENDED_RESTORE_DELAY_MS
            pendingRestoreJob = scope.launch {
                delay(waitMs)
                lastAppliedKey = null
                restoreOriginalInternal(context)
            }
        }
    }

    private suspend fun applyTrackArtwork(
        context: Context,
        fullResUrl: String,
        target: Int,
        blur: Boolean,
        key: String,
    ) {
        // Ensure original wallpaper is backed up before the very first overwrite
        if (!hasAnyBackup(context)) {
            tryAutoBackupInternal(context)
            refreshBackupState(context)
        }

        val source = IslandArtwork.bitmap(context, fullResUrl, 2048) ?: return
        val prepared = withContext(Dispatchers.Default) {
            val cropped = centerCropToScreen(context, source)
            if (blur) {
                val blurred = fastSoftBlur(cropped)
                if (blurred !== cropped) cropped.recycle()
                blurred
            } else {
                cropped
            }
        }

        val rawFlags = targetToFlags(target)
        // On Android 13+ without a user-selected backup photo, never overwrite FLAG_SYSTEM
        // because only FLAG_LOCK can be cleanly reverted via WallpaperManager.clear(FLAG_LOCK).
        val flags = if (!hasAnyBackup(context) && (rawFlags and WallpaperManager.FLAG_SYSTEM) != 0) {
            WallpaperManager.FLAG_LOCK
        } else {
            rawFlags
        }
        val wm = WallpaperManager.getInstance(context)
        val success = runCatching {
            wm.setBitmap(prepared, null, true, flags)
            true
        }.getOrDefault(false)

        if (prepared !== source) {
            prepared.recycle()
        }

        if (success) {
            lastAppliedKey = key
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val prevFlags = prefs.getInt(KEY_APPLIED_FLAGS, 0)
            prefs.edit()
                .putBoolean(KEY_ACTIVE, true)
                .putInt(KEY_APPLIED_FLAGS, prevFlags or flags)
                .apply()
        }
    }

    private fun restoreOriginalInternal(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val appliedFlags = prefs.getInt(KEY_APPLIED_FLAGS, WallpaperManager.FLAG_LOCK)
        val wm = WallpaperManager.getInstance(context)
        val dir = context.filesDir

        val userBackup = File(dir, FILE_USER_BACKUP)
        val autoHome = File(dir, FILE_AUTO_HOME)
        val autoLock = File(dir, FILE_AUTO_LOCK)

        var restored = false
        if (userBackup.exists()) {
            val bmp = runCatching { BitmapFactory.decodeFile(userBackup.absolutePath) }.getOrNull()
            if (bmp != null) {
                runCatching {
                    wm.setBitmap(bmp, null, true, appliedFlags)
                    restored = true
                }
                bmp.recycle()
            }
        } else {
            if ((appliedFlags and WallpaperManager.FLAG_SYSTEM) != 0 && autoHome.exists()) {
                val bmp = runCatching { BitmapFactory.decodeFile(autoHome.absolutePath) }.getOrNull()
                if (bmp != null) {
                    runCatching {
                        wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_SYSTEM)
                        restored = true
                    }
                    bmp.recycle()
                }
            }
            if ((appliedFlags and WallpaperManager.FLAG_LOCK) != 0) {
                val lockFile = if (autoLock.exists()) autoLock else autoHome
                if (lockFile.exists()) {
                    val bmp = runCatching { BitmapFactory.decodeFile(lockFile.absolutePath) }.getOrNull()
                    if (bmp != null) {
                        runCatching {
                            wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_LOCK)
                            restored = true
                        }
                        bmp.recycle()
                    }
                }
            }
        }

        // Android 13+ fallback: if no backup bitmap was saved (system restricted reading
        // the original wallpaper), clear FLAG_LOCK so Android immediately reverts the lock
        // screen back to the user's home/system wallpaper instead of leaving the cover stuck.
        if (!restored && (appliedFlags and WallpaperManager.FLAG_LOCK) != 0) {
            runCatching {
                wm.clear(WallpaperManager.FLAG_LOCK)
                restored = true
            }
        }

        if (restored) {
            prefs.edit()
                .putBoolean(KEY_ACTIVE, false)
                .putInt(KEY_APPLIED_FLAGS, 0)
                .apply()
        }
    }

    private fun tryAutoBackupInternal(context: Context) {
        val wm = WallpaperManager.getInstance(context)
        val dir = context.filesDir

        // 1. Try reading home screen wallpaper
        if (!File(dir, FILE_AUTO_HOME).exists()) {
            runCatching {
                val pfd = wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)
                if (pfd != null) {
                    pfd.use { fd ->
                        val bmp = BitmapFactory.decodeFileDescriptor(fd.fileDescriptor)
                        if (bmp != null) {
                            FileOutputStream(File(dir, FILE_AUTO_HOME)).use { fos ->
                                bmp.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                            }
                            bmp.recycle()
                        }
                    }
                } else {
                    val d = wm.drawable
                    if (d is BitmapDrawable && d.bitmap != null) {
                        FileOutputStream(File(dir, FILE_AUTO_HOME)).use { fos ->
                            d.bitmap.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                        }
                    }
                }
            }
        }

        // 2. Try reading lock screen wallpaper
        if (!File(dir, FILE_AUTO_LOCK).exists()) {
            runCatching {
                val pfd = wm.getWallpaperFile(WallpaperManager.FLAG_LOCK)
                if (pfd != null) {
                    pfd.use { fd ->
                        val bmp = BitmapFactory.decodeFileDescriptor(fd.fileDescriptor)
                        if (bmp != null) {
                            FileOutputStream(File(dir, FILE_AUTO_LOCK)).use { fos ->
                                bmp.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                            }
                            bmp.recycle()
                        }
                    }
                }
            }
        }
    }

    private fun isDynamicActive(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, false)
    }

    private fun targetToFlags(target: Int): Int {
        return when (target) {
            TARGET_HOME -> WallpaperManager.FLAG_SYSTEM
            TARGET_BOTH -> WallpaperManager.FLAG_LOCK or WallpaperManager.FLAG_SYSTEM
            else -> WallpaperManager.FLAG_LOCK
        }
    }

    private fun centerCropToScreen(context: Context, source: Bitmap): Bitmap {
        val dm = context.resources.displayMetrics
        val rawW = dm.widthPixels.coerceAtLeast(720)
        val rawH = dm.heightPixels.coerceAtLeast(1280)
        val scaleDown = max(rawW / 1440f, rawH / 3200f).coerceAtLeast(1f)
        val outW = (rawW / scaleDown).roundToInt().coerceAtLeast(360)
        val outH = (rawH / scaleDown).roundToInt().coerceAtLeast(640)

        val scale = max(outW.toFloat() / source.width.toFloat(), outH.toFloat() / source.height.toFloat())
        val cropW = (outW / scale).roundToInt().coerceIn(1, source.width)
        val cropH = (outH / scale).roundToInt().coerceIn(1, source.height)
        val left = ((source.width - cropW) / 2).coerceAtLeast(0)
        val top = ((source.height - cropH) / 2).coerceAtLeast(0)

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(
            source,
            Rect(left, top, left + cropW, top + cropH),
            Rect(0, 0, outW, outH),
            null,
        )
        return out
    }

    private fun fastSoftBlur(source: Bitmap): Bitmap {
        // Downscale -> 3-pass separable box blur -> upscale for smooth wallpaper readability
        val sw = (source.width / 8).coerceAtLeast(48)
        val sh = (source.height / 8).coerceAtLeast(80)
        val small = Bitmap.createScaledBitmap(source, sw, sh, true)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        val tmp = IntArray(sw * sh)

        repeat(3) {
            for (y in 0 until sh) {
                val row = y * sw
                for (x in 0 until sw) {
                    val l = px[row + (x - 1).coerceAtLeast(0)]
                    val m = px[row + x]
                    val r = px[row + (x + 1).coerceAtMost(sw - 1)]
                    val rr = (((l ushr 16) and 0xFF) + (((m ushr 16) and 0xFF) shl 1) + ((r ushr 16) and 0xFF)) shr 2
                    val gg = (((l ushr 8) and 0xFF) + (((m ushr 8) and 0xFF) shl 1) + ((r ushr 8) and 0xFF)) shr 2
                    val bb = ((l and 0xFF) + ((m and 0xFF) shl 1) + (r and 0xFF)) shr 2
                    tmp[row + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
            }
            for (y in 0 until sh) {
                val up = (y - 1).coerceAtLeast(0) * sw
                val mid = y * sw
                val dn = (y + 1).coerceAtMost(sh - 1) * sw
                for (x in 0 until sw) {
                    val u = tmp[up + x]
                    val m = tmp[mid + x]
                    val d = tmp[dn + x]
                    val rr = (((u ushr 16) and 0xFF) + (((m ushr 16) and 0xFF) shl 1) + ((d ushr 16) and 0xFF)) shr 2
                    val gg = (((u ushr 8) and 0xFF) + (((m ushr 8) and 0xFF) shl 1) + ((d ushr 8) and 0xFF)) shr 2
                    val bb = ((u and 0xFF) + ((m and 0xFF) shl 1) + (d and 0xFF)) shr 2
                    px[mid + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
            }
        }
        small.setPixels(px, 0, sw, 0, 0, sw, sh)
        val upscaled = Bitmap.createScaledBitmap(small, source.width, source.height, true)
        if (small !== upscaled) small.recycle()
        return upscaled
    }
}

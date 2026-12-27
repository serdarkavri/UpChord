package com.serdarkavri.upchord.ui.lockscreen

import android.app.ActivityOptions
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.DebugLog
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.ui.island.DynamicIsland
import com.serdarkavri.upchord.ui.island.IslandPlayer
import com.serdarkavri.upchord.widget.MediaWidgetSnapshot

/**
 * Watches screen-off / screen-on transitions and launches the full-screen
 * [LockScreenPlayerActivity] over the keyguard while music is playing and
 * [AppSettings.lockScreenPlayer] is enabled — even when UpChord is in the
 * background.
 *
 * Uses an isolated `taskAffinity` activity combined with Android 14–17 BAL
 * opt-in (`MODE_BACKGROUND_ACTIVITY_START_ALLOWED`) and Android's official
 * silent `fullScreenIntent` notification path on both screen-off (once keyguard
 * engages) and screen-on so Samsung One UI / Android 14–17 never drops the
 * lock screen player from the background.
 */
object LockScreenController {
    private const val TAG = "LockScreen"

    // Clock layout styles
    const val CLOCK_COMPACT = 0
    const val CLOCK_LIQUID_GLASS = 1
    const val CLOCK_LARGE_GLASS = CLOCK_LIQUID_GLASS
    const val CLOCK_IOS_CLASSIC = 2
    const val CLOCK_MATERIAL_EXPRESSIVE = 3
    const val CLOCK_STYLE_COUNT = 4

    // Clock font families
    const val FONT_IOS = 0
    const val FONT_EXPRESSIVE = 1
    const val FONT_SERIF = 2
    const val FONT_MONO = 3

    // Clock color modes
    const val COLOR_WHITE = 0
    const val COLOR_ALBUM = 1
    const val COLOR_GRADIENT = 2

    private const val LAUNCH_CHANNEL_ID = "upchord_lock_screen_player"
    private const val BASE_NOTIFICATION_ID = 7419

    private val mainHandler = Handler(Looper.getMainLooper())
    private var retryRunnable: Runnable? = null
    private var screenOffFollowUpRunnable: Runnable? = null
    private var nextNotificationId = BASE_NOTIFICATION_ID
    private var lastNotificationId = 0

    private var app: Application? = null
    private var receiverRegistered = false

    fun init(application: Application) {
        if (app != null) return
        app = application
        if (receiverRegistered) return
        receiverRegistered = true

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(
            application,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> maybeShow(application, fromScreenOn = false)
                        Intent.ACTION_SCREEN_ON -> maybeShow(application, fromScreenOn = true)
                    }
                }
            },
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    /** Live snapshot of the Android permissions that enable background lock-screen display. */
    data class PermissionStatus(
        val fullScreenIntent: Boolean,
        val overlay: Boolean,
        val batteryUnrestricted: Boolean,
    ) {
        val isBackgroundReady: Boolean get() = fullScreenIntent || overlay
        val allGranted: Boolean get() = fullScreenIntent && overlay && batteryUnrestricted
    }

    fun checkPermissions(context: Context): PermissionStatus {
        val fsi = if (Build.VERSION.SDK_INT >= 34) {
            context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
        } else {
            true
        }
        val overlay = Settings.canDrawOverlays(context)
        val battery = runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
        return PermissionStatus(
            fullScreenIntent = fsi,
            overlay = overlay,
            batteryUnrestricted = battery,
        )
    }

    fun openFullScreenIntentSettings(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        if (Build.VERSION.SDK_INT >= 34) {
            val opened = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkgUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
                true
            }.getOrDefault(false)
            if (opened) return
        }
        openAppDetailsSettings(context)
    }

    fun openOverlaySettings(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val opened = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            true
        }.getOrDefault(false)
        if (!opened) openAppDetailsSettings(context)
    }

    fun openBatterySettings(context: Context) {
        val opened = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            true
        }.getOrDefault(false)
        if (!opened) openAppDetailsSettings(context)
    }

    private fun openAppDetailsSettings(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    /**
     * Prompts for Android 14+ Full-Screen Intent permission (always required for
     * reliable background lock-screen launch on Android 14–17 / One UI, even if
     * Overlay permission is already granted for Dynamic Island).
     */
    fun requestPermissionIfNeeded(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        if (Build.VERSION.SDK_INT >= 34) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.canUseFullScreenIntent() != true) {
                val opened = runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkgUri).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                    true
                }.getOrDefault(false)
                if (opened) return
            }
        }
        if (!Settings.canDrawOverlays(context)) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }
        }
    }

    fun cancelLaunchNotification(context: Context) {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
        screenOffFollowUpRunnable?.let { mainHandler.removeCallbacks(it) }
        screenOffFollowUpRunnable = null
        val id = lastNotificationId
        if (id != 0) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(id)
            }
            lastNotificationId = 0
        }
    }

    private fun maybeShow(application: Application, fromScreenOn: Boolean) {
        if (!AppSettings.lockScreenPlayer.value) return
        val live = DynamicIsland.currentTrack.value
        val track = if (live.hasTrack) live else MediaWidgetSnapshot.load(application)
        val playing = track.isPlaying || (IslandPlayer.playing.value == true)
        if (!track.hasTrack || !playing) return

        val km = application.getSystemService(KeyguardManager::class.java)
        if (fromScreenOn && km?.isKeyguardLocked != true) return
        if (fromScreenOn && LockScreenPlayerActivity.isVisible) return

        val intent = buildLaunchIntent(application)

        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
        screenOffFollowUpRunnable?.let { mainHandler.removeCallbacks(it) }
        screenOffFollowUpRunnable = null

        dispatchLaunch(application, intent, track, fromScreenOn)

        if (!fromScreenOn) {
            // Keyguard often engages ~200–350 ms after ACTION_SCREEN_OFF; fire a
            // follow-up fullScreenIntent once locked so the activity is already
            // waiting on top the instant the user wakes the phone.
            val followUp = Runnable {
                screenOffFollowUpRunnable = null
                if (LockScreenPlayerActivity.isVisible) return@Runnable
                if (!AppSettings.lockScreenPlayer.value) return@Runnable
                val currentKm = application.getSystemService(KeyguardManager::class.java)
                if (currentKm?.isKeyguardLocked != true) return@Runnable
                dispatchLaunch(application, buildLaunchIntent(application), track, fromScreenOn = false, isRetry = true)
            }
            screenOffFollowUpRunnable = followUp
            mainHandler.postDelayed(followUp, 350L)
        } else {
            // One UI / Android 14–17 occasionally drops the first launch during
            // screen-wake; verify 180 ms later if still not visible.
            val retry = Runnable {
                retryRunnable = null
                if (LockScreenPlayerActivity.isVisible) return@Runnable
                if (!AppSettings.lockScreenPlayer.value) return@Runnable
                val currentKm = application.getSystemService(KeyguardManager::class.java)
                if (currentKm?.isKeyguardLocked != true) return@Runnable
                dispatchLaunch(application, buildLaunchIntent(application), track, fromScreenOn = true, isRetry = true)
            }
            retryRunnable = retry
            mainHandler.postDelayed(retry, 180L)
        }
    }

    private fun buildLaunchIntent(application: Application): Intent =
        Intent(application, LockScreenPlayerActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
            )
            putExtra(LockScreenPlayerActivity.EXTRA_PREVIEW, false)
        }

    private fun backgroundActivityOptions(): Bundle? {
        if (Build.VERSION.SDK_INT < 34) return null
        @Suppress("DEPRECATION")
        return ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
            )
            .toBundle()
    }

    private fun dispatchLaunch(
        application: Application,
        intent: Intent,
        track: MediaWidgetSnapshot,
        fromScreenOn: Boolean,
        isRetry: Boolean = false,
    ) {
        val hasOverlay = Settings.canDrawOverlays(application)
        val nm = application.getSystemService(NotificationManager::class.java)
        val hasFsi = Build.VERSION.SDK_INT < 34 || (nm?.canUseFullScreenIntent() == true)
        DebugLog.d(
            TAG,
            "dispatch(screenOn=$fromScreenOn, retry=$isRetry, overlay=$hasOverlay, fsi=$hasFsi, visible=${LockScreenPlayerActivity.isVisible})",
        )

        // 1) Prefer silent direct / PendingIntent launch with Android 14+ BAL opt-in
        // when Overlay permission is granted — avoids posting any notification at all.
        if (hasOverlay || !fromScreenOn) {
            val balOpts = backgroundActivityOptions()
            val piSent = if (Build.VERSION.SDK_INT >= 34 && balOpts != null) {
                runCatching {
                    val pi = PendingIntent.getActivity(
                        application,
                        BASE_NOTIFICATION_ID + 2001,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    pi.send(application, 0, null, null, null, null, balOpts)
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            if (!piSent) {
                runCatching { application.startActivity(intent, balOpts) }
            }
        }

        // 2) Official Android 14–17 lock-screen path: silent fullScreenIntent
        // (uses CATEGORY_TRANSPORT, never CATEGORY_ALARM, so One UI never pauses music).
        if (hasFsi && (!hasOverlay || isRetry)) {
            postFullScreenLaunch(application, intent, track)
        }
    }

    private fun postFullScreenLaunch(
        application: Application,
        intent: Intent,
        track: MediaWidgetSnapshot,
    ) {
        val nm = application.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 34 && !nm.canUseFullScreenIntent()) return

        ensureLaunchChannel(nm)

        // Cancel any previous helper notification and rotate the ID so Android 14–17 / One UI
        // always treats this as a fresh fullScreenIntent rather than an in-place update.
        if (lastNotificationId != 0) {
            runCatching { nm.cancel(lastNotificationId) }
        }
        val notifId = nextNotificationId++
        if (nextNotificationId > BASE_NOTIFICATION_ID + 1000) {
            nextNotificationId = BASE_NOTIFICATION_ID
        }
        lastNotificationId = notifId

        val pendingIntent = PendingIntent.getActivity(
            application,
            notifId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(application, LAUNCH_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(track.title.ifBlank { application.getString(R.string.app_name) })
            .setContentText(track.artist)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(0)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setAutoCancel(true)
            .setTimeoutAfter(4_000L)
            .setFullScreenIntent(pendingIntent, true)
            .build()

        runCatching { nm.notify(notifId, notification) }
    }

    private fun ensureLaunchChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(LAUNCH_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            LAUNCH_CHANNEL_ID,
            "Lock Screen Player",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    /** Opens the lock screen player immediately so the listener can preview and pick a clock style. */
    fun openPreview(context: Context) {
        runCatching {
            context.startActivity(
                Intent(context, LockScreenPlayerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(LockScreenPlayerActivity.EXTRA_PREVIEW, true)
                },
            )
        }
    }
}

package com.serdarkavri.upchord.ui.lockscreen

import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.ui.island.DynamicIsland
import com.serdarkavri.upchord.ui.island.IslandPlayer

/**
 * Watches screen-off / screen-on / unlock transitions and launches the
 * full-screen [LockScreenPlayerActivity] over the keyguard while music is
 * playing and [AppSettings.lockScreenPlayer] is enabled.
 */
object LockScreenController {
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
                        Intent.ACTION_SCREEN_OFF -> maybeShow(application, requireKeyguard = false)
                        Intent.ACTION_SCREEN_ON -> maybeShow(application, requireKeyguard = true)
                    }
                }
            },
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun maybeShow(application: Application, requireKeyguard: Boolean) {
        if (!AppSettings.lockScreenPlayer.value) return
        val track = DynamicIsland.currentTrack.value
        val playing = track.isPlaying || (IslandPlayer.playing.value == true)
        if (!track.hasTrack || !playing) return
        if (requireKeyguard) {
            val km = application.getSystemService(KeyguardManager::class.java)
            if (km?.isKeyguardLocked != true) return
        }
        runCatching {
            application.startActivity(
                Intent(application, LockScreenPlayerActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                    )
                    putExtra(LockScreenPlayerActivity.EXTRA_PREVIEW, false)
                },
            )
        }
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

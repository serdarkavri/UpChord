package com.serdarkavri.upchord.ui.lockscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.serdarkavri.upchord.MainActivity
import com.serdarkavri.upchord.playback.PlayerDeepLink
import com.serdarkavri.upchord.ui.island.IslandPlayer
import com.serdarkavri.upchord.ui.theme.UpChordTheme

/**
 * Full-screen iOS-style lock screen music player displayed over the keyguard
 * without requiring unlock. Automatically dismisses when the user unlocks
 * the device (unless opened in Settings preview mode) or swipes up.
 */
class LockScreenPlayerActivity : ComponentActivity() {
    companion object {
        const val EXTRA_PREVIEW = "extra_lock_screen_preview"
    }

    private var previewMode = false
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        previewMode = intent?.getBooleanExtra(EXTRA_PREVIEW, false) == true
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        configureSystemBars()

        if (!previewMode) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_PRESENT) {
                        finishAndRemoveTask()
                    }
                }
            }
            unlockReceiver = receiver
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }

        setContent {
            UpChordTheme(darkTheme = true) {
                LockScreenPlayerScreen(
                    previewMode = previewMode,
                    onDismiss = { finish() },
                    onOpenPlayer = {
                        runCatching {
                            startActivity(
                                Intent(this, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    .putExtra(PlayerDeepLink.EXTRA_OPEN_PLAYER, true),
                            )
                        }
                        finish()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        previewMode = intent.getBooleanExtra(EXTRA_PREVIEW, false)
    }

    override fun onStart() {
        super.onStart()
        IslandPlayer.acquire(this)
    }

    override fun onStop() {
        IslandPlayer.release()
        super.onStop()
    }

    override fun onDestroy() {
        unlockReceiver?.let { runCatching { unregisterReceiver(it) } }
        unlockReceiver = null
        super.onDestroy()
    }

    private fun configureSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.navigationBars())
    }
}

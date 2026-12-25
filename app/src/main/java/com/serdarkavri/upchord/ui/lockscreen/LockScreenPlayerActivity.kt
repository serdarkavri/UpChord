package com.serdarkavri.upchord.ui.lockscreen

import android.app.KeyguardManager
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
 * without requiring unlock. Swiping up or tapping the home bar requests direct
 * keyguard dismissal (PIN / biometric prompt or instant unlock) instead of
 * dropping the user back onto a second system lock screen.
 */
class LockScreenPlayerActivity : ComponentActivity() {
    companion object {
        const val EXTRA_PREVIEW = "extra_lock_screen_preview"

        @Volatile
        internal var isVisible: Boolean = false
            private set
    }

    private var previewMode = false
    private var unlockReceiver: BroadcastReceiver? = null
    private var dismissInProgress = false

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
        LockScreenController.cancelLaunchNotification(this)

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
                    onDismiss = { dismissAndUnlock(openPlayer = false) },
                    onOpenPlayer = { dismissAndUnlock(openPlayer = true) },
                )
            }
        }
    }

    private fun dismissAndUnlock(openPlayer: Boolean) {
        if (previewMode) {
            if (openPlayer) launchMainPlayer()
            finish()
            return
        }

        val km = getSystemService(KeyguardManager::class.java)
        if (km == null || !km.isKeyguardLocked) {
            if (openPlayer) launchMainPlayer()
            finishAndRemoveTask()
            return
        }

        if (dismissInProgress) return
        dismissInProgress = true

        km.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    dismissInProgress = false
                    if (openPlayer) launchMainPlayer()
                    finishAndRemoveTask()
                }

                override fun onDismissCancelled() {
                    dismissInProgress = false
                }

                override fun onDismissError() {
                    dismissInProgress = false
                    if (openPlayer) launchMainPlayer()
                    finish()
                }
            },
        )
    }

    private fun launchMainPlayer() {
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(PlayerDeepLink.EXTRA_OPEN_PLAYER, true),
            )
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

    override fun onResume() {
        super.onResume()
        isVisible = true
        LockScreenController.cancelLaunchNotification(this)
    }

    override fun onPause() {
        isVisible = false
        super.onPause()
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

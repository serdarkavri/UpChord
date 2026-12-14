package com.serdarkavri.upchord.ui.island

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat

/**
 * The phone's own Dynamic Island.
 *
 * It is what YouTube Music gets: the phone's media player in the status bar
 * chip and the Now Bar, built by the system from the playback service's media
 * session and notification. UpChord posts nothing of its own for it.
 *
 * Earlier versions posted a separate Android 16 Live Update beside the media
 * notification, which the phone drew as a plain card that looked nothing like
 * its media player. What is left here takes down one a previous version left
 * posted.
 */
internal object IslandLiveUpdate {
    /** The id the Live Update of earlier versions was posted under. */
    private const val NOTIFICATION_ID = 0x15A4D

    private var cleared = false

    /** Whether this Android draws media sessions as an island of its own. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 36

    /** Whether notifications are on for the app: the media notification the island is built from needs them. */
    fun notificationsEnabled(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** Takes down a Live Update an earlier version left up. Cheap after the first call. */
    fun hide(context: Context) {
        if (cleared) return
        clear(context)
    }

    /** Takes down the Live Update an earlier version posted, whether or not this process posted it. */
    fun clear(context: Context) {
        cleared = true
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}

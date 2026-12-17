package com.serdarkavri.upchord.playback.smart

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.serdarkavri.upchord.MainActivity
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.playback.PlayerDeepLink
import com.serdarkavri.upchord.ui.island.IslandArtwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Foreground microphone service for Rust Shazam song recognition.
 *
 * Keeps listening even when the user switches to Instagram, TikTok, YouTube, or
 * minimizes UpChord, displaying an ongoing "Listening..." notification with a
 * Cancel action and posting a heads-up result notification with artwork, Play,
 * and Share actions as soon as a track is matched.
 */
class ShazamBackgroundService : Service() {

    data class SessionState(
        val listening: Boolean = false,
        val amplitude: Float = 0f,
        val statusText: String = "",
        val stage: Int = 0,
        val outcome: RustShazamEngine.Outcome? = null,
    )

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var listenJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRecognition()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    _state.update {
                        it.copy(
                            listening = false,
                            amplitude = 0f,
                            outcome = RustShazamEngine.Outcome.Error(getString(R.string.shazam_permission_needed)),
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                startRecognition()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecognition() {
        listenJob?.cancel()
        _state.value = SessionState(
            listening = true,
            amplitude = 0.1f,
            statusText = getString(R.string.shazam_searching_match),
            stage = 0,
            outcome = null,
        )

        val initialNotif = buildListeningNotification(stage = 0)
        val startedFg = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(
                    NOTIF_ID_LISTENING,
                    initialNotif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIF_ID_LISTENING, initialNotif)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed to start foreground microphone service: ${err.message}")
        }.getOrDefault(false)

        if (!startedFg) {
            _state.update {
                it.copy(
                    listening = false,
                    amplitude = 0f,
                    outcome = RustShazamEngine.Outcome.Error(getString(R.string.shazam_mic_init_failed)),
                )
            }
            stopSelf()
            return
        }

        listenJob = scope.launch {
            try {
                val res = RustShazamEngine.recognizeFromMic(
                    context = applicationContext,
                    onAmplitude = { amp ->
                        _state.update { it.copy(amplitude = amp) }
                    },
                    onStatus = { status ->
                        _state.update { it.copy(statusText = status) }
                    },
                    onStage = { stage ->
                        _state.update { it.copy(stage = stage) }
                        if (stage > 0) {
                            updateListeningNotification(stage)
                        }
                    },
                )
                _state.update {
                    it.copy(
                        listening = false,
                        amplitude = 0f,
                        outcome = res,
                    )
                }
                when (res) {
                    is RustShazamEngine.Outcome.Matched -> {
                        val topSong = res.songs.firstOrNull()
                        if (topSong != null) {
                            postMatchNotification(topSong)
                        }
                    }
                    is RustShazamEngine.Outcome.NoMatch -> {
                        if (!sheetVisible) {
                            postNoMatchNotification()
                        }
                    }
                    is RustShazamEngine.Outcome.Error -> Unit
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(listening = false, amplitude = 0f) }
            } finally {
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun stopRecognition() {
        listenJob?.cancel()
        listenJob = null
        _state.update { it.copy(listening = false, amplitude = 0f) }
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val listeningChannel = NotificationChannel(
            CHANNEL_LISTENING,
            getString(R.string.shazam_channel_listening),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        val resultChannel = NotificationChannel(
            CHANNEL_RESULT,
            getString(R.string.shazam_channel_result),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            enableVibration(true)
            setShowBadge(true)
        }
        nm.createNotificationChannel(listeningChannel)
        nm.createNotificationChannel(resultChannel)
    }

    private fun updateListeningNotification(stage: Int) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIF_ID_LISTENING, buildListeningNotification(stage)) }
    }

    private fun buildListeningNotification(stage: Int): Notification {
        val title = if (stage >= 1) {
            getString(R.string.shazam_expanding_search)
        } else {
            getString(R.string.shazam_bg_listening_title)
        }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(PlayerDeepLink.EXTRA_OPEN_SHAZAM, true)
        }
        val openPi = PendingIntent.getActivity(
            this,
            REQ_OPEN_SHAZAM,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = Intent(this, ShazamBackgroundService::class.java).setAction(ACTION_STOP)
        val cancelPi = PendingIntent.getService(
            this,
            REQ_CANCEL,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_LISTENING)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title)
            .setContentText(getString(R.string.shazam_bg_listening_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)
            .addAction(0, getString(R.string.cancel), cancelPi)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private suspend fun postMatchNotification(song: Song) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val art = song.thumbnailUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { IslandArtwork.bitmap(applicationContext, it, 256) }
            ?.let(::roundArtwork)

        val watchUrl = "https://music.youtube.com/watch?v=${song.videoId}"
        val playIntent = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl), this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(PlayerDeepLink.EXTRA_OPEN_PLAYER, true)
        }
        val playPi = PendingIntent.getActivity(
            this,
            REQ_PLAY_RESULT,
            playIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val shareText = buildString {
            append(song.title)
            if (song.artist.isNotBlank()) {
                append(" — ")
                append(song.artist)
            }
            append('\n')
            append(watchUrl)
        }
        val shareIntent = Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, song.title)
                putExtra(Intent.EXTRA_TEXT, shareText)
            },
            getString(R.string.share),
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val sharePi = PendingIntent.getActivity(
            this,
            REQ_SHARE_RESULT,
            shareIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(song.title)
            .setContentText(song.artist)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setContentIntent(playPi)
            .addAction(0, getString(R.string.shazam_notif_play), playPi)
            .addAction(0, getString(R.string.share), sharePi)

        if (art != null) {
            builder.setLargeIcon(art)
        }

        runCatching { nm.notify(NOTIF_ID_RESULT, builder.build()) }
    }

    private fun postNoMatchNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val retryIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(PlayerDeepLink.EXTRA_OPEN_SHAZAM, true)
        }
        val retryPi = PendingIntent.getActivity(
            this,
            REQ_RETRY,
            retryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_LISTENING)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(getString(R.string.shazam_bg_no_match_title))
            .setContentText(getString(R.string.shazam_bg_no_match_body))
            .setAutoCancel(true)
            .setContentIntent(retryPi)
            .addAction(0, getString(R.string.shazam_listen_again), retryPi)
            .build()
        runCatching { nm.notify(NOTIF_ID_RESULT, notif) }
    }

    private fun roundArtwork(source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val rect = Rect(0, 0, size, size)
        val rectF = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val path = Path().apply { addRoundRect(rectF, size * 0.22f, size * 0.22f, Path.Direction.CW) }
        canvas.clipPath(path)
        val left = (source.width - size) / 2
        val top = (source.height - size) / 2
        canvas.drawBitmap(source, Rect(left, top, left + size, top + size), rect, paint)
        return out
    }

    override fun onDestroy() {
        listenJob?.cancel()
        scope.cancel()
        _state.update { it.copy(listening = false, amplitude = 0f) }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ShazamBgService"
        private const val CHANNEL_LISTENING = "shazam_listening"
        private const val CHANNEL_RESULT = "shazam_results"
        private const val NOTIF_ID_LISTENING = 9101
        private const val NOTIF_ID_RESULT = 9102
        private const val REQ_OPEN_SHAZAM = 9103
        private const val REQ_CANCEL = 9104
        private const val REQ_PLAY_RESULT = 9105
        private const val REQ_SHARE_RESULT = 9106
        private const val REQ_RETRY = 9107

        const val ACTION_START = "com.serdarkavri.upchord.shazam.START"
        const val ACTION_STOP = "com.serdarkavri.upchord.shazam.STOP"

        @Volatile
        var sheetVisible: Boolean = false

        private val _state = MutableStateFlow(SessionState())
        val state: StateFlow<SessionState> = _state.asStateFlow()

        fun startListening(context: Context) {
            val intent = Intent(context, ShazamBackgroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopListening(context: Context) {
            val intent = Intent(context, ShazamBackgroundService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
            _state.update { it.copy(listening = false, amplitude = 0f) }
        }
    }
}

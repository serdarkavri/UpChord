package com.serdarkavri.upchord.ui.island

import android.app.Application
import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import coil3.compose.AsyncImage
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.widget.MediaWidgetActions
import com.serdarkavri.upchord.widget.MediaWidgetSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * A floating now-playing pill, drawn over other apps while music keeps playing
 * after the listener leaves UpChord.
 *
 * It appears only when the feature is on in Settings → Appearance, the app has
 * no screen showing, a track is loaded, and Android has granted "display over
 * other apps". The playback service hands it the same snapshot the home-screen
 * widget draws (see [MediaWidgetSnapshot]) and the buttons send the widget's own
 * actions, so there is one place that knows how to control playback from outside
 * the app.
 */
object DynamicIsland {
    private enum class Mode { SHOW, LINGER, HIDE }

    /** How long a paused island stays up so playback can be resumed from it. */
    private const val LINGER_MS = 8_000L

    private val snapshot = MutableStateFlow(MediaWidgetSnapshot.EMPTY)
    private val inForeground = MutableStateFlow(true)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var app: Application? = null
    private var host: IslandHost? = null

    fun init(application: Application) {
        if (app != null) return
        app = application
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                inForeground.value = true
            }

            override fun onStop(owner: LifecycleOwner) {
                inForeground.value = false
            }
        })
        scope.launch {
            combine(snapshot, inForeground, AppSettings.dynamicIsland) { track, foreground, enabled ->
                when {
                    !enabled || foreground || !track.hasTrack -> Mode.HIDE
                    track.isPlaying -> Mode.SHOW
                    else -> Mode.LINGER
                }
            }.distinctUntilChanged().collectLatest { mode ->
                when (mode) {
                    Mode.SHOW -> show()
                    Mode.LINGER -> {
                        delay(LINGER_MS)
                        hide()
                    }
                    Mode.HIDE -> hide()
                }
            }
        }
    }

    internal fun publish(state: MediaWidgetSnapshot) {
        snapshot.value = state
    }

    private fun show() {
        val context = app ?: return
        if (host != null) return
        // Without the permission there is nothing to draw on; Settings asks for it.
        if (!Settings.canDrawOverlays(context)) return
        host = runCatching { IslandHost(context).also { it.attach() } }.getOrNull()
    }

    private fun hide() {
        host?.detach()
        host = null
    }

    internal val state get() = snapshot
}

/** Owns the overlay window and the lifecycle a [ComposeView] needs outside an activity. */
private class IslandHost(private val context: Context) : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var view: ComposeView? = null
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    )

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    init {
        savedState.performAttach()
        savedState.performRestore(null)
    }

    fun attach() {
        applyPlacement()
        val compose = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@IslandHost)
            setViewTreeSavedStateRegistryOwner(this@IslandHost)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val track by DynamicIsland.state.collectAsState()
                IslandPill(track, context)
            }
        }
        registry.currentState = Lifecycle.State.RESUMED
        windowManager.addView(compose, params)
        view = compose
        // The listener can move the island in Settings while it is showing.
        scope.launch {
            combine(AppSettings.dynamicIslandAlign, AppSettings.dynamicIslandOffset) { a, o -> a to o }
                .distinctUntilChanged()
                .collect {
                    applyPlacement()
                    view?.let { runCatching { windowManager.updateViewLayout(it, params) } }
                }
        }
    }

    fun detach() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        view?.let { runCatching { windowManager.removeView(it) } }
        view = null
        registry.currentState = Lifecycle.State.DESTROYED
    }

    private fun applyPlacement() {
        val density = context.resources.displayMetrics.density
        val horizontal = when (AppSettings.dynamicIslandAlign.value) {
            0 -> Gravity.START
            2 -> Gravity.END
            else -> Gravity.CENTER_HORIZONTAL
        }
        params.gravity = Gravity.TOP or horizontal
        params.x = if (horizontal == Gravity.CENTER_HORIZONTAL) 0 else (12 * density).toInt()
        params.y = (AppSettings.dynamicIslandOffset.value * density).toInt()
    }
}

private val GlassTop = Color(0xCC26262B)
private val GlassBottom = Color(0xE60C0C0F)

/**
 * The pill: a circle of artwork and a few moving bars at rest, opening on a tap
 * into title, artist and transport buttons. It opens by itself for a few seconds
 * when the track changes, the way a phone's island announces what started.
 */
@Composable
private fun IslandPill(track: MediaWidgetSnapshot, context: Context) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(track.mediaId) { if (track.hasTrack) expanded = true }
    LaunchedEffect(expanded) {
        if (expanded) {
            delay(5_000)
            expanded = false
        }
    }
    val corner by animateDpAsState(
        if (expanded) 30.dp else 22.dp,
        spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow),
        label = "corner",
    )
    val shape = RoundedCornerShape(corner)
    val rim = Brush.linearGradient(listOf(Color.White.copy(0.55f), Color.White.copy(0.06f), Color.White.copy(0.28f)))
    Box(
        Modifier
            .shadow(14.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(GlassTop, GlassBottom)))
            // The "liquid glass" sheen: light pooling at the top edge.
            .background(Brush.verticalGradient(listOf(Color.White.copy(0.16f), Color.Transparent), endY = 90f))
            .border(BorderStroke(1.dp, rim), shape)
            .animateContentSize(spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                expanded = !expanded
            },
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 6.dp).height(40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AsyncImage(
                model = track.artworkUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(36.dp).clip(CircleShape).background(Color.White.copy(0.12f)),
            )
            if (expanded) {
                Column(Modifier.padding(horizontal = 10.dp).widthIn(max = 150.dp)) {
                    Text(
                        track.title,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        track.artist,
                        color = Color.White.copy(0.7f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IslandButton(Icons.Rounded.SkipPrevious, track.hasPrevious) {
                    send(context, MediaWidgetActions.ACTION_PREVIOUS)
                }
                IslandButton(
                    if (track.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    enabled = true,
                    filled = true,
                ) { send(context, MediaWidgetActions.ACTION_TOGGLE) }
                IslandButton(Icons.Rounded.SkipNext, track.hasNext) {
                    send(context, MediaWidgetActions.ACTION_NEXT)
                }
            } else {
                Spacer(Modifier.width(8.dp))
                EqualizerBars(playing = track.isPlaying)
                Spacer(Modifier.width(4.dp))
            }
        }
    }
}

private fun send(context: Context, action: String) {
    runCatching { MediaWidgetActions.pendingIntent(context, action).send() }
}

@Composable
private fun IslandButton(icon: ImageVector, enabled: Boolean, filled: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .padding(start = 4.dp)
            .size(34.dp)
            .clip(CircleShape)
            .background(if (filled) Color.White else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (filled) Color.Black else Color.White.copy(if (enabled) 1f else 0.35f),
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Three bars that dance while music plays and settle low when it does not. */
@Composable
private fun EqualizerBars(playing: Boolean) {
    val transition = rememberInfiniteTransition(label = "bars")
    Row(
        Modifier.height(18.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        listOf(380, 520, 440).forEach { period ->
            val level by transition.animateFloat(
                0.25f,
                1f,
                infiniteRepeatable(tween(period, easing = LinearEasing), RepeatMode.Reverse),
                label = "bar",
            )
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight(if (playing) level else 0.25f)
                    .clip(CircleShape)
                    .background(Color.White),
            )
        }
    }
}

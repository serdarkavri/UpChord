package com.serdarkavri.upchord.ui.island

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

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
    private val density = context.resources.displayMetrics.density
    private var view: ComposeView? = null
    private val cutout: Rect? = topCutout()
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        // Without this the window is kept out of the camera cut-out, which is
        // exactly where the island is meant to sit.
        if (Build.VERSION.SDK_INT >= 30) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    init {
        savedState.performAttach()
        savedState.performRestore(null)
    }

    fun attach() {
        applyPlacement()
        val holeDp = (cutout?.width() ?: 0) / density
        val compose = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@IslandHost)
            setViewTreeSavedStateRegistryOwner(this@IslandHost)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val track by DynamicIsland.state.collectAsState()
                IslandPill(track, context, holeDp)
            }
        }
        registry.currentState = Lifecycle.State.RESUMED
        windowManager.addView(compose, params)
        view = compose
        // The listener can move or resize the island in Settings while it shows.
        scope.launch {
            combine(
                AppSettings.dynamicIslandAlign,
                AppSettings.dynamicIslandOffset,
                AppSettings.dynamicIslandScale,
            ) { a, o, s -> Triple(a, o, s) }
                .distinctUntilChanged()
                .collect {
                    applyPlacement()
                    view?.let { runCatching { windowManager.updateViewLayout(it, params) } }
                }
        }
    }

    fun detach() {
        scope.cancel()
        view?.let { runCatching { windowManager.removeView(it) } }
        view = null
        registry.currentState = Lifecycle.State.DESTROYED
    }

    private fun screenWidthPx(): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            context.resources.displayMetrics.widthPixels
        }

    /** The camera hole in the top edge, when the phone has one. */
    private fun topCutout(): Rect? {
        if (Build.VERSION.SDK_INT < 30) return null
        val fromWindow = runCatching { windowManager.currentWindowMetrics.windowInsets.displayCutout }.getOrNull()
        val fromDisplay = runCatching {
            context.getSystemService(DisplayManager::class.java)
                .getDisplay(Display.DEFAULT_DISPLAY)?.cutout
        }.getOrNull()
        val rects = (fromWindow ?: fromDisplay)?.boundingRects.orEmpty()
        val width = screenWidthPx() / 2f
        return rects
            .filter { it.top <= 1 && it.width() > 0 && it.height() > 0 }
            .minByOrNull { abs(it.exactCenterX() - width) }
    }

    private fun applyPlacement() {
        val align = AppSettings.dynamicIslandAlign.value
        val nudge = (AppSettings.dynamicIslandOffset.value * density).toInt()
        val headerPx = HEADER_DP * AppSettings.dynamicIslandScale.value / 100f * density
        val hole = cutout.takeIf { align == ALIGN_CAMERA }
        val horizontal = when (align) {
            0 -> Gravity.START
            2 -> Gravity.END
            else -> Gravity.CENTER_HORIZONTAL
        }
        params.gravity = Gravity.TOP or horizontal
        when {
            hole != null -> {
                // Centred on the hole itself, so the camera sits in the middle of the pill.
                params.x = (hole.exactCenterX() - screenWidthPx() / 2f).toInt()
                params.y = (hole.exactCenterY() - headerPx / 2f).toInt() + nudge
            }
            horizontal == Gravity.CENTER_HORIZONTAL -> {
                params.x = 0
                params.y = (8 * density).toInt() + nudge
            }
            else -> {
                params.x = (12 * density).toInt()
                params.y = (8 * density).toInt() + nudge
            }
        }
    }
}

private const val ALIGN_CAMERA = 3
private const val HEADER_DP = 40f

private val GlassTop = Color(0xCC26262B)
private val GlassBottom = Color(0xE60C0C0F)

/** What an island style paints with. */
private class IslandColors(
    val fill: Brush,
    val sheen: Brush?,
    val rim: Brush?,
    val content: Color,
    val secondary: Color,
    val accent: Color,
    val onAccent: Color,
    val bars: Color,
)

@Composable
private fun islandColors(style: Int, context: Context): IslandColors {
    val scheme: ColorScheme = remember(context) {
        if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(context) else darkColorScheme()
    }
    return remember(style, scheme) {
        when (style) {
            // Material 3 Expressive: one tonal surface, the wallpaper's own accent.
            1 -> IslandColors(
                fill = SolidColor(scheme.surfaceContainerHigh),
                sheen = null,
                rim = null,
                content = scheme.onSurface,
                secondary = scheme.onSurfaceVariant,
                accent = scheme.primary,
                onAccent = scheme.onPrimary,
                bars = scheme.primary,
            )
            // Expressive+: the container colours blended, an accent for the play button.
            2 -> IslandColors(
                fill = Brush.linearGradient(listOf(scheme.primaryContainer, scheme.tertiaryContainer)),
                sheen = null,
                rim = null,
                content = scheme.onPrimaryContainer,
                secondary = scheme.onPrimaryContainer.copy(alpha = 0.72f),
                accent = scheme.primary,
                onAccent = scheme.onPrimary,
                bars = scheme.onPrimaryContainer,
            )
            // Liquid glass: dark translucent body, light pooling at the top, a bright rim.
            else -> IslandColors(
                fill = Brush.verticalGradient(listOf(GlassTop, GlassBottom)),
                sheen = Brush.verticalGradient(listOf(Color.White.copy(0.16f), Color.Transparent), endY = 90f),
                rim = Brush.linearGradient(listOf(Color.White.copy(0.55f), Color.White.copy(0.06f), Color.White.copy(0.28f))),
                content = Color.White,
                secondary = Color.White.copy(0.7f),
                accent = Color.White,
                onAccent = Color.Black,
                bars = Color.White,
            )
        }
    }
}

/** A circle with scalloped edges, the Expressive+ artwork frame. */
private class ScallopShape(private val lobes: Int = 9, private val depth: Float = 0.06f) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radius = min(cx, cy) / (1f + depth)
        val steps = 120
        for (n in 0..steps) {
            val angle = 2.0 * PI * n / steps
            val r = radius * (1f + depth * cos(lobes * angle).toFloat())
            val x = cx + (r * cos(angle)).toFloat()
            val y = cy + (r * sin(angle)).toFloat()
            if (n == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return Outline.Generic(path)
    }
}

/**
 * The pill. Closed it is a header: artwork on the left, moving bars on the
 * right and a gap between them where the camera sits. A tap opens it downward
 * into title, artist and transport buttons, and it opens by itself for a few
 * seconds when the track changes.
 *
 * The overlay window never resizes while the pill animates: it is made big
 * enough for the open pill the moment it starts opening, and shrinks back after
 * it has closed. Letting a wrap-content window follow the animation relayouts
 * the whole window every frame, which is what made the first version flicker.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun IslandPill(track: MediaWidgetSnapshot, context: Context, holeDp: Float) {
    val style by AppSettings.dynamicIslandStyle.collectAsState()
    val align by AppSettings.dynamicIslandAlign.collectAsState()
    val scalePct by AppSettings.dynamicIslandScale.collectAsState()
    val textPct by AppSettings.dynamicIslandTextScale.collectAsState()
    val iconPct by AppSettings.dynamicIslandIconScale.collectAsState()
    val speedPct by AppSettings.dynamicIslandSpeed.collectAsState()
    val s = scalePct / 100f
    val t = textPct / 100f
    val i = iconPct / 100f
    val k = speedPct / 100f
    val colors = islandColors(style, context)

    // Damping per style: glass settles, Expressive bounces, Expressive+ bounces most.
    val damping = when (style) { 2 -> 0.5f; 1 -> 0.6f; else -> 0.72f }
    val stiffness = 900f * k
    fun <T> motion() = spring<T>(dampingRatio = damping, stiffness = stiffness)
    val fadeMs = (160 / k).toInt().coerceAtLeast(40)

    var expanded by remember { mutableStateOf(false) }
    var windowBig by remember { mutableStateOf(false) }
    fun open() {
        windowBig = true
        expanded = true
    }
    LaunchedEffect(track.mediaId) { if (track.hasTrack) open() }
    LaunchedEffect(expanded) {
        if (expanded) {
            delay(5_000)
            expanded = false
        } else {
            delay((700 / k).toLong())
            windowBig = false
        }
    }

    val headerH = (HEADER_DP * s).dp
    val art = (30 * s).dp
    val sideW = art + 4.dp
    val gap = if (holeDp > 0f && align == ALIGN_CAMERA) (holeDp + 14f).dp else 16.dp
    val compactW = sideW * 2 + gap + 12.dp
    val expandedW = maxOf(compactW, (272 * s).dp)
    val bodyH = (36 * t + 6 + 48 * i + 16).dp
    val windowH = headerH + bodyH

    val width by animateDpAsState(if (expanded) expandedW else compactW, motion(), label = "width")
    val corner by animateDpAsState(if (expanded) (28 * s).dp else headerH / 2, motion(), label = "corner")
    val shape = RoundedCornerShape(corner)

    Box(
        modifier = if (windowBig) Modifier.size(expandedW, windowH) else Modifier,
        contentAlignment = when (align) {
            0 -> Alignment.TopStart
            2 -> Alignment.TopEnd
            else -> Alignment.TopCenter
        },
    ) {
        Column(
            Modifier
                .width(width)
                .clip(shape)
                .background(colors.fill)
                .let { m -> colors.sheen?.let { m.background(it) } ?: m }
                .let { m -> colors.rim?.let { m.border(BorderStroke(1.dp, it), shape) } ?: m }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    if (expanded) expanded = false else open()
                },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth().height(headerH).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(sideW), contentAlignment = Alignment.CenterStart) {
                    IslandArt(track.artworkUrl, art, style == 2 && track.isPlaying, style) { openApp(context) }
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.width(sideW), contentAlignment = Alignment.CenterEnd) {
                    EqualizerBars(track.isPlaying, colors.bars, s, k)
                }
            }
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(tween(fadeMs)) + expandVertically(motion<IntSize>()),
                exit = fadeOut(tween(fadeMs)) + shrinkVertically(motion<IntSize>()),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        track.title,
                        color = colors.content,
                        fontSize = (14 * t).sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        modifier = Modifier.fillMaxWidth().basicMarquee(),
                    )
                    Text(
                        track.artist,
                        color = colors.secondary,
                        fontSize = (12 * t).sp,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IslandButton(Icons.Rounded.SkipPrevious, track.hasPrevious, colors.content, (40 * i).dp, (22 * i).dp) {
                            send(context, MediaWidgetActions.ACTION_PREVIOUS)
                        }
                        val playSize = (48 * i).dp
                        val playCorner by animateDpAsState(
                            if (style == 0 || track.isPlaying) playSize / 2 else playSize * 0.3f,
                            motion(),
                            label = "playCorner",
                        )
                        Box(
                            Modifier
                                .size(playSize)
                                .clip(RoundedCornerShape(playCorner))
                                .background(colors.accent)
                                .clickable { send(context, MediaWidgetActions.ACTION_TOGGLE) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (track.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                tint = colors.onAccent,
                                modifier = Modifier.size((26 * i).dp),
                            )
                        }
                        IslandButton(Icons.Rounded.SkipNext, track.hasNext, colors.content, (40 * i).dp, (22 * i).dp) {
                            send(context, MediaWidgetActions.ACTION_NEXT)
                        }
                    }
                }
            }
        }
    }
}

private fun send(context: Context, action: String) {
    runCatching { MediaWidgetActions.pendingIntent(context, action).send() }
}

private fun openApp(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    runCatching { context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** The artwork; in Expressive+ a scalloped frame that turns slowly while music plays. */
@Composable
private fun IslandArt(url: String?, size: Dp, spinning: Boolean, style: Int, onClick: () -> Unit) {
    val frame: Shape = if (style == 2) ScallopShape() else CircleShape
    val turn = rememberInfiniteTransition(label = "turn")
    val angle by turn.animateFloat(
        0f,
        360f,
        infiniteRepeatable(tween(14_000, easing = LinearEasing), RepeatMode.Restart),
        label = "angle",
    )
    AsyncImage(
        model = url,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .size(size)
            .graphicsLayer { rotationZ = if (spinning) angle else 0f }
            .clip(frame)
            .background(Color.White.copy(0.12f))
            .clickable(onClick = onClick),
    )
}

@Composable
private fun IslandButton(
    icon: ImageVector,
    enabled: Boolean,
    tint: Color,
    box: Dp,
    glyph: Dp,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(box).clip(CircleShape).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint.copy(if (enabled) 1f else 0.35f), modifier = Modifier.size(glyph))
    }
}

/**
 * Three bars that move while music plays and rest low when it does not. Drawn
 * with a graphics layer so a frame changes no layout at all.
 */
@Composable
private fun EqualizerBars(playing: Boolean, color: Color, scale: Float, speed: Float) {
    val transition = rememberInfiniteTransition(label = "bars")
    Row(
        Modifier.height((18 * scale).dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        listOf(380, 520, 440).forEach { period ->
            val level by transition.animateFloat(
                0.25f,
                1f,
                infiniteRepeatable(tween((period / speed).toInt().coerceAtLeast(120), easing = LinearEasing), RepeatMode.Reverse),
                label = "bar",
            )
            Box(
                Modifier
                    .width(3.dp)
                    .height((18 * scale).dp)
                    .graphicsLayer {
                        scaleY = if (playing) level else 0.25f
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    }
                    .clip(CircleShape)
                    .background(color),
            )
        }
    }
}

package com.serdarkavri.upchord.ui.island

import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.requiredWidth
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
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private const val TAG = "DynamicIsland"

/**
 * A capsule over the front camera that shows what is playing while the app is in
 * the background, and opens into title, artist and transport buttons.
 *
 * Whether it should be on screen is decided in one place, [reconcile], from
 * everything that bears on it: the setting, whether the app has a screen showing,
 * the track the playback service last reported, the orientation and the lock
 * screen. That is re-run on every change *and* on a heartbeat while the island is
 * wanted, which is what makes it hold up: a window the system took away, a
 * permission that arrived late or an attach that failed is put right within a
 * couple of seconds instead of staying wrong until the next track.
 *
 * It is drawn above the status bar when the Dynamic Island accessibility service
 * is on (an ordinary overlay is always *under* the status bar, whose icons then
 * show through an opened island), and as a normal overlay otherwise.
 */
object DynamicIsland {
    /** How long a paused island stays up so playback can be resumed from it. */
    private const val LINGER_MS = 10_000L

    /** How often a wanted island is checked and put back if it is gone. */
    private const val HEARTBEAT_MS = 2_500L

    private enum class Mode { SHOW, LINGER, HIDE }

    private class Inputs(
        val track: MediaWidgetSnapshot,
        val appVisible: Boolean,
        val enabled: Boolean,
        val preview: Boolean,
    )

    private class Target(val context: Context, val type: Int)

    private val previewTrack = MediaWidgetSnapshot(
        mediaId = "island-preview",
        title = "UpChord",
        artist = "Dynamic Island",
        artworkUrl = null,
        isPlaying = true,
        hasPrevious = true,
        hasNext = true,
    )

    private val snapshot = MutableStateFlow(MediaWidgetSnapshot.EMPTY)
    private val shown = MutableStateFlow(MediaWidgetSnapshot.EMPTY)
    private val appVisible = MutableStateFlow(false)
    private val previewing = MutableStateFlow(false)
    private val environment = MutableStateFlow(0)
    private val accessibility = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var app: Application? = null
    private var host: IslandHost? = null
    private var warnedNoTarget = false

    /** The track the island draws: the real one, or a stand-in while Settings previews it. */
    internal val shownTrack: StateFlow<MediaWidgetSnapshot> = shown.asStateFlow()

    /** Whether the accessibility service that lets the island sit above the status bar is on. */
    val accessibilityConnected: StateFlow<Boolean> = accessibility.asStateFlow()

    fun init(application: Application) {
        if (app != null) return
        app = application

        // Read off the lifecycle rather than assumed: a process the service
        // started on its own has no activity, so nothing is on screen.
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        appVisible.value = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    appVisible.value = true
                }

                override fun onStop(owner: LifecycleOwner) {
                    appVisible.value = false
                }
            },
        )
        ContextCompat.registerReceiver(
            application,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) = bump()
            },
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        application.registerComponentCallbacks(
            object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    host?.refresh()
                    bump()
                }

                override fun onLowMemory() = Unit
            },
        )

        scope.launch {
            combine(snapshot, appVisible, AppSettings.dynamicIsland, previewing, environment) { track, visible, on, preview, _ ->
                Inputs(track, visible, on, preview)
            }.collectLatest(::reconcile)
        }
    }

    /** The playback service's latest state; the same snapshot the home-screen widget draws. */
    internal fun publish(state: MediaWidgetSnapshot) {
        snapshot.value = state
    }

    /** Settings asks for the island to be shown while it is open, so changes can be seen as they are made. */
    fun setPreview(on: Boolean) {
        previewing.value = on
    }

    internal fun onAccessibilityChanged(connected: Boolean) {
        accessibility.value = connected
        bump()
    }

    private fun bump() = environment.update { it + 1 }

    private fun decide(application: Application, input: Inputs): Mode = when {
        !input.enabled -> Mode.HIDE
        input.preview -> Mode.SHOW
        input.appVisible || !input.track.hasTrack || isLandscape(application) || isLocked(application) -> Mode.HIDE
        input.track.isPlaying -> Mode.SHOW
        else -> Mode.LINGER
    }

    /**
     * Brings the window in line with [input] and keeps it that way until the
     * inputs change (which cancels this and starts it again): the decision is
     * made again on every beat, so a screen that locked or turned sideways, or a
     * window the system dropped, is handled without waiting for the next track.
     */
    private suspend fun reconcile(input: Inputs) {
        val application = app ?: return
        shown.value = if (input.preview && input.enabled && !input.track.hasTrack) previewTrack else input.track
        var lingerSince = 0L
        while (true) {
            val mode = decide(application, input)
            when (mode) {
                Mode.SHOW -> {
                    lingerSince = 0L
                    ensureShown()
                }
                Mode.LINGER -> {
                    val now = SystemClock.elapsedRealtime()
                    if (lingerSince == 0L) lingerSince = now
                    if (now - lingerSince >= LINGER_MS) {
                        hide()
                        return
                    }
                    ensureShown()
                }
                Mode.HIDE -> {
                    hide()
                    return
                }
            }
            delay(if (mode == Mode.LINGER) 1_000L else HEARTBEAT_MS)
        }
    }

    private fun isLandscape(application: Application): Boolean =
        application.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun isLocked(application: Application): Boolean =
        application.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun target(application: Application): Target? {
        val service = IslandAccessibilityService.instance
        if (service != null) return Target(service, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        if (Settings.canDrawOverlays(application)) {
            return Target(application, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
        return null
    }

    private fun ensureShown() {
        val application = app ?: return
        val target = target(application)
        if (target == null) {
            if (!warnedNoTarget) Log.w(TAG, "No overlay permission and no accessibility service; nothing to draw on")
            warnedNoTarget = true
            hide()
            return
        }
        warnedNoTarget = false
        val current = host
        if (current != null && current.windowType == target.type && current.isShowing()) return
        hide()
        host = try {
            IslandHost(application, target.context, target.type).also { it.attach() }
        } catch (error: Exception) {
            Log.e(TAG, "Could not show the island", error)
            null
        }
    }

    private fun hide() {
        host?.detach()
        host = null
    }
}

/** What the screen says about the front camera, and how wide the screen is. */
private class IslandGeo(
    val holeWidthDp: Float,
    val holeHeightDp: Float,
    val holeCenterYDp: Float,
    val screenWidthDp: Float,
) {
    companion object {
        val NONE = IslandGeo(0f, 0f, 0f, 0f)
    }
}

private const val ALIGN_CAMERA = 3

/** A capsule is never thinner than this, whatever the camera hole measures. */
private const val MIN_COMPACT_DP = 28f

/** Room above and below the camera hole inside the resting capsule. */
private const val HOLE_MARGIN_DP = 3f

/** The resting capsule's height where there is no camera to hug. */
private const val DEFAULT_COMPACT_DP = 34f

/** The width the opened island aims for, before the size setting. */
private const val BASE_EXPANDED_DP = 330f

/** Space between the artwork and the bars where there is no camera between them. */
private const val NO_HOLE_GAP_DP = 14f

/** Time for the overlay window to grow before the pill starts to, in milliseconds. */
private const val WINDOW_SETTLE_MS = 48L

/** How long a tapped-open island stays open without being touched again. */
private const val OPEN_MS = 5_000L

/**
 * The resting capsule's height in dp: the camera hole plus a little, so the
 * hole sits in the middle of it and the capsule does not stick out past it.
 * Never taller than twice the hole's centre, which would push it off the top.
 */
private fun compactHeightDp(geo: IslandGeo, camera: Boolean, scale: Float): Float {
    if (!camera || geo.holeHeightDp <= 0f) return DEFAULT_COMPACT_DP * scale
    val natural = max(geo.holeHeightDp + 2f * HOLE_MARGIN_DP, MIN_COMPACT_DP) * scale
    return min(natural, 2f * geo.holeCenterYDp).coerceAtLeast(geo.holeHeightDp)
}

/** Owns the overlay window and the lifecycle a [ComposeView] needs outside an activity. */
private class IslandHost(
    private val appContext: Context,
    private val windowContext: Context,
    val windowType: Int,
) : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private val windowManager: WindowManager = windowContext.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val density = appContext.resources.displayMetrics.density
    private val geo = MutableStateFlow(IslandGeo.NONE)
    private var cutout: Rect? = null
    private var view: ComposeView? = null
    private var attachedAt = 0L
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        windowType,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        title = "UpChord Dynamic Island"
        windowAnimations = 0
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

    /**
     * Whether the window is up. A window added a moment ago has not been
     * attached by the view system yet, so a short grace keeps the heartbeat from
     * tearing down an island that is only just appearing.
     */
    fun isShowing(): Boolean {
        val current = view ?: return false
        return current.isAttachedToWindow || SystemClock.elapsedRealtime() - attachedAt < ATTACH_GRACE_MS
    }

    fun attach() {
        readGeometry()
        applyPlacement()
        val compose = ComposeView(windowContext).apply {
            setViewTreeLifecycleOwner(this@IslandHost)
            setViewTreeSavedStateRegistryOwner(this@IslandHost)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val track by DynamicIsland.shownTrack.collectAsState()
                val screen by geo.collectAsState()
                IslandPill(track, screen, appContext)
            }
        }
        registry.currentState = Lifecycle.State.RESUMED
        windowManager.addView(compose, params)
        view = compose
        attachedAt = SystemClock.elapsedRealtime()
        // The listener can move or resize the island in Settings while it shows.
        scope.launch {
            combine(
                AppSettings.dynamicIslandAlign,
                AppSettings.dynamicIslandOffset,
                AppSettings.dynamicIslandOffsetX,
                AppSettings.dynamicIslandScale,
            ) { a, y, x, s -> listOf(a, y, x, s) }
                .distinctUntilChanged()
                .collect { relayout() }
        }
    }

    /** The screen changed shape (rotation, a fold, a density change): read it again. */
    fun refresh() {
        readGeometry()
        relayout()
    }

    fun detach() {
        scope.cancel()
        view?.let { runCatching { windowManager.removeView(it) } }
        view = null
        registry.currentState = Lifecycle.State.DESTROYED
    }

    private fun relayout() {
        applyPlacement()
        view?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    private fun screenWidthPx(): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            appContext.resources.displayMetrics.widthPixels
        }

    private fun screenHeightPx(): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            appContext.resources.displayMetrics.heightPixels
        }

    /** The camera hole in the top edge, when the phone has one. */
    private fun topCutout(): Rect? {
        if (Build.VERSION.SDK_INT < 30) return null
        val fromWindow = runCatching { windowManager.currentWindowMetrics.windowInsets.displayCutout }.getOrNull()
        val fromDisplay = runCatching {
            appContext.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.cutout
        }.getOrNull()
        val width = screenWidthPx()
        val height = screenHeightPx()
        return (fromWindow ?: fromDisplay)?.boundingRects.orEmpty()
            // A hole near the top edge and narrower than half the screen: not a side notch or a wide notch bar.
            .filter { it.width() > 0 && it.height() > 0 && it.exactCenterY() < height * 0.12f && it.width() < width * 0.5f }
            .minByOrNull { abs(it.exactCenterX() - width / 2f) }
    }

    private fun readGeometry() {
        val hole = topCutout()
        cutout = hole
        val widthDp = screenWidthPx() / density
        geo.value = if (hole == null) {
            IslandGeo(0f, 0f, 0f, widthDp)
        } else {
            IslandGeo(hole.width() / density, hole.height() / density, hole.exactCenterY() / density, widthDp)
        }
    }

    private fun applyPlacement() {
        val align = AppSettings.dynamicIslandAlign.value
        val scale = AppSettings.dynamicIslandScale.value / 100f
        val nudgeY = AppSettings.dynamicIslandOffset.value * density
        val nudgeX = AppSettings.dynamicIslandOffsetX.value * density
        val hole = cutout.takeIf { align == ALIGN_CAMERA }
        val horizontal = when (align) {
            0 -> Gravity.START
            2 -> Gravity.END
            else -> Gravity.CENTER_HORIZONTAL
        }
        params.gravity = Gravity.TOP or horizontal
        when {
            hole != null -> {
                // Centred on the hole itself, so the camera sits in the middle of the capsule.
                val height = compactHeightDp(geo.value, camera = true, scale = scale) * density
                params.x = (hole.exactCenterX() - screenWidthPx() / 2f + nudgeX).toInt()
                params.y = max(0f, hole.exactCenterY() - height / 2f + nudgeY).toInt()
            }
            horizontal == Gravity.CENTER_HORIZONTAL -> {
                params.x = nudgeX.toInt()
                params.y = max(0f, 8f * density + nudgeY).toInt()
            }
            else -> {
                // From the left edge a positive nudge moves right; from the right edge it moves left.
                val side = if (horizontal == Gravity.START) nudgeX else -nudgeX
                params.x = (12f * density + side).toInt()
                params.y = max(0f, 8f * density + nudgeY).toInt()
            }
        }
    }

    private companion object {
        const val ATTACH_GRACE_MS = 1_500L
    }
}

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
            // Black: the colour of the camera hole, so the capsule and the camera read as one piece.
            3 -> IslandColors(
                fill = SolidColor(Color.Black),
                sheen = null,
                rim = null,
                content = Color.White,
                secondary = Color(0xFFB4B4BA),
                accent = Color.White,
                onAccent = Color.Black,
                bars = Color.White,
            )
            // Liquid glass: dark translucent body, light pooling at the top, a bright rim.
            else -> IslandColors(
                fill = Brush.verticalGradient(listOf(GlassTop, GlassBottom)),
                sheen = Brush.verticalGradient(listOf(Color.White.copy(0.16f), Color.Transparent), endY = 90f),
                rim = Brush.linearGradient(
                    listOf(Color.White.copy(0.55f), Color.White.copy(0.06f), Color.White.copy(0.28f)),
                ),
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
 * The island.
 *
 * Closed it is a capsule just taller than the camera hole: artwork in its left
 * end, moving bars in its right, and the hole between them. A tap opens it
 * downward and wider into title, artist and transport buttons; the camera stays
 * in the top row, as on a phone with a real island.
 *
 * Width, height and corner radius are three springs of the same stiffness, so
 * they arrive together and the capsule morphs instead of stretching in steps.
 * The overlay window itself is made big enough for the open island the moment
 * it starts opening, and shrinks back after it has closed: a wrap-content window
 * that followed the animation would be re-laid-out by the system on every
 * frame, which is what made the first versions flicker.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun IslandPill(track: MediaWidgetSnapshot, geo: IslandGeo, context: Context) {
    val style by AppSettings.dynamicIslandStyle.collectAsState()
    val align by AppSettings.dynamicIslandAlign.collectAsState()
    val scalePct by AppSettings.dynamicIslandScale.collectAsState()
    val textPct by AppSettings.dynamicIslandTextScale.collectAsState()
    val iconPct by AppSettings.dynamicIslandIconScale.collectAsState()
    val speedPct by AppSettings.dynamicIslandSpeed.collectAsState()
    val capsulePct by AppSettings.dynamicIslandCapsule.collectAsState()
    val openRadius by AppSettings.dynamicIslandRadius.collectAsState()
    val autoExpand by AppSettings.dynamicIslandAutoExpand.collectAsState()
    val s = scalePct / 100f
    val t = textPct / 100f
    val i = iconPct / 100f
    val k = speedPct / 100f
    val colors = islandColors(style, context)

    val camera = align == ALIGN_CAMERA && geo.holeWidthDp > 0f
    val compactH = compactHeightDp(geo, camera, s).dp
    val art = compactH - 8.dp
    val gap = if (camera) (geo.holeWidthDp + 8f).dp else (NO_HOLE_GAP_DP * s).dp
    // Each end of the capsule is as wide as it is tall, so the artwork and the
    // bars are balanced about the middle, where the camera is.
    val compactW = compactH * 2 + gap
    val screenW = if (geo.screenWidthDp > 0f) geo.screenWidthDp else 400f
    val expandedW = maxOf(compactW, minOf((screenW - 24f).dp, (BASE_EXPANDED_DP * s).dp))
    val bodyH = (36f * t + 6f + 48f * i + 16f).dp
    val expandedH = compactH + bodyH

    // Style sets how lively the spring is; the speed setting sets how stiff.
    val damping = when (style) {
        2 -> 0.62f
        1 -> 0.72f
        else -> 0.86f
    }
    val stiffness = 650f * k
    fun <T> motion() = spring<T>(dampingRatio = damping, stiffness = stiffness)

    var expanded by remember { mutableStateOf(false) }
    var windowBig by remember { mutableStateOf(false) }
    var touches by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    fun open() {
        if (expanded) return
        scope.launch {
            // The window grows first and the pill follows a few frames later, so
            // the first frames of the opening are not cut off by a window that
            // has not caught up yet.
            windowBig = true
            delay(WINDOW_SETTLE_MS)
            expanded = true
        }
    }
    LaunchedEffect(track.mediaId) { if (autoExpand && track.hasTrack) open() }
    LaunchedEffect(expanded, touches) {
        if (expanded) {
            delay(OPEN_MS)
            expanded = false
        } else {
            delay((650f / k).toLong())
            windowBig = false
        }
    }

    val pillWidth by animateDpAsState(if (expanded) expandedW else compactW, motion(), label = "width")
    val pillHeight by animateDpAsState(if (expanded) expandedH else compactH, motion(), label = "height")
    val compactRadius = compactH / 2 * (capsulePct / 100f)
    val radius by animateDpAsState(if (expanded) openRadius.dp else compactRadius, motion(), label = "radius")
    val bodyAlpha by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(
            durationMillis = (if (expanded) 200f / k else 110f / k).toInt().coerceAtLeast(40),
            delayMillis = if (expanded) (80f / k).toInt() else 0,
        ),
        label = "bodyAlpha",
    )
    val safeWidth = pillWidth.coerceAtLeast(compactW * 0.5f)
    val safeHeight = pillHeight.coerceAtLeast(compactH * 0.5f)
    val shape = RoundedCornerShape(radius.coerceIn(0.dp, minOf(safeWidth, safeHeight) / 2))

    Box(
        modifier = if (windowBig) Modifier.size(expandedW + 16.dp, expandedH + 8.dp) else Modifier,
        contentAlignment = when (align) {
            0 -> Alignment.TopStart
            2 -> Alignment.TopEnd
            else -> Alignment.TopCenter
        },
    ) {
        Box(
            Modifier
                .size(safeWidth, safeHeight)
                .clip(shape)
                .background(colors.fill)
                .let { m -> colors.sheen?.let { m.background(it) } ?: m }
                .let { m -> colors.rim?.let { m.border(BorderStroke(1.dp, it), shape) } ?: m }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    if (expanded) expanded = false else open()
                },
        ) {
            Row(
                Modifier.fillMaxWidth().height(compactH),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(compactH), contentAlignment = Alignment.Center) {
                    IslandArt(track.artworkUrl, art, style == 2 && track.isPlaying, style, expanded) { openApp(context) }
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.size(compactH), contentAlignment = Alignment.Center) {
                    EqualizerBars(track.isPlaying, colors.bars, art * 0.62f)
                }
            }
            if (bodyAlpha > 0.01f) {
                Column(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = compactH)
                        .requiredWidth(expandedW)
                        .padding(horizontal = 20.dp)
                        .graphicsLayer { alpha = bodyAlpha },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        track.title,
                        color = colors.content,
                        fontSize = (15f * t).sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        modifier = Modifier.fillMaxWidth().basicMarquee(),
                    )
                    Text(
                        track.artist,
                        color = colors.secondary,
                        fontSize = (12.5f * t).sp,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IslandButton(Icons.Rounded.SkipPrevious, track.hasPrevious, colors.content, (40f * i).dp, (24f * i).dp) {
                            touches++
                            send(context, MediaWidgetActions.ACTION_PREVIOUS)
                        }
                        val playSize = (48f * i).dp
                        val playCorner by animateDpAsState(
                            if (style == 0 || style == 3 || track.isPlaying) playSize / 2 else playSize * 0.3f,
                            motion(),
                            label = "playCorner",
                        )
                        Box(
                            Modifier
                                .size(playSize)
                                .clip(RoundedCornerShape(playCorner.coerceAtLeast(0.dp)))
                                .background(colors.accent)
                                .clickable {
                                    touches++
                                    send(context, MediaWidgetActions.ACTION_TOGGLE)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (track.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                tint = colors.onAccent,
                                modifier = Modifier.size((26f * i).dp),
                            )
                        }
                        IslandButton(Icons.Rounded.SkipNext, track.hasNext, colors.content, (40f * i).dp, (24f * i).dp) {
                            touches++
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
private fun IslandArt(
    url: String?,
    size: Dp,
    spinning: Boolean,
    style: Int,
    tappable: Boolean,
    onClick: () -> Unit,
) {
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
            // A tap on the artwork of an opened island goes to the app; on the
            // closed capsule it is the capsule's own tap, to open it.
            .clickable(enabled = tappable, onClick = onClick),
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
private fun EqualizerBars(playing: Boolean, color: Color, barHeight: Dp) {
    val transition = rememberInfiniteTransition(label = "bars")
    Row(
        Modifier.height(barHeight),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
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
                    .height(barHeight)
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

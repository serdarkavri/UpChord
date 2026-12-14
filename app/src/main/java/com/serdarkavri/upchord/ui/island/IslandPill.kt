package com.serdarkavri.upchord.ui.island

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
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
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.serdarkavri.upchord.MainActivity
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.data.settings.IslandConfig
import com.serdarkavri.upchord.playback.PlayerDeepLink
import com.serdarkavri.upchord.widget.MediaWidgetSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/** Line height as a share of the font size, so text blocks can be sized before they are laid out. */
private const val LINE = 1.3f

/** Height of the progress bar's touch row. */
private const val BAR_ROW_DP = 14f

/** Time for the overlay window to grow before the island starts to, in milliseconds. */
internal const val WINDOW_SETTLE_MS = 48L

/** How long a tapped-open island stays open without being touched again. */
private const val OPEN_MS = 6_000L

/** One part's place inside the island, in dp from its top-left corner. */
internal class Slot(val x: Float, val y: Float, val w: Float, val h: Float)

/** The island's parts, so the layout can tell its children apart. */
private enum class Part { ART, BARS, PLAY, PREV, NEXT, CAPTION, TEXT, PROGRESS }

/**
 * The size and place of everything in the island, closed and open, in dp.
 *
 * Each part has a closed slot and an open slot, and the island is drawn at some
 * point between the two: the artwork that sits in the capsule's end is the same
 * artwork that ends up, larger, beside the title.
 */
internal class IslandMetrics(
    val layout: Int,
    val compactW: Float,
    val compactH: Float,
    val expandedW: Float,
    val expandedH: Float,
    val compactRadius: Float,
    val expandedRadius: Float,
    val art: Pair<Slot, Slot>,
    val bars: Pair<Slot, Slot>,
    val play: Pair<Slot, Slot>,
    val prev: Slot,
    val next: Slot,
    /** The title and artist of the closed corner window; the other layouts have none. */
    val caption: Slot?,
    val text: Slot,
    val progress: Slot,
    val barsWhenClosed: Boolean,
    val playWhenClosed: Boolean,
)

private fun IslandMetrics.slots(part: Part): Pair<Slot, Slot> = when (part) {
    Part.ART -> art
    Part.BARS -> bars
    Part.PLAY -> play
    Part.PREV -> prev to prev
    Part.NEXT -> next to next
    Part.CAPTION -> (caption ?: text) to (caption ?: text)
    Part.TEXT -> text to text
    Part.PROGRESS -> progress to progress
}

/**
 * Works out every size from the settings and the camera.
 *
 * Everything in the open island scales together from one size setting, with
 * text and buttons on their own settings on top of it, so the artwork, the
 * title and the controls stay in proportion to each other.
 */
internal fun islandMetrics(config: IslandConfig, geo: IslandGeo): IslandMetrics {
    val s = config.scale / 100f
    val t = config.textScale / 100f
    val i = config.iconScale / 100f
    val layout = effectiveLayout(config, geo)
    val screenW = if (geo.screenWidthDp > 0f) geo.screenWidthDp else 400f
    val barsW = 13f * s
    val barsH = 16f * s

    val compactH: Float
    val compactW: Float
    val artClosed: Slot
    val barsClosed: Slot?
    val playClosed: Slot?
    val caption: Slot?
    when (layout) {
        IslandConfig.LAYOUT_CAMERA -> {
            compactH = cameraCompactDp(geo, s)
            // Each end as wide as the capsule is tall, with the camera between them.
            compactW = compactH * 2f + geo.holeWidthDp + 10f
            val art = compactH - 8f
            artClosed = Slot(4f, 4f, art, art)
            barsClosed = Slot(compactW - compactH / 2f - barsW / 2f, (compactH - barsH) / 2f, barsW, barsH)
            playClosed = null
            caption = null
        }
        IslandConfig.LAYOUT_CORNER -> {
            compactH = 64f * s
            val art = compactH - 16f
            val mini = min(40f * i, compactH - 16f)
            compactW = min(screenW * 0.62f, 232f * s)
            artClosed = Slot(8f, 8f, art, art)
            playClosed = Slot(compactW - 10f - mini, (compactH - mini) / 2f, mini, mini)
            val captionX = 8f + art + 10f
            val captionH = (13f + 11f) * t * LINE + 1f
            caption = Slot(captionX, (compactH - captionH) / 2f, max(0f, playClosed.x - 8f - captionX), captionH)
            barsClosed = null
        }
        else -> {
            // The classic capsule: artwork, bars and a play button, as in the first version.
            compactH = 48f * s
            val art = compactH - 12f
            val mini = compactH - 12f
            compactW = 6f + art + 14f + barsW + 14f + mini + 6f
            artClosed = Slot(6f, 6f, art, art)
            barsClosed = Slot(6f + art + 14f, (compactH - barsH) / 2f, barsW, barsH)
            playClosed = Slot(compactW - 6f - mini, 6f, mini, mini)
            caption = null
        }
    }

    val pad = 14f * s
    val art = 60f * s
    val titleH = 16f * t * LINE
    val artistH = 13f * t * LINE
    val textH = titleH + 2f + artistH
    val play = 52f * i
    val button = 44f * i
    val gap = 20f * i
    val progressH = BAR_ROW_DP + 2f + 11f * t * LINE
    val expandedW = max(compactW, min(screenW - 24f, 344f * s))

    val artOpen = Slot(pad, pad, art, art)
    val barsOpen = if (layout == IslandConfig.LAYOUT_CAMERA) {
        // Level with the camera, as when closed, only out at the edge.
        Slot(expandedW - pad - barsW, (compactH - barsH) / 2f, barsW, barsH)
    } else {
        Slot(expandedW - pad - barsW, pad + 4f, barsW, barsH)
    }
    val textX = pad + art + 12f * s
    var textY = pad + (art - textH) / 2f
    if (layout == IslandConfig.LAYOUT_CAMERA) {
        // The words run across the middle, where the camera is, so they start below it.
        val holeBottom = geo.holeCenterYDp + geo.holeHeightDp / 2f - islandTopDp(config, geo, compactH, layout)
        textY = max(textY, holeBottom + 4f)
    }
    val text = Slot(textX, textY, max(0f, expandedW - textX - pad - barsW - 8f), textH)
    val contentBottom = max(artOpen.y + art, textY + textH)
    val progress = Slot(pad, contentBottom + 10f * s, expandedW - 2f * pad, progressH)
    val controlsY = progress.y + progressH + 6f * s
    val playOpen = Slot((expandedW - play) / 2f, controlsY, play, play)
    val prev = Slot(playOpen.x - gap - button, controlsY + (play - button) / 2f, button, button)
    val next = Slot(playOpen.x + play + gap, controlsY + (play - button) / 2f, button, button)
    val expandedH = controlsY + play + pad

    return IslandMetrics(
        layout = layout,
        compactW = compactW,
        compactH = compactH,
        expandedW = expandedW,
        expandedH = expandedH,
        compactRadius = compactH / 2f * (config.capsule / 100f),
        expandedRadius = config.radius.toFloat(),
        art = artClosed to artOpen,
        bars = (barsClosed ?: barsOpen) to barsOpen,
        play = (playClosed ?: playOpen) to playOpen,
        prev = prev,
        next = next,
        caption = caption,
        text = text,
        progress = progress,
        barsWhenClosed = barsClosed != null,
        playWhenClosed = playClosed != null,
    )
}

private fun mix(a: Float, b: Float, f: Float): Float = a + (b - a) * f

/** 0 until [f] reaches [start], 1 from [end] on, and a straight line between. */
private fun fade(f: Float, start: Float, end: Float = 1f): Float = ((f - start) / (end - start)).coerceIn(0f, 1f)

/**
 * Scales a part from its closed size to its open one, and fades it. Done in the
 * draw phase, from [open], so a frame of the animation does not recompose
 * anything; the part itself is always laid out at its open size.
 */
private fun Modifier.morph(
    open: State<Float>,
    slots: Pair<Slot, Slot>,
    rise: Boolean = false,
    alpha: (Float) -> Float = { 1f },
): Modifier = graphicsLayer {
    val f = open.value
    val (from, to) = slots
    scaleX = if (to.w > 0f) mix(from.w / to.w, 1f, f).coerceAtLeast(0.01f) else 1f
    scaleY = if (to.h > 0f) mix(from.h / to.h, 1f, f).coerceAtLeast(0.01f) else 1f
    transformOrigin = TransformOrigin(0f, 0f)
    val shown = alpha(f).coerceIn(0f, 1f)
    this.alpha = shown
    if (rise) translationY = (1f - shown) * 8.dp.toPx()
}

/** The island's outline: a rounded rectangle whose corners follow the opening. */
private class MorphShape(private val open: State<Float>, private val metrics: IslandMetrics) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val f = open.value.coerceIn(0f, 1f)
        val radius = mix(metrics.compactRadius, metrics.expandedRadius, f) * density.density
        val r = radius.coerceIn(0f, min(size.width, size.height) / 2f)
        return Outline.Rounded(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r, r)))
    }
}

/**
 * The island, closed or open.
 *
 * Width, height, corner radius and the place and size of every part follow one
 * spring, so they arrive together and the capsule morphs instead of stretching
 * in steps. Tapping opens or closes it, holding it opens the player in the app.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun IslandPill(
    track: MediaWidgetSnapshot,
    config: IslandConfig,
    metrics: IslandMetrics,
    expanded: Boolean,
    controls: IslandControls,
    onToggle: () -> Unit,
    onLongPress: () -> Unit,
    onInteract: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val k = config.speed / 100f
    // Style sets how lively the spring is; the speed setting sets how stiff.
    val damping = when (config.style) {
        IslandConfig.STYLE_EXPRESSIVE_PLUS -> 0.62f
        IslandConfig.STYLE_EXPRESSIVE -> 0.72f
        else -> 0.82f
    }
    val open = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(dampingRatio = damping, stiffness = 520f * k),
        label = "island",
    )
    val artColor = rememberArtColor(track.artworkUrl, config.colorMode == IslandConfig.COLOR_ALBUM)
    val colors = islandColors(config, artColor, context)
    val shape = remember(metrics) { MorphShape(open, metrics) }
    val t = config.textScale / 100f
    fun sp(dp: Float): TextUnit = with(density) { dp.dp.toSp() }
    val expressive = config.style == IslandConfig.STYLE_EXPRESSIVE || config.style == IslandConfig.STYLE_EXPRESSIVE_PLUS

    Layout(
        modifier = Modifier
            .clip(shape)
            .background(colors.fill)
            .then(colors.sheen?.let { Modifier.background(it) } ?: Modifier)
            .then(colors.rim?.let { Modifier.border(BorderStroke(1.dp, it), shape) } ?: Modifier)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggle,
                onLongClick = onLongPress,
            ),
        content = {
            Box(Modifier.layoutId(Part.ART).morph(open, metrics.art)) {
                IslandArt(
                    url = track.artworkUrl,
                    shapeKind = config.artShape,
                    spinning = config.style == IslandConfig.STYLE_EXPRESSIVE_PLUS &&
                        track.isPlaying &&
                        config.artShape >= IslandConfig.SHAPE_COOKIE,
                )
            }
            Box(
                Modifier.layoutId(Part.BARS).morph(open, metrics.bars) { f ->
                    if (metrics.barsWhenClosed) 1f else fade(f, 0.4f)
                },
            ) {
                EqualizerBars(track.isPlaying, colors.bars)
            }
            Box(
                Modifier.layoutId(Part.PLAY).morph(open, metrics.play) { f ->
                    if (metrics.playWhenClosed) 1f else fade(f, 0.45f)
                },
            ) {
                PlayButton(
                    playing = track.isPlaying,
                    colors = colors,
                    expressive = expressive,
                    enabled = expanded || metrics.playWhenClosed,
                ) {
                    onInteract()
                    controls.toggle()
                }
            }
            Box(Modifier.layoutId(Part.PREV).morph(open, metrics.prev to metrics.prev) { f -> fade(f, 0.5f) }) {
                IslandButton(
                    icon = Icons.Rounded.SkipPrevious,
                    label = stringResource(R.string.island_previous),
                    enabled = expanded,
                    active = track.hasPrevious,
                    tint = colors.content,
                ) {
                    onInteract()
                    controls.previous()
                }
            }
            Box(Modifier.layoutId(Part.NEXT).morph(open, metrics.next to metrics.next) { f -> fade(f, 0.5f) }) {
                IslandButton(
                    icon = Icons.Rounded.SkipNext,
                    label = stringResource(R.string.island_next_track),
                    enabled = expanded,
                    active = track.hasNext,
                    tint = colors.content,
                ) {
                    onInteract()
                    controls.next()
                }
            }
            metrics.caption?.let { caption ->
                Column(Modifier.layoutId(Part.CAPTION).morph(open, caption to caption) { f -> 1f - fade(f, 0f, 0.5f) }) {
                    Text(
                        text = track.title,
                        color = colors.content,
                        fontSize = sp(13f * t),
                        lineHeight = sp(13f * t * LINE),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = track.artist,
                        color = colors.secondary,
                        fontSize = sp(11f * t),
                        lineHeight = sp(11f * t * LINE),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Column(Modifier.layoutId(Part.TEXT).morph(open, metrics.text to metrics.text, rise = true) { f -> fade(f, 0.4f) }) {
                Text(
                    text = track.title,
                    color = colors.content,
                    fontSize = sp(16f * t),
                    lineHeight = sp(16f * t * LINE),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (expanded) Modifier.basicMarquee(iterations = Int.MAX_VALUE) else Modifier),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = track.artist,
                    color = colors.secondary,
                    fontSize = sp(13f * t),
                    lineHeight = sp(13f * t * LINE),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Box(Modifier.layoutId(Part.PROGRESS).morph(open, metrics.progress to metrics.progress) { f -> fade(f, 0.5f) }) {
                IslandProgress(controls, track, expanded, colors, t, onInteract)
            }
        },
    ) { measurables, _ ->
        // Read here, in layout, so a frame of the spring only moves things.
        val f = open.value
        val width = mix(metrics.compactW, metrics.expandedW, f).coerceAtLeast(metrics.compactW * 0.5f).dp.roundToPx()
        val height = mix(metrics.compactH, metrics.expandedH, f).coerceAtLeast(metrics.compactH * 0.5f).dp.roundToPx()
        val placed = measurables.map { measurable ->
            val slots = metrics.slots(measurable.layoutId as Part)
            val to = slots.second
            val placeable = measurable.measure(
                Constraints.fixed(to.w.dp.roundToPx().coerceAtLeast(0), to.h.dp.roundToPx().coerceAtLeast(0)),
            )
            placeable to slots
        }
        layout(width, height) {
            placed.forEach { (placeable, slots) ->
                val (from, to) = slots
                placeable.place(mix(from.x, to.x, f).dp.roundToPx(), mix(from.y, to.y, f).dp.roundToPx())
            }
        }
    }
}

/**
 * The island as the overlay window shows it: it opens on a tap, closes by itself
 * after a while without a touch, and keeps its window steady while it moves.
 *
 * The window is made big enough for the open island the moment it starts
 * opening and shrinks back once it has closed. A window that followed the
 * animation would be re-laid-out by the system on every frame, which is what
 * made the first versions flicker.
 */
@Composable
internal fun OverlayIsland(track: MediaWidgetSnapshot, geo: IslandGeo) {
    val context = LocalContext.current
    val config = rememberIslandConfig()
    val metrics = remember(config, geo) { islandMetrics(config, geo) }
    var expanded by remember { mutableStateOf(false) }
    var windowBig by remember { mutableStateOf(false) }
    var touches by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val k = config.speed / 100f
    fun open() {
        if (expanded) return
        scope.launch {
            // The window grows first and the island a few frames later, so the
            // first frames of the opening are not cut off by a window that has
            // not caught up yet.
            windowBig = true
            delay(WINDOW_SETTLE_MS)
            expanded = true
        }
    }
    LaunchedEffect(track.mediaId) {
        if (config.autoExpand && track.hasTrack) open()
    }
    LaunchedEffect(expanded, touches) {
        if (expanded) {
            delay(OPEN_MS)
            expanded = false
        } else {
            delay((700f / k).toLong())
            windowBig = false
        }
    }
    Box(
        modifier = if (windowBig) {
            Modifier.size((metrics.expandedW + 24f).dp, (metrics.expandedH + 16f).dp)
        } else {
            Modifier
        },
        contentAlignment = anchorOf(metrics.layout, config.align),
    ) {
        IslandPill(
            track = track,
            config = config,
            metrics = metrics,
            expanded = expanded,
            controls = IslandPlayer,
            onToggle = {
                touches++
                if (expanded) {
                    expanded = false
                } else {
                    open()
                }
            },
            onLongPress = { openPlayer(context) },
            onInteract = { touches++ },
        )
    }
}

/** The island settings as they stand, recomposing whatever reads them when one changes. */
@Composable
internal fun rememberIslandConfig(): IslandConfig {
    val mode by AppSettings.dynamicIslandMode.collectAsState()
    val layout by AppSettings.dynamicIslandLayout.collectAsState()
    val align by AppSettings.dynamicIslandAlign.collectAsState()
    val offsetY by AppSettings.dynamicIslandOffset.collectAsState()
    val offsetX by AppSettings.dynamicIslandOffsetX.collectAsState()
    val style by AppSettings.dynamicIslandStyle.collectAsState()
    val colorMode by AppSettings.dynamicIslandColorMode.collectAsState()
    val color by AppSettings.dynamicIslandColor.collectAsState()
    val artShape by AppSettings.dynamicIslandArtShape.collectAsState()
    val scale by AppSettings.dynamicIslandScale.collectAsState()
    val textScale by AppSettings.dynamicIslandTextScale.collectAsState()
    val iconScale by AppSettings.dynamicIslandIconScale.collectAsState()
    val speed by AppSettings.dynamicIslandSpeed.collectAsState()
    val capsule by AppSettings.dynamicIslandCapsule.collectAsState()
    val radius by AppSettings.dynamicIslandRadius.collectAsState()
    val autoExpand by AppSettings.dynamicIslandAutoExpand.collectAsState()
    return IslandConfig(
        mode = mode,
        layout = layout,
        align = align,
        offsetY = offsetY,
        offsetX = offsetX,
        style = style,
        colorMode = colorMode,
        color = color,
        artShape = artShape,
        scale = scale,
        textScale = textScale,
        iconScale = iconScale,
        speed = speed,
        capsule = capsule,
        radius = radius,
        autoExpand = autoExpand,
    )
}

/** Brings the app forward on its player, as the widget's artwork does. */
internal fun openPlayer(context: Context) {
    val intent = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(PlayerDeepLink.EXTRA_OPEN_PLAYER, true)
    runCatching { context.startActivity(intent) }
}

private val ArtPlaceholder = ColorPainter(Color(0x33FFFFFF))

/**
 * The artwork. Until the next track's artwork has loaded the last one stays up,
 * so a skip never leaves an empty frame. In Expressive+ a scalloped or flower
 * frame turns slowly while music plays.
 */
@Composable
private fun IslandArt(url: String?, shapeKind: Int, spinning: Boolean) {
    val frame = remember(shapeKind) { artShape(shapeKind) }
    var last by remember { mutableStateOf<Painter?>(null) }
    val angle: State<Float>? = if (spinning) {
        rememberInfiniteTransition(label = "turn").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(14_000, easing = LinearEasing), RepeatMode.Restart),
            label = "angle",
        )
    } else {
        null
    }
    AsyncImage(
        model = url,
        contentDescription = null,
        placeholder = last ?: ArtPlaceholder,
        error = last ?: ArtPlaceholder,
        fallback = ArtPlaceholder,
        onSuccess = { last = it.painter },
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { rotationZ = angle?.value ?: 0f }
            .clip(frame)
            .background(Color.White.copy(alpha = 0.12f)),
    )
}

/** The frame the artwork is cut to. */
internal fun artShape(kind: Int): Shape = when (kind) {
    IslandConfig.SHAPE_ROUNDED -> RoundedCornerShape(percent = 24)
    IslandConfig.SHAPE_SQUIRCLE -> SquircleShape
    IslandConfig.SHAPE_COOKIE -> CookieShape
    IslandConfig.SHAPE_FLOWER -> FlowerShape
    else -> CircleShape
}

/** A circle with scalloped edges. */
private class ScallopShape(private val lobes: Int, private val depth: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radius = min(cx, cy) / (1f + depth)
        val steps = 144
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

private val CookieShape: Shape = ScallopShape(lobes = 9, depth = 0.07f)
private val FlowerShape: Shape = ScallopShape(lobes = 6, depth = 0.16f)

/** A superellipse: flatter sides than a circle, softer corners than a square. */
private object SquircleShape : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        val a = size.width / 2f
        val b = size.height / 2f
        val steps = 120
        for (n in 0..steps) {
            val angle = 2.0 * PI * n / steps
            val c = cos(angle)
            val s = sin(angle)
            val x = a + a * (sign(c) * abs(c).pow(0.5)).toFloat()
            val y = b + b * (sign(s) * abs(s).pow(0.5)).toFloat()
            if (n == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return Outline.Generic(path)
    }
}

@Composable
private fun PlayButton(
    playing: Boolean,
    colors: IslandColors,
    expressive: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    // Expressive styles square the button off while paused, as their play buttons do.
    val corner by animateFloatAsState(if (!expressive || playing) 50f else 30f, label = "playCorner")
    Box(
        Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(percent = corner.roundToInt()))
            .background(colors.accent)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            contentDescription = stringResource(if (playing) R.string.island_pause else R.string.island_play),
            tint = colors.onAccent,
            modifier = Modifier.fillMaxSize(0.56f),
        )
    }
}

@Composable
private fun IslandButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    active: Boolean,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .clip(CircleShape)
            .clickable(enabled = enabled && active, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint.copy(alpha = if (active) 1f else 0.35f),
            modifier = Modifier.fillMaxSize(0.62f),
        )
    }
}

/** Three bars that move while music plays and rest low when it does not. Drawn, not laid out. */
@Composable
private fun EqualizerBars(playing: Boolean, color: Color) {
    val levels: List<State<Float>>? = if (playing) {
        val transition = rememberInfiniteTransition(label = "bars")
        listOf(380, 520, 440).map { period ->
            transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(period, easing = LinearEasing), RepeatMode.Reverse),
                label = "bar",
            )
        }
    } else {
        null
    }
    Spacer(
        Modifier
            .fillMaxSize()
            .drawBehind {
                val barWidth = size.width * 3f / 13f
                val gap = (size.width - 3f * barWidth) / 2f
                for (index in 0 until 3) {
                    val level = levels?.get(index)?.value ?: 0.25f
                    val barHeight = size.height * level
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(index * (barWidth + gap), size.height - barHeight),
                        size = Size(barWidth, barHeight),
                        cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                    )
                }
            },
    )
}

/** Where the track is, with a bar that can be tapped or dragged to seek. */
@Composable
private fun IslandProgress(
    controls: IslandControls,
    track: MediaWidgetSnapshot,
    expanded: Boolean,
    colors: IslandColors,
    textScale: Float,
    onInteract: () -> Unit,
) {
    val density = LocalDensity.current
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(expanded, track.mediaId, track.isPlaying) {
        if (!expanded) return@LaunchedEffect
        while (true) {
            if (dragging == null) {
                position = controls.position() ?: 0L
                duration = controls.duration() ?: 0L
            }
            delay(if (track.isPlaying) 500L else 1_000L)
        }
    }
    val known = duration > 0L
    val fraction = dragging ?: if (known) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val shownPosition = if (dragging != null) (fraction * duration).toLong() else position
    val timeSize = with(density) { (11f * textScale).dp.toSp() }
    val timeLine = with(density) { (11f * textScale * LINE).dp.toSp() }
    Column(Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(BAR_ROW_DP.dp)
                .then(
                    if (expanded && known) {
                        Modifier
                            .pointerInput(duration) {
                                detectTapGestures { offset ->
                                    onInteract()
                                    val target = ((offset.x / size.width).coerceIn(0f, 1f) * duration).toLong()
                                    controls.seekTo(target)
                                    position = target
                                }
                            }
                            .pointerInput(duration) {
                                detectHorizontalDragGestures(
                                    onDragStart = { offset ->
                                        onInteract()
                                        dragging = (offset.x / size.width).coerceIn(0f, 1f)
                                    },
                                    onDragEnd = {
                                        dragging?.let { done ->
                                            val target = (done * duration).toLong()
                                            controls.seekTo(target)
                                            position = target
                                        }
                                        dragging = null
                                    },
                                    onDragCancel = { dragging = null },
                                ) { change, _ ->
                                    change.consume()
                                    onInteract()
                                    dragging = (change.position.x / size.width).coerceIn(0f, 1f)
                                }
                            }
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(colors.secondary.copy(alpha = 0.3f)),
            )
            Box(
                Modifier
                    .fillMaxWidth(fraction)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(colors.content),
            )
        }
        Spacer(Modifier.height(2.dp))
        Row(Modifier.fillMaxWidth()) {
            Text(
                text = if (known) formatTime(shownPosition) else "",
                color = colors.secondary,
                fontSize = timeSize,
                lineHeight = timeLine,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = if (known) "-" + formatTime(duration - shownPosition) else "",
                color = colors.secondary,
                fontSize = timeSize,
                lineHeight = timeLine,
                maxLines = 1,
            )
        }
    }
}

private fun formatTime(ms: Long): String {
    val seconds = (ms / 1000L).coerceAtLeast(0L)
    return "%d:%02d".format(seconds / 60L, seconds % 60L)
}

/** What an island is painted with. */
internal class IslandColors(
    val fill: Brush,
    val sheen: Brush?,
    val rim: Brush?,
    val content: Color,
    val secondary: Color,
    val accent: Color,
    val onAccent: Color,
    val bars: Color,
)

private val GlassTop = Color(0xCC26262B)
private val GlassBottom = Color(0xE60C0C0F)
private val GlassSheen = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.16f), Color.Transparent), endY = 90f)
private val GlassRim = Brush.linearGradient(
    listOf(Color.White.copy(alpha = 0.55f), Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = 0.28f)),
)

@Composable
private fun islandColors(config: IslandConfig, artColor: Color?, context: Context): IslandColors {
    val scheme: ColorScheme = remember(context) {
        if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(context) else darkColorScheme()
    }
    val custom = when (config.colorMode) {
        IslandConfig.COLOR_ALBUM -> artColor
        IslandConfig.COLOR_CUSTOM -> Color(config.color)
        else -> null
    }
    val glass = config.style == IslandConfig.STYLE_GLASS
    return remember(config.style, custom, scheme) {
        if (custom != null) tinted(custom, glass) else styled(config.style, scheme)
    }
}

/** A chosen colour, with text and controls in black or white, whichever reads on it. */
private fun tinted(color: Color, glass: Boolean): IslandColors {
    val light = color.luminance() > 0.45f
    val content = if (light) Color(0xFF111114) else Color.White
    return IslandColors(
        fill = if (glass) {
            Brush.verticalGradient(listOf(color.copy(alpha = 0.78f), color.copy(alpha = 0.92f)))
        } else {
            SolidColor(color)
        },
        sheen = if (glass) GlassSheen else null,
        rim = if (glass) GlassRim else null,
        content = content,
        secondary = content.copy(alpha = 0.7f),
        accent = content,
        onAccent = color.copy(alpha = 1f),
        bars = content,
    )
}

private fun styled(style: Int, scheme: ColorScheme): IslandColors = when (style) {
    // Material 3 Expressive: one tonal surface, the wallpaper's own accent.
    IslandConfig.STYLE_EXPRESSIVE -> IslandColors(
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
    IslandConfig.STYLE_EXPRESSIVE_PLUS -> IslandColors(
        fill = Brush.linearGradient(listOf(scheme.primaryContainer, scheme.tertiaryContainer)),
        sheen = null,
        rim = null,
        content = scheme.onPrimaryContainer,
        secondary = scheme.onPrimaryContainer.copy(alpha = 0.72f),
        accent = scheme.primary,
        onAccent = scheme.onPrimary,
        bars = scheme.onPrimaryContainer,
    )
    // Black: the colour of the camera hole, so capsule and camera read as one piece.
    IslandConfig.STYLE_BLACK -> IslandColors(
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
        sheen = GlassSheen,
        rim = GlassRim,
        content = Color.White,
        secondary = Color.White.copy(alpha = 0.7f),
        accent = Color.White,
        onAccent = Color.Black,
        bars = Color.White,
    )
}

/** The artwork's colour while [enabled]; the last one stays until the next is known. */
@Composable
private fun rememberArtColor(url: String?, enabled: Boolean): Color? {
    val context = LocalContext.current
    val color by produceState(initialValue = if (enabled) IslandArtwork.cachedColor(url) else null, url, enabled) {
        value = if (enabled && url != null) IslandArtwork.color(context, url) ?: value else null
    }
    return color
}

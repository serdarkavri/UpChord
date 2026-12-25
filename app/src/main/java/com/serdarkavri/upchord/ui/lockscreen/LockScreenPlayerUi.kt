package com.serdarkavri.upchord.ui.lockscreen

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRouter2
import android.os.Build
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Size as CoilSize
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.lyrics.LyricLine
import com.serdarkavri.upchord.data.lyrics.LyricsRepository
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.ui.island.DynamicIsland
import com.serdarkavri.upchord.ui.island.IslandArtwork
import com.serdarkavri.upchord.ui.island.IslandPlayer
import com.serdarkavri.upchord.ui.theme.SFProDisplayLegacy
import com.serdarkavri.upchord.widget.MediaWidgetSnapshot
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Full-screen iOS 26 / BitChord-style Lock Screen Music Player UI:
 * - Full-bleed edge-to-edge album artwork with dynamic palette scrim
 * - Customizable top clock (Compact, Liquid Glass, iOS Classic, Material Expressive)
 *   with selectable font family, color mode, and true on-device Depth Effect layering
 * - Frosted glass bottom media card with interactive scrubber, star, prev/play/next, and synced lyrics
 * - Bottom-left Flashlight quick toggle & bottom-right Audio Output switcher + swipe-up home bar
 */
@Composable
internal fun LockScreenPlayerScreen(
    previewMode: Boolean,
    onDismiss: () -> Unit,
    onOpenPlayer: () -> Unit,
) {
    val context = LocalContext.current
    val track by DynamicIsland.currentTrack.collectAsState()
    val controllerPlaying by IslandPlayer.playing.collectAsState()
    val clockStyle by AppSettings.lockScreenClockStyle.collectAsState()
    val clockFont by AppSettings.lockScreenClockFont.collectAsState()
    val clockColorMode by AppSettings.lockScreenClockColor.collectAsState()
    val depthEnabled by AppSettings.lockScreenDepthEffect.collectAsState()
    val clockOpacity by AppSettings.lockScreenClockOpacity.collectAsState()
    val liveLyricsEnabled by AppSettings.lockScreenLiveLyrics.collectAsState()

    val isPlaying = controllerPlaying ?: track.isPlaying

    // Live clock & date ticker
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            val nextTick = 1_000L - (nowMillis % 1_000L)
            delay(nextTick.coerceIn(250L, 1_000L))
        }
    }

    // Live playback position & duration ticker
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var draggingFraction by remember { mutableStateOf<Float?>(null) }

    LaunchedEffect(track.mediaId, isPlaying) {
        while (true) {
            if (draggingFraction == null) {
                IslandPlayer.position()?.let { positionMs = it.coerceAtLeast(0L) }
                IslandPlayer.duration()?.let { durationMs = it.coerceAtLeast(0L) }
            }
            delay(if (isPlaying) 250L else 600L)
        }
    }

    // Upgrade thumbnail URLs to 2400px master resolution so 9:20 full-bleed crop stays 1:1 sharp
    val highResArtworkUrl = remember(track.artworkUrl) {
        lockScreenFullResArtworkUrl(track.artworkUrl)
    }

    // Dynamic palette accent from album artwork for the bottom glass glow & adaptive clock color
    var rawTint by remember { mutableStateOf(Color(0xFF141822)) }
    LaunchedEffect(highResArtworkUrl) {
        val url = highResArtworkUrl
        rawTint = if (url.isNullOrBlank()) {
            Color(0xFF141822)
        } else {
            IslandArtwork.color(context, url) ?: Color(0xFF141822)
        }
    }
    val artworkTint by animateColorAsState(
        targetValue = rawTint,
        animationSpec = tween(durationMillis = 550),
        label = "lockScreenTint",
    )

    // Measure top clock-band brightness so clock color auto-adapts on bright vs dark covers
    // Synced lyrics state (loaded on demand or automatically when live lyrics ticker is enabled)
    var showLyrics by remember { mutableStateOf(false) }

    var clockBand by remember { mutableStateOf(LockScreenDepthEffect.ClockBandAnalysis()) }
    LaunchedEffect(highResArtworkUrl) {
        clockBand = if (highResArtworkUrl.isNullOrBlank()) {
            LockScreenDepthEffect.ClockBandAnalysis()
        } else {
            LockScreenDepthEffect.analyzeClockBand(context, highResArtworkUrl)
        }
    }
    val isBrightTop = clockBand.isBrightTop && !showLyrics
    val adaptiveClockColor = if (showLyrics) Color.White else clockBand.adaptiveColor
    val adaptiveHaloColor = if (showLyrics) Color.Black.copy(alpha = 0.62f) else clockBand.haloColor

    // On-device foreground subject cutout for iOS-style Depth Effect (full high-res cutout)
    var depthCutout by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(highResArtworkUrl, depthEnabled) {
        depthCutout = if (depthEnabled && !highResArtworkUrl.isNullOrBlank()) {
            LockScreenDepthEffect.extractForeground(context, highResArtworkUrl)
        } else {
            null
        }
    }
    var lyricsLines by remember { mutableStateOf<List<LyricLine>>(emptyList()) }
    var lyricsLoading by remember { mutableStateOf(false) }

    LaunchedEffect(showLyrics, liveLyricsEnabled, track.mediaId) {
        if (!showLyrics && !liveLyricsEnabled) return@LaunchedEffect
        val id = track.mediaId
        if (id.isNullOrBlank()) {
            lyricsLines = emptyList()
            return@LaunchedEffect
        }
        lyricsLoading = true
        val res = runCatching {
            LyricsRepository.lyrics(
                videoId = id,
                title = track.title,
                artist = track.artist,
                durationMs = durationMs.takeIf { it > 0L } ?: 180_000L,
            )
        }.getOrNull()
        lyricsLines = res?.lines?.filter { !it.isGap && it.text.isNotBlank() }.orEmpty()
        lyricsLoading = false
    }

    // Flashlight torch state
    var torchOn by remember { mutableStateOf(false) }
    val toggleTorch = remember(context) {
        {
            val next = !torchOn
            if (setFlashlight(context, next)) {
                torchOn = next
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (torchOn) setFlashlight(context, false)
        }
    }

    // Vertical swipe-up to dismiss
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    val animatedOffsetY by animateFloatAsState(
        targetValue = dragOffsetY,
        animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMedium),
        label = "lockSwipeDismiss",
    )
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 120.dp.toPx() }

    val effectivePos = draggingFraction?.let { frac ->
        (frac * durationMs.coerceAtLeast(1L)).toLong()
    } ?: positionMs

    val showDepthLayer = depthEnabled &&
        depthCutout != null &&
        clockStyle != LockScreenController.CLOCK_COMPACT &&
        !showLyrics

    val clockHitHeight = when (clockStyle) {
        LockScreenController.CLOCK_COMPACT -> 56.dp
        LockScreenController.CLOCK_MATERIAL_EXPRESSIVE -> 224.dp
        else -> 148.dp
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .offset { IntOffset(0, animatedOffsetY.roundToInt().coerceAtMost(0)) }
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onVerticalDrag = { _, dragAmount ->
                        val next = (dragOffsetY + dragAmount).coerceAtMost(0f)
                        dragOffsetY = next
                    },
                    onDragEnd = {
                        val shouldDismiss = dragOffsetY <= -dismissThresholdPx
                        dragOffsetY = 0f
                        if (shouldDismiss) {
                            onDismiss()
                        }
                    },
                    onDragCancel = { dragOffsetY = 0f },
                )
            },
    ) {
        // 1. Full-bleed edge-to-edge full-resolution album artwork background
        AnimatedContent(
            targetState = highResArtworkUrl,
            transitionSpec = { fadeIn(tween(420)) togetherWith fadeOut(tween(420)) },
            label = "lockArtBackground",
            modifier = Modifier.fillMaxSize(),
        ) { artUrl ->
            if (!artUrl.isNullOrBlank()) {
                val artRequest = remember(artUrl, context) {
                    ImageRequest.Builder(context)
                        .data(artUrl)
                        .size(CoilSize.ORIGINAL)
                        .precision(Precision.EXACT)
                        .build()
                }
                AsyncImage(
                    model = artRequest,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (showLyrics) Modifier.blur(26.dp) else Modifier),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF1D2230), Color(0xFF0B0D12), Color.Black),
                            ),
                        ),
                )
            }
        }

        // 2. Top legibility gradient + rich bottom artwork-tinted atmospheric gradient
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Black.copy(alpha = if (isBrightTop) 0.18f else 0.56f),
                        0.18f to Color.Black.copy(alpha = if (isBrightTop) 0.06f else 0.24f),
                        0.34f to Color.Transparent,
                        0.58f to artworkTint.copy(alpha = 0.25f),
                        0.82f to artworkTint.copy(alpha = 0.72f),
                        1.0f to Color.Black.copy(alpha = 0.94f),
                    ),
                ),
        )

        // 3. Primary Clock layer (sits behind the foreground subject cutout when Depth Effect is active)
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 20.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            LockScreenClockHeader(
                nowMillis = nowMillis,
                clockStyle = clockStyle,
                clockFont = clockFont,
                clockColorMode = clockColorMode,
                clockOpacity = clockOpacity,
                isBrightTop = isBrightTop,
                adaptiveColor = adaptiveClockColor,
                haloColor = adaptiveHaloColor,
                artworkTint = artworkTint,
                specularGhost = false,
            )
        }

        // 4. True Depth Effect foreground subject cutout layered cleanly OVER the clock
        androidx.compose.animation.AnimatedVisibility(
            visible = showDepthLayer,
            enter = fadeIn(tween(320)),
            exit = fadeOut(tween(220)),
            modifier = Modifier.fillMaxSize(),
        ) {
            depthCutout?.let { cutout ->
                Image(
                    bitmap = cutout,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // 5. Subtle specular readability rim over the cutout so overlapped digits stay effortless to read
        if (showDepthLayer) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp)
                    .alpha((0.46f * clockOpacity).coerceIn(0.28f, 0.56f)),
                contentAlignment = Alignment.TopCenter,
            ) {
                LockScreenClockHeader(
                    nowMillis = nowMillis,
                    clockStyle = clockStyle,
                    clockFont = clockFont,
                    clockColorMode = clockColorMode,
                    clockOpacity = clockOpacity,
                    isBrightTop = isBrightTop,
                    adaptiveColor = adaptiveClockColor,
                    haloColor = adaptiveHaloColor,
                    artworkTint = artworkTint,
                    specularGhost = true,
                )
            }
        }

        // 6. Interactive Foreground Column: clock tap zone + optional lyrics + bottom glass card + quick actions
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Transparent tap zone over the clock to cycle all 4 clock styles
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(clockHitHeight)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            val next = (clockStyle + 1) % LockScreenController.CLOCK_STYLE_COUNT
                            AppSettings.setLockScreenClockStyle(next)
                        },
                    ),
            )

            // Middle area: full synced lyrics when expanded, or floating live 2-line lyric ticker above the card
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = showLyrics,
                    enter = fadeIn(tween(240)),
                    exit = fadeOut(tween(200)),
                ) {
                    LockScreenLyricsPanel(
                        lines = lyricsLines,
                        loading = lyricsLoading,
                        positionMs = effectivePos,
                        onSeek = { ms -> IslandPlayer.seekTo(ms) },
                    )
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = !showLyrics && liveLyricsEnabled && lyricsLines.isNotEmpty(),
                    enter = fadeIn(tween(260)),
                    exit = fadeOut(tween(180)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 14.dp),
                ) {
                    LockScreenLiveLyricTicker(
                        lines = lyricsLines,
                        positionMs = effectivePos,
                        onExpand = { showLyrics = true },
                    )
                }
            }

            // Frosted Liquid Glass Media Control Card
            LockScreenMediaCard(
                track = track,
                isPlaying = isPlaying,
                positionMs = effectivePos,
                durationMs = durationMs,
                lyricsOpen = showLyrics,
                artworkTint = artworkTint,
                onScrubChange = { frac -> draggingFraction = frac },
                onScrubCommit = { frac ->
                    val target = (frac * durationMs.coerceAtLeast(0L)).toLong()
                    positionMs = target
                    draggingFraction = null
                    IslandPlayer.seekTo(target)
                },
                onToggleLike = { IslandPlayer.toggleLike() },
                onPrevious = { IslandPlayer.previous() },
                onPlayPause = { if (isPlaying) IslandPlayer.pause() else IslandPlayer.play() },
                onNext = { IslandPlayer.next() },
                onToggleLyrics = { showLyrics = !showLyrics },
                onOpenPlayer = onOpenPlayer,
            )

            Spacer(Modifier.height(22.dp))

            // Bottom Quick Action Row: Flashlight (left), Biometric / PIN / Pattern Unlock (center), Audio Output (right)
            val hasFingerprint = remember(context) {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)
            }
            val isSecureLock = remember(context) {
                context.getSystemService(KeyguardManager::class.java)?.isKeyguardSecure == true
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LockQuickCircleButton(
                    icon = if (torchOn) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
                    active = torchOn,
                    onClick = toggleTorch,
                )

                // Direct system unlock trigger (Fingerprint / Face / Pattern / PIN / Password)
                Box(
                    modifier = Modifier
                        .size(58.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.14f))
                        .border(1.dp, Color.White.copy(alpha = 0.34f), CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (hasFingerprint && (isSecureLock || previewMode)) {
                            Icons.Rounded.Fingerprint
                        } else {
                            Icons.Rounded.LockOpen
                        },
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.94f),
                        modifier = Modifier.size(30.dp),
                    )
                }

                LockQuickCircleButton(
                    icon = Icons.Rounded.GraphicEq,
                    active = false,
                    onClick = {
                        val opened = if (Build.VERSION.SDK_INT >= 34) {
                            runCatching {
                                MediaRouter2.getInstance(context).showSystemOutputSwitcher()
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                        if (!opened) onOpenPlayer()
                    },
                )
            }

            Spacer(Modifier.height(14.dp))

            // iOS-style bottom home indicator bar
            Box(
                modifier = Modifier
                    .width(134.dp)
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.85f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )

            Spacer(Modifier.height(8.dp))
        }

        // Preview-only close chip in top-right corner so testing from Settings is effortless
        if (previewMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 10.dp, end = 14.dp)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .border(0.8.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

private fun resolveClockFontFamily(clockFont: Int): FontFamily {
    return when (clockFont) {
        LockScreenController.FONT_EXPRESSIVE -> FontFamily.SansSerif
        LockScreenController.FONT_SERIF -> FontFamily.Serif
        LockScreenController.FONT_MONO -> FontFamily.Monospace
        else -> SFProDisplayLegacy
    }
}

private fun resolveClockBaseColor(
    clockColorMode: Int,
    artworkTint: Color,
    isBrightTop: Boolean,
    adaptiveColor: Color,
): Color {
    return if (isBrightTop) {
        when (clockColorMode) {
            LockScreenController.COLOR_ALBUM -> lerp(artworkTint, adaptiveColor, 0.68f)
            LockScreenController.COLOR_GRADIENT -> lerp(artworkTint, adaptiveColor, 0.74f)
            else -> adaptiveColor
        }
    } else {
        when (clockColorMode) {
            LockScreenController.COLOR_ALBUM -> lerp(artworkTint, adaptiveColor, 0.62f)
            LockScreenController.COLOR_GRADIENT -> lerp(artworkTint, adaptiveColor, 0.44f)
            else -> adaptiveColor
        }
    }
}

private fun resolveClockBrush(
    clockColorMode: Int,
    artworkTint: Color,
    isLiquidGlass: Boolean,
    opacity: Float,
    isBrightTop: Boolean,
    adaptiveColor: Color,
): Brush {
    val op = opacity.coerceIn(0.30f, 1.00f)
    val primary = adaptiveColor
    val albumMain = if (isBrightTop) lerp(artworkTint, adaptiveColor, 0.62f) else lerp(artworkTint, adaptiveColor, 0.56f)
    val albumDeep = if (isBrightTop) lerp(artworkTint, Color(0xFF080A10), 0.74f) else lerp(artworkTint, Color.White, 0.28f)

    return if (isLiquidGlass) {
        val aTop = (0.98f * op).coerceIn(0.28f, 1.0f)
        val aMid = (0.78f * op).coerceIn(0.20f, 0.95f)
        val aBot = (0.58f * op).coerceIn(0.14f, 0.88f)
        when (clockColorMode) {
            LockScreenController.COLOR_ALBUM -> Brush.verticalGradient(
                0.0f to albumMain.copy(alpha = aTop),
                0.52f to albumMain.copy(alpha = aMid),
                1.0f to albumDeep.copy(alpha = aBot),
            )
            LockScreenController.COLOR_GRADIENT -> Brush.verticalGradient(
                0.0f to primary.copy(alpha = aTop),
                0.55f to albumMain.copy(alpha = aMid),
                1.0f to albumDeep.copy(alpha = aBot),
            )
            else -> Brush.verticalGradient(
                0.0f to primary.copy(alpha = aTop),
                0.52f to primary.copy(alpha = aMid),
                1.0f to primary.copy(alpha = aBot),
            )
        }
    } else {
        when (clockColorMode) {
            LockScreenController.COLOR_ALBUM -> Brush.verticalGradient(
                listOf(albumMain.copy(alpha = op), albumDeep.copy(alpha = op)),
            )
            LockScreenController.COLOR_GRADIENT -> Brush.verticalGradient(
                listOf(primary.copy(alpha = op), albumMain.copy(alpha = op), albumDeep.copy(alpha = op)),
            )
            else -> Brush.verticalGradient(
                listOf(primary.copy(alpha = op), primary.copy(alpha = (0.94f * op).coerceIn(0.28f, 1f))),
            )
        }
    }
}

@Composable
private fun LockScreenClockHeader(
    nowMillis: Long,
    clockStyle: Int,
    clockFont: Int,
    clockColorMode: Int,
    clockOpacity: Float,
    isBrightTop: Boolean,
    adaptiveColor: Color,
    haloColor: Color,
    artworkTint: Color,
    specularGhost: Boolean,
) {
    val context = LocalContext.current
    val is24h = remember(context) { DateFormat.is24HourFormat(context) }
    val locale = remember { Locale.getDefault() }
    val timeText = remember(nowMillis / 1_000L, is24h, locale) {
        SimpleDateFormat(if (is24h) "H:mm" else "h:mm", locale).format(Date(nowMillis))
    }
    val hourText = remember(nowMillis / 1_000L, is24h, locale) {
        SimpleDateFormat(if (is24h) "HH" else "hh", locale).format(Date(nowMillis))
    }
    val minuteText = remember(nowMillis / 1_000L, locale) {
        SimpleDateFormat("mm", locale).format(Date(nowMillis))
    }
    val dateText = remember(nowMillis / 60_000L, locale) {
        SimpleDateFormat("EEE, d MMM", locale).format(Date(nowMillis))
    }

    val fontFamily = remember(clockFont) { resolveClockFontFamily(clockFont) }
    val baseColor = resolveClockBaseColor(clockColorMode, artworkTint, isBrightTop, adaptiveColor)
    val shadow = remember(haloColor) {
        Shadow(
            color = haloColor,
            offset = Offset(0f, 2f),
            blurRadius = 18f,
        )
    }

    AnimatedContent(
        targetState = clockStyle,
        transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(180)) },
        label = "lockClockStyle",
    ) { style ->
        when (style) {
            LockScreenController.CLOCK_COMPACT -> {
                // Style 0: Compact single-line header ("10:30   Cum, 25 Ara")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = timeText,
                        style = TextStyle(
                            color = baseColor.copy(alpha = clockOpacity),
                            fontFamily = fontFamily,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                            shadow = shadow,
                        ),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = dateText,
                        style = TextStyle(
                            color = baseColor.copy(alpha = 0.82f),
                            fontFamily = fontFamily,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium,
                            shadow = shadow,
                        ),
                    )
                }
            }

            LockScreenController.CLOCK_IOS_CLASSIC -> {
                // Style 2: Crisp classic iOS bold clock
                val solidBrush = resolveClockBrush(clockColorMode, artworkTint, isLiquidGlass = false, opacity = clockOpacity, isBrightTop = isBrightTop, adaptiveColor = adaptiveColor)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = dateText,
                        style = TextStyle(
                            color = baseColor.copy(alpha = 0.94f),
                            fontFamily = fontFamily,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            shadow = shadow,
                        ),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = timeText,
                        style = TextStyle(
                            brush = solidBrush,
                            fontFamily = fontFamily,
                            fontSize = 92.sp,
                            lineHeight = 92.sp,
                            letterSpacing = if (clockFont == LockScreenController.FONT_MONO) (-1).sp else (-2.8).sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                            shadow = if (specularGhost) {
                                null
                            } else {
                                Shadow(
                                    color = Color.Black.copy(alpha = 0.36f),
                                    offset = Offset(0f, 5f),
                                    blurRadius = 20f,
                                )
                            },
                        ),
                    )
                }
            }

            LockScreenController.CLOCK_MATERIAL_EXPRESSIVE -> {
                // Style 3: Android 16 / Material 3 Expressive stacked giant two-line clock
                val topBrush = resolveClockBrush(clockColorMode, artworkTint, isLiquidGlass = false, opacity = clockOpacity, isBrightTop = isBrightTop, adaptiveColor = adaptiveColor)
                val bottomAccent = lerp(artworkTint, Color.White, 0.50f)
                val bottomBrush = if (clockColorMode == LockScreenController.COLOR_WHITE) {
                    Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.94f * clockOpacity), bottomAccent.copy(alpha = clockOpacity)))
                } else {
                    Brush.verticalGradient(listOf(bottomAccent.copy(alpha = clockOpacity), Color.White.copy(alpha = 0.90f * clockOpacity)))
                }
                val expressiveWeight = if (clockFont == LockScreenController.FONT_SERIF) {
                    FontWeight.Bold
                } else {
                    FontWeight.Black
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Rounded Material Expressive date pill
                    if (!specularGhost) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(artworkTint.copy(alpha = 0.42f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.28f), RoundedCornerShape(50))
                                .padding(horizontal = 14.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = dateText,
                                style = TextStyle(
                                    color = Color.White.copy(alpha = 0.95f),
                                    fontFamily = fontFamily,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 0.4.sp,
                                ),
                            )
                        }
                    } else {
                        Spacer(Modifier.height(28.dp))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = hourText,
                        modifier = Modifier.offset(x = (-12).dp),
                        style = TextStyle(
                            brush = topBrush,
                            fontFamily = fontFamily,
                            fontSize = 86.sp,
                            lineHeight = 78.sp,
                            letterSpacing = (-3).sp,
                            fontWeight = expressiveWeight,
                            fontFeatureSettings = "tnum",
                            shadow = if (specularGhost) {
                                null
                            } else {
                                Shadow(
                                    color = Color.Black.copy(alpha = 0.36f),
                                    offset = Offset(0f, 6f),
                                    blurRadius = 22f,
                                )
                            },
                        ),
                    )
                    Text(
                        text = minuteText,
                        modifier = Modifier.offset(x = 12.dp, y = (-12).dp),
                        style = TextStyle(
                            brush = bottomBrush,
                            fontFamily = fontFamily,
                            fontSize = 86.sp,
                            lineHeight = 78.sp,
                            letterSpacing = (-3).sp,
                            fontWeight = expressiveWeight,
                            fontFeatureSettings = "tnum",
                            shadow = if (specularGhost) {
                                null
                            } else {
                                Shadow(
                                    color = Color.Black.copy(alpha = 0.36f),
                                    offset = Offset(0f, 6f),
                                    blurRadius = 22f,
                                )
                            },
                        ),
                    )
                }
            }

            else -> {
                // Style 1: iOS 26 Liquid Glass refractive clock (translucent fill + luminous specular rim)
                val glassBrush = resolveClockBrush(clockColorMode, artworkTint, isLiquidGlass = true, opacity = clockOpacity, isBrightTop = isBrightTop, adaptiveColor = adaptiveColor)
                val rimAlpha = clockOpacity.coerceAtLeast(0.68f)
                val rimColor = if (isBrightTop) Color.White else Color.White
                val rimBrush = Brush.verticalGradient(
                    0.0f to rimColor.copy(alpha = 0.94f * rimAlpha),
                    0.50f to baseColor.copy(alpha = 0.72f * rimAlpha),
                    1.0f to haloColor.copy(alpha = 0.88f * rimAlpha),
                )
                val tracking = if (clockFont == LockScreenController.FONT_MONO) (-1.2).sp else (-3.5).sp
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = dateText,
                        style = TextStyle(
                            color = baseColor.copy(alpha = 0.92f),
                            fontFamily = fontFamily,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            shadow = shadow,
                        ),
                    )
                    Spacer(Modifier.height(2.dp))
                    Box(contentAlignment = Alignment.Center) {
                        // Frosted glass body
                        if (!specularGhost) {
                            Text(
                                text = timeText,
                                style = TextStyle(
                                    brush = glassBrush,
                                    fontFamily = fontFamily,
                                    fontSize = 96.sp,
                                    lineHeight = 96.sp,
                                    letterSpacing = tracking,
                                    fontWeight = FontWeight.Black,
                                    fontFeatureSettings = "tnum",
                                    shadow = Shadow(
                                        color = if (isBrightTop) Color.White.copy(alpha = 0.52f) else Color.Black.copy(alpha = 0.58f),
                                        offset = Offset(0f, 6f),
                                        blurRadius = 28f,
                                    ),
                                ),
                            )
                        }
                        // Specular Liquid Glass refractive rim
                        Text(
                            text = timeText,
                            style = TextStyle(
                                brush = rimBrush,
                                fontFamily = fontFamily,
                                fontSize = 96.sp,
                                lineHeight = 96.sp,
                                letterSpacing = tracking,
                                fontWeight = FontWeight.Black,
                                fontFeatureSettings = "tnum",
                                drawStyle = Stroke(
                                    width = 3.0f,
                                    join = StrokeJoin.Round,
                                ),
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LockScreenMediaCard(
    track: MediaWidgetSnapshot,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    lyricsOpen: Boolean,
    artworkTint: Color,
    onScrubChange: (Float) -> Unit,
    onScrubCommit: (Float) -> Unit,
    onToggleLike: () -> Unit,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onToggleLyrics: () -> Unit,
    onOpenPlayer: () -> Unit,
) {
    val cardShape = RoundedCornerShape(28.dp)
    val glassFill = Brush.verticalGradient(
        listOf(
            Color(0xFF1C1C22).copy(alpha = 0.62f),
            artworkTint.copy(alpha = 0.34f),
            Color(0xFF101015).copy(alpha = 0.78f),
        ),
    )

    val progress = if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(glassFill)
            .border(0.9.dp, Color.White.copy(alpha = 0.16f), cardShape)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Title & Artist (tap to open full UpChord player)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onOpenPlayer,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = track.title.ifBlank { stringResource(R.string.app_name) },
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            if (track.artist.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = track.artist,
                    color = Color.White.copy(alpha = 0.68f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Interactive iOS-style scrubber row: elapsed | track | -remaining
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatLockTime(positionMs),
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
            )
            Spacer(Modifier.width(10.dp))
            LockScrubberBar(
                progress = progress,
                enabled = durationMs > 0L,
                onScrubChange = onScrubChange,
                onScrubCommit = onScrubCommit,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = if (durationMs > 0L) "-${formatLockTime(remainingMs)}" else "--:--",
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
            )
        }

        Spacer(Modifier.height(14.dp))

        // 5-button transport row: Star | Prev | Play/Pause | Next | Lyrics
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TransportIconButton(
                icon = if (track.isLiked) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                tint = if (track.isLiked) Color(0xFFFFD60A) else Color.White.copy(alpha = 0.72f),
                size = 24.dp,
                onClick = onToggleLike,
            )
            TransportIconButton(
                icon = Icons.Rounded.FastRewind,
                tint = Color.White.copy(alpha = if (track.hasPrevious) 0.96f else 0.40f),
                size = 32.dp,
                onClick = onPrevious,
            )
            TransportIconButton(
                icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                tint = Color.White,
                size = 38.dp,
                onClick = onPlayPause,
            )
            TransportIconButton(
                icon = Icons.Rounded.FastForward,
                tint = Color.White.copy(alpha = if (track.hasNext) 0.96f else 0.40f),
                size = 32.dp,
                onClick = onNext,
            )
            TransportIconButton(
                icon = Icons.Rounded.ChatBubbleOutline,
                tint = if (lyricsOpen) Color.White else Color.White.copy(alpha = 0.72f),
                size = 22.dp,
                highlight = lyricsOpen,
                onClick = onToggleLyrics,
            )
        }
    }
}

@Composable
private fun LockScrubberBar(
    progress: Float,
    enabled: Boolean,
    onScrubChange: (Float) -> Unit,
    onScrubCommit: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    var widthPx by remember { mutableFloatStateOf(1f) }
    var lastDragFrac by remember { mutableFloatStateOf(progress) }

    Box(
        modifier = modifier
            .height(22.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1).toFloat() }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val frac = (offset.x / widthPx).coerceIn(0f, 1f)
                    onScrubCommit(frac)
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        lastDragFrac = (offset.x / widthPx).coerceIn(0f, 1f)
                        onScrubChange(lastDragFrac)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        lastDragFrac = (change.position.x / widthPx).coerceIn(0f, 1f)
                        onScrubChange(lastDragFrac)
                    },
                    onDragEnd = { onScrubCommit(lastDragFrac) },
                    onDragCancel = { onScrubCommit(lastDragFrac) },
                )
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.22f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.90f)),
            )
        }
    }
}

@Composable
private fun TransportIconButton(
    icon: ImageVector,
    tint: Color,
    size: androidx.compose.ui.unit.Dp,
    highlight: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(if (highlight) Color.White.copy(alpha = 0.18f) else Color.Transparent)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size),
        )
    }
}

@Composable
private fun LockQuickCircleButton(
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(
        targetValue = if (active) Color.White.copy(alpha = 0.90f) else Color.Black.copy(alpha = 0.36f),
        animationSpec = tween(200),
        label = "quickBtnBg",
    )
    val tint by animateColorAsState(
        targetValue = if (active) Color.Black else Color.White.copy(alpha = 0.88f),
        animationSpec = tween(200),
        label = "quickBtnTint",
    )
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(bg)
            .border(0.8.dp, Color.White.copy(alpha = if (active) 0.55f else 0.18f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}


@Composable
private fun LockScreenLiveLyricTicker(
    lines: List<LyricLine>,
    positionMs: Long,
    onExpand: () -> Unit,
) {
    val activeIndex = remember(lines, positionMs) {
        var idx = -1
        for (i in lines.indices) {
            if (lines[i].timeMs <= positionMs + 150L) idx = i else break
        }
        idx
    }
    val currentLine = lines.getOrNull(activeIndex)?.text?.trim().orEmpty()
    val nextLine = lines.getOrNull(activeIndex + 1)?.text?.trim().orEmpty()
    if (currentLine.isBlank() && nextLine.isBlank()) return

    val lineShadow = remember {
        Shadow(
            color = Color.Black.copy(alpha = 0.72f),
            offset = Offset(0f, 2f),
            blurRadius = 12f,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color.Black.copy(alpha = 0.24f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onExpand,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedContent(
            targetState = currentLine.ifBlank { nextLine },
            transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(180)) },
            label = "lockLiveLyricCurrent",
        ) { text ->
            Text(
                text = text,
                style = TextStyle(
                    color = Color.White,
                    fontSize = 16.5.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    shadow = lineShadow,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (currentLine.isNotBlank() && nextLine.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = nextLine,
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.58f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    shadow = lineShadow,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LockScreenLyricsPanel(
    lines: List<LyricLine>,
    loading: Boolean,
    positionMs: Long,
    onSeek: (Long) -> Unit,
) {
    val listState = rememberLazyListState()
    val activeIndex = remember(lines, positionMs) {
        var idx = -1
        for (i in lines.indices) {
            if (lines[i].timeMs <= positionMs + 150L) idx = i else break
        }
        idx
    }

    LaunchedEffect(activeIndex) {
        if (activeIndex >= 0) {
            runCatching { listState.animateScrollToItem((activeIndex - 2).coerceAtLeast(0)) }
        }
    }

    if (loading) {
        Icon(
            imageVector = Icons.Rounded.MusicNote,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.55f),
            modifier = Modifier.size(32.dp),
        )
        return
    }
    if (lines.isEmpty()) {
        Text(
            text = stringResource(R.string.lock_screen_no_lyrics),
            color = Color.White.copy(alpha = 0.65f),
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
        )
        return
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = 12.dp),
        contentPadding = PaddingValues(vertical = 28.dp, horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        itemsIndexed(lines) { idx, line ->
            val isCurrent = idx == activeIndex
            val alpha by animateFloatAsState(
                targetValue = if (isCurrent) 1f else 0.42f,
                animationSpec = tween(220),
                label = "lyricAlpha",
            )
            Text(
                text = line.text,
                color = Color.White,
                fontSize = if (isCurrent) 22.sp else 18.sp,
                lineHeight = if (isCurrent) 28.sp else 24.sp,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(alpha)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (line.timeMs > 0L) onSeek(line.timeMs)
                    },
            )
        }
    }
}

private fun formatLockTime(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val minutes = totalSec / 60L
    val seconds = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", minutes, seconds)
}

private fun setFlashlight(context: Context, on: Boolean): Boolean {
    return runCatching {
        val cm = context.getSystemService(CameraManager::class.java) ?: return@runCatching false
        val backFlashId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            hasFlash && isBack
        } ?: cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return@runCatching false
        cm.setTorchMode(backFlashId, on)
        true
    }.getOrDefault(false)
}

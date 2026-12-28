package com.serdarkavri.upchord.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import com.serdarkavri.upchord.sharedui.resources.Res
import com.serdarkavri.upchord.sharedui.resources.video_audio_mode
import com.serdarkavri.upchord.sharedui.resources.video_back_to_video
import com.serdarkavri.upchord.sharedui.resources.video_audio_language
import com.serdarkavri.upchord.sharedui.resources.video_quality
import com.serdarkavri.upchord.sharedui.resources.video_quality_auto
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_language
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_title
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_voice
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_voice_female
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_voice_male
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_mode
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_mode_youtube
import com.serdarkavri.upchord.sharedui.resources.video_dubbing_mode_ai
import com.serdarkavri.upchord.sharedui.resources.video_subtitle_language
import com.serdarkavri.upchord.ui.haptics.Haptic
import com.serdarkavri.upchord.ui.haptics.rememberHaptics
import dev.chrisbanes.haze.HazeState
import org.jetbrains.compose.resources.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.serdarkavri.upchord.data.lyrics.LyricLine
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.ui.theme.HideSystemBars
import kotlinx.coroutines.delay

/** How long the controls stay over a playing video untouched. */
private const val VIDEO_CONTROLS_IDLE_MS = 3_500L

/**
 * A music video on a phone held sideways, or on a tablet whose full-screen
 * button asked for it, in either orientation: the picture is the whole screen,
 * letterboxed in black, with the system bars away. A tap brings the controls
 * up over it — the title, the scrubber and the transport — and they stand
 * down again a few seconds after the last touch while it plays, as in every
 * video player. [onExitFullscreen] goes back to the ordinary landscape player.
 */
@Composable
internal fun FullscreenVideoPlayer(
    song: Song,
    isPlaying: Boolean,
    artRequest: ImageRequest,
    onRenderedChanged: (Boolean) -> Unit,
    rendered: Boolean,
    onExitFullscreen: () -> Unit,
    onOpenQuality: () -> Unit,
    scrubber: @Composable () -> Unit,
    transport: @Composable () -> Unit,
    lyrics: List<LyricLine>? = null,
    playhead: LyricPlayhead? = null,
    modifier: Modifier = Modifier,
) {
    HideSystemBars(true)
    var controlsShown by remember { mutableStateOf(true) }
    // Bumped by every touch on the controls, so the idle timer starts over.
    var touches by remember { mutableIntStateOf(0) }
    LaunchedEffect(controlsShown, isPlaying, touches) {
        if (controlsShown && isPlaying) {
            delay(VIDEO_CONTROLS_IDLE_MS)
            controlsShown = false
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { controlsShown = !controlsShown },
    ) {
        // Black with a spinner until the picture's first frame lands.
        if (!rendered) VideoLoadingBackdrop(Modifier.fillMaxSize())
        MusicVideoSurface(
            videoId = song.videoId,
            fit = true,
            onRenderedChanged = onRenderedChanged,
            modifier = Modifier.fillMaxSize(),
        )

        if (!lyrics.isNullOrEmpty() && playhead != null) {
            VideoSubtitleOverlay(
                trackKey = song.videoId,
                lyrics = lyrics,
                playhead = playhead,
                isPlaying = isPlaying,
                fullscreen = true,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(
                        start = 28.dp,
                        end = 28.dp,
                        bottom = if (controlsShown) 78.dp else 22.dp,
                    ),
            )
        }

        AnimatedVisibility(
            visible = controlsShown,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.62f),
                            0.30f to Color.Transparent,
                            0.55f to Color.Transparent,
                            1f to Color.Black.copy(alpha = 0.78f),
                        ),
                    )
                    // Any touch on the controls starts the idle timer over.
                    // Watched, not taken: a tap on bare picture still reaches
                    // the box below and puts them away.
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial)
                                touches++
                            }
                        }
                    }
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            ) {
                Row(
                    modifier = Modifier.align(Alignment.TopStart).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = song.title,
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = song.artist,
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    VideoCornerControls(fullscreen = true, onToggleFullscreen = onExitFullscreen, onOpenQuality = onOpenQuality)
                }
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .widthIn(max = 420.dp),
                ) {
                    transport()
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    scrubber()
                }
            }
        }
    }
}

/**
 * What stands in for a music video until its first frame lands: black, with a
 * spinner, rather than the still artwork. Shared by the portrait card and the
 * fullscreen landscape player.
 */
@Composable
internal fun VideoLoadingBackdrop(modifier: Modifier = Modifier) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            color = Color.White,
            strokeWidth = 3.dp,
            modifier = Modifier.size(36.dp),
        )
    }
}

/**
 * The two glass boxes in a music video's top-right corner: the quality box —
 * the web player's VideoQuality, which reads the rendition on screen and opens
 * the quality drawer — and the full-screen button beside it.
 */
@Composable
internal fun VideoCornerControls(
    fullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onOpenQuality: () -> Unit,
    modifier: Modifier = Modifier,
    /** Switches this video to audio mode; null where the picture is the whole point (full screen). */
    onAudioMode: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onAudioMode != null) VideoModeButton(audio = false, onClick = onAudioMode)
        VideoQualityBox(onClick = onOpenQuality)
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.38f))
                .clickable(onClick = onToggleFullscreen),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/**
 * The switch between a music video's picture and its audio mode, in the same
 * glass box as the corner buttons: a note on the picture (to audio mode), a
 * camera on the cover (back to the video).
 */
@Composable
internal fun VideoModeButton(audio: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(if (audio) Res.string.video_back_to_video else Res.string.video_audio_mode)
    Box(
        modifier = modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.38f))
            .clickable(onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (audio) Icons.Rounded.Videocam else Icons.Rounded.MusicNote,
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** What the quality box and drawer say is playing: the held height, else the one on screen. */
private fun MusicVideoQualityUi.selected(): Int? =
    if (held == null || held !in heights) activeHeight else held

/**
 * The playing video's quality: 360p, 480p, HD, FullHD, 2K, 4K — what is on
 * screen, which is not always what was picked (4K held, then a video shot in
 * 1080p). Nothing until the renditions are known and there is a choice to make.
 */
@Composable
private fun VideoQualityBox(onClick: () -> Unit) {
    val quality by PlayerPlatform.host.musicVideoQuality.collectAsStateWithLifecycle()
    val smoothSupported = PlayerPlatform.host.musicVideoSmooth60FpsSupported
    val smooth60 by PlayerPlatform.host.musicVideoSmooth60Fps.collectAsStateWithLifecycle()
    if (quality.heights.size < 2 && !smoothSupported) return
    val base = quality.selected()?.let(::videoQualityLabel) ?: "Auto"
    val label = if (smoothSupported && smooth60) "$base · 60" else base
    Box(
        modifier = Modifier
            .height(30.dp)
            .widthIn(min = 44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.38f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = label,
            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(220)) },
            label = "videoQualityLabel",
        ) { text ->
            Text(
                text = text,
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.4.sp,
                maxLines = 1,
            )
        }
    }
}

/**
 * The quality list, in the same drawer as the audio output: Auto, then every
 * height this video offers, the one playing marked. Picking one holds it from
 * now on — for the next video too, where that video has it.
 */
@Composable
internal fun VideoQualitySheet(hazeState: HazeState, onDismiss: () -> Unit) {
    val quality by PlayerPlatform.host.musicVideoQuality.collectAsStateWithLifecycle()
    val smoothSupported = PlayerPlatform.host.musicVideoSmooth60FpsSupported
    val smooth60 by PlayerPlatform.host.musicVideoSmooth60Fps.collectAsStateWithLifecycle()
    val dubbingSupported = PlayerPlatform.host.videoDubbingSupported
    val dubbingEnabled by PlayerPlatform.host.videoDubbingEnabled.collectAsStateWithLifecycle()
    val dubbingLang by PlayerPlatform.host.videoDubbingLanguage.collectAsStateWithLifecycle()
    val dubbingVoice by PlayerPlatform.host.videoDubbingVoice.collectAsStateWithLifecycle()
    val dubbingMode by PlayerPlatform.host.videoDubbingMode.collectAsStateWithLifecycle()
    val audioLang by PlayerPlatform.host.preferredAudioLanguage.collectAsStateWithLifecycle()
    val subtitleLang by PlayerPlatform.host.aiSubtitleLanguage.collectAsStateWithLifecycle()
    val selected = quality.selected()
    PlayerDrawer(
        hazeState = hazeState,
        title = stringResource(Res.string.video_quality),
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (smoothSupported) {
                Smooth60ToggleRow(
                    enabled = smooth60,
                    onToggle = { PlayerPlatform.host.setMusicVideoSmooth60Fps(!smooth60) },
                )
            }
            if (dubbingSupported) {
                VideoDubbingToggleRow(
                    title = stringResource(Res.string.video_dubbing_title),
                    enabled = dubbingEnabled,
                    onToggle = { PlayerPlatform.host.setVideoDubbingEnabled(!dubbingEnabled) },
                )
                if (dubbingEnabled) {
                    VideoLanguageChipRow(
                        label = stringResource(Res.string.video_dubbing_language),
                        selectedCode = dubbingLang,
                        codes = VIDEO_DUB_LANG_CODES,
                        onSelect = { code -> PlayerPlatform.host.setVideoDubbingLanguage(code) },
                    )
                    VideoLanguageChipRow(
                        label = stringResource(Res.string.video_dubbing_mode),
                        selectedCode = dubbingMode,
                        codes = listOf(
                            "youtube" to stringResource(Res.string.video_dubbing_mode_youtube),
                            "ai" to stringResource(Res.string.video_dubbing_mode_ai),
                        ),
                        onSelect = { mode -> PlayerPlatform.host.setVideoDubbingMode(mode) },
                    )
                    VideoLanguageChipRow(
                        label = stringResource(Res.string.video_dubbing_voice),
                        selectedCode = dubbingVoice,
                        codes = listOf(
                            "female" to stringResource(Res.string.video_dubbing_voice_female),
                            "male" to stringResource(Res.string.video_dubbing_voice_male),
                        ),
                        onSelect = { voice -> PlayerPlatform.host.setVideoDubbingVoice(voice) },
                    )
                }
            }
            VideoLanguageChipRow(
                label = stringResource(Res.string.video_audio_language),
                selectedCode = audioLang,
                onSelect = { code -> PlayerPlatform.host.setPreferredAudioLanguage(code) },
            )
            VideoLanguageChipRow(
                label = stringResource(Res.string.video_subtitle_language),
                selectedCode = subtitleLang,
                onSelect = { code ->
                    PlayerPlatform.host.setAiSubtitleLanguage(code)
                    onDismiss()
                },
            )
            QualityRow(
                name = stringResource(Res.string.video_quality_auto),
                detail = if (quality.held == null) selected?.let(::videoQualityLabel) else null,
                active = quality.held == null,
            ) {
                PlayerPlatform.host.setMusicVideoQuality(null)
                onDismiss()
            }
            quality.heights.forEach { height ->
                QualityRow(
                    name = videoQualityLabel(height),
                    detail = "${height}p",
                    active = quality.held != null && selected == height,
                ) {
                    PlayerPlatform.host.setMusicVideoQuality(height)
                    onDismiss()
                }
            }
        }
    }
}

private val VIDEO_LANG_CODES = listOf(
    "auto" to "Auto",
    "tr" to "TR",
    "en" to "EN",
    "de" to "DE",
    "es" to "ES",
    "fr" to "FR",
    "ru" to "RU",
    "ar" to "AR",
    "ja" to "JA",
    "ko" to "KO",
    "pt" to "PT",
)

private val VIDEO_DUB_LANG_CODES = listOf(
    "auto" to "Auto",
    "tr" to "TR",
    "en" to "EN",
    "ru" to "RU",
    "de" to "DE",
    "es" to "ES",
    "fr" to "FR",
    "it" to "IT",
    "pt" to "PT",
    "ar" to "AR",
    "ja" to "JA",
    "ko" to "KO",
    "zh" to "ZH",
    "uk" to "UK",
    "pl" to "PL",
    "nl" to "NL",
)

@Composable
private fun VideoLanguageChipRow(
    label: String,
    selectedCode: String,
    codes: List<Pair<String, String>> = VIDEO_LANG_CODES,
    onSelect: (String) -> Unit,
) {
    val haptics = rememberHaptics()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            codes.forEach { (code, shortLabel) ->
                val active = selectedCode.equals(code, ignoreCase = true)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (active) MaterialTheme.colorScheme.primary
                            else Color.White.copy(alpha = 0.12f),
                        )
                        .clickable {
                            haptics.play(Haptic.Tick)
                            onSelect(code)
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = shortLabel,
                        color = if (active) MaterialTheme.colorScheme.onPrimary else Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Quick live toggle row for Rust DSP multi-language video dubbing. */
@Composable
private fun VideoDubbingToggleRow(title: String, enabled: Boolean, onToggle: () -> Unit) {
    val haptics = rememberHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(
                if (enabled) Color(0xFF30D158).copy(alpha = 0.22f)
                else Color.White.copy(alpha = 0.05f),
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                haptics.play(Haptic.Select)
                onToggle()
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = if (enabled) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = Color.White.copy(alpha = if (enabled) 1f else 0.85f),
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(
                    if (enabled) Color(0xFF30D158) else Color.White.copy(alpha = 0.14f),
                )
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (enabled) "ON" else "OFF",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = Color.White.copy(alpha = if (enabled) 1f else 0.7f),
                maxLines = 1,
            )
        }
    }
}

/** Quick live toggle row for Rust ARM64 NEON + GLES 60 fps motion smoothing. */
@Composable
private fun Smooth60ToggleRow(enabled: Boolean, onToggle: () -> Unit) {
    val haptics = rememberHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(
                if (enabled) Color(0xFF0A84FF).copy(alpha = 0.22f)
                else Color.White.copy(alpha = 0.05f),
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                haptics.play(Haptic.Select)
                onToggle()
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "60 fps (Rust MEMC)",
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = if (enabled) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = Color.White.copy(alpha = if (enabled) 1f else 0.85f),
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(
                    if (enabled) Color(0xFF0A84FF) else Color.White.copy(alpha = 0.14f),
                )
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (enabled) "ON" else "OFF",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = Color.White.copy(alpha = if (enabled) 1f else 0.7f),
                maxLines = 1,
            )
        }
    }
}

/** One row of [VideoQualitySheet], drawn as the audio output drawer draws an output. */
@Composable
private fun QualityRow(name: String, detail: String?, active: Boolean, onSelect: () -> Unit) {
    val haptics = rememberHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(Color.White.copy(alpha = if (active) 0.10f else 0.05f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = !active,
            ) {
                haptics.play(Haptic.Select)
                onSelect()
            }
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = Color.White.copy(alpha = if (active) 1f else 0.85f),
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        if (detail != null) {
            Text(
                text = detail,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.55f),
                modifier = Modifier.padding(horizontal = 10.dp),
            )
        }
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            if (active) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}


/**
 * Cinema-style live subtitle overlay rendered directly over the playing video
 * frame (both portrait 16:9 card and fullscreen video). Synchronizes at 60 fps
 * with [rememberLyricClock] so subtitles update smoothly in real time.
 */
@Composable
internal fun VideoSubtitleOverlay(
    trackKey: Any,
    lyrics: List<LyricLine>,
    playhead: LyricPlayhead,
    isPlaying: Boolean,
    fullscreen: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val isSynced = remember(lyrics) { lyrics.any { it.timeMs > 0L || (it.sungUntilMs ?: 0L) > 0L } }
    if (!isSynced) return

    val clock = rememberLyricClock(
        trackKey = trackKey,
        playhead = playhead,
        isPlaying = isPlaying,
        active = true,
    )

    val activeText by remember(lyrics) {
        derivedStateOf {
            val now = clock.longValue
            val idx = lyrics.indexOfLast { it.timeMs <= now }
            if (idx < 0) return@derivedStateOf ""
            val line = lyrics[idx]
            val nextStart = lyrics.getOrNull(idx + 1)?.timeMs
            val maxEnd = line.sungUntilMs
                ?.takeIf { it > line.timeMs }
                ?.let { it + 600L }
                ?: nextStart
                ?: (line.timeMs + 6000L)
            if (now <= maxEnd) line.text.trim() else ""
        }
    }

    AnimatedContent(
        targetState = activeText,
        transitionSpec = { fadeIn(tween(140)) togetherWith fadeOut(tween(140)) },
        modifier = modifier,
        label = "videoSubtitleOverlay",
    ) { text ->
        if (text.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(
                        horizontal = if (fullscreen) 14.dp else 10.dp,
                        vertical = if (fullscreen) 6.dp else 4.dp,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = text,
                    color = Color.White,
                    fontSize = if (fullscreen) 17.sp else 12.sp,
                    lineHeight = if (fullscreen) 22.sp else 16.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

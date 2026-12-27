package com.serdarkavri.upchord.playback.smart

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.serdarkavri.upchord.data.TrackLog
import com.serdarkavri.upchord.data.lyrics.LyricLine
import com.serdarkavri.upchord.data.lyrics.LyricsTranslation
import com.serdarkavri.upchord.data.lyrics.YouTubeCaptions
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.playback.audio.AudioEnhancerProcessor
import com.serdarkavri.upchord.playback.audio.RustDsp
import com.serdarkavri.upchord.ui.player.MusicVideoEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Multi-language live video dubbing engine backed by Android's built-in
 * multilingual [TextToSpeech] synthesizer and UpChord's native Rust DSP
 * (`libupchord_dsp.so` WSOLA time-stretch + real-time Float32 ducking mixer).
 *
 * Works for any target language (TR, EN, RU, DE, FR, ES, AR, JA, KO, etc.)
 * with zero extra APK size.
 */
object VideoDubbingEngine {

    private const val TAG = "Dubbing"
    private const val POLL_MS = 80L
    private const val PREFETCH_AHEAD_LINES = 2
    private const val MAX_SYNTH_TIMEOUT_MS = 6_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ttsMutex = Mutex()
    private val utteranceCounter = AtomicInteger(1)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentVideoId: String? = null

    @Volatile
    private var sourceLyrics: List<LyricLine> = emptyList()

    @Volatile
    private var dubbedLyrics: List<LyricLine> = emptyList()

    @Volatile
    private var preparedLang: String = ""

    private var tts: TextToSpeech? = null
    private var ttsReady: CompletableDeferred<Boolean>? = null
    private var activeLocaleTag: String = ""
    private var loopJob: Job? = null
    private var prepareJob: Job? = null
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val synthCache = ConcurrentHashMap<Int, FloatArray>()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        scope.launch {
            AppSettings.videoDubbingEnabled.collect { enabled ->
                if (enabled) {
                    startForCurrentTrack()
                } else {
                    stopPlayback()
                }
            }
        }
        scope.launch {
            AppSettings.videoDubbingLanguage.collect {
                if (AppSettings.videoDubbingEnabled.value) {
                    startForCurrentTrack(forceRebuild = true)
                }
            }
        }
    }

    /** Called by [MainViewModel] whenever the active track or its lyrics/captions change. */
    fun onTrackLyricsUpdated(context: Context, videoId: String, lines: List<LyricLine>?) {
        if (appContext == null) init(context)
        val switchedTrack = currentVideoId != videoId
        if (switchedTrack) {
            currentVideoId = videoId
            sourceLyrics = lines.orEmpty()
            dubbedLyrics = emptyList()
            preparedLang = ""
            synthCache.clear()
            AudioEnhancerProcessor.clearDubMixer()
            TrackLog.d(TAG, "dub: track changed (lines=${sourceLyrics.size})", about = videoId)
        } else if (!lines.isNullOrEmpty()) {
            sourceLyrics = lines
        }

        if (AppSettings.videoDubbingEnabled.value) {
            startForCurrentTrack(forceRebuild = switchedTrack || dubbedLyrics.isEmpty())
        }
    }

    /** Called when playback stops or switches away from a video. */
    fun onTrackCleared() {
        currentVideoId = null
        sourceLyrics = emptyList()
        dubbedLyrics = emptyList()
        preparedLang = ""
        synthCache.clear()
        stopPlayback()
    }

    private fun stopPlayback() {
        prepareJob?.cancel()
        prepareJob = null
        loopJob?.cancel()
        loopJob = null
        AudioEnhancerProcessor.clearDubMixer()
    }

    private fun startForCurrentTrack(forceRebuild: Boolean = false) {
        val ctx = appContext ?: return
        val videoId = currentVideoId ?: return
        if (!AppSettings.videoDubbingEnabled.value || !RustDsp.available) return

        val targetLang = resolveTargetLanguage(AppSettings.videoDubbingLanguage.value)
        if (!forceRebuild && preparedLang == targetLang && dubbedLyrics.isNotEmpty() && loopJob?.isActive == true) {
            return
        }

        stopPlayback()
        synthCache.clear()
        preparedLang = targetLang

        prepareJob = scope.launch {
            TrackLog.d(TAG, "dub: preparing live dubbing (lang=$targetLang)", about = videoId)
            val lines = resolveDubLines(videoId, targetLang)
            if (lines.isNullOrEmpty()) {
                TrackLog.w(TAG, "dub: no timed captions/lyrics available to dub", about = videoId)
                return@launch
            }
            if (currentVideoId != videoId || !AppSettings.videoDubbingEnabled.value) return@launch

            val ttsOk = ensureTts(ctx, targetLang)
            if (!ttsOk) {
                TrackLog.w(TAG, "dub: TextToSpeech unavailable for lang=$targetLang", about = videoId)
                return@launch
            }

            dubbedLyrics = lines
            TrackLog.d(TAG, "dub: ready (${lines.size} lines, lang=$targetLang)", about = videoId)
            launchDubbingLoop(ctx, videoId, lines, targetLang)
        }
    }

    private suspend fun resolveDubLines(videoId: String, targetLang: String): List<LyricLine>? {
        // 1. Fast path: YouTube captions directly in the requested dubbing language
        val ytDirect = runCatching {
            YouTubeCaptions.fetch(videoId, targetLang)
        }.getOrNull()
        if (!ytDirect.isNullOrEmpty()) return ytDirect

        // 2. Fallback: translate already-loaded lyrics/Whisper lines into targetLang
        val base = sourceLyrics.takeIf { it.isNotEmpty() } ?: return null
        val translated = when (val res = LyricsTranslation.translate(videoId, base, targetLang)) {
            is LyricsTranslation.Result.Translated -> res.lines
            is LyricsTranslation.Result.SameLanguage -> base
            LyricsTranslation.Result.Unavailable -> base
        }
        return translated.takeIf { it.any { line -> line.timeMs > 0L || (line.sungUntilMs ?: 0L) > 0L } }
    }

    private fun launchDubbingLoop(
        context: Context,
        videoId: String,
        lines: List<LyricLine>,
        targetLang: String,
    ) {
        loopJob?.cancel()
        loopJob = scope.launch {
            var lastTriggeredIdx = -1
            var lastPosMs = -1L

            while (isActive && AppSettings.videoDubbingEnabled.value && currentVideoId == videoId) {
                val isPlaying = MusicVideoEngine.playing.value
                val posMs = MusicVideoEngine.lastKnownPositionMs

                if (!isPlaying) {
                    AudioEnhancerProcessor.clearDubMixer()
                    delay(150L)
                    continue
                }

                // Detect manual seek (backward or large forward jump)
                if (lastPosMs >= 0L && kotlin.math.abs(posMs - lastPosMs) > 2_000L) {
                    AudioEnhancerProcessor.clearDubMixer()
                    lastTriggeredIdx = -1
                }
                lastPosMs = posMs

                // Find active line at current playhead (with 180 ms lookahead for crisp lip-sync)
                val idx = lines.indexOfLast { it.timeMs <= posMs + 180L }
                if (idx >= 0 && idx != lastTriggeredIdx) {
                    val line = lines[idx]
                    val nextStart = lines.getOrNull(idx + 1)?.timeMs
                    val windowEnd = line.sungUntilMs?.takeIf { it > line.timeMs }
                        ?: nextStart
                        ?: (line.timeMs + 5_000L)

                    // Only trigger if we're still near the beginning of the line (not mid-way after seek)
                    if (posMs <= windowEnd - 200L) {
                        val maxDurMs = (windowEnd - posMs.coerceAtLeast(line.timeMs))
                            .coerceIn(700L, 12_000L)
                            .toInt()
                        val clip = synthCache.remove(idx)
                            ?: synthesizeAndPrepare(context, line.text, maxDurMs, targetLang)
                        if (clip != null && clip.isNotEmpty() && MusicVideoEngine.playing.value) {
                            AudioEnhancerProcessor.pushDubClip(clip)
                        }
                    }
                    lastTriggeredIdx = idx

                    // Pre-synthesize the next 1..2 lines ahead of time so they fire with 0 ms latency
                    for (ahead in 1..PREFETCH_AHEAD_LINES) {
                        val nextIdx = idx + ahead
                        if (nextIdx >= lines.size || synthCache.containsKey(nextIdx)) continue
                        val nextLine = lines[nextIdx]
                        val afterNext = lines.getOrNull(nextIdx + 1)?.timeMs
                        val nextEnd = nextLine.sungUntilMs?.takeIf { it > nextLine.timeMs }
                            ?: afterNext
                            ?: (nextLine.timeMs + 5_000L)
                        val durMs = (nextEnd - nextLine.timeMs).coerceIn(700L, 12_000L).toInt()
                        synthesizeAndPrepare(context, nextLine.text, durMs, targetLang)?.let { prepared ->
                            synthCache[nextIdx] = prepared
                        }
                    }

                    // Keep cache compact
                    if (synthCache.size > 6) {
                        synthCache.keys.filter { it < idx }.forEach { synthCache.remove(it) }
                    }
                } else if (idx < 0 && lines.isNotEmpty() && !synthCache.containsKey(0)) {
                    // Before the very first subtitle line: pre-synthesize line #0 immediately
                    val first = lines[0]
                    val firstEnd = first.sungUntilMs?.takeIf { it > first.timeMs }
                        ?: lines.getOrNull(1)?.timeMs
                        ?: (first.timeMs + 5_000L)
                    val durMs = (firstEnd - first.timeMs).coerceIn(700L, 12_000L).toInt()
                    synthesizeAndPrepare(context, first.text, durMs, targetLang)?.let { prepared ->
                        synthCache[0] = prepared
                    }
                }

                delay(POLL_MS)
            }
        }
    }

    private suspend fun ensureTts(context: Context, langCode: String): Boolean = ttsMutex.withLock {
        if (tts == null) {
            val ready = CompletableDeferred<Boolean>()
            ttsReady = ready
            withContext(Dispatchers.Main) {
                tts = TextToSpeech(context.applicationContext) { status ->
                    ready.complete(status == TextToSpeech.SUCCESS)
                }.apply {
                    setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) {
                            utteranceId?.let { pendingUtterances.remove(it)?.complete(true) }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            utteranceId?.let { pendingUtterances.remove(it)?.complete(false) }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            utteranceId?.let { pendingUtterances.remove(it)?.complete(false) }
                        }
                    })
                }
            }
            val ok = withTimeoutOrNull(5_000L) { ready.await() } == true
            if (!ok) return@withLock false
        } else {
            val ok = withTimeoutOrNull(5_000L) { ttsReady?.await() } == true
            if (!ok) return@withLock false
        }

        val engine = tts ?: return@withLock false
        if (activeLocaleTag != langCode) {
            val locale = Locale.forLanguageTag(langCode)
            val res = engine.setLanguage(locale)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                TrackLog.w(TAG, "dub: TTS voice missing/unsupported for $langCode (code=$res)", about = currentVideoId)
                // Still allow fallback voice if device can synthesize, or report cleanly
                if (res == TextToSpeech.LANG_NOT_SUPPORTED) return@withLock false
            }
            engine.setSpeechRate(1.04f)
            engine.setPitch(1.0f)
            activeLocaleTag = langCode
        }
        true
    }

    private suspend fun synthesizeAndPrepare(
        context: Context,
        rawText: String,
        maxDurationMs: Int,
        langCode: String,
    ): FloatArray? {
        val text = rawText.replace(Regex("""\[[^\]]*]"""), "").trim()
        if (text.isEmpty()) return null
        val outSampleRate = AudioEnhancerProcessor.activeSampleRate.takeIf { it >= 8_000 } ?: 48_000

        val wavFile = File(context.cacheDir, "dub_tts").apply { mkdirs() }
            .let { File(it, "utt_${utteranceCounter.getAndIncrement()}.wav") }
        val utteranceId = wavFile.nameWithoutExtension
        val done = CompletableDeferred<Boolean>()
        pendingUtterances[utteranceId] = done

        val queued = ttsMutex.withLock {
            val engine = tts ?: return@withLock false
            val params = Bundle()
            engine.synthesizeToFile(text, params, wavFile, utteranceId) == TextToSpeech.SUCCESS
        }
        if (!queued) {
            pendingUtterances.remove(utteranceId)
            wavFile.delete()
            return null
        }

        val ok = withTimeoutOrNull(MAX_SYNTH_TIMEOUT_MS) { done.await() } == true
        pendingUtterances.remove(utteranceId)
        if (!ok || !wavFile.isFile) {
            wavFile.delete()
            return null
        }

        val decoded = runCatching { decodeWavMonoFloat(wavFile) }.getOrNull()
        wavFile.delete()
        if (decoded == null || decoded.first.isEmpty()) return null

        val (monoPcm, wavRate) = decoded
        return RustDsp.prepareDubClip(
            pcmIn = monoPcm,
            inRate = wavRate,
            outRate = outSampleRate,
            maxDurationMs = maxDurationMs,
        )
    }

    /** Parses standard 16-bit PCM RIFF/WAVE produced by Android [TextToSpeech.synthesizeToFile]. */
    private fun decodeWavMonoFloat(file: File): Pair<FloatArray, Int>? {
        val bytes = file.readBytes()
        if (bytes.size < 44) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) {
            return null
        }
        var offset = 12
        var channels = 1
        var sampleRate = 22_050
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(offset + 4)
            val bodyStart = offset + 8
            if (chunkSize < 0 || bodyStart + chunkSize > bytes.size) break
            when (id) {
                "fmt " -> if (chunkSize >= 16) {
                    channels = bb.getShort(bodyStart + 2).toInt().coerceAtLeast(1)
                    sampleRate = bb.getInt(bodyStart + 4).coerceAtLeast(8_000)
                    bitsPerSample = bb.getShort(bodyStart + 14).toInt()
                }
                "data" -> {
                    dataOffset = bodyStart
                    dataSize = chunkSize
                    break
                }
            }
            offset = bodyStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize <= 0 || bitsPerSample != 16) return null
        val totalSamples = dataSize / 2
        val frames = totalSamples / channels
        if (frames <= 0) return null

        val out = FloatArray(frames)
        var pos = dataOffset
        val inv = 1f / 32768f
        if (channels == 1) {
            for (i in 0 until frames) {
                out[i] = bb.getShort(pos).toFloat() * inv
                pos += 2
            }
        } else {
            val invCh = inv / channels.toFloat()
            for (i in 0 until frames) {
                var sum = 0
                for (c in 0 until channels) {
                    sum += bb.getShort(pos).toInt()
                    pos += 2
                }
                out[i] = sum.toFloat() * invCh
            }
        }
        return out to sampleRate
    }

    private fun resolveTargetLanguage(setting: String): String {
        val clean = setting.trim().lowercase(Locale.ROOT)
        if (clean.isNotBlank() && clean != "auto") return clean
        return Locale.getDefault().language.lowercase(Locale.ROOT).ifBlank { "en" }
    }
}

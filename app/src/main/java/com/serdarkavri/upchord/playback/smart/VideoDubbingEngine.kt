package com.serdarkavri.upchord.playback.smart

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.serdarkavri.upchord.data.TrackLog
import com.serdarkavri.upchord.data.lyrics.LyricLine
import com.serdarkavri.upchord.data.lyrics.LyricsTranslation
import com.serdarkavri.upchord.data.lyrics.YouTubeCaptions
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.playback.AudioCache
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
 * Multi-language live video dubbing engine combining:
 * 1. Subtitle sentence coalescing (merges choppy 2–3 word YouTube cues into
 *    fluid sentences for natural intonation and diction),
 * 2. Hybrid Neural Female/Male TTS ([EdgeNeuralTts] 24 kHz studio neural voices
 *    with automatic offline fallback to Android's highest-quality [Voice]),
 * 3. Native Rust DSP (`libupchord_dsp.so`: gentle pitch-preserving WSOLA,
 *    studio broadcast voice EQ, and real-time Float32 stereo ducking mixer).
 */
object VideoDubbingEngine {

    private const val TAG = "Dubbing"
    private const val POLL_MS = 60L
    private const val PREFETCH_AHEAD_LINES = 3
    private const val SENTENCE_BREATH_MS = 350L
    private const val MAX_SYNTH_TIMEOUT_MS = 6_000L
    private const val MERGE_MAX_GAP_MS = 650L
    private const val MERGE_MAX_DURATION_MS = 9_000L
    private const val MERGE_MAX_CHARS = 190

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
    private var preparedKey: String = ""

    private var tts: TextToSpeech? = null
    private var ttsReady: CompletableDeferred<Boolean>? = null
    private var activeVoiceKey: String = ""
    private var loopJob: Job? = null
    private var prepareJob: Job? = null
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val synthCache = ConcurrentHashMap<Int, FloatArray>()
    private val prefetchJobs = ConcurrentHashMap<Int, Job>()

    @Volatile
    private var loggedEngineForTrack: String = ""

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        scope.launch {
            AppSettings.videoDubbingEnabled.collect { enabled ->
                if (enabled) {
                    EdgeNeuralTts.resetBackoff()
                    startForCurrentTrack()
                } else {
                    stopPlayback()
                }
            }
        }
        scope.launch {
            AppSettings.videoDubbingLanguage.collect {
                if (AppSettings.videoDubbingEnabled.value) {
                    EdgeNeuralTts.resetBackoff()
                    startForCurrentTrack(forceRebuild = true)
                }
            }
        }
        scope.launch {
            AppSettings.videoDubbingVoice.collect {
                if (AppSettings.videoDubbingEnabled.value) {
                    EdgeNeuralTts.resetBackoff()
                    startForCurrentTrack(forceRebuild = true)
                }
            }
        }
        scope.launch {
            AppSettings.videoDubbingMode.collect {
                if (AppSettings.videoDubbingEnabled.value) {
                    EdgeNeuralTts.resetBackoff()
                    startForCurrentTrack(forceRebuild = true)
                }
            }
        }
        scope.launch {
            MusicVideoEngine.shownVideoId.collect { shownId ->
                if (shownId == null) {
                    // Normal music song or audio-only mode: immediately stop dubbing.
                    stopPlayback()
                    synthCache.clear()
                } else if (AppSettings.videoDubbingEnabled.value) {
                    if (currentVideoId == null) currentVideoId = shownId
                    if (currentVideoId == shownId) {
                        startForCurrentTrack()
                    }
                }
            }
        }
    }

    /** Dubbing is strictly for active videos — never for regular audio songs. */
    private fun isActiveVideo(videoId: String?): Boolean =
        !videoId.isNullOrBlank() && MusicVideoEngine.shownVideoId.value == videoId

    /** Called by [MainViewModel] whenever the active track or its lyrics/captions change. */
    fun onTrackLyricsUpdated(context: Context, videoId: String, lines: List<LyricLine>?) {
        if (appContext == null) init(context)
        val switchedTrack = currentVideoId != videoId
        if (switchedTrack) {
            currentVideoId = videoId
            sourceLyrics = lines.orEmpty()
            dubbedLyrics = emptyList()
            preparedKey = ""
            loggedEngineForTrack = ""
            synthCache.clear()
            AudioEnhancerProcessor.clearDubMixer()
            TrackLog.d(TAG, "dub: track changed (lines=${sourceLyrics.size})", about = videoId)
        } else if (!lines.isNullOrEmpty()) {
            sourceLyrics = lines
        }

        if (!isActiveVideo(videoId)) {
            stopPlayback()
            return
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
        preparedKey = ""
        loggedEngineForTrack = ""
        synthCache.clear()
        stopPlayback()
    }

    private fun cancelPrefetchJobs() {
        prefetchJobs.values.forEach { it.cancel() }
        prefetchJobs.clear()
    }

    private fun stopPlayback() {
        prepareJob?.cancel()
        prepareJob = null
        loopJob?.cancel()
        loopJob = null
        cancelPrefetchJobs()
        AudioEnhancerProcessor.clearDubMixer()
    }

    private fun startForCurrentTrack(forceRebuild: Boolean = false) {
        val ctx = appContext ?: return
        val videoId = currentVideoId ?: return
        if (!AppSettings.videoDubbingEnabled.value || !RustDsp.available) return
        if (!isActiveVideo(videoId)) {
            stopPlayback()
            return
        }

        val targetLang = resolveTargetLanguage(AppSettings.videoDubbingLanguage.value)
        val voiceGender = resolveVoiceGender(AppSettings.videoDubbingVoice.value)
        val dubMode = resolveDubMode(AppSettings.videoDubbingMode.value)
        val configKey = "$targetLang:$voiceGender:$dubMode"
        if (!forceRebuild && preparedKey == configKey && dubbedLyrics.isNotEmpty() && loopJob?.isActive == true) {
            return
        }

        // In YouTube mode, align preferred audio track language so YouTube's
        // native multi-audio dub track is requested whenever available.
        if (dubMode == "youtube" && AppSettings.preferredAudioLanguage.value != targetLang) {
            AppSettings.setPreferredAudioLanguage(targetLang)
        }

        stopPlayback()
        synthCache.clear()
        preparedKey = configKey
        loggedEngineForTrack = ""

        prepareJob = scope.launch {
            TrackLog.d(TAG, "dub: preparing live dubbing (lang=$targetLang, voice=$voiceGender, mode=$dubMode)", about = videoId)
            val rawLines = resolveDubLines(videoId, targetLang)
            if (rawLines.isNullOrEmpty()) {
                TrackLog.w(TAG, "dub: no timed captions/lyrics available to dub", about = videoId)
                return@launch
            }
            if (currentVideoId != videoId || !AppSettings.videoDubbingEnabled.value) return@launch

            val lines = mergeFragmentedLines(rawLines)
            if (lines.isEmpty()) return@launch

            dubbedLyrics = lines
            TrackLog.d(
                TAG,
                "dub: ready (${rawLines.size} cues -> ${lines.size} fluid sentences, lang=$targetLang, voice=$voiceGender, mode=$dubMode)",
                about = videoId,
            )
            launchDubbingLoop(ctx, videoId, lines, targetLang, voiceGender, dubMode)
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

    /**
     * Merges choppy 2–3 word YouTube caption cues into natural full sentences
     * so TTS speaks with fluid prosody, breath, and diction instead of robotic bursts.
     */
    internal fun mergeFragmentedLines(lines: List<LyricLine>): List<LyricLine> {
        val timed = lines
            .mapNotNull { line ->
                val clean = line.text.replace(Regex("""\[[^\]]*]"""), "").replace(Regex("""\s+"""), " ").trim()
                if (clean.isEmpty()) null else line.copy(text = clean)
            }
            .sortedBy { it.timeMs }
        if (timed.size <= 1) return timed

        val merged = ArrayList<LyricLine>(timed.size)
        var accStart = timed[0].timeMs
        var accEnd = timed[0].sungUntilMs?.takeIf { it > accStart }
            ?: timed.getOrNull(1)?.timeMs?.coerceAtMost(accStart + 4_500L)
            ?: (accStart + 3_500L)
        val accText = StringBuilder(timed[0].text)

        fun flush() {
            val text = accText.toString().trim()
            if (text.isNotEmpty()) {
                merged.add(LyricLine(timeMs = accStart, text = text, sungUntilMs = accEnd))
            }
        }

        for (i in 1 until timed.size) {
            val cur = timed[i]
            val curEnd = cur.sungUntilMs?.takeIf { it > cur.timeMs }
                ?: timed.getOrNull(i + 1)?.timeMs?.coerceAtMost(cur.timeMs + 4_500L)
                ?: (cur.timeMs + 3_500L)

            val prevText = accText.toString().trimEnd()
            val prevEndsSentence = prevText.isNotEmpty() && prevText.last() in SENTENCE_END_CHARS
            val gapMs = cur.timeMs - accEnd
            val combinedDuration = curEnd - accStart
            val combinedLen = accText.length + 1 + cur.text.length

            if (!prevEndsSentence &&
                gapMs <= MERGE_MAX_GAP_MS &&
                combinedDuration <= MERGE_MAX_DURATION_MS &&
                combinedLen <= MERGE_MAX_CHARS
            ) {
                if (accText.isNotEmpty() && !accText.endsWith(' ')) accText.append(' ')
                accText.append(cur.text)
                accEnd = maxOf(accEnd, curEnd)
            } else {
                flush()
                accStart = cur.timeMs
                accEnd = curEnd
                accText.clear()
                accText.append(cur.text)
            }
        }
        flush()
        return merged
    }

    private fun sentenceWindowEnd(lines: List<LyricLine>, idx: Int): Long {
        val line = lines[idx]
        val nextStart = lines.getOrNull(idx + 1)?.timeMs
        val rawEnd = line.sungUntilMs?.takeIf { it > line.timeMs }
            ?: nextStart
            ?: (line.timeMs + 5_000L)
        return if (nextStart != null && nextStart > rawEnd) {
            (rawEnd + SENTENCE_BREATH_MS).coerceAtMost(nextStart)
        } else {
            rawEnd
        }
    }

    private fun schedulePrefetch(
        context: Context,
        videoId: String,
        lines: List<LyricLine>,
        fromIdx: Int,
        targetLang: String,
        voiceGender: String,
        dubMode: String,
    ) {
        for (ahead in 0 until PREFETCH_AHEAD_LINES) {
            val nextIdx = fromIdx + ahead
            if (nextIdx !in lines.indices) break
            if (synthCache.containsKey(nextIdx) || prefetchJobs.containsKey(nextIdx)) continue
            val nextLine = lines[nextIdx]
            val nextEnd = sentenceWindowEnd(lines, nextIdx)
            val durMs = (nextEnd - nextLine.timeMs).coerceIn(1_200L, 14_000L).toInt()
            val job = scope.launch {
                try {
                    val prepared = synthesizeAndPrepare(
                        context = context,
                        rawText = nextLine.text,
                        maxDurationMs = durMs,
                        langCode = targetLang,
                        voiceGender = voiceGender,
                        dubMode = dubMode,
                    )
                    if (prepared != null && prepared.isNotEmpty() && currentVideoId == videoId) {
                        synthCache[nextIdx] = prepared
                    }
                } finally {
                    prefetchJobs.remove(nextIdx)
                }
            }
            prefetchJobs[nextIdx] = job
        }
        if (synthCache.size > 8) {
            synthCache.keys.filter { it < fromIdx - 1 }.forEach { synthCache.remove(it) }
        }
    }

    private fun launchDubbingLoop(
        context: Context,
        videoId: String,
        lines: List<LyricLine>,
        targetLang: String,
        voiceGender: String,
        dubMode: String,
    ) {
        loopJob?.cancel()
        cancelPrefetchJobs()
        loopJob = scope.launch {
            var lastTriggeredIdx = -1
            var lastPosMs = -1L
            var lastWallMs = -1L

            while (isActive && AppSettings.videoDubbingEnabled.value && currentVideoId == videoId && isActiveVideo(videoId)) {
                val isPlaying = MusicVideoEngine.playing.value
                val posMs = MusicVideoEngine.lastKnownPositionMs

                if (!isPlaying) {
                    AudioEnhancerProcessor.clearDubMixer()
                    lastWallMs = -1L
                    delay(120L)
                    continue
                }

                // Detect real user seeks using wall-clock drift so normal playback or cold synthesis
                // never falsely clears the dub mixer mid-sentence.
                val nowWallMs = SystemClock.elapsedRealtime()
                if (lastPosMs >= 0L && lastWallMs >= 0L) {
                    val posDelta = posMs - lastPosMs
                    val wallDelta = (nowWallMs - lastWallMs).coerceAtLeast(0L)
                    val jumpedBackward = posDelta < -450L
                    val jumpedForward = posDelta - wallDelta > 1_800L
                    if (jumpedBackward || jumpedForward) {
                        AudioEnhancerProcessor.clearDubMixer()
                        cancelPrefetchJobs()
                        lastTriggeredIdx = -1
                    }
                }
                lastPosMs = posMs
                lastWallMs = nowWallMs

                // Find active sentence at current playhead (180 ms lookahead for crisp lip-sync)
                val idx = lines.indexOfLast { it.timeMs <= posMs + 180L }
                if (idx >= 0 && idx != lastTriggeredIdx) {
                    val line = lines[idx]
                    val windowEnd = sentenceWindowEnd(lines, idx)
                    val fullDurMs = (windowEnd - line.timeMs).coerceAtLeast(1_200L)
                    val remainingMs = windowEnd - posMs.coerceAtLeast(line.timeMs)

                    // Skip late mid-sentence entries (initial start or seek landing near the end of a cue)
                    // instead of cramming a full sentence into a tiny sliver at accelerated speed.
                    val lateEntry = posMs > line.timeMs + 350L &&
                        (remainingMs < 1_200L || remainingMs < (fullDurMs * 0.55).toLong())

                    if (!lateEntry && posMs <= windowEnd - 300L) {
                        val targetDurMs = fullDurMs.coerceIn(1_200L, 14_000L).toInt()
                        val cached = synthCache.remove(idx)
                        if (cached != null && cached.isNotEmpty()) {
                            AudioEnhancerProcessor.pushDubClip(cached)
                        } else {
                            val inflight = prefetchJobs[idx]
                            if (inflight != null) {
                                withTimeoutOrNull(1_200L) { inflight.join() }
                            }
                            val clip = synthCache.remove(idx)
                                ?: synthesizeAndPrepare(context, line.text, targetDurMs, targetLang, voiceGender, dubMode)
                            val livePosMs = MusicVideoEngine.lastKnownPositionMs
                            if (clip != null && clip.isNotEmpty() &&
                                MusicVideoEngine.playing.value &&
                                livePosMs <= windowEnd - 250L
                            ) {
                                AudioEnhancerProcessor.pushDubClip(clip)
                            }
                        }
                    }
                    lastTriggeredIdx = idx

                    // Non-blocking background prefetch of upcoming sentences for 0 ms trigger latency
                    schedulePrefetch(context, videoId, lines, idx + 1, targetLang, voiceGender, dubMode)
                } else if (idx < 0 && lines.isNotEmpty()) {
                    schedulePrefetch(context, videoId, lines, 0, targetLang, voiceGender, dubMode)
                }

                delay(POLL_MS)
            }
        }
    }

    private suspend fun synthesizeAndPrepare(
        context: Context,
        rawText: String,
        maxDurationMs: Int,
        langCode: String,
        voiceGender: String,
        dubMode: String,
    ): FloatArray? {
        val text = rawText.replace(Regex("""\[[^\]]*]"""), "").trim()
        if (text.isEmpty()) return null
        val outSampleRate = AudioEnhancerProcessor.activeSampleRate.takeIf { it >= 8_000 } ?: 48_000

        // Keep speech pace calm and natural so TTS + Rust WSOLA never double-accelerate
        val estNaturalMs = ((text.length / 13.5) * 1000.0).toInt().coerceAtLeast(700)
        val neededRatio = estNaturalMs.toFloat() / maxDurationMs.coerceAtLeast(1_000).toFloat()
        val neuralRatePct = when {
            neededRatio > 1.35f -> 6
            neededRatio > 1.18f -> 3
            else -> 0
        }

        // 1) AI mode online primary: free studio-grade Edge Neural Voice (24 kHz, Sec-MS-GEC v2, cached)
        val neural = if (dubMode == "ai" && !AudioCache.isOffline() && EdgeNeuralTts.isAvailable()) {
            EdgeNeuralTts.synthesize(
                context = context,
                text = text,
                langCode = langCode,
                gender = voiceGender,
                ratePercent = neuralRatePct,
                videoIdForLog = currentVideoId,
            )
        } else {
            null
        }

        // 2) AI mode offline / instant fallback: 100% on-device Piper VITS ONNX voice pack
        val piper = if (neural == null && dubMode == "ai") {
            PiperOnnxTts.synthesize(
                context = context,
                text = text,
                langCode = langCode,
                gender = voiceGender,
                ratePercent = neuralRatePct,
            )
        } else {
            null
        }

        val decoded = when {
            neural != null && neural.first.isNotEmpty() -> {
                val engineTag = "neural:${EdgeNeuralTts.voiceFor(langCode, voiceGender)}"
                if (loggedEngineForTrack != engineTag) {
                    loggedEngineForTrack = engineTag
                    TrackLog.d(TAG, "dub: active voice=$engineTag", about = currentVideoId)
                }
                neural
            }
            piper != null && piper.first.isNotEmpty() -> {
                val packId = PiperVoiceModels.bestInstalledFor(context, langCode, voiceGender)?.id ?: langCode
                val engineTag = "piper-onnx:$packId"
                if (loggedEngineForTrack != engineTag) {
                    loggedEngineForTrack = engineTag
                    TrackLog.d(TAG, "dub: active voice=$engineTag", about = currentVideoId)
                }
                piper
            }
            else -> {
                // 3) Fallback: Android HD / local TTS with gender selection
                synthesizeAndroidFallback(context, text, langCode, voiceGender, neuralRatePct)
            }
        }

        if (decoded == null || decoded.first.isEmpty()) return null
        val (monoPcm, wavRate) = decoded
        return RustDsp.prepareDubClip(
            pcmIn = monoPcm,
            inRate = wavRate,
            outRate = outSampleRate,
            maxDurationMs = maxDurationMs,
        )
    }

    private suspend fun synthesizeAndroidFallback(
        context: Context,
        text: String,
        langCode: String,
        voiceGender: String,
        ratePercent: Int,
    ): Pair<FloatArray, Int>? {
        if (!ensureAndroidTts(context, langCode, voiceGender)) return null

        val wavFile = File(context.cacheDir, "dub_tts").apply { mkdirs() }
            .let { File(it, "utt_${utteranceCounter.getAndIncrement()}.wav") }
        val utteranceId = wavFile.nameWithoutExtension
        val done = CompletableDeferred<Boolean>()
        pendingUtterances[utteranceId] = done

        val queued = ttsMutex.withLock {
            val engine = tts ?: return@withLock false
            engine.setSpeechRate((0.98f + ratePercent / 100f).coerceIn(0.96f, 1.08f))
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
        return decoded
    }

    private suspend fun ensureAndroidTts(
        context: Context,
        langCode: String,
        voiceGender: String,
    ): Boolean = ttsMutex.withLock {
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
        val voiceKey = "$langCode:$voiceGender"
        if (activeVoiceKey != voiceKey) {
            val locale = Locale.forLanguageTag(langCode)
            val res = engine.setLanguage(locale)
            if (res == TextToSpeech.LANG_NOT_SUPPORTED) {
                TrackLog.w(TAG, "dub: Android TTS unsupported for $langCode", about = currentVideoId)
                return@withLock false
            }

            val picked = selectBestAndroidVoice(engine, langCode, voiceGender)
            if (picked != null) {
                runCatching { engine.voice = picked }
                engine.setPitch(1.0f)
                val tag = "android-hd:${picked.name}"
                if (loggedEngineForTrack != tag) {
                    loggedEngineForTrack = tag
                    TrackLog.d(TAG, "dub: active voice=$tag (quality=${picked.quality})", about = currentVideoId)
                }
            } else {
                // Single generic voice on device: subtle pitch nudge for male/female distinction
                engine.setPitch(if (voiceGender == "male") 0.92f else 1.04f)
            }
            engine.setSpeechRate(1.04f)
            activeVoiceKey = voiceKey
        }
        true
    }

    /**
     * Picks the highest-quality Android [Voice] matching [langCode] and [voiceGender]
     * (`female` / `male`), preferring Google's neural/network HD voices over robotic offline voices.
     */
    private fun selectBestAndroidVoice(
        engine: TextToSpeech,
        langCode: String,
        voiceGender: String,
    ): Voice? {
        val voices = runCatching { engine.voices }.getOrNull().orEmpty()
        if (voices.isEmpty()) return null
        val targetLang = langCode.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        val wantMale = voiceGender == "male"

        val candidates = voices.filter { v ->
            val vLang = v.locale?.language?.lowercase(Locale.ROOT).orEmpty()
            vLang == targetLang && !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        }
        if (candidates.isEmpty()) return null

        fun scoreVoice(v: Voice): Int {
            val name = v.name.lowercase(Locale.ROOT)
            var score = v.quality
            // Prefer Google neural/network HD voices when online
            if (name.contains("network") || name.contains("neural") || name.contains("wavenet")) score += 250
            if (name.contains("local")) score += 80

            val looksMale = MALE_VOICE_HINTS.any { name.contains(it) }
            val looksFemale = FEMALE_VOICE_HINTS.any { name.contains(it) }
            if (wantMale && looksMale) score += 500
            if (!wantMale && looksFemale) score += 500
            if (wantMale && looksFemale) score -= 250
            if (!wantMale && looksMale) score -= 250
            return score
        }

        val sorted = candidates.sortedByDescending(::scoreVoice)
        // If no explicit gender hint matched and >=2 voices exist, still separate female/male picks
        val top = sorted.first()
        val hasHint = candidates.any { v ->
            val n = v.name.lowercase(Locale.ROOT)
            MALE_VOICE_HINTS.any { n.contains(it) } || FEMALE_VOICE_HINTS.any { n.contains(it) }
        }
        return if (!hasHint && wantMale && sorted.size >= 2) sorted[1] else top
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

    private fun resolveVoiceGender(setting: String): String =
        if (setting.trim().equals("male", ignoreCase = true)) "male" else "female"

    private fun resolveDubMode(setting: String): String =
        if (setting.trim().equals("youtube", ignoreCase = true)) "youtube" else "ai"

    private val SENTENCE_END_CHARS = setOf('.', '!', '?', '…', '。', '！', '？')

    private val MALE_VOICE_HINTS = listOf(
        "male", "man", "tmc", "cfs", "iom", "iob", "rjs", "tpd", "ahmet", "guy", "dmitry", "conrad",
    )
    private val FEMALE_VOICE_HINTS = listOf(
        "female", "woman", "ama", "efu", "mfm", "sfg", "tpc", "iog", "emel", "jenny", "svetlana", "katja",
    )
}

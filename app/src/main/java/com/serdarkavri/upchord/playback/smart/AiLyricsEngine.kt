package com.serdarkavri.upchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.Process
import android.util.Log
import com.serdarkavri.upchord.data.TrackLog
import com.serdarkavri.upchord.data.lyrics.LyricLine
import com.serdarkavri.upchord.data.lyrics.LyricsTranslation
import com.serdarkavri.upchord.data.lyrics.YouTubeCaptions
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.data.videos.YoutubeVideos
import com.serdarkavri.upchord.download.Downloads
import com.serdarkavri.upchord.playback.AudioCache
import com.serdarkavri.upchord.playback.audio.RustDsp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Generates synced lyrics on-device using Rust DSP (`libupchord_dsp.so`) +
 * a downloadable offline Whisper GGML model.
 *
 * Uses a hybrid alignment pipeline:
 * 1. Direct YouTube captions on [Song.videoId] are used immediately (0% CPU).
 * 2. Cross-video captions (different intro/edit timing) are treated as verified
 *    reference text and snapped to the actual audio via a Whisper vocal anchor
 *    chunk so lines never drift out of sync with the music.
 * 3. Pure on-device Whisper transcription uses vocal-band pre-filtering
 *    (200 Hz - 3.8 kHz + RMS AGC), hallucination suppression, and bidirectional
 *    seek-first chunk scheduling so seeking forward or backward to any minute
 *    immediately prioritizes live playback.
 */
object AiLyricsEngine {

    private const val TAG = "AiLyricsEngine"
    private const val CACHE_DIR = "ai_lyrics_cache"
    private const val CHUNK_SECONDS = 24.0
    private const val CHUNK_OVERLAP_SECONDS = 2.0
    private const val MAX_DURATION_SECONDS = 45 * 60.0
    private const val WHISPER_SYNC_LEAD_MS = 220L
    private const val MAX_BUFFER_WAITS_PER_CHUNK = 15
    private const val BUFFER_WAIT_MS = 1_200L
    private const val ANCHOR_WINDOW_SECONDS = 24.0
    private const val MAX_ANCHOR_SHIFT_MS = 35_000L

    private data class CaptionFetchResult(
        val lines: List<LyricLine>,
        val isDirectTrackMatch: Boolean,
    )

    private val HALLUCINATION_PATTERNS = listOf(
        "altyazi",
        "abone ol",
        "izlediginiz icin tesekkur",
        "thank you for watching",
        "thanks for watching",
        "please subscribe",
        "subtitles by",
        "amara.org",
    )

    private fun normalizeLang(language: String): String =
        language.trim().lowercase(Locale.ROOT).ifBlank { "auto" }

    private fun cacheFile(context: Context, id: String, language: String): File {
        val lang = normalizeLang(language)
        val dir = File(context.filesDir, CACHE_DIR)
        return if (lang == "auto") {
            File(dir, "$id.lrc")
        } else {
            File(dir, "${id}_${lang}.lrc")
        }
    }

    fun loadCached(context: Context, videoId: String, targetLanguage: String = "auto"): List<LyricLine>? {
        val id = sanitizeId(videoId) ?: return null
        val file = cacheFile(context, id, targetLanguage)
        if (!file.isFile) return null
        val lines = parseLrc(file.readText())
        return lines.takeIf { it.isNotEmpty() }
    }

    fun saveCached(context: Context, videoId: String, lines: List<LyricLine>, targetLanguage: String = "auto") {
        val id = sanitizeId(videoId) ?: return
        if (lines.isEmpty()) return
        val file = cacheFile(context, id, targetLanguage).also { it.parentFile?.mkdirs() }
        val content = lines.joinToString("\n") { line ->
            val endTag = line.sungUntilMs?.let { "|$it" } ?: ""
            "[${formatTimestamp(line.timeMs)}$endTag]${line.text}"
        }
        runCatching { file.writeText(content) }
    }

    fun clearCache(context: Context) {
        File(context.filesDir, CACHE_DIR).deleteRecursively()
    }

    suspend fun generate(
        context: Context,
        song: Song,
        durationMs: Long,
        targetLanguage: String = AppSettings.aiLyricsSubtitleLanguage.value,
        currentPositionMsProvider: () -> Long = { 0L },
        onModelProgress: (Float) -> Unit,
        onTranscribeProgress: (Float) -> Unit,
        onPartialLines: (List<LyricLine>) -> Unit,
    ): Result<List<LyricLine>> = withContext(Dispatchers.Default) {
        runCatching {
            val cleanTargetLang = normalizeLang(targetLanguage)
            val savedDownloadUri = Downloads.verifiedSavedUri(song.videoId)
            val isLocal = !song.localUri.isNullOrBlank() || !savedDownloadUri.isNullOrBlank()

            // Fast path #1: direct YouTube captions on song.videoId (exact audio match, 0% CPU).
            // Cross-video captions (matched by search) are kept as reference lyrics and aligned
            // against real audio via Whisper below instead of trusting mismatched intro timestamps.
            var crossVideoReference: List<LyricLine>? = null
            if (song.localUri.isNullOrBlank()) {
                onTranscribeProgress(0.05f)
                val captionFetch = withTimeoutOrNull(8_000L) {
                    fetchCaptionsWithOrigin(song, durationMs, cleanTargetLang)
                }
                if (captionFetch != null && captionFetch.lines.isNotEmpty()) {
                    if (captionFetch.isDirectTrackMatch) {
                        saveCached(context, song.videoId, captionFetch.lines, cleanTargetLang)
                        onPartialLines(captionFetch.lines)
                        onTranscribeProgress(1f)
                        return@runCatching captionFetch.lines
                    } else {
                        crossVideoReference = captionFetch.lines
                        // Show matched video captions immediately (same instant UX as Videos tab)
                        // while Whisper runs a single anchor chunk in the background to snap any
                        // intro/edit timestamp offset.
                        saveCached(context, song.videoId, captionFetch.lines, cleanTargetLang)
                        onPartialLines(captionFetch.lines)
                        onTranscribeProgress(0.5f)
                        TrackLog.d(
                            TAG,
                            "aiLyrics: cross-video captions displayed immediately (${captionFetch.lines.size} lines); running Whisper audio anchor alignment",
                            about = song.videoId,
                        )
                    }
                }
            }

            // Fast path #2: translate already-cached original lines without re-running Whisper.
            if (cleanTargetLang != "auto") {
                val baseCached = loadCached(context, song.videoId, "auto")
                if (!baseCached.isNullOrEmpty()) {
                    onTranscribeProgress(0.5f)
                    val translated = translateIfNeeded(song.videoId, baseCached, cleanTargetLang)
                    saveCached(context, song.videoId, translated, cleanTargetLang)
                    onTranscribeProgress(1f)
                    return@runCatching translated
                }
            }

            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }

            if (!RustDsp.available) {
                crossVideoReference?.let { fallbackRef ->
                    onPartialLines(fallbackRef)
                    return@runCatching fallbackRef
                }
                error("Rust DSP kütüphanesi yüklenemedi")
            }

            val modelFile = AiLyricsModels.bestAvailableModel(context)?.second
                ?: AiLyricsModels.ensureDownloaded(
                    context = context,
                    variant = AppSettings.aiLyricsModelVariant.value,
                    onProgress = onModelProgress,
                )
                ?: run {
                    crossVideoReference?.let { fallbackRef ->
                        onPartialLines(fallbackRef)
                        return@runCatching fallbackRef
                    }
                    error("Whisper modeli indirilemedi")
                }

            onTranscribeProgress(0.08f)
            var dataSource: MediaDataSource? = waitForAudioSource(context, song, isLocal)
                ?: run {
                    crossVideoReference?.let { fallbackRef ->
                        onPartialLines(fallbackRef)
                        return@runCatching fallbackRef
                    }
                    error("Ses akışı henüz önbellekte hazır değil")
                }

            val accumulated = ArrayList<LyricLine>()
            var resolvedDurationSec = durationMs.takeIf { it > 0L }?.div(1000.0) ?: 180.0
            try {
                val containerDuration = AudioDecoder.containerDurationSeconds(dataSource!!)
                val totalSeconds = (containerDuration
                    ?: (durationMs.takeIf { it > 0L }?.div(1000.0))
                    ?: 180.0)
                    .coerceIn(10.0, MAX_DURATION_SECONDS)
                resolvedDurationSec = totalSeconds

                val whisperLangHint = AppSettings.preferredAudioLanguage.value
                    .trim()
                    .lowercase(Locale.ROOT)
                    .takeIf { it.isNotBlank() && it != "auto" }
                    ?: "auto"

                // Hybrid Fast Alignment: if we have verified cross-video reference lines,
                // transcribe 1 vocal anchor window around the user's current playback position
                // to measure the exact intro/edit offset and snap ALL lines into live sync.
                val refLines = crossVideoReference
                if (!refLines.isNullOrEmpty()) {
                    val livePosSec = (currentPositionMsProvider() / 1000.0)
                        .coerceIn(0.0, (totalSeconds - 8.0).coerceAtLeast(0.0))
                    val anchorStart = (livePosSec - 3.0).coerceAtLeast(0.0)
                    val anchorEnd = (anchorStart + ANCHOR_WINDOW_SECONDS).coerceAtMost(totalSeconds)
                    val anchorDecoded = dataSource?.let { src ->
                        AudioDecoder.decodeRegion(src, anchorStart, anchorEnd)
                    }
                    if (anchorDecoded != null && anchorDecoded.first.samples.isNotEmpty()) {
                        val (pcm, actualStartSec) = anchorDecoded
                        val sr = pcm.sampleRate.toInt().coerceAtLeast(8000)
                        val filtered = preprocessForVocals(pcm.samples, sr)
                        val effStart = if (actualStartSec >= 0.0 && abs(actualStartSec - anchorStart) < 3.0) {
                            actualStartSec
                        } else {
                            anchorStart
                        }
                        val rawAnchor = RustDsp.aiLyricsTranscribeChunk(
                            modelPath = modelFile.absolutePath,
                            samples = filtered,
                            sampleRate = sr,
                            channels = 1,
                            chunkOffsetMs = (effStart * 1000.0).toLong(),
                            languageCode = whisperLangHint,
                        )
                        if (!rawAnchor.isNullOrBlank() && !rawAnchor.startsWith("ERR\t")) {
                            val anchorLines = parseWhisperTsv(rawAnchor)
                            val aligned = alignReferenceLinesWithWhisperAnchor(
                                referenceLines = refLines,
                                whisperAnchorLines = anchorLines,
                                totalDurationMs = (totalSeconds * 1000.0).toLong(),
                            )
                            if (aligned != null) {
                                TrackLog.d(
                                    TAG,
                                    "aiLyrics: hybrid anchor aligned ${aligned.size} lines cleanly",
                                    about = song.videoId,
                                )
                                saveCached(context, song.videoId, aligned, cleanTargetLang)
                                onPartialLines(aligned)
                                onTranscribeProgress(1f)
                                return@runCatching aligned
                            }
                        }
                    }
                }

                // Bidirectional Seek-First Chunk Scheduler:
                // Divides the track into fixed chunks; on every iteration, prioritizes whichever
                // uncompleted chunk the user is currently listening to (forward OR backward seek),
                // then the immediate next chunk, then fills remaining gaps in the background.
                val numChunks = ceil(totalSeconds / CHUNK_SECONDS).toInt().coerceAtLeast(1)
                val completed = BooleanArray(numChunks)
                val failed = BooleanArray(numChunks)
                var completedCount = 0

                TrackLog.d(
                    TAG,
                    "aiLyrics: starting bidirectional Whisper pass ($numChunks chunks, ${totalSeconds.toInt()}s, lang=$whisperLangHint)",
                    about = song.videoId,
                )

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val livePosSec = (currentPositionMsProvider() / 1000.0)
                        .coerceIn(0.0, (totalSeconds - 0.5).coerceAtLeast(0.0))
                    val targetIdx = pickNextChunkIndex(
                        livePosSec = livePosSec,
                        numChunks = numChunks,
                        completed = completed,
                        failed = failed,
                    ) ?: break

                    val chunkStart = (targetIdx * CHUNK_SECONDS - if (targetIdx > 0) CHUNK_OVERLAP_SECONDS else 0.0)
                        .coerceAtLeast(0.0)
                    val chunkEnd = ((targetIdx + 1) * CHUNK_SECONDS).coerceAtMost(totalSeconds)

                    var bufferWaits = 0
                    var decoded: Pair<AudioDecoder.Pcm, Double>? = null
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        // Abort waiting on an old chunk if the user jumped to a different minute.
                        val nowPosSec = (currentPositionMsProvider() / 1000.0).coerceAtLeast(0.0)
                        val nowIdx = (nowPosSec / CHUNK_SECONDS).toInt().coerceIn(0, numChunks - 1)
                        if (nowIdx != targetIdx && !completed[nowIdx] && !failed[nowIdx]) {
                            break
                        }

                        val activeSource = dataSource ?: openAudioSource(context, song)?.also { dataSource = it }
                        val attempt = activeSource?.let { src ->
                            AudioDecoder.decodeRegion(
                                source = src,
                                startSeconds = chunkStart,
                                endSeconds = chunkEnd,
                            )
                        }
                        if (attempt != null && attempt.first.samples.isNotEmpty()) {
                            decoded = attempt
                            break
                        }
                        if (!isLocal && bufferWaits < MAX_BUFFER_WAITS_PER_CHUNK) {
                            runCatching { dataSource?.close() }
                            dataSource = null
                            bufferWaits++
                            delay(BUFFER_WAIT_MS)
                            dataSource = openAudioSource(context, song)
                            continue
                        }
                        break
                    }

                    val resultPair = decoded
                    if (resultPair == null) {
                        failed[targetIdx] = true
                        if (completedCount == 0 && failed.all { it }) {
                            error("Ses çözümlenemedi")
                        }
                        continue
                    }

                    val (pcm, actualStartSec) = resultPair
                    val sr = pcm.sampleRate.toInt().coerceAtLeast(8000)
                    val filteredSamples = preprocessForVocals(pcm.samples, sr)
                    val effectiveStartSec = if (actualStartSec >= 0.0 && abs(actualStartSec - chunkStart) < 3.0) {
                        actualStartSec
                    } else {
                        chunkStart
                    }
                    val offsetMs = (effectiveStartSec * 1000.0).toLong()
                    val raw = RustDsp.aiLyricsTranscribeChunk(
                        modelPath = modelFile.absolutePath,
                        samples = filteredSamples,
                        sampleRate = sr,
                        channels = 1,
                        chunkOffsetMs = offsetMs,
                        languageCode = whisperLangHint,
                    )
                    if (raw != null && raw.startsWith("ERR\t")) {
                        Log.w(TAG, "Rust Whisper error at ${chunkStart}s: $raw")
                        failed[targetIdx] = true
                        if (accumulated.isEmpty() && failed.all { it }) {
                            error(raw.removePrefix("ERR\t"))
                        }
                        continue
                    }

                    completed[targetIdx] = true
                    completedCount++

                    if (!raw.isNullOrBlank()) {
                        val chunkLines = parseWhisperTsv(raw)
                        if (chunkLines.isNotEmpty()) {
                            mergeLines(accumulated, chunkLines)
                            val snapshot = if (!refLines.isNullOrEmpty()) {
                                alignReferenceLinesWithWhisperAnchor(
                                    referenceLines = refLines,
                                    whisperAnchorLines = accumulated,
                                    totalDurationMs = (totalSeconds * 1000.0).toLong(),
                                ) ?: accumulated.toList()
                            } else {
                                accumulated.toList()
                            }
                            val displayLines = if (cleanTargetLang != "auto") {
                                translateIfNeeded(song.videoId, snapshot, cleanTargetLang)
                            } else {
                                snapshot
                            }
                            onPartialLines(displayLines)
                        }
                    }

                    onTranscribeProgress((completedCount.toFloat() / numChunks.toFloat()).coerceIn(0f, 1f))
                    if (completedCount < numChunks) delay(120L)
                }
            } finally {
                runCatching { dataSource?.close() }
            }

            val finalRefLines = crossVideoReference
            val finalRawLines = if (!finalRefLines.isNullOrEmpty() && accumulated.isNotEmpty()) {
                alignReferenceLinesWithWhisperAnchor(
                    referenceLines = finalRefLines,
                    whisperAnchorLines = accumulated,
                    totalDurationMs = (resolvedDurationSec * 1000.0).toLong(),
                ) ?: accumulated.toList()
            } else {
                accumulated.toList()
            }

            if (finalRawLines.isEmpty()) {
                error("Bu parçada konuşma veya vokal söz algılanamadı")
            }

            TrackLog.d(TAG, "aiLyrics: finished Whisper pass with ${finalRawLines.size} lines", about = song.videoId)

            val shouldCache = finalRawLines.size >= 2 || resolvedDurationSec <= 45.0
            if (shouldCache) {
                saveCached(context, song.videoId, finalRawLines, "auto")
            }
            val finalLines = if (cleanTargetLang != "auto") {
                val translated = translateIfNeeded(song.videoId, finalRawLines, cleanTargetLang)
                if (shouldCache) {
                    saveCached(context, song.videoId, translated, cleanTargetLang)
                }
                translated
            } else {
                finalRawLines
            }
            finalLines
        }
    }

    /**
     * Picks the highest-priority untranscribed chunk for the current playback timestamp:
     * 1) Current playback chunk (handles both forward AND backward seeks immediately)
     * 2) Immediate look-ahead chunk (current + 1)
     * 3) Next uncompleted chunk forward, then wrap around to fill earlier gaps.
     */
    private fun pickNextChunkIndex(
        livePosSec: Double,
        numChunks: Int,
        completed: BooleanArray,
        failed: BooleanArray,
    ): Int? {
        val currentIdx = (livePosSec / CHUNK_SECONDS).toInt().coerceIn(0, numChunks - 1)
        if (!completed[currentIdx] && !failed[currentIdx]) return currentIdx
        if (currentIdx + 1 < numChunks && !completed[currentIdx + 1] && !failed[currentIdx + 1]) {
            return currentIdx + 1
        }
        for (i in (currentIdx + 2) until numChunks) {
            if (!completed[i] && !failed[i]) return i
        }
        for (i in 0 until currentIdx) {
            if (!completed[i] && !failed[i]) return i
        }
        return null
    }

    /**
     * Lightweight vocal-focused pre-filter (200 Hz HPF + 3.8 kHz LPF + soft RMS AGC)
     * to suppress heavy sub-bass/kick drums and cymbal hiss before Whisper inference.
     */
    private fun preprocessForVocals(samples: FloatArray, sampleRate: Int): FloatArray {
        val n = samples.size
        if (n == 0) return samples
        val out = FloatArray(n)
        val dt = 1.0f / sampleRate.toFloat()
        val rcHp = 1.0f / (2.0f * PI.toFloat() * 200.0f)
        val aHp = rcHp / (rcHp + dt)
        val rcLp = 1.0f / (2.0f * PI.toFloat() * 3800.0f)
        val aLp = dt / (rcLp + dt)

        var prevIn = 0.0f
        var hpVal = 0.0f
        var lpVal = 0.0f
        var sumSq = 0.0
        for (i in 0 until n) {
            val x = samples[i]
            hpVal = aHp * (hpVal + x - prevIn)
            prevIn = x
            lpVal += aLp * (hpVal - lpVal)
            out[i] = lpVal
            sumSq += (lpVal * lpVal).toDouble()
        }
        val rms = sqrt(sumSq / n.toDouble()).toFloat()
        if (rms > 1e-4f) {
            val gain = (0.14f / rms).coerceIn(0.4f, 6.0f)
            for (i in 0 until n) {
                out[i] = (out[i] * gain).coerceIn(-0.98f, 0.98f)
            }
        }
        return out
    }

    /**
     * Aligns accurate [referenceLines] (e.g., cross-video YouTube captions whose intro/edit
     * differs from the audio-only Topic track) against [whisperAnchorLines] decoded from the
     * actual playing audio. Uses Turkish-normalized token + trigram similarity to find the
     * consensus time shift (median offset) and shifts every line cleanly into real-time sync.
     */
    private fun alignReferenceLinesWithWhisperAnchor(
        referenceLines: List<LyricLine>,
        whisperAnchorLines: List<LyricLine>,
        totalDurationMs: Long,
    ): List<LyricLine>? {
        if (referenceLines.isEmpty() || whisperAnchorLines.isEmpty()) return null
        val refNorm = referenceLines.map { normalizeForMatch(it.text) }
        val offsets = ArrayList<Long>()

        for (wLine in whisperAnchorLines) {
            val wNorm = normalizeForMatch(wLine.text)
            if (wNorm.length < 4) continue
            var bestScore = 0.0
            var bestRefIdx = -1
            for (i in referenceLines.indices) {
                val rNorm = refNorm[i]
                if (rNorm.length < 4) continue
                val delta = wLine.timeMs - referenceLines[i].timeMs
                if (abs(delta) > MAX_ANCHOR_SHIFT_MS) continue
                val score = textSimilarity(wNorm, rNorm)
                if (score > bestScore) {
                    bestScore = score
                    bestRefIdx = i
                }
            }
            if (bestRefIdx >= 0 && bestScore >= 0.28) {
                offsets += (wLine.timeMs - referenceLines[bestRefIdx].timeMs)
            }
        }

        if (offsets.isEmpty()) return null
        offsets.sort()
        val medianShiftMs = offsets[offsets.size / 2]
        return referenceLines.map { line ->
            val shiftedStart = (line.timeMs + medianShiftMs).coerceIn(0L, totalDurationMs.coerceAtLeast(1000L))
            val shiftedEnd = line.sungUntilMs?.let { end ->
                (end + medianShiftMs).coerceAtLeast(shiftedStart + 200L)
            }
            line.copy(timeMs = shiftedStart, sungUntilMs = shiftedEnd)
        }.sortedBy { it.timeMs }
    }

    private fun normalizeForMatch(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text.lowercase(Locale.ROOT)) {
            val mapped = when (ch) {
                'ç' -> 'c'
                'ğ' -> 'g'
                'ı', 'İ' -> 'i'
                'ö' -> 'o'
                'ş' -> 's'
                'ü' -> 'u'
                else -> ch
            }
            if (mapped.isLetterOrDigit() || mapped == ' ') {
                sb.append(mapped)
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun textSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val tokensA = a.split(' ').filter { it.length >= 2 }.toSet()
        val tokensB = b.split(' ').filter { it.length >= 2 }.toSet()
        val tokenSim = if (tokensA.isNotEmpty() && tokensB.isNotEmpty()) {
            val inter = tokensA.intersect(tokensB).size.toDouble()
            inter / (tokensA.size + tokensB.size - inter).coerceAtLeast(1.0)
        } else 0.0

        val triA = trigrams(a)
        val triB = trigrams(b)
        val triSim = if (triA.isNotEmpty() && triB.isNotEmpty()) {
            val inter = triA.intersect(triB).size.toDouble()
            inter / (triA.size + triB.size - inter).coerceAtLeast(1.0)
        } else 0.0

        return 0.55 * tokenSim + 0.45 * triSim
    }

    private fun trigrams(s: String): Set<String> {
        val clean = s.replace(" ", "")
        if (clean.length < 3) return if (clean.isNotEmpty()) setOf(clean) else emptySet()
        val set = HashSet<String>(clean.length)
        for (i in 0..(clean.length - 3)) {
            set += clean.substring(i, i + 3)
        }
        return set
    }

    private fun isHallucination(text: String): Boolean {
        val norm = normalizeForMatch(text)
        if (norm.length < 2) return true
        if (HALLUCINATION_PATTERNS.any { norm.contains(it) }) return true
        val words = norm.split(' ').filter { it.isNotEmpty() }
        if (words.size >= 5 && words.toSet().size == 1) return true
        return false
    }

    private suspend fun waitForAudioSource(context: Context, song: Song, isLocal: Boolean): MediaDataSource? {
        openAudioSource(context, song)?.let { return it }
        if (isLocal) return null
        repeat(10) { attempt ->
            currentCoroutineContext().ensureActive()
            delay(if (attempt < 4) 300L else 600L)
            openAudioSource(context, song)?.let { return it }
        }
        return null
    }

    private fun mergeLines(target: MutableList<LyricLine>, incoming: List<LyricLine>) {
        for (line in incoming) {
            val duplicate = target.any { existing ->
                abs(existing.timeMs - line.timeMs) < 1200L &&
                    existing.text.equals(line.text, ignoreCase = true)
            }
            if (!duplicate) {
                target += line
            }
        }
        target.sortBy { it.timeMs }
    }

    private suspend fun translateIfNeeded(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguage: String,
    ): List<LyricLine> {
        if (targetLanguage == "auto" || lines.isEmpty()) return lines
        return when (val res = LyricsTranslation.translate(trackId, lines, targetLanguage)) {
            is LyricsTranslation.Result.Translated -> res.lines
            is LyricsTranslation.Result.SameLanguage -> lines
            LyricsTranslation.Result.Unavailable -> lines
        }
    }

    /**
     * Fetches synced YouTube captions for [song]: tries [song.videoId] first, then
     * falls back to the closest duration-matched official YouTube video.
     */
    internal suspend fun fetchCaptionsForTrack(
        song: Song,
        durationMs: Long,
        targetLanguage: String,
    ): List<LyricLine>? = fetchCaptionsWithOrigin(song, durationMs, targetLanguage)?.lines

    private suspend fun fetchCaptionsWithOrigin(
        song: Song,
        durationMs: Long,
        targetLanguage: String,
    ): CaptionFetchResult? {
        val direct = runCatching {
            YouTubeCaptions.fetch(song.videoId, targetLanguage)
        }.getOrNull()
        if (!direct.isNullOrEmpty()) {
            return CaptionFetchResult(lines = direct, isDirectTrackMatch = true)
        }

        val cleanArtist = song.artist.trim().replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
        val query = listOf(cleanArtist, song.title.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        if (query.isBlank()) return null

        val searchPage = runCatching { YoutubeVideos.search(query).getOrNull() }.getOrNull()
            ?: return null
        val candidates = searchPage.videos
            .asSequence()
            .filter { it.videoId != song.videoId }
            .filter { cand ->
                if (durationMs <= 0L) true
                else {
                    val candMs = parseDurationMs(cand.durationText)
                    candMs == null || abs(candMs - durationMs) <= 35_000L
                }
            }
            .take(4)
            .toList()
        if (candidates.isEmpty()) return null

        // Probe top video candidates in parallel so a captionless first result never stalls matching.
        return coroutineScope {
            val probes = candidates.map { cand ->
                cand to async(Dispatchers.IO) {
                    runCatching { YouTubeCaptions.fetch(cand.videoId, targetLanguage) }.getOrNull()
                }
            }
            var matched: CaptionFetchResult? = null
            for ((cand, deferred) in probes) {
                val lines = runCatching { deferred.await() }.getOrNull()
                if (!lines.isNullOrEmpty()) {
                    TrackLog.d(
                        TAG,
                        "aiLyrics: matched cross-video captions from ${cand.videoId} (${lines.size} lines)",
                        about = song.videoId,
                    )
                    matched = CaptionFetchResult(lines = lines, isDirectTrackMatch = false)
                    break
                }
            }
            probes.forEach { it.second.cancel() }
            matched
        }
    }

    private fun parseDurationMs(text: String?): Long? {
        val clean = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parts = clean.split(':').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60L + parts[1]) * 1000L
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
            else -> null
        }
    }

    private fun openAudioSource(context: Context, song: Song): MediaDataSource? {
        val local = song.localUri
            ?.takeIf { it.isNotBlank() }
            ?.let { Uri.parse(it) }
            ?.takeIf(LocalAudioSource::isLocal)
            ?.let { LocalAudioSource.open(context.contentResolver, it) }
        if (local != null) return local

        val downloaded = Downloads.verifiedSavedUri(song.videoId)
            ?.let { Uri.parse(it) }
            ?.takeIf(LocalAudioSource::isLocal)
            ?.let { LocalAudioSource.open(context.contentResolver, it) }
        if (downloaded != null) return downloaded

        return AudioCache.openCachedAudioSource(song.videoId)
    }

    private fun parseWhisperTsv(tsv: String): List<LyricLine> {
        val result = ArrayList<LyricLine>()
        for (line in tsv.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\t', limit = 3)
            if (parts.size < 3) continue
            val startMs = parts[0].toLongOrNull() ?: continue
            val endMs = parts[1].toLongOrNull()
            val text = parts[2].trim()
            if (text.isEmpty() || isHallucination(text)) continue
            val prev = result.lastOrNull()
            if (prev != null && prev.text.equals(text, ignoreCase = true) && startMs - prev.timeMs < 1500L) {
                continue
            }
            val syncedStartMs = (startMs - WHISPER_SYNC_LEAD_MS).coerceAtLeast(0L)
            val syncedEndMs = endMs?.let { (it - WHISPER_SYNC_LEAD_MS).coerceAtLeast(syncedStartMs + 200L) }
            result += LyricLine(
                timeMs = syncedStartMs,
                text = text,
                sungUntilMs = syncedEndMs?.takeIf { it > syncedStartMs },
            )
        }
        return result
    }

    private fun parseLrc(raw: String): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        val regex = Regex("""^\[(\d+):(\d+(?:\.\d+)?)(?:\|(\d+))?](.*)$""")
        for (line in raw.lineSequence()) {
            val m = regex.matchEntire(line.trim()) ?: continue
            val min = m.groupValues[1].toLongOrNull() ?: continue
            val sec = m.groupValues[2].toDoubleOrNull() ?: continue
            val startMs = min * 60_000L + (sec * 1000.0).toLong()
            val endMs = m.groupValues[3].takeIf { it.isNotBlank() }?.toLongOrNull()
            val text = m.groupValues[4].trim()
            if (text.isNotEmpty()) {
                out += LyricLine(timeMs = startMs, text = text, sungUntilMs = endMs)
            }
        }
        return out
    }

    private fun formatTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val mins = clamped / 60_000L
        val secs = (clamped % 60_000L) / 1000.0
        return String.format(Locale.ROOT, "%02d:%05.2f", mins, secs)
    }

    private fun sanitizeId(videoId: String): String? =
        videoId.trim().takeIf { it.isNotEmpty() }?.replace(Regex("[^a-zA-Z0-9_-]"), "_")
}

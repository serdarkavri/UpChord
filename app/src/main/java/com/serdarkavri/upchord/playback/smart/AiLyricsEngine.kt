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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/**
 * Generates synced lyrics on-device using Rust DSP (`libupchord_dsp.so`) +
 * a downloadable offline Whisper GGML model.
 *
 * Works for both songs and music videos by first checking YouTube's native
 * captions (0% CPU) and otherwise decoding cached or local audio in live
 * streaming windows, waiting for newly buffered bytes instead of stopping
 * after the first cached chunk.
 */
object AiLyricsEngine {

    private const val TAG = "AiLyricsEngine"
    private const val CACHE_DIR = "ai_lyrics_cache"
    private const val INITIAL_CHUNK_SECONDS = 26.0
    private const val CHUNK_SECONDS = 28.0
    private const val MAX_DURATION_SECONDS = 45 * 60.0
    private const val WHISPER_SYNC_LEAD_MS = 250L
    private const val MAX_BUFFER_WAITS_PER_CHUNK = 15
    private const val BUFFER_WAIT_MS = 1_200L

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

            // Zero-CPU fast path #1: try YouTube captions directly on song.videoId,
            // and if it's an audio-only Topic track with no captionTracks, match its
            // official YouTube video (same instant caption path as the Videos tab) and
            // cache the result offline under song.videoId.
            if (song.localUri.isNullOrBlank()) {
                onTranscribeProgress(0.05f)
                val ytCaptions = withTimeoutOrNull(5_000L) {
                    fetchCaptionsForTrack(song, durationMs, cleanTargetLang)
                }
                if (!ytCaptions.isNullOrEmpty()) {
                    saveCached(context, song.videoId, ytCaptions, cleanTargetLang)
                    onPartialLines(ytCaptions)
                    onTranscribeProgress(1f)
                    return@runCatching ytCaptions
                }
            }

            // Fast path #2: if original transcription is already cached and user chose a target subtitle language,
            // translate the cached original lines directly without re-running Whisper on audio.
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

            // Use LESS_FAVORABLE instead of THREAD_PRIORITY_BACKGROUND: on Android big.LITTLE
            // SoCs, BACKGROUND moves the thread into the ~5% CPU background cgroup and stalls
            // song transcription for 30+ seconds per chunk.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }

            if (!RustDsp.available) {
                error("Rust DSP kütüphanesi yüklenemedi")
            }

            val modelFile = AiLyricsModels.bestAvailableModel(context)?.second
                ?: AiLyricsModels.ensureDownloaded(
                    context = context,
                    variant = AppSettings.aiLyricsModelVariant.value,
                    onProgress = onModelProgress,
                )
                ?: error("Whisper modeli indirilemedi")

            onTranscribeProgress(0.08f)
            var dataSource: MediaDataSource? = waitForAudioSource(context, song, isLocal)
                ?: error("Ses akışı henüz önbellekte hazır değil")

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

                val initialPosSec = (currentPositionMsProvider() / 1000.0).coerceIn(0.0, (totalSeconds - 5.0).coerceAtLeast(0.0))
                var startSec = if (initialPosSec > 5.0) (initialPosSec - 2.0).coerceAtLeast(0.0) else 0.0
                var consecutiveGaps = 0
                var bufferWaits = 0
                var chunksDone = 0

                TrackLog.d(
                    TAG,
                    "aiLyrics: starting Whisper live pass from ${startSec.toInt()}s / ${totalSeconds.toInt()}s (lang=$whisperLangHint)",
                    about = song.videoId,
                )

                while (startSec < totalSeconds) {
                    currentCoroutineContext().ensureActive()

                    // If the user seeked far ahead of where Whisper currently is, jump right to
                    // the live playback window so subtitles stay live instead of lagging minutes behind.
                    val livePosSec = (currentPositionMsProvider() / 1000.0).coerceAtLeast(0.0)
                    if (livePosSec > startSec + 15.0 && livePosSec < totalSeconds - 2.0) {
                        startSec = (livePosSec - 2.0).coerceAtLeast(0.0)
                        bufferWaits = 0
                        consecutiveGaps = 0
                    }

                    val step = if (chunksDone < 3) INITIAL_CHUNK_SECONDS else CHUNK_SECONDS
                    val endSec = (startSec + step).coerceAtMost(totalSeconds)
                    val activeSource = dataSource ?: openAudioSource(context, song)?.also { dataSource = it }
                    val decoded = activeSource?.let { src ->
                        AudioDecoder.decodeRegion(
                            source = src,
                            startSeconds = startSec,
                            endSeconds = endSec,
                        )
                    }

                    if (decoded == null || decoded.first.samples.isEmpty()) {
                        if (!isLocal && bufferWaits < MAX_BUFFER_WAITS_PER_CHUNK) {
                            // Streaming track: the audio cache is still filling in the background.
                            // Re-open the cache source after a short wait instead of aborting after chunk 1.
                            runCatching { dataSource?.close() }
                            dataSource = null
                            bufferWaits++
                            delay(BUFFER_WAIT_MS)
                            dataSource = openAudioSource(context, song)
                            continue
                        }
                        if (startSec == 0.0 && accumulated.isEmpty()) {
                            error("Ses çözümlenemedi")
                        }
                        bufferWaits = 0
                        consecutiveGaps++
                        if (consecutiveGaps >= 3) break
                        startSec = endSec
                        continue
                    }

                    bufferWaits = 0
                    consecutiveGaps = 0
                    chunksDone++
                    val (pcm, actualStartSec) = decoded
                    val effectiveStartSec = if (actualStartSec >= 0.0 && kotlin.math.abs(actualStartSec - startSec) < 3.0) {
                        actualStartSec
                    } else {
                        startSec
                    }
                    val offsetMs = (effectiveStartSec * 1000.0).toLong()
                    val raw = RustDsp.aiLyricsTranscribeChunk(
                        modelPath = modelFile.absolutePath,
                        samples = pcm.samples,
                        sampleRate = pcm.sampleRate.toInt().coerceAtLeast(8000),
                        channels = 1,
                        chunkOffsetMs = offsetMs,
                        languageCode = whisperLangHint,
                    )
                    if (raw != null && raw.startsWith("ERR\t")) {
                        Log.w(TAG, "Rust Whisper error at ${startSec}s: $raw")
                        if (accumulated.isEmpty()) {
                            error(raw.removePrefix("ERR\t"))
                        }
                        break
                    }
                    if (!raw.isNullOrBlank()) {
                        val chunkLines = parseWhisperTsv(raw)
                        if (chunkLines.isNotEmpty()) {
                            mergeLines(accumulated, chunkLines)
                            val snapshot = accumulated.toList()
                            val displayLines = if (cleanTargetLang != "auto") {
                                translateIfNeeded(song.videoId, snapshot, cleanTargetLang)
                            } else {
                                snapshot
                            }
                            onPartialLines(displayLines)
                        }
                    }

                    // Advance by actual decoded audio length if the cache only had a partial chunk,
                    // so we don't skip speech that hasn't buffered yet.
                    val decodedDurationSec = pcm.samples.size.toDouble() / pcm.sampleRate.coerceAtLeast(8000.0)
                    val requestedDurationSec = (endSec - startSec).coerceAtLeast(1.0)
                    val advanceSec = if (!isLocal && decodedDurationSec < requestedDurationSec * 0.75 && decodedDurationSec >= 2.0) {
                        decodedDurationSec
                    } else {
                        requestedDurationSec
                    }
                    startSec = (startSec + advanceSec).coerceAtMost(totalSeconds)
                    onTranscribeProgress((startSec / totalSeconds).toFloat().coerceIn(0f, 1f))
                    // Brief thermal/CPU cooldown between Whisper chunks
                    if (startSec < totalSeconds) delay(150L)
                }
            } finally {
                runCatching { dataSource?.close() }
            }

            if (accumulated.isEmpty()) {
                error("Bu parçada konuşma veya vokal söz algılanamadı")
            }

            TrackLog.d(TAG, "aiLyrics: finished Whisper pass with ${accumulated.size} lines", about = song.videoId)

            val rawLines = accumulated.toList()
            val shouldCache = rawLines.size >= 2 || resolvedDurationSec <= 45.0
            if (shouldCache) {
                saveCached(context, song.videoId, rawLines, "auto")
            }
            val finalLines = if (cleanTargetLang != "auto") {
                val translated = translateIfNeeded(song.videoId, rawLines, cleanTargetLang)
                if (shouldCache) {
                    saveCached(context, song.videoId, translated, cleanTargetLang)
                }
                translated
            } else {
                rawLines
            }
            finalLines
        }
    }

    private suspend fun waitForAudioSource(context: Context, song: Song, isLocal: Boolean): MediaDataSource? {
        openAudioSource(context, song)?.let { return it }
        if (isLocal) return null
        repeat(8) {
            currentCoroutineContext().ensureActive()
            delay(600L)
            openAudioSource(context, song)?.let { return it }
        }
        return null
    }

    private fun mergeLines(target: MutableList<LyricLine>, incoming: List<LyricLine>) {
        for (line in incoming) {
            val duplicate = target.any { existing ->
                kotlin.math.abs(existing.timeMs - line.timeMs) < 1200L &&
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
     * falls back to the closest duration-matched official YouTube video so audio-only
     * YouTube Music Topic tracks get the same instant synced captions as videos.
     */
    internal suspend fun fetchCaptionsForTrack(
        song: Song,
        durationMs: Long,
        targetLanguage: String,
    ): List<LyricLine>? {
        val direct = runCatching {
            YouTubeCaptions.fetch(song.videoId, targetLanguage)
        }.getOrNull()
        if (!direct.isNullOrEmpty()) return direct

        val query = listOf(song.artist, song.title)
            .map { it.trim() }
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
                    candMs == null || kotlin.math.abs(candMs - durationMs) <= 20_000L
                }
            }
            .take(3)
            .toList()

        for (cand in candidates) {
            val lines = runCatching {
                YouTubeCaptions.fetch(cand.videoId, targetLanguage)
            }.getOrNull()
            if (!lines.isNullOrEmpty()) {
                TrackLog.d(
                    TAG,
                    "aiLyrics: matched video captions from ${cand.videoId} (${lines.size} lines)",
                    about = song.videoId,
                )
                return lines
            }
        }
        return null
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
            if (text.isEmpty()) continue
            // Deduplicate consecutive identical hallucinated lines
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

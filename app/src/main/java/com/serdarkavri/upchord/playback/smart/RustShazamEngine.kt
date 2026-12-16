package com.serdarkavri.upchord.playback.smart

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.YtMusicRepository
import com.serdarkavri.upchord.data.model.SearchFilter
import com.serdarkavri.upchord.data.model.SearchResult
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.playback.AudioCache
import com.serdarkavri.upchord.playback.audio.RustDsp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Rust acoustic constellation fingerprinting + Whisper lyric fallback
 * ("Rust Shazam") for identifying playing music and opening it in UpChord.
 */
object RustShazamEngine {

    private const val TAG = "RustShazamEngine"
    private const val SAMPLE_RATE = 16_000
    private const val LISTEN_SECONDS = 8
    private const val INDEX_FILE = "shazam_index.bin"
    private const val INDEX_CLIP_SECONDS = 75.0

    sealed interface Outcome {
        data class Matched(
            val songs: List<Song>,
            val matchSource: String,
            val confidence: Float,
            val offsetMs: Long = 0L,
            val heardPhrase: String? = null,
        ) : Outcome

        data class NoMatch(val heardPhrase: String? = null) : Outcome
        data class Error(val message: String) : Outcome
    }

    private fun indexFile(context: Context): File = File(context.filesDir, INDEX_FILE)

    fun ensureIndexLoaded(context: Context): Int {
        val file = indexFile(context)
        if (RustDsp.shazamIndexCount() > 0) return RustDsp.shazamIndexCount()
        if (!file.isFile) return 0
        val loaded = RustDsp.shazamLoadIndex(file.absolutePath)
        return loaded.coerceAtLeast(0)
    }

    suspend fun indexCachedTracks(
        context: Context,
        onProgress: (indexed: Int, total: Int) -> Unit = { _, _ -> },
    ): Int = withContext(Dispatchers.Default) {
        if (!RustDsp.available) return@withContext 0
        ensureIndexLoaded(context)
        val ids = AudioCache.cachedMediaIds(limit = 60)
        if (ids.isEmpty()) return@withContext RustDsp.shazamIndexCount()

        var added = 0
        ids.forEachIndexed { idx, mediaId ->
            currentCoroutineContext().ensureActive()
            onProgress(idx + 1, ids.size)
            if (RustDsp.shazamHasTrack(mediaId)) return@forEachIndexed
            val source = AudioCache.openCachedAudioSource(mediaId) ?: return@forEachIndexed
            val pcm = source.use { ds ->
                AudioDecoder.decodeRegion(ds, 0.0, INDEX_CLIP_SECONDS)?.first
            } ?: return@forEachIndexed
            if (pcm.samples.isNotEmpty()) {
                val hashes = RustDsp.shazamIndexTrack(
                    trackId = mediaId,
                    samples = pcm.samples,
                    sampleRate = pcm.sampleRate.toInt().coerceAtLeast(8000),
                    channels = 1,
                )
                if (hashes > 0) added++
            }
        }
        if (added > 0) {
            RustDsp.shazamSaveIndex(indexFile(context).absolutePath)
        }
        RustDsp.shazamIndexCount()
    }

    @SuppressLint("MissingPermission")
    suspend fun recognizeFromMic(
        context: Context,
        onAmplitude: (Float) -> Unit,
        onStatus: (String) -> Unit,
    ): Outcome = withContext(Dispatchers.Default) {
        if (!RustDsp.available) {
            return@withContext Outcome.Error(context.getString(R.string.shazam_rust_unavailable))
        }

        ensureIndexLoaded(context)

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            return@withContext Outcome.Error(context.getString(R.string.shazam_mic_init_failed))
        }

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, SAMPLE_RATE * 2),
            )
        } catch (t: Throwable) {
            return@withContext Outcome.Error(t.message ?: context.getString(R.string.shazam_mic_init_failed))
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return@withContext Outcome.Error(context.getString(R.string.shazam_mic_init_failed))
        }

        val totalSamples = SAMPLE_RATE * LISTEN_SECONDS
        val captured = FloatArray(totalSamples)
        val readBuf = ShortArray(1024)
        var offset = 0

        try {
            onStatus(context.getString(R.string.shazam_listening))
            record.startRecording()

            var checkedMid = false
            while (offset < totalSamples) {
                currentCoroutineContext().ensureActive()
                val toRead = min(readBuf.size, totalSamples - offset)
                val read = record.read(readBuf, 0, toRead)
                if (read > 0) {
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val f = readBuf[i] / 32768.0f
                        captured[offset + i] = f
                        sumSq += (f * f).toDouble()
                    }
                    offset += read
                    val rms = sqrt(sumSq / read.toDouble()).toFloat()
                    onAmplitude((rms * 5.5f).coerceIn(0.05f, 1f))

                    // Mid-way fast fingerprint check at ~4s
                    if (!checkedMid && offset >= SAMPLE_RATE * 4 && RustDsp.shazamIndexCount() > 0) {
                        checkedMid = true
                        val midMatch = RustDsp.shazamMatchSnippet(
                            samples = captured.copyOf(offset),
                            sampleRate = SAMPLE_RATE,
                            channels = 1,
                        )
                        if (midMatch != null && midMatch.score >= 10) {
                            onStatus(context.getString(R.string.shazam_matching))
                            val resolved = resolveTrackById(midMatch.trackId)
                            if (resolved.isNotEmpty()) {
                                return@withContext Outcome.Matched(
                                    songs = resolved,
                                    matchSource = context.getString(R.string.shazam_source_fingerprint),
                                    confidence = midMatch.confidence,
                                    offsetMs = midMatch.offsetMs,
                                )
                            }
                        }
                    }
                } else if (read < 0) {
                    break
                }
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            onAmplitude(0f)
        }

        if (offset < SAMPLE_RATE * 2) {
            return@withContext Outcome.Error(context.getString(R.string.shazam_mic_init_failed))
        }

        val snippet = if (offset == captured.size) captured else captured.copyOf(offset)
        onStatus(context.getString(R.string.shazam_matching))

        // 1. Try offline Rust acoustic constellation fingerprint match
        if (RustDsp.shazamIndexCount() > 0) {
            val match = RustDsp.shazamMatchSnippet(snippet, SAMPLE_RATE, 1)
            if (match != null) {
                val resolved = resolveTrackById(match.trackId)
                if (resolved.isNotEmpty()) {
                    return@withContext Outcome.Matched(
                        songs = resolved,
                        matchSource = context.getString(R.string.shazam_source_fingerprint),
                        confidence = match.confidence,
                        offsetMs = match.offsetMs,
                    )
                }
            }
        }

        // 2. Fallback: if offline Whisper model is available, transcribe heard lyrics & search UpChord
        val whisperModel = AiLyricsModels.bestAvailableModel(context)?.second
        var heardPhrase: String? = null
        if (whisperModel != null) {
            onStatus(context.getString(R.string.shazam_whisper_listening))
            val raw = RustDsp.aiLyricsTranscribeChunk(
                modelPath = whisperModel.absolutePath,
                samples = snippet,
                sampleRate = SAMPLE_RATE,
                channels = 1,
                chunkOffsetMs = 0L,
                languageCode = "auto",
            )
            if (!raw.isNullOrBlank() && !raw.startsWith("ERR\t")) {
                heardPhrase = raw.lineSequence()
                    .mapNotNull { line -> line.split('\t', limit = 3).getOrNull(2)?.trim() }
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .trim()
                    .take(120)
                    .takeIf { it.length >= 4 }

                if (heardPhrase != null) {
                    val found = searchTracks(heardPhrase)
                    if (found.isNotEmpty()) {
                        return@withContext Outcome.Matched(
                            songs = found,
                            matchSource = context.getString(R.string.shazam_source_whisper),
                            confidence = 0.78f,
                            heardPhrase = heardPhrase,
                        )
                    }
                }
            }
        }

        Outcome.NoMatch(heardPhrase = heardPhrase)
    }

    private suspend fun resolveTrackById(videoId: String): List<Song> {
        val fromSearch = searchTracks(videoId)
        val exact = fromSearch.firstOrNull { it.videoId == videoId }
        if (exact != null) return listOf(exact)
        if (fromSearch.isNotEmpty()) return fromSearch.take(3)
        return emptyList()
    }

    private suspend fun searchTracks(query: String): List<Song> {
        val res = YtMusicRepository.search(query, SearchFilter.SONGS).getOrNull() ?: return emptyList()
        return res.mapNotNull { item ->
            when (item) {
                is SearchResult.TopTrack -> item.song
                is SearchResult.Track -> item.song
                is SearchResult.Browse -> null
            }
        }.take(5)
    }
}

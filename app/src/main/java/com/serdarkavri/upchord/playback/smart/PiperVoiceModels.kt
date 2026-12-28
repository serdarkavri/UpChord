package com.serdarkavri.upchord.playback.smart

import android.content.Context
import android.util.Log
import com.serdarkavri.upchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Downloadable on-device Piper VITS ONNX neural voice packs for 100% offline
 * multi-language video dubbing.
 *
 * Stored under `filesDir/piper_voices/<id>/` so the APK stays lean while users
 * download only the languages they want.
 */
object PiperVoiceModels {

    private const val TAG = "PiperVoiceModels"
    private const val DIR_NAME = "piper_voices"
    private const val BASE_URL = "https://huggingface.co/rhasspy/piper-voices/resolve/v1.0.0"

    data class VoicePack(
        val id: String,
        val langCode: String,
        val gender: String,
        val displayName: String,
        val approxMb: Int,
        val repoPath: String,
    ) {
        val onnxUrl: String get() = "$BASE_URL/$repoPath.onnx?download=true"
        val jsonUrl: String get() = "$BASE_URL/$repoPath.onnx.json?download=true"
    }

    val CATALOG: List<VoicePack> = listOf(
        VoicePack(
            id = "tr_dfki",
            langCode = "tr",
            gender = "male",
            displayName = "Türkçe — DFKI (Doğal)",
            approxMb = 63,
            repoPath = "tr/tr_TR/dfki/medium/tr_TR-dfki-medium",
        ),
        VoicePack(
            id = "tr_fahrettin",
            langCode = "tr",
            gender = "male",
            displayName = "Türkçe — Fahrettin (Akıcı)",
            approxMb = 63,
            repoPath = "tr/tr_TR/fahrettin/medium/tr_TR-fahrettin-medium",
        ),
        VoicePack(
            id = "tr_fettah",
            langCode = "tr",
            gender = "male",
            displayName = "Türkçe — Fettah (Tok)",
            approxMb = 63,
            repoPath = "tr/tr_TR/fettah/medium/tr_TR-fettah-medium",
        ),
        VoicePack(
            id = "en_lessac",
            langCode = "en",
            gender = "female",
            displayName = "English — Lessac (Female)",
            approxMb = 63,
            repoPath = "en/en_US/lessac/medium/en_US-lessac-medium",
        ),
        VoicePack(
            id = "en_ryan",
            langCode = "en",
            gender = "male",
            displayName = "English — Ryan (Male)",
            approxMb = 63,
            repoPath = "en/en_US/ryan/medium/en_US-ryan-medium",
        ),
        VoicePack(
            id = "de_thorsten",
            langCode = "de",
            gender = "male",
            displayName = "Deutsch — Thorsten",
            approxMb = 63,
            repoPath = "de/de_DE/thorsten/medium/de_DE-thorsten-medium",
        ),
        VoicePack(
            id = "ru_dmitri",
            langCode = "ru",
            gender = "male",
            displayName = "Русский — Dmitri",
            approxMb = 63,
            repoPath = "ru/ru_RU/dmitri/medium/ru_RU-dmitri-medium",
        ),
        VoicePack(
            id = "es_davefx",
            langCode = "es",
            gender = "male",
            displayName = "Español — DaveFX",
            approxMb = 63,
            repoPath = "es/es_ES/davefx/medium/es_ES-davefx-medium",
        ),
        VoicePack(
            id = "fr_siwis",
            langCode = "fr",
            gender = "female",
            displayName = "Français — Siwis",
            approxMb = 63,
            repoPath = "fr/fr_FR/siwis/medium/fr_FR-siwis-medium",
        ),
    )

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val packId: String, val fraction: Float) : DownloadState
        data class Failed(val packId: String) : DownloadState
    }

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private val _installedVersion = MutableStateFlow(0)
    val installedVersion: StateFlow<Int> = _installedVersion.asStateFlow()

    private val mutex = Mutex()

    private fun packDir(context: Context, pack: VoicePack): File =
        File(File(context.filesDir, DIR_NAME), pack.id)

    fun onnxFile(context: Context, pack: VoicePack): File =
        File(packDir(context, pack), "${pack.id}.onnx")

    fun jsonFile(context: Context, pack: VoicePack): File =
        File(packDir(context, pack), "${pack.id}.onnx.json")

    fun isDownloaded(context: Context, pack: VoicePack): Boolean {
        val onnx = onnxFile(context, pack)
        val json = jsonFile(context, pack)
        return onnx.isFile && onnx.length() > 1_000_000L && json.isFile && json.length() > 512L
    }

    /** Returns the best installed offline Piper voice pack for [langCode] and [gender], or null. */
    fun bestInstalledFor(context: Context, langCode: String, gender: String): VoicePack? {
        val baseLang = langCode.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        val wantGender = if (gender.trim().equals("male", ignoreCase = true)) "male" else "female"
        val matching = CATALOG.filter { it.langCode == baseLang && isDownloaded(context, it) }
        if (matching.isEmpty()) return null
        return matching.firstOrNull { it.gender == wantGender } ?: matching.first()
    }

    suspend fun download(context: Context, pack: VoicePack): Boolean = mutex.withLock {
        if (isDownloaded(context, pack)) {
            _downloadState.value = DownloadState.Idle
            return@withLock true
        }
        withContext(Dispatchers.IO) {
            val dir = packDir(context, pack).apply { mkdirs() }
            val jsonTarget = jsonFile(context, pack)
            val onnxTarget = onnxFile(context, pack)
            val jsonPart = File(dir, "${pack.id}.onnx.json.part")
            val onnxPart = File(dir, "${pack.id}.onnx.part")
            try {
                _downloadState.value = DownloadState.Downloading(pack.id, 0.01f)
                downloadFile(pack.jsonUrl, jsonPart) { _ -> }
                if (!jsonPart.renameTo(jsonTarget)) {
                    jsonPart.copyTo(jsonTarget, overwrite = true)
                    jsonPart.delete()
                }

                downloadFile(pack.onnxUrl, onnxPart) { frac ->
                    _downloadState.value = DownloadState.Downloading(pack.id, frac.coerceIn(0.02f, 0.99f))
                }
                if (!onnxPart.renameTo(onnxTarget)) {
                    onnxPart.copyTo(onnxTarget, overwrite = true)
                    onnxPart.delete()
                }
                _downloadState.value = DownloadState.Idle
                _installedVersion.value += 1
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Piper pack download failed (${pack.id}): ${t.message}")
                runCatching { jsonPart.delete() }
                runCatching { onnxPart.delete() }
                _downloadState.value = DownloadState.Failed(pack.id)
                false
            }
        }
    }

    fun delete(context: Context, pack: VoicePack) {
        PiperOnnxTts.releaseIfLoaded(pack.id)
        runCatching { packDir(context, pack).deleteRecursively() }
        _installedVersion.value += 1
    }

    private fun downloadFile(url: String, dest: File, onProgress: (Float) -> Unit) {
        val request = Request.Builder().url(url).build()
        Http.client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("Empty response body")
            val total = body.contentLength()
            body.byteStream().use { input ->
                dest.outputStream().use { output ->
                    val buf = ByteArray(32_768)
                    var readTotal = 0L
                    var lastEmit = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0L && (readTotal - lastEmit >= 262_144L || readTotal == total)) {
                            lastEmit = readTotal
                            onProgress(readTotal.toFloat() / total.toFloat())
                        }
                    }
                    output.flush()
                }
            }
        }
    }
}

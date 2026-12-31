package com.serdarkavri.upchord.playback.smart

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.serdarkavri.upchord.data.TrackLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight neural TTS synthesizer over Microsoft Edge's Read Aloud WebSocket
 * endpoint, producing natural studio-grade 24 kHz human speech with Female and
 * Male neural voices across 19+ languages and zero extra APK footprint.
 *
 * Uses Android's built-in [MediaExtractor] + [MediaCodec] to decode MP3 into
 * mono Float32 PCM ready for Rust DSP (`libupchord_dsp.so`), and automatically
 * backs off for 60 s after consecutive network failures so [VideoDubbingEngine]
 * falls back seamlessly to local Android HD voices.
 */
internal object EdgeNeuralTts {

    private const val TAG = "Dubbing"
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    private const val CHROMIUM_MAJOR_VERSION = "143"
    private const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    private const val WIN_EPOCH_SEC = 11_644_473_600L
    private const val WS_TIMEOUT_MS = 5_500L
    private const val BACKOFF_MS = 60_000L
    private const val CACHE_DIR_NAME = "dub_neural_cache"
    private const val MAX_CACHE_FILES = 120
    private const val U32_MASK = 0xFFFFFFFFL

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val consecutiveFailures = AtomicInteger(0)
    private val backoffUntilMs = AtomicLong(0L)
    private val clockSkewSeconds = AtomicLong(0L)
    private val tempCounter = AtomicInteger(1)

    /** Pair of (Female Neural Voice, Male Neural Voice) per ISO-639-1 language code. */
    private val VOICE_MAP: Map<String, Pair<String, String>> = mapOf(
        "tr" to ("tr-TR-EmelNeural" to "tr-TR-AhmetNeural"),
        "en" to ("en-US-JennyNeural" to "en-US-GuyNeural"),
        "ru" to ("ru-RU-SvetlanaNeural" to "ru-RU-DmitryNeural"),
        "de" to ("de-DE-KatjaNeural" to "de-DE-ConradNeural"),
        "es" to ("es-ES-ElviraNeural" to "es-ES-AlvaroNeural"),
        "fr" to ("fr-FR-DeniseNeural" to "fr-FR-HenriNeural"),
        "it" to ("it-IT-ElsaNeural" to "it-IT-DiegoNeural"),
        "pt" to ("pt-BR-FranciscaNeural" to "pt-BR-AntonioNeural"),
        "ar" to ("ar-SA-ZariyahNeural" to "ar-SA-HamedNeural"),
        "ja" to ("ja-JP-NanamiNeural" to "ja-JP-KeitaNeural"),
        "ko" to ("ko-KR-SunHiNeural" to "ko-KR-InJoonNeural"),
        "zh" to ("zh-CN-XiaoxiaoNeural" to "zh-CN-YunxiNeural"),
        "uk" to ("uk-UA-PolinaNeural" to "uk-UA-OstapNeural"),
        "pl" to ("pl-PL-ZofiaNeural" to "pl-PL-MarekNeural"),
        "nl" to ("nl-NL-ColetteNeural" to "nl-NL-MaartenNeural"),
        "hi" to ("hi-IN-SwaraNeural" to "hi-IN-MadhurNeural"),
        "id" to ("id-ID-GadisNeural" to "id-ID-ArdiNeural"),
        "th" to ("th-TH-PremwadeeNeural" to "th-TH-NiwatNeural"),
        "vi" to ("vi-VN-HoaiMyNeural" to "vi-VN-NamMinhNeural"),
    )

    fun isAvailable(): Boolean = System.currentTimeMillis() >= backoffUntilMs.get()

    fun resetBackoff() {
        consecutiveFailures.set(0)
        backoffUntilMs.set(0L)
    }

    fun voiceFor(langCode: String, gender: String): String {
        val base = langCode.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        val pair = VOICE_MAP[base] ?: VOICE_MAP.getValue("en")
        return if (gender.equals("male", ignoreCase = true)) pair.second else pair.first
    }

    /**
     * Synthesizes [text] with a Neural voice matching [langCode] and [gender]
     * (`female` or `male`), returning decoded mono Float32 PCM and its sample rate.
     */
    suspend fun synthesize(
        context: Context,
        text: String,
        langCode: String,
        gender: String,
        ratePercent: Int = 0,
        videoIdForLog: String? = null,
    ): Pair<FloatArray, Int>? = withContext(Dispatchers.IO) {
        if (!isAvailable() || text.isBlank()) return@withContext null

        val voiceName = voiceFor(langCode, gender)
        val cacheKey = cacheKeyFor(voiceName, ratePercent, text)
        val cachedMp3 = readCachedMp3(context, cacheKey)
        if (cachedMp3 != null && cachedMp3.size >= 256) {
            return@withContext decodeMp3ToMonoFloat(context, cachedMp3)
        }

        val mp3Bytes = fetchMp3Bytes(text, voiceName, ratePercent, videoIdForLog, allowClockSkewRetry = true)
        if (mp3Bytes == null || mp3Bytes.size < 256) {
            if (consecutiveFailures.incrementAndGet() >= 3) {
                backoffUntilMs.set(System.currentTimeMillis() + BACKOFF_MS)
                TrackLog.w(TAG, "dub: neural TTS backing off 60s, falling back to offline TTS", about = videoIdForLog)
            }
            return@withContext null
        }

        consecutiveFailures.set(0)
        writeCachedMp3(context, cacheKey, mp3Bytes)
        decodeMp3ToMonoFloat(context, mp3Bytes)
    }

    private suspend fun fetchMp3Bytes(
        text: String,
        voiceName: String,
        ratePercent: Int,
        videoIdForLog: String?,
        allowClockSkewRetry: Boolean,
    ): ByteArray? {
        val connId = UUID.randomUUID().toString().replace("-", "")
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val muid = UUID.randomUUID().toString().replace("-", "").uppercase(Locale.ROOT)
        val secMsGec = generateSecMsGecV2((System.currentTimeMillis() / 1000L) + clockSkewSeconds.get())
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION" +
            "&ConnectionId=$connId"

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Cookie", "muid=$muid;")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 Safari/537.36 " +
                    "Edg/$CHROMIUM_MAJOR_VERSION.0.0.0",
            )
            .build()

        val audioOut = ByteArrayOutputStream(32_768)
        val done = CompletableDeferred<Boolean>()
        var retryOn403Skew = false

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ts = rfc1123Timestamp()
                val configMsg = "X-Timestamp:$ts\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                webSocket.send(configMsg)

                val clampedRate = ratePercent.coerceIn(-10, 28)
                val rateStr = if (clampedRate >= 0) "+$clampedRate%" else "$clampedRate%"
                val xmlLang = voiceName.split("-").take(2).joinToString("-")
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$xmlLang'>" +
                    "<voice name='$voiceName'>" +
                    "<prosody pitch='+0Hz' rate='$rateStr' volume='+0%'>${escapeXml(text)}</prosody>" +
                    "</voice></speak>"
                val ssmlMsg = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${ts}Z\r\n" +
                    "Path:ssml\r\n\r\n" +
                    ssml
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    done.complete(true)
                    webSocket.close(1000, "done")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size <= 2) return
                val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val bodyStart = 2 + headerLen
                if (bodyStart < arr.size) {
                    val header = String(arr, 2, headerLen, Charsets.UTF_8)
                    if (header.contains("Path:audio")) {
                        synchronized(audioOut) {
                            audioOut.write(arr, bodyStart, arr.size - bodyStart)
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                if (code == 403 && allowClockSkewRetry) {
                    val serverDate = response.header("Date")
                    if (adjustClockSkewFromHeader(serverDate)) {
                        retryOn403Skew = true
                    }
                }
                TrackLog.d(TAG, "dub: neural WS failed (${code ?: t.javaClass.simpleName})", about = videoIdForLog)
                done.complete(false)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                done.complete(audioOut.size() > 0)
            }
        })

        val ok = withTimeoutOrNull(WS_TIMEOUT_MS) { done.await() } == true
        if (!ok) {
            runCatching { ws.cancel() }
            if (retryOn403Skew && allowClockSkewRetry) {
                return fetchMp3Bytes(text, voiceName, ratePercent, videoIdForLog, allowClockSkewRetry = false)
            }
            return null
        }
        return synchronized(audioOut) { audioOut.toByteArray() }
    }

    private fun adjustClockSkewFromHeader(dateHeader: String?): Boolean {
        if (dateHeader.isNullOrBlank()) return false
        val parsedMs = runCatching {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("GMT")
            fmt.parse(dateHeader)?.time
        }.getOrNull() ?: return false
        val serverSec = parsedMs / 1000L
        val localSec = System.currentTimeMillis() / 1000L
        val newSkew = serverSec - localSec
        if (kotlin.math.abs(newSkew - clockSkewSeconds.get()) < 15L) return false
        clockSkewSeconds.set(newSkew)
        return true
    }

    private fun cacheKeyFor(voiceName: String, ratePercent: Int, text: String): String {
        val raw = "$voiceName|$ratePercent|$text"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return toHexUpper(digest).take(24)
    }

    private fun readCachedMp3(context: Context, key: String): ByteArray? = runCatching {
        val file = File(File(context.cacheDir, CACHE_DIR_NAME), "$key.mp3")
        if (file.isFile && file.length() >= 256L) {
            file.setLastModified(System.currentTimeMillis())
            file.readBytes()
        } else {
            null
        }
    }.getOrNull()

    private fun writeCachedMp3(context: Context, key: String, bytes: ByteArray) {
        runCatching {
            val dir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
            File(dir, "$key.mp3").writeBytes(bytes)
            val files = dir.listFiles() ?: return@runCatching
            if (files.size > MAX_CACHE_FILES) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - MAX_CACHE_FILES)
                    .forEach { it.delete() }
            }
        }
    }

    /**
     * Computes Microsoft Edge Read Aloud Sec-MS-GEC v2 token (`<16 hex>-<64 hex>`),
     * combining CS64 and custom SHA-256 digests over the 5-minute rounded Windows FILETIME.
     */
    internal fun generateSecMsGecV2(unixSec: Long): String {
        var ticks = unixSec + WIN_EPOCH_SEC
        val rem = ((ticks % 300L) + 300L) % 300L
        ticks -= rem
        val filetimeTicks = ticks * 10_000_000L
        val data = "$filetimeTicks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = secGecSha256Digest(data)
        val (cs0, cs1) = secGecCs64Digest(data, digest)
        val csBytes = ByteArray(8)
        for (i in 0..3) {
            csBytes[i] = ((cs0 ushr (i * 8)) and 0xFFL).toByte()
            csBytes[4 + i] = ((cs1 ushr (i * 8)) and 0xFFL).toByte()
        }
        return "${toHexUpper(csBytes)}-${toHexUpper(digest)}"
    }

    private fun rol16(v: Long): Long {
        val u = v and U32_MASK
        return ((u shl 16) or (u ushr 16)) and U32_MASK
    }

    private fun sigma0(v: Long): Long {
        val u = v and U32_MASK
        return ((u ushr 7) xor (u shl 25) xor (u ushr 18) xor (u shl 14) xor (u ushr 3)) and U32_MASK
    }

    private fun sigma1(v: Long): Long {
        val u = v and U32_MASK
        return ((u ushr 17) xor (u shl 15) xor (u ushr 19) xor (u shl 13) xor (u ushr 10)) and U32_MASK
    }

    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int): LongArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val consts = if (firstRound == 14) SHA256_BLOCK_K else SHA256_K
        for (i in firstRound until 64) {
            val rotE = (e shl 32) or e
            val rotA = (a shl 32) or a
            val s1 = ((rotE ushr 6) xor (rotE ushr 11) xor (rotE ushr 25)) and U32_MASK
            val s0 = ((rotA ushr 2) xor (rotA ushr 13) xor (rotA ushr 22)) and U32_MASK
            val ch = (g xor (e and (f xor g))) and U32_MASK
            val maj = ((a and b) or (c and (a or b))) and U32_MASK
            val t1 = (h + s1 + ch + consts[i] + words[i]) and U32_MASK
            val t2 = (s0 + maj) and U32_MASK
            h = g
            g = f
            f = e
            e = (d + t1) and U32_MASK
            d = c
            c = b
            b = a
            a = (t1 + t2) and U32_MASK
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expandSchedule(words: LongArray, firstWord: Int) {
        for (i in firstWord until 64) {
            val s1 = sigma1(words[i - 2])
            val s0 = sigma0(words[i - 15])
            words[i] = (s1 + words[i - 7] + s0 + words[i - 16]) and U32_MASK
        }
    }

    private fun secGecSha256Init(data: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = (
            ((data[0].toLong() and 0xFFL) shl 16) or
                ((data[1].toLong() and 0xFFL) shl 8) or
                (data[2].toLong() and 0xFFL)
            ) and U32_MASK
        words[15] = (
            ((data[3].toLong() and 0xFFL) shl 24) or
                ((data[4].toLong() and 0xFFL) shl 16) or
                ((data[5].toLong() and 0xFFL) shl 8) or
                (data[6].toLong() and 0xFFL)
            ) and U32_MASK
        for (i in 16 until 30) {
            var v = SHA256_SCHEDULE[i - 16]
            if (i - 2 >= 14) {
                v += if (i == 16) sigma1(words[i - 2]) xor 0x000B92C0L else sigma1(words[i - 2])
            }
            if (i - 7 >= 14) {
                v += words[i - 7]
            }
            if (i - 15 >= 14) {
                v += if (i == 29) sigma0(words[i - 15]) xor 0x059C0B80L else sigma0(words[i - 15])
            }
            words[i] = v and U32_MASK
        }
        words[30] = (
            sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
                SHA256_ADJ - SHA256_K[14]
            ) and U32_MASK
        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return LongArray(8) { idx -> (SHA256_INITIAL[idx] + working[idx]) and U32_MASK }
    }

    private fun secGecSha256Digest(data: ByteArray): ByteArray {
        val length = 57 + data.size
        val padZeros = (((55 - length) % 64) + 64) % 64
        val tailLen = data.size - 7
        val padded = ByteArray(tailLen + 1 + padZeros + 8)
        System.arraycopy(data, 7, padded, 0, tailLen)
        padded[tailLen] = 0x80.toByte()
        val bitLen = length.toLong() * 8L
        val lenOff = padded.size - 8
        for (i in 0..7) {
            padded[lenOff + i] = ((bitLen ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
        var state = secGecSha256Init(data)
        val words = LongArray(64)
        var off = 0
        while (off < padded.size) {
            for (i in 0 until 16) {
                val p = off + i * 4
                words[i] = (
                    ((padded[p].toLong() and 0xFFL) shl 24) or
                        ((padded[p + 1].toLong() and 0xFFL) shl 16) or
                        ((padded[p + 2].toLong() and 0xFFL) shl 8) or
                        (padded[p + 3].toLong() and 0xFFL)
                    ) and U32_MASK
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            state = LongArray(8) { idx -> (state[idx] + working[idx]) and U32_MASK }
            off += 64
        }
        val out = ByteArray(32)
        for (i in 0 until 8) {
            val w = state[i]
            out[i * 4] = ((w ushr 24) and 0xFFL).toByte()
            out[i * 4 + 1] = ((w ushr 16) and 0xFFL).toByte()
            out[i * 4 + 2] = ((w ushr 8) and 0xFFL).toByte()
            out[i * 4 + 3] = (w and 0xFFL).toByte()
        }
        return out
    }

    private fun secGecCs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        var keyA = (
            (digest[0].toLong() and 0xFFL) or
                ((digest[1].toLong() and 0xFFL) shl 8) or
                ((digest[2].toLong() and 0xFFL) shl 16) or
                ((digest[3].toLong() and 0xFFL) shl 24)
            ) or 1L
        var keyB = (
            (digest[4].toLong() and 0xFFL) or
                ((digest[5].toLong() and 0xFFL) shl 8) or
                ((digest[6].toLong() and 0xFFL) shl 16) or
                ((digest[7].toLong() and 0xFFL) shl 24)
            ) or 1L
        keyA = keyA and U32_MASK
        keyB = keyB and U32_MASK
        val f0 = (keyA * 0x82893933L) and U32_MASK
        val f1 = (keyB * 0x82893933L) and U32_MASK

        val rawLen = 1 + data.size
        val pad4 = (4 - (rawLen % 4)) % 4
        val raw = ByteArray(rawLen + pad4)
        System.arraycopy(data, 0, raw, 1, data.size)
        val rawWordsCount = raw.size / 4
        val evenWordsCount = if (rawWordsCount % 2 == 0) rawWordsCount else rawWordsCount + 1
        val totalPairs = CS64_COEFF_A.size + evenWordsCount
        val terms = LongArray(totalPairs)
        val offsets = LongArray(totalPairs)
        for (i in CS64_COEFF_A.indices) {
            terms[i] = (CS64_COEFF_A[i] * if (i % 2 == 0) f0 else f1) and U32_MASK
            offsets[i] = CS64_COEFF_B[i]
        }
        val baseIdx = CS64_COEFF_A.size
        for (i in 0 until evenWordsCount) {
            val w = if (i < rawWordsCount) {
                val p = i * 4
                (
                    (raw[p].toLong() and 0xFFL) or
                        ((raw[p + 1].toLong() and 0xFFL) shl 8) or
                        ((raw[p + 2].toLong() and 0xFFL) shl 16) or
                        ((raw[p + 3].toLong() and 0xFFL) shl 24)
                    ) and U32_MASK
            } else {
                0L
            }
            var term = (w * if (i % 2 == 0) keyA else keyB) and U32_MASK
            var off = (rol16(w) * if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL) and U32_MASK
            if (i == 0) {
                term = (term + 0xF2F90B1AL * f0) and U32_MASK
                off = (off + 0x0B1A0000L) and U32_MASK
            }
            terms[baseIdx + i] = term
            offsets[baseIdx + i] = off
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var i = 0
        while (i < totalPairs) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16((offsets[i] + x) and U32_MASK)
            var q = (t * 0x76F50F34L) and U32_MASK
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and U32_MASK)) and U32_MASK
            t = rol16((offsets[i + 1] + y) and U32_MASK)
            q = (t * 0x1881CE3CL) and U32_MASK
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and U32_MASK
            swapAcc = (swapAcc + swapLast) and U32_MASK

            state = (state * keyA + x) and U32_MASK
            state = (rol16(state) * 0xCF98B111L) and U32_MASK
            state = (rol16(state) * 0x87085B9FL) and U32_MASK
            state = (rol16(state) * 0x12CEB96DL) and U32_MASK
            state = (rol16(state) * 0x257E1D83L) and U32_MASK
            acc = (acc + state) and U32_MASK
            t = (state * keyB + y) and U32_MASK
            t = (rol16(t) * 0xA27416F5L) and U32_MASK
            t = (rol16(t) * 0xD38396FFL) and U32_MASK
            state = (rol16((rol16(t) * 0x7C932B89L) and U32_MASK) * 0xBFA49F69L) and U32_MASK
            acc = (acc + state) and U32_MASK
            i += 2
        }
        return ((swapLast xor state) and U32_MASK) to ((swapAcc xor acc) and U32_MASK)
    }

    private fun toHexUpper(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    private fun rfc1123Timestamp(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun escapeXml(s: String): String = buildString(s.length + 16) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    /** Decodes compressed MP3 bytes to mono Float32 PCM using Android's native [MediaCodec]. */
    private fun decodeMp3ToMonoFloat(context: Context, mp3Bytes: ByteArray): Pair<FloatArray, Int>? {
        val tmpFile = File(context.cacheDir, "dub_tts").apply { mkdirs() }
            .let { File(it, "neural_${tempCounter.getAndIncrement()}.mp3") }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            tmpFile.writeBytes(mp3Bytes)
            extractor.setDataSource(tmpFile.absolutePath)

            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    format = f
                    break
                }
            }
            if (audioTrack < 0 || format == null) return null

            extractor.selectTrack(audioTrack)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream(mp3Bytes.size * 8)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var spinGuard = 0

            while (!outputDone && spinGuard < 4_000) {
                spinGuard++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                }
            }

            val rawPcm = pcmOut.toByteArray()
            if (rawPcm.size < 4) return null
            val totalShorts = rawPcm.size / 2
            val frames = totalShorts / channels
            if (frames <= 0) return null

            val bb = java.nio.ByteBuffer.wrap(rawPcm).order(ByteOrder.LITTLE_ENDIAN)
            val floats = FloatArray(frames)
            val inv = 1f / 32768f
            if (channels == 1) {
                for (i in 0 until frames) {
                    floats[i] = bb.getShort(i * 2).toFloat() * inv
                }
            } else {
                val invCh = inv / channels.toFloat()
                var pos = 0
                for (i in 0 until frames) {
                    var sum = 0
                    for (c in 0 until channels) {
                        sum += bb.getShort(pos).toInt()
                        pos += 2
                    }
                    floats[i] = sum.toFloat() * invCh
                }
            }
            return floats to sampleRate
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { tmpFile.delete() }
        }
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )

    private val SHA256_INITIAL = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L,
    )

    private val SHA256_STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L,
    )

    private val SHA256_SCHEDULE = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L,
    )

    private val SHA256_K = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L,
        0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L,
        0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL,
        0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L,
        0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L,
        0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L,
        0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L,
        0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L,
    )

    private const val SHA256_ADJ = 0xC9DC06A7L

    private val SHA256_BLOCK_K = LongArray(64) { idx ->
        if (idx == 14) SHA256_ADJ else SHA256_K[idx]
    }

    private val CS64_COEFF_A = longArrayOf(
        0xE82E91B1L, 0x44DE24C6L, 0x3BEB65BCL, 0xC89C5933L,
        0x8D1EC211L, 0x314EF5D5L, 0xE92491B1L, 0xF0A5B9D5L,
        0x06064CF3L, 0xDA79FA60L, 0xBED20560L, 0x89F9C9F8L,
        0x35FA38C6L, 0xCB49E3C6L,
    )

    private val CS64_COEFF_B = longArrayOf(
        0xB32700D0L, 0x88DFF51DL, 0x29514038L, 0xB328CBDFL,
        0xD405B4D5L, 0x26E55F3CL, 0x607801C6L, 0x82B2C1FBL,
        0xFA51A3DAL, 0x207CC464L, 0x3C3C74F3L, 0xD2D14B61L,
        0xBB04A2C1L, 0xC5626167L,
    )
}

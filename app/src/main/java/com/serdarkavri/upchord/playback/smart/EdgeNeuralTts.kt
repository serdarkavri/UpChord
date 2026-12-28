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
    private const val SEC_MS_GEC_VERSION = "1-$CHROMIUM_FULL_VERSION"
    private const val WIN_EPOCH_SEC = 11_644_473_600L
    private const val WS_TIMEOUT_MS = 5_500L
    private const val BACKOFF_MS = 60_000L

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val consecutiveFailures = AtomicInteger(0)
    private val backoffUntilMs = AtomicLong(0L)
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
        val mp3Bytes = fetchMp3Bytes(text, voiceName, ratePercent, videoIdForLog)
        if (mp3Bytes == null || mp3Bytes.size < 256) {
            if (consecutiveFailures.incrementAndGet() >= 3) {
                backoffUntilMs.set(System.currentTimeMillis() + BACKOFF_MS)
                TrackLog.w(TAG, "dub: neural TTS backing off 60s, falling back to Android HD", about = videoIdForLog)
            }
            return@withContext null
        }

        consecutiveFailures.set(0)
        decodeMp3ToMonoFloat(context, mp3Bytes)
    }

    private suspend fun fetchMp3Bytes(
        text: String,
        voiceName: String,
        ratePercent: Int,
        videoIdForLog: String?,
    ): ByteArray? {
        val connId = UUID.randomUUID().toString().replace("-", "")
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val muid = UUID.randomUUID().toString().replace("-", "").uppercase(Locale.ROOT)
        val secMsGec = generateSecMsGec()
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION" +
            "&ConnectionId=$connId"

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Cookie", "MUID=$muid")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/$CHROMIUM_FULL_VERSION Safari/537.36 Edg/$CHROMIUM_FULL_VERSION",
            )
            .build()

        val audioOut = ByteArrayOutputStream(32_768)
        val done = CompletableDeferred<Boolean>()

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
                TrackLog.d(TAG, "dub: neural WS failed (${response?.code ?: t.javaClass.simpleName})", about = videoIdForLog)
                done.complete(false)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                done.complete(audioOut.size() > 0)
            }
        })

        val ok = withTimeoutOrNull(WS_TIMEOUT_MS) { done.await() } == true
        if (!ok) {
            runCatching { ws.cancel() }
            return null
        }
        return synchronized(audioOut) { audioOut.toByteArray() }
    }

    /** Computes Microsoft Edge Read Aloud Sec-MS-GEC token (5-minute rounded Windows FILETIME). */
    private fun generateSecMsGec(): String {
        val unixSec = System.currentTimeMillis() / 1000L
        var ticks = unixSec + WIN_EPOCH_SEC
        ticks -= (ticks % 300L)
        val filetimeTicks = ticks * 10_000_000L
        val payload = "$filetimeTicks$TRUSTED_CLIENT_TOKEN"
        val hash = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.US_ASCII))
        return buildString(hash.size * 2) {
            for (b in hash) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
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
}

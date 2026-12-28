package com.serdarkavri.upchord.playback.smart

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.util.Locale

/**
 * 100% offline on-device Neural TTS engine running downloaded Piper VITS ONNX
 * voice packs via ONNX Runtime, producing mono Float32 PCM ready for Rust DSP
 * (`libupchord_dsp.so`: WSOLA timing, broadcast EQ, and stereo ducking mixer).
 */
internal object PiperOnnxTts {

    private const val TAG = "PiperOnnxTts"

    private data class LoadedModel(
        val packId: String,
        val session: OrtSession,
        val sampleRate: Int,
        val noiseScale: Float,
        val lengthScale: Float,
        val noiseW: Float,
        val phonemeIdMap: Map<String, List<Long>>,
    )

    private val mutex = Mutex()
    private var loaded: LoadedModel? = null

    fun releaseIfLoaded(packId: String) {
        val current = loaded
        if (current != null && current.packId == packId) {
            runCatching { current.session.close() }
            loaded = null
        }
    }

    /**
     * Synthesizes [text] offline using an installed Piper ONNX voice pack for
     * [langCode] and [gender], returning `(monoFloatPcm, sampleRate)` or null if
     * no offline pack is installed for that language.
     */
    suspend fun synthesize(
        context: Context,
        text: String,
        langCode: String,
        gender: String,
        ratePercent: Int = 0,
    ): Pair<FloatArray, Int>? = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext null
        val pack = PiperVoiceModels.bestInstalledFor(context, langCode, gender)
            ?: return@withContext null

        mutex.withLock {
            val model = ensureLoaded(context, pack) ?: return@withLock null
            val ids = textToPhonemeIds(text, pack.langCode, model.phonemeIdMap)
            if (ids.size < 3) return@withLock null

            val env = OrtEnvironment.getEnvironment()
            val speedFactor = (1.0f + ratePercent.coerceIn(-10, 20) / 100f)
            val adjustedLengthScale = (model.lengthScale / speedFactor).coerceIn(0.75f, 1.25f)

            var inputTensor: OnnxTensor? = null
            var lengthTensor: OnnxTensor? = null
            var scalesTensor: OnnxTensor? = null
            var result: OrtSession.Result? = null
            try {
                inputTensor = OnnxTensor.createTensor(env, arrayOf(ids))
                lengthTensor = OnnxTensor.createTensor(env, longArrayOf(ids.size.toLong()))
                scalesTensor = OnnxTensor.createTensor(
                    env,
                    floatArrayOf(model.noiseScale, adjustedLengthScale, model.noiseW),
                )
                val inputs = mapOf(
                    "input" to inputTensor,
                    "input_lengths" to lengthTensor,
                    "scales" to scalesTensor,
                )
                result = model.session.run(inputs)
                val pcm = extractAudioSamples(result[0].value) ?: return@withLock null
                if (pcm.isEmpty()) return@withLock null
                pcm to model.sampleRate
            } catch (t: Throwable) {
                Log.w(TAG, "Piper ONNX synthesis failed (${pack.id}): ${t.message}")
                null
            } finally {
                runCatching { result?.close() }
                runCatching { inputTensor?.close() }
                runCatching { lengthTensor?.close() }
                runCatching { scalesTensor?.close() }
            }
        }
    }

    private fun ensureLoaded(context: Context, pack: PiperVoiceModels.VoicePack): LoadedModel? {
        loaded?.let { if (it.packId == pack.id) return it }
        loaded?.let { runCatching { it.session.close() } }
        loaded = null

        val onnx = PiperVoiceModels.onnxFile(context, pack)
        val json = PiperVoiceModels.jsonFile(context, pack)
        if (!onnx.isFile || !json.isFile) return null

        return try {
            val cfg = parseConfig(json)
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            }
            val session = env.createSession(onnx.absolutePath, opts)
            LoadedModel(
                packId = pack.id,
                session = session,
                sampleRate = cfg.sampleRate,
                noiseScale = cfg.noiseScale,
                lengthScale = cfg.lengthScale,
                noiseW = cfg.noiseW,
                phonemeIdMap = cfg.phonemeIdMap,
            ).also { loaded = it }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load Piper ONNX model (${pack.id}): ${t.message}")
            null
        }
    }

    private data class PiperConfig(
        val sampleRate: Int,
        val noiseScale: Float,
        val lengthScale: Float,
        val noiseW: Float,
        val phonemeIdMap: Map<String, List<Long>>,
    )

    private fun parseConfig(file: File): PiperConfig {
        val root = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        val audio = root["audio"] as? JsonObject
        val inference = root["inference"] as? JsonObject
        val sampleRate = audio?.get("sample_rate")?.jsonPrimitive?.intOrNull ?: 22_050
        val noiseScale = inference?.get("noise_scale")?.jsonPrimitive?.floatOrNull ?: 0.667f
        val lengthScale = inference?.get("length_scale")?.jsonPrimitive?.floatOrNull ?: 1.0f
        val noiseW = inference?.get("noise_w")?.jsonPrimitive?.floatOrNull ?: 0.8f

        val mapObj = root["phoneme_id_map"] as? JsonObject
        val map = HashMap<String, List<Long>>(mapObj?.size ?: 128)
        mapObj?.forEach { (k, v) ->
            val arr = (v as? JsonArray)?.mapNotNull { it.jsonPrimitive.longOrNull }
            if (!arr.isNullOrEmpty()) map[k] = arr
        }
        return PiperConfig(sampleRate, noiseScale, lengthScale, noiseW, map)
    }

    private fun extractAudioSamples(raw: Any?): FloatArray? = when (raw) {
        is FloatArray -> raw
        is Array<*> -> {
            var cur: Any? = raw
            while (cur is Array<*> && cur.isNotEmpty()) {
                cur = cur[0]
            }
            cur as? FloatArray
        }
        else -> null
    }

    /**
     * Converts plain text to Piper IPA phoneme IDs using lightweight language-aware
     * phonemization rules (near-exact phonemic IPA for Turkish + clean digraph IPA
     * rules for English, German, Russian, Spanish, and French).
     */
    internal fun textToPhonemeIds(
        text: String,
        langCode: String,
        idMap: Map<String, List<Long>>,
    ): LongArray {
        val pad = idMap["_"] ?: listOf(0L)
        val bos = idMap["^"] ?: listOf(1L)
        val eos = idMap["$"] ?: listOf(2L)
        val space = idMap[" "] ?: listOf(3L)

        val ipa = when (langCode.lowercase(Locale.ROOT)) {
            "tr" -> turkishToIpa(text)
            "ru" -> russianToIpa(text)
            "de" -> germanToIpa(text)
            "es" -> spanishToIpa(text)
            "fr" -> frenchToIpa(text)
            else -> englishToIpa(text)
        }

        val out = ArrayList<Long>(ipa.length * 2 + 8)
        out.addAll(bos)
        out.addAll(pad)

        var i = 0
        while (i < ipa.length) {
            val ch = ipa[i]
            val key = ch.toString()
            val mapped = idMap[key]
            if (mapped != null) {
                out.addAll(mapped)
                out.addAll(pad)
            } else if (ch.isWhitespace()) {
                out.addAll(space)
                out.addAll(pad)
            }
            i++
        }
        out.addAll(eos)
        return out.toLongArray()
    }

    private val TR_FRONT_VOWELS = setOf('e', 'i', 'ö', 'ü')
    private val TR_LOCALE = Locale.forLanguageTag("tr-TR")

    private fun turkishToIpa(raw: String): String {
        val s = raw.lowercase(TR_LOCALE)
        val out = StringBuilder(s.length * 2)
        for (i in s.indices) {
            val c = s[i]
            val prev = s.getOrNull(i - 1)
            val next = s.getOrNull(i + 1)
            val nearFront = (prev in TR_FRONT_VOWELS) || (next in TR_FRONT_VOWELS)
            when (c) {
                'a', 'e', 'i', 'o', 'u', 'b', 'd', 'f', 'h', 'm', 'n', 'p', 's', 't', 'v', 'z' -> out.append(c)
                'ı' -> out.append('ɯ')
                'ö' -> out.append('ø')
                'ü' -> out.append('y')
                'c' -> out.append("dʒ")
                'ç' -> out.append("tʃ")
                'ş' -> out.append('ʃ')
                'j' -> out.append('ʒ')
                'ğ' -> out.append('ː')
                'r' -> out.append('ɾ')
                'y' -> out.append('j')
                'k' -> out.append(if (nearFront) 'c' else 'k')
                'g' -> out.append(if (nearFront) 'ɟ' else 'ɡ')
                'l' -> out.append(if (nearFront) 'l' else 'ɫ')
                '.', ',', '!', '?', ';', ':', ' ' -> out.append(c)
                '-', '–', '—' -> out.append(' ')
            }
        }
        return out.toString()
    }

    private fun englishToIpa(raw: String): String {
        val s = raw.lowercase(Locale.US)
        val out = StringBuilder(s.length * 2)
        var i = 0
        while (i < s.length) {
            val rem = s.substring(i)
            when {
                rem.startsWith("tion") -> { out.append("ʃən"); i += 4 }
                rem.startsWith("ch") -> { out.append("tʃ"); i += 2 }
                rem.startsWith("sh") -> { out.append('ʃ'); i += 2 }
                rem.startsWith("th") -> { out.append('θ'); i += 2 }
                rem.startsWith("ng") -> { out.append('ŋ'); i += 2 }
                rem.startsWith("ph") -> { out.append('f'); i += 2 }
                rem.startsWith("ee") || rem.startsWith("ea") -> { out.append("iː"); i += 2 }
                rem.startsWith("oo") -> { out.append("uː"); i += 2 }
                else -> {
                    val c = s[i]
                    when (c) {
                        'c' -> out.append(if (s.getOrNull(i + 1) in setOf('e', 'i', 'y')) 's' else 'k')
                        'g' -> out.append('ɡ')
                        'j' -> out.append("dʒ")
                        'q' -> out.append('k')
                        'r' -> out.append('ɹ')
                        'x' -> out.append("ks")
                        'y' -> out.append(if (i == 0 || s[i - 1] == ' ') 'j' else 'i')
                        in 'a'..'z', '.', ',', '!', '?', ';', ':', ' ' -> out.append(c)
                        '-', '–', '—' -> out.append(' ')
                    }
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun germanToIpa(raw: String): String {
        val s = raw.lowercase(Locale.GERMAN)
        val out = StringBuilder(s.length * 2)
        var i = 0
        while (i < s.length) {
            val rem = s.substring(i)
            when {
                rem.startsWith("sch") -> { out.append('ʃ'); i += 3 }
                rem.startsWith("ch") -> { out.append('x'); i += 2 }
                rem.startsWith("ei") || rem.startsWith("ai") -> { out.append("aɪ"); i += 2 }
                rem.startsWith("eu") || rem.startsWith("äu") -> { out.append("ɔʏ"); i += 2 }
                rem.startsWith("ie") -> { out.append("iː"); i += 2 }
                else -> {
                    val c = s[i]
                    when (c) {
                        'ä' -> out.append('ɛ')
                        'ö' -> out.append('ø')
                        'ü' -> out.append('y')
                        'ß' -> out.append('s')
                        'j' -> out.append('j')
                        'v' -> out.append('f')
                        'w' -> out.append('v')
                        'z' -> out.append("ts")
                        'g' -> out.append('ɡ')
                        in 'a'..'z', '.', ',', '!', '?', ';', ':', ' ' -> out.append(c)
                        '-', '–', '—' -> out.append(' ')
                    }
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun spanishToIpa(raw: String): String {
        val s = raw.lowercase(Locale.forLanguageTag("es-ES"))
        val out = StringBuilder(s.length * 2)
        var i = 0
        while (i < s.length) {
            val rem = s.substring(i)
            when {
                rem.startsWith("ch") -> { out.append("tʃ"); i += 2 }
                rem.startsWith("ll") -> { out.append('ʝ'); i += 2 }
                rem.startsWith("rr") -> { out.append('r'); i += 2 }
                rem.startsWith("qu") -> { out.append('k'); i += 2 }
                else -> {
                    val c = s[i]
                    when (c) {
                        'á' -> out.append('a')
                        'é' -> out.append('e')
                        'í' -> out.append('i')
                        'ó' -> out.append('o')
                        'ú', 'ü' -> out.append('u')
                        'ñ' -> out.append('ɲ')
                        'j' -> out.append('x')
                        'h' -> Unit
                        'v' -> out.append('b')
                        'g' -> out.append('ɡ')
                        'r' -> out.append('ɾ')
                        in 'a'..'z', '.', ',', '!', '?', ';', ':', ' ' -> out.append(c)
                        '-', '–', '—' -> out.append(' ')
                    }
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun frenchToIpa(raw: String): String {
        val s = raw.lowercase(Locale.FRENCH)
        val out = StringBuilder(s.length * 2)
        var i = 0
        while (i < s.length) {
            val rem = s.substring(i)
            when {
                rem.startsWith("ch") -> { out.append('ʃ'); i += 2 }
                rem.startsWith("ou") -> { out.append('u'); i += 2 }
                rem.startsWith("eu") -> { out.append('ø'); i += 2 }
                rem.startsWith("gn") -> { out.append('ɲ'); i += 2 }
                rem.startsWith("qu") -> { out.append('k'); i += 2 }
                else -> {
                    val c = s[i]
                    when (c) {
                        'é' -> out.append('e')
                        'è', 'ê' -> out.append('ɛ')
                        'à', 'â' -> out.append('a')
                        'ô' -> out.append('o')
                        'ù', 'û', 'u' -> out.append('y')
                        'ç' -> out.append('s')
                        'j' -> out.append('ʒ')
                        'r' -> out.append('ʁ')
                        'g' -> out.append('ɡ')
                        in 'a'..'z', '.', ',', '!', '?', ';', ':', ' ' -> out.append(c)
                        '-', '–', '—' -> out.append(' ')
                    }
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun russianToIpa(raw: String): String {
        val s = raw.lowercase(Locale.forLanguageTag("ru-RU"))
        val out = StringBuilder(s.length * 2)
        for (c in s) {
            when (c) {
                'а' -> out.append('a')
                'б' -> out.append('b')
                'в' -> out.append('v')
                'г' -> out.append('ɡ')
                'д' -> out.append('d')
                'е' -> out.append("je")
                'ё' -> out.append("jo")
                'ж' -> out.append('ʐ')
                'з' -> out.append('z')
                'и' -> out.append('i')
                'й' -> out.append('j')
                'к' -> out.append('k')
                'л' -> out.append('l')
                'м' -> out.append('m')
                'н' -> out.append('n')
                'о' -> out.append('o')
                'п' -> out.append('p')
                'р' -> out.append('r')
                'с' -> out.append('s')
                'т' -> out.append('t')
                'у' -> out.append('u')
                'ф' -> out.append('f')
                'х' -> out.append('x')
                'ц' -> out.append("ts")
                'ч' -> out.append("tɕ")
                'ш' -> out.append('ʂ')
                'щ' -> out.append("ɕː")
                'ы' -> out.append('ɨ')
                'э' -> out.append('e')
                'ю' -> out.append("ju")
                'я' -> out.append("ja")
                'ь' -> out.append('ʲ')
                '.', ',', '!', '?', ';', ':', ' ' -> out.append(c)
                '-', '–', '—' -> out.append(' ')
            }
        }
        return out.toString()
    }
}

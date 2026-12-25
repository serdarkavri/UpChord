package com.serdarkavri.upchord.ui.lockscreen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.serdarkavri.upchord.data.model.artworkAt
import com.serdarkavri.upchord.ui.island.IslandArtwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Lightweight, zero-dependency on-device foreground subject extractor for the
 * Lock Screen Depth Effect (iOS-style clock behind the album cover's subject).
 *
 * Strategy:
 * 1. Load full high-resolution artwork ([PLAYER_ART_PX] = 1200px) via [artworkAt] +
 *    [IslandArtwork.bitmap] so the foreground cutout is razor-sharp and matches
 *    the full-bleed background `AsyncImage` pixel-for-pixel.
 * 2. Run fast border-seeded BFS background segmentation + 2-pass alpha feathering
 *    on a 320px working copy (~8 ms on `Dispatchers.Default`).
 * 3. Bilinearly upsample the smooth alpha mask back onto the full-resolution bitmap
 *    (upper 58% band only) so hair/edges stay crisp at native phone resolution.
 */
private val MZSTATIC_SIZE_REGEX = Regex("""/\d+x\d+(bb\.[a-zA-Z0-9]+)$""")

/**
 * Full-bleed 9:20 lock screens crop a square cover vertically, so a 1200px cover still
 * upscales ~2x on 1080x2400 displays. Request 2400px master artwork (native 1:1 height)
 * across Google/YouTube Music, YouTube thumbnails (`maxresdefault`), and Apple Music CDN.
 */
internal fun lockScreenFullResArtworkUrl(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val upgraded = url.artworkAt(2400) ?: url
    return if (upgraded.contains("mzstatic.com", ignoreCase = true)) {
        upgraded.replace(MZSTATIC_SIZE_REGEX, "/2400x2400\$1")
    } else {
        upgraded
    }
}

internal object LockScreenDepthEffect {
    private const val MAX_CACHE = 6
    private const val MASK_MAX_DIM = 320
    private const val CUTOUT_DECODE_PX = 1600

    private data class CacheEntry(val cutout: ImageBitmap?)

    data class ClockBandAnalysis(
        val luminance: Float = 0.15f,
        val isBrightTop: Boolean = false,
        val adaptiveColor: Color = Color.White,
        val haloColor: Color = Color(0x9E000000),
    )

    private val analysisCache = object : LinkedHashMap<String, ClockBandAnalysis>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ClockBandAnalysis>?): Boolean {
            return size > 16
        }
    }

    /**
     * Analyzes the visible center-top clock band (x = 24%..76%, y = 3%..26%) of the
     * cropped album cover to derive a high-contrast artwork-harmonized clock color
     * and opposing readability halo.
     */
    suspend fun analyzeClockBand(context: Context, artworkUrl: String?): ClockBandAnalysis {
        if (artworkUrl.isNullOrBlank()) return ClockBandAnalysis()
        synchronized(analysisCache) {
            analysisCache[artworkUrl]?.let { return it }
        }
        val bmp = IslandArtwork.bitmap(context, artworkUrl, 96) ?: return ClockBandAnalysis()
        val result = withContext(Dispatchers.Default) {
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) return@withContext ClockBandAnalysis()
            val y0 = (h * 0.03f).roundToInt().coerceIn(0, h - 1)
            val y1 = (h * 0.26f).roundToInt().coerceIn(y0 + 1, h)
            val x0 = (w * 0.24f).roundToInt().coerceIn(0, w - 1)
            val x1 = (w * 0.76f).roundToInt().coerceIn(x0 + 1, w)
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            var lumSum = 0.0
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var brightPx = 0
            var count = 0
            for (y in y0 until y1) {
                val row = y * w
                for (x in x0 until x1) {
                    val c = pixels[row + x]
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    rSum += r
                    gSum += g
                    bSum += b
                    val lum = 0.2126 * (r / 255.0) + 0.7152 * (g / 255.0) + 0.0722 * (b / 255.0)
                    lumSum += lum
                    if (lum >= 0.62) brightPx++
                    count++
                }
            }
            if (count == 0) return@withContext ClockBandAnalysis()
            val avgLum = (lumSum / count).toFloat().coerceIn(0f, 1f)
            val brightRatio = brightPx.toFloat() / count.toFloat()
            val isBrightTop = avgLum >= 0.44f || brightRatio >= 0.34f

            val avgR = (rSum / count).toInt().coerceIn(0, 255)
            val avgG = (gSum / count).toInt().coerceIn(0, 255)
            val avgB = (bSum / count).toInt().coerceIn(0, 255)
            val hsv = FloatArray(3)
            AndroidColor.RGBToHSV(avgR, avgG, avgB, hsv)
            val complementaryHue = (hsv[0] + 180f) % 360f

            val adaptiveColor = if (isBrightTop) {
                // Rich deep artwork-complementary ink (e.g., deep midnight navy on orange/white covers)
                val targetSat = if (hsv[1] > 0.18f) 0.52f else 0.14f
                Color(AndroidColor.HSVToColor(floatArrayOf(complementaryHue, targetSat, 0.14f)))
            } else {
                // Luminous artwork-tinted pastel ivory on dark covers
                val targetSat = if (hsv[1] > 0.18f) 0.18f else 0.04f
                Color(AndroidColor.HSVToColor(floatArrayOf(hsv[0], targetSat, 0.99f)))
            }
            val haloColor = if (isBrightTop) {
                Color.White.copy(alpha = 0.76f)
            } else {
                Color.Black.copy(alpha = 0.64f)
            }

            ClockBandAnalysis(
                luminance = avgLum,
                isBrightTop = isBrightTop,
                adaptiveColor = adaptiveColor,
                haloColor = haloColor,
            )
        }
        synchronized(analysisCache) {
            analysisCache[artworkUrl] = result
        }
        return result
    }

    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE
        }
    }

    suspend fun extractForeground(context: Context, artworkUrl: String?): ImageBitmap? {
        if (artworkUrl.isNullOrBlank()) return null
        val highResUrl = lockScreenFullResArtworkUrl(artworkUrl) ?: artworkUrl
        synchronized(cache) {
            cache[highResUrl]?.let { return it.cutout }
        }
        val source = IslandArtwork.bitmap(context, highResUrl, CUTOUT_DECODE_PX) ?: return null
        val cutout = withContext(Dispatchers.Default) {
            runCatching { computeCutout(source) }.getOrNull()
        }
        synchronized(cache) {
            cache[highResUrl] = CacheEntry(cutout)
        }
        return cutout
    }

    private fun computeCutout(fullSource: Bitmap): ImageBitmap? {
        val fw = fullSource.width
        val fh = fullSource.height
        if (fw < 32 || fh < 32) return null

        // Downscale for fast BFS segmentation
        val longest = max(fw, fh)
        val working: Bitmap
        val shouldRecycleWorking: Boolean
        if (longest > MASK_MAX_DIM) {
            val scale = MASK_MAX_DIM.toFloat() / longest.toFloat()
            val mw = (fw * scale).roundToInt().coerceAtLeast(32)
            val mh = (fh * scale).roundToInt().coerceAtLeast(32)
            working = Bitmap.createScaledBitmap(fullSource, mw, mh, true)
            shouldRecycleWorking = working !== fullSource
        } else {
            working = fullSource
            shouldRecycleWorking = false
        }

        val w = working.width
        val h = working.height
        val pixels = IntArray(w * h)
        working.getPixels(pixels, 0, w, 0, 0, w, h)
        if (shouldRecycleWorking) {
            working.recycle()
        }

        val upperBandH = (h * 0.56f).roundToInt().coerceIn(16, h)
        val seedBandH = (h * 0.44f).roundToInt().coerceIn(12, upperBandH)

        // 1. Estimate 3 background reference colors (top-left, top-center, top-right)
        val bgLeft = averageRegionColor(pixels, w, 0, min(w / 4, w), 0, min(6, h))
        val bgCenter = averageRegionColor(pixels, w, w / 3, min((w * 2) / 3, w), 0, min(6, h))
        val bgRight = averageRegionColor(pixels, w, (w * 3) / 4, w, 0, min(6, h))
        val bgR = intArrayOf(red(bgLeft), red(bgCenter), red(bgRight))
        val bgG = intArrayOf(green(bgLeft), green(bgCenter), green(bgRight))
        val bgB = intArrayOf(blue(bgLeft), blue(bgCenter), blue(bgRight))

        // 2. Iterative BFS flood-fill from top & upper-side borders
        val visited = BooleanArray(w * h)
        val isBg = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var head = 0
        var tail = 0

        fun tryEnqueueSeed(idx: Int) {
            if (visited[idx]) return
            val c = pixels[idx]
            val d = minColorDist(c, bgR, bgG, bgB)
            if (d <= 62f) {
                visited[idx] = true
                isBg[idx] = true
                queue[tail++] = idx
            }
        }

        for (x in 0 until w) {
            tryEnqueueSeed(x)
            if (h > 1) tryEnqueueSeed(w + x)
        }
        for (y in 0 until seedBandH) {
            tryEnqueueSeed(y * w)
            tryEnqueueSeed(y * w + (w - 1))
        }

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % w
            val cy = cur / w
            val curColor = pixels[cur]

            if (cx > 0) {
                val n = cur - 1
                if (!visited[n] && isBackgroundNeighbor(pixels[n], curColor, bgR, bgG, bgB)) {
                    visited[n] = true
                    isBg[n] = true
                    queue[tail++] = n
                }
            }
            if (cx + 1 < w) {
                val n = cur + 1
                if (!visited[n] && isBackgroundNeighbor(pixels[n], curColor, bgR, bgG, bgB)) {
                    visited[n] = true
                    isBg[n] = true
                    queue[tail++] = n
                }
            }
            if (cy > 0) {
                val n = cur - w
                if (!visited[n] && isBackgroundNeighbor(pixels[n], curColor, bgR, bgG, bgB)) {
                    visited[n] = true
                    isBg[n] = true
                    queue[tail++] = n
                }
            }
            if (cy + 1 < upperBandH) {
                val n = cur + w
                if (!visited[n] && isBackgroundNeighbor(pixels[n], curColor, bgR, bgG, bgB)) {
                    visited[n] = true
                    isBg[n] = true
                    queue[tail++] = n
                }
            }
        }

        // 3. Safety check: foreground ratio in the clock band (y = 6%..38%)
        val clockTop = (h * 0.06f).roundToInt().coerceIn(0, h - 1)
        val clockBottom = (h * 0.38f).roundToInt().coerceIn(clockTop + 1, h)
        val clockLeft = (w * 0.12f).roundToInt().coerceIn(0, w - 1)
        val clockRight = (w * 0.88f).roundToInt().coerceIn(clockLeft + 1, w)
        var fgCount = 0
        var totalClockPx = 0
        for (y in clockTop until clockBottom) {
            val row = y * w
            for (x in clockLeft until clockRight) {
                totalClockPx++
                if (!isBg[row + x]) fgCount++
            }
        }
        val fgRatio = if (totalClockPx > 0) fgCount.toFloat() / totalClockPx.toFloat() else 0f
        if (fgRatio < 0.04f || fgRatio > 0.44f) {
            return null
        }

        // Guard against top-edge title banners (e.g. big typography across y = 0%..16%)
        // that would cover the clock digits instead of a portrait rising from below.
        val crownBottom = (h * 0.16f).roundToInt().coerceIn(2, h)
        val crownLeft = (w * 0.22f).roundToInt().coerceIn(0, w - 1)
        val crownRight = (w * 0.78f).roundToInt().coerceIn(crownLeft + 1, w)
        var crownFg = 0
        var crownTotal = 0
        for (y in 0 until crownBottom) {
            val row = y * w
            for (x in crownLeft until crownRight) {
                crownTotal++
                if (!isBg[row + x]) crownFg++
            }
        }
        val crownFgRatio = if (crownTotal > 0) crownFg.toFloat() / crownTotal.toFloat() else 0f
        if (crownFgRatio > 0.16f) {
            return null
        }

        // 4. Build low-res alpha mask with smooth bottom feathering (42%..56% height)
        val featherStart = (h * 0.42f).roundToInt()
        val featherEnd = upperBandH.coerceAtLeast(featherStart + 1)
        val featherSpan = (featherEnd - featherStart).toFloat()

        val alpha = IntArray(w * h)
        for (y in 0 until upperBandH) {
            val row = y * w
            val verticalFade = if (y <= featherStart) {
                1f
            } else {
                ((featherEnd - y).toFloat() / featherSpan).coerceIn(0f, 1f)
            }
            val baseA = (255f * verticalFade).roundToInt()
            for (x in 0 until w) {
                val idx = row + x
                alpha[idx] = if (isBg[idx]) 0 else baseA
            }
        }

        // 5. Two-pass separable 3-tap box blur on the alpha channel for soft hair/subject edges
        val temp = IntArray(w * h)
        repeat(2) {
            for (y in 0 until upperBandH) {
                val row = y * w
                for (x in 0 until w) {
                    val left = if (x > 0) alpha[row + x - 1] else alpha[row + x]
                    val mid = alpha[row + x]
                    val right = if (x + 1 < w) alpha[row + x + 1] else alpha[row + x]
                    temp[row + x] = (left + mid * 2 + right) shr 2
                }
            }
            for (y in 0 until upperBandH) {
                val row = y * w
                val upRow = if (y > 0) (y - 1) * w else row
                val downRow = if (y + 1 < upperBandH) (y + 1) * w else row
                for (x in 0 until w) {
                    alpha[row + x] = (temp[upRow + x] + temp[row + x] * 2 + temp[downRow + x]) shr 2
                }
            }
        }

        // 6. Apply bilinearly upsampled alpha mask directly onto the FULL-RESOLUTION artwork
        val fullUpperH = (fh * 0.58f).roundToInt().coerceIn(1, fh)
        val fullPixels = IntArray(fw * fullUpperH)
        fullSource.getPixels(fullPixels, 0, fw, 0, 0, fw, fullUpperH)

        val scaleX = (w - 1).toFloat() / (fw - 1).coerceAtLeast(1).toFloat()
        val scaleY = (h - 1).toFloat() / (fh - 1).coerceAtLeast(1).toFloat()

        for (y in 0 until fullUpperH) {
            val fy = y * scaleY
            val y0 = fy.toInt().coerceIn(0, h - 1)
            val y1 = (y0 + 1).coerceAtMost(h - 1)
            val dy = fy - y0
            val invDy = 1f - dy
            val mRow0 = y0 * w
            val mRow1 = y1 * w
            val fRow = y * fw
            for (x in 0 until fw) {
                val fx = x * scaleX
                val x0 = fx.toInt().coerceIn(0, w - 1)
                val x1 = (x0 + 1).coerceAtMost(w - 1)
                val dx = fx - x0
                val invDx = 1f - dx

                val a00 = alpha[mRow0 + x0]
                val a10 = alpha[mRow0 + x1]
                val a01 = alpha[mRow1 + x0]
                val a11 = alpha[mRow1 + x1]
                val a = (
                    (a00 * invDx + a10 * dx) * invDy +
                        (a01 * invDx + a11 * dx) * dy
                    ).roundToInt().coerceIn(0, 255)

                val idx = fRow + x
                fullPixels[idx] = if (a <= 4) 0 else ((a shl 24) or (fullPixels[idx] and 0x00FFFFFF))
            }
        }

        val result = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        result.setPixels(fullPixels, 0, fw, 0, 0, fw, fullUpperH)
        return result.asImageBitmap()
    }

    private fun isBackgroundNeighbor(
        candidate: Int,
        parent: Int,
        bgR: IntArray,
        bgG: IntArray,
        bgB: IntArray,
    ): Boolean {
        val distToBg = minColorDist(candidate, bgR, bgG, bgB)
        if (distToBg <= 46f) return true
        if (distToBg <= 74f && colorDist(candidate, parent) <= 22f) return true
        return false
    }

    private fun averageRegionColor(
        pixels: IntArray,
        w: Int,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
    ): Int {
        var sr = 0L
        var sg = 0L
        var sb = 0L
        var count = 0L
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                val c = pixels[row + x]
                sr += red(c)
                sg += green(c)
                sb += blue(c)
                count++
            }
        }
        if (count == 0L) return 0xFF000000.toInt()
        return (0xFF shl 24) or
            (((sr / count).toInt() and 0xFF) shl 16) or
            (((sg / count).toInt() and 0xFF) shl 8) or
            ((sb / count).toInt() and 0xFF)
    }

    private fun minColorDist(c: Int, bgR: IntArray, bgG: IntArray, bgB: IntArray): Float {
        val r = red(c)
        val g = green(c)
        val b = blue(c)
        var best = Float.MAX_VALUE
        for (i in 0..2) {
            val dr = (r - bgR[i]).toFloat()
            val dg = (g - bgG[i]).toFloat()
            val db = (b - bgB[i]).toFloat()
            val d = sqrt(0.30f * dr * dr + 0.59f * dg * dg + 0.11f * db * db)
            if (d < best) best = d
        }
        return best
    }

    private fun colorDist(c1: Int, c2: Int): Float {
        val dr = abs(red(c1) - red(c2)).toFloat()
        val dg = abs(green(c1) - green(c2)).toFloat()
        val db = abs(blue(c1) - blue(c2)).toFloat()
        return sqrt(0.30f * dr * dr + 0.59f * dg * dg + 0.11f * db * db)
    }

    private fun red(c: Int): Int = (c ushr 16) and 0xFF
    private fun green(c: Int): Int = (c ushr 8) and 0xFF
    private fun blue(c: Int): Int = c and 0xFF
}

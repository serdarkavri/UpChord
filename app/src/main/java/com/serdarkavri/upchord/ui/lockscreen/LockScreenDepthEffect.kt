package com.serdarkavri.upchord.ui.lockscreen

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.serdarkavri.upchord.ui.island.IslandArtwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Lightweight, zero-dependency on-device foreground subject extractor for the
 * Lock Screen Depth Effect (iOS-style clock behind the album cover's subject).
 *
 * Strategy:
 * 1. Load a 384px software bitmap via [IslandArtwork.bitmap] (preserving aspect ratio
 *    so `ContentScale.Crop` matches the full-bleed background `AsyncImage` pixel-for-pixel).
 * 2. Sample background color clusters along the top and upper-side borders.
 * 3. Run an allocation-free iterative BFS flood-fill from those borders to separate
 *    connected background pixels while keeping interior subject details intact.
 * 4. Validate foreground coverage in the clock band (4%..80%) so flat or overly busy
 *    covers cleanly fall back to `null` instead of obscuring the clock.
 * 5. Feather the lower boundary smoothly and apply 2-pass separable 3x3 alpha smoothing.
 */
internal object LockScreenDepthEffect {
    private const val MAX_CACHE = 8
    private const val SAMPLE_SIZE_PX = 384

    private data class CacheEntry(val cutout: ImageBitmap?)

    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE
        }
    }

    suspend fun extractForeground(context: Context, artworkUrl: String?): ImageBitmap? {
        if (artworkUrl.isNullOrBlank()) return null
        synchronized(cache) {
            cache[artworkUrl]?.let { return it.cutout }
        }
        val source = IslandArtwork.bitmap(context, artworkUrl, SAMPLE_SIZE_PX) ?: return null
        val cutout = withContext(Dispatchers.Default) {
            runCatching { computeCutout(source) }.getOrNull()
        }
        synchronized(cache) {
            cache[artworkUrl] = CacheEntry(cutout)
        }
        return cutout
    }

    private fun computeCutout(source: Bitmap): ImageBitmap? {
        val w = source.width
        val h = source.height
        if (w < 32 || h < 32) return null

        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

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

        // Top edge seeds
        for (x in 0 until w) {
            tryEnqueueSeed(x)
            if (h > 1) tryEnqueueSeed(w + x)
        }
        // Upper left & right edge seeds
        for (y in 0 until seedBandH) {
            tryEnqueueSeed(y * w)
            tryEnqueueSeed(y * w + (w - 1))
        }

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % w
            val cy = cur / w
            val curColor = pixels[cur]

            // 4-connected neighbors within upper region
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
        if (fgRatio < 0.04f || fgRatio > 0.80f) {
            return null
        }

        // 4. Build initial alpha mask with smooth bottom feathering (42%..56% height)
        val featherStart = (h * 0.42f).roundToInt()
        val featherEnd = upperBandH.coerceAtLeast(featherStart + 1)
        val featherSpan = (featherEnd - featherStart).toFloat()

        var alpha = IntArray(w * h)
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
            // Horizontal pass
            for (y in 0 until upperBandH) {
                val row = y * w
                for (x in 0 until w) {
                    val left = if (x > 0) alpha[row + x - 1] else alpha[row + x]
                    val mid = alpha[row + x]
                    val right = if (x + 1 < w) alpha[row + x + 1] else alpha[row + x]
                    temp[row + x] = (left + mid * 2 + right) shr 2
                }
            }
            // Vertical pass
            for (y in 0 until upperBandH) {
                val row = y * w
                val upRow = if (y > 0) (y - 1) * w else row
                val downRow = if (y + 1 < upperBandH) (y + 1) * w else row
                for (x in 0 until w) {
                    alpha[row + x] = (temp[upRow + x] + temp[row + x] * 2 + temp[downRow + x]) shr 2
                }
            }
        }

        // 6. Compose final ARGB_8888 cutout bitmap
        val out = IntArray(w * h)
        for (i in 0 until w * h) {
            val a = alpha[i]
            out[i] = if (a <= 4) 0 else ((a shl 24) or (pixels[i] and 0x00FFFFFF))
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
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
            // Perceptually weighted Euclidean distance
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

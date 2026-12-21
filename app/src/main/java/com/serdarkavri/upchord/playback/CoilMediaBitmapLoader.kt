package com.serdarkavri.upchord.playback

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.ListenableFuture
import com.serdarkavri.upchord.data.model.NOTIFICATION_ART_PX
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.future
import kotlin.math.min

/**
 * Coil-backed [BitmapLoader] for Media3's [androidx.media3.session.MediaSession].
 *
 * Supplies square-cropped software album art directly from Coil's memory/disk
 * cache (with OkHttp headers and WebP/AVIF support) so OEM General System
 * Dynamic Islands (One UI Now Bar, HyperOS, OriginOS, OxygenOS, Magic Capsule)
 * and the media notification reliably display the album cover instead of
 * falling back to the app logo.
 */
@UnstableApi
internal class CoilMediaBitmapLoader(
    private val context: Context,
    private val scope: CoroutineScope,
) : BitmapLoader {
    private val fallback = DataSourceBitmapLoader(context)

    override fun supportsMimeType(mimeType: String): Boolean = fallback.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = fallback.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = scope.future(Dispatchers.IO) {
        val loaded = loadViaCoil(uri)
        if (loaded != null) {
            return@future ensureSquareSoftwareBitmap(loaded)
        }
        val fallbackBitmap = fallback.loadBitmap(uri).get()
        ensureSquareSoftwareBitmap(fallbackBitmap)
    }

    private suspend fun loadViaCoil(uri: Uri): Bitmap? = runCatching {
        val request = ImageRequest.Builder(context)
            .data(uri)
            .size(NOTIFICATION_ART_PX)
            .allowHardware(false)
            .build()
        (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
    }.getOrNull()

    private fun ensureSquareSoftwareBitmap(source: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        val side = min(width, height)
        if (side <= 0) return source
        val cropped = if (width != height) {
            val left = (width - side) / 2
            val top = (height - side) / 2
            Bitmap.createBitmap(source, left, top, side, side)
        } else {
            source
        }
        val needsCopy = cropped === source || cropped.config != Bitmap.Config.ARGB_8888
        return if (needsCopy) {
            cropped.copy(Bitmap.Config.ARGB_8888, false) ?: cropped
        } else {
            cropped
        }
    }
}

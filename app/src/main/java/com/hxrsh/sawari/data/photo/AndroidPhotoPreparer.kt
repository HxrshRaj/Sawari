package com.hxrsh.sawari.data.photo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import com.hxrsh.sawari.domain.AppError
import com.hxrsh.sawari.domain.AppResult
import com.hxrsh.sawari.domain.model.PhotoCheck
import com.hxrsh.sawari.domain.model.PreparedPhoto
import com.hxrsh.sawari.domain.repository.PhotoPreparer
import com.hxrsh.sawari.imgproc.BlurDetector
import com.hxrsh.sawari.imgproc.NativeImageOps
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

/**
 * Decode a picked photo without loading the full camera resolution (power-of-two subsampling in the decoder), scale
 * it to at most [MAX_EDGE] px with the native resize, run the native blur check, and re-encode it as JPEG for upload.
 */
@Singleton
class AndroidPhotoPreparer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val detector: BlurDetector,
) : PhotoPreparer {

    override suspend fun prepare(source: String): AppResult<PreparedPhoto> = withContext(Dispatchers.Default) {
        try {
            val decoded = decode(Uri.parse(source)) ?: return@withContext unreadable()
            val bitmap = fitWithin(decoded, MAX_EDGE)
            try {
                val r = detector.check(bitmap)
                val jpeg = ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    out.toByteArray()
                }
                AppResult.Success(
                    PreparedPhoto(jpeg, bitmap.width, bitmap.height, PhotoCheck(r.score, r.isBlurry, detector.threshold, r.engine.name, r.elapsedMs)),
                )
            } finally {
                bitmap.recycle()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // IOException, SecurityException (revoked URI grant), IllegalArgumentException
            unreadable()
        } catch (e: OutOfMemoryError) {
            unreadable()
        }
    }

    private fun unreadable() = AppResult.Failure(AppError.Validation("Couldn't read that photo. Try another one."))

    private fun decode(uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ImageDecoder also applies the EXIF rotation.
            val src = ImageDecoder.createSource(context.contentResolver, uri)
            return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // hardware bitmaps cannot be read by native code
                decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height))
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    /** Largest power of two that still leaves the longer side at least [MAX_EDGE]. */
    private fun sampleSize(width: Int, height: Int): Int {
        var s = 1
        while (max(width, height) / (s * 2) >= MAX_EDGE) s *= 2
        return s
    }

    private fun fitWithin(src: Bitmap, maxEdge: Int): Bitmap {
        val longer = max(src.width, src.height)
        if (longer <= maxEdge) return src
        val w = max(1, (src.width.toLong() * maxEdge / longer).toInt())
        val h = max(1, (src.height.toLong() * maxEdge / longer).toInt())
        val argb = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        val scaled = if (NativeImageOps.isAvailable) NativeImageOps.resize(argb, w, h) else Bitmap.createScaledBitmap(argb, w, h, true)
        if (argb !== src) argb.recycle()
        src.recycle()
        return scaled
    }

    companion object {
        const val MAX_EDGE = 1600
        const val JPEG_QUALITY = 85
    }
}

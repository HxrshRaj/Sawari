package com.hxrsh.sawari.imgproc

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * The C++ kernels (`libsawari_imgproc.so`) behind a Kotlin API.
 *
 * Bitmaps must be [Bitmap.Config.ARGB_8888]; native code locks their pixels with `AndroidBitmap_lockPixels` for the
 * duration of the call and always unlocks them. Gray images live in direct ByteBuffers ([GrayImage]) and are written
 * in place. Arguments are checked here first (clear Kotlin exceptions) and again in C++ (never trust the caller).
 */
object NativeImageOps {

    /** False if the .so could not be loaded (unsupported ABI, stripped APK): callers fall back to [KotlinImageOps]. */
    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("sawari_imgproc")
            true
        } catch (e: UnsatisfiedLinkError) {
            false
        }
    }

    fun resize(src: Bitmap, width: Int, height: Int): Bitmap {
        require(width > 0 && height > 0) { "width and height must be positive" }
        val dst = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        resizeInto(src, dst)
        return dst
    }

    fun resizeInto(src: Bitmap, dst: Bitmap) {
        checkBitmap(src, "src")
        checkBitmap(dst, "dst")
        require(dst.isMutable) { "dst must be mutable" }
        require(src !== dst) { "src and dst must be different bitmaps" }
        nativeResize(src, dst)
    }

    fun grayscale(src: Bitmap): GrayImage = GrayImage.allocate(src.width, src.height).also { grayscaleInto(src, it) }

    fun grayscaleInto(src: Bitmap, dst: GrayImage) {
        checkBitmap(src, "src")
        require(dst.width == src.width && dst.height == src.height) { "dst size must match src" }
        nativeGrayscale(src, dst.buffer)
    }

    fun gaussianBlur(src: GrayImage, sigma: Float): GrayImage =
        GrayImage.allocate(src.width, src.height).also { gaussianBlurInto(src, it, sigma) }

    fun gaussianBlurInto(src: GrayImage, dst: GrayImage, sigma: Float) {
        require(sigma > 0f && sigma <= KotlinImageOps.MAX_SIGMA) { "sigma must be in (0, ${KotlinImageOps.MAX_SIGMA}]" }
        checkPair(src, dst)
        nativeGaussianBlur(src.buffer, dst.buffer, src.width, src.height, sigma)
    }

    fun sobel(src: GrayImage): GrayImage = GrayImage.allocate(src.width, src.height).also { sobelInto(src, it) }

    fun sobelInto(src: GrayImage, dst: GrayImage) {
        checkPair(src, dst)
        nativeSobel(src.buffer, dst.buffer, src.width, src.height)
    }

    fun laplacianVariance(src: GrayImage): Double {
        ensureLoaded()
        require(src.width >= 3 && src.height >= 3) { "need at least a 3x3 image" }
        return nativeLaplacianVariance(src.buffer, src.width, src.height)
    }

    /** Resize to the working size, grayscale and variance of the Laplacian, in one native call. */
    fun blurScore(src: Bitmap, workSize: Int): Double {
        checkBitmap(src, "bitmap")
        return nativeBlurScore(src, workSize)
    }

    private fun checkBitmap(b: Bitmap, name: String) {
        ensureLoaded()
        require(!b.isRecycled) { "$name is recycled" }
        require(b.config == Bitmap.Config.ARGB_8888) { "$name must be ARGB_8888, was ${b.config}" }
    }

    private fun checkPair(src: GrayImage, dst: GrayImage) {
        ensureLoaded()
        require(src.width == dst.width && src.height == dst.height) { "dst size must match src" }
        require(src.buffer !== dst.buffer) { "src and dst must be different buffers" }
    }

    private fun ensureLoaded() = check(isAvailable) { "libsawari_imgproc.so is not available on this device" }

    @JvmStatic private external fun nativeResize(src: Bitmap, dst: Bitmap)
    @JvmStatic private external fun nativeGrayscale(src: Bitmap, dst: ByteBuffer)
    @JvmStatic private external fun nativeGaussianBlur(src: ByteBuffer, dst: ByteBuffer, width: Int, height: Int, sigma: Float)
    @JvmStatic private external fun nativeSobel(src: ByteBuffer, dst: ByteBuffer, width: Int, height: Int)
    @JvmStatic private external fun nativeLaplacianVariance(src: ByteBuffer, width: Int, height: Int): Double
    @JvmStatic private external fun nativeBlurScore(src: Bitmap, workSize: Int): Double

    /** Test hook: calls the JNI layer without the Kotlin-side checks, to prove the C++ side rejects bad input too. */
    internal object Unchecked {
        fun gaussianBlur(src: ByteBuffer, dst: ByteBuffer, width: Int, height: Int, sigma: Float) {
            ensureLoaded(); nativeGaussianBlur(src, dst, width, height, sigma)
        }
        fun laplacianVariance(src: ByteBuffer, width: Int, height: Int): Double {
            ensureLoaded(); return nativeLaplacianVariance(src, width, height)
        }
        fun blurScore(src: Bitmap, workSize: Int): Double {
            ensureLoaded(); return nativeBlurScore(src, workSize)
        }
        fun grayscale(src: Bitmap, dst: ByteBuffer) {
            ensureLoaded(); nativeGrayscale(src, dst)
        }
    }
}

package com.hxrsh.sawari.imgproc

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * Runs on a device/emulator: the C++ kernels (through JNI) and the Kotlin kernels must produce identical bytes, and
 * identical doubles for the blur score, on many random and photo-like images of awkward sizes.
 */
@RunWith(AndroidJUnit4::class)
class NativeVsKotlinTest {

    companion object {
        @BeforeClass @JvmStatic fun loads() = assertTrue("native library failed to load", NativeImageOps.isAvailable)

        private val SIZES = listOf(1 to 1, 2 to 3, 3 to 3, 17 to 13, 64 to 1, 1 to 64, 333 to 211, 640 to 480)

        fun bitmapOf(px: IntArray, w: Int, h: Int): Bitmap =
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, w, 0, 0, w, h) }

        /** Opaque random pixels: ARGB_8888 memory is premultiplied, so only opaque pixels round-trip exactly. */
        fun randomOpaque(w: Int, h: Int, rnd: Random) = IntArray(w * h) { (0xFF shl 24) or rnd.nextInt(1 shl 24) }

        fun pixelsOf(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    }

    @Test fun grayscaleMatches() {
        val rnd = Random(1)
        for ((w, h) in SIZES) {
            val px = randomOpaque(w, h, rnd)
            val native = NativeImageOps.grayscale(bitmapOf(px, w, h)).toByteArray()
            assertArrayEquals("$w x $h", KotlinImageOps.grayscale(px, w, h), native)
        }
    }

    @Test fun resizeMatches() {
        val rnd = Random(2)
        val targets = listOf(1 to 1, 5 to 3, 100 to 75, 1024 to 768, 7 to 300)
        for ((w, h) in SIZES) for ((dw, dh) in targets) {
            val px = randomOpaque(w, h, rnd)
            val native = pixelsOf(NativeImageOps.resize(bitmapOf(px, w, h), dw, dh))
            assertArrayEquals("$w x $h -> $dw x $dh", KotlinImageOps.resizeBilinear(px, w, h, dw, dh), native)
        }
    }

    @Test fun gaussianMatches() {
        val rnd = Random(3)
        for ((w, h) in SIZES) for (sigma in listOf(0.5f, 1f, 1.5f, 3f, 10f)) {
            val g = ByteArray(w * h).also { rnd.nextBytes(it) }
            val native = NativeImageOps.gaussianBlur(GrayImage.of(g, w, h), sigma).toByteArray()
            assertArrayEquals("$w x $h sigma $sigma", KotlinImageOps.gaussianBlur(g, w, h, sigma), native)
        }
    }

    @Test fun sobelMatches() {
        val rnd = Random(4)
        for ((w, h) in SIZES) {
            val g = ByteArray(w * h).also { rnd.nextBytes(it) }
            assertArrayEquals("$w x $h", KotlinImageOps.sobel(g, w, h), NativeImageOps.sobel(GrayImage.of(g, w, h)).toByteArray())
        }
    }

    @Test fun laplacianVarianceMatchesExactly() {
        val rnd = Random(5)
        for ((w, h) in SIZES.filter { it.first >= 3 && it.second >= 3 }) {
            val g = ByteArray(w * h).also { rnd.nextBytes(it) }
            assertEquals("$w x $h", KotlinImageOps.laplacianVariance(g, w, h), NativeImageOps.laplacianVariance(GrayImage.of(g, w, h)), 0.0)
        }
    }

    @Test fun blurScoreMatchesExactlyOnPhotoLikeScenes() {
        for ((w, h, work) in listOf(Triple(640, 480, 1024), Triple(1280, 960, 1024), Triple(1200, 1600, 512), Triple(333, 211, 100))) {
            val px = Scenes.argb(w, h, seed = w + h)
            val bmp = bitmapOf(px, w, h)
            val native = NativeImageOps.blurScore(bmp, work)
            val kotlin = KotlinImageOps.blurScore(px, w, h, work)
            assertEquals("$w x $h @ $work", kotlin, native, 0.0)
            val viaDetector = BlurDetector(workSize = work, engine = BlurDetector.Engine.KOTLIN).check(bmp).score
            assertEquals(kotlin, viaDetector, 0.0)
        }
    }

    @Test fun blurDetectorFlagsBlurredScenes() {
        val (w, h) = 1280 to 960
        val sharp = Scenes.argb(w, h, seed = 9)
        val detector = BlurDetector()
        val sharpResult = detector.check(bitmapOf(sharp, w, h))
        val blurredResult = detector.check(bitmapOf(Scenes.blurred(sharp, w, h, 3f), w, h))
        assertEquals(BlurDetector.Engine.NATIVE, sharpResult.engine)
        assertTrue("sharp scored ${sharpResult.score}", !sharpResult.isBlurry)
        assertTrue("blurred scored ${blurredResult.score}", blurredResult.isBlurry)
    }

    @Test fun nonArgbBitmapsAreConvertedByTheDetector() {
        val px = Scenes.argb(200, 150, seed = 1)
        val rgb565 = bitmapOf(px, 200, 150).copy(Bitmap.Config.RGB_565, false)
        val r = BlurDetector(engine = BlurDetector.Engine.NATIVE).check(rgb565)
        assertTrue(r.score > 0)
        assertTrue("caller's bitmap must not be recycled", !rgb565.isRecycled)
    }
}

package com.hxrsh.sawari.imgproc.benchmark

import android.graphics.Bitmap
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hxrsh.sawari.imgproc.BlurDetector
import com.hxrsh.sawari.imgproc.GrayImage
import com.hxrsh.sawari.imgproc.KotlinImageOps
import com.hxrsh.sawari.imgproc.NativeImageOps
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * Same kernel, same 1280x960 photo-like input, C++ through JNI vs Kotlin on ART.
 *
 * Fairness: both sides work on data already in their native form (native: a locked Bitmap or a direct ByteBuffer;
 * Kotlin: IntArray/ByteArray already copied out of the Bitmap), and both write into preallocated outputs where the
 * API allows. The blurCheck_* pair is the end-to-end cost the app actually pays, starting from a Bitmap, so the Kotlin
 * side includes Bitmap.getPixels there.
 */
@RunWith(AndroidJUnit4::class)
class ImageOpsBenchmark {

    @get:Rule val benchmark = BenchmarkRule()

    companion object {
        const val W = 1280
        const val H = 960
        const val SIGMA = 1.5f

        private lateinit var argb: IntArray
        private lateinit var bitmap: Bitmap
        private lateinit var gray: ByteArray
        private lateinit var grayImage: GrayImage

        @BeforeClass @JvmStatic fun setUp() {
            assertTrue(NativeImageOps.isAvailable)
            argb = scene(W, H, seed = 42)
            bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888).apply { setPixels(argb, 0, W, 0, 0, W, H) }
            gray = KotlinImageOps.grayscale(argb, W, H)
            grayImage = GrayImage.of(gray, W, H)
        }

        private fun scene(w: Int, h: Int, seed: Int): IntArray {
            val rnd = Random(seed)
            val px = IntArray(w * h) { i -> (255 shl 24) or ((60 + 100 * (i % w) / w) shl 16) or ((80 + 90 * (i / w) / h) shl 8) or 120 }
            repeat(40) {
                val x0 = rnd.nextInt(w); val y0 = rnd.nextInt(h)
                val x1 = minOf(w, x0 + 8 + rnd.nextInt(w / 4)); val y1 = minOf(h, y0 + 8 + rnd.nextInt(h / 4))
                val c = (255 shl 24) or rnd.nextInt(1 shl 24)
                for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = c
            }
            for (i in px.indices) px[i] = px[i] xor rnd.nextInt(4) // light noise in the low bits
            return px
        }
    }

    // ---- resize 1280x960 -> 640x480
    @Test fun resize_native() {
        val dst = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        benchmark.measureRepeated { NativeImageOps.resizeInto(bitmap, dst) }
    }

    @Test fun resize_kotlin() {
        val dst = IntArray(640 * 480)
        benchmark.measureRepeated { KotlinImageOps.resizeBilinear(argb, W, H, 640, 480, dst) }
    }

    // ---- grayscale 1280x960
    @Test fun grayscale_native() {
        val dst = GrayImage.allocate(W, H)
        benchmark.measureRepeated { NativeImageOps.grayscaleInto(bitmap, dst) }
    }

    @Test fun grayscale_kotlin() {
        val dst = ByteArray(W * H)
        benchmark.measureRepeated { KotlinImageOps.grayscale(argb, W, H, dst) }
    }

    // ---- Gaussian blur, sigma 1.5 (11 taps), 1280x960 gray
    @Test fun gaussianBlur_native() {
        val dst = GrayImage.allocate(W, H)
        benchmark.measureRepeated { NativeImageOps.gaussianBlurInto(grayImage, dst, SIGMA) }
    }

    @Test fun gaussianBlur_kotlin() {
        val dst = ByteArray(W * H)
        benchmark.measureRepeated { KotlinImageOps.gaussianBlur(gray, W, H, SIGMA, dst) }
    }

    // ---- Sobel magnitude, 1280x960 gray
    @Test fun sobel_native() {
        val dst = GrayImage.allocate(W, H)
        benchmark.measureRepeated { NativeImageOps.sobelInto(grayImage, dst) }
    }

    @Test fun sobel_kotlin() {
        val dst = ByteArray(W * H)
        benchmark.measureRepeated { KotlinImageOps.sobel(gray, W, H, dst) }
    }

    // ---- variance of Laplacian, 1280x960 gray
    @Test fun laplacianVariance_native() {
        benchmark.measureRepeated { NativeImageOps.laplacianVariance(grayImage) }
    }

    @Test fun laplacianVariance_kotlin() {
        benchmark.measureRepeated { KotlinImageOps.laplacianVariance(gray, W, H) }
    }

    // ---- what the app runs: Bitmap 1280x960 -> resize to 1024 long side -> gray -> variance of Laplacian
    @Test fun blurCheck_native() {
        val detector = BlurDetector(engine = BlurDetector.Engine.NATIVE)
        benchmark.measureRepeated { detector.check(bitmap) }
    }

    @Test fun blurCheck_kotlin() {
        val detector = BlurDetector(engine = BlurDetector.Engine.KOTLIN)
        benchmark.measureRepeated { detector.check(bitmap) }
    }
}

package com.hxrsh.sawari.imgproc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.ceil
import kotlin.random.Random

/**
 * JVM tests for the Kotlin kernels. The expected values are the same ones the C++ GoogleTest suite
 * (src/test/cpp/imgproc_test.cpp) checks, so both implementations are pinned to the same numbers.
 */
class KotlinImageOpsTest {

    private fun argb(r: Int, g: Int, b: Int, a: Int = 255) = (a shl 24) or (r shl 16) or (g shl 8) or b
    private fun ByteArray.u(i: Int) = this[i].toInt() and 0xFF

    @Test fun `grayscale known values`() {
        val g = KotlinImageOps.grayscale(intArrayOf(argb(255, 0, 0), argb(0, 255, 0), argb(0, 0, 255), argb(255, 255, 255)), 4, 1)
        assertEquals(listOf(77, 149, 29, 255), (0 until 4).map { g.u(it) })
    }

    @Test fun `gaussian kernel is normalised symmetric and sized`() {
        for (sigma in listOf(0.3f, 0.8f, 1f, 1.5f, 2f, 3.3f, 10f)) {
            val k = KotlinImageOps.gaussianKernel(sigma)
            assertEquals(2 * ceil(3.0 * sigma).toInt() + 1, k.size)
            assertEquals(1 shl KotlinImageOps.KERNEL_BITS, k.sum())
            for (i in k.indices) assertEquals(k[i], k[k.size - 1 - i])
        }
    }

    @Test fun `gaussian kernel known values for sigma 1`() {
        assertArrayEquals(intArrayOf(73, 885, 3966, 6536, 3966, 885, 73), KotlinImageOps.gaussianKernel(1f))
    }

    @Test fun `gaussian rejects bad sigma`() {
        for (s in listOf(0f, -1f, Float.NaN, 10.5f)) {
            try {
                KotlinImageOps.gaussianKernel(s); fail("sigma $s accepted")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test fun `gaussian keeps a constant image and spreads an impulse`() {
        val flat = ByteArray(23 * 17) { 93 }
        assertTrue(KotlinImageOps.gaussianBlur(flat, 23, 17, 2f).all { it.toInt() == 93 })
        val imp = ByteArray(21 * 21).also { it[10 * 21 + 10] = 255.toByte() }
        val out = KotlinImageOps.gaussianBlur(imp, 21, 21, 1f)
        assertEquals(41, out.u(10 * 21 + 10))
        for (d in 1..3) {
            assertEquals(out.u(10 * 21 + 10 - d), out.u(10 * 21 + 10 + d))
            assertEquals(out.u((10 - d) * 21 + 10), out.u((10 + d) * 21 + 10))
        }
        assertEquals(200, KotlinImageOps.gaussianBlur(byteArrayOf(200.toByte()), 1, 1, 3f).u(0))
    }

    @Test fun `sobel detects a step edge and clamps`() {
        val step = ByteArray(10 * 6) { i -> if (i % 10 >= 5) 200.toByte() else 0 }
        val e = KotlinImageOps.sobel(step, 10, 6)
        for (y in 0 until 6) for (x in 0 until 10) assertEquals(if (x == 4 || x == 5) 200 else 0, e.u(y * 10 + x))
        val diag = ByteArray(36) { i -> if (i % 6 + i / 6 >= 6) 255.toByte() else 0 }
        assertEquals(255, KotlinImageOps.sobel(diag, 6, 6).maxOf { it.toInt() and 0xFF })
    }

    @Test fun `laplacian variance closed forms`() {
        assertEquals(0.0, KotlinImageOps.laplacianVariance(ByteArray(12 * 9) { 77 }, 12, 9), 0.0)
        val checker = ByteArray(16) { i -> if ((i % 4 + i / 4) % 2 == 1) 255.toByte() else 0 }
        assertEquals(1020.0 * 1020.0, KotlinImageOps.laplacianVariance(checker, 4, 4), 0.0)
        val ramp = ByteArray(256) { i -> (10 * (i % 16) + 3 * (i / 16)).toByte() }
        assertEquals(0.0, KotlinImageOps.laplacianVariance(ramp, 16, 16), 0.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `laplacian needs 3x3`() {
        KotlinImageOps.laplacianVariance(ByteArray(10), 2, 5)
    }

    @Test fun `resize identity constant and known values`() {
        val rnd = Random(3)
        val src = IntArray(31 * 19) { rnd.nextInt() }
        assertArrayEquals(src, KotlinImageOps.resizeBilinear(src, 31, 19, 31, 19))

        val flat = IntArray(13 * 7) { argb(10, 120, 250) }
        for ((w, h) in listOf(5 to 3, 26 to 14, 1 to 1, 40 to 2)) {
            assertTrue(KotlinImageOps.resizeBilinear(flat, 13, 7, w, h).all { it == argb(10, 120, 250) })
        }

        val up = KotlinImageOps.resizeBilinear(intArrayOf(argb(0, 0, 0), argb(200, 100, 40)), 2, 1, 4, 1)
        assertEquals(listOf(0, 50, 150, 200), up.map { (it shr 16) and 0xFF })
        assertEquals(25, (up[1] shr 8) and 0xFF)
        assertEquals(30, up[2] and 0xFF)

        val v = intArrayOf(0, 100, 200, 250).map { argb(it, it, it) }.toIntArray()
        assertEquals(listOf(50, 225), KotlinImageOps.resizeBilinear(v, 4, 1, 2, 1).map { it and 0xFF })
    }

    @Test fun `working size`() {
        assertEquals(1024 to 768, KotlinImageOps.workingSize(4000, 3000, 1024))
        assertEquals(768 to 1024, KotlinImageOps.workingSize(3000, 4000, 1024))
        assertEquals(800 to 600, KotlinImageOps.workingSize(800, 600, 1024))
        assertEquals(1000 to 1, KotlinImageOps.workingSize(5000, 3, 1000))
    }

    @Test fun `blur score falls as blur increases`() {
        val (w, h) = 320 to 240
        val scene = TestScene.argb(w, h, seed = 5)
        var prev = KotlinImageOps.blurScore(scene, w, h, 1024)
        for (sigma in listOf(0.8f, 1.5f, 2.5f)) {
            val s = KotlinImageOps.blurScore(TestScene.blurred(scene, w, h, sigma), w, h, 1024)
            assertTrue("sigma $sigma: $s should be < $prev", s < prev)
            prev = s
        }
    }

    @Test fun `blur score equals the manual pipeline`() {
        val scene = TestScene.argb(300, 200, seed = 4)
        val small = KotlinImageOps.resizeBilinear(scene, 300, 200, 150, 100)
        val manual = KotlinImageOps.laplacianVariance(KotlinImageOps.grayscale(small, 150, 100), 150, 100)
        assertEquals(manual, KotlinImageOps.blurScore(scene, 300, 200, 150), 0.0)
    }
}

/** Deterministic photo-like scene: gradient background, flat rectangles (edges), mild noise. */
internal object TestScene {
    fun argb(w: Int, h: Int, seed: Int): IntArray {
        val rnd = Random(seed)
        val px = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            (255 shl 24) or ((60 + 100 * x / w) shl 16) or ((80 + 90 * y / h) shl 8) or 120
        }
        repeat(40) {
            val x0 = rnd.nextInt(w)
            val y0 = rnd.nextInt(h)
            val x1 = minOf(w, x0 + 8 + rnd.nextInt(w / 4))
            val y1 = minOf(h, y0 + 8 + rnd.nextInt(h / 4))
            val c = (255 shl 24) or rnd.nextInt(1 shl 24)
            for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = c
        }
        for (i in px.indices) {
            var p = px[i]
            for (shift in intArrayOf(0, 8, 16)) {
                val v = (((p shr shift) and 0xFF) + rnd.nextInt(-3, 4)).coerceIn(0, 255)
                p = (p and (0xFF shl shift).inv()) or (v shl shift)
            }
            px[i] = p
        }
        return px
    }

    fun blurred(src: IntArray, w: Int, h: Int, sigma: Float): IntArray {
        val out = IntArray(w * h)
        for (shift in intArrayOf(0, 8, 16, 24)) {
            val ch = ByteArray(w * h) { ((src[it] shr shift) and 0xFF).toByte() }
            val b = KotlinImageOps.gaussianBlur(ch, w, h, sigma)
            for (i in out.indices) out[i] = out[i] or ((b[i].toInt() and 0xFF) shl shift)
        }
        return out
    }
}

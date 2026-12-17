package com.hxrsh.sawari.imgproc

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin versions of the C++ kernels in `src/main/cpp/imgproc.cpp`, written line for line from the same
 * integer (fixed-point) formulas, so both produce the same bytes and the same doubles. Used as the fallback when the
 * native library cannot load, as the baseline in the native-vs-Kotlin benchmark, and in plain JVM unit tests.
 *
 * Colour pixels are ARGB `Int`s as returned by `Bitmap.getPixels`; gray pixels are one byte each (read as unsigned).
 * No Android types are used here.
 */
object KotlinImageOps {
    const val KERNEL_BITS = 14
    const val MAX_SIGMA = 10f

    /** Bilinear resize with pixel-centre alignment, 16.16 fixed-point coordinates and 8-bit weights. */
    fun resizeBilinear(src: IntArray, srcWidth: Int, srcHeight: Int, dstWidth: Int, dstHeight: Int,
                       dst: IntArray = IntArray(dstWidth * dstHeight)): IntArray {
        require(srcWidth > 0 && srcHeight > 0 && dstWidth > 0 && dstHeight > 0) { "sizes must be positive" }
        require(src.size >= srcWidth * srcHeight && dst.size >= dstWidth * dstHeight) { "array too small" }
        val x0 = IntArray(dstWidth)
        val x1 = IntArray(dstWidth)
        val wx = IntArray(dstWidth)
        for (x in 0 until dstWidth) {
            val fx = srcCoord(x, srcWidth, dstWidth)
            x0[x] = (fx shr 16).toInt()
            x1[x] = min(x0[x] + 1, srcWidth - 1)
            wx[x] = ((fx and 0xFFFF) shr 8).toInt()
        }
        for (y in 0 until dstHeight) {
            val fy = srcCoord(y, srcHeight, dstHeight)
            val y0 = (fy shr 16).toInt()
            val y1 = min(y0 + 1, srcHeight - 1)
            val wy = ((fy and 0xFFFF) shr 8).toInt()
            val r0 = y0 * srcWidth
            val r1 = y1 * srcWidth
            val o = y * dstWidth
            for (x in 0 until dstWidth) {
                val a = src[r0 + x0[x]]
                val b = src[r0 + x1[x]]
                val c = src[r1 + x0[x]]
                val d = src[r1 + x1[x]]
                val w = wx[x]
                var out = 0
                var shift = 0
                while (shift < 32) { // every channel gets the same formula, so channel order does not matter
                    val top = ((a ushr shift) and 0xFF) * (256 - w) + ((b ushr shift) and 0xFF) * w
                    val bot = ((c ushr shift) and 0xFF) * (256 - w) + ((d ushr shift) and 0xFF) * w
                    out = out or ((((top * (256 - wy) + bot * wy + 32768) shr 16) and 0xFF) shl shift)
                    shift += 8
                }
                dst[o + x] = out
            }
        }
        return dst
    }

    /** BT.601 luma in 8-bit fixed point: Y = (77 R + 150 G + 29 B + 128) >> 8. */
    fun grayscale(argb: IntArray, width: Int, height: Int, dst: ByteArray = ByteArray(width * height)): ByteArray {
        require(width > 0 && height > 0 && argb.size >= width * height && dst.size >= width * height)
        for (i in 0 until width * height) {
            val p = argb[i]
            dst[i] = ((77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF) + 128) shr 8).toByte()
        }
        return dst
    }

    /** 2 * ceil(3 sigma) + 1 weights summing to exactly 1 shl [KERNEL_BITS]. */
    fun gaussianKernel(sigma: Float): IntArray {
        require(sigma > 0f && sigma <= MAX_SIGMA) { "sigma must be in (0, $MAX_SIGMA], was $sigma" }
        val radius = ceil(3.0 * sigma.toDouble()).toInt()
        val n = 2 * radius + 1
        val s = sigma.toDouble()
        val w = DoubleArray(n)
        var sum = 0.0
        for (i in 0 until n) {
            val d = (i - radius).toDouble()
            w[i] = exp(-(d * d) / (2.0 * s * s))
            sum += w[i]
        }
        val k = IntArray(n)
        var total = 0
        for (i in 0 until n) {
            k[i] = floor(w[i] / sum * (1 shl KERNEL_BITS) + 0.5).toInt()
            total += k[i]
        }
        k[radius] += (1 shl KERNEL_BITS) - total
        return k
    }

    /** Separable Gaussian blur with replicated edges. */
    fun gaussianBlur(src: ByteArray, width: Int, height: Int, sigma: Float, dst: ByteArray = ByteArray(width * height)): ByteArray {
        require(width > 0 && height > 0 && src.size >= width * height && dst.size >= width * height)
        require(src !== dst) { "src and dst must be different arrays" }
        val k = gaussianKernel(sigma)
        val taps = k.size
        val r = taps / 2
        val half = 1 shl (KERNEL_BITS - 1)
        val tmp = ByteArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var acc = half
                if (x >= r && x + r < width) {
                    val base = row + x - r
                    for (t in 0 until taps) acc += k[t] * (src[base + t].toInt() and 0xFF)
                } else {
                    for (t in 0 until taps) acc += k[t] * (src[row + (x + t - r).coerceIn(0, width - 1)].toInt() and 0xFF)
                }
                tmp[row + x] = (acc shr KERNEL_BITS).toByte()
            }
        }
        val acc = IntArray(width)
        for (y in 0 until height) {
            acc.fill(half)
            for (t in 0 until taps) {
                val row = (y + t - r).coerceIn(0, height - 1) * width
                val kt = k[t]
                for (x in 0 until width) acc[x] += kt * (tmp[row + x].toInt() and 0xFF)
            }
            val o = y * width
            for (x in 0 until width) dst[o + x] = (acc[x] shr KERNEL_BITS).toByte()
        }
        return dst
    }

    /** Sobel magnitude, min(255, (|Gx| + |Gy|) >> 2), replicated edges. */
    fun sobel(src: ByteArray, width: Int, height: Int, dst: ByteArray = ByteArray(width * height)): ByteArray {
        require(width > 0 && height > 0 && src.size >= width * height && dst.size >= width * height)
        require(src !== dst) { "src and dst must be different arrays" }
        for (y in 0 until height) {
            val up = max(y - 1, 0) * width
            val mid = y * width
            val dn = min(y + 1, height - 1) * width
            for (x in 0 until width) {
                val l = max(x - 1, 0)
                val r = min(x + 1, width - 1)
                val gx = (u(src, up + r) + 2 * u(src, mid + r) + u(src, dn + r)) - (u(src, up + l) + 2 * u(src, mid + l) + u(src, dn + l))
                val gy = (u(src, dn + l) + 2 * u(src, dn + x) + u(src, dn + r)) - (u(src, up + l) + 2 * u(src, up + x) + u(src, up + r))
                dst[mid + x] = min(255, (kotlin.math.abs(gx) + kotlin.math.abs(gy)) shr 2).toByte()
            }
        }
        return dst
    }

    /** Variance of the 4-neighbour Laplacian over interior pixels. Needs at least 3x3. */
    fun laplacianVariance(src: ByteArray, width: Int, height: Int): Double {
        require(width >= 3 && height >= 3 && src.size >= width * height) { "need at least a 3x3 image" }
        var sum = 0L
        var sumSq = 0L
        for (y in 1 until height - 1) {
            val up = (y - 1) * width
            val mid = y * width
            val dn = (y + 1) * width
            for (x in 1 until width - 1) {
                val lap = (u(src, up + x) + u(src, dn + x) + u(src, mid + x - 1) + u(src, mid + x + 1) - 4 * u(src, mid + x)).toLong()
                sum += lap
                sumSq += lap * lap
            }
        }
        val n = (width - 2).toDouble() * (height - 2).toDouble()
        val mean = sum.toDouble() / n
        return sumSq.toDouble() / n - mean * mean
    }

    /** The size the blur check works at: the longer side becomes [workSize], never upscaled. */
    fun workingSize(width: Int, height: Int, workSize: Int): Pair<Int, Int> {
        val longer = max(width, height)
        if (workSize <= 0 || longer <= workSize) return width to height
        val w = max(1, ((width.toLong() * workSize + longer / 2) / longer).toInt())
        val h = max(1, ((height.toLong() * workSize + longer / 2) / longer).toInt())
        return w to h
    }

    /** Resize to [workingSize], grayscale, variance of the Laplacian. Lower = blurrier. */
    fun blurScore(argb: IntArray, width: Int, height: Int, workSize: Int): Double {
        val (w, h) = workingSize(width, height, workSize)
        require(w >= 3 && h >= 3) { "image must be at least 3x3 at the working size" }
        val work = if (w != width || h != height) resizeBilinear(argb, width, height, w, h) else argb
        return laplacianVariance(grayscale(work, w, h), w, h)
    }

    private fun srcCoord(i: Int, srcLen: Int, dstLen: Int): Long {
        var fx = ((2L * i + 1) * srcLen * 65536) / (2L * dstLen) - 32768
        val maxFx = (srcLen - 1).toLong() shl 16
        if (fx < 0) fx = 0
        if (fx > maxFx) fx = maxFx
        return fx
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun u(a: ByteArray, i: Int): Int = a[i].toInt() and 0xFF
}

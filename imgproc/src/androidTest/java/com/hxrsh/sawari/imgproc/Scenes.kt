package com.hxrsh.sawari.imgproc

import kotlin.random.Random

/** Deterministic photo-like test scene: gradient background, flat rectangles (edges), mild noise. */
object Scenes {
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
            val x1 = minOf(w, x0 + 8 + rnd.nextInt(maxOf(1, w / 4)))
            val y1 = minOf(h, y0 + 8 + rnd.nextInt(maxOf(1, h / 4)))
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

package com.hxrsh.sawari.imgproc

import android.graphics.Bitmap

/**
 * Variance-of-Laplacian blur check. The image is first scaled so its longer side is [workSize] (never upscaled),
 * which makes the score roughly independent of the camera resolution, then converted to gray; the variance of the
 * Laplacian is high when there are many sharp edges and low when the photo is out of focus or shaken.
 *
 * [threshold] is a heuristic, not a calibrated value (see the README): treat [Result.isBlurry] as a prompt to the
 * user, never as a hard rejection.
 */
class BlurDetector(
    val threshold: Double = DEFAULT_THRESHOLD,
    val workSize: Int = DEFAULT_WORK_SIZE,
    private val engine: Engine = Engine.AUTO,
) {
    enum class Engine { AUTO, NATIVE, KOTLIN }

    data class Result(val score: Double, val isBlurry: Boolean, val engine: Engine, val elapsedMs: Double)

    fun check(bitmap: Bitmap): Result {
        val useNative = when (engine) {
            Engine.AUTO -> NativeImageOps.isAvailable
            Engine.NATIVE -> true
            Engine.KOTLIN -> false
        }
        val start = System.nanoTime()
        // Hardware bitmaps cannot be locked or read directly; other configs are converted once.
        val argb = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
        try {
            val score = if (useNative) {
                NativeImageOps.blurScore(argb, workSize)
            } else {
                val w = argb.width
                val h = argb.height
                val px = IntArray(w * h)
                argb.getPixels(px, 0, w, 0, 0, w, h)
                KotlinImageOps.blurScore(px, w, h, workSize)
            }
            val elapsed = (System.nanoTime() - start) / 1e6
            return Result(score, score < threshold, if (useNative) Engine.NATIVE else Engine.KOTLIN, elapsed)
        } finally {
            if (argb !== bitmap) argb.recycle()
        }
    }

    companion object {
        /** Below this score a photo is flagged as probably blurry. Chosen from measurements described in the README. */
        const val DEFAULT_THRESHOLD = 60.0
        const val DEFAULT_WORK_SIZE = 1024
    }
}

package com.hxrsh.sawari.imgproc

import java.nio.ByteBuffer

/**
 * An 8-bit single-channel image backed by a **direct** [ByteBuffer], so native code can read and write it in place
 * through `GetDirectBufferAddress` with no copy. Pixel (x, y) is byte `y * width + x` from the start of the buffer;
 * the buffer's position and limit are ignored.
 */
class GrayImage(val width: Int, val height: Int, val buffer: ByteBuffer) {
    init {
        require(width > 0 && height > 0) { "width and height must be positive" }
        require(buffer.isDirect) { "buffer must be direct (ByteBuffer.allocateDirect)" }
        require(buffer.capacity() >= width * height) { "buffer holds ${buffer.capacity()} bytes, needs ${width * height}" }
    }

    /** Copies the pixels out to a heap array (for the Kotlin implementation and for tests). */
    fun toByteArray(): ByteArray {
        val out = ByteArray(width * height)
        buffer.duplicate().apply { clear() }.get(out)
        return out
    }

    companion object {
        fun allocate(width: Int, height: Int): GrayImage = GrayImage(width, height, ByteBuffer.allocateDirect(width * height))

        fun of(pixels: ByteArray, width: Int, height: Int): GrayImage {
            require(pixels.size >= width * height)
            val img = allocate(width, height)
            img.buffer.duplicate().apply { clear() }.put(pixels, 0, width * height)
            return img
        }
    }
}

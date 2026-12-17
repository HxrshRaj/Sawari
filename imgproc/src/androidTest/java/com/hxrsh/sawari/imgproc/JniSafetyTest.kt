package com.hxrsh.sawari.imgproc

import android.graphics.Bitmap
import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/**
 * Bad input must come back as a Java exception, never a native crash, both when it is caught by the Kotlin checks
 * and when it reaches the C++ side directly (NativeImageOps.Unchecked). On the emulator CheckJNI is on, so a JNI
 * call made with an exception pending, or a leaked local reference, would abort the test process.
 */
@RunWith(AndroidJUnit4::class)
class JniSafetyTest {

    private fun argb(w: Int, h: Int) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

    @Test fun heapByteBufferIsRejectedByNativeCode() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            NativeImageOps.Unchecked.gaussianBlur(ByteBuffer.allocate(100), ByteBuffer.allocateDirect(100), 10, 10, 1f)
        }
        assertTrue(e.message!!, e.message!!.contains("direct"))
    }

    @Test fun tooSmallDirectBufferIsRejectedByNativeCode() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            NativeImageOps.Unchecked.laplacianVariance(ByteBuffer.allocateDirect(99), 10, 10)
        }
        assertTrue(e.message!!, e.message!!.contains("needs 100"))
        assertThrows(IllegalArgumentException::class.java) {
            NativeImageOps.Unchecked.grayscale(argb(10, 10), ByteBuffer.allocateDirect(50))
        }
    }

    @Test fun overlappingBuffersAreRejected() {
        val b = ByteBuffer.allocateDirect(100)
        assertThrows(IllegalArgumentException::class.java) { NativeImageOps.Unchecked.gaussianBlur(b, b, 10, 10, 1f) }
    }

    @Test fun badSigmaAndTinyImagesAreRejectedByNativeCode() {
        val src = ByteBuffer.allocateDirect(100)
        val dst = ByteBuffer.allocateDirect(100)
        assertThrows(IllegalArgumentException::class.java) { NativeImageOps.Unchecked.gaussianBlur(src, dst, 10, 10, 0f) }
        assertThrows(IllegalArgumentException::class.java) { NativeImageOps.Unchecked.gaussianBlur(src, dst, 10, 10, 11f) }
        assertThrows(IllegalArgumentException::class.java) { NativeImageOps.Unchecked.laplacianVariance(src, 2, 50) }
        assertThrows(IllegalArgumentException::class.java) { NativeImageOps.Unchecked.blurScore(argb(2, 2), 1024) }
    }

    @Test fun wrongBitmapConfigIsRejectedByNativeCode() {
        val rgb565 = Bitmap.createBitmap(10, 10, Bitmap.Config.RGB_565)
        val e = assertThrows(IllegalArgumentException::class.java) { NativeImageOps.Unchecked.blurScore(rgb565, 1024) }
        assertTrue(e.message!!, e.message!!.contains("ARGB_8888"))
        // and the Kotlin-side check says the same thing before crossing JNI
        assertThrows(IllegalArgumentException::class.java) { NativeImageOps.blurScore(rgb565, 1024) }
    }

    @Test fun recycledBitmapIsAnExceptionNotACrash() {
        val b = argb(10, 10).also { it.recycle() }
        assertThrows(IllegalArgumentException::class.java) { NativeImageOps.blurScore(b, 1024) }
        val e = runCatching { NativeImageOps.Unchecked.blurScore(b, 1024) }.exceptionOrNull()
        assertTrue("expected an exception from native code, got $e", e is RuntimeException)
    }

    @Test fun bitmapStaysUsableAfterSuccessfulAndFailedCalls() {
        // The bitmap can still be reconfigured, written, read and recycled after a successful call and after a call
        // that failed while its pixels were locked. (The unlock itself is guaranteed by LockedBitmap's destructor.)
        val b = argb(64, 64)
        NativeImageOps.blurScore(b, 1024)
        runCatching { NativeImageOps.Unchecked.grayscale(b, ByteBuffer.allocateDirect(10)) } // fails inside the lock
        b.reconfigure(32, 32, Bitmap.Config.ARGB_8888)
        b.eraseColor(0xFF336699.toInt())
        assertEquals(0xFF336699.toInt(), b.getPixel(5, 5))
        b.recycle()
    }

    @Test fun repeatedCallsDoNotLeakNativeMemory() {
        val px = Scenes.argb(800, 600, seed = 3)
        val bmp = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, 800, 0, 0, 800, 600) }
        val gray = NativeImageOps.grayscale(bmp)
        val out = GrayImage.allocate(800, 600)
        repeat(50) { // warm up allocator caches
            NativeImageOps.blurScore(bmp, 512)
            NativeImageOps.gaussianBlurInto(gray, out, 2f)
        }
        System.gc()
        val before = Debug.getNativeHeapAllocatedSize()
        repeat(2_000) {
            NativeImageOps.blurScore(bmp, 512)
            NativeImageOps.gaussianBlurInto(gray, out, 2f)
            NativeImageOps.sobelInto(gray, out)
            runCatching { NativeImageOps.Unchecked.laplacianVariance(ByteBuffer.allocateDirect(4), 3, 3) }
        }
        System.gc()
        val grownKb = (Debug.getNativeHeapAllocatedSize() - before) / 1024
        // Each blurScore call allocates ~1.2 MB of scratch; 2,000 leaked calls would be > 2 GB.
        assertTrue("native heap grew by $grownKb KB over 2,000 calls", grownKb < 4 * 1024)
    }
}

package com.hxrsh.sawari

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hxrsh.sawari.data.photo.AndroidPhotoPreparer
import com.hxrsh.sawari.domain.AppResult
import com.hxrsh.sawari.domain.model.Booking
import com.hxrsh.sawari.domain.model.BookingStatus
import com.hxrsh.sawari.domain.model.Car
import com.hxrsh.sawari.domain.model.PhotoCheck
import com.hxrsh.sawari.domain.model.PreparedPhoto
import com.hxrsh.sawari.imgproc.BlurDetector
import com.hxrsh.sawari.imgproc.KotlinImageOps
import com.hxrsh.sawari.ui.bookings.BookingsState
import com.hxrsh.sawari.ui.bookings.MyBookingsContent
import com.hxrsh.sawari.ui.bookings.PhotoUiState
import com.hxrsh.sawari.ui.common.UiState
import com.hxrsh.sawari.ui.theme.SawariTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import kotlin.random.Random

/** The photo-upload flow on a device: real decoding + native blur check, and the My bookings UI around it. */
@RunWith(AndroidJUnit4::class)
class PickupPhotoInstrumentedTest {
    @get:Rule val rule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val swift = Car(1, "Maruti Swift", "Bengaluru", 180, "", 5, "Petrol")
    private val upcoming = Booking(5, swift, Instant.now().plusSeconds(3600), Instant.now().plusSeconds(10800), 540, BookingStatus.CONFIRMED)

    /** Writes a photo-like JPEG (optionally Gaussian-blurred) to the cache dir and returns its file:// URI. */
    private fun jpeg(name: String, w: Int, h: Int, blurSigma: Float?): Uri {
        val rnd = Random(7)
        var px = IntArray(w * h) { i -> (255 shl 24) or ((60 + 100 * (i % w) / w) shl 16) or ((80 + 90 * (i / w) / h) shl 8) or 120 }
        repeat(60) {
            val x0 = rnd.nextInt(w); val y0 = rnd.nextInt(h)
            val x1 = minOf(w, x0 + 20 + rnd.nextInt(w / 5)); val y1 = minOf(h, y0 + 20 + rnd.nextInt(h / 5))
            val c = (255 shl 24) or rnd.nextInt(1 shl 24)
            for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = c
        }
        if (blurSigma != null) {
            val out = IntArray(w * h)
            for (shift in intArrayOf(0, 8, 16, 24)) {
                val ch = ByteArray(w * h) { ((px[it] shr shift) and 0xFF).toByte() }
                val b = KotlinImageOps.gaussianBlur(ch, w, h, blurSigma)
                for (i in out.indices) out[i] = out[i] or ((b[i].toInt() and 0xFF) shl shift)
            }
            px = out
        }
        val file = File(context.cacheDir, name)
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bmp.recycle()
        return Uri.fromFile(file)
    }

    @Test fun preparerDownscalesChecksAndReencodes() = runBlocking {
        val preparer = AndroidPhotoPreparer(context, BlurDetector())
        val sharp = preparer.prepare(jpeg("sharp.jpg", 2400, 1800, null).toString())
        val blurred = preparer.prepare(jpeg("blurred.jpg", 2400, 1800, 6f).toString())
        sharp as AppResult.Success
        blurred as AppResult.Success
        assertEquals(1600, maxOf(sharp.data.width, sharp.data.height)) // decoded at 2400, resized natively to 1600
        assertEquals("NATIVE", sharp.data.check.engine)
        assertTrue("sharp scored ${sharp.data.check.score}", !sharp.data.check.isBlurry)
        assertTrue("blurred scored ${blurred.data.check.score}", blurred.data.check.isBlurry)
        // the upload is a real JPEG
        assertEquals(0xFF.toByte(), sharp.data.jpeg[0])
        assertEquals(0xD8.toByte(), sharp.data.jpeg[1])
    }

    @Test fun preparerReportsUnreadableInput() = runBlocking {
        val notAnImage = File(context.cacheDir, "x.jpg").apply { writeText("not a jpeg") }
        val r = AndroidPhotoPreparer(context, BlurDetector()).prepare(Uri.fromFile(notAnImage).toString())
        assertTrue(r is AppResult.Failure)
    }

    @Test fun addPhotoButtonOnlyOnUpcomingConfirmedBookings() {
        var picked = -1
        val past = upcoming.copy(id = 6, start = Instant.now().minusSeconds(20000), end = Instant.now().minusSeconds(10000))
        val cancelled = upcoming.copy(id = 7, status = BookingStatus.CANCELLED)
        rule.setContent {
            SawariTheme {
                MyBookingsContent(
                    BookingsState(content = UiState.Content(listOf(upcoming, past, cancelled)), now = Instant.now()),
                    SnackbarHostState(), {}, {}, {}, showDebugMenu = false,
                    onAddPhoto = { picked = it },
                )
            }
        }
        rule.onNodeWithTag("add_photo_5").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(5, picked)
        rule.onNodeWithTag("add_photo_6").assertDoesNotExist()
        rule.onNodeWithTag("add_photo_7").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun blurryWarningOffersChooseAnotherAndUploadAnyway() {
        val photo = PreparedPhoto(ByteArray(4), 1600, 1200, PhotoCheck(14.2, true, 60.0, "NATIVE", 9.0))
        var anyway = 0
        var another = 0
        rule.enableAccessibilityChecks()
        rule.setContent {
            SawariTheme {
                MyBookingsContent(
                    BookingsState(content = UiState.Content(listOf(upcoming)), now = Instant.now()),
                    SnackbarHostState(), {}, {}, {}, showDebugMenu = false,
                    photoState = PhotoUiState.BlurryWarning(5, photo),
                    onAddPhoto = {}, onUploadAnyway = { anyway++ }, onChooseAnother = { another++ },
                )
            }
        }
        rule.onNodeWithText("This photo looks blurry").assertExists()
        rule.onNodeWithText("Sharpness 14", substring = true).assertExists()
        rule.onNodeWithTag("blurry_photo_dialog").tryPerformAccessibilityChecks()
        rule.onNodeWithTag("photo_upload_anyway").performClick()
        rule.onNodeWithTag("photo_choose_another").performClick()
        assertEquals(1, anyway)
        assertEquals(1, another)
    }
}

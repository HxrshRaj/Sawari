package com.hxrsh.sawari.domain.model

import androidx.compose.runtime.Immutable

/** Result of the on-device blur check (variance of the Laplacian; lower = blurrier). */
@Immutable
data class PhotoCheck(val score: Double, val isBlurry: Boolean, val threshold: Double, val engine: String, val checkMs: Double)

/** A photo decoded, checked and re-encoded as JPEG, ready to upload. */
@Immutable
class PreparedPhoto(val jpeg: ByteArray, val width: Int, val height: Int, val check: PhotoCheck)

@Immutable
data class BookingPhoto(val id: Int, val bookingId: Int, val sizeBytes: Int, val sharpness: Double?)

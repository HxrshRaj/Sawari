package com.hxrsh.sawari.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PhotoDto(
    val id: Int,
    @SerialName("booking_id") val bookingId: Int,
    @SerialName("content_type") val contentType: String,
    @SerialName("size_bytes") val sizeBytes: Int,
    val sharpness: Double? = null,
)

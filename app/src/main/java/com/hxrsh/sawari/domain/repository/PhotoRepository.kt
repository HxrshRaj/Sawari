package com.hxrsh.sawari.domain.repository

import com.hxrsh.sawari.domain.AppResult
import com.hxrsh.sawari.domain.model.BookingPhoto
import com.hxrsh.sawari.domain.model.PreparedPhoto

/** Turns a picked image (a content URI, kept as a String so the domain layer has no Android types) into a checked JPEG. */
interface PhotoPreparer {
    suspend fun prepare(source: String): AppResult<PreparedPhoto>
}

interface PhotoRepository {
    suspend fun upload(bookingId: Int, photo: PreparedPhoto): AppResult<BookingPhoto>
}

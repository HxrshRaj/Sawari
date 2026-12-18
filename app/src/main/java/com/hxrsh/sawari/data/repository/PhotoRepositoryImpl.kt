package com.hxrsh.sawari.data.repository

import com.hxrsh.sawari.data.local.BookingDao
import com.hxrsh.sawari.data.local.SessionStore
import com.hxrsh.sawari.data.remote.SawariApi
import com.hxrsh.sawari.data.remote.apiCall
import com.hxrsh.sawari.domain.AppError
import com.hxrsh.sawari.domain.AppResult
import com.hxrsh.sawari.domain.map
import com.hxrsh.sawari.domain.model.BookingPhoto
import com.hxrsh.sawari.domain.model.PreparedPhoto
import com.hxrsh.sawari.domain.repository.PhotoRepository
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PhotoRepositoryImpl @Inject constructor(
    private val api: SawariApi,
    private val sessions: SessionStore,
    private val bookingDao: BookingDao,
) : PhotoRepository {

    override suspend fun upload(bookingId: Int, photo: PreparedPhoto): AppResult<BookingPhoto> {
        val file = MultipartBody.Part.createFormData(
            "file", "pickup_$bookingId.jpg", photo.jpeg.toRequestBody("image/jpeg".toMediaType()),
        )
        val sharpness = String.format(Locale.US, "%.3f", photo.check.score).toRequestBody("text/plain".toMediaType())
        // POST: never retried by RetryInterceptor, so a slow upload cannot be stored twice.
        val result = apiCall { api.uploadPhoto(bookingId, file, sharpness) }
        if (result is AppResult.Failure && result.error is AppError.Unauthorized) {
            sessions.clear() // same rule as the booking calls: a dead token sends the user back to login
            bookingDao.deleteAll()
        }
        return result.map { BookingPhoto(it.id, it.bookingId, it.sizeBytes, it.sharpness) }
    }
}

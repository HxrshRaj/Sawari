package com.hxrsh.sawari

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.turbine.test
import com.hxrsh.sawari.data.local.SawariDatabase
import com.hxrsh.sawari.data.repository.PhotoRepositoryImpl
import com.hxrsh.sawari.domain.AppError
import com.hxrsh.sawari.domain.AppResult
import com.hxrsh.sawari.domain.model.BookingPhoto
import com.hxrsh.sawari.domain.model.PhotoCheck
import com.hxrsh.sawari.domain.model.PreparedPhoto
import com.hxrsh.sawari.domain.repository.PhotoPreparer
import com.hxrsh.sawari.domain.repository.PhotoRepository
import com.hxrsh.sawari.ui.bookings.PhotoUiState
import com.hxrsh.sawari.ui.bookings.PickupPhotoViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private fun photo(score: Double, threshold: Double = 60.0) =
    PreparedPhoto(byteArrayOf(-1, -40, -1, 1, 2, 3), 1600, 1200, PhotoCheck(score, score < threshold, threshold, "NATIVE", 12.5))

class FakePhotoPreparer : PhotoPreparer {
    var result: AppResult<PreparedPhoto> = AppResult.Success(photo(250.0))
    var gate: CompletableDeferred<Unit>? = null
    val sources = mutableListOf<String>()
    override suspend fun prepare(source: String): AppResult<PreparedPhoto> {
        sources += source
        gate?.await()
        return result
    }
}

class FakePhotoRepository : PhotoRepository {
    var result: AppResult<BookingPhoto>? = null
    val uploads = mutableListOf<Pair<Int, PreparedPhoto>>()
    override suspend fun upload(bookingId: Int, photo: PreparedPhoto): AppResult<BookingPhoto> {
        uploads += bookingId to photo
        return result ?: AppResult.Success(BookingPhoto(1, bookingId, photo.jpeg.size, photo.check.score))
    }
}

/** The pickup-photo flow: blur gate in the ViewModel, multipart upload in the repository. */
class PickupPhotoViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val preparer = FakePhotoPreparer()
    private val repo = FakePhotoRepository()
    private val analytics = FakeAnalytics()
    private fun vm() = PickupPhotoViewModel(preparer, repo, analytics)

    @Test fun `a sharp photo is uploaded straight away`() = runTest {
        val vm = vm()
        vm.messages.test {
            vm.onPhotoPicked(5, "content://photo/1")
            assertEquals("Pickup photo uploaded", awaitItem())
        }
        assertEquals(listOf("content://photo/1"), preparer.sources)
        assertEquals(5, repo.uploads.single().first)
        assertEquals(PhotoUiState.Idle, vm.state.value)
        val event = analytics.events.single()
        assertEquals("pickup_photo_uploaded", event.first)
        assertEquals("false", event.second["blur_warning_overridden"])
        assertEquals("250.0", event.second["sharpness"])
    }

    @Test fun `a blurry photo waits for the user instead of uploading`() = runTest {
        preparer.result = AppResult.Success(photo(12.0))
        val vm = vm()
        vm.onPhotoPicked(5, "content://photo/2")
        val state = vm.state.value
        assertTrue(state is PhotoUiState.BlurryWarning)
        assertEquals(5, state.bookingId)
        assertTrue(repo.uploads.isEmpty())
    }

    @Test fun `upload anyway sends the blurry photo and records the override`() = runTest {
        preparer.result = AppResult.Success(photo(12.0))
        val vm = vm()
        vm.messages.test {
            vm.onPhotoPicked(5, "content://photo/2")
            vm.uploadAnyway()
            assertEquals("Pickup photo uploaded", awaitItem())
        }
        assertEquals(12.0, repo.uploads.single().second.check.score, 0.0)
        assertEquals("true", analytics.events.single().second["blur_warning_overridden"])
        assertEquals(PhotoUiState.Idle, vm.state.value)
    }

    @Test fun `discarding a blurry photo uploads nothing`() = runTest {
        preparer.result = AppResult.Success(photo(12.0))
        val vm = vm()
        vm.onPhotoPicked(5, "content://photo/2")
        vm.discard()
        assertEquals(PhotoUiState.Idle, vm.state.value)
        vm.uploadAnyway() // no warning on screen any more: ignored
        assertTrue(repo.uploads.isEmpty())
    }

    @Test fun `backing out of the picker does nothing`() = runTest {
        val vm = vm()
        vm.onPhotoPicked(5, null)
        assertEquals(PhotoUiState.Idle, vm.state.value)
        assertTrue(preparer.sources.isEmpty())
    }

    @Test fun `an unreadable photo shows a message`() = runTest {
        preparer.result = AppResult.Failure(AppError.Validation("Couldn't read that photo. Try another one."))
        val vm = vm()
        vm.messages.test {
            vm.onPhotoPicked(5, "content://photo/3")
            assertEquals("Couldn't read that photo. Try another one.", awaitItem())
        }
        assertTrue(repo.uploads.isEmpty())
        assertEquals(PhotoUiState.Idle, vm.state.value)
    }

    @Test fun `a server rejection is shown and the flow resets`() = runTest {
        repo.result = AppResult.Failure(AppError.Conflict("Photos can only be added to confirmed bookings"))
        val vm = vm()
        vm.messages.test {
            vm.onPhotoPicked(5, "content://photo/4")
            assertEquals("Photos can only be added to confirmed bookings", awaitItem())
        }
        assertEquals(PhotoUiState.Idle, vm.state.value)
        assertTrue(analytics.events.isEmpty())
    }

    @Test fun `a second pick while checking is ignored`() = runTest {
        preparer.gate = CompletableDeferred()
        val vm = vm()
        vm.onPhotoPicked(5, "content://photo/5")
        assertEquals(PhotoUiState.Checking(5), vm.state.value)
        vm.onPhotoPicked(6, "content://photo/6")
        preparer.gate!!.complete(Unit)
        assertEquals(listOf("content://photo/5"), preparer.sources)
        assertEquals(5, repo.uploads.single().first)
    }
}

@RunWith(AndroidJUnit4::class)
class PhotoRepositoryTest {
    @Test fun `uploads multipart with the file and the sharpness score`() = runTest {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(201).setBody(
                """{"id":3,"booking_id":5,"content_type":"image/jpeg","size_bytes":6,"sharpness":250.0,"created_at":"2030-01-01T00:00:00Z"}""",
            ))
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), SawariDatabase::class.java).build()
            val repo = PhotoRepositoryImpl(testApi(server), InMemorySessionStore(Fixtures.session), db.bookingDao())
            val result = repo.upload(5, photo(250.0))
            assertEquals(AppResult.Success(BookingPhoto(3, 5, 6, 250.0)), result)

            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/bookings/5/photos", req.path)
            assertTrue(req.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
            val body = req.body.readUtf8()
            assertTrue(body.contains("""name="file"; filename="pickup_5.jpg""""))
            assertTrue(body.contains("Content-Type: image/jpeg"))
            assertTrue(body.contains("""name="sharpness""""))
            assertTrue(body.contains("250.000"))
            db.close()
        } finally {
            server.shutdown()
        }
    }

    @Test fun `a 401 drops the session and 413 or 415 become readable messages`() = runTest {
        val server = MockWebServer().apply { start() }
        try {
            val sessions = InMemorySessionStore(Fixtures.session)
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), SawariDatabase::class.java).build()
            val repo = PhotoRepositoryImpl(testApi(server), sessions, db.bookingDao())

            server.enqueue(MockResponse().setResponseCode(413).setBody("""{"detail":"Photo is larger than 5 MB"}"""))
            assertEquals(AppResult.Failure(AppError.Validation("Photo is larger than 5 MB")), repo.upload(5, photo(100.0)))
            server.enqueue(MockResponse().setResponseCode(415).setBody("{}"))
            assertEquals(AppResult.Failure(AppError.Validation("That file type is not supported")), repo.upload(5, photo(100.0)))
            assertEquals(Fixtures.session, sessions.session.first())

            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid or missing token"}"""))
            assertTrue((repo.upload(5, photo(100.0)) as AppResult.Failure).error is AppError.Unauthorized)
            assertNull(sessions.session.first())
            db.close()
        } finally {
            server.shutdown()
        }
    }
}

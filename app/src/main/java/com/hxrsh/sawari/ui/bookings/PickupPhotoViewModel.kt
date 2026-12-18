package com.hxrsh.sawari.ui.bookings

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hxrsh.sawari.analytics.Analytics
import com.hxrsh.sawari.analytics.Events
import com.hxrsh.sawari.domain.AppResult
import com.hxrsh.sawari.domain.model.PreparedPhoto
import com.hxrsh.sawari.domain.repository.PhotoPreparer
import com.hxrsh.sawari.domain.repository.PhotoRepository
import com.hxrsh.sawari.domain.userMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/** Pickup-photo flow on My bookings: pick → on-device blur check → (warn if blurry) → upload. */
@Immutable
sealed interface PhotoUiState {
    val bookingId: Int?

    data object Idle : PhotoUiState { override val bookingId: Int? = null }
    data class Checking(override val bookingId: Int) : PhotoUiState
    /** The photo scored below the blur threshold: the user chooses another or uploads anyway. */
    data class BlurryWarning(override val bookingId: Int, val photo: PreparedPhoto) : PhotoUiState
    data class Uploading(override val bookingId: Int) : PhotoUiState
}

@HiltViewModel
class PickupPhotoViewModel @Inject constructor(
    private val preparer: PhotoPreparer,
    private val photos: PhotoRepository,
    private val analytics: Analytics,
) : ViewModel() {

    private val _state = MutableStateFlow<PhotoUiState>(PhotoUiState.Idle)
    val state: StateFlow<PhotoUiState> = _state.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()

    /** [source] is the content URI the picker returned, or null if the user backed out. */
    fun onPhotoPicked(bookingId: Int, source: String?) {
        if (source == null || _state.value !is PhotoUiState.Idle) return
        _state.value = PhotoUiState.Checking(bookingId)
        viewModelScope.launch {
            when (val prepared = preparer.prepare(source)) {
                is AppResult.Failure -> {
                    _state.value = PhotoUiState.Idle
                    _messages.send(prepared.error.userMessage())
                }
                is AppResult.Success -> {
                    val photo = prepared.data
                    if (photo.check.isBlurry) {
                        _state.value = PhotoUiState.BlurryWarning(bookingId, photo)
                    } else {
                        upload(bookingId, photo, overrodeWarning = false)
                    }
                }
            }
        }
    }

    fun uploadAnyway() {
        val warning = _state.value as? PhotoUiState.BlurryWarning ?: return
        viewModelScope.launch { upload(warning.bookingId, warning.photo, overrodeWarning = true) }
    }

    /** Dismiss the warning without uploading (the screen then reopens the picker for "Choose another"). */
    fun discard() {
        if (_state.value is PhotoUiState.BlurryWarning) _state.value = PhotoUiState.Idle
    }

    private suspend fun upload(bookingId: Int, photo: PreparedPhoto, overrodeWarning: Boolean) {
        _state.value = PhotoUiState.Uploading(bookingId)
        when (val result = photos.upload(bookingId, photo)) {
            is AppResult.Success -> {
                analytics.logEvent(
                    Events.PICKUP_PHOTO_UPLOADED,
                    mapOf(
                        "booking_id" to bookingId.toString(),
                        "sharpness" to String.format(Locale.US, "%.1f", photo.check.score),
                        "blur_warning_overridden" to overrodeWarning.toString(),
                        "engine" to photo.check.engine,
                    ),
                )
                _messages.send("Pickup photo uploaded")
            }
            is AppResult.Failure -> _messages.send(result.error.userMessage())
        }
        _state.value = PhotoUiState.Idle
    }
}

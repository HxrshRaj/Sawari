package com.hxrsh.sawari.data.remote

import okhttp3.MultipartBody
import okhttp3.RequestBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Path

interface SawariApi {
    @POST("auth/register")
    suspend fun register(@Body body: RegisterRequest): AuthResponse

    @POST("auth/login")
    suspend fun login(@Body body: LoginRequest): AuthResponse

    @GET("cars")
    suspend fun cars(): List<CarDto>

    @GET("cars/{id}/busy")
    suspend fun busySlots(@Path("id") carId: Int): List<BusySlotDto>

    @GET("bookings")
    suspend fun bookings(): List<BookingDto>

    @POST("bookings")
    suspend fun createBooking(@Body body: BookingRequest): BookingDto

    @POST("bookings/{id}/cancel")
    suspend fun cancelBooking(@Path("id") id: Int): BookingDto

    /** Pickup photo (multipart): the JPEG plus the sharpness score measured on the device. */
    @Multipart
    @POST("bookings/{id}/photos")
    suspend fun uploadPhoto(
        @Path("id") bookingId: Int,
        @Part file: MultipartBody.Part,
        @Part("sharpness") sharpness: RequestBody?,
    ): PhotoDto
}

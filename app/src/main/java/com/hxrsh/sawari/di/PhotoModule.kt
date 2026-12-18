package com.hxrsh.sawari.di

import com.hxrsh.sawari.data.photo.AndroidPhotoPreparer
import com.hxrsh.sawari.data.repository.PhotoRepositoryImpl
import com.hxrsh.sawari.domain.repository.PhotoPreparer
import com.hxrsh.sawari.domain.repository.PhotoRepository
import com.hxrsh.sawari.imgproc.BlurDetector
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class PhotoModule {
    @Binds abstract fun preparer(impl: AndroidPhotoPreparer): PhotoPreparer
    @Binds abstract fun photos(impl: PhotoRepositoryImpl): PhotoRepository

    companion object {
        /** Native C++ when the .so loads (it does on arm64, armv7 and x86_64), Kotlin otherwise. */
        @Provides fun blurDetector(): BlurDetector = BlurDetector()
    }
}

// Jetpack Microbenchmark: C++ (JNI) vs Kotlin for each image kernel. Runs as instrumented tests on a release
// (non-debuggable, optimised) build, which is what the benchmark library requires for meaningful numbers.
//   ./gradlew :imgproc-benchmark:connectedReleaseAndroidTest
// On an emulator add -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.androidx.benchmark)
}

android {
    namespace = "com.hxrsh.sawari.imgproc.benchmark"
    compileSdk = 35
    ndkVersion = "27.2.12479018" // same NDK as :imgproc, so AGP can strip the packaged .so files

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.benchmark.junit4.AndroidBenchmarkRunner"
    }

    testBuildType = "release"
    buildTypes {
        release {
            isDefault = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    androidTestImplementation(project(":imgproc"))
    androidTestImplementation(libs.androidx.benchmark.junit4)
    androidTestImplementation(libs.androidx.test.ext)
    androidTestImplementation(libs.androidx.test.runner)
}

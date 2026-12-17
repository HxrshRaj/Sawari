# Android NDK build of the image kernels (driven by Gradle's externalNativeBuild).
# The same imgproc.cpp is built for the host GoogleTest suite by imgproc/src/test/cpp/CMakeLists.txt.
cmake_minimum_required(VERSION 3.22.1)
project(sawari_imgproc CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Pure C++ kernels, no Android headers.
add_library(imgproc_core STATIC imgproc.cpp)
# -O2 even in debug builds so the in-app blur check is not slowed down by -O0 (target options come after the
# build-type flags on the compile line, so this wins). -ffp-contract=off stops clang fusing multiply-adds into
# FMA instructions on arm64, which would make the floating-point parts differ from the Kotlin implementation.
target_compile_options(imgproc_core PRIVATE -O2 -ffp-contract=off -Wall -Wextra -Werror)

# JNI bridge: Bitmap locking (jnigraphics) and direct ByteBuffers.
add_library(sawari_imgproc SHARED jni_bridge.cpp)
target_compile_options(sawari_imgproc PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
target_link_libraries(sawari_imgproc PRIVATE imgproc_core jnigraphics log)
# 16 KB-aligned segments so the library loads on devices with 16 KB memory pages (Android 15+).
target_link_options(sawari_imgproc PRIVATE -Wl,-z,max-page-size=16384 -Wl,--gc-sections)

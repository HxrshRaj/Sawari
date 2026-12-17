# Host build of the C++ image kernels and their GoogleTest suite (no Android needed):
#   cmake -S imgproc/src/test/cpp -B build/imgproc-host && cmake --build build/imgproc-host && ctest --test-dir build/imgproc-host
# Add -DSANITIZE=ON for AddressSanitizer + UndefinedBehaviorSanitizer.
cmake_minimum_required(VERSION 3.16)
project(sawari_imgproc_host_tests CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE RelWithDebInfo)
endif()
option(SANITIZE "Build with AddressSanitizer and UndefinedBehaviorSanitizer" OFF)

# Use the system GoogleTest if there is one (apt: libgtest-dev), otherwise fetch it.
find_package(GTest QUIET)
if(NOT GTest_FOUND)
  include(FetchContent)
  FetchContent_Declare(googletest
    URL https://github.com/google/googletest/archive/refs/tags/v1.15.2.tar.gz
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
  set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
  FetchContent_MakeAvailable(googletest)
endif()

set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../main/cpp)
add_executable(imgproc_tests imgproc_test.cpp ${CORE_DIR}/imgproc.cpp)
target_include_directories(imgproc_tests PRIVATE ${CORE_DIR})
# -ffp-contract=off: no fused multiply-add, so floating-point results match the Kotlin implementation exactly.
target_compile_options(imgproc_tests PRIVATE -Wall -Wextra -Wpedantic -Werror -ffp-contract=off)
if(SANITIZE)
  target_compile_options(imgproc_tests PRIVATE -fsanitize=address,undefined -fno-sanitize-recover=all -fno-omit-frame-pointer)
  target_link_options(imgproc_tests PRIVATE -fsanitize=address,undefined)
endif()
target_link_libraries(imgproc_tests PRIVATE GTest::gtest_main)

enable_testing()
include(GoogleTest)
gtest_discover_tests(imgproc_tests)

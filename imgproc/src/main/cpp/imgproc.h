// Sawari image kernels: plain C++17, no OpenCV, no Android headers.
//
// Every kernel uses integer (fixed-point) arithmetic so that the Kotlin
// reference implementation (KotlinImageOps.kt) produces bit-identical output;
// the instrumented test compares the two on random images.
//
// Pixel formats
//   RGBA: 4 bytes per pixel in memory order R, G, B, A. That is how Android
//         stores a Bitmap.Config.ARGB_8888 bitmap (alpha premultiplied; the
//         photos this is used on are opaque, so it makes no difference).
//   Gray: 1 byte per pixel.
// Strides are in bytes and may be larger than the row (Android bitmaps can
// have padded rows), so every kernel takes them explicitly.
#pragma once

#include <cstddef>
#include <cstdint>

namespace sawari::img {

struct RgbaView { const uint8_t* data; int width; int height; int stride; };
struct RgbaMut  { uint8_t* data; int width; int height; int stride; };
struct GrayView { const uint8_t* data; int width; int height; int stride; };
struct GrayMut  { uint8_t* data; int width; int height; int stride; };

enum class Status { Ok = 0, BadArgument = 1, OutOfMemory = 2 };

// Gaussian weights are fixed point with this many fractional bits; they sum to exactly 1 << kKernelBits.
constexpr int kKernelBits = 14;
constexpr float kMaxSigma = 10.0f;
constexpr int kMaxTaps = 61; // 2 * ceil(3 * kMaxSigma) + 1

// Bilinear resize with pixel-centre alignment, 16.16 fixed point coordinates, 8-bit weights.
Status resizeBilinear(RgbaView src, RgbaMut dst);

// Luma, BT.601 weights in 8-bit fixed point: Y = (77 R + 150 G + 29 B + 128) >> 8.
Status grayscale(RgbaView src, GrayMut dst);

// Writes 2 * ceil(3 * sigma) + 1 weights (sigma in (0, kMaxSigma]) summing to 1 << kKernelBits.
Status gaussianKernel(float sigma, int32_t* weights, int capacity, int* taps);

// Separable Gaussian blur, edges replicated. src and dst may not overlap.
Status gaussianBlur(GrayView src, GrayMut dst, float sigma);

// Sobel gradient magnitude, L1 norm scaled down by 4 and clamped: min(255, (|Gx| + |Gy|) >> 2). Edges replicated.
Status sobelMagnitude(GrayView src, GrayMut dst);

// Variance of the 4-neighbour Laplacian over the interior pixels (needs at least 3x3).
// Low values mean few sharp edges, i.e. a blurry image.
Status laplacianVariance(GrayView src, double* out);

// Size the blur check works at: the longer side becomes workSize, never upscaled, aspect kept.
void workingSize(int width, int height, int workSize, int* outWidth, int* outHeight);

// The whole blur check: resize to workingSize, grayscale, laplacianVariance.
Status blurScore(RgbaView src, int workSize, double* out);

} // namespace sawari::img

// Host (Linux/macOS) unit tests for the C++ image kernels. The same expected
// values are checked against the Kotlin implementation in
// imgproc/src/test/java/.../KotlinImageOpsTest.kt.
#include "imgproc.h"

#include <gtest/gtest.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

using namespace sawari::img;

namespace {

struct Rgba {
    int w, h, stride;
    std::vector<uint8_t> px;
    Rgba(int w_, int h_, int pad = 0) : w(w_), h(h_), stride(w_ * 4 + pad), px(static_cast<size_t>(stride) * h_, 0xEE) {}
    uint8_t* at(int x, int y) { return px.data() + static_cast<size_t>(y) * stride + 4 * x; }
    void set(int x, int y, uint8_t r, uint8_t g, uint8_t b, uint8_t a = 255)
    {
        uint8_t* p = at(x, y);
        p[0] = r; p[1] = g; p[2] = b; p[3] = a;
    }
    RgbaView view() const { return {px.data(), w, h, stride}; }
    RgbaMut mut() { return {px.data(), w, h, stride}; }
};

struct Gray {
    int w, h, stride;
    std::vector<uint8_t> px;
    Gray(int w_, int h_, int pad = 0, uint8_t fill = 0) : w(w_), h(h_), stride(w_ + pad), px(static_cast<size_t>(stride) * h_, fill) {}
    uint8_t& at(int x, int y) { return px[static_cast<size_t>(y) * stride + x]; }
    GrayView view() const { return {px.data(), w, h, stride}; }
    GrayMut mut() { return {px.data(), w, h, stride}; }
};

// A deterministic, photo-like test scene: overlapping flat rectangles (edges),
// smooth gradients and a little sensor-style noise.
Rgba scene(int w, int h, uint32_t seed)
{
    Rgba img(w, h);
    std::mt19937 rng(seed);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            img.set(x, y, static_cast<uint8_t>(60 + 100 * x / w), static_cast<uint8_t>(80 + 90 * y / h), 120);
    std::uniform_int_distribution<int> pos(0, std::max(w, h)), col(0, 255);
    for (int r = 0; r < 40; ++r) {
        int x0 = pos(rng) % w, y0 = pos(rng) % h;
        int x1 = std::min(w, x0 + 8 + pos(rng) % (w / 4)), y1 = std::min(h, y0 + 8 + pos(rng) % (h / 4));
        uint8_t cr = col(rng), cg = col(rng), cb = col(rng);
        for (int y = y0; y < y1; ++y)
            for (int x = x0; x < x1; ++x) img.set(x, y, cr, cg, cb);
    }
    std::normal_distribution<double> noise(0.0, 2.0);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            for (int c = 0; c < 3; ++c) {
                const int v = img.at(x, y)[c] + static_cast<int>(std::lround(noise(rng)));
                img.at(x, y)[c] = static_cast<uint8_t>(std::clamp(v, 0, 255));
            }
    return img;
}

// Blur each RGB channel of an RGBA image with the library's own Gaussian (used to make "out of focus" inputs).
Rgba blurRgba(const Rgba& src, float sigma)
{
    Rgba out(src.w, src.h);
    Gray in(src.w, src.h), res(src.w, src.h);
    for (int c = 0; c < 4; ++c) {
        for (int y = 0; y < src.h; ++y)
            for (int x = 0; x < src.w; ++x) in.at(x, y) = src.px[static_cast<size_t>(y) * src.stride + 4 * x + c];
        EXPECT_EQ(gaussianBlur(in.view(), res.mut(), sigma), Status::Ok);
        for (int y = 0; y < src.h; ++y)
            for (int x = 0; x < src.w; ++x) out.at(x, y)[c] = res.at(x, y);
    }
    return out;
}

} // namespace

// ---------------------------------------------------------------- grayscale
TEST(Grayscale, KnownValues)
{
    Rgba img(4, 1);
    img.set(0, 0, 255, 0, 0);
    img.set(1, 0, 0, 255, 0);
    img.set(2, 0, 0, 0, 255);
    img.set(3, 0, 255, 255, 255);
    Gray g(4, 1);
    ASSERT_EQ(grayscale(img.view(), g.mut()), Status::Ok);
    EXPECT_EQ(g.at(0, 0), 77);  // (77*255 + 128) >> 8
    EXPECT_EQ(g.at(1, 0), 149); // (150*255 + 128) >> 8
    EXPECT_EQ(g.at(2, 0), 29);
    EXPECT_EQ(g.at(3, 0), 255); // weights sum to 256, so white stays white
}

TEST(Grayscale, HonoursStridesAndLeavesPaddingAlone)
{
    Rgba tight = scene(37, 11, 1);
    Rgba padded(37, 11, /*pad=*/12);
    for (int y = 0; y < 11; ++y)
        for (int x = 0; x < 37; ++x) std::copy_n(tight.at(x, y), 4, padded.at(x, y));
    Gray a(37, 11), b(37, 11, /*pad=*/5, /*fill=*/0xAB);
    ASSERT_EQ(grayscale(tight.view(), a.mut()), Status::Ok);
    ASSERT_EQ(grayscale(padded.view(), b.mut()), Status::Ok);
    for (int y = 0; y < 11; ++y) {
        for (int x = 0; x < 37; ++x) ASSERT_EQ(a.at(x, y), b.at(x, y));
        for (int x = 37; x < 42; ++x) ASSERT_EQ(b.px[static_cast<size_t>(y) * b.stride + x], 0xAB);
    }
}

// ---------------------------------------------------------------- gaussian
TEST(Gaussian, KernelIsNormalisedSymmetricAndSized)
{
    for (float sigma : {0.3f, 0.8f, 1.0f, 1.5f, 2.0f, 3.3f, 10.0f}) {
        int32_t k[kMaxTaps];
        int taps = 0;
        ASSERT_EQ(gaussianKernel(sigma, k, kMaxTaps, &taps), Status::Ok) << sigma;
        EXPECT_EQ(taps, 2 * static_cast<int>(std::ceil(3.0 * sigma)) + 1);
        int64_t sum = 0;
        for (int i = 0; i < taps; ++i) {
            sum += k[i];
            EXPECT_EQ(k[i], k[taps - 1 - i]);
            if (i > 0 && i <= taps / 2) {
                EXPECT_GE(k[i], k[i - 1]);
            }
        }
        EXPECT_EQ(sum, 1 << kKernelBits);
    }
}

TEST(Gaussian, KernelKnownValuesSigma1)
{
    int32_t k[kMaxTaps];
    int taps = 0;
    ASSERT_EQ(gaussianKernel(1.0f, k, kMaxTaps, &taps), Status::Ok);
    ASSERT_EQ(taps, 7);
    // round(16384 * exp(-d^2/2) / sum) over d = -3..3, computed independently in Python; they already sum to 16384.
    const int32_t expected[7] = {73, 885, 3966, 6536, 3966, 885, 73};
    for (int i = 0; i < 7; ++i) EXPECT_EQ(k[i], expected[i]) << i;
}

TEST(Gaussian, RejectsBadSigma)
{
    int32_t k[kMaxTaps];
    int taps = 0;
    EXPECT_EQ(gaussianKernel(0.0f, k, kMaxTaps, &taps), Status::BadArgument);
    EXPECT_EQ(gaussianKernel(-1.0f, k, kMaxTaps, &taps), Status::BadArgument);
    EXPECT_EQ(gaussianKernel(std::nanf(""), k, kMaxTaps, &taps), Status::BadArgument);
    EXPECT_EQ(gaussianKernel(10.5f, k, kMaxTaps, &taps), Status::BadArgument);
    EXPECT_EQ(gaussianKernel(3.0f, k, 5, &taps), Status::BadArgument); // capacity too small
}

TEST(Gaussian, ConstantImageUnchanged)
{
    Gray in(23, 17, 0, 93), out(23, 17);
    ASSERT_EQ(gaussianBlur(in.view(), out.mut(), 2.0f), Status::Ok);
    for (uint8_t v : out.px) EXPECT_EQ(v, 93);
}

TEST(Gaussian, ImpulseSpreadsSymmetrically)
{
    Gray in(21, 21), out(21, 21);
    in.at(10, 10) = 255;
    ASSERT_EQ(gaussianBlur(in.view(), out.mut(), 1.0f), Status::Ok);
    // after the horizontal pass the centre row holds 255*k/16384 rounded: centre 102 (= (255*6536+8192)>>14)
    // and the vertical pass scales again: (102*6536 + 8192) >> 14 = 41.
    EXPECT_EQ(out.at(10, 10), 41);
    for (int d = 1; d <= 3; ++d) {
        EXPECT_EQ(out.at(10 - d, 10), out.at(10 + d, 10));
        EXPECT_EQ(out.at(10, 10 - d), out.at(10, 10 + d));
        EXPECT_EQ(out.at(10 - d, 10), out.at(10, 10 - d));
        EXPECT_LE(out.at(10 + d, 10), out.at(10 + d - 1, 10));
    }
    EXPECT_EQ(out.at(0, 0), 0);
}

TEST(Gaussian, StridedMatchesTight)
{
    Rgba s = scene(40, 30, 2);
    Gray tight(40, 30), padded(40, 30, 7, 0x5A);
    ASSERT_EQ(grayscale(s.view(), tight.mut()), Status::Ok);
    for (int y = 0; y < 30; ++y)
        for (int x = 0; x < 40; ++x) padded.at(x, y) = tight.at(x, y);
    Gray o1(40, 30), o2(40, 30, 3, 0x77);
    ASSERT_EQ(gaussianBlur(tight.view(), o1.mut(), 1.5f), Status::Ok);
    ASSERT_EQ(gaussianBlur(padded.view(), o2.mut(), 1.5f), Status::Ok);
    for (int y = 0; y < 30; ++y) {
        for (int x = 0; x < 40; ++x) ASSERT_EQ(o1.at(x, y), o2.at(x, y));
        for (int x = 40; x < 43; ++x) ASSERT_EQ(o2.px[static_cast<size_t>(y) * o2.stride + x], 0x77);
    }
}

TEST(Gaussian, TinyImagesUseEdgeReplication)
{
    Gray in(1, 1, 0, 200), out(1, 1);
    ASSERT_EQ(gaussianBlur(in.view(), out.mut(), 3.0f), Status::Ok);
    EXPECT_EQ(out.at(0, 0), 200);
}

// ---------------------------------------------------------------- sobel
TEST(Sobel, ConstantIsZeroAndStepEdgeIsDetected)
{
    Gray flat(9, 9, 0, 140), out(9, 9);
    ASSERT_EQ(sobelMagnitude(flat.view(), out.mut()), Status::Ok);
    for (uint8_t v : out.px) EXPECT_EQ(v, 0);

    Gray step(10, 6), edge(10, 6);
    for (int y = 0; y < 6; ++y)
        for (int x = 5; x < 10; ++x) step.at(x, y) = 200;
    ASSERT_EQ(sobelMagnitude(step.view(), edge.mut()), Status::Ok);
    for (int y = 0; y < 6; ++y) {
        for (int x = 0; x < 10; ++x) {
            const int expected = (x == 4 || x == 5) ? 200 : 0; // |Gx| = 4 * 200, >> 2
            ASSERT_EQ(edge.at(x, y), expected) << x << "," << y;
        }
    }
}

TEST(Sobel, ClampsAt255)
{
    Gray diag(6, 6), out(6, 6);
    for (int y = 0; y < 6; ++y)
        for (int x = 0; x < 6; ++x) diag.at(x, y) = (x + y >= 6) ? 255 : 0;
    ASSERT_EQ(sobelMagnitude(diag.view(), out.mut()), Status::Ok);
    int maxv = 0;
    for (uint8_t v : out.px) maxv = std::max<int>(maxv, v);
    EXPECT_EQ(maxv, 255); // |Gx| + |Gy| = 1020 + 1020 on the diagonal, >> 2 = 510, clamped
}

// ---------------------------------------------------------------- laplacian variance
TEST(Laplacian, ConstantIsZero)
{
    Gray g(12, 9, 0, 77);
    double v = -1;
    ASSERT_EQ(laplacianVariance(g.view(), &v), Status::Ok);
    EXPECT_DOUBLE_EQ(v, 0.0);
}

TEST(Laplacian, CheckerboardClosedForm)
{
    Gray g(4, 4);
    for (int y = 0; y < 4; ++y)
        for (int x = 0; x < 4; ++x) g.at(x, y) = ((x + y) & 1) ? 255 : 0;
    double v = 0;
    ASSERT_EQ(laplacianVariance(g.view(), &v), Status::Ok);
    // interior 2x2: two pixels with L = +1020, two with L = -1020, mean 0
    EXPECT_DOUBLE_EQ(v, 1020.0 * 1020.0);
}

TEST(Laplacian, LinearRampIsZero)
{
    Gray g(16, 16);
    for (int y = 0; y < 16; ++y)
        for (int x = 0; x < 16; ++x) g.at(x, y) = static_cast<uint8_t>(10 * x + 3 * y);
    double v = -1;
    ASSERT_EQ(laplacianVariance(g.view(), &v), Status::Ok);
    EXPECT_DOUBLE_EQ(v, 0.0); // the Laplacian of a plane is 0 everywhere
}

TEST(Laplacian, NeedsThreeByThree)
{
    Gray g(2, 5);
    double v = 0;
    EXPECT_EQ(laplacianVariance(g.view(), &v), Status::BadArgument);
    EXPECT_EQ(laplacianVariance(Gray(3, 3).view(), nullptr), Status::BadArgument);
}

// ---------------------------------------------------------------- resize
TEST(Resize, SameSizeIsIdentity)
{
    Rgba s = scene(31, 19, 3), d(31, 19);
    ASSERT_EQ(resizeBilinear(s.view(), d.mut()), Status::Ok);
    for (int y = 0; y < 19; ++y)
        for (int x = 0; x < 31; ++x)
            for (int c = 0; c < 4; ++c) ASSERT_EQ(d.at(x, y)[c], s.at(x, y)[c]);
}

TEST(Resize, ConstantStaysConstant)
{
    Rgba s(13, 7);
    for (int y = 0; y < 7; ++y)
        for (int x = 0; x < 13; ++x) s.set(x, y, 10, 120, 250, 255);
    for (auto [dw, dh] : {std::pair{5, 3}, std::pair{26, 14}, std::pair{1, 1}, std::pair{40, 2}}) {
        Rgba d(dw, dh);
        ASSERT_EQ(resizeBilinear(s.view(), d.mut()), Status::Ok);
        for (int y = 0; y < dh; ++y)
            for (int x = 0; x < dw; ++x) {
                ASSERT_EQ(d.at(x, y)[0], 10);
                ASSERT_EQ(d.at(x, y)[1], 120);
                ASSERT_EQ(d.at(x, y)[2], 250);
                ASSERT_EQ(d.at(x, y)[3], 255);
            }
    }
}

TEST(Resize, UpsampleKnownValues)
{
    // 2x1 -> 4x1: centres map to source x = -0.25, 0.25, 0.75, 1.25 -> clamp, 1/4, 3/4, clamp
    Rgba s(2, 1);
    s.set(0, 0, 0, 0, 0, 255);
    s.set(1, 0, 200, 100, 40, 255);
    Rgba d(4, 1);
    ASSERT_EQ(resizeBilinear(s.view(), d.mut()), Status::Ok);
    EXPECT_EQ(d.at(0, 0)[0], 0);
    EXPECT_EQ(d.at(1, 0)[0], 50);   // 200 * 64/256
    EXPECT_EQ(d.at(2, 0)[0], 150);  // 200 * 192/256
    EXPECT_EQ(d.at(3, 0)[0], 200);
    EXPECT_EQ(d.at(1, 0)[1], 25);
    EXPECT_EQ(d.at(2, 0)[2], 30);
}

TEST(Resize, DownsampleAveragesPairs)
{
    // 4x1 -> 2x1: centres map to source x = 0.5 and 2.5 -> mean of each pair
    Rgba s(4, 1);
    const uint8_t v[4] = {0, 100, 200, 250};
    for (int x = 0; x < 4; ++x) s.set(x, 0, v[x], v[x], v[x], 255);
    Rgba d(2, 1);
    ASSERT_EQ(resizeBilinear(s.view(), d.mut()), Status::Ok);
    EXPECT_EQ(d.at(0, 0)[0], 50);
    EXPECT_EQ(d.at(1, 0)[0], 225);
}

TEST(Resize, RejectsBadArguments)
{
    Rgba s(4, 4), d(2, 2);
    EXPECT_EQ(resizeBilinear(RgbaView{nullptr, 4, 4, 16}, d.mut()), Status::BadArgument);
    EXPECT_EQ(resizeBilinear(RgbaView{s.px.data(), 0, 4, 16}, d.mut()), Status::BadArgument);
    EXPECT_EQ(resizeBilinear(RgbaView{s.px.data(), 4, 4, 15}, d.mut()), Status::BadArgument); // stride < 4*width
    EXPECT_EQ(resizeBilinear(s.view(), RgbaMut{d.px.data(), 2, -1, 8}), Status::BadArgument);
}

// ---------------------------------------------------------------- argument checks
TEST(Arguments, SizeMismatchAndNull)
{
    Rgba s(4, 4);
    Gray g(3, 4), g4(4, 4);
    EXPECT_EQ(grayscale(s.view(), g.mut()), Status::BadArgument);
    EXPECT_EQ(gaussianBlur(g4.view(), g.mut(), 1.0f), Status::BadArgument);
    EXPECT_EQ(sobelMagnitude(g4.view(), g.mut()), Status::BadArgument);
    EXPECT_EQ(gaussianBlur(GrayView{nullptr, 4, 4, 4}, g4.mut(), 1.0f), Status::BadArgument);
    double v;
    EXPECT_EQ(blurScore(RgbaView{nullptr, 4, 4, 16}, 512, &v), Status::BadArgument);
    EXPECT_EQ(blurScore(s.view(), 512, nullptr), Status::BadArgument);
}

// ---------------------------------------------------------------- blur score
TEST(BlurScore, WorkingSize)
{
    int w, h;
    workingSize(4000, 3000, 1024, &w, &h);
    EXPECT_EQ(w, 1024); EXPECT_EQ(h, 768);
    workingSize(3000, 4000, 1024, &w, &h);
    EXPECT_EQ(w, 768); EXPECT_EQ(h, 1024);
    workingSize(800, 600, 1024, &w, &h); // never upscales
    EXPECT_EQ(w, 800); EXPECT_EQ(h, 600);
    workingSize(5000, 3, 1000, &w, &h);
    EXPECT_EQ(w, 1000); EXPECT_EQ(h, 1);
}

TEST(BlurScore, MatchesManualPipeline)
{
    Rgba s = scene(300, 200, 4);
    double score = 0;
    ASSERT_EQ(blurScore(s.view(), 150, &score), Status::Ok);
    Rgba small(150, 100);
    ASSERT_EQ(resizeBilinear(s.view(), small.mut()), Status::Ok);
    Gray g(150, 100);
    ASSERT_EQ(grayscale(small.view(), g.mut()), Status::Ok);
    double manual = 0;
    ASSERT_EQ(laplacianVariance(g.view(), &manual), Status::Ok);
    EXPECT_DOUBLE_EQ(score, manual);
}

TEST(BlurScore, FallsAsBlurIncreases)
{
    Rgba sharp = scene(640, 480, 5);
    double prev = 0;
    ASSERT_EQ(blurScore(sharp.view(), 1024, &prev), Status::Ok);
    std::cout << "[ blur score ] synthetic 640x480 scene: sigma 0 -> " << prev;
    for (float sigma : {0.8f, 1.5f, 2.5f, 4.0f}) {
        Rgba blurred = blurRgba(sharp, sigma);
        double s = 0;
        ASSERT_EQ(blurScore(blurred.view(), 1024, &s), Status::Ok);
        std::cout << ", sigma " << sigma << " -> " << s;
        EXPECT_LT(s, prev) << "sigma " << sigma;
        prev = s;
    }
    std::cout << "\n";
}

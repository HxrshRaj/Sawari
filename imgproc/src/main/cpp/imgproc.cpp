#include "imgproc.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <new>
#include <vector>

namespace sawari::img {
namespace {

bool valid(const void* data, int width, int height, int stride, int bytesPerPixel)
{
    return data != nullptr && width > 0 && height > 0 &&
           static_cast<int64_t>(stride) >= static_cast<int64_t>(width) * bytesPerPixel;
}

inline int clampi(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

// Source coordinate of destination index i in 16.16 fixed point, pixel-centre aligned:
// ((i + 0.5) * srcLen / dstLen - 0.5), clamped to [0, srcLen - 1].
inline int64_t srcCoord(int i, int srcLen, int dstLen)
{
    int64_t fx = (static_cast<int64_t>(2 * i + 1) * srcLen * 65536) / (2 * static_cast<int64_t>(dstLen)) - 32768;
    const int64_t maxFx = static_cast<int64_t>(srcLen - 1) << 16;
    if (fx < 0) fx = 0;
    if (fx > maxFx) fx = maxFx;
    return fx;
}

} // namespace

Status resizeBilinear(RgbaView src, RgbaMut dst)
{
    if (!valid(src.data, src.width, src.height, src.stride, 4) || !valid(dst.data, dst.width, dst.height, dst.stride, 4))
        return Status::BadArgument;

    std::vector<int> x0, x1, wx;
    try {
        x0.resize(dst.width); x1.resize(dst.width); wx.resize(dst.width);
    } catch (const std::bad_alloc&) {
        return Status::OutOfMemory;
    }
    for (int x = 0; x < dst.width; ++x) {
        const int64_t fx = srcCoord(x, src.width, dst.width);
        x0[x] = static_cast<int>(fx >> 16);
        x1[x] = std::min(x0[x] + 1, src.width - 1);
        wx[x] = static_cast<int>((fx & 0xFFFF) >> 8); // 0..255
    }
    for (int y = 0; y < dst.height; ++y) {
        const int64_t fy = srcCoord(y, src.height, dst.height);
        const int y0 = static_cast<int>(fy >> 16);
        const int y1 = std::min(y0 + 1, src.height - 1);
        const int wy = static_cast<int>((fy & 0xFFFF) >> 8);
        const uint8_t* r0 = src.data + static_cast<ptrdiff_t>(y0) * src.stride;
        const uint8_t* r1 = src.data + static_cast<ptrdiff_t>(y1) * src.stride;
        uint8_t* out = dst.data + static_cast<ptrdiff_t>(y) * dst.stride;
        for (int x = 0; x < dst.width; ++x) {
            const uint8_t* a = r0 + 4 * x0[x];
            const uint8_t* b = r0 + 4 * x1[x];
            const uint8_t* c = r1 + 4 * x0[x];
            const uint8_t* d = r1 + 4 * x1[x];
            const int w = wx[x];
            for (int ch = 0; ch < 4; ++ch) {
                const int top = a[ch] * (256 - w) + b[ch] * w;
                const int bot = c[ch] * (256 - w) + d[ch] * w;
                out[4 * x + ch] = static_cast<uint8_t>((top * (256 - wy) + bot * wy + 32768) >> 16);
            }
        }
    }
    return Status::Ok;
}

Status grayscale(RgbaView src, GrayMut dst)
{
    if (!valid(src.data, src.width, src.height, src.stride, 4) || !valid(dst.data, dst.width, dst.height, dst.stride, 1) ||
        src.width != dst.width || src.height != dst.height)
        return Status::BadArgument;
    for (int y = 0; y < src.height; ++y) {
        const uint8_t* in = src.data + static_cast<ptrdiff_t>(y) * src.stride;
        uint8_t* out = dst.data + static_cast<ptrdiff_t>(y) * dst.stride;
        for (int x = 0; x < src.width; ++x, in += 4)
            out[x] = static_cast<uint8_t>((77 * in[0] + 150 * in[1] + 29 * in[2] + 128) >> 8);
    }
    return Status::Ok;
}

Status gaussianKernel(float sigma, int32_t* weights, int capacity, int* taps)
{
    if (!(sigma > 0.0f) || sigma > kMaxSigma || weights == nullptr || taps == nullptr) return Status::BadArgument;
    const int radius = static_cast<int>(std::ceil(3.0 * static_cast<double>(sigma)));
    const int n = 2 * radius + 1;
    if (n > capacity) return Status::BadArgument;
    double w[kMaxTaps];
    double sum = 0.0;
    const double s = static_cast<double>(sigma);
    for (int i = 0; i < n; ++i) {
        const double d = static_cast<double>(i - radius);
        w[i] = std::exp(-(d * d) / (2.0 * s * s));
        sum += w[i];
    }
    int32_t total = 0;
    for (int i = 0; i < n; ++i) {
        weights[i] = static_cast<int32_t>(std::floor(w[i] / sum * (1 << kKernelBits) + 0.5));
        total += weights[i];
    }
    weights[radius] += (1 << kKernelBits) - total; // exact unit gain
    *taps = n;
    return Status::Ok;
}

Status gaussianBlur(GrayView src, GrayMut dst, float sigma)
{
    if (!valid(src.data, src.width, src.height, src.stride, 1) || !valid(dst.data, dst.width, dst.height, dst.stride, 1) ||
        src.width != dst.width || src.height != dst.height)
        return Status::BadArgument;
    int32_t k[kMaxTaps];
    int taps = 0;
    if (gaussianKernel(sigma, k, kMaxTaps, &taps) != Status::Ok) return Status::BadArgument;
    const int r = taps / 2;
    const int w = src.width, h = src.height;
    constexpr int32_t half = 1 << (kKernelBits - 1);

    std::vector<uint8_t> tmp;
    try {
        tmp.resize(static_cast<size_t>(w) * h);
    } catch (const std::bad_alloc&) {
        return Status::OutOfMemory;
    }
    // Horizontal pass into tmp. Interior pixels skip the edge clamp.
    for (int y = 0; y < h; ++y) {
        const uint8_t* in = src.data + static_cast<ptrdiff_t>(y) * src.stride;
        uint8_t* out = tmp.data() + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; ++x) {
            int32_t acc = half;
            if (x >= r && x + r < w) {
                const uint8_t* p = in + x - r;
                for (int t = 0; t < taps; ++t) acc += k[t] * p[t];
            } else {
                for (int t = 0; t < taps; ++t) acc += k[t] * in[clampi(x + t - r, 0, w - 1)];
            }
            out[x] = static_cast<uint8_t>(acc >> kKernelBits);
        }
    }
    // Vertical pass into dst, row by row so the inner loop runs along memory.
    std::vector<int32_t> acc;
    try {
        acc.resize(static_cast<size_t>(w));
    } catch (const std::bad_alloc&) {
        return Status::OutOfMemory;
    }
    for (int y = 0; y < h; ++y) {
        std::fill(acc.begin(), acc.end(), half);
        for (int t = 0; t < taps; ++t) {
            const uint8_t* row = tmp.data() + static_cast<size_t>(clampi(y + t - r, 0, h - 1)) * w;
            const int32_t kt = k[t];
            for (int x = 0; x < w; ++x) acc[x] += kt * row[x];
        }
        uint8_t* out = dst.data + static_cast<ptrdiff_t>(y) * dst.stride;
        for (int x = 0; x < w; ++x) out[x] = static_cast<uint8_t>(acc[x] >> kKernelBits);
    }
    return Status::Ok;
}

Status sobelMagnitude(GrayView src, GrayMut dst)
{
    if (!valid(src.data, src.width, src.height, src.stride, 1) || !valid(dst.data, dst.width, dst.height, dst.stride, 1) ||
        src.width != dst.width || src.height != dst.height)
        return Status::BadArgument;
    const int w = src.width, h = src.height;
    for (int y = 0; y < h; ++y) {
        const uint8_t* up = src.data + static_cast<ptrdiff_t>(std::max(y - 1, 0)) * src.stride;
        const uint8_t* mid = src.data + static_cast<ptrdiff_t>(y) * src.stride;
        const uint8_t* dn = src.data + static_cast<ptrdiff_t>(std::min(y + 1, h - 1)) * src.stride;
        uint8_t* out = dst.data + static_cast<ptrdiff_t>(y) * dst.stride;
        for (int x = 0; x < w; ++x) {
            const int l = std::max(x - 1, 0), rr = std::min(x + 1, w - 1);
            const int gx = (up[rr] + 2 * mid[rr] + dn[rr]) - (up[l] + 2 * mid[l] + dn[l]);
            const int gy = (dn[l] + 2 * dn[x] + dn[rr]) - (up[l] + 2 * up[x] + up[rr]);
            out[x] = static_cast<uint8_t>(std::min(255, (std::abs(gx) + std::abs(gy)) >> 2));
        }
    }
    return Status::Ok;
}

Status laplacianVariance(GrayView src, double* out)
{
    if (!valid(src.data, src.width, src.height, src.stride, 1) || out == nullptr || src.width < 3 || src.height < 3)
        return Status::BadArgument;
    int64_t sum = 0, sumSq = 0;
    for (int y = 1; y < src.height - 1; ++y) {
        const uint8_t* up = src.data + static_cast<ptrdiff_t>(y - 1) * src.stride;
        const uint8_t* mid = src.data + static_cast<ptrdiff_t>(y) * src.stride;
        const uint8_t* dn = src.data + static_cast<ptrdiff_t>(y + 1) * src.stride;
        for (int x = 1; x < src.width - 1; ++x) {
            const int64_t lap = up[x] + dn[x] + mid[x - 1] + mid[x + 1] - 4 * mid[x];
            sum += lap;
            sumSq += lap * lap;
        }
    }
    const double n = static_cast<double>(src.width - 2) * static_cast<double>(src.height - 2);
    const double mean = static_cast<double>(sum) / n;
    *out = static_cast<double>(sumSq) / n - mean * mean;
    return Status::Ok;
}

void workingSize(int width, int height, int workSize, int* outWidth, int* outHeight)
{
    const int longer = std::max(width, height);
    if (workSize <= 0 || longer <= workSize) {
        *outWidth = width;
        *outHeight = height;
        return;
    }
    *outWidth = std::max(1, static_cast<int>((static_cast<int64_t>(width) * workSize + longer / 2) / longer));
    *outHeight = std::max(1, static_cast<int>((static_cast<int64_t>(height) * workSize + longer / 2) / longer));
}

Status blurScore(RgbaView src, int workSize, double* out)
{
    if (!valid(src.data, src.width, src.height, src.stride, 4) || out == nullptr) return Status::BadArgument;
    int w = 0, h = 0;
    workingSize(src.width, src.height, workSize, &w, &h);
    if (w < 3 || h < 3) return Status::BadArgument;
    std::vector<uint8_t> rgba, gray;
    try {
        if (w != src.width || h != src.height) rgba.resize(static_cast<size_t>(w) * h * 4);
        gray.resize(static_cast<size_t>(w) * h);
    } catch (const std::bad_alloc&) {
        return Status::OutOfMemory;
    }
    RgbaView work = src;
    if (!rgba.empty()) {
        const Status s = resizeBilinear(src, RgbaMut{rgba.data(), w, h, w * 4});
        if (s != Status::Ok) return s;
        work = RgbaView{rgba.data(), w, h, w * 4};
    }
    Status s = grayscale(work, GrayMut{gray.data(), w, h, w});
    if (s != Status::Ok) return s;
    return laplacianVariance(GrayView{gray.data(), w, h, w}, out);
}

} // namespace sawari::img

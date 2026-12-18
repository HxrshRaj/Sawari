// JNI bridge between NativeImageOps.kt and the C++ kernels in imgproc.cpp.
//
// Memory rules this file follows:
//  * Bitmap pixels are only touched between AndroidBitmap_lockPixels and
//    AndroidBitmap_unlockPixels. LockedBitmap is RAII, so every return path
//    unlocks, including error paths.
//  * Java exceptions are thrown only after every bitmap has been unlocked:
//    almost no JNI call is allowed while an exception is pending, and that
//    includes the calls the unlock makes. Errors are collected in Errors and
//    thrown at the very end.
//  * If the NDK itself left an exception pending (AndroidBitmap_* returns
//    ANDROID_BITMAP_RESULT_JNI_EXCEPTION), no further JNI call is made and that
//    exception is what Kotlin sees.
//  * Direct ByteBuffers are addressed from their base address; their capacity
//    is checked against width * height before any access. Position and limit
//    are ignored. Heap (non-direct) buffers are rejected, because they have no
//    stable native address.
//  * Nothing allocated here outlives the call: no global references, no
//    cached pointers. Scratch memory (resize/blur buffers) is std::vector
//    inside the kernels and is freed on return.
#include "imgproc.h"

#include <android/bitmap.h>
#include <jni.h>

#include <optional>
#include <string>
#include <utility>

namespace {

using namespace sawari::img;

constexpr const char* kIllegalArgument = "java/lang/IllegalArgumentException";
constexpr const char* kIllegalState = "java/lang/IllegalStateException";
constexpr const char* kOutOfMemory = "java/lang/OutOfMemoryError";

struct Errors {
    const char* cls = nullptr;
    std::string message;
    void set(const char* c, std::string m)
    {
        if (cls == nullptr) {
            cls = c;
            message = std::move(m);
        }
    }
    bool any() const { return cls != nullptr; }
};

void throwPending(JNIEnv* env, const Errors& err)
{
    if (!err.any() || env->ExceptionCheck()) return; // keep an exception the NDK already raised
    jclass c = env->FindClass(err.cls);
    if (c != nullptr) {
        env->ThrowNew(c, err.message.c_str());
        env->DeleteLocalRef(c);
    }
}

void checkStatus(Errors& err, Status s, const char* what)
{
    if (s == Status::BadArgument) err.set(kIllegalArgument, std::string(what) + ": invalid image size or argument");
    else if (s == Status::OutOfMemory) err.set(kOutOfMemory, std::string(what) + ": out of native memory");
}

class LockedBitmap {
public:
    LockedBitmap(JNIEnv* env, jobject bitmap, Errors& err, const char* name) : env_(env), bitmap_(bitmap)
    {
        if (bitmap == nullptr) {
            err.set(kIllegalArgument, std::string(name) + " is null");
            return;
        }
        int rc = AndroidBitmap_getInfo(env, bitmap, &info_);
        if (rc != ANDROID_BITMAP_RESULT_SUCCESS) {
            err.set(kIllegalState, std::string(name) + ": AndroidBitmap_getInfo failed (" + std::to_string(rc) + ")");
            return;
        }
        if (info_.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            err.set(kIllegalArgument, std::string(name) + " must be Bitmap.Config.ARGB_8888");
            return;
        }
        void* pixels = nullptr;
        rc = AndroidBitmap_lockPixels(env, bitmap, &pixels);
        if (rc != ANDROID_BITMAP_RESULT_SUCCESS || pixels == nullptr) {
            err.set(kIllegalState, std::string(name) + ": could not lock pixels (recycled bitmap?) (" + std::to_string(rc) + ")");
            return;
        }
        pixels_ = static_cast<uint8_t*>(pixels);
    }
    ~LockedBitmap()
    {
        if (pixels_ != nullptr) AndroidBitmap_unlockPixels(env_, bitmap_);
    }
    LockedBitmap(const LockedBitmap&) = delete;
    LockedBitmap& operator=(const LockedBitmap&) = delete;

    bool ok() const { return pixels_ != nullptr; }
    int width() const { return static_cast<int>(info_.width); }
    int height() const { return static_cast<int>(info_.height); }
    RgbaView view() const { return {pixels_, width(), height(), static_cast<int>(info_.stride)}; }
    RgbaMut mut() const { return {pixels_, width(), height(), static_cast<int>(info_.stride)}; }

private:
    JNIEnv* env_;
    jobject bitmap_;
    AndroidBitmapInfo info_{};
    uint8_t* pixels_ = nullptr;
};

uint8_t* directGray(JNIEnv* env, jobject buffer, int width, int height, Errors& err, const char* name)
{
    if (err.any()) return nullptr;
    if (buffer == nullptr) {
        err.set(kIllegalArgument, std::string(name) + " is null");
        return nullptr;
    }
    if (width <= 0 || height <= 0) {
        err.set(kIllegalArgument, std::string(name) + ": width and height must be positive");
        return nullptr;
    }
    void* address = env->GetDirectBufferAddress(buffer);
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (address == nullptr || capacity < 0) {
        err.set(kIllegalArgument, std::string(name) + " must be a direct ByteBuffer (ByteBuffer.allocateDirect)");
        return nullptr;
    }
    if (capacity < static_cast<jlong>(width) * height) {
        err.set(kIllegalArgument, std::string(name) + " holds " + std::to_string(capacity) + " bytes, needs " +
                                      std::to_string(static_cast<jlong>(width) * height));
        return nullptr;
    }
    return static_cast<uint8_t*>(address);
}

bool overlaps(const uint8_t* a, const uint8_t* b, size_t n) { return a < b + n && b < a + n; }

// ------------------------------------------------------------------ natives
void nativeResize(JNIEnv* env, jclass, jobject src, jobject dst)
{
    Errors err;
    {
        LockedBitmap s(env, src, err, "src");
        std::optional<LockedBitmap> d;
        if (s.ok()) d.emplace(env, dst, err, "dst");
        if (s.ok() && d && d->ok()) checkStatus(err, resizeBilinear(s.view(), d->mut()), "resize");
    } // unlocked here
    throwPending(env, err);
}

void nativeGrayscale(JNIEnv* env, jclass, jobject src, jobject dst)
{
    Errors err;
    {
        LockedBitmap s(env, src, err, "src");
        if (s.ok()) {
            uint8_t* out = directGray(env, dst, s.width(), s.height(), err, "dst");
            if (out != nullptr) checkStatus(err, grayscale(s.view(), GrayMut{out, s.width(), s.height(), s.width()}), "grayscale");
        }
    }
    throwPending(env, err);
}

void nativeGaussianBlur(JNIEnv* env, jclass, jobject src, jobject dst, jint width, jint height, jfloat sigma)
{
    Errors err;
    const uint8_t* in = directGray(env, src, width, height, err, "src");
    uint8_t* out = directGray(env, dst, width, height, err, "dst");
    if (in != nullptr && out != nullptr) {
        if (overlaps(in, out, static_cast<size_t>(width) * height)) {
            err.set(kIllegalArgument, "src and dst must not overlap");
        } else {
            checkStatus(err, gaussianBlur(GrayView{in, width, height, width}, GrayMut{out, width, height, width}, sigma),
                        "gaussianBlur (sigma must be in (0, 10])");
        }
    }
    throwPending(env, err);
}

void nativeSobel(JNIEnv* env, jclass, jobject src, jobject dst, jint width, jint height)
{
    Errors err;
    const uint8_t* in = directGray(env, src, width, height, err, "src");
    uint8_t* out = directGray(env, dst, width, height, err, "dst");
    if (in != nullptr && out != nullptr) {
        if (overlaps(in, out, static_cast<size_t>(width) * height)) err.set(kIllegalArgument, "src and dst must not overlap");
        else checkStatus(err, sobelMagnitude(GrayView{in, width, height, width}, GrayMut{out, width, height, width}), "sobel");
    }
    throwPending(env, err);
}

jdouble nativeLaplacianVariance(JNIEnv* env, jclass, jobject src, jint width, jint height)
{
    Errors err;
    double v = 0.0;
    const uint8_t* in = directGray(env, src, width, height, err, "src");
    if (in != nullptr) checkStatus(err, laplacianVariance(GrayView{in, width, height, width}, &v), "laplacianVariance (needs 3x3)");
    throwPending(env, err);
    return v;
}

jdouble nativeBlurScore(JNIEnv* env, jclass, jobject bitmap, jint workSize)
{
    Errors err;
    double v = 0.0;
    {
        LockedBitmap b(env, bitmap, err, "bitmap");
        if (b.ok()) checkStatus(err, blurScore(b.view(), workSize, &v), "blurScore (image must be at least 3x3)");
    }
    throwPending(env, err);
    return v;
}

const JNINativeMethod kMethods[] = {
    {"nativeResize", "(Landroid/graphics/Bitmap;Landroid/graphics/Bitmap;)V", reinterpret_cast<void*>(nativeResize)},
    {"nativeGrayscale", "(Landroid/graphics/Bitmap;Ljava/nio/ByteBuffer;)V", reinterpret_cast<void*>(nativeGrayscale)},
    {"nativeGaussianBlur", "(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;IIF)V", reinterpret_cast<void*>(nativeGaussianBlur)},
    {"nativeSobel", "(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;II)V", reinterpret_cast<void*>(nativeSobel)},
    {"nativeLaplacianVariance", "(Ljava/nio/ByteBuffer;II)D", reinterpret_cast<void*>(nativeLaplacianVariance)},
    {"nativeBlurScore", "(Landroid/graphics/Bitmap;I)D", reinterpret_cast<void*>(nativeBlurScore)},
};

} // namespace

// Registering explicitly (instead of relying on Java_... symbol names) means a signature mismatch fails loudly
// at System.loadLibrary time, and only JNI_OnLoad needs to be exported.
extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*)
{
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = env->FindClass("com/hxrsh/sawari/imgproc/NativeImageOps");
    if (cls == nullptr) return JNI_ERR;
    const jint rc = env->RegisterNatives(cls, kMethods, sizeof(kMethods) / sizeof(kMethods[0]));
    env->DeleteLocalRef(cls);
    return rc == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}

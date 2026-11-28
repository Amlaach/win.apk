// native_window.cpp -- see native_window.h.

#include "native_window.h"

#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include <jni.h>

#include "winapk/guest_abi.h"
#include "winapk/guest_jni.h"

namespace winapk::host {

namespace {

// AHardwareBuffer/ANativeWindow formats (android/native_window.h).
constexpr int32_t kRgba8888 = 1, kRgb888 = 3, kRgb565 = 4;  // RGBX_8888 is 2

// What the guest holds as ANativeWindow*. Only the runtime reads it; the
// magic tells it from a pointer the app made up.
struct NativeWindow {
    uint32_t magic = 0x57444e57;  // 'WNDW'
    int32_t buf_w = 0, buf_h = 0, format = kRgba8888;
    jobject surface = nullptr;  // global ref, for ANativeWindow_toSurface
    std::vector<uint8_t> locked;
    int32_t locked_w = 0, locked_h = 0, locked_format = 0;
    bool is_locked = false;
    // A SurfaceTexture's window (native_window.h): the stream (global ref; null
    // for the screen's window and once the last reference is dropped) and the
    // references the app and its EGL surfaces hold.
    jobject texture = nullptr;
    int refs = 0;
};

NativeWindow g_window;
std::mutex g_lock;
// The SurfaceTextures' windows. One is never freed, only let go of (its
// stream's reference dropped): an app that drops more references than it took,
// or keeps using the pointer, then reaches a window that draws nowhere rather
// than freed memory. A window per stream ever made, a few hundred bytes each.
std::vector<NativeWindow*> g_textures;  // under g_lock
JavaVM* g_vm = nullptr;

// android/native_window.h's ANativeWindow_Buffer and android/rect.h's ARect.
struct GuestBuffer {
    int32_t width, height, stride, format;
    void* bits;
    uint32_t reserved[6];
};
struct GuestRect {
    int32_t left, top, right, bottom;
};

JNIEnv* host_env() {
    if (!g_vm) return nullptr;
    JNIEnv* env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("winapk-native-window"), nullptr};
    if (g_vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&env), &args) != JNI_OK) return nullptr;
    return env;
}

NativeWindow* ours(const void* window) {
    if (window == &g_window) return &g_window;
    if (!window) return nullptr;
    std::lock_guard<std::mutex> hold(g_lock);
    for (NativeWindow* w : g_textures) {
        if (w == window) return w;
    }
    return nullptr;
}

// SurfaceTexture.macapkGetDefaultWidth/Height: the size setDefaultBufferSize
// gave the stream (a TextureView gives its own size), 0 when never set.
bool texture_default_size(jobject texture, int* w, int* h) {
    JNIEnv* env = host_env();
    if (!env || !texture) return false;
    jclass cls = env->GetObjectClass(texture);
    jmethodID gw = cls ? env->GetMethodID(cls, "macapkGetDefaultWidth", "()I") : nullptr;
    jmethodID gh = cls ? env->GetMethodID(cls, "macapkGetDefaultHeight", "()I") : nullptr;
    bool ok = false;
    if (gw && gh) {
        *w = env->CallIntMethod(texture, gw);
        *h = env->CallIntMethod(texture, gh);
        ok = !env->ExceptionCheck();
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (cls) env->DeleteLocalRef(cls);
    return ok;
}

// g_lock held.
void size_of(const NativeWindow& win, int* w, int* h) {
    if (win.buf_w > 0 && win.buf_h > 0) {
        *w = win.buf_w;
        *h = win.buf_h;
    } else if (&win != &g_window) {
        // A stream's window has the stream's default buffer size; BufferQueueCore's is 1x1.
        if (!texture_default_size(win.texture, w, h) || *w <= 0 || *h <= 0) *w = *h = 1;
    } else if (!content_pixel_size(w, h)) {
        // Before the first render tick: upstream's default phone size.
        *w = 720;
        *h = 1280;
    }
}

int bytes_per_pixel(int32_t format) { return format == kRgb565 ? 2 : format == kRgb888 ? 3 : 4; }

// The SurfaceTexture a Surface was built on (Surface.macapkGetSurfaceTexture), as a local ref; null
// for a SurfaceView's Surface and any other.
jobject texture_of(JNIEnv* env, jobject surface) {
    jclass cls = env->GetObjectClass(surface);
    jmethodID get = cls ? env->GetMethodID(cls, "macapkGetSurfaceTexture", "()Landroid/graphics/SurfaceTexture;")
                        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jobject texture = get ? env->CallObjectMethod(surface, get) : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        texture = nullptr;
    }
    if (cls) env->DeleteLocalRef(cls);
    return texture;
}

// The window of a SurfaceTexture's Surface: the stream's own, made at its first Surface.
void* texture_window(JNIEnv* env, jobject surface, jobject texture) {
    std::lock_guard<std::mutex> hold(g_lock);
    for (NativeWindow* w : g_textures) {
        if (w->texture && env->IsSameObject(w->texture, texture)) {
            ++w->refs;
            return w;
        }
    }
    auto* w = new NativeWindow;
    w->texture = env->NewGlobalRef(texture);
    w->surface = env->NewGlobalRef(surface);
    w->refs = 1;
    g_textures.push_back(w);
    if (g_textures.size() == 1) {
        std::fprintf(stderr, "[win.apk] native window: a SurfaceTexture's Surface gets a window of its own (its "
                             "frames go to the stream, not the screen)\n");
    }
    return w;
}

// ---- the guest's ANativeWindow_* ---------------------------------------------

void* from_surface(JNIEnv* env, jobject surface) {
    if (!env || !surface) return nullptr;
    if (!g_vm) env->GetJavaVM(&g_vm);
    if (jobject texture = texture_of(env, surface)) {
        void* w = texture_window(env, surface, texture);
        env->DeleteLocalRef(texture);
        return w;
    }
    {
        std::lock_guard<std::mutex> hold(g_lock);
        if (g_window.surface) env->DeleteGlobalRef(g_window.surface);
        g_window.surface = env->NewGlobalRef(surface);
    }
    // The owning SurfaceView now composites under its window and punches its
    // hole, as upstream's fromSurface tells it.
    jclass cls = env->GetObjectClass(surface);
    jmethodID note = cls ? env->GetMethodID(cls, "macapkNoteNativeWindowConsumer", "()V") : nullptr;
    if (note) env->CallVoidMethod(surface, note);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (cls) env->DeleteLocalRef(cls);
    return &g_window;
}

void acquire(const void* window) {
    NativeWindow* w = ours(window);
    if (!w || w == &g_window) return;
    std::lock_guard<std::mutex> hold(g_lock);
    if (w->texture) ++w->refs;
}

// The last reference lets the stream go; the window stays, drawing nowhere.
void release(const void* window) {
    NativeWindow* w = ours(window);
    if (!w || w == &g_window) return;
    jobject texture = nullptr, surface = nullptr;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        if (!w->texture || --w->refs > 0) return;
        texture = w->texture;
        surface = w->surface;
        w->texture = w->surface = nullptr;
    }
    if (JNIEnv* env = host_env()) {
        env->DeleteGlobalRef(texture);
        if (surface) env->DeleteGlobalRef(surface);
    }
}

// Straight (non-premultiplied) alpha, as a SurfaceTexture's frames hold it.
uint32_t unpremultiply(uint32_t p) {
    const uint32_t a = p >> 24;
    if (a == 0xff) return p;
    if (a == 0) return 0;
    const uint32_t r = (((p >> 16) & 0xff) * 255 + a / 2) / a, g = (((p >> 8) & 0xff) * 255 + a / 2) / a,
                   b = ((p & 0xff) * 255 + a / 2) / a;
    return a << 24 | (r > 255 ? 255 : r) << 16 | (g > 255 ? 255 : g) << 8 | (b > 255 ? 255 : b);
}

// SurfaceTexture.macapkQueueProducerFrame: the BufferQueue's queueBuffer. The rows are top-down, so
// the frame's transform is GLConsumer's flip, as a GL consumer's getTransformMatrix reports it
// (GLConsumerUtils.cpp's mtxFlipV; MacApkGlWindow queues the same).
void texture_frame(NativeWindow* win, const uint32_t* argb, int w, int h) {
    JNIEnv* env = host_env();
    if (!env || !argb || w <= 0 || h <= 0) return;
    jobject texture = nullptr;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        if (win->texture) texture = env->NewLocalRef(win->texture);
    }
    if (!texture) return;
    const size_t n = static_cast<size_t>(w) * h;
    jintArray pixels = env->NewIntArray(static_cast<jsize>(n));
    jfloatArray transform = env->NewFloatArray(16);
    jclass cls = env->GetObjectClass(texture);
    jmethodID queue =
        cls ? env->GetMethodID(cls, "macapkQueueProducerFrame", "([IIII[FLjava/util/function/Consumer;Z)V") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (pixels && transform && queue) {
        if (jint* dst = static_cast<jint*>(env->GetPrimitiveArrayCritical(pixels, nullptr))) {
            for (size_t i = 0; i < n; ++i) dst[i] = static_cast<jint>(unpremultiply(argb[i]));
            env->ReleasePrimitiveArrayCritical(pixels, dst, 0);
        }
        static const jfloat kFlipV[16] = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};
        env->SetFloatArrayRegion(transform, 0, 16, kFlipV);
        env->CallVoidMethod(texture, queue, pixels, static_cast<jint>(w), static_cast<jint>(h), static_cast<jint>(w),
                            transform, nullptr, JNI_TRUE);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (cls) env->DeleteLocalRef(cls);
    if (transform) env->DeleteLocalRef(transform);
    if (pixels) env->DeleteLocalRef(pixels);
    env->DeleteLocalRef(texture);
}

WINAPK_GUEST_ABI void* ANativeWindow_fromSurface(JNIEnv* guest_env, jobject surface) {
    return from_surface(winapk::host_env_of(guest_env), surface);
}

WINAPK_GUEST_ABI jobject ANativeWindow_toSurface(JNIEnv* guest_env, void* window) {
    JNIEnv* env = winapk::host_env_of(guest_env);
    NativeWindow* w = ours(window);
    std::lock_guard<std::mutex> hold(g_lock);
    return env && w && w->surface ? env->NewLocalRef(w->surface) : nullptr;
}

WINAPK_GUEST_ABI void ANativeWindow_acquire(void* window) { acquire(window); }
WINAPK_GUEST_ABI void ANativeWindow_release(void* window) { release(window); }

WINAPK_GUEST_ABI int32_t ANativeWindow_getWidth(void* window) {
    NativeWindow* win = ours(window);
    if (!win) return -22;  // -EINVAL
    int w = 0, h = 0;
    size_of(*win, &w, &h);
    return w;
}

WINAPK_GUEST_ABI int32_t ANativeWindow_getHeight(void* window) {
    NativeWindow* win = ours(window);
    if (!win) return -22;
    int w = 0, h = 0;
    size_of(*win, &w, &h);
    return h;
}

WINAPK_GUEST_ABI int32_t ANativeWindow_getFormat(void* window) {
    NativeWindow* win = ours(window);
    return win ? win->format : -22;
}

// 0 for a dimension or the format keeps the window's own (AOSP).
WINAPK_GUEST_ABI int32_t ANativeWindow_setBuffersGeometry(void* window, int32_t w, int32_t h, int32_t format) {
    NativeWindow* win = ours(window);
    if (!win || (w == 0) != (h == 0) || w < 0 || h < 0) return -22;
    std::lock_guard<std::mutex> hold(g_lock);
    win->buf_w = w;
    win->buf_h = h;
    win->format = format ? format : kRgba8888;
    return 0;
}

// Software rendering: the app draws into a buffer the runtime owns, then posts.
WINAPK_GUEST_ABI int32_t ANativeWindow_lock(void* window, GuestBuffer* out, GuestRect* dirty) {
    NativeWindow* win = ours(window);
    if (!win || !out) return -22;
    std::lock_guard<std::mutex> hold(g_lock);
    if (win->is_locked) return -22;
    int w = 0, h = 0;
    size_of(*win, &w, &h);
    win->locked_w = w;
    win->locked_h = h;
    win->locked_format = win->format;
    win->locked.resize(static_cast<size_t>(w) * h * bytes_per_pixel(win->format));
    win->is_locked = true;
    out->width = w;
    out->height = h;
    out->stride = w;
    out->format = win->format;
    out->bits = win->locked.data();
    std::memset(out->reserved, 0, sizeof(out->reserved));
    // The whole buffer is handed back, so it all counts as dirty.
    if (dirty) *dirty = GuestRect{0, 0, w, h};
    return 0;
}

WINAPK_GUEST_ABI int32_t ANativeWindow_unlockAndPost(void* window) {
    NativeWindow* win = ours(window);
    if (!win) return -22;
    thread_local std::vector<uint32_t> argb;
    int w = 0, h = 0;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        if (!win->is_locked) return -22;
        win->is_locked = false;
        w = win->locked_w;
        h = win->locked_h;
        const size_t n = static_cast<size_t>(w) * h;
        argb.resize(n);
        const uint8_t* src = win->locked.data();
        switch (win->locked_format) {
            case kRgb565:
                for (size_t i = 0; i < n; ++i) {
                    const uint16_t p = static_cast<uint16_t>(src[i * 2] | (src[i * 2 + 1] << 8));
                    const uint32_t r = (p >> 11) & 0x1f, g = (p >> 5) & 0x3f, b = p & 0x1f;
                    argb[i] = 0xff000000u | ((r << 3 | r >> 2) << 16) | ((g << 2 | g >> 4) << 8) | (b << 3 | b >> 2);
                }
                break;
            case kRgb888:
                for (size_t i = 0; i < n; ++i) {
                    argb[i] = 0xff000000u | (src[i * 3] << 16) | (src[i * 3 + 1] << 8) | src[i * 3 + 2];
                }
                break;
            default: {  // RGBA_8888, RGBX_8888: bytes R, G, B, A
                // A stream keeps RGBA_8888's alpha (a TextureView over other views); the screen's
                // layer is opaque.
                const bool alpha = win != &g_window && win->locked_format == kRgba8888;
                for (size_t i = 0; i < n; ++i) {
                    const uint32_t a = alpha ? static_cast<uint32_t>(src[i * 4 + 3]) << 24 : 0xff000000u;
                    argb[i] = a | (src[i * 4] << 16) | (src[i * 4 + 1] << 8) | src[i * 4 + 2];
                }
                break;
            }
        }
    }
    if (win != &g_window) {
        texture_frame(win, argb.data(), w, h);
        return 0;
    }
    guest_frame_present(argb.data(), w, h);
    return 0;
}

// Pacing and transforms the window does not need; AOSP's "OK".
WINAPK_GUEST_ABI int32_t ANativeWindow_setFrameRate(void*, float, int8_t) { return 0; }
WINAPK_GUEST_ABI int32_t ANativeWindow_setFrameRateWithChangeStrategy(void*, float, int8_t, int8_t) { return 0; }
WINAPK_GUEST_ABI int32_t ANativeWindow_setBuffersTransform(void*, int32_t) { return 0; }
WINAPK_GUEST_ABI int32_t ANativeWindow_setBuffersDataSpace(void*, int32_t) { return 0; }
WINAPK_GUEST_ABI int32_t ANativeWindow_getBuffersDataSpace(void*) { return 0; }
WINAPK_GUEST_ABI int32_t ANativeWindow_getBuffersDefaultDataSpace(void*) { return 0; }
WINAPK_GUEST_ABI void ANativeWindow_tryAllocateBuffers(void*) {}

#define WINAPK_NW(fn) {#fn, reinterpret_cast<void*>(&fn)}
const std::unordered_map<std::string, void*> kSymbols = {
    WINAPK_NW(ANativeWindow_fromSurface), WINAPK_NW(ANativeWindow_toSurface),
    WINAPK_NW(ANativeWindow_acquire), WINAPK_NW(ANativeWindow_release),
    WINAPK_NW(ANativeWindow_getWidth), WINAPK_NW(ANativeWindow_getHeight),
    WINAPK_NW(ANativeWindow_getFormat), WINAPK_NW(ANativeWindow_setBuffersGeometry),
    WINAPK_NW(ANativeWindow_lock), WINAPK_NW(ANativeWindow_unlockAndPost),
    WINAPK_NW(ANativeWindow_setFrameRate), WINAPK_NW(ANativeWindow_setFrameRateWithChangeStrategy),
    WINAPK_NW(ANativeWindow_setBuffersTransform), WINAPK_NW(ANativeWindow_setBuffersDataSpace),
    WINAPK_NW(ANativeWindow_getBuffersDataSpace), WINAPK_NW(ANativeWindow_getBuffersDefaultDataSpace),
    WINAPK_NW(ANativeWindow_tryAllocateBuffers),
};

}  // namespace

bool native_window_buffer_size(const void* window, int* w, int* h) {
    NativeWindow* win = ours(window);
    if (!win) return false;
    std::lock_guard<std::mutex> hold(g_lock);
    size_of(*win, w, h);
    return true;
}

const void* native_window_handle() { return &g_window; }

bool native_window_is_texture(const void* window) {
    NativeWindow* w = ours(window);
    return w && w != &g_window;
}

bool native_window_is_ours(const void* window) { return ours(window) != nullptr; }

void native_window_texture_frame(const void* window, const uint32_t* argb, int w, int h) {
    NativeWindow* win = ours(window);
    if (win && win != &g_window) texture_frame(win, argb, w, h);
}

void native_window_acquire(const void* window) { acquire(window); }
void native_window_release(const void* window) { release(window); }

bool native_window_has_geometry() {
    std::lock_guard<std::mutex> hold(g_lock);
    return g_window.buf_w > 0 && g_window.buf_h > 0;
}

void* native_window_resolve(const char* name) {
    auto it = kSymbols.find(name);
    return it == kSymbols.end() ? nullptr : it->second;
}

void* native_window_for_surface(JNIEnv* env, jobject surface) { return from_surface(env, surface); }

}  // namespace winapk::host

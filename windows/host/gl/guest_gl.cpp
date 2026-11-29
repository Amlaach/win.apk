// guest_gl.cpp -- libEGL, libGLESv1_CM, libGLESv2 and libGLESv3 for an app's
// native code, on ANGLE.
//
// Most functions are plain: guest_gl.inc (tools/gen_gl_stubs.py) wraps each
// forwarder of gl_stubs.inc in a System V function. The ones here differ from
// upstream's straight dlsym into ANGLE because Windows has no layer to render
// a window surface into:
//
//   * eglGetDisplay hands out the framework's own display, so the app shares
//     its ANGLE backend, and eglTerminate leaves it running;
//   * a window surface is a pbuffer that holds the native window
//     (native_window.h) in either orientation, grown when the window outgrows
//     it (the user resized the window), and eglSwapBuffers reads the window's
//     part back and presents it as the guest layer: the readback upstream's
//     "offscreen decouple" path does, here the only path;
//   * eglChooseConfig asks for pbuffer configs instead of window ones and drops
//     the Android-only attributes ANGLE rejects (upstream drops
//     EGL_RECORDABLE_ANDROID too);
//   * eglSwapBuffers on a window surface returns at the display's rate for its
//     swap interval (eglSwapInterval, 1 unless the app sets it), as a
//     BufferQueue that SurfaceFlinger empties once per vsync makes it on a
//     device (swap_pacing.h); a pbuffer has no vsync of its own;
//   * eglGetProcAddress answers with the System V functions, and the debug
//     callback, which ANGLE would call with the Microsoft convention, is not
//     installed.

#include <chrono>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include <GLES3/gl32.h>
#include <GLES2/gl2ext.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>

#include <windows.h>

#include "winapk/guest_abi.h"

#include "gl/gl_loader.h"
#include "gl/gl_surface.h"
#include "gl/gl_turn.h"
#include "gl/guest_gl_extensions.h"
#include "native_window.h"
#include "swap_pacing.h"

typedef khronos_int32_t GLclampx;

namespace winapk::host {

namespace {

#include "gl/guest_gl.inc"

constexpr EGLint kRecordableAndroid = 0x3142, kFramebufferTargetAndroid = 0x3147;

// A window surface's pbuffer is square, its side the window's longer one, so
// the window can turn (an app asking for landscape after making its surface,
// as SDL does) without a new surface: the app sees the live window size from
// eglQuerySurface, draws from the bottom-left corner (GL's origin), and that
// corner is what eglSwapBuffers reads back.
//
// The window can also grow past the pbuffer: the user drags the window's
// edge or maximizes it, and the app's surface (the window's size in pixels,
// win32_window.h) grows with it. On Android the EGLSurface is the window and
// simply has the new size. Here the pbuffer behind the handle is replaced by
// a larger one (grow), on the app's own GL thread, in eglMakeCurrent or
// eglSwapBuffers: the handle the app holds -- the first pbuffer, kept alive
// so that ANGLE never hands its address out again -- stays the same, and the
// EGL calls that take a surface translate it to the pbuffer behind it
// (real_of). Until the growth the frame is read from the part that fits; one
// frame is cut, the next is whole.
struct WindowSurface {
    const void* window = nullptr;
    EGLConfig config = nullptr;
    EGLSurface real = EGL_NO_SURFACE;  // the pbuffer behind the handle; the handle itself at first
    int side = 0;
    // A Java GL thread's window on a SurfaceView (surface_view_window_create):
    // its handle is bound by EGL14 itself, which knows no pbuffer behind it,
    // so it is never replaced by a larger one.
    bool fixed = false;
    // eglSwapInterval's, clamped to the config's range: the vsync periods a
    // presenting swap takes (swap_pacing.h). EGL's default is 1.
    int interval = 1;
};

// The window's size: what the app should draw (eglQuerySurface) and what the
// surface has to hold.
void window_size(const WindowSurface& ws, int* w, int* h) {
    if (!native_window_buffer_size(ws.window, w, h)) *w = *h = ws.side;
}

// The part of the window the pbuffer holds, which is what a frame reads back.
void live_size(const WindowSurface& ws, int* w, int* h) {
    window_size(ws, w, h);
    *w = *w < ws.side ? *w : ws.side;
    *h = *h < ws.side ? *h : ws.side;
}
std::mutex g_lock;
std::unordered_map<EGLSurface, WindowSurface> g_window_surfaces;  // by the handle the app holds

// The pbuffer behind a surface handle; other surfaces are their own.
EGLSurface real_of(EGLSurface handle) {
    std::lock_guard<std::mutex> hold(g_lock);
    auto it = g_window_surfaces.find(handle);
    return it == g_window_surfaces.end() ? handle : it->second.real;
}

// The handle whose pbuffer `real` is; other surfaces are their own.
EGLSurface handle_of(EGLSurface real) {
    std::lock_guard<std::mutex> hold(g_lock);
    for (const auto& [handle, ws] : g_window_surfaces) {
        if (ws.real == real) return handle;
    }
    return real;
}

// A pbuffer side for a window of w x h: the longer side, in steps of 256 so
// that a drag does not make one per pixel, and never smaller than before.
int side_for(int w, int h, int at_least) {
    const int need = (w > h ? w : h) + 255 & ~255;
    return need > at_least ? need : at_least;
}

// Replaces the pbuffer behind `handle` by one that holds the window when the
// window outgrew it. g_lock held. When the old pbuffer is current on this
// thread (eglSwapBuffers), the new one takes its place; eglMakeCurrent makes
// the new one current itself right after.
void grow(EGLDisplay dpy, EGLSurface handle, WindowSurface& ws) {
    int w = 0, h = 0;
    window_size(ws, &w, &h);
    if (w <= ws.side && h <= ws.side) return;
    const int side = side_for(w, h, ws.side);
    const EGLint attribs[] = {EGL_WIDTH, side, EGL_HEIGHT, side, EGL_NONE};
    EGLSurface s = eglCreatePbufferSurface(dpy, ws.config, attribs);
    if (s == EGL_NO_SURFACE) {
        std::fprintf(stderr, "[win.apk] GL: the app's window surface could not grow to %dx%d (0x%x)\n", side, side,
                     eglGetError());
        return;
    }
    const EGLSurface draw = eglGetCurrentSurface(EGL_DRAW), read = eglGetCurrentSurface(EGL_READ);
    if (draw == ws.real || read == ws.real) {
        if (!eglMakeCurrent(dpy, draw == ws.real ? s : draw, read == ws.real ? s : read, eglGetCurrentContext())) {
            std::fprintf(stderr, "[win.apk] GL: the grown window surface could not be made current (0x%x)\n",
                         eglGetError());
            eglDestroySurface(dpy, s);
            return;
        }
    }
    if (ws.real != handle) eglDestroySurface(dpy, ws.real);
    std::fprintf(stderr, "[win.apk] GL: the app's window surface grew to a %dx%d pbuffer for a %dx%d window\n", side,
                 side, w, h);
    ws.real = s;
    ws.side = side;
}

EGLDisplay shared_display() { return static_cast<EGLDisplay>(gl_shared_display()); }

WINAPK_GUEST_ABI EGLDisplay guest_eglGetDisplay(EGLNativeDisplayType) {
    EGLDisplay d = shared_display();
    return d ? d : EGL_NO_DISPLAY;
}

WINAPK_GUEST_ABI EGLDisplay guest_eglGetPlatformDisplay(EGLenum, void*, const EGLAttrib*) {
    return guest_eglGetDisplay(EGL_DEFAULT_DISPLAY);
}

WINAPK_GUEST_ABI EGLDisplay guest_eglGetPlatformDisplayEXT(EGLenum, void*, const EGLint*) {
    return guest_eglGetDisplay(EGL_DEFAULT_DISPLAY);
}

// The shared display is initialized already; this reports its version.
WINAPK_GUEST_ABI EGLBoolean guest_eglInitialize(EGLDisplay dpy, EGLint* major, EGLint* minor) {
    return eglInitialize(dpy, major, minor);
}

// The framework renders on the same display, so it stays up. The app's
// surfaces and contexts are its own to destroy, as on a device whose
// eglTerminate is reference-counted (AOSP's, upstream's).
WINAPK_GUEST_ABI EGLBoolean guest_eglTerminate(EGLDisplay dpy) {
    return dpy == shared_display() ? EGL_TRUE : eglTerminate(dpy);
}

WINAPK_GUEST_ABI EGLBoolean guest_eglChooseConfig(EGLDisplay dpy, const EGLint* attribs, EGLConfig* configs,
                                                  EGLint size, EGLint* count) {
    std::vector<EGLint> a;
    bool surface_type = false;
    for (const EGLint* p = attribs; p && *p != EGL_NONE; p += 2) {
        if (p[0] == kRecordableAndroid || p[0] == kFramebufferTargetAndroid) continue;
        EGLint value = p[1];
        if (p[0] == EGL_SURFACE_TYPE) {
            surface_type = true;
            if (value != EGL_DONT_CARE && (value & EGL_WINDOW_BIT)) value = (value & ~EGL_WINDOW_BIT) | EGL_PBUFFER_BIT;
        }
        a.push_back(p[0]);
        a.push_back(value);
    }
    // EGL_SURFACE_TYPE defaults to EGL_WINDOW_BIT.
    if (!surface_type) {
        a.push_back(EGL_SURFACE_TYPE);
        a.push_back(EGL_PBUFFER_BIT);
    }
    a.push_back(EGL_NONE);
    return eglChooseConfig(dpy, a.data(), configs, size, count);
}

EGLSurface create_window_surface(EGLDisplay dpy, EGLConfig config, const void* window) {
    int w = 0, h = 0;
    if (!native_window_buffer_size(window, &w, &h)) {
        std::fprintf(stderr, "[win.apk] GL: eglCreateWindowSurface on a window the runtime did not make\n");
        return EGL_NO_SURFACE;
    }
    const int side = side_for(w, h, 0);
    const EGLint attribs[] = {EGL_WIDTH, side, EGL_HEIGHT, side, EGL_NONE};
    EGLSurface s = eglCreatePbufferSurface(dpy, config, attribs);
    if (s == EGL_NO_SURFACE) {
        std::fprintf(stderr, "[win.apk] GL: the app's window surface (%dx%d) failed (0x%x)\n", w, h, eglGetError());
        return s;
    }
    const bool texture = native_window_is_texture(window);
    std::fprintf(stderr, "[win.apk] GL: the app's window surface is a %dx%d pbuffer, showing %dx%d%s\n", side, side, w,
                 h, texture ? " (a SurfaceTexture's window: its frames go to the stream)" : "");
    // The surface holds its window, as Android's EGL surface does (a SurfaceTexture's window lets
    // its stream go when nothing holds it).
    native_window_acquire(window);
    std::lock_guard<std::mutex> hold(g_lock);
    g_window_surfaces[s] = WindowSurface{window, config, s, side};
    return s;
}

WINAPK_GUEST_ABI EGLSurface guest_eglCreateWindowSurface(EGLDisplay dpy, EGLConfig config, EGLNativeWindowType win,
                                                         const EGLint*) {
    return create_window_surface(dpy, config, reinterpret_cast<const void*>(win));
}

WINAPK_GUEST_ABI EGLSurface guest_eglCreatePlatformWindowSurface(EGLDisplay dpy, EGLConfig config, void* win,
                                                                 const EGLAttrib*) {
    return create_window_surface(dpy, config, win);
}

WINAPK_GUEST_ABI EGLSurface guest_eglCreatePlatformWindowSurfaceEXT(EGLDisplay dpy, EGLConfig config, void* win,
                                                                    const EGLint*) {
    return create_window_surface(dpy, config, win);
}

WINAPK_GUEST_ABI EGLBoolean guest_eglDestroySurface(EGLDisplay dpy, EGLSurface surface) {
    const void* window = nullptr;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        auto it = g_window_surfaces.find(surface);
        if (it != g_window_surfaces.end()) {
            if (it->second.real != surface) eglDestroySurface(dpy, it->second.real);
            if (!it->second.fixed) window = it->second.window;
            g_window_surfaces.erase(it);
        }
    }
    if (window) native_window_release(window);
    return eglDestroySurface(dpy, surface);
}

// The surfaces are translated to the pbuffers behind them; a window surface
// that the window outgrew is grown first, so the app draws its next frame
// whole (its eglQuerySurface already reports the window's size).
WINAPK_GUEST_ABI EGLBoolean guest_eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx) {
    std::lock_guard<std::mutex> hold(g_lock);
    auto d = g_window_surfaces.find(draw), r = g_window_surfaces.find(read);
    if (d != g_window_surfaces.end() && ctx != EGL_NO_CONTEXT && !d->second.fixed) grow(dpy, draw, d->second);
    return eglMakeCurrent(dpy, d == g_window_surfaces.end() ? draw : d->second.real,
                          r == g_window_surfaces.end() ? read : r->second.real, ctx);
}

WINAPK_GUEST_ABI EGLSurface guest_eglGetCurrentSurface(EGLint readdraw) {
    return handle_of(eglGetCurrentSurface(readdraw));
}

WINAPK_GUEST_ABI EGLBoolean guest_eglSurfaceAttrib(EGLDisplay dpy, EGLSurface surface, EGLint attribute,
                                                   EGLint value) {
    return eglSurfaceAttrib(dpy, real_of(surface), attribute, value);
}

WINAPK_GUEST_ABI EGLBoolean guest_eglBindTexImage(EGLDisplay dpy, EGLSurface surface, EGLint buffer) {
    return eglBindTexImage(dpy, real_of(surface), buffer);
}

WINAPK_GUEST_ABI EGLBoolean guest_eglReleaseTexImage(EGLDisplay dpy, EGLSurface surface, EGLint buffer) {
    return eglReleaseTexImage(dpy, real_of(surface), buffer);
}

WINAPK_GUEST_ABI EGLBoolean guest_eglCopyBuffers(EGLDisplay dpy, EGLSurface surface, EGLNativePixmapType target) {
    return eglCopyBuffers(dpy, real_of(surface), target);
}

// The swap interval of the surface current on this thread. A window surface
// keeps it for its swaps (ANGLE's pbuffer would ignore it); any other is
// ANGLE's.
WINAPK_GUEST_ABI EGLBoolean guest_eglSwapInterval(EGLDisplay dpy, EGLint interval) {
    const EGLSurface handle = handle_of(eglGetCurrentSurface(EGL_DRAW));
    std::lock_guard<std::mutex> hold(g_lock);
    auto it = g_window_surfaces.find(handle);
    if (it == g_window_surfaces.end()) return eglSwapInterval(dpy, interval);
    EGLint lo = 0, hi = 1;
    eglGetConfigAttrib(dpy, it->second.config, EGL_MIN_SWAP_INTERVAL, &lo);
    eglGetConfigAttrib(dpy, it->second.config, EGL_MAX_SWAP_INTERVAL, &hi);
    it->second.interval = interval < lo ? lo : interval > hi ? hi : interval;
    return EGL_TRUE;
}

// Blocks the calling thread for ns on a high-resolution waitable timer, the
// thread's own (Windows 10 1803 and later; a plain one, at the scheduler's
// granularity, before).
void wait_ns(int64_t ns) {
    if (ns <= 0) return;
    thread_local HANDLE timer = [] {
        HANDLE t = CreateWaitableTimerExW(nullptr, nullptr, 0x00000002 /* HIGH_RESOLUTION */, TIMER_ALL_ACCESS);
        return t ? t : CreateWaitableTimerExW(nullptr, nullptr, 0, TIMER_ALL_ACCESS);
    }();
    if (!timer) {
        Sleep(static_cast<DWORD>(ns / 1000000));
        return;
    }
    LARGE_INTEGER due;
    due.QuadPart = -(ns / 100 > 0 ? ns / 100 : 1);
    SetWaitableTimer(timer, &due, 0, nullptr, nullptr, FALSE);
    WaitForSingleObject(timer, INFINITE);
}

WINAPK_GUEST_ABI EGLBoolean guest_eglSwapBuffers(EGLDisplay dpy, EGLSurface surface) {
    WindowSurface ws;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        auto it = g_window_surfaces.find(surface);
        if (it == g_window_surfaces.end()) return eglSwapBuffers(dpy, surface);
        ws = it->second;
    }
    // Only the current surface can be read; EGL requires it to be current to
    // swap anyway.
    if (eglGetCurrentSurface(EGL_DRAW) != ws.real) return EGL_TRUE;
    int w = 0, h = 0;
    live_size(ws, &w, &h);
    // The readback hands the frame to the CPU for the window's GDI compositor:
    // glReadPixels, which stalls the GL thread on the GPU->CPU copy. An
    // asynchronous double pixel pack buffer was tried behind an opt-in switch
    // (WINAPK_GL_ASYNC_READBACK) and removed: its one frame of latency left an
    // on-demand renderer's last frame (a Flutter UI that draws a burst, then
    // idles) in a buffer, never presented. Timed on the GL thread.
    using clock = std::chrono::steady_clock;
    thread_local std::vector<uint32_t> argb;
    thread_local long long frames = 0, read_ns = 0, present_ns = 0;
    // A SurfaceTexture's window queues the frame on its stream, alpha and all (a TextureView draws
    // it over the views under it); the screen's is the guest layer.
    const bool texture = native_window_is_texture(ws.window);
    const auto t0 = clock::now();
    if (texture) {
        gl_read_current_with_alpha(&argb, w, h);
    } else {
        gl_read_current(&argb, w, h);
    }
    const auto t1 = clock::now();
    if (texture) {
        native_window_texture_frame(ws.window, argb.data(), w, h);
    } else {
        guest_frame_present(argb.data(), w, h);
    }
    const auto t2 = clock::now();
    read_ns += std::chrono::duration_cast<std::chrono::nanoseconds>(t1 - t0).count();
    present_ns += std::chrono::duration_cast<std::chrono::nanoseconds>(t2 - t1).count();
    if (++frames % 120 == 0) {
        std::fprintf(stderr,
                     "[win.apk] GL: window surface frames %lld: readback %.2f ms present %.2f ms (avg of 120)\n",
                     frames, read_ns / 120.0 / 1e6, present_ns / 120.0 / 1e6);
        read_ns = present_ns = 0;
    }
    // The frame is out; the producer waits for its next vsync slot, as a full
    // BufferQueue would make it (swap_pacing.h). Timed on this thread, whose
    // swaps these are.
    thread_local SwapPacer pacer;
    const auto now_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(clock::now().time_since_epoch()).count();
    wait_ns(pacer.wait_ns(now_ns, ws.interval));
    // The window outgrew the pbuffer (this frame was read from the part that
    // fits): the next frame gets one that holds it.
    int ww = 0, wh = 0;
    window_size(ws, &ww, &wh);
    if (!ws.fixed && (ww > ws.side || wh > ws.side)) {
        std::lock_guard<std::mutex> hold(g_lock);
        auto it = g_window_surfaces.find(surface);
        if (it != g_window_surfaces.end()) grow(dpy, surface, it->second);
    }
    return EGL_TRUE;
}

// A window surface's size is the window's (see WindowSurface), whether or not
// the pbuffer behind it holds all of it yet.
WINAPK_GUEST_ABI EGLBoolean guest_eglQuerySurface(EGLDisplay dpy, EGLSurface surface, EGLint attribute,
                                                  EGLint* value) {
    WindowSurface ws;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        auto it = g_window_surfaces.find(surface);
        if (it != g_window_surfaces.end()) ws = it->second;
    }
    if (ws.window && (attribute == EGL_WIDTH || attribute == EGL_HEIGHT)) {
        if (!value) return EGL_FALSE;
        int w = 0, h = 0;
        window_size(ws, &w, &h);
        *value = attribute == EGL_WIDTH ? w : h;
        return EGL_TRUE;
    }
    return eglQuerySurface(dpy, ws.window ? ws.real : surface, attribute, value);
}

WINAPK_GUEST_ABI EGLBoolean guest_eglSwapBuffersWithDamage(EGLDisplay dpy, EGLSurface surface, const EGLint*,
                                                           EGLint) {
    return guest_eglSwapBuffers(dpy, surface);
}

// Hints the window has no use for.
WINAPK_GUEST_ABI EGLBoolean guest_eglPresentationTimeANDROID(EGLDisplay, EGLSurface, EGLnsecsANDROID) {
    return EGL_TRUE;
}
WINAPK_GUEST_ABI EGLBoolean guest_eglSetDamageRegionKHR(EGLDisplay, EGLSurface, EGLint*, EGLint) {
    return EGL_TRUE;
}
WINAPK_GUEST_ABI EGLint guest_eglDupNativeFenceFDANDROID(EGLDisplay, EGLSyncKHR) {
    return EGL_NO_NATIVE_FENCE_FD_ANDROID;
}

// The KHR image and fence extensions, forwarded to ANGLE's, in the display's turn (gl_turn.h).
#define WINAPK_EGL_EXT_AS(ret, guest, name, params, args)                                         \
    WINAPK_GUEST_ABI ret guest params {                                                           \
        using Fn = ret(EGLAPIENTRY*) params;                                                      \
        static const Fn fn = reinterpret_cast<Fn>(gl_proc(#name, GlLib::Egl));                    \
        GlTurn turn(false);                                                                       \
        return fn ? fn args : ret{};                                                              \
    }
#define WINAPK_EGL_EXT(ret, name, params, args) WINAPK_EGL_EXT_AS(ret, guest_##name, name, params, args)
WINAPK_EGL_EXT(EGLImageKHR, eglCreateImageKHR,
               (EGLDisplay d, EGLContext c, EGLenum t, EGLClientBuffer b, const EGLint* a), (d, c, t, b, a))
WINAPK_EGL_EXT(EGLBoolean, eglDestroyImageKHR, (EGLDisplay d, EGLImageKHR i), (d, i))
WINAPK_EGL_EXT_AS(EGLSyncKHR, guest_angle_eglCreateSyncKHR, eglCreateSyncKHR, (EGLDisplay d, EGLenum t, const EGLint* a), (d, t, a))
WINAPK_EGL_EXT_AS(EGLBoolean, guest_angle_eglDestroySyncKHR, eglDestroySyncKHR, (EGLDisplay d, EGLSyncKHR s), (d, s))
WINAPK_EGL_EXT_AS(EGLint, guest_angle_eglClientWaitSyncKHR, eglClientWaitSyncKHR, (EGLDisplay d, EGLSyncKHR s, EGLint f, EGLTimeKHR t), (d, s, f, t))
WINAPK_EGL_EXT_AS(EGLint, guest_angle_eglWaitSyncKHR, eglWaitSyncKHR, (EGLDisplay d, EGLSyncKHR s, EGLint f), (d, s, f))
WINAPK_EGL_EXT_AS(EGLBoolean, guest_angle_eglGetSyncAttribKHR, eglGetSyncAttribKHR, (EGLDisplay d, EGLSyncKHR s, EGLint a, EGLint* v), (d, s, a, v))
#undef WINAPK_EGL_EXT
#undef WINAPK_EGL_EXT_AS

// EGL_KHR_fence_sync and EGL_KHR_wait_sync, which Android requires of every device and code counts on
// (Chrome's GL fences call eglCreateSyncKHR(EGL_SYNC_FENCE_KHR) on Android without asking): ANGLE's
// Direct3D 11 display reports only EGL_KHR_reusable_sync. A fence sync is a GL fence (glFenceSync, ES
// 3.0) in the current context's share group, which is what an EGL fence sync orders: the commands before
// it. Other sync types are ANGLE's.
struct FenceSync {
    GLsync sync = nullptr;
};
std::mutex g_fences_lock;
std::unordered_set<void*> g_fences;

template <typename F> F angle_gles(const char* name) { return reinterpret_cast<F>(gl_proc(name, GlLib::Gles)); }

bool is_fence(void* s) {
    std::lock_guard<std::mutex> hold(g_fences_lock);
    return g_fences.count(s) != 0;
}

WINAPK_GUEST_ABI EGLSyncKHR guest_eglCreateSyncKHR(EGLDisplay d, EGLenum type, const EGLint* attribs) {
    if (type != 0x30F9 /* EGL_SYNC_FENCE_KHR */) return guest_angle_eglCreateSyncKHR(d, type, attribs);
    if (attribs && *attribs != EGL_NONE) return EGL_NO_SYNC_KHR;  // a fence takes no attributes
    static const auto fence = angle_gles<GLsync(GL_APIENTRY*)(GLenum, GLbitfield)>("glFenceSync");
    GlTurn turn(false);
    if (!fence || eglGetCurrentContext() == EGL_NO_CONTEXT) return EGL_NO_SYNC_KHR;  // EGL_BAD_MATCH on Android
    auto* f = new FenceSync;
    f->sync = fence(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    if (!f->sync) {
        delete f;
        return EGL_NO_SYNC_KHR;
    }
    std::lock_guard<std::mutex> hold(g_fences_lock);
    g_fences.insert(f);
    return f;
}
WINAPK_GUEST_ABI EGLBoolean guest_eglDestroySyncKHR(EGLDisplay d, EGLSyncKHR s) {
    if (!is_fence(s)) return guest_angle_eglDestroySyncKHR(d, s);
    static const auto del = angle_gles<void(GL_APIENTRY*)(GLsync)>("glDeleteSync");
    {
        std::lock_guard<std::mutex> hold(g_fences_lock);
        g_fences.erase(s);
    }
    auto* f = static_cast<FenceSync*>(s);
    GlTurn turn(false);
    if (del && eglGetCurrentContext() != EGL_NO_CONTEXT) del(f->sync);
    delete f;
    return EGL_TRUE;
}
WINAPK_GUEST_ABI EGLint guest_eglClientWaitSyncKHR(EGLDisplay d, EGLSyncKHR s, EGLint flags, EGLTimeKHR timeout) {
    if (!is_fence(s)) return guest_angle_eglClientWaitSyncKHR(d, s, flags, timeout);
    static const auto wait = angle_gles<GLenum(GL_APIENTRY*)(GLsync, GLbitfield, GLuint64)>("glClientWaitSync");
    GlTurn turn(false);
    if (!wait || eglGetCurrentContext() == EGL_NO_CONTEXT) return 0x30F6;  // nothing to wait on here
    const GLenum r = wait(static_cast<FenceSync*>(s)->sync, (flags & 1) ? GL_SYNC_FLUSH_COMMANDS_BIT : 0, timeout);
    if (r == GL_TIMEOUT_EXPIRED) return 0x30F5;  // EGL_TIMEOUT_EXPIRED_KHR
    return r == GL_WAIT_FAILED ? EGL_FALSE : 0x30F6;  // EGL_CONDITION_SATISFIED_KHR
}
WINAPK_GUEST_ABI EGLint guest_eglWaitSyncKHR(EGLDisplay d, EGLSyncKHR s, EGLint flags) {
    if (!is_fence(s)) return guest_angle_eglWaitSyncKHR(d, s, flags);
    static const auto wait = angle_gles<void(GL_APIENTRY*)(GLsync, GLbitfield, GLuint64)>("glWaitSync");
    GlTurn turn(false);
    if (wait && eglGetCurrentContext() != EGL_NO_CONTEXT) wait(static_cast<FenceSync*>(s)->sync, 0, GL_TIMEOUT_IGNORED);
    return EGL_TRUE;
}
WINAPK_GUEST_ABI EGLBoolean guest_eglGetSyncAttribKHR(EGLDisplay d, EGLSyncKHR s, EGLint attribute, EGLint* value) {
    if (!is_fence(s)) return guest_angle_eglGetSyncAttribKHR(d, s, attribute, value);
    if (!value) return EGL_FALSE;
    switch (attribute) {
        case 0x30F7: *value = 0x30F9; return EGL_TRUE;  // EGL_SYNC_TYPE_KHR: EGL_SYNC_FENCE_KHR
        case 0x30F8: *value = 0x30F0; return EGL_TRUE;  // EGL_SYNC_CONDITION_KHR: prior commands complete
        case 0x30F1: {                                  // EGL_SYNC_STATUS_KHR
            static const auto get = angle_gles<void(GL_APIENTRY*)(GLsync, GLenum, GLsizei, GLsizei*, GLint*)>("glGetSynciv");
            GLint status = GL_SIGNALED;
            GlTurn turn(false);
            if (get && eglGetCurrentContext() != EGL_NO_CONTEXT) {
                get(static_cast<FenceSync*>(s)->sync, GL_SYNC_STATUS, 1, nullptr, &status);
            }
            *value = status == GL_SIGNALED ? 0x30F2 : 0x30F3;  // EGL_SIGNALED_KHR / EGL_UNSIGNALED_KHR
            return EGL_TRUE;
        }
        default: return EGL_FALSE;
    }
}

// ---- the extension lists a guest is told (guest_gl_extensions.h) ----

WINAPK_GUEST_ABI const GLubyte* guest_glGetString(GLenum name) {
    const GLubyte* s = glGetString(name);
    if (name != GL_EXTENSIONS || !s) return s;
    return reinterpret_cast<const GLubyte*>(guest_extensions_filtered(reinterpret_cast<const char*>(s)));
}

// The driver's indices of the extensions a guest may see, in order, for the current context.
std::vector<GLuint> allowed_indices() {
    GLint n = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &n);
    std::vector<GLuint> out;
    for (GLint i = 0; i < n; ++i) {
        const GLubyte* e = glGetStringi(GL_EXTENSIONS, static_cast<GLuint>(i));
        if (e && guest_extension_allowed(reinterpret_cast<const char*>(e))) out.push_back(static_cast<GLuint>(i));
    }
    return out;
}

WINAPK_GUEST_ABI const GLubyte* guest_glGetStringi(GLenum name, GLuint index) {
    if (name != GL_EXTENSIONS) return glGetStringi(name, index);
    const std::vector<GLuint> allowed = allowed_indices();
    if (index >= allowed.size()) return glGetStringi(name, 0x7fffffff);  // the driver's GL_INVALID_VALUE
    return glGetStringi(name, allowed[index]);
}

WINAPK_GUEST_ABI void guest_glGetIntegerv(GLenum pname, GLint* data) {
    if (pname == GL_NUM_EXTENSIONS && data) {
        *data = static_cast<GLint>(allowed_indices().size());
        return;
    }
    glGetIntegerv(pname, data);
}

WINAPK_GUEST_ABI const char* guest_eglQueryString(EGLDisplay dpy, EGLint name) {
    const char* s = eglQueryString(dpy, name);
    if (name != EGL_EXTENSIONS) return s;
    const char* out = guest_extensions_filtered(s);
    if (dpy == EGL_NO_DISPLAY || !out) return out;
    // A display's: with the fence syncs every Android device has (guest_eglCreateSyncKHR).
    static std::mutex lock;
    static std::unordered_map<std::string, std::string> with_fences;
    std::lock_guard<std::mutex> hold(lock);
    std::string& e = with_fences[out];
    if (e.empty()) {
        e = out;
        for (const char* add : {"EGL_KHR_fence_sync", "EGL_KHR_wait_sync"}) {
            if ((" " + e + " ").find(std::string(" ") + add + " ") == std::string::npos) e += e.empty() ? add : std::string(" ") + add;
        }
    }
    return e.c_str();
}

// EGL_EXT_device_query and _enumeration (the registry's EXT_device_base): ANGLE's own, which the
// generated wrappers leave out (gen_gl_stubs.py SPLIT_FUNCTIONS), so the guest is not told of the
// extensions. Chrome's GL bindings call eglQueryDeviceAttribEXT on the display's device whatever the
// extension strings say (ui/gl's display setup on an ANGLE-backed EGL): absent, it was a call through a
// null pointer half a minute into Chrome's start. They answer what ANGLE answers, EGL_FALSE without it.
template <typename F> F angle_egl(const char* name) {
    static_assert(sizeof(F) == sizeof(void*));
    return reinterpret_cast<F>(gl_proc(name, GlLib::Egl));
}
WINAPK_GUEST_ABI EGLBoolean guest_eglQueryDeviceAttribEXT(void* device, EGLint attribute, EGLAttrib* value) {
    static const auto fn = angle_egl<EGLBoolean(EGLAPIENTRY*)(void*, EGLint, EGLAttrib*)>("eglQueryDeviceAttribEXT");
    return fn ? fn(device, attribute, value) : EGL_FALSE;
}
WINAPK_GUEST_ABI const char* guest_eglQueryDeviceStringEXT(void* device, EGLint name) {
    static const auto fn = angle_egl<const char*(EGLAPIENTRY*)(void*, EGLint)>("eglQueryDeviceStringEXT");
    return fn ? fn(device, name) : nullptr;
}
WINAPK_GUEST_ABI EGLBoolean guest_eglQueryDisplayAttribEXT(EGLDisplay dpy, EGLint attribute, EGLAttrib* value) {
    static const auto fn = angle_egl<EGLBoolean(EGLAPIENTRY*)(EGLDisplay, EGLint, EGLAttrib*)>("eglQueryDisplayAttribEXT");
    return fn ? fn(dpy, attribute, value) : EGL_FALSE;
}
WINAPK_GUEST_ABI EGLBoolean guest_eglQueryDevicesEXT(EGLint max, void** devices, EGLint* count) {
    static const auto fn = angle_egl<EGLBoolean(EGLAPIENTRY*)(EGLint, void**, EGLint*)>("eglQueryDevicesEXT");
    return fn ? fn(max, devices, count) : EGL_FALSE;
}

WINAPK_GUEST_ABI void guest_glDebugMessageCallback(GLDEBUGPROC, const void*) {}
WINAPK_GUEST_ABI void guest_glDebugMessageCallbackKHR(GLDEBUGPROCKHR, const void*) {}

WINAPK_GUEST_ABI __eglMustCastToProperFunctionPointerType guest_eglGetProcAddress(const char* name);

#define WINAPK_GUEST_GL(name) {#name, reinterpret_cast<void*>(&guest_##name)}
const std::unordered_map<std::string, void*>& symbols() {
    static const std::unordered_map<std::string, void*> m = {
        WINAPK_GUEST_GL_SYMBOLS
        WINAPK_GUEST_GL(eglGetDisplay),
        WINAPK_GUEST_GL(eglGetPlatformDisplay),
        WINAPK_GUEST_GL(eglGetPlatformDisplayEXT),
        WINAPK_GUEST_GL(eglInitialize),
        WINAPK_GUEST_GL(eglTerminate),
        WINAPK_GUEST_GL(eglChooseConfig),
        WINAPK_GUEST_GL(eglCreateWindowSurface),
        WINAPK_GUEST_GL(eglCreatePlatformWindowSurface),
        WINAPK_GUEST_GL(eglCreatePlatformWindowSurfaceEXT),
        WINAPK_GUEST_GL(eglDestroySurface),
        WINAPK_GUEST_GL(eglMakeCurrent),
        WINAPK_GUEST_GL(eglGetCurrentSurface),
        WINAPK_GUEST_GL(eglSurfaceAttrib),
        WINAPK_GUEST_GL(eglBindTexImage),
        WINAPK_GUEST_GL(eglReleaseTexImage),
        WINAPK_GUEST_GL(eglCopyBuffers),
        WINAPK_GUEST_GL(eglSwapBuffers),
        WINAPK_GUEST_GL(eglSwapInterval),
        WINAPK_GUEST_GL(eglQuerySurface),
        {"eglSwapBuffersWithDamageKHR", reinterpret_cast<void*>(&guest_eglSwapBuffersWithDamage)},
        {"eglSwapBuffersWithDamageEXT", reinterpret_cast<void*>(&guest_eglSwapBuffersWithDamage)},
        WINAPK_GUEST_GL(eglPresentationTimeANDROID),
        WINAPK_GUEST_GL(eglSetDamageRegionKHR),
        WINAPK_GUEST_GL(eglDupNativeFenceFDANDROID),
        WINAPK_GUEST_GL(eglCreateImageKHR),
        WINAPK_GUEST_GL(eglDestroyImageKHR),
        WINAPK_GUEST_GL(eglCreateSyncKHR),
        WINAPK_GUEST_GL(eglQueryDeviceAttribEXT),
        WINAPK_GUEST_GL(eglQueryDeviceStringEXT),
        WINAPK_GUEST_GL(eglQueryDisplayAttribEXT),
        WINAPK_GUEST_GL(eglQueryDevicesEXT),
        WINAPK_GUEST_GL(eglDestroySyncKHR),
        WINAPK_GUEST_GL(eglClientWaitSyncKHR),
        WINAPK_GUEST_GL(eglWaitSyncKHR),
        WINAPK_GUEST_GL(eglGetSyncAttribKHR),
        WINAPK_GUEST_GL(eglGetProcAddress),
        WINAPK_GUEST_GL(glDebugMessageCallback),
        WINAPK_GUEST_GL(glDebugMessageCallbackKHR),
        WINAPK_GUEST_GL(glGetString),
        WINAPK_GUEST_GL(glGetStringi),
        WINAPK_GUEST_GL(glGetIntegerv),
        WINAPK_GUEST_GL(eglQueryString),
    };
    return m;
}

// Only functions with a System V wrapper can be handed out; anything else is
// "not supported", which EGL allows.
WINAPK_GUEST_ABI __eglMustCastToProperFunctionPointerType guest_eglGetProcAddress(const char* name) {
    if (!name) return nullptr;
    auto it = symbols().find(name);
    if (it != symbols().end()) return reinterpret_cast<__eglMustCastToProperFunctionPointerType>(it->second);
    // Each name once: what an app looked for and could not get is what to add next.
    static std::mutex lock;
    static std::unordered_set<std::string> told;
    std::lock_guard<std::mutex> hold(lock);
    if (told.insert(name).second) std::fprintf(stderr, "[win.apk] GL: eglGetProcAddress(%s): no such function here\n", name);
    return nullptr;
}

}  // namespace

// MacApkEGL10.nativeCreateSurfaceViewWindow: a window surface on the
// SurfaceView's native window for an app's own Java GL thread (Google Maps'
// map renderer: a SurfaceView with its own GLThread, a real EGL context, and
// eglCreateWindowSurface(holder)). On Android that thread renders straight
// into the SurfaceView's Surface. Here the window is a pbuffer of the window's
// size, presented the way a native engine's window surface is
// (guest_eglSwapBuffers: read back, shown as the guest layer under the
// views); MacApkEGL10 binds it with EGL14 and swaps it through
// nativeSwapSurfaceViewWindow.
void* surface_view_window_create(void* dpy, void* config) {
    const void* window = native_window_handle();
    int w = 0, h = 0;
    if (!dpy || !config || !native_window_buffer_size(window, &w, &h) || w <= 0 || h <= 0) return EGL_NO_SURFACE;
    const EGLint attribs[] = {EGL_WIDTH, w, EGL_HEIGHT, h, EGL_NONE};
    EGLSurface s = eglCreatePbufferSurface(dpy, config, attribs);
    if (s == EGL_NO_SURFACE) {
        std::fprintf(stderr, "[win.apk] GL: the SurfaceView window surface (%dx%d) failed (0x%x)\n", w, h,
                     eglGetError());
        return s;
    }
    std::fprintf(stderr, "[win.apk] GL: a Java GL thread's SurfaceView window surface is a %dx%d pbuffer\n", w, h);
    std::lock_guard<std::mutex> hold(g_lock);
    WindowSurface ws{window, config, s, w > h ? w : h};
    ws.fixed = true;
    g_window_surfaces[s] = ws;
    return s;
}

// 1 or 0 for such a surface, -1 for any other (the caller swaps it itself).
int surface_view_window_swap(void* dpy, void* surface) {
    {
        std::lock_guard<std::mutex> hold(g_lock);
        if (g_window_surfaces.find(surface) == g_window_surfaces.end()) return -1;
    }
    return guest_eglSwapBuffers(dpy, surface) ? 1 : 0;
}

void surface_view_window_destroyed(void* surface) {
    std::lock_guard<std::mutex> hold(g_lock);
    g_window_surfaces.erase(surface);
}

bool guest_window_surface_held() {
    std::lock_guard<std::mutex> hold(g_lock);
    for (const auto& [handle, ws] : g_window_surfaces) {
        if (!native_window_is_texture(ws.window)) return true;  // a SurfaceTexture's is not on the screen
    }
    return false;
}

void* guest_gl_resolve(const char* name) {
    if (!name || (std::strncmp(name, "gl", 2) != 0 && std::strncmp(name, "egl", 3) != 0)) return nullptr;
    auto it = symbols().find(name);
    return it == symbols().end() ? nullptr : it->second;
}

}  // namespace winapk::host

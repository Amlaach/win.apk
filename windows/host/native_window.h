// native_window.h -- the NDK's ANativeWindow for an app's native code.
//
// Upstream (bionic_shim.cpp, MacApkNativeWindow) has one native window per
// process, backed by a CAMetalLayer that ANGLE renders into. Windows has no
// such layer: the window is a size and a format, an EGL window surface on it
// is a pbuffer (guest_gl.cpp), and its frames, whether eglSwapBuffers' or
// ANativeWindow_unlockAndPost's, go to native_cocoa as the guest layer,
// composited under the view tree like upstream's (SurfaceView's hole). A
// Surface on a SurfaceTexture gets a window of its own instead, whose frames
// go to that SurfaceTexture (native_window_is_texture below).

#pragma once

#include <cstddef>
#include <cstdint>

#include <jni.h>

namespace winapk::host {

// The size an EGL surface or a locked buffer on `window` has: the buffer
// geometry the app set, else the content area in pixels. False if `window`
// is not the runtime's native window.
bool native_window_buffer_size(const void* window, int* w, int* h);
// Whether the app set a buffer geometry of its own (ANativeWindow_setBuffersGeometry
// with a size): its frames are then scaled to the window, as Android's
// compositor scales such a buffer; otherwise they are the window's size.
bool native_window_has_geometry();
// The runtime's one native window (what ANativeWindow_fromSurface hands out).
const void* native_window_handle();

// A frame from the app's native code for the window, 0xAARRGGBB rows, top row
// first. Any thread (native_cocoa.cpp).
void guest_frame_present(const uint32_t* argb, int w, int h);

// The window's content area in pixels, once the render thread has run; else
// false (native_cocoa.cpp).
bool content_pixel_size(int* w, int* h);

// The guest-callable libandroid/libnativewindow functions (ANativeWindow_*),
// by name; null for other names.
void* native_window_resolve(const char* name);

// ANativeWindow_fromSurface for host code (`env` is HotSpot's): the native
// window for `surface`, whose SurfaceView now composites under the window.
void* native_window_for_surface(JNIEnv* env, jobject surface);

// A Surface built on a SurfaceTexture (`new Surface(surfaceTexture)`: a
// TextureView's, a decoder's or GL consumer's stream) is not the screen. On
// Android its window is the stream's BufferQueue producer: a frame queued on it
// reaches the SurfaceTexture's consumer (a TextureView draws it in its own
// bounds) and nothing else. ANativeWindow_fromSurface gives such a Surface a
// window of its own, one per SurfaceTexture, of the stream's default buffer
// size (1x1 when none was set, as BufferQueueCore's), whose frames
// (eglSwapBuffers', ANativeWindow_unlockAndPost's) are queued on the
// SurfaceTexture (SurfaceTexture.macapkQueueProducerFrame), never shown as the
// guest layer over the windows. Its references: ANativeWindow_fromSurface and
// _acquire take one, _release drops one; at none the stream is let go.
bool native_window_is_texture(const void* window);
// A runtime window of either kind: the screen's or a SurfaceTexture's.
bool native_window_is_ours(const void* window);
// Queues a frame on a SurfaceTexture's window: 0xAARRGGBB rows, top row first,
// colour premultiplied by alpha (a GL or Android buffer's). Any thread.
void native_window_texture_frame(const void* window, const uint32_t* argb, int w, int h);
// AOSP's ANativeWindow_acquire / _release on a runtime window (an EGL window
// surface holds its window, as Android's does).
void native_window_acquire(const void* window);
void native_window_release(const void* window);

// The guest-callable libEGL/libGLESv*, by name (guest_gl.cpp); null for other
// names.
void* guest_gl_resolve(const char* name);

// A Java GL thread's window surface on the SurfaceView (guest_gl.cpp): made
// over the native window, swapped (1/0; -1 for a surface it did not make) and
// forgotten. EGLDisplay, EGLConfig and EGLSurface as void*.
void* surface_view_window_create(void* dpy, void* config);
int surface_view_window_swap(void* dpy, void* surface);
void surface_view_window_destroyed(void* surface);

// Whether a producer of its own (a native engine's EGL window surface, or a Java GL thread's on the
// SurfaceView) holds a window surface now (guest_gl.cpp). While one does, the window shows its last
// frame, even when it draws nothing for a while; the render tick's black stands in only when none
// does (native_cocoa.cpp, gl_tick).
bool guest_window_surface_held();

}  // namespace winapk::host

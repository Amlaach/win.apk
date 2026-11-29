// guest_remote.h -- a native window's frames drawn in another process of the
// app: a child process's GL (Chromium's GPU process, which draws the browser's
// SurfaceView it got through IGpuProcessCallback.getViewSurface) shows in the
// window of the app's process that owns the window.
//
// On Android the Surface crosses Binder as a handle onto the same BufferQueue,
// and SurfaceFlinger shows what the other process queues. Here a process with
// a window shows its native window's frames as the guest layer under its
// windows (native_cocoa.cpp guest_frame_present); a process the system broker
// started for the app's services has no window. So such a process, told the
// window process's pid (WINAPK_WINDOW_PID, set by the broker), sends each frame
// to it, and takes its window's size for its own native window:
//
//   Local\winapk-guest-<pid>        a small control block, made by the window
//                                   process: the content size it wants, and the
//                                   number and size of the last frame sent.
//   Local\winapk-guest-<pid>-<gen>  the pixels, made by the sender at the size
//                                   of its frames (a new generation when they
//                                   grow); the window process maps it by name.
//   Local\winapk-guest-<pid>-ready  an auto-reset event the sender sets.
//
// The window process's thread presents each frame as its own native window's
// (guest_frame_present), so the layer's place under or over the windows and the
// SurfaceView's hole are as for a frame of its own.
#pragma once

#include <cstdint>

namespace winapk::host {

// This process sends its native window's frames to another (WINAPK_WINDOW_PID).
bool guest_remote_sender();

// Sends one frame (straight ARGB, w x h) to the window process; false when it
// could not be (no window process listening yet).
bool guest_remote_send(const uint32_t* argb, int w, int h);

// The window process's content size, as it published it; false before it has.
bool guest_remote_size(int* w, int* h);

// In a process with a window: publishes its content size and, the first time,
// starts serving frames other processes of the app send. Cheap to call on
// every render tick.
void guest_remote_publish_size(int w, int h);

// True once, after the first frame another process sent was shown: the window
// process then tells its framework which Surface that process draws on
// (Surface.macapkNoteRemoteProducer), as ANativeWindow_fromSurface does for its own.
bool guest_remote_take_first();

// Another process of the app has drawn this window's native window: its surface is held there,
// and the layer keeps its last frame (the render tick paints no black over it).
bool guest_remote_receiving();

}  // namespace winapk::host

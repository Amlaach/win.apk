// protector_compat.h -- compatibility shims for app self-protection SDKs whose checks a faithful
// Android-compatibility runtime cannot satisfy by environment fidelity alone.
//
// Win.apk presents a real device's environment to an app, and making that environment faithful is
// always the first choice: most protector checks pass once it is. A few cannot. An app
// self-protection SDK that guards against being run inside an app-cloner or a VM looks for signals
// that any non-stock runtime has, and when such a check fires it does not return an error the app
// could handle: it terminates the process itself, with a direct exit_group/exit SYSCALL issued from
// the SDK's own code, deliberately bypassing libc so that a hook on exit() cannot stop it.
//
// A normal app never exits this way. Application and framework code call libc's exit()/_exit(),
// which on Win.apk is a host function (bionic), not a raw SVC from a library. So this layer catches
// only that one pattern -- a raw exit/exit_group syscall whose instruction lives inside a library
// listed below -- and ends the protector's enforcement thread instead of the process (the SVC
// handler in arm64_guest.cpp parks it). The app, otherwise running normally, keeps running. Every
// other exit (a real shutdown, any app without such a library) is untouched.
//
// Only once the app is on screen, and never on its main thread. Before its first frame the process has
// no window, so a parked thread would leave a process with nothing the user can close; and on the main
// thread the app could not go on anyway. In both cases the exit goes through, as without this layer.
// After the first frame the window is there, and closing it ends the process whatever is parked.
// (Clalit's check fires about 20 s after its first frame, from a worker thread.)
//
// Each entry is a documented case where no environment fix was found. Prefer fixing the
// environment; add an entry here only with the app, the check and the evidence.
//
// Header-only on purpose: it adds no translation unit, so the build is unchanged.
#pragma once

#include "winapk/linker.h"

#include <atomic>
#include <cstdint>
#include <cstring>

namespace winapk {

namespace protector_compat_detail {

// The file name of a path, with either separator.
inline const char* base_name(const char* path) {
    const char* name = path;
    for (const char* p = path; *p; ++p) {
        if (*p == '/' || *p == '\\') name = p + 1;
    }
    return name;
}

// App self-protection libraries that terminate the process from their own code. Matched by the
// loaded library's file name.
//
//   libloader.so  Appdome's fusion engine. Its anti-virtualization test (reported as VMOS /
//                 VirtualGaGa, "Virtualized environment package detected") fires in any non-stock
//                 runtime and quits the app with a raw exit_group from inside libloader.so. Seen on
//                 clalit.android 10.32 (#211): with the exit defused the app runs (MainActivity,
//                 frames, push registration); without it it is closed ~20 s after launch.
inline bool is_protector_library(const char* file_name) {
    return std::strcmp(file_name, "libloader.so") == 0;
}

// Set by the host: the app's main thread (the one that runs its Looper) and its first frame.
inline std::atomic<uint32_t> g_main_thread{0};
inline std::atomic<bool> g_app_shown{false};

}  // namespace protector_compat_detail

// The host's marks (runtime_main.cpp, native_cocoa.cpp).
inline void protector_compat_set_main_thread(uint32_t thread_id) {
    protector_compat_detail::g_main_thread.store(thread_id, std::memory_order_relaxed);
}
inline void protector_compat_app_shown() { protector_compat_detail::g_app_shown.store(true, std::memory_order_release); }

// Whether a thread that is about to be ended by a protector may be parked instead: the app has drawn
// its first frame (a window the user can close exists) and the thread is not the app's main thread.
inline bool protector_park_allowed(uint32_t thread_id) {
    if (!protector_compat_detail::g_app_shown.load(std::memory_order_acquire)) return false;
    const uint32_t main = protector_compat_detail::g_main_thread.load(std::memory_order_relaxed);
    return main == 0 || thread_id != main;
}

// True when `svc_pc` -- the address of a raw exit/exit_group SVC in guest code -- is inside a library
// listed above. False for every other caller, so a direct-syscall exit from any other code still
// ends the process.
inline bool is_protector_self_terminate(uint64_t svc_pc) {
    GuestLinker* linker = GuestLinker::process();
    if (!linker) return false;
    GuestLinker::AddrInfo info{};
    if (!linker->describe(reinterpret_cast<const void*>(svc_pc), &info) || !info.file) return false;
    return protector_compat_detail::is_protector_library(protector_compat_detail::base_name(info.file));
}

}  // namespace winapk

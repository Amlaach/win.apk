// guest_remote.cpp -- a native window's frames drawn in another process of the
// app, shown in the window of the process that has it (guest_remote.h).

#include "guest_remote.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <windows.h>

#include "native_window.h"

namespace winapk::host {

namespace {

constexpr uint32_t kMagic = 0x57475231;  // "WGR1"

// The control block, in the window process's section.
struct Control {
    uint32_t magic;
    std::atomic<int32_t> want_w, want_h;  // the window process's content size
    std::atomic<uint32_t> gen;            // the pixels' section generation
    std::atomic<int32_t> frame_w, frame_h;
    std::atomic<uint64_t> seq;            // frames sent
    std::atomic<uint32_t> writing;        // 1 while the sender copies a frame
};

std::wstring name_of(DWORD pid, const wchar_t* suffix) {
    wchar_t buf[96];
    std::swprintf(buf, 96, L"Local\\winapk-guest-%lu%ls", static_cast<unsigned long>(pid), suffix);
    return buf;
}

std::wstring pixels_name(DWORD pid, uint32_t gen) {
    wchar_t suffix[24];
    std::swprintf(suffix, 24, L"-%u", gen);
    return name_of(pid, suffix);
}

DWORD window_pid() {
    static const DWORD pid = [] {
        const char* e = std::getenv("WINAPK_WINDOW_PID");
        if (!e || !*e) return DWORD{0};
        char* end = nullptr;
        const unsigned long v = std::strtoul(e, &end, 10);
        return (end && *end == '\0' && v != GetCurrentProcessId()) ? static_cast<DWORD>(v) : DWORD{0};
    }();
    return pid;
}

// ---- the sender --------------------------------------------------------------

struct Sender {
    std::mutex lock;
    HANDLE control_map = nullptr;
    Control* control = nullptr;
    HANDLE ready = nullptr;
    HANDLE pixels_map = nullptr;
    uint32_t* pixels = nullptr;
    size_t capacity = 0;  // in pixels
    uint32_t gen = 0;
};

Sender& sender() {
    static Sender s;
    return s;
}

// The window process's control block and event, once it has made them. s.lock held.
bool open_control(Sender& s) {
    if (s.control) return true;
    const DWORD pid = window_pid();
    s.control_map = OpenFileMappingW(FILE_MAP_ALL_ACCESS, FALSE, name_of(pid, L"").c_str());
    if (!s.control_map) return false;
    s.control = static_cast<Control*>(MapViewOfFile(s.control_map, FILE_MAP_ALL_ACCESS, 0, 0, sizeof(Control)));
    s.ready = OpenEventW(EVENT_MODIFY_STATE, FALSE, name_of(pid, L"-ready").c_str());
    if (!s.control || s.control->magic != kMagic || !s.ready) {
        if (s.control) UnmapViewOfFile(s.control);
        if (s.ready) CloseHandle(s.ready);
        CloseHandle(s.control_map);
        s.control = nullptr;
        s.ready = s.control_map = nullptr;
        return false;
    }
    std::fprintf(stderr, "[win.apk] native window: frames go to the window of process %lu\n",
                 static_cast<unsigned long>(pid));
    return true;
}

// ---- the window process --------------------------------------------------------

struct Server {
    HANDLE control_map = nullptr;
    Control* control = nullptr;
    HANDLE ready = nullptr;
};

Server& server() {
    static Server s;
    return s;
}

std::atomic<int> g_first{0};  // 1 once a frame from another process was shown, 2 once taken

void serve(Control* control, HANDLE ready) {
    const DWORD pid = GetCurrentProcessId();
    uint32_t mapped_gen = 0;
    HANDLE map = nullptr;
    const uint32_t* px = nullptr;
    size_t mapped_bytes = 0;
    uint64_t shown = 0;
    std::vector<uint32_t> frame;
    for (;;) {
        WaitForSingleObject(ready, 1000);
        const uint64_t seq = control->seq.load();
        if (seq == shown) continue;
        const uint32_t gen = control->gen.load();
        if (gen != mapped_gen || !px) {
            if (px) UnmapViewOfFile(px);
            if (map) CloseHandle(map);
            px = nullptr;
            map = OpenFileMappingW(FILE_MAP_READ, FALSE, pixels_name(pid, gen).c_str());
            if (!map) continue;
            px = static_cast<const uint32_t*>(MapViewOfFile(map, FILE_MAP_READ, 0, 0, 0));
            MEMORY_BASIC_INFORMATION mbi{};
            mapped_bytes = px && VirtualQuery(px, &mbi, sizeof mbi) ? mbi.RegionSize : 0;
            mapped_gen = gen;
            if (!px) continue;
        }
        const int w = control->frame_w.load(), h = control->frame_h.load();
        const size_t n = static_cast<size_t>(w > 0 ? w : 0) * static_cast<size_t>(h > 0 ? h : 0);
        if (n == 0 || n * 4 > mapped_bytes) continue;
        // A frame the sender is still writing is taken at its next signal.
        if (control->writing.load()) continue;
        frame.assign(px, px + n);
        if (control->writing.load() || control->seq.load() != seq) continue;
        shown = seq;
        static bool first = true;
        if (first) {
            first = false;
            std::fprintf(stderr, "[win.apk] native window: frames from another process of the app (%dx%d)\n", w, h);
        }
        guest_frame_present(frame.data(), w, h);
        int none = 0;
        g_first.compare_exchange_strong(none, 1);
    }
}

}  // namespace

bool guest_remote_sender() { return window_pid() != 0; }

bool guest_remote_size(int* w, int* h) {
    if (!guest_remote_sender()) return false;
    Sender& s = sender();
    std::lock_guard<std::mutex> hold(s.lock);
    if (!open_control(s)) return false;
    *w = s.control->want_w.load();
    *h = s.control->want_h.load();
    return *w > 0 && *h > 0;
}

bool guest_remote_send(const uint32_t* argb, int w, int h) {
    if (!guest_remote_sender() || w <= 0 || h <= 0) return false;
    Sender& s = sender();
    std::lock_guard<std::mutex> hold(s.lock);
    if (!open_control(s)) return false;
    const size_t n = static_cast<size_t>(w) * h;
    if (n > s.capacity) {
        // A new section for frames this big; the window process maps it by its generation.
        const uint32_t gen = s.gen + 1;
        const uint64_t bytes = static_cast<uint64_t>(n) * 4;
        HANDLE map = CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_READWRITE,
                                        static_cast<DWORD>(bytes >> 32), static_cast<DWORD>(bytes),
                                        pixels_name(window_pid(), gen).c_str());
        if (!map) return false;
        auto* px = static_cast<uint32_t*>(MapViewOfFile(map, FILE_MAP_ALL_ACCESS, 0, 0, 0));
        if (!px) {
            CloseHandle(map);
            return false;
        }
        if (s.pixels) UnmapViewOfFile(s.pixels);
        if (s.pixels_map) CloseHandle(s.pixels_map);
        s.pixels_map = map;
        s.pixels = px;
        s.capacity = n;
        s.gen = gen;
    }
    s.control->writing = 1;
    std::memcpy(s.pixels, argb, n * 4);
    s.control->frame_w = w;
    s.control->frame_h = h;
    s.control->gen = s.gen;
    s.control->seq.fetch_add(1);
    s.control->writing = 0;
    SetEvent(s.ready);
    return true;
}

void guest_remote_publish_size(int w, int h) {
    if (guest_remote_sender()) return;
    Server& s = server();
    if (!s.control) {
        static std::once_flag once;
        std::call_once(once, [&] {
            const DWORD pid = GetCurrentProcessId();
            HANDLE map = CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_READWRITE, 0, sizeof(Control),
                                            name_of(pid, L"").c_str());
            if (!map) return;
            auto* control = static_cast<Control*>(MapViewOfFile(map, FILE_MAP_ALL_ACCESS, 0, 0, sizeof(Control)));
            HANDLE ready = CreateEventW(nullptr, FALSE, FALSE, name_of(pid, L"-ready").c_str());
            if (!control || !ready) {
                if (control) UnmapViewOfFile(control);
                if (ready) CloseHandle(ready);
                CloseHandle(map);
                return;
            }
            control->magic = kMagic;
            s.control_map = map;
            s.ready = ready;
            s.control = control;
            std::thread(serve, control, ready).detach();
        });
        if (!s.control) return;
    }
    s.control->want_w = w;
    s.control->want_h = h;
}

bool guest_remote_receiving() { return g_first.load() != 0; }

bool guest_remote_take_first() {
    int shown = 1;
    return g_first.compare_exchange_strong(shown, 2);
}

}  // namespace winapk::host

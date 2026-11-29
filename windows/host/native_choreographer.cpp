// native_choreographer.cpp -- the NDK's AChoreographer (libandroid, API 24-33).
//
// A thread with a looper gets its choreographer (AChoreographer_getInstance); a frame callback posted to it
// runs on that thread at the next vsync, with the frame's time (CLOCK_MONOTONIC), once. API 33's vsync
// callback gets the frame's data: its time and the timelines (a vsync id, the expected presentation time
// and the deadline of each). A refresh-rate callback hears the display's vsync period. Chromium's viz
// drives its display compositor with these when the platform has them (API 33 here, as every app is
// shown API 36): looked up by name and called, a missing one was a call through a null pointer.
//
// The vsync is the one Java's Choreographer runs on (NativeDisplayEventReceiver): the display's period
// from swap_pacing.h (kVsyncPeriodNs, what NativeCocoa.displayHz gives Java), on the frame grid of
// CLOCK_MONOTONIC (the shim's clock_gettime and System.nanoTime both read QueryPerformanceCounter, and
// the Java clock ticks on multiples of the period too), so a native frame callback and a Java frame of
// the same vsync see the same frame time. Each choreographer is a timerfd on its thread's ALooper (the
// shim's: Java's Looper and the native one are one there, looper.cpp), armed for the next grid tick while
// callbacks are pending; the looper calls back on that thread, which runs what was posted before the
// tick, as Android's does.
//
// Nothing runs inside a call that registers it: a refresh-rate callback hears the period from the
// choreographer's looper, a message (an eventfd) after registerRefreshRateCallback returns, as
// AOSP's Choreographer::registerRefreshRateCallback posts MSG_HANDLE_REFRESH_RATE_UPDATES. Frame pacers
// register while holding the lock their callback takes (Swappy's NDKChoreographerThread).

#include "native_choreographer.h"
#include "swap_pacing.h"

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "winapk/arm64_guest.h"
#include "winapk/guest_abi.h"
#include "winapk/mini_bionic.h"

namespace winapk::host {

namespace {

constexpr int kLooperEventInput = 1;

using FrameCallback = void(WINAPK_GUEST_ABI*)(int64_t frame_time_ns, void* data);  // also the 32-bit-long one
using VsyncCallback = void(WINAPK_GUEST_ABI*)(const void* frame_data, void* data);
using RefreshRateCallback = void(WINAPK_GUEST_ABI*)(int64_t vsync_period_ns, void* data);

struct GuestTimespec {
    int64_t sec, nsec;
};
struct GuestItimerspec {
    GuestTimespec interval, value;
};

template <typename F> F shim(const char* name) { return reinterpret_cast<F>(mini_bionic_resolve(name)); }

int64_t monotonic_ns() {
    static const auto clock_gettime = shim<int(WINAPK_GUEST_ABI*)(int, GuestTimespec*)>("clock_gettime");
    GuestTimespec ts{};
    if (clock_gettime) clock_gettime(1, &ts);
    return ts.sec * 1000000000LL + ts.nsec;
}

// What a vsync callback reads (AChoreographerFrameCallbackData_*): one timeline.
struct FrameData {
    int64_t frame_time_ns = 0;
    int64_t vsync_id = 0;
};

struct Pending {
    int64_t due_ns;
    FrameCallback frame = nullptr;
    VsyncCallback vsync = nullptr;
    void* data = nullptr;
};

struct Choreographer {
    uint32_t magic = 0x4f524843;  // 'CHRO'
    void* looper = nullptr;
    int timer_fd = -1;
    int message_fd = -1;  // an eventfd: refresh-rate callbacks to tell, on the looper
    bool armed = false;
    std::mutex lock;
    std::vector<Pending> pending;
    std::vector<std::pair<RefreshRateCallback, void*>> rate_callbacks;
    std::vector<std::pair<RefreshRateCallback, void*>> rate_untold;  // registered, not told the period yet
};

std::atomic<int64_t> g_vsync_id{1};
thread_local Choreographer* t_choreographer = nullptr;

Choreographer* choreographer_of(void* p) {
    auto* c = static_cast<Choreographer*>(p);
    return c && c->magic == 0x4f524843 ? c : nullptr;
}

// The next 60 Hz tick after now, on the timerfd (one shot). Caller holds the lock.
void arm(Choreographer* c, int64_t not_before_ns) {
    static const auto settime =
        shim<int(WINAPK_GUEST_ABI*)(int, int, const GuestItimerspec*, GuestItimerspec*)>("timerfd_settime");
    if (!settime || c->timer_fd < 0) return;
    const int64_t now = monotonic_ns();
    int64_t due = (now / kVsyncPeriodNs + 1) * kVsyncPeriodNs;
    if (due < not_before_ns) due = (not_before_ns / kVsyncPeriodNs + 1) * kVsyncPeriodNs;
    GuestItimerspec spec{};
    spec.value.sec = due / 1000000000LL;
    spec.value.nsec = due % 1000000000LL;
    settime(c->timer_fd, 1 /* TFD_TIMER_ABSTIME */, &spec, nullptr);
    c->armed = true;
}

// The looper's callback on the choreographer's thread: a tick. Runs what is due, in the order posted.
int WINAPK_GUEST_ABI on_tick(int fd, int, void* data) {
    static const auto read = shim<int64_t(WINAPK_GUEST_ABI*)(int, void*, size_t)>("read");
    uint64_t expirations = 0;
    if (read) read(fd, &expirations, sizeof(expirations));
    auto* c = static_cast<Choreographer*>(data);
    const int64_t now = monotonic_ns();
    const int64_t frame_time = now / kVsyncPeriodNs * kVsyncPeriodNs;
    std::vector<Pending> run;
    {
        std::lock_guard<std::mutex> hold(c->lock);
        c->armed = false;
        std::vector<Pending> later;
        for (Pending& p : c->pending) (p.due_ns <= now ? run : later).push_back(p);
        c->pending.swap(later);
        if (!c->pending.empty()) {
            int64_t next = c->pending.front().due_ns;
            for (const Pending& p : c->pending) next = std::min(next, p.due_ns);
            arm(c, next);
        }
    }
    FrameData frame{frame_time, g_vsync_id.fetch_add(1)};
    for (const Pending& p : run) {
        if (p.frame) {
            reinterpret_cast<FrameCallback>(arm64::host_callable(reinterpret_cast<void*>(p.frame)))(frame_time, p.data);
        } else if (p.vsync) {
            reinterpret_cast<VsyncCallback>(arm64::host_callable(reinterpret_cast<void*>(p.vsync)))(&frame, p.data);
        }
    }
    return 1;  // keep watching
}

void post(Choreographer* c, Pending p) {
    if (!c) return;
    std::lock_guard<std::mutex> hold(c->lock);
    c->pending.push_back(p);
    if (!c->armed) arm(c, p.due_ns);
}

// The looper's callback for the message eventfd: tell the refresh-rate callbacks registered since, the
// ones still registered, the period.
int WINAPK_GUEST_ABI on_message(int fd, int, void* data) {
    static const auto read = shim<int64_t(WINAPK_GUEST_ABI*)(int, void*, size_t)>("read");
    uint64_t count = 0;
    if (read) read(fd, &count, sizeof(count));
    auto* c = static_cast<Choreographer*>(data);
    std::vector<std::pair<RefreshRateCallback, void*>> tell;
    {
        std::lock_guard<std::mutex> hold(c->lock);
        tell.swap(c->rate_untold);
    }
    for (const auto& r : tell) {
        {
            std::lock_guard<std::mutex> hold(c->lock);  // unregistered meanwhile (or by an earlier callback)
            if (std::find(c->rate_callbacks.begin(), c->rate_callbacks.end(), r) == c->rate_callbacks.end()) continue;
        }
        reinterpret_cast<RefreshRateCallback>(arm64::host_callable(reinterpret_cast<void*>(r.first)))(kVsyncPeriodNs,
                                                                                                    r.second);
    }
    return 1;  // keep watching
}

void signal_message(Choreographer* c) {
    static const auto write = shim<int64_t(WINAPK_GUEST_ABI*)(int, const void*, size_t)>("write");
    const uint64_t one = 1;
    if (write && c->message_fd >= 0) write(c->message_fd, &one, sizeof(one));
}

WINAPK_GUEST_ABI void* AChoreographer_getInstance() {
    if (t_choreographer) return t_choreographer;
    static const auto for_thread = shim<void*(WINAPK_GUEST_ABI*)()>("ALooper_forThread");
    static const auto add_fd =
        shim<int(WINAPK_GUEST_ABI*)(void*, int, int, int, int(WINAPK_GUEST_ABI*)(int, int, void*), void*)>(
            "ALooper_addFd");
    static const auto remove_fd = shim<int(WINAPK_GUEST_ABI*)(void*, int)>("ALooper_removeFd");
    static const auto timerfd_create = shim<int(WINAPK_GUEST_ABI*)(int, int)>("timerfd_create");
    static const auto eventfd = shim<int(WINAPK_GUEST_ABI*)(unsigned, int)>("eventfd");
    static const auto close = shim<int(WINAPK_GUEST_ABI*)(int)>("close");
    void* looper = for_thread ? for_thread() : nullptr;
    if (!looper || !add_fd || !timerfd_create || !eventfd) return nullptr;  // no looper: Android answers null too
    auto* c = new Choreographer;
    c->looper = looper;
    c->timer_fd = timerfd_create(1 /* CLOCK_MONOTONIC */, 04000 | 02000000 /* NONBLOCK | CLOEXEC */);
    c->message_fd = eventfd(0, 04000 | 02000000 /* EFD_NONBLOCK | EFD_CLOEXEC */);
    const bool timer = c->timer_fd >= 0 &&
                       add_fd(looper, c->timer_fd, -2 /* ALOOPER_POLL_CALLBACK */, kLooperEventInput, &on_tick, c) == 1;
    const bool message = timer && c->message_fd >= 0 &&
                         add_fd(looper, c->message_fd, -2, kLooperEventInput, &on_message, c) == 1;
    if (!message) {
        if (timer && remove_fd) remove_fd(looper, c->timer_fd);
        if (close && c->timer_fd >= 0) close(c->timer_fd);
        if (close && c->message_fd >= 0) close(c->message_fd);
        delete c;
        return nullptr;
    }
    t_choreographer = c;
    return c;
}

WINAPK_GUEST_ABI void AChoreographer_postFrameCallback(void* ch, void* cb, void* data) {
    post(choreographer_of(ch), Pending{monotonic_ns(), reinterpret_cast<FrameCallback>(cb), nullptr, data});
}
WINAPK_GUEST_ABI void AChoreographer_postFrameCallbackDelayed(void* ch, void* cb, void* data, int64_t delay_ms) {
    post(choreographer_of(ch),
         Pending{monotonic_ns() + delay_ms * 1000000LL, reinterpret_cast<FrameCallback>(cb), nullptr, data});
}
WINAPK_GUEST_ABI void AChoreographer_postFrameCallback64(void* ch, void* cb, void* data) {
    AChoreographer_postFrameCallback(ch, cb, data);
}
WINAPK_GUEST_ABI void AChoreographer_postFrameCallbackDelayed64(void* ch, void* cb, void* data, uint32_t delay_ms) {
    AChoreographer_postFrameCallbackDelayed(ch, cb, data, delay_ms);
}
WINAPK_GUEST_ABI void AChoreographer_postVsyncCallback(void* ch, void* cb, void* data) {
    post(choreographer_of(ch), Pending{monotonic_ns(), nullptr, reinterpret_cast<VsyncCallback>(cb), data});
}
// The period never changes: a callback hears it once, from the looper after it registers (Android tells
// the current rate that way, then each change).
WINAPK_GUEST_ABI void AChoreographer_registerRefreshRateCallback(void* ch, void* cb, void* data) {
    Choreographer* c = choreographer_of(ch);
    if (!c || !cb) return;
    const std::pair<RefreshRateCallback, void*> r{reinterpret_cast<RefreshRateCallback>(cb), data};
    {
        std::lock_guard<std::mutex> hold(c->lock);
        if (std::find(c->rate_callbacks.begin(), c->rate_callbacks.end(), r) != c->rate_callbacks.end()) return;
        c->rate_callbacks.push_back(r);
        c->rate_untold.push_back(r);
    }
    signal_message(c);
}
WINAPK_GUEST_ABI void AChoreographer_unregisterRefreshRateCallback(void* ch, void* cb, void* data) {
    Choreographer* c = choreographer_of(ch);
    if (!c) return;
    std::lock_guard<std::mutex> hold(c->lock);
    for (auto it = c->rate_callbacks.begin(); it != c->rate_callbacks.end(); ++it) {
        if (it->first == reinterpret_cast<RefreshRateCallback>(cb) && it->second == data) {
            c->rate_callbacks.erase(it);
            return;
        }
    }
}

const FrameData* data_of(const void* p) { return static_cast<const FrameData*>(p); }
WINAPK_GUEST_ABI int64_t AChoreographerFrameCallbackData_getFrameTimeNanos(const void* d) {
    return d ? data_of(d)->frame_time_ns : 0;
}
WINAPK_GUEST_ABI size_t AChoreographerFrameCallbackData_getFrameTimelinesLength(const void*) { return 1; }
WINAPK_GUEST_ABI size_t AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex(const void*) { return 0; }
WINAPK_GUEST_ABI int64_t AChoreographerFrameCallbackData_getFrameTimelineVsyncId(const void* d, size_t) {
    return d ? data_of(d)->vsync_id : 0;
}
// The frame is presented a period after its vsync; the app's work is due before then.
WINAPK_GUEST_ABI int64_t AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(const void* d,
                                                                                                       size_t) {
    return d ? data_of(d)->frame_time_ns + kVsyncPeriodNs : 0;
}
WINAPK_GUEST_ABI int64_t AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(const void* d, size_t) {
    return d ? data_of(d)->frame_time_ns + kVsyncPeriodNs : 0;
}

#define WINAPK_CH(fn) {#fn, reinterpret_cast<void*>(&fn)}
const std::unordered_map<std::string, void*> kSymbols = {
    WINAPK_CH(AChoreographer_getInstance), WINAPK_CH(AChoreographer_postFrameCallback),
    WINAPK_CH(AChoreographer_postFrameCallbackDelayed), WINAPK_CH(AChoreographer_postFrameCallback64),
    WINAPK_CH(AChoreographer_postFrameCallbackDelayed64), WINAPK_CH(AChoreographer_postVsyncCallback),
    WINAPK_CH(AChoreographer_registerRefreshRateCallback), WINAPK_CH(AChoreographer_unregisterRefreshRateCallback),
    WINAPK_CH(AChoreographerFrameCallbackData_getFrameTimeNanos),
    WINAPK_CH(AChoreographerFrameCallbackData_getFrameTimelinesLength),
    WINAPK_CH(AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex),
    WINAPK_CH(AChoreographerFrameCallbackData_getFrameTimelineVsyncId),
    WINAPK_CH(AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos),
    WINAPK_CH(AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos),
};

}  // namespace

void* native_choreographer_resolve(const char* name) {
    auto it = kSymbols.find(name);
    return it == kSymbols.end() ? nullptr : it->second;
}

}  // namespace winapk::host

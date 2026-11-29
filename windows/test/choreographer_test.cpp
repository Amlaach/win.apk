// choreographer_test.cpp -- libandroid's AChoreographer (host/native_choreographer.cpp) as an app's
// native code calls it, on the shim's own ALooper, timerfd and eventfd: what is posted runs on the
// looper's thread, in order, at a vsync on the period's grid; nothing runs inside the call that
// registers it (a refresh-rate callback is told from the looper, as AOSP posts it, so a frame pacer
// that registers under the lock its callback takes, Swappy's, does not deadlock); and ASurfaceControl
// answers null (host/native_surface_control.cpp), so a client falls back to the window.

#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <thread>
#include <vector>

#include "native_choreographer.h"
#include "native_surface_control.h"
#include "swap_pacing.h"
#include "winapk/guest_abi.h"
#include "winapk/mini_bionic.h"

namespace {

int g_failures = 0;
void check(bool ok, const char* what) {
    std::printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    if (!ok) ++g_failures;
}

template <typename F> F ch(const char* name) {
    return reinterpret_cast<F>(winapk::host::native_choreographer_resolve(name));
}
template <typename F> F sc(const char* name) {
    return reinterpret_cast<F>(winapk::host::native_surface_control_resolve(name));
}
template <typename F> F shim(const char* name) { return reinterpret_cast<F>(winapk::mini_bionic_resolve(name)); }

using FrameCb = void(WINAPK_GUEST_ABI*)(int64_t, void*);
using VsyncCb = void(WINAPK_GUEST_ABI*)(const void*, void*);
using RateCb = void(WINAPK_GUEST_ABI*)(int64_t, void*);

const auto getInstance = ch<void*(WINAPK_GUEST_ABI*)()>("AChoreographer_getInstance");
const auto postFrame64 = ch<void(WINAPK_GUEST_ABI*)(void*, FrameCb, void*)>("AChoreographer_postFrameCallback64");
const auto postFrameDelayed64 =
    ch<void(WINAPK_GUEST_ABI*)(void*, FrameCb, void*, uint32_t)>("AChoreographer_postFrameCallbackDelayed64");
const auto postVsync = ch<void(WINAPK_GUEST_ABI*)(void*, VsyncCb, void*)>("AChoreographer_postVsyncCallback");
const auto registerRate =
    ch<void(WINAPK_GUEST_ABI*)(void*, RateCb, void*)>("AChoreographer_registerRefreshRateCallback");
const auto unregisterRate =
    ch<void(WINAPK_GUEST_ABI*)(void*, RateCb, void*)>("AChoreographer_unregisterRefreshRateCallback");
const auto frameTime = ch<int64_t(WINAPK_GUEST_ABI*)(const void*)>("AChoreographerFrameCallbackData_getFrameTimeNanos");
const auto timelines = ch<size_t(WINAPK_GUEST_ABI*)(const void*)>("AChoreographerFrameCallbackData_getFrameTimelinesLength");
const auto deadline =
    ch<int64_t(WINAPK_GUEST_ABI*)(const void*, size_t)>("AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos");

const auto looperPrepare = shim<void*(WINAPK_GUEST_ABI*)(int)>("ALooper_prepare");
const auto looperPollOnce = shim<int(WINAPK_GUEST_ABI*)(int, int*, int*, void**)>("ALooper_pollOnce");

struct GuestTimespec {
    int64_t sec, nsec;
};
int64_t now_ns() {
    static const auto clock_gettime = shim<int(WINAPK_GUEST_ABI*)(int, GuestTimespec*)>("clock_gettime");
    GuestTimespec ts{};
    clock_gettime(1, &ts);
    return ts.sec * 1000000000LL + ts.nsec;
}

// Runs the calling thread's looper until `done` or two seconds.
template <typename Done> bool poll_until(Done done) {
    const auto end = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    while (!done()) {
        if (std::chrono::steady_clock::now() > end) return false;
        looperPollOnce(50, nullptr, nullptr, nullptr);
    }
    return true;
}

// ---- frame callbacks ----

struct Frame {
    int tag;
    int64_t time;
    std::thread::id thread;
};
std::vector<Frame> g_frames;
int64_t g_posted_at = 0;
void* g_choreographer = nullptr;

void WINAPK_GUEST_ABI on_frame(int64_t time, void* data) {
    const int tag = static_cast<int>(reinterpret_cast<intptr_t>(data));
    g_frames.push_back({tag, time, std::this_thread::get_id()});
    // One posted from inside a frame callback runs at the next vsync, not in this one.
    if (tag == 2) postFrame64(g_choreographer, &on_frame, reinterpret_cast<void*>(intptr_t{4}));
}

void test_frames() {
    g_choreographer = getInstance();
    check(g_choreographer != nullptr, "a thread with a looper has a choreographer");
    check(getInstance() == g_choreographer, "the same one each time on that thread");
    g_posted_at = now_ns();
    for (intptr_t tag : {1, 2, 3}) postFrame64(g_choreographer, &on_frame, reinterpret_cast<void*>(tag));
    check(g_frames.empty(), "postFrameCallback64 runs nothing in the call");
    check(poll_until([] { return g_frames.size() >= 4; }), "the callbacks run from the looper");
    if (g_frames.size() < 4) return;
    check(g_frames[0].tag == 1 && g_frames[1].tag == 2 && g_frames[2].tag == 3, "in the order posted");
    check(g_frames[3].tag == 4, "one posted from a callback runs after them");
    bool here = true;
    for (const Frame& f : g_frames) here = here && f.thread == std::this_thread::get_id();
    check(here, "on the looper's thread");
    check(g_frames[0].time == g_frames[1].time && g_frames[1].time == g_frames[2].time, "one frame time for one vsync");
    check(g_frames[3].time > g_frames[2].time, "the next callback has a later vsync");
    const int64_t period = winapk::host::kVsyncPeriodNs;
    check(g_frames[0].time % period == 0 && g_frames[3].time % period == 0,
          "frame times are on the display period's grid (as Java's Choreographer's)");
    check(g_frames[3].time - g_frames[0].time >= period, "a period or more apart");
    check(g_frames[0].time + period > g_posted_at, "the first is the vsync after the post");
}

std::atomic<int64_t> g_delayed_ran{0};
void WINAPK_GUEST_ABI on_delayed(int64_t, void*) { g_delayed_ran = now_ns(); }

void test_delayed() {
    const int64_t posted = now_ns();
    postFrameDelayed64(getInstance(), &on_delayed, nullptr, 50);
    check(poll_until([] { return g_delayed_ran.load() != 0; }), "a delayed callback runs");
    check(g_delayed_ran - posted >= 50000000LL, "no sooner than its delay");
}

int64_t g_vsync_time = 0, g_vsync_deadline = 0;
size_t g_vsync_timelines = 0;
void WINAPK_GUEST_ABI on_vsync(const void* data, void*) {
    g_vsync_time = frameTime(data);
    g_vsync_timelines = timelines(data);
    g_vsync_deadline = deadline(data, 0);
}

void test_vsync_callback() {
    postVsync(getInstance(), &on_vsync, nullptr);
    check(poll_until([] { return g_vsync_time != 0; }), "a vsync callback runs");
    check(g_vsync_timelines == 1, "with one frame timeline");
    check(g_vsync_deadline == g_vsync_time + winapk::host::kVsyncPeriodNs, "due a period after its vsync");
}

// ---- refresh-rate callbacks ----

std::mutex g_pacer_lock;  // what a frame pacer holds as it registers, and its callback takes
std::atomic<int> g_rate_calls{0}, g_rate_inside{0}, g_rate_other{0};
std::atomic<int64_t> g_rate_period{0};
std::thread::id g_rate_thread;

void WINAPK_GUEST_ABI on_rate(int64_t period, void* data) {
    if (!g_pacer_lock.try_lock()) {
        ++g_rate_inside;  // would have deadlocked on a pacer's lock
        return;
    }
    g_pacer_lock.unlock();
    if (data == reinterpret_cast<void*>(intptr_t{2})) {
        ++g_rate_other;
        return;
    }
    g_rate_period = period;
    g_rate_thread = std::this_thread::get_id();
    ++g_rate_calls;
}

void test_refresh_rate() {
    void* c = getInstance();
    {
        std::lock_guard<std::mutex> hold(g_pacer_lock);
        registerRate(c, &on_rate, nullptr);
        registerRate(c, &on_rate, nullptr);  // the same pair again: one registration
        registerRate(c, &on_rate, reinterpret_cast<void*>(intptr_t{2}));
        check(g_rate_calls == 0 && g_rate_inside == 0, "registerRefreshRateCallback calls nothing in the call");
        unregisterRate(c, &on_rate, reinterpret_cast<void*>(intptr_t{2}));  // before the looper tells it
    }
    check(poll_until([] { return g_rate_calls > 0; }), "the callback hears the rate from the looper");
    for (int i = 0; i < 5; ++i) looperPollOnce(20, nullptr, nullptr, nullptr);
    check(g_rate_inside == 0, "never while the registering caller holds its lock");
    check(g_rate_calls == 1, "once for a pair registered twice");
    check(g_rate_other == 0, "not after it was unregistered");
    check(g_rate_period == winapk::host::kVsyncPeriodNs, "with the display's period");
    check(g_rate_thread == std::this_thread::get_id(), "on the looper's thread");
    registerRate(c, &on_rate, nullptr);  // registered already: told nothing new
    for (int i = 0; i < 5; ++i) looperPollOnce(20, nullptr, nullptr, nullptr);
    check(g_rate_calls == 1, "registering a registered pair again tells nothing");
    unregisterRate(c, &on_rate, nullptr);
}

void test_no_looper() {
    void* got = reinterpret_cast<void*>(1);
    std::thread([&] { got = getInstance(); }).join();
    check(got == nullptr, "a thread without a looper has no choreographer (null, as Android)");
}

void test_surface_control() {
    using CreateFromWindow = void*(WINAPK_GUEST_ABI*)(void*, const char*);
    using FromJava = void*(WINAPK_GUEST_ABI*)(void*, void*);
    const auto create_from_window = sc<CreateFromWindow>("ASurfaceControl_createFromWindow");
    const auto from_java = sc<FromJava>("ASurfaceControl_fromJava");
    check(create_from_window && from_java, "ASurfaceControl's functions resolve (Chromium loads them all at once)");
    int window = 0, object = 0;
    check(create_from_window && create_from_window(&window, "test") == nullptr,
          "createFromWindow answers null: no surface whose buffers would be dropped");
    check(from_java && from_java(nullptr, &object) == nullptr, "fromJava answers null too");
}

}  // namespace

int main() {
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    if (!getInstance || !postFrame64 || !postFrameDelayed64 || !postVsync || !registerRate || !unregisterRate ||
        !frameTime || !timelines || !deadline || !looperPrepare || !looperPollOnce) {
        std::printf("FAIL a function does not resolve\n");
        return 1;
    }
    test_no_looper();
    looperPrepare(0);
    test_frames();
    test_delayed();
    test_vsync_callback();
    test_refresh_rate();
    test_surface_control();
    std::printf(g_failures ? "%d FAILED\n" : "ALL PASSED\n", g_failures);
    return g_failures ? 1 : 0;
}

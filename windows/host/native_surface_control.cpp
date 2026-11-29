// native_surface_control.cpp -- the NDK's ASurfaceControl and ASurfaceTransaction (libandroid, API 29+).
//
// On Android a window's content is a tree of surfaces SurfaceFlinger composites; an app makes child
// surfaces (ASurfaceControl_create, _createFromWindow under a SurfaceView's window, _fromJava for a Java
// SurfaceControl) and changes them in atomic transactions: a buffer (an AHardwareBuffer with an acquire
// fence), geometry, visibility, z-order. When SurfaceFlinger latches the transaction it calls the
// transaction's OnCommit, and when the frame is on screen its OnComplete, with stats: when it was
// latched, the present fence, and per surface the fence that releases its previous buffer.
//
// Android has guaranteed the API since API 29, so code does not check for it: Chromium loads every
// function at once and ends the process when one is missing (gfx::SurfaceControl, LOG(FATAL) "Unable to
// load function ASurfaceControl_createFromWindow"), as soon as anything asks whether it may use
// SurfaceControl.
//
// Win.apk composites one window and the guest layer under it (native_window.h); it has no
// AHardwareBuffer to show and no compositor of surfaces. So no surface can be made: createFromWindow and
// fromJava answer null, as a device whose SurfaceFlinger refuses the surface does, and a client falls
// back to drawing to the window (EGL on ANativeWindow), where its frames are seen. Answering with a
// surface whose buffers are dropped would have it draw for nothing: a library that prefers SurfaceControl
// when it is there (Chrome's viz, a game's frame pacer) would show nothing. The functions are all there,
// so a client that loads them at once (Chromium) goes on, and a transaction (with no surfaces, or the
// tree of surfaces ASurfaceControl_create would make under one) is applied the way SurfaceFlinger answers
// one: its OnCommit and OnComplete run, in that order, on a thread of their own, with stats that say it
// was latched now, has no present fence and releases every previous buffer at once (fence -1, "already
// signaled"), so a client waiting on them goes on; a buffer set on a surface is let go (its acquire fence
// is closed, as SurfaceFlinger closes it once it has waited on it).

#include "native_surface_control.h"

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#include <windows.h>

#include "winapk/arm64_guest.h"
#include "winapk/guest_abi.h"
#include "winapk/mini_bionic.h"

namespace winapk::host {

namespace {

struct SurfaceControl {
    uint32_t magic = 0x4c544353;  // 'SCTL'
    std::atomic<int> refs{1};
    SurfaceControl* parent = nullptr;  // a reference of its own, or null (a window's root)
    std::string name;
    bool visible = true;
    int32_t z = 0;
};

using OnComplete = void(WINAPK_GUEST_ABI*)(void* context, void* stats);
using OnCommit = void(WINAPK_GUEST_ABI*)(void* context, void* stats);

struct Transaction {
    uint32_t magic = 0x4e585453;  // 'STXN'
    std::vector<SurfaceControl*> touched;  // each with a reference the transaction holds
    void* complete_ctx = nullptr;
    OnComplete complete = nullptr;
    void* commit_ctx = nullptr;
    OnCommit commit = nullptr;
};

// What a callback reads (ASurfaceTransactionStats_*): the transaction's surfaces and when it latched.
struct Stats {
    int64_t latch_ns = 0;
    std::vector<SurfaceControl*> controls;
};

void acquire_control(SurfaceControl* c) {
    if (c) c->refs.fetch_add(1);
}
void release_control(SurfaceControl* c) {
    while (c && c->refs.fetch_sub(1) == 1) {
        SurfaceControl* parent = c->parent;
        delete c;
        c = parent;  // its reference on the parent goes with it
    }
}

SurfaceControl* control_of(void* p) {
    auto* c = static_cast<SurfaceControl*>(p);
    return c && c->magic == 0x4c544353 ? c : nullptr;
}
Transaction* transaction_of(void* p) {
    auto* t = static_cast<Transaction*>(p);
    return t && t->magic == 0x4e585453 ? t : nullptr;
}

void touch(Transaction* t, SurfaceControl* c) {
    if (!t || !c) return;
    for (SurfaceControl* d : t->touched)
        if (d == c) return;
    acquire_control(c);
    t->touched.push_back(c);
}

// CLOCK_MONOTONIC as the guest reads it (the shim's clock_gettime), for latch times.
int64_t monotonic_ns() {
    struct GuestTimespec {
        int64_t sec, nsec;
    } ts{};
    using Fn = int(WINAPK_GUEST_ABI*)(int, GuestTimespec*);
    static const auto fn = reinterpret_cast<Fn>(mini_bionic_resolve("clock_gettime"));
    if (fn) fn(1, &ts);
    return ts.sec * 1000000000LL + ts.nsec;
}

// A guest's fence descriptor, ours to close (setBuffer's acquire fence).
void close_fence(int fd) {
    if (fd < 0) return;
    using Fn = int(WINAPK_GUEST_ABI*)(int);
    static const auto fn = reinterpret_cast<Fn>(mini_bionic_resolve("close"));
    if (fn) fn(fd);
}

// The callbacks' thread: applied transactions, in order.
std::mutex g_lock;
std::condition_variable g_wake;
std::deque<Transaction*> g_applied;
bool g_started = false;

void deliver(Transaction* t) {
    Stats stats;
    stats.latch_ns = monotonic_ns();
    stats.controls = t->touched;
    if (t->commit) {
        reinterpret_cast<OnCommit>(arm64::host_callable(reinterpret_cast<void*>(t->commit)))(t->commit_ctx, &stats);
    }
    if (t->complete) {
        reinterpret_cast<OnComplete>(arm64::host_callable(reinterpret_cast<void*>(t->complete)))(t->complete_ctx,
                                                                                                  &stats);
    }
    for (SurfaceControl* c : t->touched) release_control(c);
    delete t;
}

void callbacks_thread() {
    for (;;) {
        Transaction* t;
        {
            std::unique_lock<std::mutex> hold(g_lock);
            g_wake.wait(hold, [] { return !g_applied.empty(); });
            t = g_applied.front();
            g_applied.pop_front();
        }
        deliver(t);
    }
}

// ---- ASurfaceControl ----

// No surface of a window (the header says why): null, as Android answers when SurfaceFlinger refuses it.
WINAPK_GUEST_ABI void* ASurfaceControl_createFromWindow(void*, const char*) { return nullptr; }
WINAPK_GUEST_ABI void* ASurfaceControl_create(void* parent, const char* name) {
    SurfaceControl* p = control_of(parent);
    if (!p) return nullptr;
    auto* c = new SurfaceControl;
    acquire_control(p);
    c->parent = p;
    if (name) c->name = name;
    return c;
}
// A Java SurfaceControl (API 34): none to stand for, as for createFromWindow.
WINAPK_GUEST_ABI void* ASurfaceControl_fromJava(void*, void*) { return nullptr; }
WINAPK_GUEST_ABI void ASurfaceControl_acquire(void* control) { acquire_control(control_of(control)); }
WINAPK_GUEST_ABI void ASurfaceControl_release(void* control) { release_control(control_of(control)); }

// ---- ASurfaceTransaction ----

WINAPK_GUEST_ABI void* ASurfaceTransaction_create() { return new Transaction; }
WINAPK_GUEST_ABI void* ASurfaceTransaction_fromJava(void*, void* transaction) {
    return transaction ? new Transaction : nullptr;
}
WINAPK_GUEST_ABI void ASurfaceTransaction_delete(void* transaction) {
    Transaction* t = transaction_of(transaction);
    if (!t) return;
    for (SurfaceControl* c : t->touched) release_control(c);
    delete t;
}
// Applies what the transaction holds and starts over with an empty one, as Android's apply does: its
// callbacks run for this application (on the callbacks' thread), the object stays the caller's.
WINAPK_GUEST_ABI void ASurfaceTransaction_apply(void* transaction) {
    Transaction* t = transaction_of(transaction);
    if (!t) return;
    auto* applied = new Transaction;
    applied->touched.swap(t->touched);
    applied->complete = t->complete;
    applied->complete_ctx = t->complete_ctx;
    applied->commit = t->commit;
    applied->commit_ctx = t->commit_ctx;
    t->complete = nullptr;
    t->commit = nullptr;
    if (!applied->complete && !applied->commit) {
        for (SurfaceControl* c : applied->touched) release_control(c);
        delete applied;
        return;
    }
    std::lock_guard<std::mutex> hold(g_lock);
    if (!g_started) {
        std::thread(callbacks_thread).detach();
        g_started = true;
    }
    g_applied.push_back(applied);
    g_wake.notify_one();
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setOnComplete(void* transaction, void* context, void* callback) {
    if (Transaction* t = transaction_of(transaction)) {
        t->complete_ctx = context;
        t->complete = reinterpret_cast<OnComplete>(callback);
    }
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setOnCommit(void* transaction, void* context, void* callback) {
    if (Transaction* t = transaction_of(transaction)) {
        t->commit_ctx = context;
        t->commit = reinterpret_cast<OnCommit>(callback);
    }
}
WINAPK_GUEST_ABI void ASurfaceTransaction_reparent(void* transaction, void* control, void* new_parent) {
    SurfaceControl* c = control_of(control);
    if (!c) return;
    touch(transaction_of(transaction), c);
    SurfaceControl* p = control_of(new_parent);
    acquire_control(p);
    SurfaceControl* old = c->parent;
    c->parent = p;
    release_control(old);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setVisibility(void* transaction, void* control, int8_t visibility) {
    if (SurfaceControl* c = control_of(control)) {
        c->visible = visibility != 0;
        touch(transaction_of(transaction), c);
    }
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setZOrder(void* transaction, void* control, int32_t z) {
    if (SurfaceControl* c = control_of(control)) {
        c->z = z;
        touch(transaction_of(transaction), c);
    }
}
// The buffer is not shown (see the top of the file); the acquire fence is the transaction's to close.
WINAPK_GUEST_ABI void ASurfaceTransaction_setBuffer(void* transaction, void* control, void*, int acquire_fence) {
    touch(transaction_of(transaction), control_of(control));
    close_fence(acquire_fence);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setBufferWithRelease(void* transaction, void* control, void*,
                                                               int acquire_fence, void*, void*) {
    touch(transaction_of(transaction), control_of(control));
    close_fence(acquire_fence);
}
// The properties a surface keeps (geometry, color, transparency, data space, HDR metadata, frame rate,
// back pressure): kept by no compositor here, so taken and noted as touched.
WINAPK_GUEST_ABI void ASurfaceTransaction_setSurface(void* transaction, void* control) {
    touch(transaction_of(transaction), control_of(control));
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setGeometry(void* t, void* c, const void*, const void*, int32_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setCrop(void* t, void* c, const void*) { ASurfaceTransaction_setSurface(t, c); }
WINAPK_GUEST_ABI void ASurfaceTransaction_setPosition(void* t, void* c, int32_t, int32_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setBufferTransform(void* t, void* c, int32_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setScale(void* t, void* c, float, float) { ASurfaceTransaction_setSurface(t, c); }
WINAPK_GUEST_ABI void ASurfaceTransaction_setBufferTransparency(void* t, void* c, int8_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setDamageRegion(void* t, void* c, const void*, uint32_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setDesiredPresentTime(void*, int64_t) {}
WINAPK_GUEST_ABI void ASurfaceTransaction_setBufferAlpha(void* t, void* c, float) { ASurfaceTransaction_setSurface(t, c); }
WINAPK_GUEST_ABI void ASurfaceTransaction_setBufferDataSpace(void* t, void* c, int32_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setHdrMetadata_smpte2086(void* t, void* c, const void*) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setHdrMetadata_cta861_3(void* t, void* c, const void*) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setExtendedRangeBrightness(void* t, void* c, float, float) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setDesiredHdrHeadroom(void* t, void* c, float) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setColor(void* t, void* c, float, float, float, float, int32_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setFrameRate(void* t, void* c, float, int8_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setFrameRateWithChangeStrategy(void* t, void* c, float, int8_t, int8_t) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_clearFrameRate(void* t, void* c) { ASurfaceTransaction_setSurface(t, c); }
WINAPK_GUEST_ABI void ASurfaceTransaction_setEnableBackPressure(void* t, void* c, bool) {
    ASurfaceTransaction_setSurface(t, c);
}
WINAPK_GUEST_ABI void ASurfaceTransaction_setFrameTimeline(void*, int64_t) {}

// ---- ASurfaceTransactionStats ----

Stats* stats_of(void* p) { return static_cast<Stats*>(p); }
WINAPK_GUEST_ABI int64_t ASurfaceTransactionStats_getLatchTime(void* stats) {
    return stats ? stats_of(stats)->latch_ns : -1;
}
// No present fence: the frame counts as presented when it latched.
WINAPK_GUEST_ABI int ASurfaceTransactionStats_getPresentFenceFd(void*) { return -1; }

// The arrays getASurfaceControls hands out, by their length: releaseASurfaceControls is given the array
// alone, and lets go of the reference each entry holds.
std::mutex g_arrays_lock;
std::unordered_map<void**, size_t> g_arrays;

WINAPK_GUEST_ABI void ASurfaceTransactionStats_getASurfaceControls(void* stats, void*** out, size_t* count) {
    if (!out || !count) return;
    Stats* s = stats_of(stats);
    *count = s ? s->controls.size() : 0;
    auto** array = static_cast<void**>(std::malloc(sizeof(void*) * (*count ? *count : 1)));
    for (size_t i = 0; i < *count; ++i) {
        acquire_control(s->controls[i]);
        array[i] = s->controls[i];
    }
    *out = array;
    std::lock_guard<std::mutex> hold(g_arrays_lock);
    g_arrays[array] = *count;
}
WINAPK_GUEST_ABI void ASurfaceTransactionStats_releaseASurfaceControls(void** controls) {
    if (!controls) return;
    size_t n = 0;
    {
        std::lock_guard<std::mutex> hold(g_arrays_lock);
        auto it = g_arrays.find(controls);
        if (it != g_arrays.end()) {
            n = it->second;
            g_arrays.erase(it);
        }
    }
    for (size_t i = 0; i < n; ++i) release_control(control_of(controls[i]));
    std::free(controls);
}
WINAPK_GUEST_ABI int64_t ASurfaceTransactionStats_getAcquireTime(void* stats, void*) {
    return stats ? stats_of(stats)->latch_ns : -1;
}
// The previous buffer is released at once: -1, a fence already signaled.
WINAPK_GUEST_ABI int ASurfaceTransactionStats_getPreviousReleaseFenceFd(void*, void*) { return -1; }

#define WINAPK_SC(fn) {#fn, reinterpret_cast<void*>(&fn)}
const std::unordered_map<std::string, void*> kSymbols = {
    WINAPK_SC(ASurfaceControl_createFromWindow), WINAPK_SC(ASurfaceControl_create),
    WINAPK_SC(ASurfaceControl_fromJava), WINAPK_SC(ASurfaceControl_acquire), WINAPK_SC(ASurfaceControl_release),
    WINAPK_SC(ASurfaceTransaction_create), WINAPK_SC(ASurfaceTransaction_fromJava),
    WINAPK_SC(ASurfaceTransaction_delete), WINAPK_SC(ASurfaceTransaction_apply),
    WINAPK_SC(ASurfaceTransaction_setOnComplete), WINAPK_SC(ASurfaceTransaction_setOnCommit),
    WINAPK_SC(ASurfaceTransaction_reparent), WINAPK_SC(ASurfaceTransaction_setVisibility),
    WINAPK_SC(ASurfaceTransaction_setZOrder), WINAPK_SC(ASurfaceTransaction_setBuffer),
    WINAPK_SC(ASurfaceTransaction_setBufferWithRelease), WINAPK_SC(ASurfaceTransaction_setGeometry),
    WINAPK_SC(ASurfaceTransaction_setCrop), WINAPK_SC(ASurfaceTransaction_setPosition),
    WINAPK_SC(ASurfaceTransaction_setBufferTransform), WINAPK_SC(ASurfaceTransaction_setScale),
    WINAPK_SC(ASurfaceTransaction_setBufferTransparency), WINAPK_SC(ASurfaceTransaction_setDamageRegion),
    WINAPK_SC(ASurfaceTransaction_setDesiredPresentTime), WINAPK_SC(ASurfaceTransaction_setBufferAlpha),
    WINAPK_SC(ASurfaceTransaction_setBufferDataSpace), WINAPK_SC(ASurfaceTransaction_setHdrMetadata_smpte2086),
    WINAPK_SC(ASurfaceTransaction_setHdrMetadata_cta861_3), WINAPK_SC(ASurfaceTransaction_setExtendedRangeBrightness),
    WINAPK_SC(ASurfaceTransaction_setDesiredHdrHeadroom), WINAPK_SC(ASurfaceTransaction_setColor),
    WINAPK_SC(ASurfaceTransaction_setFrameRate), WINAPK_SC(ASurfaceTransaction_setFrameRateWithChangeStrategy),
    WINAPK_SC(ASurfaceTransaction_clearFrameRate), WINAPK_SC(ASurfaceTransaction_setEnableBackPressure),
    WINAPK_SC(ASurfaceTransaction_setFrameTimeline), WINAPK_SC(ASurfaceTransactionStats_getLatchTime),
    WINAPK_SC(ASurfaceTransactionStats_getPresentFenceFd),
    WINAPK_SC(ASurfaceTransactionStats_getASurfaceControls),
    WINAPK_SC(ASurfaceTransactionStats_releaseASurfaceControls), WINAPK_SC(ASurfaceTransactionStats_getAcquireTime),
    WINAPK_SC(ASurfaceTransactionStats_getPreviousReleaseFenceFd),
};

}  // namespace

void* native_surface_control_resolve(const char* name) {
    auto it = kSymbols.find(name);
    return it == kSymbols.end() ? nullptr : it->second;
}

}  // namespace winapk::host

// signal.cpp -- signals for guest code: the calls that set them up, and their
// delivery.
//
// Windows has no POSIX signals, but Android code depends on them in two ways:
//
//   * Faults. Crash reporters (Breakpad, Crashlytics, Sentry, Unity's) install
//     SIGSEGV/SIGABRT/... handlers with sigaction and expect to run when the
//     app crashes; managed runtimes (Mono, .NET, Dart) take SIGSEGV for their
//     null checks and stack guards and *recover*: the handler moves rip, or
//     fixes a mapping, and returns. Those arrive here as Windows exceptions:
//     a vectored exception handler (fault_handler) maps the exception to the
//     signal, builds a Bionic-layout siginfo_t and ucontext_t from the
//     CONTEXT, calls the recorded handler (on the alternate stack if the
//     action asks for it) and writes the register file back, so what the
//     handler changed is what the thread resumes with.
//   * Self-sent signals: raise(), kill(getpid(), sig), pthread_kill, tgkill,
//     and abort(), which is raise(SIGABRT). To the calling thread they are
//     delivered right away, as a call; to another thread that runs guest code
//     by suspending it, parking its registers on its own stack and resuming
//     it in winapk_sig_async_entry, which runs the handler there and restores
//     the registers (RtlRestoreContext). A thread in the shim or in Windows
//     (it may hold a Windows lock there) gets the signal posted instead, and
//     a wait it sleeps in (futex, condition variable, semaphore, poll, sleep)
//     is woken: it runs the handler when it leaves the wait, and the call
//     fails with EINTR or goes on as Linux's would (SignalWaitScope,
//     signal_take_posted). A signal blocked by the target's mask is left
//     pending and delivered when sigprocmask unblocks it.
//
// Semantics follow Linux and ART's libsigchain (what a device does, upstream's
// bionic_shim_sigchain.cpp being the reference):
//   - the handler runs with uc_sigmask | sa_mask | the signal (unless
//     SA_NODEFER) blocked, SA_RESETHAND resets the action first, SA_ONSTACK
//     switches to the sigaltstack unless already on it;
//   - a fault with no handler, an ignored one, or one that arrives while the
//     signal is blocked, is the crash: the handler returns
//     EXCEPTION_CONTINUE_SEARCH and the runtime's crash report (and HotSpot's
//     own handling, for its faults) take over;
//   - a handler that returns without changing anything (rip, or the mapping
//     it faulted on) gets the same fault again; after kMaxNoProgress times it
//     is treated as having declined, so a reporter that returns ends in the
//     crash report and not in an endless loop.
// What is not delivered: HotSpot's own faults (JIT code, jvm.dll), which it
// handles in its structured exception handler after every vectored one has
// passed; faults in arm64 guest code (the interpreter and JIT own those);
// handlers that live in an arm64 library (they would need an arm64
// ucontext). Windows writes the exception record below the faulting rsp, so
// the System V red zone of the interrupted frame is lost before any handler
// runs: a leaf function that resumes after a fault and kept live data there
// misbehaves; a handler that redirects rip, or fixes a mapping, does not.
//
// Layouts (x86_64, LP64): struct sigaction is {int sa_flags; handler;
// sigset_t sa_mask; sa_restorer} (bits/signal_types.h), stack_t {sp, flags,
// size}, sigset_t and sigset64_t one 64-bit word, siginfo_t 128 bytes,
// ucontext_t glibc's 936-byte layout (sys/ucontext.h). POSIX timers are still
// recorded only: they do not fire.

#include "bionic_internal.h"

#include "winapk/elf_loader.h"
#include "winapk/linker.h"
#include "winapk/mini_bionic.h"

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

#include <windows.h>
#include <tlhelp32.h>

namespace winapk::bionic {

namespace {

constexpr int kSigCount = 64;  // signals 1..64
// Linux x86_64 signal numbers (include/uapi/asm-generic/signal.h).
constexpr int kSigQuit = 3, kSigIll = 4, kSigTrap = 5, kSigAbrt = 6, kSigBus = 7, kSigFpe = 8, kSigKill = 9,
              kSigSegv = 11, kSigChld = 17, kSigCont = 18, kSigStop = 19, kSigTstp = 20, kSigTtin = 21, kSigTtou = 22,
              kSigUrg = 23, kSigXcpu = 24, kSigXfsz = 25, kSigWinch = 28, kSigSys = 31;
constexpr uint64_t bit(int sig) { return uint64_t{1} << (sig - 1); }
constexpr uint64_t kUnblockable = bit(kSigKill) | bit(kSigStop);
// sa_flags (include/uapi/asm-generic/signal-defs.h).
constexpr uint32_t kSaSiginfo = 0x4, kSaOnstack = 0x08000000, kSaRestart = 0x10000000, kSaNodefer = 0x40000000,
                   kSaResethand = 0x80000000;
// si_code values (include/uapi/asm-generic/siginfo.h).
constexpr int kSiTkill = -6;  // raise() and kill() are tgkill() in Bionic
constexpr int kSegvMaperr = 1, kSegvAccerr = 2, kBusAdraln = 1, kBusAdrerr = 2, kIllIllopc = 1, kIllPrvopc = 5,
              kFpeIntdiv = 1, kFpeIntovf = 2, kFpeFltdiv = 3, kFpeFltovf = 4, kFpeFltund = 5, kFpeFltres = 6,
              kFpeFltinv = 7, kFpeFltsub = 8, kTrapBrkpt = 1, kTrapTrace = 2;
constexpr int kSigBlock = 0, kSigUnblock = 1, kSigSetmask = 2;
constexpr int kSsOnstack = 1, kSsDisable = 2;
constexpr uint64_t kMinSigStkSz = 2048;
constexpr uintptr_t kSigDfl = 0, kSigIgn = 1;
constexpr int kMaxNoProgress = 3;

bool valid(int sig) { return sig >= 1 && sig <= kSigCount; }

const char* signal_name(int sig) {
    static const char* const kNames[] = {"", "SIGHUP", "SIGINT", "SIGQUIT", "SIGILL", "SIGTRAP", "SIGABRT", "SIGBUS",
                                         "SIGFPE", "SIGKILL", "SIGUSR1", "SIGSEGV", "SIGUSR2", "SIGPIPE", "SIGALRM",
                                         "SIGTERM", "SIGSTKFLT", "SIGCHLD", "SIGCONT", "SIGSTOP", "SIGTSTP", "SIGTTIN",
                                         "SIGTTOU", "SIGURG", "SIGXCPU", "SIGXFSZ", "SIGVTALRM", "SIGPROF", "SIGWINCH",
                                         "SIGIO", "SIGPWR", "SIGSYS"};
    return sig >= 1 && sig <= 31 ? kNames[sig] : "SIGRT";
}

// ---- Bionic's layouts -------------------------------------------------------------
struct GuestSigaction {
    int32_t flags;
    int32_t pad;
    void* handler;  // sa_handler and sa_sigaction share the slot
    uint64_t mask;
    void* restorer;
};
static_assert(sizeof(GuestSigaction) == 32 && offsetof(GuestSigaction, handler) == 8 &&
                  offsetof(GuestSigaction, mask) == 16,
              "Bionic LP64 struct sigaction");

struct GuestStack {
    void* sp;
    int32_t flags;
    int32_t pad;
    uint64_t size;
};
static_assert(sizeof(GuestStack) == 24, "Linux LP64 stack_t");

struct GuestSiginfo {
    int32_t signo, errno_, code, pad;
    union {
        struct {
            int32_t pid;
            uint32_t uid;
            uint64_t value;  // _rt._sigval
        } kill;
        struct {
            void* addr;
        } fault;
        uint8_t fill[112];
    };
};
static_assert(sizeof(GuestSiginfo) == 128 && offsetof(GuestSiginfo, fault) == 16, "Linux siginfo_t");

// mcontext_t.gregs indices (REG_* in sys/ucontext.h).
enum : int {
    kRegR8 = 0, kRegR9, kRegR10, kRegR11, kRegR12, kRegR13, kRegR14, kRegR15, kRegRdi, kRegRsi, kRegRbp, kRegRbx,
    kRegRdx, kRegRax, kRegRcx, kRegRsp, kRegRip, kRegEfl, kRegCsgsfs, kRegErr, kRegTrapno, kRegOldmask, kRegCr2,
    kRegCount
};
// struct _libc_fpstate is the FXSAVE image, which is also what CONTEXT.FltSave holds.
struct GuestFpstate {
    uint8_t bytes[512];
};
static_assert(sizeof(XMM_SAVE_AREA32) == sizeof(GuestFpstate), "FltSave is an FXSAVE image");
struct GuestMcontext {
    uint64_t gregs[kRegCount];
    GuestFpstate* fpregs;
    uint64_t reserved1[8];
};
struct GuestUcontext {
    uint64_t flags;
    GuestUcontext* link;
    GuestStack stack;
    GuestMcontext mcontext;
    uint64_t sigmask;
    uint8_t padding[128 - sizeof(uint64_t)];
    GuestFpstate fpregs_mem;
};
static_assert(offsetof(GuestUcontext, stack) == 16 && offsetof(GuestUcontext, mcontext) == 40 &&
                  offsetof(GuestUcontext, sigmask) == 296 && offsetof(GuestUcontext, fpregs_mem) == 424 &&
                  sizeof(GuestUcontext) == 936,
              "Bionic x86_64 ucontext_t");

using Handler1 = void(WINAPK_GUEST_ABI*)(int);
using Handler3 = void(WINAPK_GUEST_ABI*)(int, GuestSiginfo*, GuestUcontext*);

// ---- sigset_t -------------------------------------------------------------------------
WINAPK_GUEST_ABI int g_sigemptyset(uint64_t* set) {
    if (!set) return *guest_errno() = kEINVAL, -1;
    *set = 0;
    return 0;
}
WINAPK_GUEST_ABI int g_sigfillset(uint64_t* set) {
    if (!set) return *guest_errno() = kEINVAL, -1;
    *set = ~uint64_t{0};
    return 0;
}
WINAPK_GUEST_ABI int g_sigaddset(uint64_t* set, int sig) {
    if (!set || !valid(sig)) return *guest_errno() = kEINVAL, -1;
    *set |= bit(sig);
    return 0;
}
WINAPK_GUEST_ABI int g_sigdelset(uint64_t* set, int sig) {
    if (!set || !valid(sig)) return *guest_errno() = kEINVAL, -1;
    *set &= ~bit(sig);
    return 0;
}
WINAPK_GUEST_ABI int g_sigismember(const uint64_t* set, int sig) {
    if (!set || !valid(sig)) return *guest_errno() = kEINVAL, -1;
    return (*set & bit(sig)) ? 1 : 0;
}

// ---- the actions ----------------------------------------------------------------------
// One action per signal. The lock is a spin lock that knows its owner: a
// delivery injected into a thread that was suspended inside sigaction reads
// without it (a torn read of a record being replaced is the only harm, and the
// alternative is a thread waiting on itself).
class ActionLock {
public:
    void lock() {
        const uint32_t me = GetCurrentThreadId();
        uint32_t none = 0;
        while (!owner_.compare_exchange_weak(none, me, std::memory_order_acquire)) {
            none = 0;
            SwitchToThread();
        }
    }
    void unlock() { owner_.store(0, std::memory_order_release); }
    bool held_by_me() const { return owner_.load(std::memory_order_relaxed) == GetCurrentThreadId(); }

private:
    std::atomic<uint32_t> owner_{0};
};
ActionLock g_actions_lock;
GuestSigaction g_actions[kSigCount + 1];  // zero: SIG_DFL

GuestSigaction read_action(int sig) {
    if (g_actions_lock.held_by_me()) return g_actions[sig];
    g_actions_lock.lock();
    const GuestSigaction a = g_actions[sig];
    g_actions_lock.unlock();
    return a;
}

void reset_action(int sig) {
    if (g_actions_lock.held_by_me()) {
        g_actions[sig] = GuestSigaction{};
        return;
    }
    g_actions_lock.lock();
    g_actions[sig] = GuestSigaction{};
    g_actions_lock.unlock();
}

WINAPK_GUEST_ABI int g_sigaction(int sig, const GuestSigaction* act, GuestSigaction* old) {
    if (!valid(sig) || ((sig == kSigKill || sig == kSigStop) && act)) return *guest_errno() = kEINVAL, -1;
    // The guest's pointers are touched outside the lock: a bad one faults
    // there, where a delivery can still take the lock.
    GuestSigaction incoming{};
    if (act) incoming = *act;
    g_actions_lock.lock();
    const GuestSigaction previous = g_actions[sig];
    if (act) g_actions[sig] = incoming;
    g_actions_lock.unlock();
    if (old) *old = previous;
    return 0;
}

// Bionic's signal(): sigaction with SA_RESTART | SA_ONSTACK and an empty mask.
WINAPK_GUEST_ABI void* g_signal(int sig, void* handler) {
    if (!valid(sig) || sig == kSigKill || sig == kSigStop) {
        *guest_errno() = kEINVAL;
        return reinterpret_cast<void*>(-1);  // SIG_ERR
    }
    GuestSigaction act{};
    act.flags = static_cast<int32_t>(kSaRestart | kSaOnstack);
    act.handler = handler;
    GuestSigaction old{};
    g_sigaction(sig, &act, &old);
    return old.handler;
}

// ---- per-thread state -----------------------------------------------------------------
struct ThreadSignals {
    uint64_t mask = 0;     // blocked
    uint64_t pending = 0;  // sent to this thread while blocked
    GuestStack altstack{nullptr, kSsDisable, 0, 0};
    // The last fault delivered and how many times the handler returned
    // without moving past it (see kMaxNoProgress).
    int np_sig = 0;
    uint64_t np_rip = 0;
    uint64_t np_addr = 0;
    int np_count = 0;
    uint64_t handlers_run = 0;  // what pause and sigsuspend wait on
};
thread_local ThreadSignals t_sig{};

bool altstack_enabled(const ThreadSignals& ts) { return ts.altstack.sp && !(ts.altstack.flags & kSsDisable); }

// Bionic gives every thread an alternate signal stack at its start
// (pthread_create's __init_alternate_signal_stack: SIGNAL_STACK_SIZE_WITHOUT_GUARD,
// 16 KiB, under a guard page), so a SA_ONSTACK handler, a crash reporter's
// above all, runs even when the fault is a stack overflow. Here each thread
// that runs guest code gets one the first time it does, unless the guest set
// its own: reserved only, and committed when a handler first runs on it, so a
// thread that never takes a signal costs address space and no memory.
// Released when the thread ends. A reservation takes 64 KiB of address space
// whatever its size, and the host functions a handler calls (the CRT's
// formatting) want more stack than Bionic's, so the stack is all of it but the
// guard page, 60 KiB, and sigaltstack reports that size.
constexpr size_t kOwnAltStackGuard = 4096;
constexpr size_t kOwnAltStackSize = 64 * 1024 - kOwnAltStackGuard;
struct OwnAltStack {
    char* region = nullptr;  // guard page, then the stack
    bool tried = false;
    bool committed = false;
    ~OwnAltStack() {
        if (region) VirtualFree(region, 0, MEM_RELEASE);
    }
};
thread_local OwnAltStack t_own_alt;

// The thread's own alternate stack, committed: true if usable.
bool commit_own_altstack(const ThreadSignals& ts) {
    OwnAltStack& o = t_own_alt;
    if (!o.region || ts.altstack.sp != o.region + kOwnAltStackGuard) return true;  // the guest's own
    if (o.committed) return true;
    o.committed = VirtualAlloc(o.region + kOwnAltStackGuard, kOwnAltStackSize, MEM_COMMIT, PAGE_READWRITE) != nullptr;
    return o.committed;
}

bool on_altstack(const ThreadSignals& ts, const void* sp) {
    if (!altstack_enabled(ts)) return false;
    const auto lo = reinterpret_cast<uintptr_t>(ts.altstack.sp);
    const auto p = reinterpret_cast<uintptr_t>(sp);
    return p >= lo && p < lo + ts.altstack.size;
}

WINAPK_GUEST_ABI int g_sigaltstack(const GuestStack* ss, GuestStack* old) {
    ThreadSignals& ts = t_sig;
    const bool running_on_it = on_altstack(ts, __builtin_frame_address(0));
    if (old) {
        *old = ts.altstack;
        old->flags = altstack_enabled(ts) ? (running_on_it ? kSsOnstack : 0) : kSsDisable;
    }
    if (ss) {
        if (running_on_it) return *guest_errno() = kEPERM, -1;
        if (ss->flags & kSsDisable) {
            ts.altstack = GuestStack{nullptr, kSsDisable, 0, 0};
        } else {
            if (ss->size < kMinSigStkSz) return *guest_errno() = kENOMEM, -1;
            ts.altstack = GuestStack{ss->sp, 0, 0, ss->size};
        }
    }
    return 0;
}

int raise_self(int sig);

// ---- signals posted to a thread that is not in guest code ------------------------------
// A thread that another one signals is redirected to the handler only when it is stopped in
// guest code (inject). Anywhere else it may be inside Windows holding a lock the handler's own
// calls want (the heap's, the loader's), so the signal is posted to it instead: a bit in its
// ThreadPost, which it takes when it next leaves a wait or calls sched_yield or sigprocmask
// (signal_take_posted). A wait it sleeps in is woken for it: the address the wait sleeps on and
// how to wake it are kept here while the wait lasts (SignalWaitScope), and sleeps that are not
// WaitOnAddress also wait on the event.
struct ThreadPost {
    uint32_t tid = 0;
    uint64_t created = 0;  // the thread's creation time: Windows hands a thread id out again
    std::atomic<uint64_t> posted{0};
    std::atomic<const void*> wait_addr{nullptr};
    std::atomic<void (*)()> wake{nullptr};
    HANDLE event = nullptr;
    ~ThreadPost() {
        if (event) CloseHandle(event);
    }
};
std::mutex g_posts_lock;
std::unordered_map<uint32_t, std::shared_ptr<ThreadPost>> g_posts;

uint64_t creation_time(HANDLE thread) {
    FILETIME created, exited, kernel, user;
    if (!GetThreadTimes(thread, &created, &exited, &kernel, &user)) return 0;
    return (uint64_t{created.dwHighDateTime} << 32) | created.dwLowDateTime;
}

// The record of thread `tid`, made by whichever side asks first: the thread itself, or one that
// posts to it before it ever waited.
std::shared_ptr<ThreadPost> post_for(uint32_t tid, uint64_t created) {
    std::lock_guard<std::mutex> hold(g_posts_lock);
    std::shared_ptr<ThreadPost>& p = g_posts[tid];
    if (!p || p->created != created) {
        p = std::make_shared<ThreadPost>();
        p->tid = tid;
        p->created = created;
        p->event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    }
    return p;
}

// The calling thread's record, dropped from the table when the thread ends.
struct OwnPost {
    std::shared_ptr<ThreadPost> p;
    ~OwnPost() {
        if (!p) return;
        std::lock_guard<std::mutex> hold(g_posts_lock);
        const auto it = g_posts.find(p->tid);
        if (it != g_posts.end() && it->second == p) g_posts.erase(it);
    }
};
thread_local OwnPost t_post;
ThreadPost& own_post() {
    if (!t_post.p) t_post.p = post_for(GetCurrentThreadId(), creation_time(GetCurrentThread()));
    return *t_post.p;
}

// Wakes the wait `post`'s thread sleeps in, if any. Called with no thread suspended: the wake
// functions take locks.
void wake_waiter(const ThreadPost& post) {
    if (post.event) SetEvent(post.event);
    const void* addr = post.wait_addr.load();
    if (!addr) return;
    if (void (*wake)() = post.wake.load()) {
        wake();
    } else {
        WakeByAddressAll(const_cast<void*>(addr));
    }
}

// Delivers what was sent to this thread while blocked and is unblocked now.
void deliver_pending() {
    ThreadSignals& ts = t_sig;
    while (uint64_t ready = ts.pending & ~ts.mask) {
        int sig = 1;
        while (!(ready & bit(sig))) ++sig;
        ts.pending &= ~bit(sig);
        raise_self(sig);
    }
}

int apply_mask(int how, const uint64_t* set, uint64_t* old) {
    ThreadSignals& ts = t_sig;
    const uint64_t previous = ts.mask;
    if (set) {
        switch (how) {
            case kSigBlock: ts.mask |= *set; break;
            case kSigUnblock: ts.mask &= ~*set; break;
            case kSigSetmask: ts.mask = *set; break;
            default: return kEINVAL;
        }
        ts.mask &= ~kUnblockable;
    }
    if (old) *old = previous;
    if (set) {
        deliver_pending();
        signal_take_posted();
    }
    return 0;
}
WINAPK_GUEST_ABI int g_sigprocmask(int how, const uint64_t* set, uint64_t* old) {
    const int err = apply_mask(how, set, old);
    if (err) return *guest_errno() = err, -1;
    return 0;
}
WINAPK_GUEST_ABI int g_pthread_sigmask(int how, const uint64_t* set, uint64_t* old) {
    return apply_mask(how, set, old);  // an errno value, not -1
}
WINAPK_GUEST_ABI int g_sigpending(uint64_t* set) {
    if (set) *set = t_sig.pending;
    return 0;
}

// ---- running a handler ----------------------------------------------------------------

// The thread's own stack bounds while a handler runs on the alternate stack
// (run_handler), so a longjmp out of the handler can put them back.
struct AltStackSwap {
    bool active = false;
    void* base = nullptr;
    void* limit = nullptr;
    uintptr_t lo = 0, hi = 0;  // the alternate stack
};
thread_local AltStackSwap t_alt_swap;

}  // namespace

// longjmp (setjmp.cpp) to `rsp`: when that leaves the alternate stack a
// handler runs on, the thread's own stack bounds go back into the TEB.
extern "C" void winapk_sig_stack_fixup(uint64_t rsp) {
    AltStackSwap& swap = t_alt_swap;
    if (!swap.active || (rsp >= swap.lo && rsp < swap.hi)) return;
    auto* tib = reinterpret_cast<NT_TIB*>(NtCurrentTeb());
    tib->StackBase = swap.base;
    tib->StackLimit = swap.limit;
    swap = AltStackSwap{};
}

namespace {

// Calls the System V function `fn(a, b, c)` with rsp moved to `sp` (the top
// of the alternate stack) for the duration of the call. rbp keeps the old
// rsp; the callee preserves it. sysv_abi, so the C++ caller already treats
// rsi, rdi and xmm6-15 as clobbered.
extern "C" __attribute__((naked, sysv_abi)) void winapk_sig_call_on_stack(void* /*sp*/, void* /*fn*/,
                                                                           int64_t /*a*/, void* /*b*/, void* /*c*/) {
    __asm__ volatile(
        "pushq %%rbp\n"
        "movq %%rsp, %%rbp\n"
        "movq %%rdi, %%rsp\n"
        "andq $-16, %%rsp\n"
        "movq %%rsi, %%rax\n"
        "movq %%rdx, %%rdi\n"
        "movq %%rcx, %%rsi\n"
        "movq %%r8, %%rdx\n"
        "call *%%rax\n"
        "movq %%rbp, %%rsp\n"
        "popq %%rbp\n"
        "ret\n" ::
            : "memory");
}

void context_to_ucontext(const CONTEXT& c, GuestUcontext* uc) {
    uint64_t* g = uc->mcontext.gregs;
    g[kRegR8] = c.R8;
    g[kRegR9] = c.R9;
    g[kRegR10] = c.R10;
    g[kRegR11] = c.R11;
    g[kRegR12] = c.R12;
    g[kRegR13] = c.R13;
    g[kRegR14] = c.R14;
    g[kRegR15] = c.R15;
    g[kRegRdi] = c.Rdi;
    g[kRegRsi] = c.Rsi;
    g[kRegRbp] = c.Rbp;
    g[kRegRbx] = c.Rbx;
    g[kRegRdx] = c.Rdx;
    g[kRegRax] = c.Rax;
    g[kRegRcx] = c.Rcx;
    g[kRegRsp] = c.Rsp;
    g[kRegRip] = c.Rip;
    g[kRegEfl] = c.EFlags;
    g[kRegCsgsfs] = static_cast<uint64_t>(c.SegCs) | (static_cast<uint64_t>(c.SegGs) << 16) |
                    (static_cast<uint64_t>(c.SegFs) << 32);
    std::memcpy(&uc->fpregs_mem, &c.FltSave, sizeof(uc->fpregs_mem));
    uc->mcontext.fpregs = &uc->fpregs_mem;
}

// What the handler may have changed: the general registers, flags and the
// FP/SSE state. Segments are not the guest's to change.
void ucontext_to_context(const GuestUcontext& uc, CONTEXT* c) {
    const uint64_t* g = uc.mcontext.gregs;
    c->R8 = g[kRegR8];
    c->R9 = g[kRegR9];
    c->R10 = g[kRegR10];
    c->R11 = g[kRegR11];
    c->R12 = g[kRegR12];
    c->R13 = g[kRegR13];
    c->R14 = g[kRegR14];
    c->R15 = g[kRegR15];
    c->Rdi = g[kRegRdi];
    c->Rsi = g[kRegRsi];
    c->Rbp = g[kRegRbp];
    c->Rbx = g[kRegRbx];
    c->Rdx = g[kRegRdx];
    c->Rax = g[kRegRax];
    c->Rcx = g[kRegRcx];
    c->Rsp = g[kRegRsp];
    c->Rip = g[kRegRip];
    c->EFlags = static_cast<DWORD>(g[kRegEfl]);
    if (uc.mcontext.fpregs == &uc.fpregs_mem) {
        std::memcpy(&c->FltSave, &uc.fpregs_mem, sizeof(c->FltSave));
        c->MxCsr = c->FltSave.MxCsr;
    }
}

bool handler_in_arm64_image(const void* handler) {
    GuestLinker* linker = GuestLinker::process();
    const ElfImage* img = linker ? linker->image_containing(handler) : nullptr;
    return img && img->is_arm64();
}

// Runs `act` for `sig` on this thread with the mask Linux gives a handler,
// `ctx` being the interrupted registers; what the handler left in the
// ucontext is written back to `ctx`. SA_RESETHAND has already been applied.
void run_handler(int sig, const GuestSigaction& act, GuestSiginfo* info, CONTEXT* ctx, uint64_t trapno = 0,
                 uint64_t err = 0) {
    ThreadSignals& ts = t_sig;
    ++ts.handlers_run;
    alignas(16) GuestUcontext uc;
    std::memset(&uc, 0, sizeof(uc));
    context_to_ucontext(*ctx, &uc);
    uc.mcontext.gregs[kRegTrapno] = trapno;
    uc.mcontext.gregs[kRegErr] = err;
    uc.mcontext.gregs[kRegOldmask] = ts.mask;
    uc.sigmask = ts.mask;
    const bool already_on_alt = on_altstack(ts, __builtin_frame_address(0));
    uc.stack = ts.altstack;
    uc.stack.flags = altstack_enabled(ts) ? (already_on_alt ? kSsOnstack : 0) : kSsDisable;
    if (info) {
        uc.mcontext.gregs[kRegCr2] = (sig == kSigSegv || sig == kSigBus) ? reinterpret_cast<uint64_t>(info->fault.addr) : 0;
    }

    uint64_t during = ts.mask | act.mask;
    if (!(static_cast<uint32_t>(act.flags) & kSaNodefer)) during |= bit(sig);
    ts.mask = during & ~kUnblockable;

    const bool use_alt = (static_cast<uint32_t>(act.flags) & kSaOnstack) && altstack_enabled(ts) && !already_on_alt &&
                         commit_own_altstack(ts);
    const bool with_info = static_cast<uint32_t>(act.flags) & kSaSiginfo;
    if (use_alt) {
        void* top = static_cast<char*>(ts.altstack.sp) + ts.altstack.size;
        // Windows checks a thread's stack against its TEB: __chkstk probes from
        // StackLimit down to the new rsp, and exception dispatch wants frames
        // within [StackLimit, StackBase). Left as the thread's own, a host
        // function with a large frame called from a handler on an alternate
        // stack below the thread's probed down the whole gap and ended in a
        // stack overflow (Google Maps: its crash handler's vsnprintf, so the
        // first fault was never reported). For the call the alternate stack's
        // bounds are the thread's, as a fiber's are; a handler that longjmps
        // out gets the thread's back in winapk_sig_stack_fixup.
        auto* tib = reinterpret_cast<NT_TIB*>(NtCurrentTeb());
        AltStackSwap& swap = t_alt_swap;
        const AltStackSwap outer = swap;
        swap = AltStackSwap{true, tib->StackBase, tib->StackLimit, reinterpret_cast<uintptr_t>(ts.altstack.sp),
                            reinterpret_cast<uintptr_t>(top)};
        tib->StackBase = top;
        tib->StackLimit = ts.altstack.sp;
        winapk_sig_call_on_stack(top, act.handler, sig, with_info ? info : nullptr, with_info ? &uc : nullptr);
        tib->StackBase = swap.base;
        tib->StackLimit = swap.limit;
        swap = outer;
    } else if (with_info) {
        reinterpret_cast<Handler3>(act.handler)(sig, info, &uc);
    } else {
        reinterpret_cast<Handler1>(act.handler)(sig);
    }

    ucontext_to_context(uc, ctx);
    // rt_sigreturn restores the frame's uc_sigmask, which the handler may
    // have edited; untouched, it is the mask from before.
    ts.mask = uc.sigmask & ~kUnblockable;
    deliver_pending();
}

// ---- faults -------------------------------------------------------------------------

bool committed(const void* addr) {
    MEMORY_BASIC_INFORMATION mbi{};
    return VirtualQuery(addr, &mbi, sizeof(mbi)) && mbi.State == MEM_COMMIT;
}

// The signal and si_code a Windows exception stands for; false for one that
// is no signal (C++ exceptions, debugger notifications, ...).
bool classify(const EXCEPTION_RECORD& r, uint64_t rip, int* sig, int* code, void** addr) {
    const void* at = r.NumberParameters >= 2 ? reinterpret_cast<const void*>(r.ExceptionInformation[1]) : nullptr;
    *addr = reinterpret_cast<void*>(rip);
    switch (r.ExceptionCode) {
        case EXCEPTION_ACCESS_VIOLATION:
            *sig = kSigSegv;
            *code = committed(at) ? kSegvAccerr : kSegvMaperr;
            *addr = const_cast<void*>(at);
            return true;
        case EXCEPTION_STACK_OVERFLOW:
            *sig = kSigSegv;
            *code = kSegvMaperr;
            *addr = const_cast<void*>(at);
            return true;
        case EXCEPTION_IN_PAGE_ERROR:
            *sig = kSigBus;
            *code = kBusAdrerr;
            *addr = const_cast<void*>(at);
            return true;
        case EXCEPTION_DATATYPE_MISALIGNMENT: *sig = kSigBus; *code = kBusAdraln; return true;
        case EXCEPTION_ILLEGAL_INSTRUCTION: *sig = kSigIll; *code = kIllIllopc; return true;
        case EXCEPTION_PRIV_INSTRUCTION: *sig = kSigIll; *code = kIllPrvopc; return true;
        case EXCEPTION_INT_DIVIDE_BY_ZERO: *sig = kSigFpe; *code = kFpeIntdiv; return true;
        case EXCEPTION_INT_OVERFLOW: *sig = kSigFpe; *code = kFpeIntovf; return true;
        case EXCEPTION_FLT_DIVIDE_BY_ZERO: *sig = kSigFpe; *code = kFpeFltdiv; return true;
        case EXCEPTION_FLT_OVERFLOW: *sig = kSigFpe; *code = kFpeFltovf; return true;
        case EXCEPTION_FLT_UNDERFLOW: *sig = kSigFpe; *code = kFpeFltund; return true;
        case EXCEPTION_FLT_INEXACT_RESULT: *sig = kSigFpe; *code = kFpeFltres; return true;
        case EXCEPTION_FLT_INVALID_OPERATION:
        case EXCEPTION_FLT_DENORMAL_OPERAND: *sig = kSigFpe; *code = kFpeFltinv; return true;
        case EXCEPTION_FLT_STACK_CHECK: *sig = kSigFpe; *code = kFpeFltsub; return true;
        case EXCEPTION_BREAKPOINT: *sig = kSigTrap; *code = kTrapBrkpt; return true;
        case EXCEPTION_SINGLE_STEP: *sig = kSigTrap; *code = kTrapTrace; return true;
        default: return false;
    }
}

// x86 trap numbers and page-fault error bits, for gregs[REG_TRAPNO] and
// gregs[REG_ERR] (Breakpad and Mono print them).
void fill_trap(const EXCEPTION_RECORD& r, uint64_t* trapno, uint64_t* err) {
    *trapno = 0;
    *err = 0;
    switch (r.ExceptionCode) {
        case EXCEPTION_ACCESS_VIOLATION:
        case EXCEPTION_STACK_OVERFLOW:
        case EXCEPTION_IN_PAGE_ERROR: {
            *trapno = 14;
            const ULONG_PTR kind = r.NumberParameters >= 1 ? r.ExceptionInformation[0] : 0;
            const void* at = r.NumberParameters >= 2 ? reinterpret_cast<const void*>(r.ExceptionInformation[1]) : nullptr;
            *err = (committed(at) ? 1u : 0u) | (kind == 1 ? 2u : 0u) | (kind == 8 ? 16u : 0u);
            return;
        }
        case EXCEPTION_ILLEGAL_INSTRUCTION: *trapno = 6; return;
        case EXCEPTION_PRIV_INSTRUCTION: *trapno = 13; return;
        case EXCEPTION_INT_DIVIDE_BY_ZERO: *trapno = 0; return;
        case EXCEPTION_BREAKPOINT: *trapno = 3; return;
        case EXCEPTION_SINGLE_STEP: *trapno = 1; return;
        case EXCEPTION_FLT_DIVIDE_BY_ZERO:
        case EXCEPTION_FLT_OVERFLOW:
        case EXCEPTION_FLT_UNDERFLOW:
        case EXCEPTION_FLT_INEXACT_RESULT:
        case EXCEPTION_FLT_INVALID_OPERATION:
        case EXCEPTION_FLT_DENORMAL_OPERAND:
        case EXCEPTION_FLT_STACK_CHECK: *trapno = 19; return;
        default: return;
    }
}

bool guest_code(const void* p, bool* arm64) {
    GuestLinker* linker = GuestLinker::process();
    const ElfImage* img = linker ? linker->image_containing(p) : nullptr;
    if (!img) return false;
    *arm64 = img->is_arm64();
    return true;
}

// A return address into a guest library among the words above rsp: the
// guest called a host function that faulted on its behalf (memcpy on a bad
// pointer). Guest code has no unwind tables, so the stack is scanned.
bool stack_has_guest_frame(uint64_t rsp) {
    MEMORY_BASIC_INFORMATION mbi{};
    if (!VirtualQuery(reinterpret_cast<const void*>(rsp), &mbi, sizeof(mbi)) || mbi.State != MEM_COMMIT) return false;
    const auto* top = reinterpret_cast<const uint64_t*>(rsp);
    const auto* end = reinterpret_cast<const uint64_t*>(static_cast<const char*>(mbi.BaseAddress) + mbi.RegionSize);
    for (const uint64_t* p = top; p < end && p < top + 4096; ++p) {
        bool arm64 = false;
        if (*p && guest_code(reinterpret_cast<const void*>(*p), &arm64) && !arm64) return true;
    }
    return false;
}

// Whether a fault at `rip` is the guest's to handle. Not: a fault in code no
// module owns (HotSpot's JIT code, its implicit null checks and safepoint
// polls, which its own handler takes after every vectored one declined), in
// the JVM's DLLs, in arm64 guest code (the interpreter's business), or in a
// Windows DLL with no guest frame on the stack (the host's own).
bool fault_for_guest(uint64_t rip, uint64_t rsp) {
    bool arm64 = false;
    if (guest_code(reinterpret_cast<const void*>(rip), &arm64)) return !arm64;
    HMODULE mod = nullptr;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                            reinterpret_cast<LPCWSTR>(rip), &mod) ||
        !mod) {
        return false;
    }
    wchar_t path[MAX_PATH];
    const DWORD len = GetModuleFileNameW(mod, path, MAX_PATH);
    if (!len || len >= MAX_PATH) return false;
    for (DWORD i = 0; i < len; ++i) path[i] = static_cast<wchar_t>(towlower(path[i]));
    if (std::wcsstr(path, L"\\jvm.dll") || std::wcsstr(path, L"\\java.dll")) return false;
    wchar_t windir[MAX_PATH];
    const UINT wn = GetSystemWindowsDirectoryW(windir, MAX_PATH);
    if (wn && wn < MAX_PATH) {
        for (UINT i = 0; i < wn; ++i) windir[i] = static_cast<wchar_t>(towlower(windir[i]));
        if (std::wcsncmp(path, windir, wn) == 0) return stack_has_guest_frame(rsp);
    }
    return true;
}

// After a handler returned without moving rip: did it make the access legal
// (a mapping the handler committed or unprotected)?
bool access_now_permitted(const EXCEPTION_RECORD& r) {
    if (r.ExceptionCode != EXCEPTION_ACCESS_VIOLATION || r.NumberParameters < 2) return false;
    MEMORY_BASIC_INFORMATION mbi{};
    const auto* at = reinterpret_cast<const void*>(r.ExceptionInformation[1]);
    if (!VirtualQuery(at, &mbi, sizeof(mbi)) || mbi.State != MEM_COMMIT || (mbi.Protect & PAGE_GUARD)) return false;
    const DWORD p = mbi.Protect & 0xff;
    switch (r.ExceptionInformation[0]) {
        case 0: return p != PAGE_NOACCESS;
        case 1: return p == PAGE_READWRITE || p == PAGE_WRITECOPY || p == PAGE_EXECUTE_READWRITE || p == PAGE_EXECUTE_WRITECOPY;
        default: return p == PAGE_EXECUTE || p == PAGE_EXECUTE_READ || p == PAGE_EXECUTE_READWRITE || p == PAGE_EXECUTE_WRITECOPY;
    }
}

void note(const char* text) {
    std::fputs(text, stderr);
    std::fflush(stderr);
}

LONG CALLBACK fault_handler(EXCEPTION_POINTERS* e) {
    const EXCEPTION_RECORD& rec = *e->ExceptionRecord;
    CONTEXT* ctx = e->ContextRecord;
    const uint64_t rip = ctx->Rip;
    int sig = 0, code = 0;
    void* addr = nullptr;
    if (!classify(rec, rip, &sig, &code, &addr)) return EXCEPTION_CONTINUE_SEARCH;
    const GuestSigaction act = read_action(sig);
    const auto h = reinterpret_cast<uintptr_t>(act.handler);
    if (h == kSigDfl || h == kSigIgn) return EXCEPTION_CONTINUE_SEARCH;  // the default action: a crash
    if (!fault_for_guest(rip, ctx->Rsp)) return EXCEPTION_CONTINUE_SEARCH;

    ThreadSignals& ts = t_sig;
    char line[256];
    if (ts.mask & bit(sig)) {
        std::snprintf(line, sizeof line, "[win.apk] %s at 0x%llx while the thread blocks it: not delivered to the guest\n",
                      signal_name(sig), static_cast<unsigned long long>(rip));
        note(line);
        return EXCEPTION_CONTINUE_SEARCH;
    }
    if (handler_in_arm64_image(act.handler)) {
        static std::once_flag once;
        std::call_once(once, [] {
            note("[win.apk] a signal handler in an arm64 library cannot be called for an x86_64 fault; not delivered\n");
        });
        return EXCEPTION_CONTINUE_SEARCH;
    }
    const bool same = ts.np_sig == sig && ts.np_rip == rip && ts.np_addr == reinterpret_cast<uint64_t>(addr);
    if (same && ts.np_count >= kMaxNoProgress) {
        std::snprintf(line, sizeof line,
                      "[win.apk] the guest's %s handler returned %d times without moving past rip 0x%llx (address 0x%llx):"
                      " treating the fault as unhandled\n",
                      signal_name(sig), ts.np_count, static_cast<unsigned long long>(rip),
                      static_cast<unsigned long long>(reinterpret_cast<uint64_t>(addr)));
        note(line);
        // The count stays: the crash path never resumes the thread, and a
        // second dispatch of the same fault (a debugger's second chance) must
        // not start the handler over.
        return EXCEPTION_CONTINUE_SEARCH;
    }
    if (!same) {
        ts.np_sig = sig;
        ts.np_rip = rip;
        ts.np_addr = reinterpret_cast<uint64_t>(addr);
        ts.np_count = 0;
    }
    if (static_cast<uint32_t>(act.flags) & kSaResethand) reset_action(sig);

    alignas(16) GuestSiginfo info;
    std::memset(&info, 0, sizeof(info));
    info.signo = sig;
    info.code = code;
    info.fault.addr = addr;
    uint64_t trapno = 0, err = 0;
    fill_trap(rec, &trapno, &err);
    run_handler(sig, act, &info, ctx, trapno, err);

    if (ctx->Rip != rip) {
        ts.np_count = 0;  // moved past it
    } else if (access_now_permitted(rec)) {
        ts.np_count = 0;  // fixed the cause; the retry succeeds
    } else {
        ++ts.np_count;    // the same fault is coming right back
    }
    return EXCEPTION_CONTINUE_EXECUTION;
}

// ---- self-sent signals ------------------------------------------------------------------

// What Linux does with a signal nobody handles: nothing for the ones whose
// default is to ignore (or to stop the process, which a windowed app has no
// use for), death with the exit code the shell would show for the rest. The
// core-dumping set goes through abort(), so the runtime's crash report and
// minidump cover it as they cover a fault.
void default_action(int sig) {
    switch (sig) {
        case kSigChld:
        case kSigCont:
        case kSigUrg:
        case kSigWinch:
        case kSigStop:
        case kSigTstp:
        case kSigTtin:
        case kSigTtou:
            return;
        default:
            break;
    }
    char line[160];
    std::snprintf(line, sizeof line, "[win.apk] guest sent itself %s (%d) with no handler: the default action ends the app\n",
                  signal_name(sig), sig);
    note(line);
    switch (sig) {
        case kSigQuit:
        case kSigIll:
        case kSigTrap:
        case kSigAbrt:
        case kSigBus:
        case kSigFpe:
        case kSigSegv:
        case kSigXcpu:
        case kSigXfsz:
        case kSigSys:
            std::abort();
        default:
            TerminateProcess(GetCurrentProcess(), 128 + sig);
    }
}

// A signal sent to the calling thread: delivered now, as a call, unless
// blocked (then it waits in the pending set). Returns 0.
int raise_self(int sig) {
    ThreadSignals& ts = t_sig;
    if (ts.mask & bit(sig)) {
        ts.pending |= bit(sig);
        return 0;
    }
    const GuestSigaction act = read_action(sig);
    const auto h = reinterpret_cast<uintptr_t>(act.handler);
    if (h == kSigIgn) return 0;
    if (h == kSigDfl) {
        default_action(sig);
        return 0;
    }
    if (handler_in_arm64_image(act.handler)) {
        static std::once_flag once;
        std::call_once(once, [] {
            note("[win.apk] a signal handler in an arm64 library cannot be called from x86_64 code; signal dropped\n");
        });
        return 0;
    }
    if (static_cast<uint32_t>(act.flags) & kSaResethand) reset_action(sig);
    alignas(16) CONTEXT ctx;
    std::memset(&ctx, 0, sizeof(ctx));
    RtlCaptureContext(&ctx);
    alignas(16) GuestSiginfo info;
    std::memset(&info, 0, sizeof(info));
    info.signo = sig;
    info.code = kSiTkill;  // raise() is tgkill() in Bionic
    info.kill.pid = static_cast<int32_t>(GetCurrentProcessId());
    info.kill.uid = app_uid();
    run_handler(sig, act, &info, &ctx);
    return 0;
}

// The injected call's entry on the target thread (Microsoft x64, set as its
// Rip by inject(), which does so only in guest code). The arguments travel on
// the stack (the two slots above the return address inject() wrote), as a
// thread resuming through the kernel's return path would have rcx and r11
// rewritten (sysret), and the stub keeps the live rax over the parked one.
extern "C" [[noreturn]] void winapk_sig_async_entry(int sig, CONTEXT* saved);
extern "C" __attribute__((naked)) void winapk_sig_async_stub() {
    __asm__ volatile(
        "movq 8(%%rsp), %%rcx\n"
        "movq 16(%%rsp), %%rdx\n"
        "movq %%rax, %c0(%%rdx)\n"
        "jmp winapk_sig_async_entry\n" ::"i"(offsetof(CONTEXT, Rax)));
}

extern "C" void winapk_sig_async_entry(int sig, CONTEXT* saved) {
    ThreadSignals& ts = t_sig;
    if (ts.mask & bit(sig)) {
        ts.pending |= bit(sig);
    } else {
        const GuestSigaction act = read_action(sig);
        const auto h = reinterpret_cast<uintptr_t>(act.handler);
        if (h == kSigDfl) {
            default_action(sig);
        } else if (h != kSigIgn && !handler_in_arm64_image(act.handler)) {
            if (static_cast<uint32_t>(act.flags) & kSaResethand) reset_action(sig);
            alignas(16) GuestSiginfo info;
            std::memset(&info, 0, sizeof(info));
            info.signo = sig;
            info.code = kSiTkill;
            info.kill.pid = static_cast<int32_t>(GetCurrentProcessId());
            info.kill.uid = app_uid();
            run_handler(sig, act, &info, saved);
        }
    }
    RtlRestoreContext(saved, nullptr);
    __builtin_unreachable();
}

// Parks the suspended thread's registers `ctx` below its stack pointer (past the System V red
// zone) and points it at winapk_sig_async_stub, with the signal and the parked copy as
// arguments. False when its stack has no room where a call can be parked.
bool redirect(HANDLE h, const CONTEXT& ctx, int sig) {
    // Below the red zone, a 16-aligned slot for the CONTEXT, then the
    // shadow space and return-address slot the callee expects (rsp == 8
    // mod 16 at entry); the stub's arguments sit in the shadow space.
    uint64_t slot = (ctx.Rsp - 128 - sizeof(CONTEXT)) & ~uint64_t{15};
    const uint64_t new_rsp = slot - 40;
    MEMORY_BASIC_INFORMATION mbi{};
    if (!VirtualQuery(reinterpret_cast<const void*>(new_rsp), &mbi, sizeof(mbi)) || mbi.State != MEM_COMMIT ||
        (mbi.Protect & PAGE_GUARD) || reinterpret_cast<uint64_t>(mbi.BaseAddress) + mbi.RegionSize < ctx.Rsp) {
        return false;
    }
    CONTEXT resumed = ctx;
    std::memcpy(reinterpret_cast<void*>(slot), &ctx, sizeof(CONTEXT));
    auto* frame = reinterpret_cast<uint64_t*>(new_rsp);
    frame[0] = 0;  // the stub never returns
    frame[1] = static_cast<uint64_t>(sig);
    frame[2] = slot;
    resumed.Rsp = new_rsp;
    resumed.Rip = reinterpret_cast<uint64_t>(&winapk_sig_async_stub);
    resumed.ContextFlags = CONTEXT_CONTROL;
    return SetThreadContext(h, &resumed) != 0;
}

// How often, and how long apart, a sender looks again for a thread it posted to that has not
// taken the signal: each look redirects it if it is in guest code by then, or wakes its wait
// again (a wake that came just before the thread went to sleep is lost to WaitOnAddress).
constexpr int kInjectLooks = 20;

// Delivers `sig` to another thread of this process, as Linux does: at once if the thread runs
// guest code (redirected into winapk_sig_async_stub, which runs the handler there); otherwise
// posted to it and its wait woken, so it runs the handler when it leaves the wait, or at its
// next sched_yield or sigprocmask, or when a later look finds it back in guest code. Only guest
// code is interrupted: a thread stopped in Windows' code may hold a lock (the heap's, the
// loader's) that the handler's own calls would wait on for good. What the decision needs is
// gathered before the thread stops (the guest images' ranges, its record): between
// SuspendThread and ResumeThread nothing may allocate, log or take a lock the target could
// hold, the linker's included. Returns 0 or a Linux errno.
int inject(uint32_t tid, int sig) {
    HANDLE h = OpenThread(THREAD_SUSPEND_RESUME | THREAD_GET_CONTEXT | THREAD_SET_CONTEXT | THREAD_QUERY_INFORMATION,
                          FALSE, tid);
    if (!h) return kESRCH;
    GuestLinker* linker = GuestLinker::process();
    const std::vector<std::pair<uintptr_t, uintptr_t>> guest =
        linker ? linker->x86_64_ranges() : std::vector<std::pair<uintptr_t, uintptr_t>>();
    const std::shared_ptr<ThreadPost> post = post_for(tid, creation_time(h));
    const auto in_guest = [&guest](uint64_t rip) {
        for (const auto& r : guest) {
            if (rip >= r.first && rip < r.second) return true;
        }
        return false;
    };
    int result = 0;
    bool posted = false;
    for (int look = 0;; ++look) {
        if (SuspendThread(h) == static_cast<DWORD>(-1)) {
            if (!posted) result = kESRCH;
            break;
        }
        alignas(16) CONTEXT ctx;
        std::memset(&ctx, 0, sizeof(ctx));
        ctx.ContextFlags = CONTEXT_FULL;
        bool done = false;
        if (GetThreadContext(h, &ctx) && in_guest(ctx.Rip) &&
            (!posted || (post->posted.fetch_and(~bit(sig)) & bit(sig)))) {
            // In guest code, and the signal not taken already at a safe point: run it there.
            done = redirect(h, ctx, sig);
            if (!done && posted) post->posted.fetch_or(bit(sig));  // no room: it stays posted
        } else if (posted && !(post->posted.load() & bit(sig))) {
            done = true;  // taken where it waited
        }
        if (!done && !posted) {
            post->posted.fetch_or(bit(sig));
            posted = true;
        }
        ResumeThread(h);
        if (done || look >= kInjectLooks) break;
        wake_waiter(*post);
        Sleep(look == 0 ? 0 : 1);
    }
    CloseHandle(h);
    return result;
}

WINAPK_GUEST_ABI int g_raise(int sig) {
    const int err = signal_send(0, sig);
    if (err) return *guest_errno() = err, -1;
    return 0;
}

// ---- waiting for a signal ---------------------------------------------------------------
// sigwait, sigwaitinfo, sigtimedwait, pause and sigsuspend. Missing, each answered 0 at once through
// the loader's fallback, and a thread whose whole loop is one of them (a signal thread, `for (;;)
// pause();`) took a processor for good. A signal reaches a thread here as a call on that thread
// (raise_self) or posted to it (inject), which sets its wait event: the wait sleeps on that event in
// short slices, takes what was posted, and looks at what the calls left: the pending set, the count
// of handlers run. The slices are for what nothing posts.
// TODO(process-directed signals): kill(getpid(), sig) lands on its caller (misc.cpp), not on a thread
// that waits for `sig` in sigwait, so that thread sleeps on; Linux would pick it.
constexpr DWORD kSignalWaitSliceMs = 10;
void wait_slice() {
    if (void* event = signal_wait_event()) {
        WaitForSingleObject(event, kSignalWaitSliceMs);
    } else {
        Sleep(kSignalWaitSliceMs);
    }
}

// Takes the lowest pending signal of `set` (0 when `timeout_ms`, < 0 for none, runs out first).
int take_pending(uint64_t set, int64_t timeout_ms) {
    ThreadSignals& ts = t_sig;
    const ULONGLONG start = GetTickCount64();
    for (;;) {
        signal_take_posted();  // blocked, as sigwait's set is: into the pending set
        if (const uint64_t ready = ts.pending & set) {
            int sig = 1;
            while (!(ready & bit(sig))) ++sig;
            ts.pending &= ~bit(sig);
            return sig;
        }
        if (timeout_ms >= 0 && GetTickCount64() - start >= static_cast<ULONGLONG>(timeout_ms)) return 0;
        wait_slice();
    }
}
void fill_waited(GuestSiginfo* info, int sig) {
    if (!info) return;
    std::memset(info, 0, sizeof(*info));
    info->signo = sig;
    info->code = kSiTkill;
    info->kill.pid = static_cast<int32_t>(GetCurrentProcessId());
    info->kill.uid = app_uid();
}
WINAPK_GUEST_ABI int g_sigwait(const uint64_t* set, int* sig) {
    if (!set || !sig) return kEINVAL;  // an errno value, not -1
    *sig = take_pending(*set, -1);
    return 0;
}
WINAPK_GUEST_ABI int g_sigwaitinfo(const uint64_t* set, GuestSiginfo* info) {
    if (!set) return *guest_errno() = kEINVAL, -1;
    const int sig = take_pending(*set, -1);
    fill_waited(info, sig);
    return sig;
}
struct GuestTimespec {
    int64_t tv_sec, tv_nsec;
};
WINAPK_GUEST_ABI int g_sigtimedwait(const uint64_t* set, GuestSiginfo* info, const GuestTimespec* timeout) {
    if (!set || (timeout && (timeout->tv_sec < 0 || timeout->tv_nsec < 0 || timeout->tv_nsec >= 1000000000))) {
        return *guest_errno() = kEINVAL, -1;
    }
    const int sig = take_pending(*set, timeout ? timeout->tv_sec * 1000 + timeout->tv_nsec / 1000000 : -1);
    if (!sig) return *guest_errno() = kEAGAIN, -1;
    fill_waited(info, sig);
    return sig;
}
// pause and sigsuspend return once a handler has run on the thread: -1 with EINTR, always.
int wait_for_handler() {
    const uint64_t before = t_sig.handlers_run;
    for (signal_take_posted(); t_sig.handlers_run == before; signal_take_posted()) {
        wait_slice();
    }
    return *guest_errno() = kEINTR, -1;
}
WINAPK_GUEST_ABI int g_pause() { return wait_for_handler(); }
WINAPK_GUEST_ABI int g_sigsuspend(const uint64_t* mask) {
    if (!mask) return *guest_errno() = kEFAULT, -1;
    ThreadSignals& ts = t_sig;
    const uint64_t saved = ts.mask;
    const uint64_t before = ts.handlers_run;
    ts.mask = *mask & ~kUnblockable;
    deliver_pending();  // what the temporary mask lets through
    if (ts.handlers_run == before) wait_for_handler();
    ts.mask = saved;
    deliver_pending();
    return *guest_errno() = kEINTR, -1;
}

// ---- alarm, setitimer -------------------------------------------------------------------
// Accepted, and SIGALRM never comes: said once. alarm cannot fail (it answers the seconds left of
// the alarm before, 0), and a timer that is only cancelled has nothing to say.
// TODO(interval timers): a timer-queue timer that sends the signal to the thread that armed it
// (signal_send), for alarm, setitimer and the POSIX timers below.
void note_no_alarm(const char* call) {
    static std::atomic<bool> said{false};
    say_once(said, call, "the app set an alarm timer; its signal (SIGALRM) is not delivered yet");
}
WINAPK_GUEST_ABI unsigned g_alarm(unsigned seconds) {
    if (seconds) note_no_alarm("alarm()");
    return 0;
}
WINAPK_GUEST_ABI int g_setitimer(int, const int64_t* value, void* old) {
    if (value && (value[2] || value[3])) note_no_alarm("setitimer()");  // it_value: the third and fourth words
    if (old) std::memset(old, 0, 32);  // struct itimerval: two timevals
    return 0;
}
WINAPK_GUEST_ABI int g_getitimer(int, void* value) {
    if (value) std::memset(value, 0, 32);
    return 0;
}

// ---- POSIX timers ---------------------------------------------------------------------
// Created and armed, but they do not fire (that would need a delivered
// signal or SIGEV_THREAD callback); said once in the log.
// TODO(posix timers): see the interval timers above; SIGEV_THREAD is a call on a pool thread.
std::atomic<uintptr_t> g_next_timer{1};
std::once_flag g_timer_note;

WINAPK_GUEST_ABI int g_timer_create(int, const void*, void** id) {
    std::call_once(g_timer_note, [] {
        std::fprintf(stderr, "[win.apk] guest created a POSIX timer; timers do not fire yet\n");
        std::fflush(stderr);
    });
    if (!id) return *guest_errno() = kEINVAL, -1;
    *id = reinterpret_cast<void*>(g_next_timer.fetch_add(1));
    return 0;
}
WINAPK_GUEST_ABI int g_timer_settime(void*, int, const void*, void* old) {
    if (old) std::memset(old, 0, 32);  // struct itimerspec: two timespecs
    return 0;
}
WINAPK_GUEST_ABI int g_timer_gettime(void*, void* value) {
    if (value) std::memset(value, 0, 32);
    return 0;
}
WINAPK_GUEST_ABI int g_timer_delete(void*) { return 0; }
WINAPK_GUEST_ABI int g_timer_getoverrun(void*) { return 0; }

// ---- scheduling priority ----------------------------------------------------------------
// setpriority/getpriority: a thread's nice value, -20 (most favoured) to 19. On Linux PRIO_PROCESS names
// one thread by its tid (0: the caller; the pid is the main thread), which is how Android sets a
// thread's priority (androidSetThreadPriority, Process.setThreadPriority: THREAD_PRIORITY_AUDIO -16,
// DISPLAY -4, BACKGROUND 10, LOWEST 19); PRIO_PGRP and PRIO_USER name every thread of the process group
// or the user, which here are this process's threads. An app may lower its nice value too: Android's
// init gives every process RLIMIT_NICE 40. The value becomes the Windows thread priority nearest to it
// (never time-critical, which would starve the desktop), and is kept per thread, so getpriority reads
// back what was set; a thread nobody set reads the value its Windows priority stands for. getpriority
// returns the nice value (the kernel's own call returns 20 - nice, which the arm64 raw call path
// converts to).
constexpr int kPrioProcess = 0, kPrioPgrp = 1, kPrioUser = 2;

int windows_priority(int nice) {
    if (nice <= -16) return THREAD_PRIORITY_HIGHEST;
    if (nice <= -4) return THREAD_PRIORITY_ABOVE_NORMAL;
    if (nice <= 2) return THREAD_PRIORITY_NORMAL;
    if (nice <= 9) return THREAD_PRIORITY_BELOW_NORMAL;
    if (nice <= 18) return THREAD_PRIORITY_LOWEST;
    return THREAD_PRIORITY_IDLE;
}
int nice_of_windows(int priority) {
    if (priority >= THREAD_PRIORITY_TIME_CRITICAL) return -20;
    if (priority >= THREAD_PRIORITY_HIGHEST) return -16;
    if (priority >= THREAD_PRIORITY_ABOVE_NORMAL) return -8;
    if (priority >= THREAD_PRIORITY_NORMAL) return 0;
    if (priority >= THREAD_PRIORITY_BELOW_NORMAL) return 5;
    if (priority >= THREAD_PRIORITY_LOWEST) return 10;
    return 19;
}

// What was set, by thread id, with the Windows priority it became: a thread id Windows reuses for a new
// thread, whose priority no longer matches, reads its Windows priority instead.
struct NiceRecord {
    int nice;
    int windows;
};
SRWLOCK g_nice_lock = SRWLOCK_INIT;
std::map<DWORD, NiceRecord>& nice_records() {
    static auto* m = new std::map<DWORD, NiceRecord>();  // never freed: threads may ask during exit
    return *m;
}

// This process's threads, by id (Toolhelp's snapshot); the main thread first (the oldest).
std::vector<DWORD> process_threads() {
    std::vector<std::pair<uint64_t, DWORD>> found;
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0);
    if (snap == INVALID_HANDLE_VALUE) return {};
    THREADENTRY32 e{};
    e.dwSize = sizeof e;
    const DWORD pid = GetCurrentProcessId();
    for (BOOL ok = Thread32First(snap, &e); ok; ok = Thread32Next(snap, &e)) {
        if (e.th32OwnerProcessID != pid) continue;
        uint64_t created = ~uint64_t{0};
        if (HANDLE t = OpenThread(THREAD_QUERY_LIMITED_INFORMATION, FALSE, e.th32ThreadID)) {
            FILETIME c, x, k, u;
            if (GetThreadTimes(t, &c, &x, &k, &u)) created = (uint64_t{c.dwHighDateTime} << 32) | c.dwLowDateTime;
            CloseHandle(t);
        }
        found.emplace_back(created, e.th32ThreadID);
    }
    CloseHandle(snap);
    std::sort(found.begin(), found.end());
    std::vector<DWORD> ids;
    for (const auto& f : found) ids.push_back(f.second);
    return ids;
}

// The threads `which`/`who` names, or an errno value.
int priority_targets(int which, int who, std::vector<DWORD>* out) {
    const DWORD pid = GetCurrentProcessId();
    switch (which) {
        case kPrioProcess: {
            if (who == 0 || static_cast<DWORD>(who) == GetCurrentThreadId()) {
                out->push_back(GetCurrentThreadId());
                return 0;
            }
            if (who < 0) return kESRCH;
            if (static_cast<DWORD>(who) == pid) {  // the main thread
                const std::vector<DWORD> all = process_threads();
                if (all.empty()) return kESRCH;
                out->push_back(all.front());
                return 0;
            }
            HANDLE t = OpenThread(THREAD_QUERY_LIMITED_INFORMATION, FALSE, static_cast<DWORD>(who));
            if (!t) return kESRCH;
            const DWORD owner = GetProcessIdOfThread(t);
            CloseHandle(t);
            if (owner != pid) return kESRCH;  // another process's thread: not one this app may see
            out->push_back(static_cast<DWORD>(who));
            return 0;
        }
        case kPrioPgrp:
            if (who != 0 && static_cast<DWORD>(who) != pid) return kESRCH;  // the process group is the process
            *out = process_threads();
            return out->empty() ? kESRCH : 0;
        case kPrioUser:
            if (who != 0 && static_cast<uint32_t>(who) != app_uid()) return kESRCH;
            *out = process_threads();
            return out->empty() ? kESRCH : 0;
        default:
            return kEINVAL;
    }
}

int nice_of_thread(DWORD tid) {
    HANDLE t = tid == GetCurrentThreadId() ? GetCurrentThread() : OpenThread(THREAD_QUERY_LIMITED_INFORMATION, FALSE, tid);
    if (!t) return 0;
    const int windows = GetThreadPriority(t);
    if (t != GetCurrentThread()) CloseHandle(t);
    AcquireSRWLockShared(&g_nice_lock);
    const auto& m = nice_records();
    const auto it = m.find(tid);
    const bool kept = it != m.end() && it->second.windows == windows;
    const int nice = kept ? it->second.nice : nice_of_windows(windows);
    ReleaseSRWLockShared(&g_nice_lock);
    return nice;
}

WINAPK_GUEST_ABI int g_setpriority(int which, int who, int nice) {
    std::vector<DWORD> threads;
    if (const int err = priority_targets(which, who, &threads)) return *guest_errno() = err, -1;
    nice = nice < -20 ? -20 : nice > 19 ? 19 : nice;
    const int windows = windows_priority(nice);
    bool any = false;
    for (DWORD tid : threads) {
        const bool self = tid == GetCurrentThreadId();
        HANDLE t = self ? GetCurrentThread() : OpenThread(THREAD_SET_LIMITED_INFORMATION | THREAD_QUERY_LIMITED_INFORMATION, FALSE, tid);
        if (!t) continue;
        const bool ok = SetThreadPriority(t, windows) != 0;
        if (!self) CloseHandle(t);
        if (!ok) continue;
        any = true;
        AcquireSRWLockExclusive(&g_nice_lock);
        nice_records()[tid] = NiceRecord{nice, windows};
        ReleaseSRWLockExclusive(&g_nice_lock);
    }
    if (!any) return *guest_errno() = kEACCES, -1;
    return 0;
}
// -1 is a valid nice value: callers clear errno first and check it after, as POSIX says.
WINAPK_GUEST_ABI int g_getpriority(int which, int who) {
    std::vector<DWORD> threads;
    if (const int err = priority_targets(which, who, &threads)) return *guest_errno() = err, -1;
    int best = 19;  // of several threads, the most favoured, as Linux answers
    for (DWORD tid : threads) best = std::min(best, nice_of_thread(tid));
    return best;
}

const ShimSymbol kSymbols[] = {
    WINAPK_SHIM("sigemptyset", g_sigemptyset),
    WINAPK_SHIM("sigemptyset64", g_sigemptyset),
    WINAPK_SHIM("sigfillset", g_sigfillset),
    WINAPK_SHIM("sigfillset64", g_sigfillset),
    WINAPK_SHIM("sigaddset", g_sigaddset),
    WINAPK_SHIM("sigaddset64", g_sigaddset),
    WINAPK_SHIM("sigdelset", g_sigdelset),
    WINAPK_SHIM("sigdelset64", g_sigdelset),
    WINAPK_SHIM("sigismember", g_sigismember),
    WINAPK_SHIM("sigismember64", g_sigismember),
    WINAPK_SHIM("sigaction", g_sigaction),
    WINAPK_SHIM("sigaction64", g_sigaction),
    WINAPK_SHIM("signal", g_signal),
    WINAPK_SHIM("bsd_signal", g_signal),
    WINAPK_SHIM("sigaltstack", g_sigaltstack),
    WINAPK_SHIM("sigprocmask", g_sigprocmask),
    WINAPK_SHIM("sigprocmask64", g_sigprocmask),
    WINAPK_SHIM("pthread_sigmask", g_pthread_sigmask),
    WINAPK_SHIM("pthread_sigmask64", g_pthread_sigmask),
    WINAPK_SHIM("sigpending", g_sigpending),
    WINAPK_SHIM("sigpending64", g_sigpending),
    WINAPK_SHIM("raise", g_raise),
    WINAPK_SHIM("sigwait", g_sigwait),
    WINAPK_SHIM("sigwait64", g_sigwait),
    WINAPK_SHIM("sigwaitinfo", g_sigwaitinfo),
    WINAPK_SHIM("sigwaitinfo64", g_sigwaitinfo),
    WINAPK_SHIM("sigtimedwait", g_sigtimedwait),
    WINAPK_SHIM("sigtimedwait64", g_sigtimedwait),
    WINAPK_SHIM("pause", g_pause),
    WINAPK_SHIM("sigsuspend", g_sigsuspend),
    WINAPK_SHIM("sigsuspend64", g_sigsuspend),
    WINAPK_SHIM("alarm", g_alarm),
    WINAPK_SHIM("setitimer", g_setitimer),
    WINAPK_SHIM("getitimer", g_getitimer),
    WINAPK_SHIM("timer_create", g_timer_create),
    WINAPK_SHIM("timer_settime", g_timer_settime),
    WINAPK_SHIM("timer_gettime", g_timer_gettime),
    WINAPK_SHIM("timer_delete", g_timer_delete),
    WINAPK_SHIM("timer_getoverrun", g_timer_getoverrun),
    WINAPK_SHIM("setpriority", g_setpriority),
    WINAPK_SHIM("getpriority", g_getpriority),
};

}  // namespace

ShimTable signal_symbols() { return WINAPK_SHIM_TABLE(kSymbols); }

int signal_send(uint32_t tid, int sig) {
    if (sig == 0) {  // kill(pid, 0) / pthread_kill(t, 0): does the target exist?
        if (tid == 0 || tid == GetCurrentThreadId()) return 0;
        HANDLE h = OpenThread(THREAD_QUERY_INFORMATION, FALSE, tid);
        if (!h) return kESRCH;
        CloseHandle(h);
        return 0;
    }
    if (!valid(sig)) return kEINVAL;
    if (sig == kSigKill) {
        note("[win.apk] guest sent itself SIGKILL\n");
        TerminateProcess(GetCurrentProcess(), 128 + sig);
    }
    if (sig == kSigStop) return 0;  // nothing to stop a windowed app for
    if (tid == 0 || tid == GetCurrentThreadId()) return raise_self(sig);
    return inject(tid, sig);
}

SignalWaitScope::SignalWaitScope(const void* addr, void (*wake)()) {
    ThreadPost& post = own_post();
    post_ = &post;
    outer_wake_ = post.wake.exchange(wake);
    outer_addr_ = post.wait_addr.exchange(addr);  // after the wake: a sender reads the address first
}
SignalWaitScope::~SignalWaitScope() {
    auto* post = static_cast<ThreadPost*>(post_);
    post->wait_addr.store(outer_addr_);
    post->wake.store(outer_wake_);
}
bool SignalWaitScope::posted() const { return static_cast<ThreadPost*>(post_)->posted.load() != 0; }

WaitEnd signal_take_posted() {
    ThreadPost& post = own_post();
    if (!post.posted.load()) return WaitEnd::kNone;  // the common case, with no write to the line
    const uint64_t got = post.posted.exchange(0);
    if (!got) return WaitEnd::kNone;
    WaitEnd end = WaitEnd::kNone;
    for (int sig = 1; sig <= kSigCount; ++sig) {
        if (!(got & bit(sig))) continue;
        // What the call does next is decided by the action as it is before its handler runs (which
        // may reset it); a blocked signal waits in the pending set and interrupts nothing.
        const GuestSigaction act = read_action(sig);
        const auto h = reinterpret_cast<uintptr_t>(act.handler);
        if (!(t_sig.mask & bit(sig)) && h != kSigIgn && h != kSigDfl && !handler_in_arm64_image(act.handler)) {
            if (!(static_cast<uint32_t>(act.flags) & kSaRestart)) end = WaitEnd::kInterrupted;
            else if (end == WaitEnd::kNone) end = WaitEnd::kRestart;
        }
        raise_self(sig);
    }
    return end;
}

void* signal_wait_event() { return own_post().event; }

void signal_altstack_for_current_thread() {
    OwnAltStack& o = t_own_alt;
    if (o.tried) return;
    o.tried = true;
    own_post();  // the thread's record, so a signal can be posted to it from now on
    ThreadSignals& ts = t_sig;
    if (ts.altstack.sp) return;  // the guest's own
    void* r = VirtualAlloc(nullptr, kOwnAltStackGuard + kOwnAltStackSize, MEM_RESERVE, PAGE_NOACCESS);
    if (!r) return;
    o.region = static_cast<char*>(r);
    ts.altstack = GuestStack{o.region + kOwnAltStackGuard, 0, 0, kOwnAltStackSize};
}
uint64_t signal_mask_of_current_thread() { return t_sig.mask; }
void signal_set_mask_of_current_thread(uint64_t mask) {
    t_sig.mask = mask & ~kUnblockable;
    deliver_pending();
}

}  // namespace winapk::bionic

namespace winapk {

void guest_signals_install() {
    static std::once_flag once;
    std::call_once(once, [] { AddVectoredExceptionHandler(0, bionic::fault_handler); });
}
void guest_signal_altstack_for_current_thread() { bionic::signal_altstack_for_current_thread(); }

// The kernel's struct sigaction, which rt_sigaction takes on x86_64 and arm64 alike (both define
// SA_RESTORER): the handler first, then the flags as a long, the restorer, the mask. Bionic's own (the
// shim's) puts the flags first, as an int.
struct KernelSigaction {
    void* handler;
    uint64_t flags;
    void* restorer;
    uint64_t mask;
};
static_assert(sizeof(KernelSigaction) == 32, "the kernel's struct sigaction on LP64");

int raw_rt_sigaction(int sig, const void* act, void* old, size_t sigsetsize) {
    if (sigsetsize != sizeof(uint64_t)) return *bionic::guest_errno() = bionic::kEINVAL, -1;
    bionic::GuestSigaction in{}, prev{};
    if (act) {
        const auto* k = static_cast<const KernelSigaction*>(act);
        in.flags = static_cast<int32_t>(k->flags);
        in.handler = k->handler;
        in.mask = k->mask;
        in.restorer = k->restorer;
    }
    const int r = bionic::g_sigaction(sig, act ? &in : nullptr, old ? &prev : nullptr);
    if (r == 0 && old) {
        auto* k = static_cast<KernelSigaction*>(old);
        k->handler = prev.handler;
        k->flags = static_cast<uint32_t>(prev.flags);
        k->restorer = prev.restorer;
        k->mask = prev.mask;
    }
    return r;
}

int raw_rt_sigprocmask(int how, const uint64_t* set, uint64_t* old, size_t sigsetsize) {
    if (sigsetsize != sizeof(uint64_t)) return *bionic::guest_errno() = bionic::kEINVAL, -1;
    return bionic::g_sigprocmask(how, set, old);
}

}  // namespace winapk

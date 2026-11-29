// guest_heap.cpp -- WINAPK_GUEST_HEAP=guard: a checking allocator for guest
// malloc, to find who corrupts the heap. See bionic_internal.h.
//
// Guest code allocates on the UCRT heap, the heap the JVM and the runtime use
// too, so a guest that writes past a block, or frees one twice, ends the
// process much later and somewhere else: 0xC0000374 (STATUS_HEAP_CORRUPTION)
// from ntdll, with no line in the log and no dump without administrator
// rights. In guard mode every guest block gets pages of its own, its end flush
// against a page that is never committed, so the first byte written past the
// end faults at the guilty instruction; a freed block's pages are decommitted
// and never reused, so a use after free faults too. free() checks the bytes
// around the block, and reports a double free, or a pointer that is no block's
// start, with the guest code that allocated and freed it.
//
// A diagnostic, not a mode to run apps in: each block costs at least a page.

#include "bionic/bionic_internal.h"

#include "winapk/arm64_guest.h"
#include "winapk/linker.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <mutex>

#include <windows.h>

namespace winapk::bionic {

namespace {

constexpr size_t kPage = 4096;
constexpr size_t kReserve = size_t{1} << 40;  // address space only: blocks are never reused
constexpr uint8_t kFill = 0xfb;               // the unused bytes of a block's pages

struct Block {
    char* slot;  // its first page
    char* user;
    size_t size;
    size_t pages;
    uint64_t alloc_by;
    uint64_t free_by;
    bool freed;
    bool reported;
};

char* g_base = nullptr;
std::atomic<size_t> g_next{0};  // next free page index
std::mutex g_lock;
std::map<uintptr_t, Block>* g_blocks;  // by first page; never destroyed (guest frees run at exit)

bool init() {
    static const bool on = [] {
        char v[32] = {};
        if (!GetEnvironmentVariableA("WINAPK_GUEST_HEAP", v, sizeof v) || std::strcmp(v, "guard") != 0) return false;
        g_base = static_cast<char*>(VirtualAlloc(nullptr, kReserve, MEM_RESERVE, PAGE_NOACCESS));
        if (!g_base) {
            std::fprintf(stderr, "[win.apk] guest heap: WINAPK_GUEST_HEAP=guard could not reserve its address space\n");
            return false;
        }
        g_blocks = new std::map<uintptr_t, Block>();
        AddVectoredExceptionHandler(1, [](EXCEPTION_POINTERS* e) -> LONG {
            guard_heap_note_fault(e);
            return EXCEPTION_CONTINUE_SEARCH;
        });
        std::fprintf(stderr, "[win.apk] guest heap: guard mode, every guest block on pages of its own\n");
        std::fflush(stderr);
        return true;
    }();
    return on;
}

std::string where(uint64_t pc) {
    if (!pc) return "?";
    char buf[512];
    GuestLinker* linker = GuestLinker::process();
    GuestLinker::AddrInfo info;
    if (linker && linker->describe(reinterpret_cast<const void*>(pc), &info)) {
        const char* file = std::strrchr(info.file, '/');
        const char* file2 = std::strrchr(info.file, '\\');
        if (file2 > file) file = file2;
        file = file ? file + 1 : info.file;
        const auto off = static_cast<unsigned long long>(pc - reinterpret_cast<uint64_t>(info.base));
        if (info.symbol) {
            std::snprintf(buf, sizeof buf, "%s+0x%llx (%s+0x%llx)", file, off, info.symbol,
                          static_cast<unsigned long long>(pc - reinterpret_cast<uint64_t>(info.symbol_addr)));
        } else {
            std::snprintf(buf, sizeof buf, "%s+0x%llx", file, off);
        }
    } else {
        std::snprintf(buf, sizeof buf, "0x%llx", static_cast<unsigned long long>(pc));
    }
    return buf;
}

// The block whose pages, or the uncommitted page after them, hold `p`.
Block* block_at(uintptr_t p) {
    auto it = g_blocks->upper_bound(p);
    if (it == g_blocks->begin()) return nullptr;
    --it;
    return p < it->first + (it->second.pages + 1) * kPage ? &it->second : nullptr;
}

bool owned(const void* p) {
    return g_base && static_cast<const char*>(p) >= g_base && static_cast<const char*>(p) < g_base + kReserve;
}

void report(const char* what, const Block& b, const void* p, uint64_t by) {
    std::fprintf(stderr,
                 "[win.apk] guest heap: %s %p by %s; block %p, %zu bytes, allocated by %s%s%s\n", what, p,
                 where(by).c_str(), static_cast<void*>(b.user), b.size, where(b.alloc_by).c_str(),
                 b.freed ? ", freed by " : "", b.freed ? where(b.free_by).c_str() : "");
    std::fflush(stderr);
}

// The fill around the block, checked when it is freed: below it (from the start
// of its first page) and above it (to the guard page).
void check_fill(Block& b, uint64_t by) {
    const char* lo = b.slot;
    const char* hi = b.slot + b.pages * kPage;
    for (const char* q = b.user + b.size; q < hi; ++q) {
        if (static_cast<uint8_t>(*q) != kFill) {
            report("written past its end (found when freed)", b, q, by);
            return;
        }
    }
    for (const char* q = b.user - 1; q >= lo; --q) {
        if (static_cast<uint8_t>(*q) != kFill) {
            report("written before its start (found when freed)", b, q, by);
            return;
        }
    }
}

}  // namespace

bool guard_heap_on() { return init(); }

uint64_t guest_caller(void* ret) {
    GuestLinker* linker = GuestLinker::process();
    if (linker && linker->image_containing(ret)) return reinterpret_cast<uint64_t>(ret);
    if (uint64_t lr = arm64::guest_return_address()) return lr;
    return reinterpret_cast<uint64_t>(ret);
}

bool guard_heap_owns(const void* p) { return owned(p); }

void* guard_heap_alloc(size_t n, size_t align, uint64_t by) {
    if (align < 16) align = 16;
    const size_t need = (n ? n : 1) + align;  // room to align the start
    const size_t pages = (need + kPage - 1) / kPage;
    const size_t first = g_next.fetch_add(pages + 1);  // + the guard page, never committed
    if ((first + pages + 1) * kPage > kReserve) return nullptr;
    char* slot = g_base + first * kPage;
    if (!VirtualAlloc(slot, pages * kPage, MEM_COMMIT, PAGE_READWRITE)) return nullptr;
    char* end = slot + pages * kPage;
    char* user = reinterpret_cast<char*>((reinterpret_cast<uintptr_t>(end) - n) & ~(uintptr_t{align} - 1));
    std::memset(slot, kFill, pages * kPage);
    {
        std::lock_guard<std::mutex> hold(g_lock);
        (*g_blocks)[reinterpret_cast<uintptr_t>(slot)] = Block{slot, user, n, pages, by, 0, false, false};
    }
    return user;
}

size_t guard_heap_size(const void* p) {
    std::lock_guard<std::mutex> hold(g_lock);
    Block* b = block_at(reinterpret_cast<uintptr_t>(p));
    return b && b->user == p && !b->freed ? b->size : 0;
}

void guard_heap_free(void* p, uint64_t by) {
    Block copy;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        Block* b = block_at(reinterpret_cast<uintptr_t>(p));
        if (!b) {
            std::fprintf(stderr, "[win.apk] guest heap: free(%p) by %s: no block there\n", p, where(by).c_str());
            std::fflush(stderr);
            return;
        }
        if (b->user != p) {
            report("free of a pointer inside a block, not its start,", *b, p, by);
            return;
        }
        if (b->freed) {
            report("double free of", *b, p, by);
            return;
        }
        check_fill(*b, by);
        b->freed = true;
        b->free_by = by;
        copy = *b;
    }
    VirtualFree(copy.slot, copy.pages * kPage, MEM_DECOMMIT);
}

void* guard_heap_realloc(void* p, size_t n, uint64_t by) {
    if (!p) return guard_heap_alloc(n, 16, by);
    if (!owned(p)) {
        // A block from the host's malloc (strdup, getcwd) or from before guard mode.
        void* q = guard_heap_alloc(n, 16, by);
        const size_t old = _msize(p);
        if (q) std::memcpy(q, p, old < n ? old : n);
        std::free(p);
        return q;
    }
    size_t old = 0;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        Block* b = block_at(reinterpret_cast<uintptr_t>(p));
        if (b && b->user == p && !b->freed) old = b->size;
        else if (b) {
            report(b->freed ? "realloc of freed" : "realloc of a pointer inside a block,", *b, p, by);
            return nullptr;
        }
    }
    void* q = guard_heap_alloc(n, 16, by);
    if (!q) return nullptr;
    std::memcpy(q, p, old < n ? old : n);
    guard_heap_free(p, by);
    return q;
}

void guard_heap_note_fault(EXCEPTION_POINTERS* e) {
    const EXCEPTION_RECORD* r = e->ExceptionRecord;
    if (r->ExceptionCode != EXCEPTION_ACCESS_VIOLATION || r->NumberParameters < 2) return;
    const auto at = static_cast<uintptr_t>(r->ExceptionInformation[1]);
    if (!owned(reinterpret_cast<const void*>(at))) return;
    std::lock_guard<std::mutex> hold(g_lock);
    Block* b = block_at(at);
    const uint64_t lr = arm64::guest_return_address();
    char what[160];
    const char* kind = r->ExceptionInformation[0] == 1 ? "write" : "read";
    if (!b) {
        std::fprintf(stderr, "[win.apk] guest heap: %s of %p, in no block, at rip %p (guest lr %s)\n", kind,
                     reinterpret_cast<void*>(at), reinterpret_cast<void*>(e->ContextRecord->Rip), where(lr).c_str());
        std::fflush(stderr);
        return;
    }
    if (b->reported) return;
    b->reported = true;
    const auto end = reinterpret_cast<uintptr_t>(b->user) + b->size;
    if (b->freed) {
        std::snprintf(what, sizeof what, "%s after free, %lld bytes into the block, at", kind,
                      static_cast<long long>(at - reinterpret_cast<uintptr_t>(b->user)));
    } else {
        std::snprintf(what, sizeof what, "%s %llu bytes past the end, at", kind,
                      static_cast<unsigned long long>(at - end));
    }
    char rip[512];
    HMODULE mod = nullptr;
    wchar_t name[MAX_PATH] = L"";
    if (GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                           reinterpret_cast<LPCWSTR>(e->ContextRecord->Rip), &mod) &&
        mod) {
        GetModuleFileNameW(mod, name, MAX_PATH);
        const wchar_t* base = std::wcsrchr(name, L'\\');
        std::snprintf(rip, sizeof rip, "%ls+0x%llx", base ? base + 1 : name,
                      static_cast<unsigned long long>(e->ContextRecord->Rip - reinterpret_cast<uintptr_t>(mod)));
    } else {
        std::snprintf(rip, sizeof rip, "%s", where(e->ContextRecord->Rip).c_str());
    }
    std::fprintf(stderr, "[win.apk] guest heap: %s %p, rip %s, guest lr %s; block %p, %zu bytes, allocated by %s%s%s\n",
                 what, reinterpret_cast<void*>(at), rip, where(lr).c_str(), static_cast<void*>(b->user), b->size,
                 where(b->alloc_by).c_str(), b->freed ? ", freed by " : "", b->freed ? where(b->free_by).c_str() : "");
    std::fflush(stderr);
}

}  // namespace winapk::bionic

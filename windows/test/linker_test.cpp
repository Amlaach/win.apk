// linker_test.cpp -- winapk-linker-test: the guest linker against a real
// dependency tree of Android x86_64 libraries (test/guest/link_guest.c).
//
//   winapk-linker-test <dir with libwinapk_link_*.so>
//
// The tree is root -> mid -> base -> mid (a cycle), with libc, libdl and
// liblog as system dependencies, and a plugin that root dlopens at runtime.
// The checks cover DT_NEEDED loading, constructor order, symbol lookup through
// the local group, the guest's libdl, the image registry, and dlclose:
// reference counts, destructors, TLS, RTLD_NODELETE, thread_local
// destructors holding a library, and dependencies going with their root.
// Four more libraries check the order symbols are looked up in: libc at its
// place in the DT_NEEDED order, the global group before it. Two packed ones
// check that dlsym reads the symbol tables as the constructors left them. And an arm64
// library of an x86_64 app gets the arm64 copy of a dependency whose x86_64
// copy is loaded (test/guest/mixed_guest.c, in arm64/ under the directory).
//
// Exit code: the number of failed checks.

#include "winapk/elf_loader.h"
#include "winapk/elf_tls.h"
#include "winapk/guest_abi.h"
#include "winapk/linker.h"
#include "winapk/mini_bionic.h"
#include "winapk/protector_compat.h"
#include "winapk/process_image.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include <fcntl.h>
#include <io.h>
#include <sys/stat.h>

#include <windows.h>

namespace {

// Where an access violation happened, before the process ends: the instruction's
// module (a host module, or a guest library and its offset) and the address read
// or written. Run last (FirstHandler 0) and always passes the exception on.
LONG WINAPI report_access_violation(EXCEPTION_POINTERS* e) {
    const EXCEPTION_RECORD* r = e->ExceptionRecord;
    if (r->ExceptionCode != EXCEPTION_ACCESS_VIOLATION || r->NumberParameters < 2) return EXCEPTION_CONTINUE_SEARCH;
    const void* pc = r->ExceptionAddress;
    char where[MAX_PATH + 64] = "unknown";
    const winapk::GuestLinker* linker = winapk::GuestLinker::process();
    if (const winapk::ElfImage* img = linker ? linker->image_containing(pc) : nullptr) {
        std::snprintf(where, sizeof where, "%s+%#llx", img->path().filename().string().c_str(),
                      static_cast<unsigned long long>(reinterpret_cast<uintptr_t>(pc) -
                                                      reinterpret_cast<uintptr_t>(img->base())));
    } else {
        HMODULE m = nullptr;
        char name[MAX_PATH] = "?";
        if (GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                               static_cast<LPCSTR>(pc), &m)) {
            GetModuleFileNameA(m, name, sizeof name);
        }
        std::snprintf(where, sizeof where, "%s+%#llx", name,
                      static_cast<unsigned long long>(reinterpret_cast<uintptr_t>(pc) - reinterpret_cast<uintptr_t>(m)));
    }
    std::fprintf(stderr, "[linker-test] access violation %s %#llx at %p (%s), rsp %#llx\n",
                 r->ExceptionInformation[0] == 1 ? "writing" : r->ExceptionInformation[0] == 8 ? "executing" : "reading",
                 static_cast<unsigned long long>(r->ExceptionInformation[1]), pc, where,
                 static_cast<unsigned long long>(e->ContextRecord->Rsp));
    return EXCEPTION_CONTINUE_SEARCH;
}

int g_failures = 0;

void check(const char* what, bool ok, const std::string& detail = "") {
    std::printf("  [%s] %s%s%s\n", ok ? "PASS" : "FAIL", what, detail.empty() ? "" : ": ",
                detail.c_str());
    if (!ok) ++g_failures;
}

void expect_eq(const char* what, int got, int want) {
    std::string detail = "got " + std::to_string(got);
    if (got != want) detail += ", want " + std::to_string(want);
    check(what, got == want, detail);
}

using IntFn = int(WINAPK_GUEST_ABI*)();

int call(winapk::GuestLinker& linker, void* handle, const char* name) {
    std::string error;
    auto fn = reinterpret_cast<IntFn>(linker.lookup(handle, name, nullptr, &error));
    if (!fn) {
        check(name, false, error);
        return -1000;
    }
    return fn();
}

constexpr const char* kPlugin = "libwinapk_link_plugin.so";

// A successful dlopen(RTLD_NOLOAD) is a reference too, so it is closed again.
bool loaded(winapk::GuestLinker& linker, const char* name) {
    std::string error;
    void* h = linker.open(name, winapk::GuestLinker::kRtldNoLoad, &error);
    if (h) linker.close(h, &error);
    return h != nullptr;
}

// A host thread that registers a thread_local destructor from the plugin and
// then waits: the plugin must stay loaded until it exits.
struct DtorJob {
    winapk::GuestLinker* linker;
    void* plugin;
    int sink = 0;
    HANDLE registered, go;
};

DWORD WINAPI dtor_thread(void* p) {
    auto* job = static_cast<DtorJob*>(p);
    using Register = void(WINAPK_GUEST_ABI*)(int*);
    std::string error;
    auto reg = reinterpret_cast<Register>(job->linker->lookup(job->plugin, "link_plugin_register_thread_dtor", nullptr,
                                                               &error));
    if (reg) reg(&job->sink);
    SetEvent(job->registered);
    WaitForSingleObject(job->go, INFINITE);
    return 0;
}

// --exit-child crt|process: registers a thread_local destructor on the main
// thread and on a second thread that is still running, then ends the process
// by the C runtime's exit() or by ExitProcess alone (the JVM's exit, whose
// C runtime is not ours); ExitProcess calls the main thread's FLS callbacks.
// Android runs no thread_local destructors at exit, so a destructor that runs
// says so on stdout (Realm's called JNI on a detached thread there and the
// process hung).
WINAPK_GUEST_ABI void exit_dtor(void* what) {
    DWORD n = 0;
    const char* text = static_cast<const char*>(what);
    WriteFile(GetStdHandle(STD_OUTPUT_HANDLE), text, static_cast<DWORD>(std::strlen(text)), &n, nullptr);
}

DWORD WINAPI exit_child_thread(void* ready) {
    winapk::tls_thread_atexit(reinterpret_cast<void*>(&exit_dtor), const_cast<char*>("thread dtor ran\n"), nullptr);
    SetEvent(ready);
    Sleep(INFINITE);
    return 0;
}

int exit_child(bool crt) {
    winapk::tls_thread_atexit(reinterpret_cast<void*>(&exit_dtor), const_cast<char*>("main dtor ran\n"), nullptr);
    HANDLE ready = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    CreateThread(nullptr, 0, exit_child_thread, ready, 0, nullptr);
    WaitForSingleObject(ready, 10000);
    exit_dtor(const_cast<char*>("exiting\n"));
    if (crt) std::exit(7);
    ExitProcess(7);
}

// Runs this test as --exit-child and returns its exit code and output (-1 if it hung).
int run_exit_child(const wchar_t* how, std::string* out) {
    wchar_t self[MAX_PATH];
    GetModuleFileNameW(nullptr, self, MAX_PATH);
    std::wstring cmd = L"\"" + std::wstring(self) + L"\" --exit-child " + how;
    SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
    HANDLE rd = nullptr, wr = nullptr;
    if (!CreatePipe(&rd, &wr, &sa, 0)) return -2;
    SetHandleInformation(rd, HANDLE_FLAG_INHERIT, 0);
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESTDHANDLES;
    si.hStdOutput = wr;
    si.hStdError = GetStdHandle(STD_ERROR_HANDLE);
    si.hStdInput = GetStdHandle(STD_INPUT_HANDLE);
    PROCESS_INFORMATION pi{};
    if (!CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, 0, nullptr, nullptr, &si, &pi)) {
        CloseHandle(rd);
        CloseHandle(wr);
        return -2;
    }
    CloseHandle(wr);
    DWORD code = static_cast<DWORD>(-1);
    if (WaitForSingleObject(pi.hProcess, 30000) == WAIT_OBJECT_0) {
        GetExitCodeProcess(pi.hProcess, &code);
    } else {
        TerminateProcess(pi.hProcess, 99);
        WaitForSingleObject(pi.hProcess, 5000);
    }
    char buf[256];
    DWORD n = 0;
    while (ReadFile(rd, buf, sizeof buf, &n, nullptr) && n) out->append(buf, n);
    CloseHandle(rd);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return static_cast<int>(code);
}

// Copies <dir>/<file> into a fresh directory under the temporary folder whose path passes MAX_PATH (made through
// the "\\?\" form, which has no limit) and returns the copy's plain UTF-8 path, or "" if that failed.
std::string deep_copy(const char* dir, const char* file) {
    wchar_t temp[MAX_PATH];
    const DWORD n = GetTempPathW(MAX_PATH, temp);
    if (n == 0 || n >= MAX_PATH) return {};
    std::wstring path(temp, n);
    if (path.back() == L'\\') path.pop_back();
    path += L"\\winapk-linker-long-" + std::to_wstring(GetCurrentProcessId());
    CreateDirectoryW((L"\\\\?\\" + path).c_str(), nullptr);
    while (path.size() < MAX_PATH + 40) {
        path += L"\\lib-directory-with-a-long-name-0123456789";
        if (!CreateDirectoryW((L"\\\\?\\" + path).c_str(), nullptr) && GetLastError() != ERROR_ALREADY_EXISTS) return {};
    }
    path += L"\\" + std::filesystem::u8path(file).wstring();
    const std::wstring from = (std::filesystem::u8path(dir) / std::filesystem::u8path(file)).wstring();
    if (!CopyFileW(from.c_str(), (L"\\\\?\\" + path).c_str(), FALSE)) return {};
    return std::filesystem::path(path).u8string();
}

}  // namespace

// android_dlopen_ext as guest code calls it (bionic's android/dlext.h, LP64): the flags checked as bionic
// checks them; a library read from a file descriptor at a page-aligned offset (stored uncompressed in an
// APK), into a range the caller reserved; its RELRO pages written to a file; a reserved range too small,
// with and without the hint.
struct DlextInfo {
    uint64_t flags;
    void* reserved_addr;
    size_t reserved_size;
    int relro_fd;
    int library_fd;
    int64_t library_fd_offset;
    void* library_namespace;
};
constexpr uint64_t kReserved = 0x1, kReservedHint = 0x2, kWriteRelro = 0x4, kLibraryFd = 0x10, kLibraryFdOffset = 0x20;
using DlopenExtFn = void*(WINAPK_GUEST_ABI*)(const char*, int, const void*);

// A zip ("an APK") at `path` holding `elf` stored, uncompressed, as `entry`, its data at offset 8192 as an
// APK's page-aligned library is. Only what a zip reader looks at is filled in (no CRC).
bool write_stored_zip(const std::string& path, const std::string& entry, const std::string& elf) {
    std::string z;
    auto u16 = [&](uint32_t v) { z.push_back(static_cast<char>(v)), z.push_back(static_cast<char>(v >> 8)); };
    auto u32 = [&](uint32_t v) { u16(v & 0xffff), u16(v >> 16); };
    const uint32_t local = 8192 - 30 - static_cast<uint32_t>(entry.size());
    z.assign(local, '\0');
    u32(0x04034b50), u16(10), u16(0), u16(0), u16(0), u16(0), u32(0);
    u32(static_cast<uint32_t>(elf.size())), u32(static_cast<uint32_t>(elf.size()));
    u16(static_cast<uint32_t>(entry.size())), u16(0);
    z += entry;
    z += elf;
    const uint32_t cd = static_cast<uint32_t>(z.size());
    u32(0x02014b50), u16(20), u16(10), u16(0), u16(0), u16(0), u16(0), u32(0);
    u32(static_cast<uint32_t>(elf.size())), u32(static_cast<uint32_t>(elf.size()));
    u16(static_cast<uint32_t>(entry.size())), u16(0), u16(0), u16(0), u16(0), u32(0), u32(local);
    z += entry;
    const uint32_t cd_size = static_cast<uint32_t>(z.size()) - cd;
    u32(0x06054b50), u16(0), u16(0), u16(1), u16(1), u32(cd_size), u32(cd), u16(0);
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) return false;
    const bool ok = std::fwrite(z.data(), 1, z.size(), f) == z.size();
    return std::fclose(f) == 0 && ok;
}

std::string read_whole(const std::string& path) {
    std::string out;
    if (FILE* f = std::fopen(path.c_str(), "rb")) {
        char buf[4096];
        for (size_t n; (n = std::fread(buf, 1, sizeof buf, f)) > 0;) out.append(buf, n);
        std::fclose(f);
    }
    return out;
}
using DlerrorFn = char*(WINAPK_GUEST_ABI*)();

// Whether r_debug.r_map, reached as a debugger reaches it (AT_PHDR's program, its DT_DEBUG),
// lists a library whose path ends with `name`, after the program and the linker.
bool in_debug_map(const char* name) {
    uint64_t phdr = 0;
    if (!winapk::auxv_value(winapk::process_auxv(), 3 /* AT_PHDR */, &phdr) || !phdr) return false;
    const uint64_t base = phdr - winapk::kProgramPhdrOffset;
    uint64_t debug = 0;
    std::memcpy(&debug, reinterpret_cast<const void*>(base + winapk::kProgramDebugValueOffset), sizeof debug);
    const auto* r = reinterpret_cast<const winapk::RDebug*>(debug);
    if (!r || r->r_version != 1 || !r->r_map || !r->r_map->l_next) return false;
    const size_t n = std::strlen(name);
    for (const winapk::LinkMap* m = r->r_map->l_next->l_next; m; m = m->l_next) {
        const size_t len = std::strlen(m->l_name);
        if (len >= n && std::strcmp(m->l_name + len - n, name) == 0 && m->l_ld && m->l_prev->l_next == m) return true;
    }
    return false;
}

void test_dlopen_ext(winapk::GuestLinker& linker, const char* dir) {
    const auto dlopen_ext = reinterpret_cast<DlopenExtFn>(winapk::guest_libdl_resolve("android_dlopen_ext"));
    const auto dlerror = reinterpret_cast<DlerrorFn>(winapk::guest_libdl_resolve("dlerror"));
    if (!dlopen_ext || !dlerror) {
        check("libdl has android_dlopen_ext and dlerror", false);
        return;
    }
    auto last_error = [&] {
        const char* e = dlerror();
        return std::string(e ? e : "");
    };
    constexpr const char* kName = "libwinapk_link_dlext.so";
    const std::string container = std::string(dir) + "\\dlext_container.bin";
    const int fd = _open(container.c_str(), _O_RDONLY | _O_BINARY);
    check("open the container file", fd >= 0, container);
    if (fd < 0) return;

    DlextInfo info{};
    info.flags = 0x80;
    std::string e;
    check("an unknown flag is refused as bionic refuses it",
          !dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info) &&
              (e = last_error()) == "dlopen failed: invalid extended flags to android_dlopen_ext: 0x80",
          e);
    info.flags = kLibraryFdOffset;
    check("USE_LIBRARY_FD_OFFSET without USE_LIBRARY_FD is refused",
          !dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info) &&
              (e = last_error()).find("invalid extended flag combination") != std::string::npos,
          e);
    info.flags = kLibraryFd | kLibraryFdOffset;
    info.library_fd = fd;
    info.library_fd_offset = 100;
    check("an offset that is not page-aligned is refused",
          !dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info) &&
              (e = last_error()).find("is not page-aligned: 100") != std::string::npos,
          e);
    info.library_fd_offset = 1 << 20;
    const long container_size = _lseek(fd, 0, SEEK_END);
    _lseek(fd, 0, SEEK_SET);
    const std::string past = "dlopen failed: file offset for the library \"libwinapk_link_dlext.so\" >= file size: " +
                             std::to_string(1 << 20) + " >= " + std::to_string(container_size);
    check("an offset at or past the file's end is refused with bionic's message",
          !dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info) && (e = last_error()) == past, e);
    check("nothing was loaded by the refused calls", !loaded(linker, kName));

    // Too small a reserved range: an error with ANDROID_DLEXT_RESERVED_ADDRESS, anywhere with the hint.
    void* small = VirtualAlloc(nullptr, 4096, MEM_RESERVE, PAGE_NOACCESS);
    info.library_fd_offset = 8192;
    info.flags = kReserved | kLibraryFd | kLibraryFdOffset;
    info.reserved_addr = small;
    info.reserved_size = 4096;
    check("a reserved range too small fails",
          !dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info) &&
              (e = last_error()).find("the reserved range has 4096") != std::string::npos,
          e);
    info.flags = kReservedHint | kLibraryFd | kLibraryFdOffset;
    void* hinted = dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info);
    void* sum_fn = hinted ? linker.lookup(hinted, "link_dlext_sum", nullptr, &e) : nullptr;
    const winapk::ElfImage* image = linker.image_containing(sum_fn);
    check("... with the hint it loads elsewhere, from the descriptor at the offset",
          sum_fn && image && image->base() != small && call(linker, hinted, "link_dlext_sum") == 42, last_error());
    winapk::GuestLinker::AddrInfo where{};
    check("... named as asked, not after the file it was read from",
          sum_fn && linker.describe(sum_fn, &where) && std::string(where.file) == kName, sum_fn ? where.file : "");
    if (hinted) linker.close(hinted, &e);
    VirtualFree(small, 0, MEM_RELEASE);
    check("closed, it is unloaded", !loaded(linker, kName));

    // Into a reserved range, its RELRO written to a file.
    void* range = VirtualAlloc(nullptr, 1 << 20, MEM_RESERVE, PAGE_NOACCESS);
    const std::string relro_path = std::string(dir) + "\\dlext_relro.bin";
    const int relro = _open(relro_path.c_str(), _O_RDWR | _O_CREAT | _O_TRUNC | _O_BINARY, _S_IREAD | _S_IWRITE);
    info.flags = kReserved | kLibraryFd | kLibraryFdOffset | kWriteRelro;
    info.reserved_addr = range;
    info.reserved_size = 1 << 20;
    info.relro_fd = relro;
    void* placed = dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info);
    check("loaded from the descriptor into the reserved range", placed != nullptr, last_error());
    if (placed) {
        image = linker.image_containing(linker.lookup(placed, "link_dlext_sum", nullptr, &e));
        check("... at the range's start", image && image->base() == range);
        expect_eq("... linked, its constructor run", call(linker, placed, "link_dlext_sum"), 42);
        const auto table_fn = reinterpret_cast<const void*(WINAPK_GUEST_ABI*)()>(
            linker.lookup(placed, "link_dlext_table", nullptr, &e));
        const auto* table = table_fn ? static_cast<const uintptr_t*>(table_fn()) : nullptr;
        const long size = _lseek(relro, 0, SEEK_END);
        std::string bytes(static_cast<size_t>(size > 0 ? size : 0), '\0');
        _lseek(relro, 0, SEEK_SET);
        if (size > 0) _read(relro, bytes.data(), static_cast<unsigned>(size));
        const std::string pointers(reinterpret_cast<const char*>(table), table ? 2 * sizeof(uintptr_t) : 0);
        check("WRITE_RELRO wrote whole pages holding the relocated table",
              table && size > 0 && size % 4096 == 0 && bytes.find(pointers) != std::string::npos,
              std::to_string(size) + " bytes");
        // Loaded already: the same library, and bionic writes no RELRO for one it does not link.
        _chsize(relro, 0);
        _lseek(relro, 0, SEEK_SET);
        void* again = dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info);
        check("WRITE_RELRO for a library loaded already writes nothing",
              again == placed && _lseek(relro, 0, SEEK_END) == 0, last_error());
        if (again) linker.close(again, &e);
        linker.close(placed, &e);
    }
    _close(relro);
    VirtualFree(range, 0, MEM_RELEASE);
    _close(fd);
    check("closed, it is unloaded again", !loaded(linker, kName));

    // From a stored entry of an APK: named "<apk>!/<entry>", as bionic names a library it loads from inside one.
    const std::string elf = read_whole(std::string(dir) + "\\" + kName);
    const std::string apk = std::string(dir) + "\\dlext.apk";
    const std::string entry = "lib/x86_64/libwinapk_link_dlext.so";
    check("write an APK holding the library", !elf.empty() && write_stored_zip(apk, entry, elf));
    const int apk_fd = _open(apk.c_str(), _O_RDONLY | _O_BINARY);
    info = DlextInfo{};
    info.flags = kLibraryFd | kLibraryFdOffset;
    info.library_fd = apk_fd;
    info.library_fd_offset = 8192;
    void* from_apk = apk_fd >= 0 ? dlopen_ext(kName, winapk::GuestLinker::kRtldNow, &info) : nullptr;
    void* fn = from_apk ? linker.lookup(from_apk, "link_dlext_sum", nullptr, &e) : nullptr;
    where = {};
    // The APK as the descriptor's file is named (under Wine, a Z: path for the Linux one given).
    const std::string want = "\\dlext.apk!/" + entry;
    auto ends_with = [](const std::string& s, const std::string& end) {
        return s.size() >= end.size() && s.compare(s.size() - end.size(), end.size(), end) == 0;
    };
    check("a library read from an APK's stored entry is named <apk>!/<entry>",
          fn && call(linker, from_apk, "link_dlext_sum") == 42 && linker.describe(fn, &where) &&
              ends_with(where.file, want),
          fn ? where.file : last_error());
    if (from_apk) linker.close(from_apk, &e);
    if (apk_fd >= 0) _close(apk_fd);
}

int main(int argc, char** argv) {
    if (argc >= 3 && std::strcmp(argv[1], "--exit-child") == 0) return exit_child(std::strcmp(argv[2], "crt") == 0);
    if (argc < 2) {
        std::fprintf(stderr, "usage: winapk-linker-test <dir with libwinapk_link_*.so>\n");
        return 2;
    }
    // Each check's line as it happens: a guest library that crashes the process would
    // otherwise take the buffered lines with it, and the log would not say which check.
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    AddVectoredExceptionHandler(0, report_access_violation);

    std::printf("Win.apk guest linker\n");
    winapk::LinkerConfig config;
    config.search_paths.push_back(std::filesystem::u8path(argv[1]));
    config.host = winapk::mini_bionic_resolve;
    winapk::GuestLinker linker(config);
    check("the linker is the process linker", winapk::GuestLinker::process() == &linker);
    // The search directory is the Android data root too (an app's libraries are under it), as the
    // runtime sets it before any library loads: a library's report_path (the path /proc/self/maps,
    // dladdr and r_map show) is then its Android path, not the Windows file it was loaded from.
    winapk::set_android_root(argv[1]);

    std::string error;
    void* root = linker.open("libwinapk_link_root.so", winapk::GuestLinker::kRtldNow, &error);
    check("open root with its DT_NEEDED tree", root != nullptr, error);
    if (!root) return g_failures;
    check("root, mid and base are loaded (system libraries are not files)",
          linker.images().size() == 3, std::to_string(linker.images().size()) + " image(s)");

    expect_eq("constructors ran dependencies first", call(linker, root, "link_root_init_order"), 42);
    expect_eq("symbol bound through the local group, across the cycle",
              call(linker, root, "link_root_indirect"), 10);

    void* from_base = linker.lookup(root, "Java_WinApkLink_fromBase", nullptr, &error);
    check("dlsym on root finds a dependency's Java_* symbol", from_base != nullptr, error);
    const winapk::ElfImage* base_image = linker.image_containing(from_base);
    check("the registry maps that address to base",
          base_image && base_image->soname() == "libwinapk_link_base.so");
    check("the registry ignores host addresses",
          linker.image_containing(reinterpret_cast<void*>(&winapk::mini_bionic_resolve)) == nullptr);

    // protector_compat (include/winapk/protector_compat.h): a raw exit/exit_group SVC from inside a
    // known app self-protection library is the protector's own kill, which the SVC handler defuses.
    namespace pc = winapk::protector_compat_detail;
    check("libloader.so is a protector library", pc::is_protector_library("libloader.so"));
    check("an ordinary library is not", !pc::is_protector_library("libwinapk_link_base.so") &&
                                            !pc::is_protector_library("libc.so") && !pc::is_protector_library(""));
    check("base_name takes the file of a path",
          std::strcmp(pc::base_name("/data/app/~~x/pkg-y/lib/arm64/libloader.so"), "libloader.so") == 0 &&
              std::strcmp(pc::base_name("C:\\x\\libloader.so"), "libloader.so") == 0 &&
              std::strcmp(pc::base_name("libloader.so"), "libloader.so") == 0);
    check("a PC in an ordinary loaded library is not a protector's exit",
          !winapk::is_protector_self_terminate(reinterpret_cast<uint64_t>(from_base)));
    check("a PC in no library is not a protector's exit",
          !winapk::is_protector_self_terminate(reinterpret_cast<uint64_t>(&winapk::mini_bionic_resolve)));
    // A protector's exit is parked only once the app has a window and never on its main thread: before
    // the first frame (or on the main thread) it goes through, so no process is left without a window.
    winapk::protector_compat_set_main_thread(100);
    check("no park before the first frame", !winapk::protector_park_allowed(200) && !winapk::protector_park_allowed(100));
    winapk::protector_compat_app_shown();
    check("a worker thread is parked after the first frame", winapk::protector_park_allowed(200));
    check("the main thread is never parked", !winapk::protector_park_allowed(100));
    check("dlsym on root reaches libc through its system dependency",
          linker.lookup(root, "malloc", nullptr, &error) == winapk::mini_bionic_resolve("malloc"));

    check("opening root again returns the same handle",
          linker.open("libwinapk_link_root.so", 0, &error) == root &&
              linker.open("libwinapk_link_mid.so", 0, &error) != nullptr &&
              linker.images().size() == 3);

    // An app names a library by its Android path too (dlopen of one it unpacked into its files directory,
    // System.load of what findLibrary answered): the file under the android root, as for open().
    check("an Android path is the library under the android root",
          loaded(linker, "/libwinapk_link_root.so") && !loaded(linker, "/libwinapk_link_none.so"));

    // An app library loaded from a Windows file under the android root shows its Android path, not
    // that file, where a device names it: /proc/self/maps, dladdr, dl_iterate_phdr and r_map. (A
    // protector reads its own line in /proc/self/maps and takes a "C:\..." path for a non-device.)
    {
        const std::string maps = linker.proc_maps();
        check("the library is in /proc/self/maps by its Android path",
              maps.find(" /libwinapk_link_root.so\n") != std::string::npos, maps);
        check("no Windows path in /proc/self/maps", maps.find(":\\") == std::string::npos, maps);
        winapk::GuestLinker::AddrInfo ri{};  // from_base is inside libwinapk_link_base.so, under the root
        check("dladdr names the library by its Android path",
              linker.describe(from_base, &ri) && ri.file && ri.file[0] == '/' && std::strstr(ri.file, ".so"),
              ri.file ? ri.file : "(null)");
        bool phdr_android = true;
        std::string phdr_bad;
        for (const auto& v : linker.phdr_views()) {
            if (v.file && std::strchr(v.file, ':')) {
                phdr_android = false;
                phdr_bad = v.file;
            }
        }
        check("dl_iterate_phdr lists no Windows path", phdr_android, phdr_bad);
    }
    winapk::set_android_root("");

    // A library past MAX_PATH (an app's lib/<abi> directory under a long user name or package): found, loaded and
    // known again by its path, without Windows' long-path policy.
    const std::string deep = deep_copy(argv[1], "libwinapk_link_plain.so");
    check("a library under a path past MAX_PATH is copied there", !deep.empty());
    if (!deep.empty()) {
        error.clear();
        void* distant = linker.open(deep.c_str(), winapk::GuestLinker::kRtldNow, &error);
        check("dlopen of a library under a path past MAX_PATH", distant != nullptr, error);
        if (distant) {
            expect_eq("its code runs", call(linker, distant, "link_plain_strlen"), 3);
            check("opening it again by that path returns the same handle",
                  linker.open(deep.c_str(), 0, &error) == distant && linker.close(distant, &error) == 0);
            linker.close(distant, &error);
            check("closing it unloads it", !loaded(linker, deep.c_str()) && linker.images().size() == 3);
        }
    }

    check("RTLD_NOLOAD does not load the plugin", !loaded(linker, kPlugin));
    expect_eq("guest dlopen + dlsym", call(linker, root, "link_root_dlopen"), 81);
    check("the guest's dlclose unloaded the plugin again", !loaded(linker, kPlugin) && linker.images().size() == 3);
    expect_eq("dlclose runs DT_FINI and __cxa_atexit, frees TLS; dlopen again starts fresh",
              call(linker, root, "link_root_dlclose_cycle"), 1);
    expect_eq("guest dlerror after a failed dlopen", call(linker, root, "link_root_dlerror"), 1);
    expect_eq("guest dladdr", call(linker, root, "link_root_dladdr"), 1);
    expect_eq("guest dlsym(RTLD_DEFAULT)", call(linker, root, "link_root_rtld_default"), 1);

    void* liblog = linker.open("liblog.so", 0, &error);
    check("a system library opens as a host-backed handle",
          liblog && linker.lookup(liblog, "__android_log_write", nullptr, &error) != nullptr);

    error.clear();
    check("a missing library fails with a bionic-style message",
          linker.open("libwinapk_missing.so", 0, &error) == nullptr &&
              error.find("not found") != std::string::npos,
          error);

    // dlclose from the host's side: reference counts and the registry.
    void* plugin = linker.open(kPlugin, winapk::GuestLinker::kRtldNow, &error);
    void* square = plugin ? linker.lookup(plugin, "link_plugin_square", nullptr, &error) : nullptr;
    check("open the plugin from the host", plugin && square, error);
    check("opened twice and closed once, the plugin stays loaded",
          linker.open(kPlugin, 0, &error) == plugin && linker.close(plugin, &error) == 0 && loaded(linker, kPlugin) &&
              linker.image_containing(square) != nullptr);
    check("r_debug's r_map lists the loaded plugin", in_debug_map(kPlugin));
    check("the last close unloads it: the registry forgets its addresses",
          linker.close(plugin, &error) == 0 && !loaded(linker, kPlugin) && linker.image_containing(square) == nullptr &&
              linker.images().size() == 3);
    check("r_map no longer lists the unloaded plugin", !in_debug_map(kPlugin));
    check("dlclose of a bad handle fails", linker.close(&error, &error) == -1 && error == "invalid handle", error);

    // A thread_local destructor registered on another thread holds the
    // plugin past dlclose, until that thread exits.
    plugin = linker.open(kPlugin, winapk::GuestLinker::kRtldNow, &error);
    int fini = 0;
    using SetSink = void(WINAPK_GUEST_ABI*)(int*);
    if (auto set_sink = reinterpret_cast<SetSink>(linker.lookup(plugin, "link_plugin_set_fini_sink", nullptr, &error)))
        set_sink(&fini);
    DtorJob job{&linker, plugin, 0, CreateEventW(nullptr, TRUE, FALSE, nullptr), CreateEventW(nullptr, TRUE, FALSE, nullptr)};
    HANDLE t = CreateThread(nullptr, 0, dtor_thread, &job, 0, nullptr);
    WaitForSingleObject(job.registered, INFINITE);
    check("dlclose with a thread_local destructor pending keeps the plugin loaded",
          linker.close(plugin, &error) == 0 && loaded(linker, kPlugin) && fini == 0 && job.sink == 0);
    SetEvent(job.go);
    WaitForSingleObject(t, INFINITE);
    CloseHandle(t);
    CloseHandle(job.registered);
    CloseHandle(job.go);
    check("the thread's exit runs the destructor and unloads the plugin (DT_FINI and __cxa_atexit ran)",
          !loaded(linker, kPlugin) && job.sink == 100 && fini == 11,
          "sink " + std::to_string(job.sink) + ", fini " + std::to_string(fini));
    for (const wchar_t* how : {L"crt", L"process"}) {
        std::string out;
        const int code = run_exit_child(how, &out);
        check(how[0] == L'c' ? "exit() runs no thread_local destructor, and the process ends"
                             : "ExitProcess runs no thread_local destructor, and the process ends",
              code == 7 && out == "exiting\n", "exit code " + std::to_string(code) + ", output \"" + out + "\"");
    }

    // RTLD_NODELETE sticks.
    void* kept = linker.open(kPlugin, winapk::GuestLinker::kRtldNow | winapk::GuestLinker::kRtldNoDelete, &error);
    check("RTLD_NODELETE: dlclose leaves the plugin loaded",
          kept && linker.close(kept, &error) == 0 && loaded(linker, kPlugin) && linker.images().size() == 4);

    // root was opened twice above (once here, once by "opening root again"),
    // mid once: when every handle is gone, the whole tree goes.
    linker.close(root, &error);
    check("root stays while a handle to it is out", loaded(linker, "libwinapk_link_root.so"));
    linker.close(root, &error);
    check("closing the last handle to root keeps mid, which has a handle of its own, and base, which mid needs",
          !loaded(linker, "libwinapk_link_root.so") && loaded(linker, "libwinapk_link_mid.so") &&
              loaded(linker, "libwinapk_link_base.so") && linker.images().size() == 3);
    void* mid = linker.open("libwinapk_link_mid.so", winapk::GuestLinker::kRtldNoLoad, &error);  // a second handle
    linker.close(mid, &error);
    linker.close(mid, &error);
    check("closing mid unloads mid and base (the cycle) too; only the RTLD_NODELETE plugin stays",
          !loaded(linker, "libwinapk_link_mid.so") && !loaded(linker, "libwinapk_link_base.so") &&
              linker.images().size() == 1);
    error.clear();
    root = linker.open("libwinapk_link_root.so", winapk::GuestLinker::kRtldNow, &error);
    check("root loads again", root != nullptr, error);
    if (root) expect_eq("its constructors ran again, dependencies first", call(linker, root, "link_root_init_order"), 42);

    // Lookup order, as Bionic has it: libc is searched where it stands in the DT_NEEDED order, not first. interpose
    // defines strlen (1000 for any string) and dlerror.
    constexpr const char* kInterpose = "libwinapk_link_interpose.so";
    auto from_interpose = [&](void* addr) {
        const winapk::ElfImage* image = linker.image_containing(addr);
        return image && image->soname() == kInterpose;
    };
    void* const libc_strlen = winapk::mini_bionic_resolve("strlen");
    error.clear();
    void* user = linker.open("libwinapk_link_user.so", winapk::GuestLinker::kRtldNow, &error);
    check("open user, which needs interpose before libc.so", user != nullptr, error);
    if (user) {
        expect_eq("a library listed before libc.so interposes libc's function", call(linker, user, "link_user_strlen"),
                  1000);
        expect_eq("the linker's own functions are not interposed", call(linker, user, "link_user_dlerror"), 1);
        check("dlsym on the handle finds the interposer too",
              from_interpose(linker.lookup(user, "strlen", nullptr, &error)));
    }
    error.clear();
    void* late = linker.open("libwinapk_link_late.so", winapk::GuestLinker::kRtldNow, &error);
    check("open late, which needs libc.so before interpose", late != nullptr, error);
    if (late) expect_eq("libc wins when it is listed first", call(linker, late, "link_late_strlen"), 3);
    error.clear();
    void* plain = linker.open("libwinapk_link_plain.so", winapk::GuestLinker::kRtldNow, &error);
    check("open plain, which needs libc.so alone", plain != nullptr, error);
    if (plain) {
        expect_eq("a loaded interposer is not seen by a library that does not need it",
                  call(linker, plain, "link_plain_strlen"), 3);
        linker.close(plain, &error);
    }
    check("RTLD_DEFAULT is libc's while the interposer is local",
          libc_strlen && linker.lookup(nullptr, "strlen", nullptr, &error) == libc_strlen);
    // RTLD_GLOBAL puts interpose in the global group, which is searched before a library's own tree.
    check("plain was unloaded; interpose becomes global",
          !loaded(linker, "libwinapk_link_plain.so") &&
              linker.open(kInterpose, winapk::GuestLinker::kRtldGlobal, &error) != nullptr);
    error.clear();
    plain = linker.open("libwinapk_link_plain.so", winapk::GuestLinker::kRtldNow, &error);
    check("plain loads again", plain != nullptr, error);
    if (plain) {
        expect_eq("a global library interposes for the libraries loaded after it",
                  call(linker, plain, "link_plain_strlen"), 1000);
    }
    check("RTLD_DEFAULT finds the global library before libc",
          from_interpose(linker.lookup(nullptr, "strlen", nullptr, &error)));

    // A packed library (NetEase's libsecexe in Dreamehome): the file's .dynstr has its export's name
    // scrambled and its constructor puts it right. bionic's dlsym reads the tables as they are then.
    for (const char* name : {"libwinapk_link_packed.so", "libwinapk_link_packed_sysv.so"}) {
        error.clear();
        void* packed = linker.open(name, winapk::GuestLinker::kRtldNow, &error);
        check((std::string("open ") + name).c_str(), packed != nullptr, error);
        if (!packed) continue;
        expect_eq("its constructor put the name right in memory", call(linker, packed, "link_packed_state"), 4);
        expect_eq("dlsym finds an export by the name its constructor put right",
                  call(linker, packed, "link_packed_secret"), 42);
        check("the name the file had is not an export",
              linker.lookup(packed, "LINK_PACKED_SECRET", nullptr, &error) == nullptr);
        linker.close(packed, &error);
    }

    // An x86_64 app with a library only its arm64 set has (AppInstall puts that set in lib/arm64): the
    // arm64 library's dependency is the arm64 copy beside it, although an x86_64 library of that name is
    // loaded, which stays as it is. Nothing here runs arm64 code; mixed_guest.c has no constructors.
    error.clear();
    winapk::set_android_root(argv[1]);  // the arm64 libraries by Android path: <dir>/arm64/
    void* dep86 = linker.open("libwinapk_mixed_dep.so", winapk::GuestLinker::kRtldNow, &error);
    check("open the x86_64 libwinapk_mixed_dep.so", dep86 != nullptr, error);
    void* mixed = linker.open("/arm64/libwinapk_mixed_root.so", winapk::GuestLinker::kRtldNow, &error);
    check("open an arm64 library that needs a name an x86_64 library has", mixed != nullptr, error);
    if (dep86 && mixed) {
        void* bound = linker.lookup(mixed, "mixed_dep_abi", nullptr, &error);
        const winapk::ElfImage* image = linker.image_containing(bound);
        check("its dependency is the arm64 copy",
              image && image->machine() == winapk::elf::kEmAarch64 && loaded(linker, "/arm64/libwinapk_mixed_dep.so"));
        check("the x86_64 copy is still the one its name finds",
              linker.open("libwinapk_mixed_dep.so", winapk::GuestLinker::kRtldNoLoad, &error) == dep86);
        linker.close(dep86, &error);  // the kRtldNoLoad reference
    }
    winapk::set_android_root("");

    test_dlopen_ext(linker, argv[1]);

    std::printf("\n%s: %d failure(s)\n", g_failures ? "FAILED" : "OK", g_failures);
    return g_failures;
}

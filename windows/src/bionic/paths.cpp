// paths.cpp -- where a guest path lives on the host.
//
// Guest code names files two ways: with the host paths Java hands it
// (getFilesDir(), nativeLibraryDir: "C:\...\android\data\...") and with
// Android's own absolute paths, hard-coded or built by hand ("/data/data/<pkg>/
// files", "/sdcard/...", "/system/fonts/Roboto-Regular.ttf"). On Windows a path
// that starts with '/' means the root of the current drive, which is never what
// the guest means. Upstream's shim (macapk_arm64_remap_path in
// runtime/translator/src/bionic_shim.cpp) solves the same problem the same way:
//
//   /system/etc/fonts.xml, /system/fonts/...  -> the fonts directory Boot wrote
//                                                (setSystemFontsDir); or its fonts.xml
//                                                and folders, a font the first's that
//                                                has it (Windows' CJK faces after
//                                                Android's, AospGfx)
//   /system/etc/security/cacerts,
//   /apex/com.android.conscrypt/cacerts       -> the CA store cacerts.cpp builds
//                                                from the roots Windows trusts
//   /dev/null                                 -> NUL
//   /proc/self/...                            -> /proc/<this process's pid>/...
//                                                (its status and maps written at
//                                                each open, as the kernel makes them)
//   /system/bin/app_process64, linker64,
//   /apex/com.android.runtime/bin/linker64    -> <android root>/..., written with
//                                                the process's ELF header
//                                                (process_image.h)
//   /proc/cpuinfo, /sys/devices/system/cpu/   -> <android root>/..., written with this
//     {possible,present,online}                  machine's text first (cpuinfo.cpp)
//   any other /...                            -> <android root>/...
//
// The android root is the per-user folder the runtime mirrors Android's
// layout in (data/app, data/data/<pkg>, sdcard); the runtime sets it before
// any guest code runs.
//
// An Android file name may hold what a Windows one may not: < > : " | ? *, the
// control characters, a final dot or space (YouTube's per-account database is
// "<account id>||.entitystore"; every open of it failed). In the Android part
// of a mapped path each such character is stored as U+F000 + the character, a
// private-use code point: the mapping WSL's DrvFs and Cygwin use, so such a
// file reads right from them too. A listing of a directory named by an Android
// path turns the names back (android_name). A host path is never touched, nor
// the host prefix the table puts before the Android part; '\' stays a
// separator, since Java code joins Android paths with File.separator.

#include "bionic_internal.h"

#include <array>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <windows.h>
#include <tlhelp32.h>

#include "winapk/linker.h"
#include "winapk/long_path.h"
#include "winapk/mini_bionic.h"
#include "winapk/process_image.h"

namespace winapk::bionic {

namespace {

std::mutex g_lock;
std::wstring g_android_root;  // no trailing separator
std::wstring g_fonts_xml;                // /system/etc/fonts.xml
std::vector<std::wstring> g_fonts_dirs;  // /system/fonts: a font is the first of these that has it
std::string g_app_package;     // the running app's package, for /data/user/0/<package>
std::atomic<uint32_t> g_app_uid{10000};  // set_app_uid; AID_APP_START until Boot gives it
std::wstring g_app_data_dir;   // its data directory on the host (set_app_data)

std::wstring to_wide(const char* utf8, size_t len) {
    if (len == 0) return {};
    const int n = MultiByteToWideChar(CP_UTF8, 0, utf8, static_cast<int>(len), nullptr, 0);
    std::wstring w(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8, static_cast<int>(len), &w[0], n);
    return w;
}

std::wstring trimmed(std::wstring w) {
    while (w.size() > 3 && (w.back() == L'\\' || w.back() == L'/')) w.pop_back();
    return w;
}

// Whether Windows refuses `c` in a file name wherever it stands.
bool forbidden(wchar_t c) {
    if (c < 0x20) return c != 0;
    return c == L'<' || c == L'>' || c == L':' || c == L'"' || c == L'|' || c == L'?' || c == L'*';
}
bool is_separator(wchar_t c) { return c == L'/' || c == L'\\'; }

// A final dot or space of the name that starts at `start` and ends at `end`
// (inclusive), which Windows drops; "." and ".." are the directory links.
template <typename Char>
bool dropped_ending(const Char* s, size_t start, size_t end) {
    if (s[end] == ' ') return true;
    if (s[end] != '.') return false;
    const size_t n = end + 1 - start;
    return !(n == 1 || (n == 2 && s[start] == '.'));
}

constexpr wchar_t kPrivate = 0xF000;  // DrvFs' and Cygwin's base for a forbidden character

// Whether any name in the Android path part `p` needs the mapping: the scan
// every path pays, so that a plain one costs nothing more.
bool needs_host_names(const char* p, size_t len) {
    size_t start = 0;  // of the name `i` is in
    for (size_t i = 0; i < len; ++i) {
        const unsigned char c = static_cast<unsigned char>(p[i]);
        if (c > '|') continue;  // UTF-8's bytes of other characters too
        if (is_separator(c)) {
            start = i + 1;
        } else if (forbidden(c)) {
            return true;
        } else if (i + 1 == len || is_separator(static_cast<unsigned char>(p[i + 1]))) {
            if (dropped_ending(p, start, i)) return true;
        }
    }
    return false;
}

// Guest code that knows no drive letters takes the host paths Java hands
// it ("C:\...") for relative ones and joins them onto getcwd() or "/":
// SQLite's unixFullPathname yields "C:\cwd/C:\data\x.db" or "/C:\data\x.db".
// The last drive-letter path after a separator is the one that was meant.
const char* meant_path(const char* p, size_t* len) {
    for (size_t i = *len; i-- > 2;) {
        if (p[i] == ':' && i + 1 < *len && (p[i + 1] == '\\' || p[i + 1] == '/') &&
            ((p[i - 1] >= 'A' && p[i - 1] <= 'Z') || (p[i - 1] >= 'a' && p[i - 1] <= 'z')) &&
            (p[i - 2] == '/' || p[i - 2] == '\\')) {
            *len -= i - 1;
            return p + i - 1;
        }
    }
    return p;
}

bool starts_with(const char* s, const char* prefix) { return std::strncmp(s, prefix, std::strlen(prefix)) == 0; }

// What follows Android's CA store directory in `p` ("" or "/<name>"), or null
// when `p` is not in it.
const char* cacerts_rest(const char* p) {
    for (const char* dir : {"/system/etc/security/cacerts", "/apex/com.android.conscrypt/cacerts"}) {
        const size_t n = std::strlen(dir);
        if (std::strncmp(p, dir, n) == 0 && (p[n] == 0 || p[n] == '/')) return p + n;
    }
    return nullptr;
}

}  // namespace

// The device's other spellings of two directories: the app's own data
// directory (/data/user/0/<package> and /data/data/<package>, which here is
// <android root>/data/data/<the app's folder>, not always named after the
// package), and primary shared storage (/storage/emulated/0, /sdcard and
// their aliases, all <android root>/sdcard). The rest of `p` after the match,
// or null. Caller holds g_lock.
const char* app_data_rest(const char* p) {
    if (g_app_package.empty() || g_app_data_dir.empty()) return nullptr;
    for (const char* dir : {"/data/user/0/", "/data/data/"}) {
        const size_t n = std::strlen(dir);
        if (std::strncmp(p, dir, n) != 0) continue;
        const char* pkg = p + n;
        const size_t m = g_app_package.size();
        if (std::strncmp(pkg, g_app_package.c_str(), m) == 0 && (pkg[m] == 0 || pkg[m] == '/')) return pkg + m;
    }
    return nullptr;
}
const char* storage_rest(const char* p) {
    for (const char* dir : {"/storage/emulated/0", "/storage/self/primary", "/mnt/sdcard", "/sdcard"}) {
        const size_t n = std::strlen(dir);
        if (std::strncmp(p, dir, n) == 0 && (p[n] == 0 || p[n] == '/')) return p + n;
    }
    return nullptr;
}

// The Android part of a path (`p`, UTF-8: "/name/name", or names relative to
// an open directory) as it is on the host: the names Windows would refuse
// spelled with private-use characters, see the top of the file.
std::wstring host_names(const char* p, size_t len) {
    std::wstring w = to_wide(p, len);
    if (!needs_host_names(p, len)) return w;
    size_t start = 0;
    for (size_t i = 0; i < w.size(); ++i) {
        const wchar_t c = w[i];
        if (is_separator(c)) {
            start = i + 1;
            continue;
        }
        const bool last = i + 1 == w.size() || is_separator(w[i + 1]);
        if (forbidden(c) || (last && dropped_ending(w.c_str(), start, i))) w[i] = static_cast<wchar_t>(kPrivate + c);
    }
    return w;
}

// host_names' inverse for one listed name, in place (a mapped character is one
// UTF-16 unit either way). A private-use dot or space counts only at the end,
// where host_names writes it, so every name comes back exactly as it went.
void android_name(wchar_t* name) {
    for (wchar_t* c = name; *c; ++c) {
        if (*c <= kPrivate || *c > kPrivate + 0x7F) continue;
        const wchar_t plain = static_cast<wchar_t>(*c - kPrivate);
        if (forbidden(plain) || ((plain == L'.' || plain == L' ') && c[1] == 0)) *c = plain;
    }
}

// Whether host_path() reads `p` as an Android path (one leading '/'), whose
// names it maps, and not as a host path, which it leaves as it is.
bool is_android_path(const char* p) {
    if (!p) return false;
    size_t len = std::strlen(p);
    p = meant_path(p, &len);
    return p[0] == '/' && p[1] != '/';
}

std::string android_path_of(const std::wstring& host_file) {
    std::wstring root;
    {
        std::lock_guard<std::mutex> hold(g_lock);
        root = g_android_root;
    }
    // The root prefix, matched case-insensitively and treating '/' and '\' as the same separator:
    // a host path mixes them (a search-path directory in one form, a name joined in the other), as a
    // device's does not.
    if (root.empty() || host_file.size() <= root.size() + 1 || !is_separator(host_file[root.size()])) {
        return {};
    }
    constexpr wchar_t kSep = 0x5c;  // backslash
    std::wstring head = host_file.substr(0, root.size()), want = root;
    for (wchar_t& c : head) if (c == L'/') c = kSep;
    for (wchar_t& c : want) if (c == L'/') c = kSep;
    if (CompareStringOrdinal(head.c_str(), static_cast<int>(head.size()), want.c_str(),
                             static_cast<int>(want.size()), TRUE) != CSTR_EQUAL) {
        return {};
    }
    // Each name turned back on its own (android_name), '/' between them.
    std::wstring rest;
    for (size_t start = root.size() + 1; start <= host_file.size();) {
        size_t end = start;
        while (end < host_file.size() && !is_separator(host_file[end])) ++end;
        std::wstring name = host_file.substr(start, end - start);
        if (!name.empty()) {
            android_name(&name[0]);
            rest += L'/';
            rest += name;
        }
        start = end + 1;
    }
    const int n = WideCharToMultiByte(CP_UTF8, 0, rest.c_str(), static_cast<int>(rest.size()), nullptr, 0, nullptr,
                                      nullptr);
    std::string out(static_cast<size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, rest.c_str(), static_cast<int>(rest.size()), &out[0], n, nullptr, nullptr);
    return out;
}

namespace {

// /proc/<this pid>/status, as the kernel makes it at each open: Boot writes its
// fixed part (Name, Umask, State, the ids, Uid and Gid: what Java knows) when
// the process starts, and every time the path is mapped -- an open, a stat --
// the lines that change are put back after it, from Windows' own counters:
// VmSize (the address space in use), VmHWM and VmRSS (the working set's peak
// and size, Linux's resident set), Threads. Google's Primes reads VmRSS there
// with a FileReader and logged "Error reading proc status" on every start.
// No file from Boot (a process that is not an app's run), nothing written.
void refresh_own_status(const std::wstring& file) {
    HANDLE h = CreateFileW(file.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                           nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return;
    std::string text;
    char buf[4096];
    DWORD got = 0;
    while (ReadFile(h, buf, sizeof buf, &got, nullptr) && got > 0 && text.size() < 65536) text.append(buf, got);
    CloseHandle(h);
    // The fixed part is everything before the first line this function writes.
    const size_t vm = text.find("\nVm");
    if (vm != std::string::npos) text.resize(vm + 1);
    const size_t threads = text.find("\nThreads:");
    if (threads != std::string::npos) text.resize(threads + 1);
    if (text.empty() || text.back() != '\n') text.push_back('\n');

    MEMORYSTATUSEX mem{};
    mem.dwLength = sizeof mem;
    const unsigned long long vm_size =
        GlobalMemoryStatusEx(&mem) ? (mem.ullTotalVirtual - mem.ullAvailVirtual) / 1024 : 0;
    // psapi's PROCESS_MEMORY_COUNTERS, through the entry kernel32 has had since Windows 7 (misc.cpp's getrusage).
    struct Counters {
        DWORD cb, PageFaultCount;
        SIZE_T PeakWorkingSetSize, WorkingSetSize, QuotaPeakPagedPoolUsage, QuotaPagedPoolUsage,
            QuotaPeakNonPagedPoolUsage, QuotaNonPagedPoolUsage, PagefileUsage, PeakPagefileUsage;
    } c{};
    using Fn = BOOL(WINAPI*)(HANDLE, Counters*, DWORD);
    static const Fn counters = reinterpret_cast<Fn>(reinterpret_cast<void*>(
        GetProcAddress(GetModuleHandleW(L"kernel32.dll"), "K32GetProcessMemoryInfo")));
    if (counters) counters(GetCurrentProcess(), &c, sizeof c);
    int thread_count = 0;
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0);
    if (snap != INVALID_HANDLE_VALUE) {
        THREADENTRY32 te{};
        te.dwSize = sizeof te;
        const DWORD self = GetCurrentProcessId();
        for (BOOL ok = Thread32First(snap, &te); ok; ok = Thread32Next(snap, &te)) {
            if (te.th32OwnerProcessID == self) ++thread_count;
        }
        CloseHandle(snap);
    }
    char lines[256];
    std::snprintf(lines, sizeof lines, "VmSize:\t%8llu kB\nVmHWM:\t%8llu kB\nVmRSS:\t%8llu kB\nThreads:\t%d\n",
                  vm_size, static_cast<unsigned long long>(c.PeakWorkingSetSize / 1024),
                  static_cast<unsigned long long>(c.WorkingSetSize / 1024), thread_count);
    text += lines;

    // Written in place, not replaced: a reader that has the file open keeps its handle, and two
    // opens at once each write a whole, current text.
    h = CreateFileW(file.c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
                    OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return;
    DWORD wrote = 0;
    WriteFile(h, text.data(), static_cast<DWORD>(text.size()), &wrote, nullptr);
    SetEndOfFile(h);
    CloseHandle(h);
}

// Every folder of `file` that is missing, from the top.
void make_parents(const std::wstring& file) {
    for (size_t i = file.find_first_of(L"\\/", 3); i != std::wstring::npos; i = file.find_first_of(L"\\/", i + 1)) {
        CreateDirectoryW(file.substr(0, i).c_str(), nullptr);
    }
}

// `text` as the whole of `file`, written in place as refresh_own_status does:
// a reader that has it open keeps its handle.
void write_whole(const std::wstring& file, const std::string& text) {
    make_parents(file);
    HANDLE h = CreateFileW(file.c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                           nullptr, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return;
    DWORD wrote = 0;
    WriteFile(h, text.data(), static_cast<DWORD>(text.size()), &wrote, nullptr);
    SetEndOfFile(h);
    CloseHandle(h);
}

// /proc/<this pid>/maps for Java code, which opens the host file the path names
// (java_io_open.cpp): the text native code reads (stdio.cpp's), written at every
// open, as the kernel makes it then.
void refresh_own_maps(const std::wstring& file) {
    if (GuestLinker::process()) write_whole(file, proc_maps_file_text());
}

// The process's program and linker (process_image.h), there for any reader
// whatever opened them, as on a device. Written once, and again when an older
// build's (the bare header) is there: their bytes never change otherwise.
void ensure_process_image(const char* path, const std::wstring& file) {
    const std::string bytes = process_image_file(path);
    WIN32_FILE_ATTRIBUTE_DATA a;
    if (GetFileAttributesExW(file.c_str(), GetFileExInfoStandard, &a) && a.nFileSizeHigh == 0 &&
        a.nFileSizeLow == bytes.size()) {
        return;
    }
    write_whole(file, bytes);
}

std::wstring mapped_path(const char* p);

// /proc/self/exe (/proc/thread-self/exe, /proc/<this pid>/exe): the link to the
// process's program. Opening a link opens what it points to, and in an app's
// process that is app_process64 (process_image.h). DexProtector's boot library
// (HebDate's libdpboot.so) reads the ELF header there and loads its main library
// by e_machine: "dexprotector" for EM_X86_64, else "dexprotector_h" (the build for
// a translated process), which no app ships. readlink answers the same file
// (stdio.cpp g_readlink).
bool is_own_exe_link(const char* p) {
    if (!p || std::strncmp(p, "/proc/", 6) != 0) return false;
    const char* rest = p + 6;
    const std::string self = std::to_string(GetCurrentProcessId());
    if (std::strncmp(rest, "self/", 5) == 0) {
        rest += 5;
    } else if (std::strncmp(rest, "thread-self/", 12) == 0) {
        rest += 12;
    } else if (std::strncmp(rest, self.c_str(), self.size()) == 0 && rest[self.size()] == '/') {
        rest += self.size() + 1;
    } else {
        return false;
    }
    return std::strcmp(rest, "exe") == 0;
}

}  // namespace

std::wstring host_path(const char* p) {
    if (is_own_exe_link(p)) p = kAppProcessPath;
    std::wstring host = mapped_path(p);
    if (p && std::strncmp(p, "/proc/", 6) == 0) {
        size_t len = std::strlen(p);
        const std::string self = std::to_string(GetCurrentProcessId());
        if (len > 7 && std::strcmp(p + len - 7, "/status") == 0) {
            const std::string pid(p + 6, len - 13);
            if (pid == "self" || pid == self) refresh_own_status(host);
        } else if (len > 5 && std::strcmp(p + len - 5, "/maps") == 0) {
            const std::string pid(p + 6, len - 11);
            if (pid == "self" || pid == "thread-self" || pid == self) refresh_own_maps(host);
        }
    } else if (is_process_image_path(p) && !host.empty() && host[0] != L'/') {
        ensure_process_image(p, host);
    }
    if (p && (std::strncmp(p, "/proc/", 6) == 0 || std::strncmp(p, "/sys/", 5) == 0)) refresh_cpu_file(p, host);
    return host;
}

namespace {

std::wstring mapped_path(const char* p) {
    if (!p) return {};
    size_t len = std::strlen(p);
    p = meant_path(p, &len);
    // A host path (drive letter, UNC, relative): as it is.
    if (p[0] != '/' || p[1] == '/') return to_wide(p, len);
    if (std::strcmp(p, "/dev/null") == 0) return L"NUL";
    // /proc/self is the process's own directory, /proc/<pid>. Its files that are
    // not made on the fly (stdio.cpp: maps) are real ones under <android root>/
    // proc/<pid>, written by Boot for this process (cmdline), so one running app
    // does not read another's.
    std::string own_proc;
    if (std::strncmp(p, "/proc/self", 10) == 0 && (p[10] == '\0' || p[10] == '/')) {
        own_proc = "/proc/" + std::to_string(GetCurrentProcessId()) + (p + 10);
        p = own_proc.c_str();
        len = own_proc.size();
    }
    if (const char* rest = cacerts_rest(p)) {
        std::wstring root;
        {
            std::lock_guard<std::mutex> hold(g_lock);
            root = g_android_root;
        }
        const std::wstring dir = android_cacerts_dir(root);
        if (!dir.empty()) return dir + host_names(rest, std::strlen(rest));
    }

    std::lock_guard<std::mutex> hold(g_lock);
    if (!g_fonts_dirs.empty()) {
        if (std::strcmp(p, "/system/etc/fonts.xml") == 0) return g_fonts_xml;
        if (starts_with(p, "/system/fonts") && (p[13] == '\0' || p[13] == '/')) {
            const std::wstring rest = host_names(p + 13, len - 13);
            // A font is the first folder's that has it: Android's, then Windows' (the CJK faces
            // the fonts.xml names, set_system_fonts_dir). The folder itself is Android's.
            for (size_t i = 0; g_fonts_dirs.size() > 1 && p[13] != '\0' && i < g_fonts_dirs.size(); i++) {
                if (GetFileAttributesW((g_fonts_dirs[i] + rest).c_str()) != INVALID_FILE_ATTRIBUTES) {
                    return g_fonts_dirs[i] + rest;
                }
            }
            return g_fonts_dirs[0] + rest;
        }
    }
    if (g_android_root.empty()) return to_wide(p, len);
    if (const char* rest = app_data_rest(p)) return g_app_data_dir + host_names(rest, std::strlen(rest));
    if (const char* rest = storage_rest(p)) return g_android_root + L"\\sdcard" + host_names(rest, std::strlen(rest));
    if (std::strncmp(p, "/data/user/0", 12) == 0 && (p[12] == 0 || p[12] == '/')) {
        return g_android_root + L"\\data\\data" + host_names(p + 12, len - 12);
    }
    return g_android_root + host_names(p, len);
}

}  // namespace

// A path near MAX_PATH by the long-path form of its full path (long_path.h); a shorter one as it is.
// An app's data folder sits under %LOCALAPPDATA%\Win.apk\android\data\data\<package>,
// and its own deep files (Crashlytics' sessions name the package twice, Dart's caches,
// a WebView's) pass 260 characters with a long user name or package; without the
// long-path policy (off on most PCs) every such file call failed.
std::wstring file_path(const char* p) { return long_path(host_path(p)); }

std::wstring android_root() {
    std::lock_guard<std::mutex> hold(g_lock);
    return g_android_root;
}
std::string app_package() {
    std::lock_guard<std::mutex> hold(g_lock);
    return g_app_package;
}
std::wstring app_data_dir() {
    std::lock_guard<std::mutex> hold(g_lock);
    return g_app_data_dir;
}
uint32_t app_uid() { return g_app_uid.load(std::memory_order_relaxed); }

}  // namespace winapk::bionic

namespace winapk {

void set_android_root(const char* dir) {
    std::lock_guard<std::mutex> hold(bionic::g_lock);
    bionic::g_android_root = bionic::trimmed(bionic::to_wide(dir, dir ? std::strlen(dir) : 0));
}
void set_app_data(const char* package, const char* host_dir) {
    std::lock_guard<std::mutex> hold(bionic::g_lock);
    bionic::g_app_package = package ? package : "";
    bionic::g_app_data_dir = bionic::trimmed(bionic::to_wide(host_dir, host_dir ? std::strlen(host_dir) : 0));
}
void set_app_uid(uint32_t uid) { bionic::g_app_uid.store(uid, std::memory_order_relaxed); }
std::wstring android_host_path(const char* path) { return bionic::host_path(path); }
std::wstring android_file_name(std::wstring host_name) {
    if (!host_name.empty()) bionic::android_name(&host_name[0]);
    return host_name;
}
void set_system_fonts_dir(const char* dir) {
    // "<folder>", or "<fonts.xml>|<folder>|<more folders>" ('|' is in no Windows path).
    std::wstring spec = bionic::to_wide(dir, dir ? std::strlen(dir) : 0);
    std::vector<std::wstring> parts;
    for (size_t start = 0;;) {
        const size_t bar = spec.find(L'|', start);
        std::wstring part = bionic::trimmed(spec.substr(start, bar == std::wstring::npos ? bar : bar - start));
        if (!part.empty()) parts.push_back(std::move(part));
        if (bar == std::wstring::npos) break;
        start = bar + 1;
    }
    std::lock_guard<std::mutex> hold(bionic::g_lock);
    bionic::g_fonts_dirs.clear();
    bionic::g_fonts_xml.clear();
    if (parts.size() == 1) {
        bionic::g_fonts_xml = parts[0] + L"\\fonts.xml";
        bionic::g_fonts_dirs = std::move(parts);
    } else if (parts.size() > 1) {
        bionic::g_fonts_xml = parts[0];
        bionic::g_fonts_dirs.assign(parts.begin() + 1, parts.end());
    }
}

std::wstring android_proc_file(const char* path) {
    if (!path || std::strncmp(path, "/proc/", 6) != 0) return {};
    const std::wstring host = bionic::host_path(path);
    const DWORD attrs = GetFileAttributesW(host.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES || (attrs & FILE_ATTRIBUTE_DIRECTORY)) return {};
    return host;
}

}  // namespace winapk

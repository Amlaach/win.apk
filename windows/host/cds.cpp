// cds.cpp -- class-data sharing for the app's JVM. See cds.h.

#include "cds.h"

#include "crash_report.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sstream>
#include <system_error>

#include <windows.h>
#include <psapi.h>

namespace fs = std::filesystem;

namespace winapk::host {

namespace {

std::string utf8(const std::wstring& w) {
    if (w.empty()) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), nullptr, 0, nullptr, nullptr);
    std::string s(static_cast<size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), &s[0], n, nullptr, nullptr);
    return s;
}

std::wstring wide(const std::string& s) {
    if (s.empty()) return {};
    const int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring w(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), &w[0], n);
    return w;
}

bool env_set(const wchar_t* name, std::wstring* out) {
    wchar_t buf[32768];
    SetLastError(0);
    const DWORD n = GetEnvironmentVariableW(name, buf, 32768);
    if (n == 0 && GetLastError() == ERROR_ENVVAR_NOT_FOUND) return false;
    *out = n < 32768 ? std::wstring(buf, n) : std::wstring();
    return true;
}

std::wstring env(const wchar_t* name) {
    std::wstring v;
    env_set(name, &v);
    return v;
}

bool starts(const std::string& s, const char* prefix) { return s.compare(0, std::strlen(prefix), prefix) == 0; }

// One argument for a command line, as CommandLineToArgvW splits it again.
std::wstring quoted(const std::wstring& a) {
    std::wstring q = L"\"";
    size_t slashes = 0;
    for (wchar_t c : a) {
        if (c == L'\\') {
            ++slashes;
            continue;
        }
        q.append(c == L'"' ? slashes * 2 + 1 : slashes, L'\\');
        slashes = 0;
        q += c;
    }
    q.append(slashes * 2, L'\\');
    return q + L"\"";
}

std::string read_file(const fs::path& p) {
    std::ifstream in(p, std::ios::binary);
    std::ostringstream s;
    s << in.rdbuf();
    return s.str();
}

// Deletes a file HotSpot may have made read-only (it writes archives so).
void remove_file(const fs::path& p) {
    SetFileAttributesW(p.c_str(), FILE_ATTRIBUTE_NORMAL);
    DeleteFileW(p.c_str());
}

int read_count(const fs::path& p) { return std::atoi(read_file(p).c_str()); }

void write_text(const fs::path& p, const std::string& text) {
    std::ofstream out(p, std::ios::binary | std::ios::trunc);
    out << text;
}

std::string java_version(const fs::path& jdk) {
    std::istringstream rel(read_file(jdk / "release"));
    std::string line;
    while (std::getline(rel, line)) {
        if (!starts(line, "JAVA_VERSION=\"")) continue;
        const size_t b = 14, e = line.find('"', b);
        return line.substr(b, e == std::string::npos ? std::string::npos : e - b);
    }
    return {};
}

// What a start knows about the framework archive.
struct State {
    bool shared = false;  // the framework archive is on for this start
    JavaVM* vm = nullptr;
    fs::path dir, jsa, ok, fails;  // <dir>\framework-<graphics>-<key>.jsa / .ok / .fails
    bool using_archive = false;    // -XX:SharedArchiveFile is this start's
    // The dump this start owes (none when it maps an archive).
    bool dump_owed = false;
    fs::path java_exe, shipped, recorded;
    std::vector<std::string> dump_opts;
    std::mutex lock;
    bool dump_started = false;
    HANDLE dump_process = nullptr;  // the dump this process started, while it may still run
};
State g;

// The job the dumps this process starts are in: they end with it. A dump outlived the app or install
// that started it until Win.apk closed (end_background_work), and nothing of Win.apk may go on with
// nothing on screen: a dump cut off is made again next time, from the start (drop_leftovers).
HANDLE dump_job() {
    static HANDLE job = [] {
        HANDLE j = CreateJobObjectW(nullptr, nullptr);
        if (!j) return j;
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION limit{};
        limit.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        if (!SetInformationJobObject(j, JobObjectExtendedLimitInformation, &limit, sizeof limit)) {
            CloseHandle(j);
            return HANDLE(nullptr);
        }
        return j;
    }();
    return job;
}

// Whether a process of this id may still be running (one that cannot be opened is taken as running).
bool process_alive(unsigned long pid) {
    HANDLE p = OpenProcess(SYNCHRONIZE, FALSE, pid);
    if (!p) return GetLastError() == ERROR_ACCESS_DENIED;
    const bool alive = WaitForSingleObject(p, 0) == WAIT_TIMEOUT;
    CloseHandle(p);
    return alive;
}

std::vector<std::wstring> dump_args() {
    std::vector<std::wstring> a = {g.jsa.wstring(), g.java_exe.wstring(), g.shipped.wstring(), g.recorded.wstring(),
                                   L"--"};
    for (const std::string& o : g.dump_opts) a.push_back(wide(o));
    return a;
}

// Starts the dump in a process of its own, at below-normal priority, holding none of this process's
// handles (the run's log pipe among them), in dump_job: it ends with this process (an app closed, an
// install done or cancelled), never after it.
void spawn_dump() {
    std::lock_guard<std::mutex> hold(g.lock);
    if (!g.dump_owed || g.dump_started) return;
    g.dump_started = true;
    wchar_t self[MAX_PATH * 4];
    const DWORD n = GetModuleFileNameW(nullptr, self, MAX_PATH * 4);
    std::wstring cmd = quoted(std::wstring(self, n)) + L" --cds-dump";
    for (const std::wstring& a : dump_args()) cmd += L" " + quoted(a);
    STARTUPINFOW si{};
    si.cb = sizeof si;
    PROCESS_INFORMATION pi{};
    HANDLE job = dump_job();
    if (!job) {
        // Without the job the dump could outlive this process: none, rather than one nothing stops.
        std::fprintf(stderr, "[win.apk] cds: no job to start the archive's dump in (error %lu); not made now\n",
                     GetLastError());
        std::fflush(stderr);
        return;
    }
    const DWORD flags = CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS | CREATE_SUSPENDED;
    if (CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, FALSE, flags, nullptr, nullptr, &si, &pi)) {
        // In the job before it runs a line, so the java.exe it starts is in it too.
        if (!AssignProcessToJobObject(job, pi.hProcess)) {
            std::fprintf(stderr, "[win.apk] cds: the archive's dump could not join this process's job (error %lu); "
                                 "not made now\n", GetLastError());
            TerminateProcess(pi.hProcess, 1);
            CloseHandle(pi.hThread);
            CloseHandle(pi.hProcess);
            std::fflush(stderr);
            return;
        }
        ResumeThread(pi.hThread);
        std::fprintf(stderr, "[win.apk] cds: making the framework archive in the background (pid %lu)\n",
                     pi.dwProcessId);
        CloseHandle(pi.hThread);
        g.dump_process = pi.hProcess;
    } else {
        std::fprintf(stderr, "[win.apk] cds: cannot start the archive's dump (error %lu)\n", GetLastError());
    }
    std::fflush(stderr);
}

// How long an app start waits for a dump another process is making (an install's,
// cds_dump_at_install) before it goes on without the archive. The dump took ~3.5 s on a 4-core
// runner and 15 s under Wine; a start that maps the archive is worth the wait, one that waits
// for a dump stuck behind a busy machine is not.
constexpr DWORD kDumpWaitMs = 30000;
// How long an install waits, once its own work is done, for the dump it started (cds_finish_install_dump):
// the same bound as a start's. Past it the dump ends with the install, and the next one makes it.
constexpr DWORD kInstallDumpWaitMs = kDumpWaitMs;
// How long the dump's JVM may run before it is taken as stuck: ~20 times the slowest seen (Wine).
constexpr DWORD kDumpRunMs = 5 * 60 * 1000;

// When another process is dumping the archive (it holds Local\WinApk-cds-dump, run_dump), waits
// for it to finish, at most kDumpWaitMs. True when it finished in time.
bool wait_for_running_dump() {
    HANDLE one = OpenMutexW(SYNCHRONIZE | MUTEX_MODIFY_STATE, FALSE, L"Local\\WinApk-cds-dump");
    if (!one) return false;  // no dump running
    const double t0 = startup_seconds();
    std::fprintf(stderr, "[win.apk] cds: the framework archive is being made (by an install); this start waits "
                         "for it\n");
    std::fflush(stderr);
    const DWORD w = WaitForSingleObject(one, kDumpWaitMs);
    const bool done = w == WAIT_OBJECT_0 || w == WAIT_ABANDONED;
    if (done) ReleaseMutex(one);
    CloseHandle(one);
    std::fprintf(stderr, "[win.apk] cds: %s after %.1f s\n",
                 done ? "the dump ended" : "still dumping; going on without it", startup_seconds() - t0);
    return done;
}

// After the first frame, the dump waits 10 s: an app is busiest right after it opens (its own
// start-up work, the first screens), and a below-normal priority dump of ~3.5 s of four cores would
// still take memory and cache from it. It ends with the app: an app closed sooner makes none, and the
// next start or install makes it.
DWORD WINAPI dump_later(void*) {
    Sleep(10000);
    spawn_dump();
    return 0;
}

// Removes the working files of dumps and starts that were cut off (cds::leftover_pid): a merged list or a
// .part of a dump that was ended, the classes recorded by a start that never got to its dump. A file of a
// process still running (a start recording now) stays. About 300 KB each, and a close in the middle of
// each start left one more: 29 files, 8 MB, in a folder no one reads.
void drop_leftovers(const fs::path& dir) {
    std::error_code ec;
    const unsigned long self = GetCurrentProcessId();
    for (fs::directory_iterator it(dir, ec), end; !ec && it != end; it.increment(ec)) {
        const unsigned long pid = cds::leftover_pid(it->path().filename().wstring());
        if (pid && pid != self && !process_alive(pid)) remove_file(it->path());
    }
}

// Removes the files of this graphics' other keys: an archive another Win.apk or JRE made
// (cds::stale_archive_file; the other graphics' archive stays). One still mapped by a running
// app cannot go yet; a later dump retries.
void drop_stale(const fs::path& dir, const std::wstring& stem) {
    std::error_code ec;
    for (fs::directory_iterator it(dir, ec), end; !ec && it != end; it.increment(ec))
        if (cds::stale_archive_file(it->path().filename().wstring(), stem)) remove_file(it->path());
}

// The dump itself: merges the class lists, runs `java -Xshare:dump` and puts
// the archive in place whole (a temporary name, then a rename). One at a time
// per user; a second finds the archive made, or the first still at it.
int run_dump(const std::vector<std::wstring>& a) {
    // a: <jsa> <java.exe> <shipped list|""> <recorded list|""> -- <java options...>
    if (a.size() < 5 || a[4] != L"--") return 2;
    const fs::path jsa = a[0], java = a[1], shipped = a[2], recorded = a[3];
    const fs::path dir = jsa.parent_path();
    const std::wstring stem = jsa.stem().wstring();  // framework-<graphics>-<key>
    HANDLE one = CreateMutexW(nullptr, FALSE, L"Local\\WinApk-cds-dump");
    if (one) {
        const DWORD w = WaitForSingleObject(one, 0);
        if (w != WAIT_OBJECT_0 && w != WAIT_ABANDONED) return 0;  // another dump is at it
    }
    drop_leftovers(dir);  // no other dump is at work now
    std::error_code ec;
    if (fs::exists(jsa, ec)) return 0;
    const fs::path fails = fs::path(jsa).replace_extension(L".fails");
    if (read_count(fails) >= 2) return 1;

    std::vector<std::string> lists;
    if (!shipped.empty()) lists.push_back(read_file(shipped));
    if (!recorded.empty()) lists.push_back(read_file(recorded));
    const std::string merged = cds::merge_classlists(lists);
    if (merged.empty()) return 1;  // no list shipped and none recorded: nothing to archive
    const std::wstring pid = std::to_wstring(GetCurrentProcessId());
    const fs::path list = dir / (jsa.stem().wstring() + L"." + pid + L".merged.classlist");
    const fs::path part = dir / (jsa.stem().wstring() + L"." + pid + L".part");
    write_text(list, merged);
    const size_t classes = static_cast<size_t>(std::count(merged.begin(), merged.end(), '\n'));

    std::wstring cmd = quoted(java.wstring());
    for (size_t i = 5; i < a.size(); ++i) cmd += L" " + quoted(a[i]);
    cmd += L" " + quoted(L"-Xshare:dump");
    cmd += L" " + quoted(L"-XX:SharedClassListFile=" + list.wstring());
    cmd += L" " + quoted(L"-XX:SharedArchiveFile=" + part.wstring());
    const fs::path log = dir / L"dump.log";
    SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, TRUE};
    HANDLE out = CreateFileW(log.c_str(), GENERIC_WRITE, FILE_SHARE_READ, &sa, CREATE_ALWAYS, 0, nullptr);
    STARTUPINFOW si{};
    si.cb = sizeof si;
    si.dwFlags = STARTF_USESTDHANDLES;
    si.hStdOutput = si.hStdError = out;
    PROCESS_INFORMATION pi{};
    const ULONGLONG t0 = GetTickCount64();
    DWORD rc = 1;
    const char* why = nullptr;  // what went wrong outside the JVM, for dump.log
    char why_buf[96];
    if (CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
        // Bounded: a JVM stuck in its dump would hold Local\WinApk-cds-dump for good, and every later
        // start would wait kDumpWaitMs for it and never get an archive.
        if (WaitForSingleObject(pi.hProcess, kDumpRunMs) == WAIT_TIMEOUT) {
            TerminateProcess(pi.hProcess, 1);
            WaitForSingleObject(pi.hProcess, 5000);
            why = "the dump did not end in time and was stopped";
        }
        GetExitCodeProcess(pi.hProcess, &rc);
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    } else {
        std::snprintf(why_buf, sizeof why_buf, "java could not be started (error %lu)", GetLastError());
        why = why_buf;
    }
    const bool ok = rc == 0 && fs::exists(part, ec) && MoveFileExW(part.c_str(), jsa.c_str(), MOVEFILE_REPLACE_EXISTING);
    remove_file(list);
    remove_file(part);
    // The recorded list was this key's; the dump has it now.
    if (!recorded.empty() && recorded.parent_path() == dir) remove_file(recorded);
    if (ok) {
        drop_stale(dir, stem);
    } else {
        write_text(fails, std::to_string(read_count(fails) + 1));
    }
    if (out != INVALID_HANDLE_VALUE) {
        char line[320];
        DWORD n = 0;
        const int len = std::snprintf(line, sizeof line,
                                      "\n[win.apk] cds dump: %zu classes listed, exit %lu, %s in %.1f s%s%s\n", classes,
                                      rc, ok ? "archive in place" : "no archive", (GetTickCount64() - t0) / 1000.0,
                                      why ? "; " : "", why ? why : "");
        WriteFile(out, line, static_cast<DWORD>(len), &n, nullptr);
        CloseHandle(out);
    }
    return ok ? 0 : 1;
}

// A crash while the archive is in use: whatever caused it, the next start
// checks the archive whole again (VerifySharedSpaces), so a file damaged after
// it first mapped is refused then rather than crashed on at every start.
wchar_t g_ok_path[MAX_PATH * 4];
void on_crash(const char*) {
    if (g_ok_path[0]) DeleteFileW(g_ok_path);
}

}  // namespace

double startup_seconds() {
    FILETIME created, exited, kernel, user, now;
    if (!GetProcessTimes(GetCurrentProcess(), &created, &exited, &kernel, &user)) return 0;
    GetSystemTimePreciseAsFileTime(&now);
    auto ticks = [](const FILETIME& f) { return (static_cast<uint64_t>(f.dwHighDateTime) << 32) | f.dwLowDateTime; };
    return static_cast<double>(ticks(now) - ticks(created)) / 1e7;
}

void cds_apply(std::vector<std::string>* opts, const fs::path& jdk, const fs::path& lib, const fs::path& data,
               const std::wstring& app) {
    // The JRE's own archive: only when no module is patched.
    const auto baked = cds::read_baked(jdk / "lib" / "winapk-baked-patches");
    if (baked.empty()) {
        std::fprintf(stderr, "[win.apk] cds: off: the Java runtime at %s does not carry Win.apk's patch classes "
                             "(a plain JDK, not windows/scripts/bake_jre.sh's); --patch-module stays\n",
                     utf8(jdk.wstring()).c_str());
        return;
    }
    const double t0 = startup_seconds();
    std::wstring dir_w;
    g.dir = env_set(L"WINAPK_CDS_DIR", &dir_w) && !dir_w.empty() ? fs::path(dir_w) : data / "cds";
    std::error_code ec;
    fs::create_directories(g.dir, ec);
    const std::vector<std::string> blocked = cds::drop_baked_patches(opts, baked, g.dir / "patch-digests.txt");
    if (!blocked.empty()) {
        std::string mods;
        for (const std::string& m : blocked) mods += (mods.empty() ? "" : ", ") + m;
        std::fprintf(stderr, "[win.apk] cds: off: the %s patch in %s is not the one baked into the Java runtime "
                             "(rebuilt since?); its --patch-module stays, and HotSpot runs without class-data "
                             "sharing while a module is patched\n",
                     mods.c_str(), utf8(lib.wstring()).c_str());
        return;
    }
    const double digest_ms = (startup_seconds() - t0) * 1000;
    // WINAPK_CDS_RECORD_DIR: every app start's classes, by app (to make the
    // shipped list from: windows/scripts/merge_classlists.py).
    fs::path record_to;
    if (const std::wstring rd = env(L"WINAPK_CDS_RECORD_DIR"); !rd.empty() && !app.empty()) {
        fs::create_directories(rd, ec);
        record_to = fs::path(rd) / (app + L".classlist");
    }

    // The framework archive's key.
    fs::path shipped = lib / "winapk-framework.classlist";
    if (!shipped.empty() && !fs::exists(shipped, ec)) shipped.clear();
    // The framework is in the key and in the file's name: AOSP's graphics alone, or with AOSP's
    // resources or views (their jars first on the class path, which the key has too), each keep
    // an archive of their own.
    const std::string graphics = cds::graphics_of(*opts);
    std::vector<std::string> parts = {"winapk-cds-1", "graphics=" + graphics, java_version(jdk),
                                      cds::stamp(jdk / "lib" / "modules"),
                                      cds::stamp(jdk / "bin" / "server" / "classes.jsa"),
                                      utf8(shipped.wstring()), shipped.empty() ? "" : cds::stamp(shipped)};
    std::string cp;
    for (const std::string& o : *opts) {
        if (starts(o, "-Djava.class.path=")) {
            // The framework's jars: an install's own tools jar after them
            // does not matter (HotSpot accepts a longer class path).
            for (size_t b = 18; b <= o.size();) {
                const size_t e = std::min(o.find(';', b), o.size());
                const std::string jar = o.substr(b, e - b);
                if (!jar.empty() && jar.find("winapk-tools.jar") == std::string::npos) {
                    cp += (cp.empty() ? "" : ";") + jar;
                    parts.push_back(jar);
                    parts.push_back(cds::stamp(fs::u8path(jar)));
                }
                b = e + 1;
            }
        } else if (!cds::per_launch(o)) {
            parts.push_back(o);
        }
    }
    const std::string key = cds::key_of(parts);
    const std::wstring stem = L"framework-" + wide(graphics) + L"-" + wide(key);
    g.jsa = g.dir / (stem + L".jsa");
    g.ok = g.dir / (stem + L".ok");
    g.fails = g.dir / (stem + L".fails");
    g.shared = true;
    g.java_exe = jdk / "bin" / "java.exe";
    g.shipped = shipped;
    // The dump runs with this start's options, except: the class path is the
    // framework's, the collector is G1, the only one HotSpot 21 archives
    // heap objects with (interned strings, class mirrors); a Serial start
    // loads them all the same; and the heap is small: the dump allocates
    // little beyond the classes' mirrors and strings (~20 MB), and the app's
    // -Xms128m -Xmx1g made it a 200+ MB process (cds::dump_heap_options).
    g.dump_opts.clear();
    g.dump_opts.push_back("-cp");
    g.dump_opts.push_back(cp);
    for (const std::string& o : *opts) {
        if (cds::per_launch(o) || starts(o, "-Djava.class.path=")) continue;
        if (starts(o, "-XX:+Use") && o.size() > 10 && o.compare(o.size() - 2, 2, "GC") == 0) continue;
        if (starts(o, "-Xms") || starts(o, "-Xmx")) continue;
        g.dump_opts.push_back(o);
    }
    g.dump_opts.push_back("-XX:+UseG1GC");
    for (const char* o : cds::kDumpHeapOptions) g.dump_opts.push_back(o);

    if (read_count(g.fails) >= 2) {
        std::fprintf(stderr, "[win.apk] cds: the framework archive failed twice for this Win.apk and Java runtime; "
                             "not made again (delete %s to try again). The runtime's own archive is in use\n",
                     utf8(g.dir.wstring()).c_str());
        g.shared = false;
        return;
    }
    // An app's start while an install makes the archive: it is moments away, and mapping it beats
    // both a start without it and a second dump of its own after the first frame.
    if (!app.empty() && !fs::exists(g.jsa, ec)) wait_for_running_dump();
    if (fs::exists(g.jsa, ec)) {
        opts->push_back("-XX:SharedArchiveFile=" + utf8(g.jsa.wstring()));
        // Its first use checks the whole file (a CRC): a damaged file is refused
        // instead of crashed on. Once it has mapped, .ok spares the rest, until
        // a crash (on_crash).
        const bool verify = !fs::exists(g.ok, ec);
        wcsncpy(g_ok_path, g.ok.c_str(), MAX_PATH * 4 - 1);
        set_crash_hook(on_crash);
        if (verify) opts->push_back("-XX:+VerifySharedSpaces");
        g.using_archive = true;
        std::fprintf(stderr, "[win.apk] cds: framework archive %s (%.1f MB%s; patches checked in %.0f ms)\n",
                     utf8(g.jsa.wstring()).c_str(), static_cast<double>(fs::file_size(g.jsa, ec)) / 1048576,
                     verify ? ", checked whole on this first use" : "", digest_ms);
    } else if (!app.empty()) {
        g.recorded = !record_to.empty()
                         ? record_to
                         : g.dir / (stem + L"." + std::to_wstring(GetCurrentProcessId()) + L".classlist");
        opts->push_back("-XX:DumpLoadedClassList=" + utf8(g.recorded.wstring()));
        g.dump_owed = true;
        std::fprintf(stderr, "[win.apk] cds: no framework archive for this Win.apk, Java runtime and graphics (%s) "
                             "yet; this start records the classes it loads, and the archive is made in the "
                             "background after its first frame (patches checked in %.0f ms)\n",
                     graphics.c_str(), digest_ms);
        return;
    }
    if (!record_to.empty()) opts->push_back("-XX:DumpLoadedClassList=" + utf8(record_to.wstring()));
}

void cds_vm_created(JavaVM* vm, JNIEnv* env) {
    g.vm = vm;
    std::string info = "?";
    jclass sys = env->FindClass("java/lang/System");
    jmethodID get = sys ? env->GetStaticMethodID(sys, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;") : nullptr;
    auto v = get ? static_cast<jstring>(env->CallStaticObjectMethod(sys, get, env->NewStringUTF("java.vm.info")))
                 : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (v) {
        if (const char* c = env->GetStringUTFChars(v, nullptr)) {
            info = c;
            env->ReleaseStringUTFChars(v, c);
        }
    }
    // "sharing" is in java.vm.info exactly when an archive mapped.
    const bool sharing = info.find("sharing") != std::string::npos;
    std::fprintf(stderr, "[win.apk] startup: JVM created at %.3f s; class-data sharing %s (%s)\n", startup_seconds(),
                 sharing ? "ON" : "off", info.c_str());
    if (!g.using_archive) return;
    std::error_code ec;
    if (sharing) {
        if (!fs::exists(g.ok, ec)) {
            write_text(g.ok, "mapped\n");
            drop_leftovers(g.dir);  // once per archive: what starts recording beside its dump left
        }
        fs::remove(g.fails, ec);  // failures count in a row
        return;
    }
    // HotSpot said why in its [cds] lines above (a changed jar, a damaged file).
    // A new archive is made from the next start on; twice is enough.
    const int fails = read_count(g.fails) + 1;
    write_text(g.fails, std::to_string(fails));
    remove_file(g.jsa);
    remove_file(g.ok);
    std::fprintf(stderr, "[win.apk] cds: the framework archive did not map (HotSpot's [cds] lines say why); "
                         "removed it%s\n", fails >= 2 ? ", and it is not made again for this version" : ", a new one is made");
}

void cds_first_frame() {
    PROCESS_MEMORY_COUNTERS_EX m{};
    m.cb = sizeof m;
    GetProcessMemoryInfo(GetCurrentProcess(), reinterpret_cast<PROCESS_MEMORY_COUNTERS*>(&m), sizeof m);
    std::fprintf(stderr, "[win.apk] startup: first frame at %.3f s; working set %.0f MB (peak %.0f), private %.0f MB\n",
                 startup_seconds(), m.WorkingSetSize / 1048576.0, m.PeakWorkingSetSize / 1048576.0,
                 m.PrivateUsage / 1048576.0);
    std::fflush(stderr);
    if (g.dump_owed) {
        if (HANDLE t = CreateThread(nullptr, 0, dump_later, nullptr, 0, nullptr)) CloseHandle(t);
    }
}

int cds_prepare() {
    if (!g.shared) {
        std::fprintf(stderr, "[win.apk] cds: the framework archive is off for this runtime (see above)\n");
        return 1;
    }
    std::error_code ec;
    if (fs::exists(g.jsa, ec)) {
        std::fprintf(stderr, "[win.apk] cds: %s is there\n", utf8(g.jsa.wstring()).c_str());
        return 0;
    }
    std::vector<std::wstring> a = dump_args();
    a[3].clear();  // nothing recorded: the shipped list alone
    const int rc = run_dump(a);
    std::fprintf(stderr, "[win.apk] cds: %s %s (%s)\n", utf8(g.jsa.wstring()).c_str(),
                 rc == 0 ? "made" : "NOT made", utf8((g.dir / L"dump.log").wstring()).c_str());
    return rc;
}

void cds_dump_at_install() {
    std::error_code ec;
    if (!g.shared || fs::exists(g.jsa, ec) || read_count(g.fails) >= 2) return;
    std::fprintf(stderr, "[win.apk] cds: no framework archive for this Win.apk yet: made from the shipped class "
                         "list beside this install, so that the app's first start maps it\n");
    g.recorded.clear();  // nothing recorded: the shipped list alone
    g.dump_owed = true;
    spawn_dump();
}

void cds_finish_install_dump() {
    if (!g.dump_process) return;
    if (WaitForSingleObject(g.dump_process, 0) == WAIT_TIMEOUT) {
        // The launcher's install window says "Getting Win.apk ready" from this line (install_phase).
        std::fprintf(stderr, "[win.apk] cds: the framework archive is still being made (once per Win.apk version); "
                             "the install waits for it\n");
        std::fflush(stderr);
    }
    const double t0 = startup_seconds();
    const DWORD w = WaitForSingleObject(g.dump_process, kInstallDumpWaitMs);
    std::error_code ec;
    std::fprintf(stderr, "[win.apk] cds: the install's dump %s after %.1f s\n",
                 w != WAIT_OBJECT_0       ? "did not end in time and ends with the install; made next time"
                 : fs::exists(g.jsa, ec) ? "made the archive"
                                         : "ended without an archive (dump.log says why)",
                 startup_seconds() - t0);
    std::fflush(stderr);
    CloseHandle(g.dump_process);
    g.dump_process = nullptr;
}

int cds_dump_main(int argc, wchar_t** argv) {
    // argv: exe --cds-dump <args of run_dump...>
    std::vector<std::wstring> a;
    for (int i = 2; i < argc; ++i) a.push_back(argv[i]);
    return run_dump(a);
}

}  // namespace winapk::host

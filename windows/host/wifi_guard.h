// wifi_guard.h -- the watchdog that gives the PC its own Wi-Fi network back when an app that joined a
// device's network (wifi_session.h) ends without letting go: a crash, a kill from Task Manager, the
// window closed in the middle. On a phone the system drops a dead app's WifiNetworkSpecifier request
// and the phone goes back to its usual network; here the app's process cannot do that after it is
// gone, so before every join it starts Win.apk.exe wifi-guard, which waits on the app's process and,
// once it has ended, leaves the device's network for the one the PC was on (leave_after_exit). The
// app stops the watchdog once it has given the network back itself.
//
// Win.apk.exe, not winapk-runtime.exe: the library's end (end_background_work) ends the install's
// windowless processes but never Win.apk.exe, so the watchdog outlives neither the app nor its job.
// It holds no handle of the app's but the process's own (SYNCHRONIZE) and the ready event: not the
// run's log pipe, so it never keeps the run open.
//
//   Win.apk.exe wifi-guard --parent <handle> --ready <handle> --interface <{GUID}>
//                          --name <hex> [--name <hex>...] [--previous <hex>] [--up]
//
// Names are the profiles' UTF-8 in hex, so no network name is ever parsed as an argument. Pure Win32
// (no Native Wifi call), so test/wifi_connect_test.cpp starts a real watchdog over a stand-in port and
// kills its "app".
#pragma once

#include <cstdint>
#include <cstdlib>
#include <string>
#include <vector>

#include <windows.h>

#include "wifi_session.h"

namespace winapk::host::wifi {

// How long the watchdog lets a join the app started finish before it stops it (the runtime gives a
// join 30 s).
constexpr int kGuardSettleMs = 35000;
// How long a join waits for the watchdog to be watching before it goes ahead anyway.
constexpr DWORD kGuardReadyMs = 5000;

inline std::wstring hex_arg(const std::string& bytes) {
    static const wchar_t* digits = L"0123456789abcdef";
    std::wstring out;
    for (const char c : bytes) {
        out += digits[(static_cast<unsigned char>(c) >> 4) & 0xf];
        out += digits[static_cast<unsigned char>(c) & 0xf];
    }
    return out;
}

inline int hex_digit(wchar_t c) {
    if (c >= L'0' && c <= L'9') return c - L'0';
    if (c >= L'a' && c <= L'f') return c - L'a' + 10;
    if (c >= L'A' && c <= L'F') return c - L'A' + 10;
    return -1;
}

// The bytes of `hex`; false when it is not an even run of hex digits.
inline bool from_hex_arg(const std::wstring& hex, std::string* out) {
    if (hex.size() % 2) return false;
    out->clear();
    for (size_t i = 0; i < hex.size(); i += 2) {
        const int hi = hex_digit(hex[i]), lo = hex_digit(hex[i + 1]);
        if (hi < 0 || lo < 0) return false;
        out->push_back(static_cast<char>(hi << 4 | lo));
    }
    return true;
}

// What the watchdog is told, after the two handles.
struct GuardArgs {
    HANDLE parent = nullptr;
    HANDLE ready = nullptr;
    std::wstring interface_guid;  // "{...}", as StringFromGUID2 writes it
    std::vector<std::string> names;
    std::string previous;
    bool up = false;
};

inline std::wstring guard_tail(const std::wstring& interface_guid, const std::vector<std::string>& names,
                               const std::string& previous, bool up) {
    std::wstring s = L" --interface " + interface_guid;
    for (const std::string& n : names) s += L" --name " + hex_arg(n);
    if (!previous.empty()) s += L" --previous " + hex_arg(previous);
    if (up) s += L" --up";
    return s;
}

// argv after the verb (argv[0] the program, argv[1] "wifi-guard"); false on anything else.
inline bool parse_guard_args(int argc, wchar_t** argv, GuardArgs* a) {
    for (int i = 2; i < argc; ++i) {
        const std::wstring k = argv[i];
        const bool has = i + 1 < argc;
        if (k == L"--up") {
            a->up = true;
        } else if (k == L"--parent" && has) {
            a->parent = reinterpret_cast<HANDLE>(static_cast<uintptr_t>(std::wcstoull(argv[++i], nullptr, 10)));
        } else if (k == L"--ready" && has) {
            a->ready = reinterpret_cast<HANDLE>(static_cast<uintptr_t>(std::wcstoull(argv[++i], nullptr, 10)));
        } else if (k == L"--interface" && has) {
            a->interface_guid = argv[++i];
        } else if (k == L"--name" && has) {
            std::string n;
            if (!from_hex_arg(argv[++i], &n) || n.empty()) return false;
            a->names.push_back(n);
        } else if (k == L"--previous" && has) {
            if (!from_hex_arg(argv[++i], &a->previous)) return false;
        } else {
            return false;
        }
    }
    return a->parent != nullptr && !a->names.empty();
}

// Starts `exe` wifi-guard watching `watched` (a process handle; GetCurrentProcess() for the caller
// itself), `tail` from guard_tail; `out` its stdout and stderr (null: none). Waits until it watches
// (kGuardReadyMs at most). The watchdog's process handle, or null when it could not start.
inline HANDLE spawn_guard(const std::wstring& exe, const std::wstring& tail, HANDLE watched, HANDLE out = nullptr) {
    SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, TRUE};
    HANDLE parent = nullptr;
    if (!DuplicateHandle(GetCurrentProcess(), watched, GetCurrentProcess(), &parent, SYNCHRONIZE, TRUE, 0)) {
        return nullptr;
    }
    HANDLE ready = CreateEventW(&sa, TRUE, FALSE, nullptr);
    if (!ready) {
        CloseHandle(parent);
        return nullptr;
    }
    HANDLE inherit[3] = {parent, ready, out};
    const DWORD count = out ? 3 : 2;
    SIZE_T size = 0;
    InitializeProcThreadAttributeList(nullptr, 1, 0, &size);
    std::vector<unsigned char> attrs(size);
    auto* list = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(attrs.data());
    STARTUPINFOEXW si{};
    si.StartupInfo.cb = sizeof si;
    if (out) {
        si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
        si.StartupInfo.hStdOutput = si.StartupInfo.hStdError = out;
    }
    // Only these handles: never the run's log pipe, which would keep the run open after the app.
    const bool listed =
        InitializeProcThreadAttributeList(list, 1, 0, &size) &&
        UpdateProcThreadAttribute(list, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, inherit, count * sizeof(HANDLE), nullptr,
                                  nullptr);
    HANDLE process = nullptr;
    if (listed) {
        si.lpAttributeList = list;
        std::wstring cmd = L"\"" + exe + L"\" wifi-guard --parent " +
                           std::to_wstring(reinterpret_cast<uintptr_t>(parent)) + L" --ready " +
                           std::to_wstring(reinterpret_cast<uintptr_t>(ready)) + tail;
        const DWORD flags = CREATE_NO_WINDOW | EXTENDED_STARTUPINFO_PRESENT;
        PROCESS_INFORMATION pi{};
        // Out of the app's job when it allows it, so a job that ends with the app does not end the watchdog first.
        if (CreateProcessW(nullptr, &cmd[0], nullptr, nullptr, TRUE, flags | CREATE_BREAKAWAY_FROM_JOB, nullptr,
                           nullptr, &si.StartupInfo, &pi) ||
            CreateProcessW(nullptr, &cmd[0], nullptr, nullptr, TRUE, flags, nullptr, nullptr, &si.StartupInfo, &pi)) {
            CloseHandle(pi.hThread);
            process = pi.hProcess;
            const HANDLE waits[2] = {ready, process};
            if (WaitForMultipleObjects(2, waits, FALSE, kGuardReadyMs) == WAIT_OBJECT_0 + 1) {
                CloseHandle(process);  // it ended at once: no Wi-Fi API, or a bad argument
                process = nullptr;
            }
        }
        DeleteProcThreadAttributeList(list);
    }
    CloseHandle(parent);
    CloseHandle(ready);
    return process;
}

// Ends a watchdog spawn_guard started (the app gave the network back itself).
inline void stop_guard(HANDLE* guard) {
    if (!*guard) return;
    TerminateProcess(*guard, 0);
    CloseHandle(*guard);
    *guard = nullptr;
}

// The watchdog's body, once its port tracks the app's networks: says it is watching, waits for the app's
// process to end, then leaves the app's network (leave_after_exit). Exit 1 when it left one, 0 when the
// PC was not on it.
inline int run_guard(const GuardArgs& a, WlanPort& port, int settle_ms = kGuardSettleMs) {
    if (a.ready) {
        SetEvent(a.ready);
        CloseHandle(a.ready);
    }
    WaitForSingleObject(a.parent, INFINITE);
    CloseHandle(a.parent);
    return leave_after_exit(port, a.names, a.previous, settle_ms, [](int ms) { Sleep(static_cast<DWORD>(ms)); }) ? 1
                                                                                                                : 0;
}

}  // namespace winapk::host::wifi

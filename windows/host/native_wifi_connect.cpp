// native_wifi_connect.cpp -- com.macapk.loader.HostWifiConnection on Windows: the PC's Wi-Fi joined on
// an app's behalf (ConnectivityManager.requestNetwork with a WifiNetworkSpecifier, a legacy app's
// WifiManager.enableNetwork), and the way back to the network it was on (wifi_session.h).
//
// The network is joined with WlanConnect on a temporary profile (wifi_profile.h): nothing is added to
// the user's saved networks, and Windows forgets it once it is left. The outcome comes from the
// connection's notifications (wlan_port_windows.h), which also say when the app's network drops; the
// join counts once the interface has an address on it (DHCP done), as Android's onAvailable comes once
// the network is provisioned. Before every join a watchdog (wifi_guard.h, Win.apk.exe wifi-guard)
// starts waiting on this process, so the PC goes back to its network however the app ends. Asking the
// user first is the Java side's (com.macapk.loader.WifiConnections, the launcher's dialog).
//
// Windows has one connection per Wi-Fi adapter, so unlike a phone's local-only network the whole PC is
// on the device's network meanwhile: other programs lose the internet over Wi-Fi unless another adapter
// (a cable) carries it.

#include "host_natives.h"

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <iphlpapi.h>
#include <objbase.h>

#include "wifi_guard.h"
#include "wlan_port_windows.h"

namespace winapk::host {

namespace {

using wifi::Outcome;

std::string utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const jchar* c = env->GetStringChars(s, nullptr);
    std::string out =
        wifi::wlan_utf8(reinterpret_cast<const wchar_t*>(c), static_cast<size_t>(env->GetStringLength(s)));
    env->ReleaseStringChars(s, c);
    return out;
}

// "aa:bb:cc:dd:ee:ff" as six bytes; false for anything else.
bool parse_bssid(const std::string& text, unsigned char out[6]) {
    unsigned v[6];
    if (text.size() != 17 ||
        std::sscanf(text.c_str(), "%2x:%2x:%2x:%2x:%2x:%2x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6) {
        return false;
    }
    for (int i = 0; i < 6; ++i) out[i] = static_cast<unsigned char>(v[i]);
    return true;
}

std::wstring guid_text(const GUID& g) {
    wchar_t buf[64];
    const int n = StringFromGUID2(g, buf, 64);
    return n > 0 ? std::wstring(buf) : std::wstring();
}

// Whether the adapter `guid` has an address an app can use on the device's network: an IPv4 one from
// DHCP (or set by hand), not the 169.254 one Windows takes when DHCP failed, or a global IPv6 one.
bool has_address(const std::wstring& guid) {
    ULONG size = 16 * 1024;
    std::vector<unsigned char> buf;
    ULONG rc = ERROR_BUFFER_OVERFLOW;
    for (int tries = 0; tries < 3 && rc == ERROR_BUFFER_OVERFLOW; ++tries) {
        buf.resize(size);
        rc = GetAdaptersAddresses(AF_UNSPEC, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
                                  nullptr, reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buf.data()), &size);
    }
    if (rc != NO_ERROR) return false;
    for (auto* a = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buf.data()); a; a = a->Next) {
        std::wstring name;
        for (const char* c = a->AdapterName; c && *c; ++c) name += static_cast<wchar_t>(*c);
        if (_wcsicmp(name.c_str(), guid.c_str()) != 0) continue;
        if (a->OperStatus != IfOperStatusUp) return false;
        for (auto* u = a->FirstUnicastAddress; u; u = u->Next) {
            if (u->DadState != IpDadStatePreferred || !u->Address.lpSockaddr) continue;
            if (u->Address.lpSockaddr->sa_family == AF_INET) {
                const auto* in = reinterpret_cast<const sockaddr_in*>(u->Address.lpSockaddr);
                const auto* b = reinterpret_cast<const unsigned char*>(&in->sin_addr);
                if (!(b[0] == 169 && b[1] == 254)) return true;
            } else if (u->Address.lpSockaddr->sa_family == AF_INET6) {
                const auto* in6 = reinterpret_cast<const sockaddr_in6*>(u->Address.lpSockaddr);
                const unsigned char* b = in6->sin6_addr.s6_addr;
                if (!(b[0] == 0xfe && (b[1] & 0xc0) == 0x80)) return true;
            }
        }
        return false;
    }
    return false;
}

// Win.apk.exe, for the watchdog: the launcher above bin\ (runtime_main sets MACAPK_INSTALLHELPER to it).
std::wstring launcher_path() {
    wchar_t env[MAX_PATH * 4];
    const DWORD n = GetEnvironmentVariableW(L"MACAPK_INSTALLHELPER", env, MAX_PATH * 4);
    if (n > 0 && n < MAX_PATH * 4 && GetFileAttributesW(env) != INVALID_FILE_ATTRIBUTES) return env;
    wchar_t self[MAX_PATH * 4];
    const DWORD m = GetModuleFileNameW(nullptr, self, MAX_PATH * 4);
    std::wstring dir(self, m);
    for (int up = 0; up < 2; ++up) {
        const size_t slash = dir.find_last_of(L"\\/");
        if (slash == std::wstring::npos) break;
        dir.resize(slash);
        const std::wstring candidate = dir + L"\\Win.apk.exe";
        if (GetFileAttributesW(candidate.c_str()) != INVALID_FILE_ATTRIBUTES) return candidate;
    }
    return {};
}

// The port of this process's app: Windows' WLAN service, the address wait and the watchdog.
class RuntimeWlan final : public wifi::WindowsWlan {
public:
    bool wait_address(int timeout_ms) override {
        const std::wstring guid = guid_text(interface_guid());
        const auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
        for (;;) {
            if (!ours_up()) return false;  // dropped before it was provisioned
            if (has_address(guid)) return true;
            if (std::chrono::steady_clock::now() >= end) return false;
            Sleep(200);
        }
    }

    void guard(const std::vector<std::string>& names, const std::string& previous) override {
        wifi::stop_guard(&guard_);
        const std::wstring exe = launcher_path();
        if (exe.empty()) {
            std::fprintf(stderr, "[win.apk] Wi-Fi connect: no Win.apk.exe for the watchdog: should the app end "
                                 "abruptly, the PC stays on the device's network\n");
            return;
        }
        guard_ = wifi::spawn_guard(exe, wifi::guard_tail(guid_text(interface_guid()), names, previous, ours_up()),
                                   GetCurrentProcess());
        if (!guard_) {
            std::fprintf(stderr, "[win.apk] Wi-Fi connect: the watchdog did not start (%lu): should the app end "
                                 "abruptly, the PC stays on the device's network\n",
                         GetLastError());
        }
    }

    void unguard() override { wifi::stop_guard(&guard_); }

private:
    HANDLE guard_ = nullptr;
};

// One session for the process: one app, one Wi-Fi adapter.
std::mutex g_session_lock;

RuntimeWlan& port() {
    static RuntimeWlan p;
    return p;
}

void late_connected(const std::string& name);

wifi::Session& session() {
    static wifi::Session s(port());
    static std::once_flag late;
    std::call_once(late, [] { port().on_late = late_connected; });
    return s;
}

// A join that timed out and then succeeded: left again (Session::late_connected), on a thread of its own.
void late_connected(const std::string& name) {
    std::lock_guard<std::mutex> l(g_session_lock);
    session().late_connected(name);
    std::fprintf(stderr, "[win.apk] Wi-Fi connect: a join that had timed out succeeded late: left again\n");
}

jint JNICALL Wifi_connect(JNIEnv* env, jclass, jstring ssid, jstring bssid, jint security, jstring passphrase,
                          jboolean hidden, jint timeout_ms) {
    wifi::Network n;
    n.ssid = utf8(env, ssid);
    n.security = static_cast<wifi::Security>(security);
    n.passphrase = utf8(env, passphrase);
    n.hidden = hidden == JNI_TRUE;
    unsigned char mac[6];
    const bool filtered = parse_bssid(utf8(env, bssid), mac);
    std::lock_guard<std::mutex> l(g_session_lock);
    const Outcome o = session().connect(n, filtered ? mac : nullptr, timeout_ms);
    std::fprintf(stderr, "[win.apk] Wi-Fi connect: \"%s\" -> %d (the network before: %s)\n", n.ssid.c_str(),
                 static_cast<int>(o), session().previous().empty() ? "none or not known" : "a saved profile");
    return static_cast<jint>(o);
}

jboolean JNICALL Wifi_restore(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> l(g_session_lock);
    return session().restore() ? JNI_TRUE : JNI_FALSE;
}

jint JNICALL Wifi_waitLost(JNIEnv*, jclass, jint timeout_ms) {
    {
        std::lock_guard<std::mutex> l(g_session_lock);
        if (!session().owns()) return -1;
    }
    return port().wait_lost(timeout_ms) ? 1 : 0;
}

constexpr const char* kCls = "com.macapk.loader.HostWifiConnection";

const HostMethod kMethods[] = {
    WINAPK_HOST_NATIVE(kCls, "nativeConnect", "(Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;ZI)I",
                       Wifi_connect),
    WINAPK_HOST_NATIVE(kCls, "nativeRestore", "()Z", Wifi_restore),
    WINAPK_HOST_NATIVE(kCls, "nativeWaitLost", "(I)I", Wifi_waitLost),
};

}  // namespace

HostMethods native_wifi_connect_methods() { return {kMethods, sizeof(kMethods) / sizeof(kMethods[0])}; }

}  // namespace winapk::host

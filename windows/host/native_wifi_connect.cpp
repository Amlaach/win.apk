// native_wifi_connect.cpp -- com.macapk.loader.HostWifiConnection on Windows: the PC's Wi-Fi joined on
// an app's behalf (ConnectivityManager.requestNetwork with a WifiNetworkSpecifier, a legacy app's
// WifiManager.enableNetwork), and the way back to the network it was on (wifi_session.h).
//
// The network is joined with WlanConnect on a temporary profile (wifi_profile.h): nothing is added to
// the user's saved networks, and Windows forgets it once it is left. The outcome comes from the
// connection's notifications on a client handle of this file's own (WlanRegisterNotification keeps one
// callback per handle; native_radios.cpp's handle carries WifiManager's broadcasts), which also say when
// the app's network drops. Asking the user first is the Java side's (com.macapk.loader.WifiConnections,
// the launcher's dialog).
//
// Windows has one connection per Wi-Fi adapter, so unlike a phone's local-only network the whole PC is
// on the device's network meanwhile: other programs lose the internet over Wi-Fi unless another adapter
// (a cable) carries it.

#include "host_natives.h"

#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>

#include <windows.h>
#include <wlanapi.h>

#include "wifi_session.h"
#include "wlan_interface.h"

namespace winapk::host {

namespace {

using wifi::Advertised;
using wifi::Current;
using wifi::Outcome;

std::wstring wide(const std::string& s) {
    if (s.empty()) return {};
    const int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring w(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), &w[0], n);
    return w;
}

std::string utf8(const wchar_t* w, size_t len) {
    if (!len) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w, static_cast<int>(len), nullptr, 0, nullptr, nullptr);
    std::string s(static_cast<size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, static_cast<int>(len), &s[0], n, nullptr, nullptr);
    return s;
}

std::string utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const jchar* c = env->GetStringChars(s, nullptr);
    std::string out = utf8(reinterpret_cast<const wchar_t*>(c), static_cast<size_t>(env->GetStringLength(s)));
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

// The Native Wifi API as wifi::Session needs it.
class WindowsWlan final : public wifi::WlanPort {
public:
    WindowsWlan() {
        DWORD version = 0;
        if (WlanOpenHandle(2, nullptr, &version, &handle_) != ERROR_SUCCESS) {
            handle_ = nullptr;
            return;
        }
        DWORD previous = 0;
        if (WlanRegisterNotification(handle_, WLAN_NOTIFICATION_SOURCE_ACM, TRUE, on_notification, this, nullptr,
                                     &previous) != ERROR_SUCCESS) {
            std::fprintf(stderr, "[win.apk] Wi-Fi connect: no connection notifications (%lu)\n", GetLastError());
        }
    }

    bool has_interface() override {
        WLAN_INTERFACE_STATE state;
        return wifi_interface(handle_, &guid_, &state);
    }

    Current current() override {
        Current c;
        WLAN_INTERFACE_STATE state;
        if (!wifi_interface(handle_, &guid_, &state)) return c;
        if (state != wlan_interface_state_connected) {
            c.known = true;
            return c;
        }
        DWORD size = 0;
        PWLAN_CONNECTION_ATTRIBUTES conn = nullptr;
        if (WlanQueryInterface(handle_, &guid_, wlan_intf_opcode_current_connection, nullptr, &size,
                               reinterpret_cast<void**>(&conn), nullptr) != ERROR_SUCCESS ||
            !conn) {
            return c;  // withheld (no location access): not known
        }
        c.known = true;
        c.connected = conn->isState == wlan_interface_state_connected;
        c.temporary = conn->wlanConnectionMode == wlan_connection_mode_temporary_profile;
        c.profile = utf8(conn->strProfileName, wcsnlen(conn->strProfileName, WLAN_MAX_NAME_LENGTH));
        WlanFreeMemory(conn);
        return c;
    }

    Advertised advertised(const std::string& ssid) override {
        Advertised a;
        PWLAN_AVAILABLE_NETWORK_LIST nets = nullptr;
        if (WlanGetAvailableNetworkList(handle_, &guid_, 0, nullptr, &nets) != ERROR_SUCCESS || !nets) return a;
        for (DWORD i = 0; i < nets->dwNumberOfItems; ++i) {
            const WLAN_AVAILABLE_NETWORK& n = nets->Network[i];
            if (n.dot11BssType == dot11_BSS_type_infrastructure && ssid_text(n.dot11Ssid) == ssid) {
                a = {true, static_cast<int>(n.dot11DefaultAuthAlgorithm), static_cast<int>(n.dot11DefaultCipherAlgorithm)};
                break;
            }
        }
        WlanFreeMemory(nets);
        return a;
    }

    Outcome connect_temporary(const std::string& xml, const std::string& name, const unsigned char* bssid, bool hidden,
                              int timeout_ms) override {
        const std::wstring profile = wide(xml);
        {
            std::lock_guard<std::mutex> l(lock_);
            pending_name_ = wide(name);
            pending_ = true;
            succeeded_ = false;
            ours_ = false;
        }
        // The BSSID filter: one entry (windot11.h's DOT11_BSSID_LIST, NDIS_OBJECT_TYPE_DEFAULT revision 1).
        DOT11_BSSID_LIST bssids{};
        bssids.Header.Type = NDIS_OBJECT_TYPE_DEFAULT;
        bssids.Header.Revision = DOT11_BSSID_LIST_REVISION_1;
        bssids.Header.Size = sizeof(bssids);
        bssids.uNumOfEntries = bssids.uTotalNumOfEntries = 1;
        if (bssid) std::memcpy(bssids.BSSIDs[0], bssid, 6);
        WLAN_CONNECTION_PARAMETERS p{};
        p.wlanConnectionMode = wlan_connection_mode_temporary_profile;
        p.strProfile = profile.c_str();
        p.pDesiredBssidList = bssid ? &bssids : nullptr;
        p.dot11BssType = dot11_BSS_type_infrastructure;
        p.dwFlags = hidden ? WLAN_CONNECTION_HIDDEN_NETWORK : 0;
        const DWORD rc = WlanConnect(handle_, &guid_, &p, nullptr);
        if (rc != ERROR_SUCCESS) {
            std::fprintf(stderr, "[win.apk] Wi-Fi connect: WlanConnect refused the network (%lu)\n", rc);
            std::lock_guard<std::mutex> l(lock_);
            pending_ = false;
            return Outcome::kRefused;
        }
        std::unique_lock<std::mutex> l(lock_);
        if (!changed_.wait_for(l, std::chrono::milliseconds(timeout_ms), [this] { return !pending_; })) {
            pending_ = false;
            return Outcome::kTimedOut;
        }
        ours_ = succeeded_;
        return succeeded_ ? Outcome::kConnected : Outcome::kFailed;
    }

    bool ours_up() override {
        std::lock_guard<std::mutex> l(lock_);
        return ours_;
    }

    bool wait_lost(int timeout_ms) override {
        std::unique_lock<std::mutex> l(lock_);
        return changed_.wait_for(l, std::chrono::milliseconds(timeout_ms), [this] { return !ours_; });
    }

    bool connect_saved(const std::string& name) override {
        const std::wstring profile = wide(name);
        WLAN_CONNECTION_PARAMETERS p{};
        p.wlanConnectionMode = wlan_connection_mode_profile;
        p.strProfile = profile.c_str();
        p.dot11BssType = dot11_BSS_type_any;
        return WlanConnect(handle_, &guid_, &p, nullptr) == ERROR_SUCCESS;
    }

    bool disconnect() override { return WlanDisconnect(handle_, &guid_, nullptr) == ERROR_SUCCESS; }

private:
    static void CALLBACK on_notification(PWLAN_NOTIFICATION_DATA data, PVOID context) {
        static_cast<WindowsWlan*>(context)->notified(data);
    }

    // The connection's outcome, and its end, for the profile connect_temporary named.
    void notified(PWLAN_NOTIFICATION_DATA data) {
        if (data->NotificationSource != WLAN_NOTIFICATION_SOURCE_ACM || !data->pData ||
            data->dwDataSize < sizeof(WLAN_CONNECTION_NOTIFICATION_DATA)) {
            return;
        }
        const auto* c = static_cast<const WLAN_CONNECTION_NOTIFICATION_DATA*>(data->pData);
        std::lock_guard<std::mutex> l(lock_);
        if (pending_name_.empty() || pending_name_ != c->strProfileName) return;
        switch (data->NotificationCode) {
        case wlan_notification_acm_connection_complete:
            if (!pending_) return;
            pending_ = false;
            succeeded_ = c->wlanReasonCode == WLAN_REASON_CODE_SUCCESS;
            break;
        case wlan_notification_acm_connection_attempt_fail:
            if (!pending_) return;
            pending_ = false;
            succeeded_ = false;
            break;
        case wlan_notification_acm_disconnected:
            ours_ = false;
            break;
        default: return;
        }
        changed_.notify_all();
    }

    HANDLE handle_ = nullptr;
    GUID guid_{};
    std::mutex lock_;
    std::condition_variable changed_;
    std::wstring pending_name_;
    bool pending_ = false;    // a WlanConnect waits for its outcome
    bool succeeded_ = false;
    bool ours_ = false;       // the app's network is up
};

// One session for the process: one app, one Wi-Fi adapter.
std::mutex g_session_lock;

WindowsWlan& port() {
    static WindowsWlan p;
    return p;
}

wifi::Session& session() {
    static wifi::Session s(port());
    return s;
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

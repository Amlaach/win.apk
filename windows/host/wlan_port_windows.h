// wlan_port_windows.h -- Windows' Native Wifi API as wifi_session.h's WlanPort needs it, for
// native_wifi_connect.cpp (the app's joins, in winapk-runtime) and for the watchdog that gives the
// network back when the app's process ends (wifi_guard.h, in Win.apk.exe wifi-guard).
//
// wlanapi.dll is loaded when first needed, not imported: Win.apk.exe must start on a Windows without
// the WLAN service's library (a Server without the Wireless LAN feature), where this port then has no
// interface. The connection's notifications come on a client handle of this port's own
// (WlanRegisterNotification keeps one callback per handle; native_radios.cpp's handle carries
// WifiManager's broadcasts).
//
// What wifi_session.h leaves to its user (the address wait, the watchdog, the late join's report) is
// for a subclass; see native_wifi_connect.cpp and the launcher's wifi_guard_main.
#pragma once

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <windows.h>
#include <wlanapi.h>

#include "wifi_session.h"

namespace winapk::host::wifi {

// The Native Wifi functions this port calls, from wlanapi.dll; null when it is not there.
struct WlanApi {
    decltype(&::WlanOpenHandle) open;
    decltype(&::WlanCloseHandle) close;
    decltype(&::WlanRegisterNotification) register_notification;
    decltype(&::WlanEnumInterfaces) enum_interfaces;
    decltype(&::WlanQueryInterface) query_interface;
    decltype(&::WlanGetAvailableNetworkList) available_networks;
    decltype(&::WlanConnect) connect;
    decltype(&::WlanDisconnect) disconnect;
    decltype(&::WlanFreeMemory) free_memory;
};

// A function of `m` as type T (by way of void*, as the launcher casts GetProcAddress elsewhere).
template <typename T>
T wlan_proc(HMODULE m, const char* name) {
    return reinterpret_cast<T>(reinterpret_cast<void*>(GetProcAddress(m, name)));
}

inline const WlanApi* wlan_api() {
    static const WlanApi* api = []() -> const WlanApi* {
        HMODULE m = LoadLibraryExW(L"wlanapi.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
        if (!m) return nullptr;
        static WlanApi a;
        a.open = wlan_proc<decltype(a.open)>(m, "WlanOpenHandle");
        a.close = wlan_proc<decltype(a.close)>(m, "WlanCloseHandle");
        a.register_notification =
            wlan_proc<decltype(a.register_notification)>(m, "WlanRegisterNotification");
        a.enum_interfaces = wlan_proc<decltype(a.enum_interfaces)>(m, "WlanEnumInterfaces");
        a.query_interface = wlan_proc<decltype(a.query_interface)>(m, "WlanQueryInterface");
        a.available_networks =
            wlan_proc<decltype(a.available_networks)>(m, "WlanGetAvailableNetworkList");
        a.connect = wlan_proc<decltype(a.connect)>(m, "WlanConnect");
        a.disconnect = wlan_proc<decltype(a.disconnect)>(m, "WlanDisconnect");
        a.free_memory = wlan_proc<decltype(a.free_memory)>(m, "WlanFreeMemory");
        if (!a.open || !a.close || !a.register_notification || !a.enum_interfaces || !a.query_interface ||
            !a.available_networks || !a.connect || !a.disconnect || !a.free_memory) {
            return nullptr;
        }
        return &a;
    }();
    return api;
}

inline std::wstring wlan_wide(const std::string& s) {
    if (s.empty()) return {};
    const int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring w(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), &w[0], n);
    return w;
}

inline std::string wlan_utf8(const wchar_t* w, size_t len) {
    if (!len) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w, static_cast<int>(len), nullptr, 0, nullptr, nullptr);
    std::string s(static_cast<size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, static_cast<int>(len), &s[0], n, nullptr, nullptr);
    return s;
}

class WindowsWlan : public WlanPort {
public:
    WindowsWlan() : api_(wlan_api()) {
        if (!api_) return;
        DWORD version = 0;
        if (api_->open(2, nullptr, &version, &handle_) != ERROR_SUCCESS) {
            handle_ = nullptr;
            return;
        }
        DWORD previous = 0;
        if (api_->register_notification(handle_, WLAN_NOTIFICATION_SOURCE_ACM, TRUE, on_notification, this, nullptr,
                                        &previous) != ERROR_SUCCESS) {
            std::fprintf(stderr, "[win.apk] Wi-Fi connect: no connection notifications (%lu)\n", GetLastError());
        }
    }

    // The handle is never closed: the port lives as long as its process, and WlanCloseHandle from a
    // static destructor at exit could wait on a callback blocked on a lock a killed thread held.
    WindowsWlan(const WindowsWlan&) = delete;
    WindowsWlan& operator=(const WindowsWlan&) = delete;

    // The interface to use from now on (the watchdog's: the one the app's join used).
    void use_interface(const GUID& g) {
        std::lock_guard<std::mutex> l(lock_);
        guid_ = g;
        chosen_ = true;
    }

    GUID interface_guid() {
        std::lock_guard<std::mutex> l(lock_);
        return guid_;
    }

    // The temporary profiles whose notifications say whether the app's network is up, and whether it is
    // now (the watchdog's start: the runtime knows).
    void track(const std::vector<std::string>& names, bool up) {
        std::lock_guard<std::mutex> l(lock_);
        tracked_.clear();
        for (const std::string& n : names) tracked_.push_back(wlan_wide(n));
        ours_ = up;
    }

    // The interface apps mean by "the Wi-Fi": the first connected one, else the first one; kept once a
    // join has chosen it, so the way back is on the same adapter.
    bool has_interface() override {
        if (!handle_) return false;
        {
            std::lock_guard<std::mutex> l(lock_);
            if (chosen_) return true;
        }
        PWLAN_INTERFACE_INFO_LIST list = nullptr;
        if (api_->enum_interfaces(handle_, nullptr, &list) != ERROR_SUCCESS || !list) return false;
        bool found = false;
        GUID g{};
        for (DWORD i = 0; i < list->dwNumberOfItems; ++i) {
            const WLAN_INTERFACE_INFO& info = list->InterfaceInfo[i];
            if (!found || info.isState == wlan_interface_state_connected) {
                g = info.InterfaceGuid;
                found = true;
                if (info.isState == wlan_interface_state_connected) break;
            }
        }
        api_->free_memory(list);
        if (found) {
            std::lock_guard<std::mutex> l(lock_);
            guid_ = g;
        }
        return found;
    }

    Current current() override {
        Current c;
        if (!handle_) return c;
        const GUID g = interface_guid();
        DWORD size = 0;
        WLAN_INTERFACE_STATE* state = nullptr;
        if (api_->query_interface(handle_, &g, wlan_intf_opcode_interface_state, nullptr, &size,
                                  reinterpret_cast<void**>(&state), nullptr) != ERROR_SUCCESS ||
            !state) {
            return c;
        }
        const WLAN_INTERFACE_STATE s = *state;
        api_->free_memory(state);
        if (s != wlan_interface_state_connected) {
            c.known = true;
            c.connecting = s == wlan_interface_state_associating || s == wlan_interface_state_discovering ||
                           s == wlan_interface_state_authenticating;
            return c;
        }
        PWLAN_CONNECTION_ATTRIBUTES conn = nullptr;
        if (api_->query_interface(handle_, &g, wlan_intf_opcode_current_connection, nullptr, &size,
                                  reinterpret_cast<void**>(&conn), nullptr) != ERROR_SUCCESS ||
            !conn) {
            return c;  // withheld (no location access): not known
        }
        c.known = true;
        c.connected = conn->isState == wlan_interface_state_connected;
        c.temporary = conn->wlanConnectionMode == wlan_connection_mode_temporary_profile;
        c.profile = wlan_utf8(conn->strProfileName, wcsnlen(conn->strProfileName, WLAN_MAX_NAME_LENGTH));
        api_->free_memory(conn);
        return c;
    }

    Advertised advertised(const std::string& ssid) override {
        Advertised a;
        if (!handle_) return a;
        const GUID g = interface_guid();
        PWLAN_AVAILABLE_NETWORK_LIST nets = nullptr;
        if (api_->available_networks(handle_, &g, 0, nullptr, &nets) != ERROR_SUCCESS || !nets) return a;
        for (DWORD i = 0; i < nets->dwNumberOfItems; ++i) {
            const WLAN_AVAILABLE_NETWORK& n = nets->Network[i];
            const std::string text(reinterpret_cast<const char*>(n.dot11Ssid.ucSSID),
                                   std::min<ULONG>(n.dot11Ssid.uSSIDLength, DOT11_SSID_MAX_LENGTH));
            if (n.dot11BssType == dot11_BSS_type_infrastructure && text == ssid) {
                a = {true, static_cast<int>(n.dot11DefaultAuthAlgorithm),
                     static_cast<int>(n.dot11DefaultCipherAlgorithm)};
                break;
            }
        }
        api_->free_memory(nets);
        return a;
    }

    Outcome connect_temporary(const std::string& xml, const std::string& name, const unsigned char* bssid, bool hidden,
                              int timeout_ms) override {
        if (!handle_) return Outcome::kNoAdapter;
        const std::wstring profile = wlan_wide(xml);
        {
            std::lock_guard<std::mutex> l(lock_);
            tracked_.assign(1, wlan_wide(name));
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
        const GUID g = interface_guid();
        const DWORD rc = api_->connect(handle_, &g, &p, nullptr);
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
        // ours_ is the notifications' alone (notified), so a drop right after the join is not lost.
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
        if (!handle_) return false;
        const std::wstring profile = wlan_wide(name);
        WLAN_CONNECTION_PARAMETERS p{};
        p.wlanConnectionMode = wlan_connection_mode_profile;
        p.strProfile = profile.c_str();
        p.dot11BssType = dot11_BSS_type_any;
        const GUID g = interface_guid();
        return api_->connect(handle_, &g, &p, nullptr) == ERROR_SUCCESS;
    }

    bool disconnect() override {
        if (!handle_) return false;
        const GUID g = interface_guid();
        return api_->disconnect(handle_, &g, nullptr) == ERROR_SUCCESS;
    }

    void watch_late(const std::string& name) override {
        std::lock_guard<std::mutex> l(lock_);
        late_ = wlan_wide(name);
    }

    // Called on a thread of its own when a join watch_late named succeeds after all.
    std::function<void(const std::string&)> on_late;

private:
    static void CALLBACK on_notification(PWLAN_NOTIFICATION_DATA data, PVOID context) {
        static_cast<WindowsWlan*>(context)->notified(data);
    }

    bool tracked(const wchar_t* name) const {
        for (const std::wstring& t : tracked_)
            if (t == name) return true;
        return false;
    }

    // The connection's outcome, and its end, for the profiles tracked.
    void notified(PWLAN_NOTIFICATION_DATA data) {
        if (data->NotificationSource != WLAN_NOTIFICATION_SOURCE_ACM || !data->pData ||
            data->dwDataSize < sizeof(WLAN_CONNECTION_NOTIFICATION_DATA)) {
            return;
        }
        const auto* c = static_cast<const WLAN_CONNECTION_NOTIFICATION_DATA*>(data->pData);
        std::wstring late;
        {
            std::lock_guard<std::mutex> l(lock_);
            const bool ok = c->wlanReasonCode == WLAN_REASON_CODE_SUCCESS;
            switch (data->NotificationCode) {
            case wlan_notification_acm_connection_complete:
                if (!late_.empty() && late_ == c->strProfileName && ok) {
                    late = late_;
                    late_.clear();
                    ours_ = true;
                    break;
                }
                if (!tracked(c->strProfileName)) return;
                if (pending_) {
                    pending_ = false;
                    succeeded_ = ok;
                }
                if (ok) ours_ = true;
                break;
            case wlan_notification_acm_connection_attempt_fail:
                if (!tracked(c->strProfileName) || !pending_) return;
                pending_ = false;
                succeeded_ = false;
                break;
            case wlan_notification_acm_disconnected:
                if (!tracked(c->strProfileName)) return;
                ours_ = false;
                break;
            default: return;
            }
        }
        changed_.notify_all();
        // Not from Windows' callback: what it does calls into the WLAN service again.
        if (!late.empty() && on_late) {
            const std::string name = wlan_utf8(late.data(), late.size());
            std::function<void(const std::string&)> report = on_late;
            std::thread([report, name] { report(name); }).detach();
        }
    }

    const WlanApi* api_;
    HANDLE handle_ = nullptr;
    std::mutex lock_;
    std::condition_variable changed_;
    GUID guid_{};
    bool chosen_ = false;
    std::vector<std::wstring> tracked_;
    std::wstring late_;
    bool pending_ = false;  // a WlanConnect waits for its outcome
    bool succeeded_ = false;
    bool ours_ = false;     // the app's network is up
};

}  // namespace winapk::host::wifi

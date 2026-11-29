// wlan_interface.h -- what native_radios.cpp (the Wi-Fi's state, connection and scans) and
// native_wifi_connect.cpp (joining a network for an app) both ask of the Native Wifi API: which
// interface apps mean by "the Wi-Fi", and an SSID's bytes as a string.
#pragma once

#include <algorithm>
#include <string>

#include <windows.h>
#include <wlanapi.h>

namespace winapk::host {

// The interface apps mean by "the Wi-Fi": the first connected one, else the first one. False when the
// PC has no Wi-Fi adapter.
inline bool wifi_interface(HANDLE wlan, GUID* guid, WLAN_INTERFACE_STATE* state) {
    PWLAN_INTERFACE_INFO_LIST list = nullptr;
    if (!wlan || WlanEnumInterfaces(wlan, nullptr, &list) != ERROR_SUCCESS) return false;
    bool found = false;
    for (DWORD i = 0; i < list->dwNumberOfItems; ++i) {
        const WLAN_INTERFACE_INFO& info = list->InterfaceInfo[i];
        if (!found || info.isState == wlan_interface_state_connected) {
            *guid = info.InterfaceGuid;
            *state = info.isState;
            found = true;
            if (info.isState == wlan_interface_state_connected) break;
        }
    }
    WlanFreeMemory(list);
    return found;
}

inline std::string ssid_text(const DOT11_SSID& s) {
    return std::string(reinterpret_cast<const char*>(s.ucSSID), std::min<ULONG>(s.uSSIDLength, DOT11_SSID_MAX_LENGTH));
}

}  // namespace winapk::host

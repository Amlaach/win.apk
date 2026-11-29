// native_radios.cpp -- com.macapk.loader.HostRadios on Windows: the PC's Wi-Fi
// (Native Wifi API, wlanapi) and Bluetooth (bluetoothapis) for WifiManager and
// BluetoothAdapter.
//
// Only what Windows reports is passed on. Since Windows 11 24H2 a desktop
// program gets SSIDs, BSSIDs and scan results only with location access on
// (Settings > Privacy > Location), which is the same rule Android applies
// (ACCESS_FINE_LOCATION); without it the calls fail and the app sees what an
// Android app without that permission sees: "<unknown ssid>" and no networks.
//
// The Wi-Fi interface's DHCP configuration comes from the IP helper
// (GetAdaptersAddresses), and the Wi-Fi notifications (connected, scan
// done, signal, radio) from WlanRegisterNotification, queued for a Java
// thread that turns them into WifiManager's broadcasts. Joining a network for
// an app (WifiNetworkSpecifier, enableNetwork) is native_wifi_connect.cpp's.
//
// The same IP helper answers ConnectivityManager: which adapter carries the
// default route (wired, Wi-Fi, mobile broadband, a tunnel), its addresses,
// gateway, DNS servers and MTU (Radio_defaultNetwork), and whether Windows
// counts the connection as metered (Radio_networkMetered: the Network List
// Manager's cost, which Settings > Network > "Metered connection" sets; what
// Android's NET_CAPABILITY_NOT_METERED and a JobScheduler job's unmetered
// constraint read).
//
// com.macapk.loader.HostPower is here too, for the same callers' other
// question: whether the PC runs on mains power, and its battery's charge
// (GetSystemPowerStatus), for JobScheduler's charging and battery-not-low
// constraints and BatteryManager.
//
// Bluetooth here is the classic (BR/EDR) API: the radio, whether it is on,
// and the paired devices. Talking to devices (RFCOMM, LE scans, GATT) is
// native_bluetooth.cpp's.

#include "host_natives.h"

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <bluetoothapis.h>
#include <inspectable.h>
#include <iphlpapi.h>
#include <netlistmgr.h>
#include <wlanapi.h>

#include "wlan_interface.h"

namespace winapk::host {

namespace {

// WifiManager.WIFI_STATE_*.
constexpr jint kWifiDisabled = 1, kWifiEnabled = 3;

std::string utf8(const wchar_t* w) {
    if (!w || !*w) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 1) return {};
    std::string s(static_cast<size_t>(n - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, -1, &s[0], n, nullptr, nullptr);
    return s;
}

jobjectArray to_java(JNIEnv* env, const std::vector<std::string>& v) {
    jclass string_class = env->FindClass("java/lang/String");
    if (!string_class) return nullptr;
    jobjectArray a = env->NewObjectArray(static_cast<jsize>(v.size()), string_class, nullptr);
    for (size_t i = 0; a && i < v.size(); ++i) {
        jstring s = env->NewStringUTF(v[i].c_str());
        env->SetObjectArrayElement(a, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    env->DeleteLocalRef(string_class);
    return a;
}

// ---- Wi-Fi ------------------------------------------------------------------

// One client handle for the process: opening one per call costs a service
// round trip, and the handle is safe to share between threads.
HANDLE wlan() {
    static HANDLE handle = [] {
        DWORD version = 0;
        HANDLE h = nullptr;
        return WlanOpenHandle(2, nullptr, &version, &h) == ERROR_SUCCESS ? h : nullptr;
    }();
    return handle;
}

// The Wi-Fi interface (wlan_interface.h) on the process's client handle.
bool wifi_interface(GUID* guid, WLAN_INTERFACE_STATE* state) {
    return winapk::host::wifi_interface(wlan(), guid, state);
}

std::string mac_text(const unsigned char* b) {
    char out[18];
    std::snprintf(out, sizeof(out), "%02x:%02x:%02x:%02x:%02x:%02x", b[0], b[1], b[2], b[3], b[4], b[5]);
    return out;
}

// Android's capability string for a network's security, as wpa_supplicant
// formats it ("[WPA2-PSK-CCMP][ESS]"); apps test it with contains("WPA") etc.
std::string capabilities(const WLAN_AVAILABLE_NETWORK* n) {
    std::string caps;
    if (n && n->bSecurityEnabled) {
        const char* cipher = n->dot11DefaultCipherAlgorithm == DOT11_CIPHER_ALGO_TKIP ? "TKIP" : "CCMP";
        switch (static_cast<int>(n->dot11DefaultAuthAlgorithm)) {
        case DOT11_AUTH_ALGO_RSNA_PSK: caps = std::string("[WPA2-PSK-") + cipher + "]"; break;
        case DOT11_AUTH_ALGO_RSNA: caps = std::string("[WPA2-EAP-") + cipher + "]"; break;
        case DOT11_AUTH_ALGO_WPA_PSK: caps = std::string("[WPA-PSK-") + cipher + "]"; break;
        case DOT11_AUTH_ALGO_WPA: caps = std::string("[WPA-EAP-") + cipher + "]"; break;
        case 9:  // DOT11_AUTH_ALGO_WPA3_SAE, newer than some SDK headers
            caps = std::string("[RSN-SAE-") + cipher + "]";
            break;
        case 10:  // DOT11_AUTH_ALGO_OWE: Enhanced Open, which a WifiNetworkSpecifier asks for by name
            caps = std::string("[RSN-OWE-") + cipher + "]";
            break;
        case 8:  // DOT11_AUTH_ALGO_WPA3 (enterprise)
            caps = std::string("[RSN-EAP-SUITE-B-192-") + cipher + "]";
            break;
        default: caps = "[WEP]"; break;
        }
    }
    return caps + "[ESS]";
}

jint JNICALL Radio_wifiState(JNIEnv*, jclass) {
    GUID guid;
    WLAN_INTERFACE_STATE state;
    if (!wifi_interface(&guid, &state)) return -1;
    // The radio switch (airplane mode, the Wi-Fi toggle) turns the PHYs off;
    // the interface itself stays listed.
    DWORD size = 0;
    PWLAN_RADIO_STATE radio = nullptr;
    jint result = kWifiEnabled;
    if (WlanQueryInterface(wlan(), &guid, wlan_intf_opcode_radio_state, nullptr, &size,
                           reinterpret_cast<void**>(&radio), nullptr) == ERROR_SUCCESS &&
        radio) {
        bool on = false;
        for (DWORD i = 0; i < radio->dwNumberOfPhys; ++i) {
            const WLAN_PHY_RADIO_STATE& p = radio->PhyRadioState[i];
            on = on || (p.dot11SoftwareRadioState == dot11_radio_state_on &&
                        p.dot11HardwareRadioState == dot11_radio_state_on);
        }
        if (!on) result = kWifiDisabled;
        WlanFreeMemory(radio);
    }
    return result;
}

// {ssid, bssid, rssi, frequency, link Mbps}; ssid and bssid are empty when
// Windows withholds them (no location access).
jobjectArray JNICALL Radio_wifiConnection(JNIEnv* env, jclass) {
    GUID guid;
    WLAN_INTERFACE_STATE state;
    if (!wifi_interface(&guid, &state) || state != wlan_interface_state_connected) return nullptr;
    std::vector<std::string> out = {"", "", "", "", ""};
    DWORD size = 0;
    PWLAN_CONNECTION_ATTRIBUTES conn = nullptr;
    if (WlanQueryInterface(wlan(), &guid, wlan_intf_opcode_current_connection, nullptr, &size,
                           reinterpret_cast<void**>(&conn), nullptr) == ERROR_SUCCESS &&
        conn) {
        const WLAN_ASSOCIATION_ATTRIBUTES& a = conn->wlanAssociationAttributes;
        out[0] = ssid_text(a.dot11Ssid);
        out[1] = mac_text(a.dot11Bssid);
        // Signal quality 0..100 is linear in dBm between -100 and -50 (the
        // wlanapi documentation's own mapping).
        out[2] = std::to_string(static_cast<int>(a.wlanSignalQuality) / 2 - 100);
        out[4] = std::to_string(a.ulRxRate / 1000);
        // The frequency is only in the BSS list: the entry of this BSSID.
        PWLAN_BSS_LIST bss = nullptr;
        DOT11_SSID ssid = a.dot11Ssid;  // the API takes it non-const
        if (WlanGetNetworkBssList(wlan(), &guid, &ssid, a.dot11BssType, TRUE, nullptr, &bss) ==
                ERROR_SUCCESS &&
            bss) {
            for (DWORD i = 0; i < bss->dwNumberOfItems; ++i) {
                const WLAN_BSS_ENTRY& e = bss->wlanBssEntries[i];
                if (memcmp(e.dot11Bssid, a.dot11Bssid, sizeof(DOT11_MAC_ADDRESS)) == 0) {
                    out[2] = std::to_string(e.lRssi);
                    out[3] = std::to_string(e.ulChCenterFrequency / 1000);
                    break;
                }
            }
            WlanFreeMemory(bss);
        }
        WlanFreeMemory(conn);
    }
    return to_java(env, out);
}

jobjectArray JNICALL Radio_wifiScanResults(JNIEnv* env, jclass) {
    GUID guid;
    WLAN_INTERFACE_STATE state;
    if (!wifi_interface(&guid, &state)) return nullptr;
    PWLAN_BSS_LIST bss = nullptr;
    if (WlanGetNetworkBssList(wlan(), &guid, nullptr, dot11_BSS_type_any, FALSE, nullptr, &bss) != ERROR_SUCCESS ||
        !bss) {
        return nullptr;
    }
    // Security is per network (SSID) in the available-network list.
    PWLAN_AVAILABLE_NETWORK_LIST nets = nullptr;
    WlanGetAvailableNetworkList(wlan(), &guid, 0, nullptr, &nets);
    std::vector<std::string> out;
    for (DWORD i = 0; i < bss->dwNumberOfItems; ++i) {
        const WLAN_BSS_ENTRY& e = bss->wlanBssEntries[i];
        const WLAN_AVAILABLE_NETWORK* net = nullptr;
        for (DWORD k = 0; nets && k < nets->dwNumberOfItems; ++k) {
            const DOT11_SSID& s = nets->Network[k].dot11Ssid;
            if (s.uSSIDLength == e.dot11Ssid.uSSIDLength &&
                memcmp(s.ucSSID, e.dot11Ssid.ucSSID, s.uSSIDLength) == 0) {
                net = &nets->Network[k];
                break;
            }
        }
        out.push_back(ssid_text(e.dot11Ssid));
        out.push_back(mac_text(e.dot11Bssid));
        out.push_back(capabilities(net));
        out.push_back(std::to_string(e.lRssi));
        out.push_back(std::to_string(e.ulChCenterFrequency / 1000));
    }
    if (nets) WlanFreeMemory(nets);
    WlanFreeMemory(bss);
    return to_java(env, out);
}

jboolean JNICALL Radio_wifiStartScan(JNIEnv*, jclass) {
    GUID guid;
    WLAN_INTERFACE_STATE state;
    if (!wifi_interface(&guid, &state)) return JNI_FALSE;
    return WlanScan(wlan(), &guid, nullptr, nullptr, nullptr) == ERROR_SUCCESS ? JNI_TRUE : JNI_FALSE;
}

// An IPv4 address as Android's DhcpInfo / WifiInfo int: the address bytes
// in order, least significant first, which is in_addr's memory read as one.
jint ipv4_int(const SOCKET_ADDRESS& a) {
    if (!a.lpSockaddr || a.lpSockaddr->sa_family != AF_INET) return 0;
    jint v;
    std::memcpy(&v, &reinterpret_cast<const sockaddr_in*>(a.lpSockaddr)->sin_addr, sizeof v);
    return v;
}

// The Wi-Fi interface's IPv4 configuration, {ip, gateway, netmask, dns1,
// dns2, DHCP server, lease seconds} in DhcpInfo's form; null when not
// connected. The adapter is the one whose name is the interface GUID.
jintArray JNICALL Radio_wifiDhcp(JNIEnv* env, jclass) {
    GUID guid;
    WLAN_INTERFACE_STATE state;
    if (!wifi_interface(&guid, &state) || state != wlan_interface_state_connected) return nullptr;
    wchar_t wname[64] = {};
    StringFromGUID2(guid, wname, 64);
    const std::string name = utf8(wname);
    ULONG size = 16 * 1024;
    std::vector<char> buf(size);
    const ULONG flags = GAA_FLAG_INCLUDE_GATEWAYS | GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
                        GAA_FLAG_SKIP_FRIENDLY_NAME;
    auto adapters = [&] { return reinterpret_cast<IP_ADAPTER_ADDRESSES_LH*>(buf.data()); };
    ULONG rc = GetAdaptersAddresses(AF_INET, flags, nullptr, adapters(), &size);
    if (rc == ERROR_BUFFER_OVERFLOW) {
        buf.resize(size);
        rc = GetAdaptersAddresses(AF_INET, flags, nullptr, adapters(), &size);
    }
    if (rc != NO_ERROR) return nullptr;
    for (const IP_ADAPTER_ADDRESSES_LH* a = adapters(); a; a = a->Next) {
        if (!a->AdapterName || _stricmp(a->AdapterName, name.c_str()) != 0) continue;
        jint v[7] = {};
        if (a->FirstUnicastAddress) {
            const IP_ADAPTER_UNICAST_ADDRESS_LH* u = a->FirstUnicastAddress;
            v[0] = ipv4_int(u->Address);
            // The prefix length as a mask, in the same byte order.
            const int prefix = u->OnLinkPrefixLength;
            unsigned mask = 0;
            for (int i = 0; i < 4; ++i) {
                const int bits = std::min(8, std::max(0, prefix - 8 * i));
                const unsigned byte = bits ? (0xFFu << (8 - bits)) & 0xFFu : 0;
                mask |= byte << (8 * i);
            }
            v[2] = static_cast<jint>(mask);
            v[6] = static_cast<jint>(std::min<ULONG>(u->LeaseLifetime, 0x7FFFFFFF));
        }
        if (a->FirstGatewayAddress) v[1] = ipv4_int(a->FirstGatewayAddress->Address);
        int dns = 0;
        for (const IP_ADAPTER_DNS_SERVER_ADDRESS_XP* d = a->FirstDnsServerAddress; d && dns < 2; d = d->Next) {
            const jint ip = ipv4_int(d->Address);
            if (ip) v[3 + dns++] = ip;
        }
        if (a->Flags & IP_ADAPTER_DHCP_ENABLED) v[5] = ipv4_int(a->Dhcpv4Server);
        jintArray out = env->NewIntArray(7);
        if (out) env->SetIntArrayRegion(out, 0, 7, v);
        return out;
    }
    return nullptr;
}

// ---- the default network ------------------------------------------------------------

std::string ip_text(const SOCKET_ADDRESS& a) {
    char out[INET6_ADDRSTRLEN] = {};
    if (!a.lpSockaddr) return {};
    if (a.lpSockaddr->sa_family == AF_INET) {
        inet_ntop(AF_INET, &reinterpret_cast<const sockaddr_in*>(a.lpSockaddr)->sin_addr, out, sizeof out);
    } else if (a.lpSockaddr->sa_family == AF_INET6) {
        inet_ntop(AF_INET6, &reinterpret_cast<const sockaddr_in6*>(a.lpSockaddr)->sin6_addr, out, sizeof out);
    }
    return out;
}

void append(std::string* list, const std::string& item) {
    if (item.empty()) return;
    if (!list->empty()) *list += ',';
    *list += item;
}

// The interface Windows would send a packet for the internet through: the
// routing table's own answer for a public address (a lookup, nothing is
// sent), IPv4 first, then IPv6. 0 when there is no such route.
DWORD default_route_interface() {
    DWORD index = 0;
    sockaddr_in v4{};
    v4.sin_family = AF_INET;
    inet_pton(AF_INET, "8.8.8.8", &v4.sin_addr);
    if (GetBestInterfaceEx(reinterpret_cast<sockaddr*>(&v4), &index) == NO_ERROR && index) return index;
    sockaddr_in6 v6{};
    v6.sin6_family = AF_INET6;
    inet_pton(AF_INET6, "2001:4860:4860::8888", &v6.sin6_addr);
    if (GetBestInterfaceEx(reinterpret_cast<sockaddr*>(&v6), &index) == NO_ERROR && index) return index;
    return 0;
}

// The network that carries the default route, for ConnectivityManager:
// {interface index, IfType, MTU, addresses as "ip/prefix", gateways, DNS
// servers}, the lists comma-separated. An empty array when there is no
// default route (offline); null when Windows would not say.
jobjectArray JNICALL Radio_defaultNetwork(JNIEnv* env, jclass) {
    ULONG size = 16 * 1024;
    std::vector<char> buf;
    const ULONG flags = GAA_FLAG_INCLUDE_GATEWAYS | GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
                        GAA_FLAG_SKIP_FRIENDLY_NAME;
    ULONG rc = ERROR_BUFFER_OVERFLOW;
    for (int tries = 0; tries < 3 && rc == ERROR_BUFFER_OVERFLOW; ++tries) {
        buf.resize(size);
        rc = GetAdaptersAddresses(AF_UNSPEC, flags, nullptr, reinterpret_cast<IP_ADAPTER_ADDRESSES_LH*>(buf.data()),
                                  &size);
    }
    if (rc == ERROR_NO_DATA) return to_java(env, {});
    if (rc != NO_ERROR) return nullptr;
    const auto usable = [](const IP_ADAPTER_ADDRESSES_LH* a) {
        return a->OperStatus == IfOperStatusUp && a->IfType != IF_TYPE_SOFTWARE_LOOPBACK;
    };
    const auto* adapters = reinterpret_cast<const IP_ADAPTER_ADDRESSES_LH*>(buf.data());
    const IP_ADAPTER_ADDRESSES_LH* best = nullptr;
    if (const DWORD index = default_route_interface()) {
        for (const IP_ADAPTER_ADDRESSES_LH* a = adapters; a && !best; a = a->Next) {
            if (usable(a) && (a->IfIndex == index || a->Ipv6IfIndex == index)) best = a;
        }
    }
    // The lookup failed for another reason than "no route": the adapter with
    // a gateway that Windows prefers (the lowest metric).
    for (const IP_ADAPTER_ADDRESSES_LH* a = adapters; a && !best; a = a->Next) {
        if (!usable(a) || !a->FirstGatewayAddress) continue;
        const IP_ADAPTER_ADDRESSES_LH* pick = a;
        for (const IP_ADAPTER_ADDRESSES_LH* b = a->Next; b; b = b->Next) {
            if (usable(b) && b->FirstGatewayAddress && b->Ipv4Metric < pick->Ipv4Metric) pick = b;
        }
        best = pick;
    }
    if (!best) return to_java(env, {});
    std::string addresses, gateways, dns;
    for (const IP_ADAPTER_UNICAST_ADDRESS_LH* u = best->FirstUnicastAddress; u; u = u->Next) {
        if (u->DadState != IpDadStatePreferred) continue;  // tentative or deprecated: not in use
        const std::string ip = ip_text(u->Address);
        if (!ip.empty()) append(&addresses, ip + "/" + std::to_string(u->OnLinkPrefixLength));
    }
    for (const IP_ADAPTER_GATEWAY_ADDRESS_LH* g = best->FirstGatewayAddress; g; g = g->Next) {
        append(&gateways, ip_text(g->Address));
    }
    for (const IP_ADAPTER_DNS_SERVER_ADDRESS_XP* d = best->FirstDnsServerAddress; d; d = d->Next) {
        const std::string ip = ip_text(d->Address);
        // fec0:0:0:ffff::1..3: the placeholders Windows lists when an adapter has no IPv6 resolver.
        if (ip.rfind("fec0:0:0:ffff:", 0) != 0) append(&dns, ip);
    }
    return to_java(env, {std::to_string(best->IfIndex ? best->IfIndex : best->Ipv6IfIndex),
                         std::to_string(best->IfType), std::to_string(best->Mtu), addresses, gateways, dns});
}

// Whether Windows counts the internet connection as metered: 1 yes (a fixed or
// variable cost, over or near its data limit, roaming: what Settings' "Metered
// connection" and a mobile plan set), 0 no (unrestricted), -1 when it would not
// say. The Network List Manager answers for the connections it routes internet
// traffic through, the default route's among them.
jint JNICALL Radio_networkMetered(JNIEnv*, jclass) {
    // The JVM thread may or may not be in a COM apartment: join the MTA when it is in
    // none, and only undo what this call did.
    const HRESULT init = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    jint out = -1;
    INetworkCostManager* costs = nullptr;
    if (SUCCEEDED(CoCreateInstance(__uuidof(NetworkListManager), nullptr, CLSCTX_ALL, __uuidof(INetworkCostManager),
                                   reinterpret_cast<void**>(&costs))) &&
        costs) {
        DWORD cost = 0;
        if (SUCCEEDED(costs->GetCost(&cost, nullptr))) {
            constexpr DWORD kMetered = NLM_CONNECTION_COST_FIXED | NLM_CONNECTION_COST_VARIABLE |
                                       NLM_CONNECTION_COST_OVERDATALIMIT | NLM_CONNECTION_COST_ROAMING |
                                       NLM_CONNECTION_COST_APPROACHINGDATALIMIT;
            if (cost & kMetered) out = 1;
            else if (cost & NLM_CONNECTION_COST_UNRESTRICTED) out = 0;
        }
        costs->Release();
    }
    if (SUCCEEDED(init)) CoUninitialize();
    return out;
}

// ---- Power (com.macapk.loader.HostPower) -----------------------------------------

// {AC line (0 off, 1 on, 255 unknown), battery percent (255 unknown), battery flags
// (128: no system battery)}, as GetSystemPowerStatus reports them; null when it fails.
jintArray JNICALL Power_status(JNIEnv* env, jclass) {
    SYSTEM_POWER_STATUS s{};
    if (!GetSystemPowerStatus(&s)) return nullptr;
    const jint v[3] = {s.ACLineStatus, s.BatteryLifePercent, s.BatteryFlag};
    jintArray a = env->NewIntArray(3);
    if (a) env->SetIntArrayRegion(a, 0, 3, v);
    return a;
}

// ---- Wi-Fi notifications ---------------------------------------------------------

// What WifiManager turns into its broadcasts (HostRadios.WIFI_EVENT_*).
constexpr jint kEventState = 1, kEventConnected = 2, kEventDisconnected = 3, kEventSignal = 4, kEventScan = 5;

std::mutex g_wifi_event_lock;
std::condition_variable g_wifi_event_wake;
std::deque<jint> g_wifi_events;
bool g_wifi_events_registered = false;

// The notification source WLAN_NOTIFICATION_SOURCE_MSM's codes the header
// here lacks (WLAN_NOTIFICATION_MSM).
constexpr DWORD kMsmRadioStateChange = 7, kMsmSignalQualityChange = 8;

void CALLBACK on_wlan_notification(PWLAN_NOTIFICATION_DATA data, PVOID) {
    jint code = 0;
    if (data->NotificationSource == WLAN_NOTIFICATION_SOURCE_ACM) {
        switch (data->NotificationCode) {
        case wlan_notification_acm_scan_complete: code = kEventScan; break;
        case wlan_notification_acm_connection_complete: code = kEventConnected; break;
        case wlan_notification_acm_disconnected: code = kEventDisconnected; break;
        case wlan_notification_acm_interface_arrival:
        case wlan_notification_acm_interface_removal: code = kEventState; break;
        default: break;
        }
    } else if (data->NotificationSource == WLAN_NOTIFICATION_SOURCE_MSM) {
        if (data->NotificationCode == kMsmRadioStateChange) code = kEventState;
        if (data->NotificationCode == kMsmSignalQualityChange) code = kEventSignal;
    }
    if (!code) return;
    std::lock_guard<std::mutex> l(g_wifi_event_lock);
    // A burst of the same event is one event to the app.
    if (!g_wifi_events.empty() && g_wifi_events.back() == code) return;
    g_wifi_events.push_back(code);
    g_wifi_event_wake.notify_all();
}

// The next Wi-Fi event, 0 when `timeout_ms` passed without one, -1 when the
// host cannot report them (no Wi-Fi service).
jint JNICALL Radio_wifiEvent(JNIEnv*, jclass, jint timeout_ms) {
    std::unique_lock<std::mutex> l(g_wifi_event_lock);
    if (!g_wifi_events_registered) {
        HANDLE h = wlan();
        DWORD previous = 0;
        if (!h || WlanRegisterNotification(h, WLAN_NOTIFICATION_SOURCE_ACM | WLAN_NOTIFICATION_SOURCE_MSM, TRUE,
                                           on_wlan_notification, nullptr, nullptr, &previous) != ERROR_SUCCESS) {
            return -1;
        }
        g_wifi_events_registered = true;
    }
    if (!g_wifi_event_wake.wait_for(l, std::chrono::milliseconds(timeout_ms), [] { return !g_wifi_events.empty(); })) {
        return 0;
    }
    const jint code = g_wifi_events.front();
    g_wifi_events.pop_front();
    return code;
}

// ---- Bluetooth ----------------------------------------------------------------

// Android writes the address most significant byte first; Windows stores it
// least significant first.
std::string bt_address(const BLUETOOTH_ADDRESS& a) {
    char out[18];
    std::snprintf(out, sizeof(out), "%02X:%02X:%02X:%02X:%02X:%02X", a.rgBytes[5], a.rgBytes[4], a.rgBytes[3],
                  a.rgBytes[2], a.rgBytes[1], a.rgBytes[0]);
    return out;
}

// Windows.Devices.Radios, for the radio the classic API does not list: Bluetooth switched off in Settings (or by
// airplane mode) takes the radio's bthport interface away, so BluetoothFindFirstRadio finds nothing, though the PC
// has Bluetooth. Android's adapter of a device with Bluetooth off is still there (getAdapter() non-null, isEnabled()
// false, STATE_OFF); null is for a device with none. LibrePods' AirPodsService calls getAdapter().getAddress() in
// onCreate and died on the null. The raw ABI, with combase loaded at run time, and the async call polled through
// IAsyncInfo (no completion handler needed); the vtables are windows.devices.radios.h's.
struct IRadioAbi : IInspectable {
    virtual HRESULT STDMETHODCALLTYPE SetStateAsync(int, void**) = 0;
    virtual HRESULT STDMETHODCALLTYPE add_StateChanged(void*, INT64*) = 0;
    virtual HRESULT STDMETHODCALLTYPE remove_StateChanged(INT64) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_State(int*) = 0;  // RadioState: 0 Unknown, 1 On, 2 Off, 3 Disabled
    virtual HRESULT STDMETHODCALLTYPE get_Name(HSTRING*) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Kind(int*) = 0;  // RadioKind: 3 Bluetooth
};
struct IRadioStaticsAbi : IInspectable {
    virtual HRESULT STDMETHODCALLTYPE GetRadiosAsync(IInspectable**) = 0;
};
struct IAsyncInfoAbi : IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_Id(UINT32*) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Status(int*) = 0;  // 0 Started, 1 Completed, 2 Canceled, 3 Error
    virtual HRESULT STDMETHODCALLTYPE get_ErrorCode(HRESULT*) = 0;
    virtual HRESULT STDMETHODCALLTYPE Cancel() = 0;
    virtual HRESULT STDMETHODCALLTYPE Close() = 0;
};
struct IAsyncRadiosAbi : IInspectable {  // IAsyncOperation<IVectorView<Radio>>
    virtual HRESULT STDMETHODCALLTYPE put_Completed(void*) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Completed(void**) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetResults(IInspectable**) = 0;
};
struct IRadioListAbi : IInspectable {  // IVectorView<Radio>
    virtual HRESULT STDMETHODCALLTYPE GetAt(UINT32, IRadioAbi**) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Size(UINT32*) = 0;
};
constexpr GUID kIidRadioStatics = {0x5fb6a12e, 0x67cb, 0x46ae, {0xaa, 0xe9, 0x65, 0x91, 0x9f, 0x86, 0xef, 0xf4}};
constexpr GUID kIidAsyncInfo = {0x00000036, 0x0000, 0x0000, {0xc0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46}};

// Drops the left-to-right / right-to-left marks (U+200E, U+200F) Windows puts before a radio's name.
std::string without_marks(std::string s) {
    while (s.size() >= 3 && static_cast<unsigned char>(s[0]) == 0xE2 && static_cast<unsigned char>(s[1]) == 0x80 &&
           (static_cast<unsigned char>(s[2]) == 0x8E || static_cast<unsigned char>(s[2]) == 0x8F)) {
        s.erase(0, 3);
    }
    return s;
}

// The Bluetooth radio Windows' radio manager knows of: {name, "1" when on else "0"}, or empty when there is none.
std::vector<std::string> radio_manager_bluetooth_now() {
    using RoInitializeFn = HRESULT(WINAPI*)(int);
    using RoUninitializeFn = void(WINAPI*)();
    using RoGetActivationFactoryFn = HRESULT(WINAPI*)(HSTRING, REFIID, void**);
    using WindowsCreateStringFn = HRESULT(WINAPI*)(const wchar_t*, UINT32, HSTRING*);
    using WindowsDeleteStringFn = HRESULT(WINAPI*)(HSTRING);
    using WindowsGetStringRawBufferFn = const wchar_t*(WINAPI*)(HSTRING, UINT32*);
    static HMODULE m = LoadLibraryW(L"combase.dll");
    if (!m) return {};
    auto sym = [](const char* name) { return reinterpret_cast<void*>(GetProcAddress(m, name)); };
    auto ro_init = reinterpret_cast<RoInitializeFn>(sym("RoInitialize"));
    auto ro_uninit = reinterpret_cast<RoUninitializeFn>(sym("RoUninitialize"));
    auto ro_factory = reinterpret_cast<RoGetActivationFactoryFn>(sym("RoGetActivationFactory"));
    auto create = reinterpret_cast<WindowsCreateStringFn>(sym("WindowsCreateString"));
    auto destroy = reinterpret_cast<WindowsDeleteStringFn>(sym("WindowsDeleteString"));
    auto raw = reinterpret_cast<WindowsGetStringRawBufferFn>(sym("WindowsGetStringRawBuffer"));
    if (!ro_init || !ro_uninit || !ro_factory || !create || !destroy || !raw) return {};
    // RO_INIT_MULTITHREADED, undone before returning when this call is what joined it (S_OK or S_FALSE): the
    // calling Java thread (often the app's main thread) keeps whatever apartment it had. A thread already in an
    // STA answers RPC_E_CHANGED_MODE and keeps it; the polling below needs no message pump there.
    const bool joined = SUCCEEDED(ro_init(1));
    std::vector<std::string> out;
    const wchar_t kCls[] = L"Windows.Devices.Radios.Radio";
    HSTRING cls = nullptr;
    IRadioStaticsAbi* statics = nullptr;
    if (SUCCEEDED(create(kCls, static_cast<UINT32>(wcslen(kCls)), &cls))) {
        if (FAILED(ro_factory(cls, kIidRadioStatics, reinterpret_cast<void**>(&statics)))) statics = nullptr;
        destroy(cls);
    }
    if (!statics) {
        if (joined) ro_uninit();
        return out;
    }
    IInspectable* op = nullptr;
    if (SUCCEEDED(statics->GetRadiosAsync(&op)) && op) {
        IAsyncInfoAbi* info = nullptr;
        op->QueryInterface(kIidAsyncInfo, reinterpret_cast<void**>(&info));
        int status = 0;
        for (int waited = 0; info && SUCCEEDED(info->get_Status(&status)) && status == 0 && waited < 3000;
             waited += 10) {
            Sleep(10);
        }
        if (info && status == 0) info->Cancel();  // timed out: not left running
        IInspectable* list = nullptr;
        if (status == 1 && SUCCEEDED(reinterpret_cast<IAsyncRadiosAbi*>(op)->GetResults(&list)) && list) {
            auto* radios = reinterpret_cast<IRadioListAbi*>(list);
            UINT32 n = 0;
            radios->get_Size(&n);
            for (UINT32 i = 0; i < n && out.empty(); ++i) {
                IRadioAbi* r = nullptr;
                if (FAILED(radios->GetAt(i, &r)) || !r) continue;
                int kind = 0, state = 0;
                r->get_Kind(&kind);
                r->get_State(&state);
                if (kind == 3 && state != 0) {
                    HSTRING name = nullptr;
                    r->get_Name(&name);
                    UINT32 len = 0;
                    const wchar_t* w = name ? raw(name, &len) : nullptr;
                    const std::string text = w ? without_marks(utf8(std::wstring(w, len).c_str())) : std::string();
                    if (name) destroy(name);
                    out = {text, state == 1 ? "1" : "0"};
                }
                r->Release();
            }
            list->Release();
        }
        if (info) {
            info->Close();
            info->Release();
        }
        op->Release();
    }
    statics->Release();
    if (joined) ro_uninit();
    return out;
}

// radio_manager_bluetooth_now, answered from a cache for two seconds. BluetoothAdapter asks on every
// getDefaultAdapter/isEnabled/getState/getName, LE scans and GATT connects through leAvailable(), and on a PC whose
// radio is off (or that has none) each ask would otherwise be an activation and an async call (tens of ms). Two
// seconds is about how long Windows itself takes to switch the radio.
std::vector<std::string> radio_manager_bluetooth() {
    static std::mutex lock;
    static ULONGLONG at = 0;
    static std::vector<std::string> cached;
    std::lock_guard<std::mutex> hold(lock);
    const ULONGLONG now = GetTickCount64();
    if (at == 0 || now - at > 2000) {
        cached = radio_manager_bluetooth_now();
        at = GetTickCount64();
    }
    return cached;
}

jobjectArray JNICALL Radio_bluetoothRadio(JNIEnv* env, jclass) {
    BLUETOOTH_FIND_RADIO_PARAMS params{};
    params.dwSize = sizeof(params);
    HANDLE radio = nullptr;
    HBLUETOOTH_RADIO_FIND find = BluetoothFindFirstRadio(&params, &radio);
    if (!find) {
        // No radio the classic API lists: switched off, or none at all. The address is not known without the
        // radio's handle; BluetoothAdapter answers AOSP's redacted constant anyway. Always reported off: with no
        // listed radio nothing (RFCOMM, discovery, LE) can work, even when the radio manager says On for a moment
        // while the radio is being switched on.
        const std::vector<std::string> off = radio_manager_bluetooth();
        if (off.empty()) return nullptr;
        return to_java(env, {off[0], std::string(), "0"});
    }
    // A phone has one adapter; a PC can have two (a built-in one and a dongle). The one that is on is
    // the device's adapter, else the first listed.
    std::vector<std::string> out;
    do {
        BLUETOOTH_RADIO_INFO info{};
        info.dwSize = sizeof(info);
        bool on = false;
        if (BluetoothGetRadioInfo(radio, &info) == ERROR_SUCCESS) {
            // A listed radio that does not accept connections is off to an app. (Switched off in Settings
            // it is not listed at all: measured on Windows 11 23H2, Intel Wireless Bluetooth,
            // FindFirstRadio error 259 while Windows.Devices.Radios reports it Off. See above.)
            on = BluetoothIsConnectable(radio) || BluetoothIsDiscoverable(radio);
            if (out.empty() || on) out = {utf8(info.szName), bt_address(info.address), on ? "1" : "0"};
        }
        CloseHandle(radio);
        radio = nullptr;
        if (on) break;
    } while (BluetoothFindNextRadio(find, &radio));
    BluetoothFindRadioClose(find);
    return out.empty() ? nullptr : to_java(env, out);
}

jobjectArray JNICALL Radio_bluetoothBonded(JNIEnv* env, jclass) {
    BLUETOOTH_DEVICE_SEARCH_PARAMS search{};
    search.dwSize = sizeof(search);
    search.fReturnAuthenticated = TRUE;
    search.fReturnRemembered = TRUE;
    search.fReturnConnected = TRUE;
    search.fIssueInquiry = FALSE;  // the paired list only, no radio inquiry
    BLUETOOTH_DEVICE_INFO info{};
    info.dwSize = sizeof(info);
    std::vector<std::string> out;
    HBLUETOOTH_DEVICE_FIND find = BluetoothFindFirstDevice(&search, &info);
    if (!find) return to_java(env, out);
    do {
        if (info.fAuthenticated || info.fRemembered) {
            out.push_back(utf8(info.szName));
            out.push_back(bt_address(info.Address));
            out.push_back(std::to_string(info.ulClassofDevice));
        }
        info = {};
        info.dwSize = sizeof(info);
    } while (BluetoothFindNextDevice(find, &info));
    BluetoothFindDeviceClose(find);
    return to_java(env, out);
}

constexpr const char* kCls = "com.macapk.loader.HostRadios";
constexpr const char* kPowerCls = "com.macapk.loader.HostPower";

const HostMethod kMethods[] = {
    WINAPK_HOST_NATIVE(kCls, "nativeWifiState", "()I", Radio_wifiState),
    WINAPK_HOST_NATIVE(kCls, "nativeWifiConnection", "()[Ljava/lang/String;", Radio_wifiConnection),
    WINAPK_HOST_NATIVE(kCls, "nativeWifiScanResults", "()[Ljava/lang/String;", Radio_wifiScanResults),
    WINAPK_HOST_NATIVE(kCls, "nativeWifiStartScan", "()Z", Radio_wifiStartScan),
    WINAPK_HOST_NATIVE(kCls, "nativeWifiDhcp", "()[I", Radio_wifiDhcp),
    WINAPK_HOST_NATIVE(kCls, "nativeWifiEvent", "(I)I", Radio_wifiEvent),
    WINAPK_HOST_NATIVE(kCls, "nativeDefaultNetwork", "()[Ljava/lang/String;", Radio_defaultNetwork),
    WINAPK_HOST_NATIVE(kCls, "nativeNetworkMetered", "()I", Radio_networkMetered),
    WINAPK_HOST_NATIVE(kPowerCls, "nativeStatus", "()[I", Power_status),
    WINAPK_HOST_NATIVE(kCls, "nativeBluetoothRadio", "()[Ljava/lang/String;", Radio_bluetoothRadio),
    WINAPK_HOST_NATIVE(kCls, "nativeBluetoothBonded", "()[Ljava/lang/String;", Radio_bluetoothBonded),
};

}  // namespace

HostMethods native_radios_methods() { return {kMethods, sizeof(kMethods) / sizeof(kMethods[0])}; }

}  // namespace winapk::host

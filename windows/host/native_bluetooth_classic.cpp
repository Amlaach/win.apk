// native_bluetooth_classic.cpp -- com.macapk.loader.HostBluetoothClassic on
// Windows: classic (BR/EDR) discovery, pairing and the service UUIDs SDP
// finds, for android.bluetooth.BluetoothClassicService (startDiscovery,
// createBond, removeBond, getUuids, fetchUuidsWithSdp). The radio and the
// paired list are native_radios.cpp's, RFCOMM, LE and GATT
// native_bluetooth.cpp's.
//
// Everything here is the Win32 Bluetooth API (bluetoothapis, bthprops) and
// Winsock's NS_BTH name space: blocking calls, made on the Java thread that
// asked, which is one of the service's own worker threads, never the app's.
//
// - Discovery: BluetoothFindFirstDevice with fIssueInquiry, one inquiry of
//   cTimeoutMultiplier x 1.28 s per call, its devices listed when it ends.
//   Windows lists every device it has paired in each inquiry's results, in
//   range or not (stLastSeen is the inquiry's end for all of them), so only
//   the devices it does not know are returned: those answered the inquiry.
//   WinRT's DeviceWatcher (AQS over Bluetooth association endpoints) would
//   stream devices and their RSSI, but needs the Enumeration ABI and its
//   property bags declared by hand; this API gives what ACTION_FOUND carries
//   but the RSSI, from the same calls the paired list is read with.
// - Pairing: BluetoothAuthenticateDeviceEx with no authentication callback
//   registered, so Windows shows its own pairing UI (a PIN to type, a number
//   to compare) and the user confirms there: nothing is accepted for them.
//   Unpairing: BluetoothRemoveDevice.
// - Service UUIDs: a paired device's installed services
//   (BluetoothEnumerateInstalledServices: what Windows keeps, no radio
//   traffic) for getUuids; a fresh SDP search (WSALookupService with
//   LUP_FLUSHCACHE over every record that names L2CAP, each record's service
//   classes read by bt::sdp_service_classes) for fetchUuidsWithSdp.

#include "host_natives.h"

#include "bluetooth_util.h"

#include <algorithm>
#include <string>
#include <vector>

#include <winsock2.h>
#include <ws2bth.h>
#include <windows.h>
#include <bluetoothapis.h>

#include "win32_window.h"

namespace winapk::host {

namespace {

static_assert(sizeof(bt::Guid) == sizeof(GUID), "bt::Guid mirrors GUID");

// BluetoothDevice.UNBOND_REASON_* (hidden on AOSP), what a failed pairing
// reports in ACTION_BOND_STATE_CHANGED; 0 is a bond.
constexpr jint kBonded = 0;
constexpr jint kAuthFailed = 1, kAuthRejected = 2, kAuthCanceled = 3, kRemoteDeviceDown = 4, kAuthTimeout = 6;

std::string utf8(const wchar_t* w) {
    if (!w || !*w) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 1) return {};
    std::string s(static_cast<size_t>(n - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, -1, &s[0], n, nullptr, nullptr);
    return s;
}

std::wstring wide(const std::string& s) {
    if (s.empty()) return {};
    const int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, nullptr, 0);
    if (n <= 1) return {};
    std::wstring w(static_cast<size_t>(n - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, &w[0], n);
    return w;
}

std::string jstring_utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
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

jobjectArray to_java(JNIEnv* env, const std::vector<bt::Guid>& uuids) {
    std::vector<std::string> text;
    for (const bt::Guid& g : uuids) {
        const std::string t = bt::guid_text(g);
        if (std::find(text.begin(), text.end(), t) == text.end()) text.push_back(t);
    }
    return to_java(env, text);
}

// The device at the text address, with what Windows knows of it (name,
// class, paired) when it knows it. False when the text is not an address.
bool device_info(JNIEnv* env, jstring jaddress, BLUETOOTH_DEVICE_INFO* info) {
    uint64_t address = 0;
    if (!bt::address_parse(jstring_utf8(env, jaddress), &address)) return false;
    *info = {};
    info->dwSize = sizeof *info;
    info->Address.ullLong = address;
    BluetoothGetDeviceInfo(nullptr, info);  // all radios; the address alone is enough when it fails
    return true;
}

// What a failed BluetoothAuthenticateDeviceEx means to an app, as Android's
// bond state machine reports the same outcomes.
jint unbond_reason(DWORD error) {
    switch (error) {
    case ERROR_SUCCESS:
    case ERROR_NO_MORE_ITEMS:  // already paired
        return kBonded;
    case ERROR_CANCELLED:
        return kAuthCanceled;
    case ERROR_TIMEOUT:
    case ERROR_SEM_TIMEOUT:
        return kAuthTimeout;
    case ERROR_ACCESS_DENIED:
    case ERROR_NOT_AUTHENTICATED:
        return kAuthRejected;
    case ERROR_DEVICE_NOT_CONNECTED:
    case ERROR_NOT_FOUND:
    case ERROR_GEN_FAILURE:
        return kRemoteDeviceDown;
    default:
        return kAuthFailed;
    }
}

// Java's own networking calls WSAStartup for itself; so must we, once.
bool winsock() {
    static const bool ok = [] {
        WSADATA data;
        return WSAStartup(MAKEWORD(2, 2), &data) == 0;
    }();
    return ok;
}

// ---- natives ----------------------------------------------------------------

// One inquiry of `units` x 1.28 s: the devices that answered and Windows has
// not paired, three strings each: address, name (empty until Windows has
// asked for it), class of device (decimal). Null when no inquiry could run
// (no radio, or it is off).
jobjectArray JNICALL Classic_inquiry(JNIEnv* env, jclass, jint units) {
    BLUETOOTH_DEVICE_SEARCH_PARAMS search{};
    search.dwSize = sizeof search;
    search.fReturnUnknown = TRUE;
    search.fIssueInquiry = TRUE;
    search.cTimeoutMultiplier = static_cast<UCHAR>(std::clamp<jint>(units, 1, 48));
    BLUETOOTH_DEVICE_INFO info{};
    info.dwSize = sizeof info;
    std::vector<std::string> out;
    HBLUETOOTH_DEVICE_FIND find = BluetoothFindFirstDevice(&search, &info);
    if (!find) return GetLastError() == ERROR_NO_MORE_ITEMS ? to_java(env, out) : nullptr;
    do {
        if (!info.fAuthenticated && !info.fRemembered) {
            out.push_back(bt::address_text(info.Address.ullLong));
            out.push_back(utf8(info.szName));
            out.push_back(std::to_string(info.ulClassofDevice));
        }
        info = {};
        info.dwSize = sizeof info;
    } while (BluetoothFindNextDevice(find, &info));
    BluetoothFindDeviceClose(find);
    return to_java(env, out);
}

// Pairs with the device through Windows' own pairing UI, blocking until the
// user has finished there: 0 when paired, else Android's unbond reason.
jint JNICALL Classic_pair(JNIEnv* env, jclass, jstring jaddress) {
    BLUETOOTH_DEVICE_INFO info;
    if (!device_info(env, jaddress, &info)) return kAuthFailed;
    if (info.fAuthenticated) return kBonded;
    const DWORD rc = BluetoothAuthenticateDeviceEx(static_cast<HWND>(window_handle()), nullptr, &info, nullptr,
                                                   MITMProtectionNotRequiredGeneralBonding);
    return unbond_reason(rc);
}

// Removes Windows' pairing with the device. False when it had none or it
// could not be removed.
jboolean JNICALL Classic_unpair(JNIEnv* env, jclass, jstring jaddress) {
    uint64_t address = 0;
    if (!bt::address_parse(jstring_utf8(env, jaddress), &address)) return JNI_FALSE;
    BLUETOOTH_ADDRESS a{};
    a.ullLong = address;
    return BluetoothRemoveDevice(&a) == ERROR_SUCCESS ? JNI_TRUE : JNI_FALSE;
}

// The services Windows has installed for a paired device, as UUIDs. Null
// when it knows none (not paired, or the call failed).
jobjectArray JNICALL Classic_installedServices(JNIEnv* env, jclass, jstring jaddress) {
    BLUETOOTH_DEVICE_INFO info;
    if (!device_info(env, jaddress, &info)) return nullptr;
    DWORD count = 0;
    DWORD rc = BluetoothEnumerateInstalledServices(nullptr, &info, &count, nullptr);
    if (rc != ERROR_SUCCESS && rc != ERROR_MORE_DATA) return nullptr;
    std::vector<GUID> guids(count);
    if (count) {
        rc = BluetoothEnumerateInstalledServices(nullptr, &info, &count, guids.data());
        if (rc != ERROR_SUCCESS) return nullptr;
        guids.resize(count);
    }
    if (guids.empty()) return nullptr;
    std::vector<bt::Guid> uuids;
    for (const GUID& g : guids) uuids.push_back(*reinterpret_cast<const bt::Guid*>(&g));
    return to_java(env, uuids);
}

// The service classes of every SDP record the device offers, asked of the
// device itself (not Windows' cache). Null when the device could not be
// reached.
jobjectArray JNICALL Classic_sdpServices(JNIEnv* env, jclass, jstring jaddress) {
    uint64_t address = 0;
    if (!winsock() || !bt::address_parse(jstring_utf8(env, jaddress), &address)) return nullptr;
    // Every record names L2CAP in its protocol list, and an SDP search
    // matches a UUID anywhere in a record: this lists them all.
    bt::Guid l2cap = bt::bluetooth_uuid(0x0100);
    const std::wstring context = L"(" + wide(bt::address_text(address)) + L")";
    WSAQUERYSETW query{};
    query.dwSize = sizeof query;
    query.dwNameSpace = NS_BTH;
    query.lpServiceClassId = reinterpret_cast<GUID*>(&l2cap);
    query.lpszContext = const_cast<wchar_t*>(context.c_str());
    const DWORD flags = LUP_FLUSHCACHE | LUP_RETURN_BLOB;
    HANDLE lookup = nullptr;
    if (WSALookupServiceBeginW(&query, flags, &lookup) != 0) return nullptr;
    std::vector<bt::Guid> uuids;
    bool reached = false;
    std::vector<char> buffer(8192);
    for (;;) {
        DWORD size = static_cast<DWORD>(buffer.size());
        auto* result = reinterpret_cast<WSAQUERYSETW*>(buffer.data());
        if (WSALookupServiceNextW(lookup, flags, &size, result) != 0) {
            const int err = WSAGetLastError();
            if (err == WSAEFAULT && size > buffer.size()) {
                buffer.resize(size);
                continue;
            }
            // The end of the records; or the device has none to list.
            reached = reached || err == WSA_E_NO_MORE || err == WSAENOMORE || err == WSASERVICE_NOT_FOUND;
            break;
        }
        reached = true;
        if (result->lpBlob && result->lpBlob->pBlobData) {
            const std::vector<bt::Guid> classes =
                bt::sdp_service_classes(result->lpBlob->pBlobData, result->lpBlob->cbSize);
            uuids.insert(uuids.end(), classes.begin(), classes.end());
        }
    }
    WSALookupServiceEnd(lookup);
    return reached ? to_java(env, uuids) : nullptr;
}

constexpr const char* kCls = "com.macapk.loader.HostBluetoothClassic";

const HostMethod kMethods[] = {
    WINAPK_HOST_NATIVE(kCls, "nativeInquiry", "(I)[Ljava/lang/String;", Classic_inquiry),
    WINAPK_HOST_NATIVE(kCls, "nativePair", "(Ljava/lang/String;)I", Classic_pair),
    WINAPK_HOST_NATIVE(kCls, "nativeUnpair", "(Ljava/lang/String;)Z", Classic_unpair),
    WINAPK_HOST_NATIVE(kCls, "nativeInstalledServices", "(Ljava/lang/String;)[Ljava/lang/String;",
                       Classic_installedServices),
    WINAPK_HOST_NATIVE(kCls, "nativeSdpServices", "(Ljava/lang/String;)[Ljava/lang/String;", Classic_sdpServices),
};

}  // namespace

HostMethods native_bluetooth_classic_methods() { return {kMethods, sizeof(kMethods) / sizeof(kMethods[0])}; }

}  // namespace winapk::host

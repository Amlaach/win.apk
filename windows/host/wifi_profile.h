// wifi_profile.h -- the Windows WLAN profile for a network an Android app asks the PC to join
// (WifiNetworkSpecifier, a legacy WifiConfiguration): the XML that WlanConnect takes as a temporary
// profile, so nothing is saved among the user's networks. Pure (no Windows call, no JNI), so
// test/wifi_connect_test.cpp checks it on its own.
//
// The app names the security class (open, Enhanced Open, WPA2 or WPA3 personal), as Android's
// specifier does; the cipher is what the network advertises in Windows' list of networks in range
// (WPA with TKIP on an old device's hotspot), WPA2 with AES when it is not listed (a hidden network,
// none of the last scan, or the list withheld without location access).
#pragma once

#include <cstdio>
#include <string>

namespace winapk::host::wifi {

// What the app asked for: com.macapk.loader.HostWifiConnection.SECURITY_*.
enum class Security { kOpen = 0, kOwe = 1, kPsk = 2, kSae = 3 };

// What the network advertises in WlanGetAvailableNetworkList, as DOT11_AUTH_ALGORITHM and
// DOT11_CIPHER_ALGORITHM values; `known` is false when it is not listed.
struct Advertised {
    bool known = false;
    int auth = 0;
    int cipher = 0;
};

// The DOT11_AUTH_ALGORITHM / DOT11_CIPHER_ALGORITHM values read here (windot11.h).
constexpr int kAuthWpaPsk = 4, kAuthRsnaPsk = 7;
constexpr int kCipherTkip = 2;

struct Network {
    std::string ssid;        // UTF-8, 1..32 bytes
    Security security = Security::kOpen;
    std::string passphrase;  // 8..63 printable ASCII characters, or (WPA2 only) 64 hex digits: the raw key
    bool hidden = false;     // not broadcast: Windows probes for it by name
};

struct AuthEncryption {
    const char* authentication;
    const char* encryption;
};

// The profile's <authentication> and <encryption> for what the app asked and the network advertises.
inline AuthEncryption auth_encryption(Security s, const Advertised& a) {
    switch (s) {
    case Security::kOpen: return {"open", "none"};
    case Security::kOwe: return {"OWE", "AES"};
    case Security::kSae: return {"WPA3SAE", "AES"};
    case Security::kPsk: break;
    }
    if (a.known && a.auth == kAuthWpaPsk) return {"WPAPSK", a.cipher == kCipherTkip ? "TKIP" : "AES"};
    if (a.known && a.auth == kAuthRsnaPsk && a.cipher == kCipherTkip) return {"WPA2PSK", "TKIP"};
    return {"WPA2PSK", "AES"};
}

inline bool is_hex_key(const std::string& k) {
    if (k.size() != 64) return false;
    for (const char c : k) {
        const bool hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        if (!hex) return false;
    }
    return true;
}

inline bool is_passphrase(const std::string& k) {
    if (k.size() < 8 || k.size() > 63) return false;
    for (const char c : k) {
        if (c < 0x20 || c > 0x7e) return false;
    }
    return true;
}

// Whether Windows could join the network as described: an SSID of 1 to 32 bytes, and a key exactly when
// the security needs one, in a form its profile schema takes.
inline bool valid(const Network& n) {
    if (n.ssid.empty() || n.ssid.size() > 32) return false;
    switch (n.security) {
    case Security::kOpen:
    case Security::kOwe: return n.passphrase.empty();
    case Security::kPsk: return is_passphrase(n.passphrase) || is_hex_key(n.passphrase);
    case Security::kSae: return is_passphrase(n.passphrase);
    }
    return false;
}

inline std::string xml_escape(const std::string& s) {
    std::string out;
    for (const char c : s) {
        switch (c) {
        case '&': out += "&amp;"; break;
        case '<': out += "&lt;"; break;
        case '>': out += "&gt;"; break;
        case '"': out += "&quot;"; break;
        case '\'': out += "&apos;"; break;
        default: out += c; break;
        }
    }
    return out;
}

inline std::string hex_of(const std::string& bytes) {
    std::string out;
    char b[3];
    for (const char c : bytes) {
        std::snprintf(b, sizeof b, "%02X", static_cast<unsigned char>(c));
        out += b;
    }
    return out;
}

// The profile's name: the SSID, or its hex when it has a byte XML 1.0 cannot carry (a control
// character). Windows reports the connection's events under this name.
inline std::string profile_name(const Network& n) {
    for (const char c : n.ssid) {
        if (static_cast<unsigned char>(c) < 0x20 || c == 0x7f) return hex_of(n.ssid);
    }
    return n.ssid;
}

// The WLAN profile (schema v1) for `n`, `connectionMode` manual: Windows never joins it on its own.
inline std::string profile_xml(const Network& n, const Advertised& a) {
    const AuthEncryption ae = auth_encryption(n.security, a);
    const std::string name = xml_escape(profile_name(n));
    std::string x = "<?xml version=\"1.0\"?>\n"
                    "<WLANProfile xmlns=\"http://www.microsoft.com/networking/WLAN/profile/v1\">\n";
    x += "<name>" + name + "</name>\n";
    x += "<SSIDConfig><SSID><hex>" + hex_of(n.ssid) + "</hex><name>" + name + "</name></SSID>";
    if (n.hidden) x += "<nonBroadcast>true</nonBroadcast>";
    x += "</SSIDConfig>\n";
    x += "<connectionType>ESS</connectionType>\n<connectionMode>manual</connectionMode>\n";
    x += "<MSM><security><authEncryption><authentication>";
    x += ae.authentication;
    x += "</authentication><encryption>";
    x += ae.encryption;
    x += "</encryption><useOneX>false</useOneX></authEncryption>";
    if (n.security == Security::kPsk || n.security == Security::kSae) {
        x += "<sharedKey><keyType>";
        x += is_hex_key(n.passphrase) ? "networkKey" : "passPhrase";
        x += "</keyType><protected>false</protected><keyMaterial>" + xml_escape(n.passphrase) +
             "</keyMaterial></sharedKey>";
    }
    x += "</security></MSM>\n</WLANProfile>\n";
    return x;
}

}  // namespace winapk::host::wifi

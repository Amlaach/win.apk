// wifi_session.h -- the PC's Wi-Fi joined on an app's behalf, and the way back: Android's local-only
// network for a WifiNetworkSpecifier request (and a legacy app's enableNetwork). On a phone the app's
// device network comes and goes beside the phone's own connection; a PC has one Wi-Fi connection, so
// the network in use before the first join is remembered and joined again when the app lets go, or
// when the device's network drops.
//
// Over a WlanPort: native_wifi_connect.cpp's is Windows' Native Wifi API, test/wifi_connect_test.cpp's
// a stand-in, so the decisions are tested without touching a real adapter. No lock: the caller
// (HostWifiConnection's natives) holds one around every call; waiting for the app's network to drop is
// the port's alone (WlanPort::wait_lost), so it holds none.
#pragma once

#include <string>

#include "wifi_profile.h"

namespace winapk::host::wifi {

// How a join ended: com.macapk.loader.HostWifiConnection.CONNECTED and its failures.
enum class Outcome { kConnected = 0, kNoAdapter = 1, kInvalid = 2, kRefused = 3, kFailed = 4, kTimedOut = 5 };

// The interface's connection as Windows reports it.
struct Current {
    bool known = false;      // false: the query failed (no location access, no interface)
    bool connected = false;
    bool temporary = false;  // a temporary profile's, not one of the user's saved networks
    std::string profile;     // UTF-8
};

// What a Session needs of Windows' WLAN service, for the Wi-Fi interface apps mean.
class WlanPort {
public:
    virtual ~WlanPort() = default;
    virtual bool has_interface() = 0;
    virtual Current current() = 0;
    virtual Advertised advertised(const std::string& ssid) = 0;
    // WlanConnect on the temporary profile `xml` (UTF-8), named `name`, limited to `bssid` (6 bytes)
    // when given; then waits up to `timeout_ms` for Windows' word on it.
    virtual Outcome connect_temporary(const std::string& xml, const std::string& name, const unsigned char* bssid,
                                      bool hidden, int timeout_ms) = 0;
    // Whether the connection connect_temporary made is still up.
    virtual bool ours_up() = 0;
    // Waits up to `timeout_ms` for that connection to drop; true when it has.
    virtual bool wait_lost(int timeout_ms) = 0;
    virtual bool connect_saved(const std::string& profile) = 0;
    virtual bool disconnect() = 0;
};

class Session {
public:
    explicit Session(WlanPort& port) : port_(port) {}

    // Joins `n`; on a failure the PC goes back to the network it was on. A second join while this
    // session holds the PC keeps the network remembered by the first.
    Outcome connect(const Network& n, const unsigned char* bssid, int timeout_ms) {
        if (!port_.has_interface()) return Outcome::kNoAdapter;
        if (!valid(n)) return Outcome::kInvalid;
        if (!owns_) {
            const Current c = port_.current();
            // A saved profile can be joined again by name; another program's temporary one cannot.
            previous_ = c.known && c.connected && !c.temporary ? c.profile : std::string();
            owns_ = true;
        }
        const Outcome o = port_.connect_temporary(profile_xml(n, port_.advertised(n.ssid)), profile_name(n), bssid,
                                                  n.hidden, timeout_ms);
        if (o != Outcome::kConnected) restore();
        return o;
    }

    // Back to the network in use before the first join: joined again by name when it was a saved one,
    // else the app's network is left and Windows' own auto-connect picks. When the app's network has
    // dropped already, the remembered one is joined only while Windows has joined none, so a network the
    // user chose meanwhile is kept. False when this session holds nothing.
    bool restore() {
        if (!owns_) return false;
        owns_ = false;
        const std::string previous = previous_;
        previous_.clear();
        if (port_.ours_up()) {
            if (previous.empty()) port_.disconnect();
            else port_.connect_saved(previous);
            return true;
        }
        const Current now = port_.current();
        if (!previous.empty() && now.known && !now.connected) port_.connect_saved(previous);
        return true;
    }

    bool owns() const { return owns_; }
    const std::string& previous() const { return previous_; }

private:
    WlanPort& port_;
    bool owns_ = false;
    std::string previous_;
};

}  // namespace winapk::host::wifi

// wifi_session.h -- the PC's Wi-Fi joined on an app's behalf, and the way back: Android's local-only
// network for a WifiNetworkSpecifier request (and a legacy app's enableNetwork). On a phone the app's
// device network comes and goes beside the phone's own connection, and it ends when the app lets go of
// the request or its process dies; a PC has one Wi-Fi connection, so the network in use before the
// first join is remembered and joined again when the app lets go, when the device's network drops,
// when a join fails or times out (also when it succeeds after its time ran out), and when the app's
// process ends however it ends: a watchdog process (wifi_guard.h, Win.apk.exe wifi-guard) waits on
// the app's process and leaves the device's network if the app could not.
//
// Over a WlanPort: native_wifi_connect.cpp's is Windows' Native Wifi API, test/wifi_connect_test.cpp's
// a stand-in, so the decisions are tested without touching a real adapter. No lock: the caller
// (HostWifiConnection's natives) holds one around every call; waiting for the app's network to drop is
// the port's alone (WlanPort::wait_lost), so it holds none.
#pragma once

#include <chrono>
#include <functional>
#include <string>
#include <vector>

#include "wifi_profile.h"

namespace winapk::host::wifi {

// How a join ended: com.macapk.loader.HostWifiConnection.CONNECTED and its failures. kNoAddress: the
// network was joined but the PC got no address on it in time (Android's IP provisioning failing), so
// it was left again and the app never saw it as available.
enum class Outcome {
    kConnected = 0,
    kNoAdapter = 1,
    kInvalid = 2,
    kRefused = 3,
    kFailed = 4,
    kTimedOut = 5,
    kNoAddress = 6,
};

// The interface's connection as Windows reports it.
struct Current {
    bool known = false;       // false: the query failed (no location access, no interface)
    bool connected = false;
    bool temporary = false;   // a temporary profile's, not one of the user's saved networks
    std::string profile;      // UTF-8
    bool connecting = false;  // an attempt is under way (associating, authenticating, discovering)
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
    // Whether the connection connect_temporary made is up (Windows' notifications say so).
    virtual bool ours_up() = 0;
    // Waits up to `timeout_ms` for that connection to drop; true when it has.
    virtual bool wait_lost(int timeout_ms) = 0;
    // Waits up to `timeout_ms` for the interface to have an address on the network just joined (DHCP
    // done), as Android calls onAvailable only once the network is provisioned; false when it got none
    // in time or the network dropped meanwhile.
    virtual bool wait_address(int timeout_ms) = 0;
    virtual bool connect_saved(const std::string& profile) = 0;
    virtual bool disconnect() = 0;
    // The watchdog of the app's process (wifi_guard.h): started, or started again with what it must
    // know now, before every join (`names`: this session's temporary profiles; `previous`: the saved
    // network to go back to, or empty); stopped once the PC is back on its own network.
    virtual void guard(const std::vector<std::string>& names, const std::string& previous) = 0;
    virtual void unguard() = 0;
    // A join that timed out may still succeed: the port then calls Session::late_connected(name), not
    // from inside a Windows callback. Empty: no such join.
    virtual void watch_late(const std::string& name) = 0;
};

inline bool is_one_of(const std::vector<std::string>& names, const std::string& name) {
    for (const std::string& n : names)
        if (n == name) return true;
    return false;
}

// Whether the PC is on one of the app's networks now.
inline bool on_ours(WlanPort& p, const Current& c, const std::vector<std::string>& names) {
    if (p.ours_up()) return true;
    return c.known && c.connected && c.temporary && is_one_of(names, c.profile);
}

// Off the app's network and back on `previous` (empty: Windows' auto-connect picks). The app's network
// is left first and the saved one joined after, so a saved network out of range never leaves the PC on
// the device's.
inline void go_back(WlanPort& p, const std::string& previous) {
    p.disconnect();
    if (!previous.empty()) p.connect_saved(previous);
}

// The PC off the app's networks (`names`) and back on `previous`. `attempt_pending`: a join of ours may
// still be under way (it timed out), so an attempt in progress is taken as ours and stopped. A network
// the user chose meanwhile is kept.
inline void leave_network(WlanPort& p, const std::vector<std::string>& names, const std::string& previous,
                          bool attempt_pending) {
    const Current c = p.current();
    if (on_ours(p, c, names) || (attempt_pending && c.known && c.connecting)) {
        go_back(p, previous);
        return;
    }
    if (!previous.empty() && c.known && !c.connected && !c.connecting) p.connect_saved(previous);
}

// The watchdog's decision once the app's process has ended without giving the network back. An
// attempt still under way is waited for (up to `settle_ms`, `pause` between looks) and then stopped
// if it has not ended, as Android drops a dead app's request; the PC leaves the app's network for
// `previous`. True when it left one.
inline bool leave_after_exit(WlanPort& p, const std::vector<std::string>& names, const std::string& previous,
                             int settle_ms, const std::function<void(int)>& pause) {
    constexpr int kStepMs = 250;
    for (int waited = 0;; waited += kStepMs) {
        const Current c = p.current();
        if (on_ours(p, c, names)) {
            go_back(p, previous);
            return true;
        }
        if (!(c.known && c.connecting)) return false;
        if (waited >= settle_ms) {
            go_back(p, previous);
            return true;
        }
        pause(kStepMs);
    }
}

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
            names_.clear();
            owns_ = true;
        }
        const std::string name = profile_name(n);
        if (!is_one_of(names_, name)) names_.push_back(name);
        stray_.clear();
        stray_previous_.clear();
        port_.watch_late("");
        // Before the join, so an app that dies during it is covered too.
        port_.guard(names_, previous_);
        const auto start = std::chrono::steady_clock::now();
        Outcome o = port_.connect_temporary(profile_xml(n, port_.advertised(n.ssid)), name, bssid, n.hidden,
                                            timeout_ms);
        if (o == Outcome::kConnected) {
            const long long spent =
                std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start)
                    .count();
            const int left = timeout_ms > spent ? static_cast<int>(timeout_ms - spent) : 0;
            if (!port_.wait_address(left)) o = Outcome::kNoAddress;
        }
        if (o != Outcome::kConnected) abandon(name, o == Outcome::kTimedOut);
        return o;
    }

    // Back to the network in use before the first join: joined again by name when it was a saved one,
    // else the app's network is left and Windows' own auto-connect picks. When the app's network has
    // dropped already, the remembered one is joined only while Windows has joined none, so a network the
    // user chose meanwhile is kept. False when this session holds nothing.
    bool restore() {
        if (!owns_) return false;
        leave_network(port_, names_, previous_, false);
        clear();
        if (stray_.empty()) port_.unguard();
        return true;
    }

    // Windows reports that `name`, a join that had timed out, succeeded after all: the PC leaves it.
    void late_connected(const std::string& name) {
        if (stray_.empty() || name != stray_) return;
        const std::vector<std::string> names{stray_};
        const std::string previous = stray_previous_;
        stray_.clear();
        stray_previous_.clear();
        port_.watch_late("");
        if (owns_) return;  // a newer join holds the PC: its own restore covers it
        leave_network(port_, names, previous, false);
        port_.unguard();
    }

    bool owns() const { return owns_; }
    const std::string& previous() const { return previous_; }
    const std::string& stray() const { return stray_; }

private:
    // A join that did not end connected: the PC back where it was; one that timed out is watched in
    // case Windows completes it late (and the watchdog stays meanwhile).
    void abandon(const std::string& name, bool timed_out) {
        // Watched first, so a success that lands while the PC leaves is reported, not lost.
        if (timed_out) {
            stray_ = name;
            stray_previous_ = previous_;
            port_.watch_late(name);
        }
        leave_network(port_, names_, previous_, timed_out);
        clear();
        if (!timed_out) port_.unguard();
    }

    void clear() {
        owns_ = false;
        previous_.clear();
        names_.clear();
    }

    WlanPort& port_;
    bool owns_ = false;
    std::string previous_;
    std::vector<std::string> names_;  // the temporary profiles joined while this session holds the PC
    std::string stray_;               // a join that timed out, should Windows complete it late
    std::string stray_previous_;
};

}  // namespace winapk::host::wifi

// wifi_connect_test.cpp -- winapk-wifi-connect-test: joining a Wi-Fi network for an app
// (host/wifi_profile.h, host/wifi_session.h) over a stand-in for Windows' WLAN service. No adapter is
// touched and no Windows call is made.
//
//   winapk-wifi-connect-test

#include <cstdio>
#include <string>
#include <vector>

#include "wifi_session.h"

namespace {

int g_failures = 0;

void check(const char* what, bool ok) {
    std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
    if (!ok) ++g_failures;
}

bool has(const std::string& s, const std::string& part) { return s.find(part) != std::string::npos; }

using namespace winapk::host::wifi;

// Windows' WLAN service as the test sets it up; what the session asked of it, in order, in `calls`.
struct FakeWlan : WlanPort {
    bool adapter = true;
    Current now{true, true, false, "Home"};
    Advertised listed;
    Outcome answer = Outcome::kConnected;
    bool up = false;
    std::string last_xml;
    std::vector<std::string> calls;

    bool has_interface() override { return adapter; }
    Current current() override { return now; }
    Advertised advertised(const std::string&) override { return listed; }
    Outcome connect_temporary(const std::string& xml, const std::string& name, const unsigned char* bssid, bool,
                              int) override {
        last_xml = xml;
        calls.push_back("temporary " + name + (bssid ? " bssid" : ""));
        up = answer == Outcome::kConnected;
        if (answer != Outcome::kRefused) now = up ? Current{true, true, true, name} : Current{true, false, false, ""};
        return answer;
    }
    bool ours_up() override { return up; }
    bool wait_lost(int) override { return !up; }
    bool connect_saved(const std::string& profile) override {
        calls.push_back("saved " + profile);
        now = {true, true, false, profile};
        up = false;
        return true;
    }
    bool disconnect() override {
        calls.push_back("disconnect");
        now = {true, false, false, ""};
        up = false;
        return true;
    }
};

Network net(const std::string& ssid, Security s, const std::string& key = "") {
    Network n;
    n.ssid = ssid;
    n.security = s;
    n.passphrase = key;
    return n;
}

void profile_tests() {
    std::printf("the temporary profile\n");
    const std::string wpa2 = profile_xml(net("Robot-1A2B", Security::kPsk, "12345678"), {});
    check("WPA2 personal with AES when the network is not listed",
          has(wpa2, "<authentication>WPA2PSK</authentication><encryption>AES</encryption>"));
    check("the passphrase as a pass phrase", has(wpa2, "<keyType>passPhrase</keyType>") &&
                                                 has(wpa2, "<keyMaterial>12345678</keyMaterial>"));
    check("the SSID in hex and by name", has(wpa2, "<hex>526F626F742D31413242</hex><name>Robot-1A2B</name>"));
    check("never joined by Windows on its own", has(wpa2, "<connectionMode>manual</connectionMode>"));
    check("a broadcast network is not marked hidden", !has(wpa2, "nonBroadcast"));

    Network hidden = net("Cam", Security::kOpen);
    hidden.hidden = true;
    const std::string open = profile_xml(hidden, {});
    check("open: no key", has(open, "<authentication>open</authentication><encryption>none</encryption>") &&
                              !has(open, "sharedKey"));
    check("a hidden network is probed for", has(open, "<nonBroadcast>true</nonBroadcast>"));

    check("WPA3 personal", has(profile_xml(net("N", Security::kSae, "password1"), {}), "<authentication>WPA3SAE<"));
    check("Enhanced Open", has(profile_xml(net("N", Security::kOwe), {}), "<authentication>OWE</authentication>"));
    check("an old device's WPA hotspot with TKIP, as listed",
          has(profile_xml(net("OBD", Security::kPsk, "12345678"), {true, kAuthWpaPsk, kCipherTkip}),
              "<authentication>WPAPSK</authentication><encryption>TKIP</encryption>"));
    check("WPA2 with TKIP, as listed",
          has(profile_xml(net("OBD", Security::kPsk, "12345678"), {true, kAuthRsnaPsk, kCipherTkip}),
              "<encryption>TKIP</encryption>"));
    const std::string key(64, 'a');
    check("64 hex digits are the raw key", has(profile_xml(net("N", Security::kPsk, key), {}), "networkKey"));
    const std::string odd = profile_xml(net("a<b&\"c'", Security::kPsk, "p<&>pass"), {});
    check("XML's special characters escaped in the name and the key",
          has(odd, "<name>a&lt;b&amp;&quot;c&apos;</name>") && has(odd, "p&lt;&amp;&gt;pass"));
    check("an SSID with a control character is named by its hex",
          profile_name(net(std::string("a\x01", 2), Security::kOpen)) == "6101");

    std::printf("what Windows could not join\n");
    check("an empty SSID", !valid(net("", Security::kOpen)));
    check("an SSID over 32 bytes", !valid(net(std::string(33, 'x'), Security::kOpen)));
    check("32 bytes is fine", valid(net(std::string(32, 'x'), Security::kOpen)));
    check("WPA2 with a 7-character passphrase", !valid(net("N", Security::kPsk, "1234567")));
    check("WPA2 with a 64-character passphrase that is not hex", !valid(net("N", Security::kPsk, std::string(64, 'z'))));
    check("WPA2 with a non-ASCII passphrase", !valid(net("N", Security::kPsk, "p\xC3\xA4ssword")));
    check("WPA3 with a raw key", !valid(net("N", Security::kSae, key)));
    check("open with a key", !valid(net("N", Security::kOpen, "12345678")));
}

void session_tests() {
    std::printf("the session: the network before, and back\n");
    {
        FakeWlan w;
        Session s(w);
        check("joined", s.connect(net("Robot", Security::kOpen), nullptr, 1000) == Outcome::kConnected);
        check("the saved network in use is remembered", s.previous() == "Home" && s.owns());
        check("the temporary profile is named after the SSID", w.calls.back() == "temporary Robot");
        check("released: the saved network joined again", s.restore() && w.calls.back() == "saved Home");
        check("a second release does nothing", !s.restore() && w.calls.size() == 2);
    }
    {
        FakeWlan w;
        Session s(w);
        const unsigned char mac[6] = {1, 2, 3, 4, 5, 6};
        s.connect(net("Robot", Security::kOpen), mac, 1000);
        check("a BSSID limits the join", w.calls.back() == "temporary Robot bssid");
        s.connect(net("Robot-2", Security::kOpen), nullptr, 1000);
        check("a second join keeps the network from before the first", s.previous() == "Home");
        s.restore();
        check("and goes back to it", w.calls.back() == "saved Home");
    }
    {
        FakeWlan w;
        w.answer = Outcome::kFailed;
        Session s(w);
        check("a wrong passphrase fails", s.connect(net("Robot", Security::kPsk, "12345678"), nullptr, 1000) ==
                                              Outcome::kFailed);
        check("and the PC is back on its network", w.calls.back() == "saved Home" && !s.owns());
    }
    {
        FakeWlan w;
        w.answer = Outcome::kRefused;
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        check("refused at once: the network in use is left alone", w.calls.size() == 1 && !s.owns());
    }
    {
        FakeWlan w;
        w.now = {false, false, false, ""};  // withheld: no location access
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        check("the network before not known", s.previous().empty());
        s.restore();
        check("released: the app's network left, Windows' auto-connect picks", w.calls.back() == "disconnect");
    }
    {
        FakeWlan w;
        w.now = {true, true, true, "Other program"};
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        check("another program's temporary network cannot be joined again by name", s.previous().empty());
    }
    {
        FakeWlan w;
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        w.up = false;  // the device was switched off
        w.now = {true, false, false, ""};
        s.restore();
        check("the device's network dropped: the saved one joined again", w.calls.back() == "saved Home");
    }
    {
        FakeWlan w;
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        w.up = false;
        w.now = {true, true, false, "Cafe"};  // the user picked a network meanwhile
        s.restore();
        check("a network the user chose meanwhile is kept", w.calls.back() == "temporary Robot");
    }
    {
        FakeWlan w;
        w.adapter = false;
        Session s(w);
        check("no Wi-Fi adapter", s.connect(net("Robot", Security::kOpen), nullptr, 1000) == Outcome::kNoAdapter &&
                                      w.calls.empty() && !s.owns());
        w.adapter = true;
        check("a network Windows could not join is not tried",
              s.connect(net("Robot", Security::kPsk, "short"), nullptr, 1000) == Outcome::kInvalid && w.calls.empty());
    }
}

}  // namespace

int main() {
    profile_tests();
    session_tests();
    std::printf(g_failures == 0 ? "ALL PASSED\n" : "FAILED: %d\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}

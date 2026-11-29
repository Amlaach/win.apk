// wifi_connect_test.cpp -- winapk-wifi-connect-test: joining a Wi-Fi network for an app
// (host/wifi_profile.h, host/wifi_session.h) and the watchdog that gives the PC its network back when the
// app's process ends (host/wifi_guard.h), over a stand-in for Windows' WLAN service. No adapter is touched
// and no Wi-Fi call is made: the watchdog test starts this program again as the watchdog (over the
// stand-in) and as the "app" whose process it kills.
//
//   winapk-wifi-connect-test

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include <windows.h>

#include "wifi_guard.h"
#include "wifi_session.h"

namespace {

int g_failures = 0;

void check(const char* what, bool ok) {
    std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
    if (!ok) ++g_failures;
}

bool has(const std::string& s, const std::string& part) { return s.find(part) != std::string::npos; }

using namespace winapk::host::wifi;

std::string joined(const std::vector<std::string>& v, const char* sep) {
    std::string s;
    for (size_t i = 0; i < v.size(); ++i) s += (i ? sep : "") + v[i];
    return s;
}

// Windows' WLAN service as the test sets it up; what the session asked of it, in order: in `calls` what
// changes the PC's Wi-Fi, in `guards` what it did with the watchdog.
struct FakeWlan : WlanPort {
    bool adapter = true;
    Current now{true, true, false, "Home"};
    Advertised listed;
    Outcome answer = Outcome::kConnected;
    bool up = false;
    bool address = true;     // DHCP gives the interface an address on the app's network
    int address_waits = 0;
    std::string last_xml;
    std::vector<std::string> calls;
    std::vector<std::string> guards;
    std::string late;        // the join watched for a late success

    bool has_interface() override { return adapter; }
    Current current() override { return now; }
    Advertised advertised(const std::string&) override { return listed; }
    Outcome connect_temporary(const std::string& xml, const std::string& name, const unsigned char* bssid, bool,
                              int) override {
        last_xml = xml;
        calls.push_back("temporary " + name + (bssid ? " bssid" : ""));
        up = answer == Outcome::kConnected;
        if (answer == Outcome::kConnected) now = Current{true, true, true, name};
        else if (answer == Outcome::kTimedOut) now = Current{true, false, false, "", true};  // still associating
        else if (answer != Outcome::kRefused) now = Current{true, false, false, ""};
        return answer;
    }
    bool ours_up() override { return up; }
    bool wait_lost(int) override { return !up; }
    bool wait_address(int) override {
        ++address_waits;
        return address;
    }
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
    void guard(const std::vector<std::string>& names, const std::string& previous) override {
        guards.push_back("guard " + joined(names, ",") + "|" + previous);
    }
    void unguard() override { guards.push_back("unguard"); }
    void watch_late(const std::string& name) override { late = name; }

    std::string tail(size_t n) const {
        std::vector<std::string> t(calls.end() - static_cast<long>(std::min(n, calls.size())), calls.end());
        return joined(t, ";");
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
        check("the watchdog started before the join, told the network and the one to go back to",
              w.guards.size() == 1 && w.guards[0] == "guard Robot|Home");
        check("onAvailable only once the interface has an address", w.address_waits == 1);
        check("released: the app's network left, then the saved one joined again",
              s.restore() && w.tail(2) == "disconnect;saved Home");
        check("and the watchdog stopped", w.guards.back() == "unguard");
        const size_t n = w.calls.size();
        check("a second release does nothing", !s.restore() && w.calls.size() == n);
    }
    {
        FakeWlan w;
        Session s(w);
        const unsigned char mac[6] = {1, 2, 3, 4, 5, 6};
        s.connect(net("Robot", Security::kOpen), mac, 1000);
        check("a BSSID limits the join", w.calls.back() == "temporary Robot bssid");
        s.connect(net("Robot-2", Security::kOpen), nullptr, 1000);
        check("a second join keeps the network from before the first", s.previous() == "Home");
        check("the watchdog knows both networks", w.guards.back() == "guard Robot,Robot-2|Home");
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
        check("and the watchdog stopped", w.guards.back() == "unguard" && w.late.empty());
    }
    {
        FakeWlan w;
        w.answer = Outcome::kRefused;
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        check("refused at once: the network in use is left alone", w.calls.size() == 1 && !s.owns());
        check("and the watchdog stopped", w.guards.back() == "unguard");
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
                                      w.calls.empty() && !s.owns() && w.guards.empty());
        w.adapter = true;
        check("a network Windows could not join is not tried",
              s.connect(net("Robot", Security::kPsk, "short"), nullptr, 1000) == Outcome::kInvalid &&
                  w.calls.empty() && w.guards.empty());
    }

    std::printf("onAvailable after the address (DHCP)\n");
    {
        FakeWlan w;
        w.address = false;  // the device's DHCP never answers
        Session s(w);
        check("joined but no address: not available",
              s.connect(net("Robot", Security::kOpen), nullptr, 1000) == Outcome::kNoAddress);
        check("and the PC is back on its network", w.tail(2) == "disconnect;saved Home" && !s.owns());
        check("and the watchdog stopped", w.guards.back() == "unguard");
    }

    std::printf("a join that timed out, then succeeded\n");
    {
        FakeWlan w;
        w.answer = Outcome::kTimedOut;
        Session s(w);
        check("timed out", s.connect(net("Robot", Security::kOpen), nullptr, 1000) == Outcome::kTimedOut);
        check("the attempt still under way is stopped and the saved network joined",
              w.tail(2) == "disconnect;saved Home" && !s.owns());
        check("the join is watched for a late success, the watchdog kept",
              s.stray() == "Robot" && w.late == "Robot" && w.guards.back() == "guard Robot|Home");
        // Windows completes it anyway.
        w.now = {true, true, true, "Robot"};
        w.up = true;
        s.late_connected("Other");
        check("another network's success is not ours", w.now.profile == "Robot" && s.stray() == "Robot");
        s.late_connected("Robot");
        check("the late success is left again for the saved network", w.tail(2) == "disconnect;saved Home");
        check("then nothing is watched and the watchdog stops",
              s.stray().empty() && w.late.empty() && w.guards.back() == "unguard");
    }
    {
        FakeWlan w;
        w.answer = Outcome::kTimedOut;
        w.now = {false, false, false, ""};  // withheld: the network before not known
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        w.now = {false, false, false, ""};
        w.up = true;  // the notifications say it is up
        s.late_connected("Robot");
        check("no network known before: the late join is left for Windows' auto-connect",
              w.calls.back() == "disconnect");
    }
    {
        FakeWlan w;
        w.answer = Outcome::kTimedOut;
        Session s(w);
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);
        w.answer = Outcome::kConnected;
        s.connect(net("Robot", Security::kOpen), nullptr, 1000);  // the app asked again, and it worked
        const size_t n = w.calls.size();
        s.late_connected("Robot");
        check("a newer join of the same network is the app's: not left", w.calls.size() == n && s.owns());
    }

    std::printf("the watchdog's decision once the app is gone\n");
    int pauses = 0;
    auto pause = [&](int) { ++pauses; };
    {
        FakeWlan w;
        w.now = {true, true, true, "Robot"};
        check("on the app's network: left", leave_after_exit(w, {"Robot"}, "Home", 1000, pause) &&
                                                w.tail(2) == "disconnect;saved Home");
    }
    {
        FakeWlan w;
        w.now = {true, true, false, "Cafe"};
        check("on a network the user chose: kept", !leave_after_exit(w, {"Robot"}, "Home", 1000, pause) &&
                                                       w.calls.empty());
    }
    {
        FakeWlan w;
        w.now = {true, true, true, "Other program"};
        check("another program's temporary network: kept",
              !leave_after_exit(w, {"Robot"}, "Home", 1000, pause) && w.calls.empty());
    }
    {
        FakeWlan w;
        w.now = {false, false, false, ""};
        w.up = true;  // --up: the runtime knew it was up; the watchdog's notifications since
        check("withheld, but up: left", leave_after_exit(w, {"Robot"}, "", 1000, pause) &&
                                            w.calls.back() == "disconnect");
    }
    {
        // A join the app started is still under way when it dies, and succeeds.
        struct Late : FakeWlan {
            int looks = 0;
            Current current() override {
                if (++looks == 3) now = {true, true, true, "Robot"};
                return now;
            }
        } w;
        w.now = {true, false, false, "", true};
        pauses = 0;
        check("a join still under way is waited for, then left",
              leave_after_exit(w, {"Robot"}, "Home", 5000, pause) && w.tail(2) == "disconnect;saved Home" &&
                  pauses == 2);
    }
    {
        FakeWlan w;
        w.now = {true, false, false, "", true};  // associating, forever
        pauses = 0;
        check("a join that never ends is stopped after the wait",
              leave_after_exit(w, {"Robot"}, "Home", 1000, pause) && w.tail(2) == "disconnect;saved Home" &&
                  pauses == 4);
    }
}

// ---- the watchdog as a process ------------------------------------------------------

std::wstring self_path() {
    wchar_t b[MAX_PATH * 4];
    const DWORD n = GetModuleFileNameW(nullptr, b, MAX_PATH * 4);
    return std::wstring(b, n);
}

// This program again as the watchdog, over a stand-in on the app's network: what it did, on stdout.
int guard_child(int argc, wchar_t** argv) {
    GuardArgs a;
    if (!parse_guard_args(argc, argv, &a)) return 2;
    FakeWlan w;
    w.now = {true, true, true, a.names.back()};
    const int code = run_guard(a, w, 1000);
    std::printf("%s|%s", joined(a.names, ",").c_str(), w.tail(2).c_str());
    std::fflush(stdout);
    return code;
}

PROCESS_INFORMATION start_sleeper() {
    std::wstring cmd = L"\"" + self_path() + L"\" --sleep";
    STARTUPINFOW si{};
    si.cb = sizeof si;
    PROCESS_INFORMATION pi{};
    CreateProcessW(nullptr, &cmd[0], nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi);
    return pi;
}

void process_tests() {
    std::printf("the watchdog: the app's process killed\n");
    const std::string odd = "a\" --previous \"x y\\";  // a name that would split a command line
    std::string back;
    check("a name survives the command line as hex", from_hex_arg(hex_arg(odd), &back) && back == odd &&
                                                         guard_tail(L"{0}", {odd}, "Home", false).find(L'"') ==
                                                             std::wstring::npos);

    PROCESS_INFORMATION app = start_sleeper();
    check("the stand-in app started", app.hProcess != nullptr);
    if (!app.hProcess) return;
    SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, TRUE};
    HANDLE rd = nullptr, wr = nullptr;
    CreatePipe(&rd, &wr, &sa, 0);
    SetHandleInformation(rd, HANDLE_FLAG_INHERIT, 0);
    HANDLE guard = spawn_guard(self_path(), guard_tail(L"{00000000-0000-0000-0000-000000000000}", {"Robot", odd},
                                                       "Home", true),
                               app.hProcess, wr);
    CloseHandle(wr);
    check("the watchdog started and is watching", guard != nullptr);
    if (!guard) {
        TerminateProcess(app.hProcess, 1);
        return;
    }
    check("it waits while the app runs", WaitForSingleObject(guard, 300) == WAIT_TIMEOUT);
    TerminateProcess(app.hProcess, 1);  // a crash, or Task Manager
    check("it ends once the app is killed", WaitForSingleObject(guard, 10000) == WAIT_OBJECT_0);
    DWORD code = 99;
    GetExitCodeProcess(guard, &code);
    std::string out;
    char buf[512];
    DWORD got = 0;
    while (ReadFile(rd, buf, sizeof buf, &got, nullptr) && got) out.append(buf, got);
    check("it left the app's network for the saved one", code == 1 && has(out, "|disconnect;saved Home"));
    check("it was told every network of the app, intact", has(out, "Robot," + odd + "|"));
    CloseHandle(rd);
    CloseHandle(guard);
    CloseHandle(app.hProcess);
    CloseHandle(app.hThread);

    PROCESS_INFORMATION app2 = start_sleeper();
    HANDLE guard2 = spawn_guard(self_path(), guard_tail(L"{0}", {"Robot"}, "", false), app2.hProcess);
    stop_guard(&guard2);
    check("stopped once the app gave the network back", guard2 == nullptr);
    TerminateProcess(app2.hProcess, 0);
    CloseHandle(app2.hProcess);
    CloseHandle(app2.hThread);
}

}  // namespace

int main(int argc, char** argv) {
    // The arguments this program is started again with are ASCII (hex, numbers, a GUID).
    std::vector<std::wstring> wide;
    for (int i = 0; i < argc; ++i) wide.emplace_back(argv[i], argv[i] + std::strlen(argv[i]));
    std::vector<wchar_t*> wargv;
    for (std::wstring& w : wide) wargv.push_back(&w[0]);
    if (argc >= 2 && wide[1] == L"--sleep") {
        Sleep(60000);
        return 0;
    }
    if (argc >= 2 && wide[1] == L"wifi-guard") return guard_child(argc, wargv.data());
    profile_tests();
    session_tests();
    process_tests();
    std::printf(g_failures == 0 ? "ALL PASSED\n" : "FAILED: %d\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}

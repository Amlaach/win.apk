// third_party_stores.h -- stores of other people that Win.apk can show beside its own Store and Google Play.
//
// A third-party store is an Android app that installs apps: anyone can publish in it and little is checked. So
// each is off until the user turns it on (Settings > Stores, or the installer's page), with a warning. Turned on,
// it is in the navigation pane under Google Play and opens inside the library window as Google Play does; with
// the store app not installed yet, its item shows where to get it.
//
// What a store's app may do once it is on, decided by the install helper (launcher_main.cpp, helper_main) and
// never by the app's own process:
//   - The store app is the real one only when its APK is signed by the certificate below (`signer`, the SHA-256
//     of the DER certificate). A copy signed by anyone else is an ordinary app.
//   - Its installs go on without the "Do you want to install this app?" question, as a phone's store installs
//     what the user tapped, with the install window's progress and its end (Open, Done). It still asks
//     (quiet_install below) for an app that asks for a permission a phone guards behind its own Settings switch
//     or that reads messages and calls, and when installs follow each other faster than a person taps.
//   - An update signed by another key than the installed app's warns as for every installer (update_signer.h),
//     and is never installed without that question.
//   - The apps it installs report it as their installer (getInstallSourceInfo), as on a phone, even while
//     Settings > Apps > "Report Google Play as the installer" is on: WINAPK_SELF_REPORTING_INSTALLERS.
//
// No Windows call here, so that test/launcher_state_test.cpp checks it.

#pragma once

#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>

#include "update_signer.h"  // split_list

namespace winapk::launcher {

struct ThirdPartyStore {
    const wchar_t* id;      // its setting: HKCU\Software\Win.apk Store<id> (DWORD, absent = off)
    const char* package;    // the store app's package
    const wchar_t* name;    // its name in the pane (English; the Hebrew is in the launcher's strings)
    const wchar_t* site;    // where the store app is downloaded from
    const char* signer;     // SHA-256 of its signing certificate, lowercase hex
};

// OgenPlay (com.ogenplay.app), https://ogenplay.com/: a Hebrew store of apps uploaded by their developers.
// Its certificate (keytool -printcert -jarfile, version 1.3) is CN=Ogen Play, O=Ogen Play, C=IL, valid 2026-2076.
inline constexpr ThirdPartyStore kThirdPartyStores[] = {
    {L"OgenPlay", "com.ogenplay.app", L"OgenPlay", L"https://ogenplay.com/apps/com.ogenplay.app",
     "51a8afa837a7414459acf789f8380ae37c115c8986bca960b8144a132834e0e1"},
};
inline constexpr size_t kThirdPartyStoreCount = sizeof(kThirdPartyStores) / sizeof(kThirdPartyStores[0]);

// The store whose app is `pkg`, or null.
inline const ThirdPartyStore* third_party_store_of(const std::string& pkg) {
    for (const ThirdPartyStore& s : kThirdPartyStores)
        if (pkg == s.package) return &s;
    return nullptr;
}

// The stores' packages, comma-separated: WINAPK_SELF_REPORTING_INSTALLERS.
inline std::string self_reporting_installers() {
    std::string out;
    for (const ThirdPartyStore& s : kThirdPartyStores) out += (out.empty() ? "" : ",") + std::string(s.package);
    return out;
}

// Whether `signers` (ApkCheck's SIGNER) holds `want`.
inline bool signed_by(const std::string& signers, const std::string& want) {
    const std::vector<std::string> s = split_list(signers);
    return !want.empty() && std::find(s.begin(), s.end(), want) != s.end();
}

// The permissions a phone does not grant at install with the app's other ones: those behind a Settings switch
// of their own (all files, display over other apps, install apps, notification access...) and the ones that
// read messages and calls. A store's install of an app asking for one asks the user first.
inline bool sensitive_permission(const std::string& p) {
    static const char* const kSensitive[] = {
        "android.permission.MANAGE_EXTERNAL_STORAGE",     "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.REQUEST_INSTALL_PACKAGES",    "android.permission.BIND_ACCESSIBILITY_SERVICE",
        "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", "android.permission.BIND_DEVICE_ADMIN",
        "android.permission.BIND_VPN_SERVICE",            "android.permission.PACKAGE_USAGE_STATS",
        "android.permission.WRITE_SETTINGS",              "android.permission.READ_SMS",
        "android.permission.RECEIVE_SMS",                 "android.permission.SEND_SMS",
        "android.permission.READ_CALL_LOG",
    };
    for (const char* s : kSensitive)
        if (p == s) return true;
    return false;
}

inline std::vector<std::string> sensitive_permissions(const std::string& csv) {
    std::vector<std::string> out;
    for (const std::string& p : split_list(csv))
        if (sensitive_permission(p)) out.push_back(p);
    return out;
}

// Installs a store makes without asking come one at a time, as a person taps them: one sooner than this after
// the store's last asks first.
constexpr uint64_t kQuietInstallGapMs = 60'000;

// Why a store's install asks the user although it could go on without the question.
// kAskUnsigned: who signed the file (or the installed copy it replaces) could not be read; set by the helper.
enum class QuietInstall { kYes, kAskPermissions, kAskTooSoon, kAskUnsigned };

// `last_ms`: when the store's previous install went on (0: never); `now_ms`: now; `permissions`: the app's.
inline QuietInstall quiet_install(uint64_t last_ms, uint64_t now_ms, const std::string& permissions) {
    if (!sensitive_permissions(permissions).empty()) return QuietInstall::kAskPermissions;
    if (last_ms != 0 && now_ms >= last_ms && now_ms - last_ms < kQuietInstallGapMs) return QuietInstall::kAskTooSoon;
    return QuietInstall::kYes;
}

}  // namespace winapk::launcher

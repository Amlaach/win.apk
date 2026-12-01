// update_signer.h -- whether a file may replace an installed app, by who signed the two (ApkCheck's SIGNER and
// PAST lines: the SHA-256 of each certificate, lowercase hex, comma-separated).
//
// An app asking to install (the install helper, launcher_main.cpp helper_main) gets an update signed by another key
// refused, as PackageManagerService refuses it (INSTALL_FAILED_UPDATE_INCOMPATIBLE); a file the user opened asks the
// user instead (install_probed). A file whose signature does not verify has no SIGNER: the callers handle that
// before asking here.
//
// No Windows call here, so that test/launcher_state_test.cpp checks it.

#pragma once

#include <algorithm>
#include <string>
#include <vector>

namespace winapk::launcher {

// The comma-separated list `csv` (ApkCheck's SIGNER and PAST lines), without empty items.
inline std::vector<std::string> split_list(const std::string& csv) {
    std::vector<std::string> out;
    size_t at = 0;
    while (at <= csv.size()) {
        size_t end = csv.find(',', at);
        if (end == std::string::npos) end = csv.size();
        if (end > at) out.push_back(csv.substr(at, end - at));
        at = end + 1;
    }
    return out;
}

// Whether an update keeps its signer (PackageManagerService, ReconcilePackageUtils): the new APK is signed by a
// signer of the installed one or by one it rotated away from, or the new APK's lineage names the installed
// signer (a key rotation the update ships). Unknown on either side (no signer read) is not a refusal here: the
// callers refuse or ask about a file whose signature does not verify before they get here.
inline bool signer_continues(const std::string& installed, const std::string& installed_past,
                             const std::string& incoming, const std::string& incoming_past) {
    const std::vector<std::string> have = split_list(installed), have_past = split_list(installed_past),
                                   now = split_list(incoming), now_past = split_list(incoming_past);
    if (have.empty() || now.empty()) return true;
    auto in = [](const std::vector<std::string>& v, const std::string& x) {
        return std::find(v.begin(), v.end(), x) != v.end();
    };
    for (const std::string& s : now)
        if (in(have, s) || in(have_past, s)) return true;
    for (const std::string& s : have)
        if (in(now_past, s)) return true;
    return false;
}

}  // namespace winapk::launcher

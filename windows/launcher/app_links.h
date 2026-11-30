// App Links opened outside the app (GitHub #348): what the launcher needs to hand a link to its app.
//
// On a phone an App Link (an https link on a domain an installed app verified, android:autoVerify) clicked
// anywhere starts that app with ACTION_VIEW: an e-mail sign-in link (Firebase's email-link sign-in) reaches
// the app, which reads its one-time code. Windows sends every https link to the default browser, and gives
// a desktop program no way to take one domain's links (its "apps for websites" need the site's own
// windows-app-web-link file, which an Android app's site does not have), so the link loaded as a page and the
// user saw the site's 404.
//
// Settings > Links > "Open a link..." takes such a link pasted by hand: the apps whose applinks.txt (AppMeta's:
// each autoVerify host with the path prefixes its filters take) covers its host are asked, in turn, whether
// they take it (winapk-runtime --app-links <apk> check, AppLinks.outsideCheck: one of the app's filters takes
// the URL and the site's assetlinks.json names the app, the same rules as a device's verifier); the one that
// does opens it, started with WINAPK_VIEW_URL or handed the link while it runs (its host-urls folder), as a
// phone delivers a browser's ACTION_VIEW. Win.apk.exe --run <app> --view <url> does the same.
//
// What is here is the part with no Windows in it, for test/launcher_state_test.cpp: a link's host, which
// declared hosts cover it, and applinks.txt.
#pragma once

#include <string>
#include <vector>

namespace winapk::launcher::app_links {

inline char lower_ascii(char c) { return c >= 'A' && c <= 'Z' ? static_cast<char>(c - 'A' + 'a') : c; }

inline std::string lower(std::string s) {
    for (char& c : s) c = lower_ascii(c);
    return s;
}

// The host of an http or https URL, lower-cased, without user info or port; empty for anything else.
inline std::string host_of(const std::string& url) {
    const std::string l = lower(url.substr(0, 8));
    size_t start = 0;
    if (l.rfind("https://", 0) == 0) start = 8;
    else if (l.rfind("http://", 0) == 0) start = 7;
    else return {};
    size_t end = url.find_first_of("/?#", start);
    if (end == std::string::npos) end = url.size();
    std::string auth = url.substr(start, end - start);
    const size_t at = auth.rfind('@');
    if (at != std::string::npos) auth = auth.substr(at + 1);
    if (!auth.empty() && auth[0] == '[') return {};  // an IP literal: no app declares one
    const size_t colon = auth.find(':');
    if (colon != std::string::npos) auth = auth.substr(0, colon);
    while (!auth.empty() && auth.back() == '.') auth.pop_back();
    for (char c : auth) {
        const bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' ||
                        c == '.' || c == '_';
        if (!ok) return {};
    }
    return lower(auth);
}

// Whether a declared host ("a.example.com", or "*.example.com": the domain and every name under it, as
// AOSP's IntentFilter.AuthorityEntry and AppLinks.domainsFor take a wildcard) covers `host`.
inline bool host_covered(const std::string& host, const std::string& declared) {
    const std::string h = lower(host), d = lower(declared);
    if (h.empty() || d.empty()) return false;
    if (d.rfind("*.", 0) == 0) {
        const std::string base = d.substr(2);
        return h == base || (h.size() > base.size() + 1 && h.compare(h.size() - base.size(), base.size(), base) == 0 &&
                             h[h.size() - base.size() - 1] == '.');
    }
    return h == d;
}

// One App Link an app declares: its host ("*.example.com" for the domain and the names under it) and the
// start of the paths it takes ("" for every path).
struct Link {
    std::string host;
    std::string prefix;
    bool operator==(const Link& o) const { return host == o.host && prefix == o.prefix; }
};

inline bool any_covers(const std::string& host, const std::vector<Link>& links) {
    for (const Link& l : links)
        if (host_covered(host, l.host)) return true;
    return false;
}

// A path prefix as applinks.txt may give it: empty, or '/' and then printable ASCII with no space, quote,
// backslash or the URL filter's own syntax ('*', '^', '|').
inline bool good_prefix(const std::string& p) {
    if (p.empty()) return true;
    if (p[0] != '/') return false;
    for (const char c : p) {
        if (c <= ' ' || c >= 0x7f || c == '"' || c == '\\' || c == '*' || c == '^' || c == '|') return false;
    }
    return true;
}

// applinks.txt: a link per line, "host<TAB>prefix" (or a host alone: every path); '#' lines and blanks
// skipped, CR tolerated, the host lower-cased, duplicates dropped. Only names a host can have and prefixes
// good_prefix takes: a line with anything else is skipped.
inline std::vector<Link> parse_hosts_file(const std::string& text) {
    std::vector<Link> out;
    size_t i = 0;
    while (i <= text.size()) {
        size_t nl = text.find('\n', i);
        if (nl == std::string::npos) nl = text.size();
        std::string line = text.substr(i, nl - i);
        i = nl + 1;
        while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
        size_t lead = 0;
        while (lead < line.size() && line[lead] == ' ') ++lead;
        line = line.substr(lead);
        if (line.empty() || line[0] == '#') continue;
        std::string prefix;
        const size_t tab = line.find('\t');
        if (tab != std::string::npos) {
            prefix = line.substr(tab + 1);
            line = line.substr(0, tab);
        }
        line = lower(line);
        bool ok = good_prefix(prefix) && !line.empty();
        for (size_t k = 0; k < line.size(); ++k) {
            const char c = line[k];
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' ||
                  (c == '*' && k == 0 && line.size() > 2 && line[1] == '.'))) {
                ok = false;
            }
        }
        if (!ok) continue;
        const Link link{line, prefix};
        bool seen = false;
        for (const Link& l : out) seen = seen || l == link;
        if (!seen) out.push_back(link);
        if (nl == text.size()) break;
    }
    return out;
}

}  // namespace winapk::launcher::app_links

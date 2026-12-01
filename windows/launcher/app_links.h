// App Links opened outside the app (GitHub #348): what Win.apk.exe does for its browser extension.
//
// On a phone an App Link (an https link on a domain an installed app verified, android:autoVerify) clicked
// anywhere starts that app with ACTION_VIEW: an e-mail sign-in link (Firebase's email-link sign-in) reaches
// the app, which reads its one-time code. Windows sends every https link to the default browser, and gives
// a desktop program no way to take one domain's links (its "apps for websites" need the site's own
// windows-app-web-link file, which an Android app's site does not have), so the link loaded as a page and the
// user saw the site's 404.
//
// Settings > Links > "Open a link..." takes such a link pasted by hand, and opens it in the app that takes it
// (the same check as below, launcher_main.cpp open_link_dialog).
//
// Win.apk's browser extension (windows/browser-extension/) sees such a navigation and asks Win.apk.exe, its
// native messaging host (Chrome and Edge start it with the extension's origin as its first argument, and
// speak 32-bit-length-prefixed UTF-8 JSON on its stdin and stdout):
//
//   {"type":"hosts"}         -> {"on":true,"links":[["deeplinks.example.com","/patient"],["*.example.org",""]]}
//                               every installed app's App Links (apps\<name>\applinks.txt, AppMeta's: each
//                               autoVerify host with the path prefixes its filters take, "" for every path),
//                               less the domains whose site already said it does not vouch for the app (a
//                               fresh "no" in cache\applinks-outside), so the extension holds only links an
//                               app may take; "on" is the Settings switch (BrowserAppLinks). The extension
//                               blocks those links before the browser sends them (a one-time link must not be
//                               spent by the browser) and asks at the browser's start, and when a tab opens
//                               straight to a web address while its list is two minutes old (no timer): the
//                               host is a short process, never one left running.
//   {"type":"open","url":U}  -> {"opened":true,"app":"<label>"} or {"opened":false}
//                               the app whose filters take U and whose site vouches for it (winapk-runtime
//                               --app-links <apk> check, AppLinks.outsideCheck: the same rules as a device's
//                               verifier) opens it: started with WINAPK_VIEW_URL, or handed the link while it
//                               runs (its host-urls folder), as a phone delivers a browser's ACTION_VIEW.
//
// What is here is the part with no Windows in it, for test/launcher_state_test.cpp: the host match, the
// little JSON the messages need, applinks.txt and the verdict cache.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace winapk::launcher::app_links {

// The native messaging host's name, as the manifest and the extension name it.
inline constexpr const char* kHostName = "com.winapk.applinks";

// The largest message read from the browser (Chrome's limit to a host is 4 GB; ours carry one URL).
inline constexpr uint32_t kMaxMessage = 1024 * 1024;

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

// A JSON string literal of UTF-8 `s`.
inline std::string json_quote(const std::string& s) {
    std::string out = "\"";
    for (const unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    static const char hex[] = "0123456789abcdef";
                    out += "\\u00";
                    out += hex[c >> 4];
                    out += hex[c & 15];
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out + "\"";
}

inline void append_utf8(std::string* out, uint32_t cp) {
    if (cp < 0x80) {
        out->push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
        out->push_back(static_cast<char>(0xC0 | (cp >> 6)));
        out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        out->push_back(static_cast<char>(0xE0 | (cp >> 12)));
        out->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        out->push_back(static_cast<char>(0xF0 | (cp >> 18)));
        out->push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

// The string value of top-level member `key` of a JSON object, unescaped; false when there is none or it is
// not a string. Enough for the extension's messages (flat objects of strings); a value nested deeper, or
// a key spelt inside another string, is never mistaken for it.
inline bool json_string_member(const std::string& json, const std::string& key, std::string* value) {
    size_t i = 0;
    const size_t n = json.size();
    auto ws = [&] {
        while (i < n && (json[i] == ' ' || json[i] == '\t' || json[i] == '\n' || json[i] == '\r')) ++i;
    };
    // Reads a string at i (at its opening quote) into *s; false when malformed.
    auto str = [&](std::string* s) -> bool {
        if (i >= n || json[i] != '"') return false;
        ++i;
        s->clear();
        while (i < n && json[i] != '"') {
            const char c = json[i++];
            if (c != '\\') {
                s->push_back(c);
                continue;
            }
            if (i >= n) return false;
            const char e = json[i++];
            switch (e) {
                case '"': s->push_back('"'); break;
                case '\\': s->push_back('\\'); break;
                case '/': s->push_back('/'); break;
                case 'b': s->push_back('\b'); break;
                case 'f': s->push_back('\f'); break;
                case 'n': s->push_back('\n'); break;
                case 'r': s->push_back('\r'); break;
                case 't': s->push_back('\t'); break;
                case 'u': {
                    auto hex4 = [&](uint32_t* v) -> bool {
                        if (i + 4 > n) return false;
                        *v = 0;
                        for (int k = 0; k < 4; ++k) {
                            const char h = json[i++];
                            *v <<= 4;
                            if (h >= '0' && h <= '9') *v |= static_cast<uint32_t>(h - '0');
                            else if (h >= 'a' && h <= 'f') *v |= static_cast<uint32_t>(h - 'a' + 10);
                            else if (h >= 'A' && h <= 'F') *v |= static_cast<uint32_t>(h - 'A' + 10);
                            else return false;
                        }
                        return true;
                    };
                    uint32_t cp = 0;
                    if (!hex4(&cp)) return false;
                    if (cp >= 0xD800 && cp < 0xDC00 && i + 6 <= n && json[i] == '\\' && json[i + 1] == 'u') {
                        i += 2;
                        uint32_t lo = 0;
                        if (!hex4(&lo) || lo < 0xDC00 || lo > 0xDFFF) return false;
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                    }
                    append_utf8(s, cp);
                    break;
                }
                default: return false;
            }
        }
        if (i >= n) return false;
        ++i;
        return true;
    };
    // Skips any value at i.
    auto skip = [&](auto&& self) -> bool {
        ws();
        if (i >= n) return false;
        if (json[i] == '"') {
            std::string ignored;
            return str(&ignored);
        }
        if (json[i] == '{' || json[i] == '[') {
            const char close = json[i] == '{' ? '}' : ']';
            const bool object = json[i] == '{';
            ++i;
            ws();
            if (i < n && json[i] == close) {
                ++i;
                return true;
            }
            for (;;) {
                if (object) {
                    ws();
                    std::string k;
                    if (!str(&k)) return false;
                    ws();
                    if (i >= n || json[i] != ':') return false;
                    ++i;
                }
                if (!self(self)) return false;
                ws();
                if (i < n && json[i] == ',') {
                    ++i;
                    continue;
                }
                if (i < n && json[i] == close) {
                    ++i;
                    return true;
                }
                return false;
            }
        }
        while (i < n && json[i] != ',' && json[i] != '}' && json[i] != ']' && json[i] != ' ' && json[i] != '\n' &&
               json[i] != '\r' && json[i] != '\t')
            ++i;
        return true;
    };
    ws();
    if (i >= n || json[i] != '{') return false;
    ++i;
    for (;;) {
        ws();
        if (i < n && json[i] == '}') return false;
        std::string k;
        if (!str(&k)) return false;
        ws();
        if (i >= n || json[i] != ':') return false;
        ++i;
        ws();
        if (k == key) {
            if (i < n && json[i] == '"') return str(value);
            return false;
        }
        if (!skip(skip)) return false;
        ws();
        if (i < n && json[i] == ',') {
            ++i;
            continue;
        }
        return false;
    }
}

// {"on":<on>,"links":[["host","prefix"],...]}
inline std::string hosts_reply(bool on, const std::vector<Link>& links) {
    std::string out = std::string("{\"on\":") + (on ? "true" : "false") + ",\"links\":[";
    for (size_t i = 0; i < links.size(); ++i)
        out += (i ? ",[" : "[") + json_quote(links[i].host) + "," + json_quote(links[i].prefix) + "]";
    return out + "]}";
}

// The domain a declared host is verified against ("*.a.com" -> "a.com"), as AppLinks.verifyDomain.
inline std::string verify_domain(const std::string& host) { return host.rfind("*.", 0) == 0 ? host.substr(2) : host; }

// The verdict cache of links opened outside the app (cache\applinks-outside\<package>.properties,
// AppLinks.outsideVerdict): the domains whose site said, less than a week before `now_ms`, that it does not
// vouch for the app ("d.<domain>=no,<epoch ms>"). Their links are left to the browser: the app could not
// take them. A verdict of "ok" or "fail" (the site could not be asked) keeps them.
inline constexpr int64_t kVerdictMs = 7LL * 24 * 3600 * 1000;

inline std::vector<std::string> refused_domains(const std::string& properties, int64_t now_ms) {
    std::vector<std::string> out;
    size_t i = 0;
    while (i < properties.size()) {
        size_t nl = properties.find('\n', i);
        if (nl == std::string::npos) nl = properties.size();
        std::string line = properties.substr(i, nl - i);
        i = nl + 1;
        while (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.rfind("d.", 0) != 0) continue;
        const size_t eq = line.find('=');
        if (eq == std::string::npos || line.compare(eq + 1, 3, "no,") != 0) continue;
        int64_t at = 0;
        bool digits = eq + 4 < line.size();
        for (size_t k = eq + 4; k < line.size(); ++k) {
            if (line[k] < '0' || line[k] > '9') {
                digits = false;
                break;
            }
            at = at * 10 + (line[k] - '0');
        }
        if (digits && at <= now_ms && now_ms - at < kVerdictMs) out.push_back(lower(line.substr(2, eq - 2)));
    }
    return out;
}

// The native messaging host manifest Chrome and Edge read (developer.chrome.com/docs/extensions/develop/
// concepts/native-messaging#native-messaging-host): `exe` UTF-8, `origins` the extensions allowed to call it.
inline std::string host_manifest(const std::string& exe, const std::vector<std::string>& origins) {
    std::string out = "{\n  \"name\": " + json_quote(kHostName) +
                      ",\n  \"description\": \"Win.apk: opens App Links in the Android app they belong to\",\n"
                      "  \"path\": " +
                      json_quote(exe) + ",\n  \"type\": \"stdio\",\n  \"allowed_origins\": [";
    for (size_t i = 0; i < origins.size(); ++i) out += (i ? ", " : "") + json_quote(origins[i]);
    return out + "]\n}\n";
}

// Whether a start's first argument is a browser naming its extension: Chrome and Edge start a native
// messaging host as `<path> chrome-extension://<id>/ [--parent-window=<hwnd>]`.
inline bool is_extension_origin(const std::string& arg) { return arg.rfind("chrome-extension://", 0) == 0; }

// The extension's IDs: the Chrome Web Store's and Edge Add-ons' (each store gives its own; empty until it is
// published there, and the Settings page then offers the user guide), and the developer build's, which
// windows/browser-extension/README.md loads unpacked with its public key. The developer one is allowed only
// when WINAPK_APPLINKS_DEV=1 is set as the launcher registers the host: anyone can load an unpacked extension
// with that key.
inline constexpr const char* kChromeStoreId = "bdngdfngdilnklnficaknaacdbidikhg";  // chromewebstore.google.com
inline constexpr const char* kEdgeStoreId = "";
inline constexpr const char* kDevId = "bcgllifpbjhfbgjihchlnfgildfmloop";

inline std::vector<std::string> allowed_origins(bool dev) {
    std::vector<std::string> out;
    for (const char* id : {kChromeStoreId, kEdgeStoreId, dev ? kDevId : ""})
        if (*id) out.push_back(std::string("chrome-extension://") + id + "/");
    return out;
}

}  // namespace winapk::launcher::app_links

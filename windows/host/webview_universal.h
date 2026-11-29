// webview_universal.h -- WebSettings.setAllowUniversalAccessFromFileURLs(true) on WebView2 (native_webview.cpp).
// Pure (no Windows call, no JNI), so test/webview_universal_test.cpp checks it on its own.
//
// On a device, a WebView whose settings allow universal access from file URLs gives every file: document universal
// access (AwSettings -> Blink's SecurityOrigin::GrantUniversalAccess): its fetch and XHR read any origin, with no
// CORS check and no preflight sent. Cordova sets it in initWebViewSettings before its first load ("Enabled insecure
// file access"), and hybrid apps rely on it: Rav-Kav Online's page (file:///android_asset/www/index.html) calls
// https://ravkavonline.co.il/api/... and the server allows no other origin than file://, so without it every call
// fails and the app shows "No connection" (issue #255).
//
// WebView2 has no such setting, and the app's file: pages live on the file origin (webview_file_urls.h,
// https://winapk-file.example), an https origin like any other. So a view created with universal access asks the
// DevTools protocol's Fetch domain to pause requests: a CORS preflight from a file: document is answered here
// (204 with the grant, never sent: a device sends none), and the response to its cross-origin request gets the
// Access-Control-* headers that let the page read it, as universal access does. The request goes out as a device's
// file: page sends it: Origin: file://, not the file origin (a server that trusts file:// only, as Rav-Kav Online's
// does, refuses https://winapk-file.example on a POST), and no Referer on the file origin. Its body, its other
// headers, its cookies and its Set-Cookie are the browser's, unchanged. What is not a file: document's (its Origin
// header is not the file origin) is continued untouched, so a web page in the same view keeps the web's rules, as on
// a device.
//
// The Fetch.requestPaused event's parameters come in as JSON and the answer goes out as JSON: the small JSON reader
// and writer below are what that needs, no more.
#pragma once

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cwchar>
#include <cwctype>
#include <string>
#include <utility>
#include <vector>

#include "webview_file_urls.h"

namespace winapk::host::wvuni {

// ---- JSON ---------------------------------------------------------------------------------------------------------

struct Json {
    enum Kind { kNull, kBool, kNumber, kString, kArray, kObject } kind = kNull;
    bool b = false;
    double n = 0;
    std::wstring s;
    std::vector<Json> items;                             // kArray
    std::vector<std::pair<std::wstring, Json>> members;  // kObject, in order

    const Json* get(const wchar_t* key) const {
        if (kind != kObject) return nullptr;
        for (const auto& m : members) {
            if (m.first == key) return &m.second;
        }
        return nullptr;
    }
    std::wstring str(const wchar_t* key) const {
        const Json* j = get(key);
        return j && j->kind == kString ? j->s : std::wstring();
    }
};

class JsonReader {
public:
    explicit JsonReader(const std::wstring& text) : t_(text) {}

    bool parse(Json* out) {
        if (!value(out, 0)) return false;
        ws();
        return i_ == t_.size();
    }

private:
    const std::wstring& t_;
    size_t i_ = 0;

    void ws() {
        while (i_ < t_.size() && (t_[i_] == L' ' || t_[i_] == L'\t' || t_[i_] == L'\n' || t_[i_] == L'\r')) ++i_;
    }
    bool lit(const wchar_t* w) {
        const size_t n = wvfile::lit_len(w);
        if (t_.compare(i_, n, w) != 0) return false;
        i_ += n;
        return true;
    }
    static int hex(wchar_t c) {
        if (c >= L'0' && c <= L'9') return c - L'0';
        if (c >= L'a' && c <= L'f') return c - L'a' + 10;
        if (c >= L'A' && c <= L'F') return c - L'A' + 10;
        return -1;
    }
    bool string(std::wstring* out) {
        if (i_ >= t_.size() || t_[i_] != L'"') return false;
        ++i_;
        while (i_ < t_.size()) {
            const wchar_t c = t_[i_++];
            if (c == L'"') return true;
            if (c != L'\\') {
                out->push_back(c);
                continue;
            }
            if (i_ >= t_.size()) return false;
            const wchar_t e = t_[i_++];
            switch (e) {
                case L'"': out->push_back(L'"'); break;
                case L'\\': out->push_back(L'\\'); break;
                case L'/': out->push_back(L'/'); break;
                case L'b': out->push_back(L'\b'); break;
                case L'f': out->push_back(L'\f'); break;
                case L'n': out->push_back(L'\n'); break;
                case L'r': out->push_back(L'\r'); break;
                case L't': out->push_back(L'\t'); break;
                case L'u': {
                    if (i_ + 4 > t_.size()) return false;
                    int v = 0;
                    for (int k = 0; k < 4; ++k) {
                        const int h = hex(t_[i_++]);
                        if (h < 0) return false;
                        v = v * 16 + h;
                    }
                    out->push_back(static_cast<wchar_t>(v));  // UTF-16, as wchar_t is on Windows
                    break;
                }
                default: return false;
            }
        }
        return false;
    }
    bool value(Json* out, int depth) {
        if (depth > 64) return false;
        ws();
        if (i_ >= t_.size()) return false;
        const wchar_t c = t_[i_];
        if (c == L'{') {
            ++i_;
            out->kind = Json::kObject;
            ws();
            if (i_ < t_.size() && t_[i_] == L'}') {
                ++i_;
                return true;
            }
            for (;;) {
                ws();
                std::wstring key;
                if (!string(&key)) return false;
                ws();
                if (i_ >= t_.size() || t_[i_] != L':') return false;
                ++i_;
                Json v;
                if (!value(&v, depth + 1)) return false;
                out->members.emplace_back(std::move(key), std::move(v));
                ws();
                if (i_ < t_.size() && t_[i_] == L',') {
                    ++i_;
                    continue;
                }
                if (i_ < t_.size() && t_[i_] == L'}') {
                    ++i_;
                    return true;
                }
                return false;
            }
        }
        if (c == L'[') {
            ++i_;
            out->kind = Json::kArray;
            ws();
            if (i_ < t_.size() && t_[i_] == L']') {
                ++i_;
                return true;
            }
            for (;;) {
                Json v;
                if (!value(&v, depth + 1)) return false;
                out->items.push_back(std::move(v));
                ws();
                if (i_ < t_.size() && t_[i_] == L',') {
                    ++i_;
                    continue;
                }
                if (i_ < t_.size() && t_[i_] == L']') {
                    ++i_;
                    return true;
                }
                return false;
            }
        }
        if (c == L'"') {
            out->kind = Json::kString;
            return string(&out->s);
        }
        if (lit(L"true")) {
            out->kind = Json::kBool;
            out->b = true;
            return true;
        }
        if (lit(L"false")) {
            out->kind = Json::kBool;
            return true;
        }
        if (lit(L"null")) return true;
        const size_t from = i_;
        while (i_ < t_.size() && (std::iswdigit(t_[i_]) || t_[i_] == L'-' || t_[i_] == L'+' || t_[i_] == L'.' ||
                                  t_[i_] == L'e' || t_[i_] == L'E')) {
            ++i_;
        }
        if (i_ == from) return false;
        out->kind = Json::kNumber;
        out->n = std::wcstod(t_.substr(from, i_ - from).c_str(), nullptr);
        return true;
    }
};

// A JSON string literal, quotes included.
inline std::wstring quote(const std::wstring& s) {
    std::wstring o = L"\"";
    for (wchar_t c : s) {
        switch (c) {
            case L'"': o += L"\\\""; break;
            case L'\\': o += L"\\\\"; break;
            case L'\n': o += L"\\n"; break;
            case L'\r': o += L"\\r"; break;
            case L'\t': o += L"\\t"; break;
            default:
                if (c < 0x20) {
                    static const wchar_t* kHex = L"0123456789abcdef";
                    o += L"\\u00";
                    o += kHex[(c >> 4) & 0xF];
                    o += kHex[c & 0xF];
                } else {
                    o += c;
                }
        }
    }
    return o + L"\"";
}

// ---- the decision -------------------------------------------------------------------------------------------------

// What Fetch.enable is given for a view with universal access. Only what CORS applies to is paused, each pause
// being a round trip to the WebView2 thread: at the request stage the script requests (XHR, Fetch), where a CORS
// preflight comes, typed "XHR" (measured on Chromium 158 with a cross-origin POST carrying a custom header: the
// OPTIONS is paused, answered here, never reaches the server, and the POST is then read by the page); at the
// response stage the types a page reads across origins. Documents, the app's navigations, are never paused.
// WebView2 158's CDP refuses "Preflight" and "TextTrack" in a Fetch pattern ("Unknown resource type in fetch
// filter"), and one unknown type makes Fetch.enable fail as a whole.
inline std::wstring enable_params() {
    std::wstring p = L"{\"patterns\":[";
    bool first = true;
    auto add = [&](const wchar_t* type, const wchar_t* stage) {
        if (!first) p += L",";
        first = false;
        p += L"{\"urlPattern\":\"*\",\"resourceType\":\"";
        p += type;
        p += L"\",\"requestStage\":\"";
        p += stage;
        p += L"\"}";
    };
    for (const wchar_t* t : {L"XHR", L"Fetch"}) add(t, L"Request");
    for (const wchar_t* t : {L"XHR", L"Fetch", L"Script", L"Stylesheet", L"Font", L"Image", L"Media", L"Other"}) {
        add(t, L"Response");
    }
    return p + L"]}";
}

// The requestId of a Fetch.requestPaused, found in its JSON without parsing the rest: what keeps a request from
// staying paused when the full parse fails (decide() then answers nothing).
inline std::wstring request_id_of(const std::wstring& params_json) {
    const std::wstring key = L"\"requestId\"";
    size_t at = params_json.find(key);
    if (at == std::wstring::npos) return {};
    at = params_json.find(L'"', params_json.find(L':', at + key.size()));
    if (at == std::wstring::npos) return {};
    const size_t end = params_json.find(L'"', at + 1);
    if (end == std::wstring::npos) return {};
    return params_json.substr(at + 1, end - at - 1);
}

struct Answer {
    std::wstring method;  // Fetch.continueRequest, Fetch.fulfillRequest or Fetch.continueResponse
    std::wstring params;  // JSON
    bool granted = false; // a file: document's cross-origin request that universal access let through
    bool device_origin = false;  // continued with a device's Origin (file://) in place of the file origin's
};

inline std::wstring lower(std::wstring s) { return wvfile::lower(std::move(s)); }

// The value of a request header (Fetch's request.headers object, any case of the name).
inline std::wstring header(const Json* headers, const wchar_t* name) {
    if (!headers || headers->kind != Json::kObject) return {};
    const std::wstring want = lower(name);
    for (const auto& m : headers->members) {
        if (lower(m.first) == want && m.second.kind == Json::kString) return m.second.s;
    }
    return {};
}

inline std::wstring header_pair(const std::wstring& name, const std::wstring& value) {
    return L"{\"name\":" + quote(name) + L",\"value\":" + quote(value) + L"}";
}

// The grant universal access amounts to, for a page of `origin`: what a server that allowed it would answer.
inline std::vector<std::pair<std::wstring, std::wstring>> grant(const std::wstring& origin) {
    return {{L"Access-Control-Allow-Origin", origin},
            {L"Access-Control-Allow-Credentials", L"true"},
            {L"Vary", L"Origin"}};
}

// The Origin a file: document's request carries on a device, and the one sent here in place of the file origin's.
constexpr wchar_t kDeviceFileOrigin[] = L"file://";

// The request's own headers, Origin replaced by a device's (kDeviceFileOrigin) and a Referer on the file origin
// removed, as Fetch.continueRequest's `headers` (which replace the request's). A device sends no Referer from a file:
// page (a file: URL is never a referrer), and nothing names https://winapk-file.example there: a server that checks
// Origin against the origins it trusts (Django's CSRF check on POST, PUT, DELETE) would refuse that one.
// Measured on Edge 158: the server gets Origin: file:// and no Referer (a Referer given an empty value is not sent,
// while leaving it out of `headers` keeps the browser's), the request's cookies still go and its Set-Cookie is
// still stored, and the response stage shows the request with the Origin given here. Not on a redirect's next hop:
// Chromium follows a redirect with the Origin it computes itself (the file origin), whatever `headers` says there,
// so a redirected request reaches its target as it did before (granted, read, but with the file origin's Origin).
inline std::wstring device_headers(const Json* headers, const std::wstring& file_origin) {
    std::wstring hs = L"[";
    bool first = true;
    auto add = [&](const std::wstring& n, const std::wstring& v) {
        if (!first) hs += L",";
        first = false;
        hs += header_pair(n, v);
    };
    if (headers && headers->kind == Json::kObject) {
        for (const auto& m : headers->members) {
            if (m.second.kind != Json::kString) continue;
            const std::wstring ln = lower(m.first);
            if (ln == L"origin") continue;
            if (ln == L"referer" && wvfile::origin_of(m.second.s) == wvfile::origin_of(file_origin)) {
                add(m.first, L"");
                continue;
            }
            add(m.first, m.second.s);
        }
    }
    add(L"Origin", kDeviceFileOrigin);
    return hs + L"]";
}

// Answers one Fetch.requestPaused. `file_origin` is the origin the app's file: documents are on.
inline Answer decide(const std::wstring& params_json, const std::wstring& file_origin) {
    Answer a;
    Json p;
    if (!JsonReader(params_json).parse(&p) || p.kind != Json::kObject) return a;  // empty method: nothing to send
    const std::wstring id = p.str(L"requestId");
    if (id.empty()) return a;
    a.method = L"Fetch.continueRequest";
    a.params = L"{\"requestId\":" + quote(id) + L"}";
    const Json* req = p.get(L"request");
    if (!req) return a;
    const Json* headers = req->get(L"headers");
    const std::wstring origin = header(headers, L"Origin");
    const std::wstring url = req->str(L"url");
    // The page's origin as the browser serializes it: what it checks a response's Access-Control-Allow-Origin
    // against, whatever Origin the request went out with.
    const std::wstring page_origin = wvfile::origin_of(file_origin);
    // Only a file: document's request to another origin: the Origin header is the file origin's (WebView2 sends
    // it on every CORS request and on non-GET ones), or, from the response stage on, the device's file:// given at
    // the request stage (below); the URL is not on the file origin. No web page sends Origin: file:// (a script
    // cannot set Origin, and a page's own origin is never a file: one in WebView2).
    if (origin.empty()) return a;
    if (wvfile::origin_of(origin) != page_origin && lower(origin) != kDeviceFileOrigin) return a;
    if (wvfile::origin_of(url) == page_origin || wvfile::origin_of(url).empty()) return a;
    const bool response_stage = p.get(L"responseStatusCode") != nullptr || p.get(L"responseErrorReason") != nullptr;
    if (p.get(L"responseErrorReason")) return a;  // a network error stays one
    if (!response_stage) {
        const std::wstring want_method = header(headers, L"Access-Control-Request-Method");
        if (lower(req->str(L"method")) != L"options" || want_method.empty()) {
            // The request itself: it goes out as a device's file: page sends it.
            a.params = L"{\"requestId\":" + quote(id) + L",\"headers\":" + device_headers(headers, file_origin) + L"}";
            a.device_origin = true;
            return a;
        }
        // A preflight: a device sends none. Granted here, with what it asks for.
        std::wstring hs = L"[";
        bool first = true;
        auto add = [&](const std::wstring& n, const std::wstring& v) {
            if (!first) hs += L",";
            first = false;
            hs += header_pair(n, v);
        };
        for (const auto& g : grant(page_origin)) add(g.first, g.second);
        add(L"Access-Control-Allow-Methods", want_method);
        const std::wstring want_headers = header(headers, L"Access-Control-Request-Headers");
        if (!want_headers.empty()) add(L"Access-Control-Allow-Headers", want_headers);
        add(L"Access-Control-Max-Age", L"600");
        hs += L"]";
        a.method = L"Fetch.fulfillRequest";
        a.params = L"{\"requestId\":" + quote(id) + L",\"responseCode\":204,\"responseHeaders\":" + hs + L"}";
        a.granted = true;
        return a;
    }
    // The response: the server's headers, its own Access-Control-* replaced by the grant, and every header the
    // response has exposed to the page (a credentialed read takes no "*" there).
    const Json* got = p.get(L"responseHeaders");
    std::wstring hs = L"[", exposed;
    bool first = true;
    auto add = [&](const std::wstring& n, const std::wstring& v) {
        if (!first) hs += L",";
        first = false;
        hs += header_pair(n, v);
    };
    if (got && got->kind == Json::kArray) {
        for (const Json& h : got->items) {
            const std::wstring name = h.str(L"name");
            if (name.empty()) continue;
            const std::wstring ln = lower(name);
            if (ln.rfind(L"access-control-", 0) == 0) continue;
            if (ln == L"vary") continue;
            add(name, h.str(L"value"));
            if (ln != L"set-cookie" && ln != L"set-cookie2" &&
                (L"," + exposed + L",").find(L"," + ln + L",") == std::wstring::npos) {
                exposed += (exposed.empty() ? L"" : L",") + ln;
            }
        }
    }
    for (const auto& g : grant(page_origin)) add(g.first, g.second);
    if (!exposed.empty()) add(L"Access-Control-Expose-Headers", exposed);
    hs += L"]";
    const Json* code = p.get(L"responseStatusCode");
    const int status = code && code->kind == Json::kNumber ? static_cast<int>(code->n) : 200;
    a.method = L"Fetch.continueResponse";
    a.params = L"{\"requestId\":" + quote(id) + L",\"responseCode\":" + std::to_wstring(status) +
               L",\"responseHeaders\":" + hs + L"}";
    a.granted = true;
    return a;
}

}  // namespace winapk::host::wvuni

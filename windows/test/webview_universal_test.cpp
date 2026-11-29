// webview_universal_test.cpp -- winapk-webview-universal-test: universal access from file URLs on WebView2
// (host/webview_universal.h): which paused requests get the grant (a file: document's cross-origin ones only), the
// preflight answered without the network, the response's own Access-Control-* replaced, and the JSON both ways.
// No window and no Windows call.
//
//   winapk-webview-universal-test

#include <cstdio>
#include <string>

#include "webview_universal.h"

namespace {

int g_failures = 0;

void check(const char* what, bool ok) {
    std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
    if (!ok) ++g_failures;
}

using namespace winapk::host;
using wvuni::Answer;
using wvuni::decide;

const std::wstring kOrigin = wvfile::kFileOrigin;

bool has(const std::wstring& s, const wchar_t* part) { return s.find(part) != std::wstring::npos; }

}  // namespace

int main() {
    std::printf("JSON\n");
    {
        wvuni::Json j;
        check("parses nested objects, arrays, escapes",
              wvuni::JsonReader(L"{\"a\":[1,true,null,\"x\\\"y\\u0041\"],\"b\":{\"c\":-2.5e1}}").parse(&j) &&
                  j.get(L"a")->items.size() == 4 && j.get(L"a")->items[3].s == L"x\"yA" &&
                  j.get(L"b")->get(L"c")->n == -25);
        check("rejects trailing garbage", !wvuni::JsonReader(L"{} x").parse(&j));
        check("quote escapes", wvuni::quote(L"a\"b\\c\n") == L"\"a\\\"b\\\\c\\n\"");
    }

    std::printf("not a file: document's request: continued untouched\n");
    {
        Answer a = decide(L"{\"requestId\":\"1\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                          L"\"headers\":{\"Origin\":\"https://other.example\"}},\"responseStatusCode\":200,"
                          L"\"responseHeaders\":[]}",
                          kOrigin);
        check("web page's request", a.method == L"Fetch.continueRequest" && !a.granted);
        a = decide(L"{\"requestId\":\"2\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                   L"\"headers\":{}},\"responseStatusCode\":200,\"responseHeaders\":[]}",
                   kOrigin);
        check("no Origin (navigation, plain image)", a.method == L"Fetch.continueRequest" && !a.granted);
        a = decide(L"{\"requestId\":\"3\",\"request\":{\"url\":\"https://winapk-file.example/android_asset/a.js\","
                   L"\"method\":\"GET\",\"headers\":{\"Origin\":\"https://winapk-file.example\"}},"
                   L"\"responseStatusCode\":200,\"responseHeaders\":[]}",
                   kOrigin);
        check("same origin (the app's own asset)", a.method == L"Fetch.continueRequest" && !a.granted);
        a = decide(L"{\"requestId\":\"4\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                   L"\"headers\":{\"origin\":\"https://winapk-file.example\"}},\"responseErrorReason\":\"Failed\"}",
                   kOrigin);
        check("a network error stays one", a.method == L"Fetch.continueRequest" && !a.granted);
        check("garbage: nothing to send", decide(L"not json", kOrigin).method.empty());
    }

    std::printf("file: document's preflight: granted without the network\n");
    {
        Answer a = decide(L"{\"requestId\":\"p1\",\"resourceType\":\"Preflight\",\"request\":{\"url\":"
                          L"\"https://ravkavonline.co.il/api/useraccount/\",\"method\":\"OPTIONS\",\"headers\":{"
                          L"\"Origin\":\"https://winapk-file.example\",\"Access-Control-Request-Method\":\"POST\","
                          L"\"Access-Control-Request-Headers\":\"content-type,x-csrftoken\"}}}",
                          kOrigin);
        check("fulfilled 204", a.method == L"Fetch.fulfillRequest" && has(a.params, L"\"responseCode\":204") &&
                                   a.granted);
        check("allows the origin with credentials",
              has(a.params, L"\"Access-Control-Allow-Origin\",\"value\":\"https://winapk-file.example\"") &&
                  has(a.params, L"\"Access-Control-Allow-Credentials\",\"value\":\"true\""));
        check("allows what it asked", has(a.params, L"\"Access-Control-Allow-Methods\",\"value\":\"POST\"") &&
                                          has(a.params, L"\"value\":\"content-type,x-csrftoken\""));
        a = decide(L"{\"requestId\":\"p2\",\"request\":{\"url\":\"https://api.example/\",\"method\":\"OPTIONS\","
                   L"\"headers\":{\"Origin\":\"https://winapk-file.example\"}}}",
                   kOrigin);
        check("the page's own OPTIONS request (no Access-Control-Request-Method) goes out",
              a.method == L"Fetch.continueRequest");
    }

    std::printf("file: document's cross-origin response: readable\n");
    {
        Answer a = decide(L"{\"requestId\":\"r1\",\"request\":{\"url\":\"https://ravkavonline.co.il/api/x\","
                          L"\"method\":\"GET\",\"headers\":{\"Origin\":\"https://winapk-file.example\"}},"
                          L"\"responseStatusCode\":200,\"responseHeaders\":["
                          L"{\"name\":\"Content-Type\",\"value\":\"application/json\"},"
                          L"{\"name\":\"access-control-allow-origin\",\"value\":\"file://\"},"
                          L"{\"name\":\"Set-Cookie\",\"value\":\"s=1; Secure\"},"
                          L"{\"name\":\"X-Request-Id\",\"value\":\"9\"}]}",
                          kOrigin);
        check("continueResponse with the status", a.method == L"Fetch.continueResponse" &&
                                                      has(a.params, L"\"responseCode\":200") && a.granted);
        check("the server's own Allow-Origin replaced", !has(a.params, L"file://") &&
                                                            has(a.params, L"\"value\":\"https://winapk-file.example\""));
        check("its other headers kept, Set-Cookie included",
              has(a.params, L"application/json") && has(a.params, L"s=1; Secure"));
        check("its headers exposed to the page, not Set-Cookie",
              has(a.params, L"\"Access-Control-Expose-Headers\",\"value\":\"content-type,x-request-id\""));
        a = decide(L"{\"requestId\":\"r2\",\"request\":{\"url\":\"https://cdn.example/f.woff2\",\"method\":\"GET\","
                   L"\"headers\":{\"Origin\":\"https://winapk-file.example\"}},\"responseStatusCode\":302,"
                   L"\"responseHeaders\":[{\"name\":\"Location\",\"value\":\"https://cdn2.example/f\"}]}",
                   kOrigin);
        check("a redirect is granted too", a.method == L"Fetch.continueResponse" &&
                                               has(a.params, L"\"responseCode\":302") &&
                                               has(a.params, L"Access-Control-Allow-Origin"));
    }

    std::printf("Fetch.enable patterns\n");
    check("requests at the request stage, responses at the response stage",
          has(wvuni::enable_params(), L"\"requestStage\":\"Request\"") &&
              has(wvuni::enable_params(), L"\"requestStage\":\"Response\""));
    check("no resourceType filter (WebView2 158 refuses \"Preflight\" there)",
          !has(wvuni::enable_params(), L"resourceType"));
    {
        Answer a = decide(L"{\"requestId\":\"q1\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                          L"\"headers\":{\"Origin\":\"https://winapk-file.example\"}}}",
                          kOrigin);
        check("a file: page's GET at the request stage just continues", a.method == L"Fetch.continueRequest" &&
                                                                          !a.granted);
    }

    if (g_failures) {
        std::printf("%d FAILED\n", g_failures);
        return 1;
    }
    std::printf("ALL PASSED\n");
    return 0;
}

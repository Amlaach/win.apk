// webview_universal_test.cpp -- winapk-webview-universal-test: universal access from file URLs on WebView2
// (host/webview_universal.h): which paused requests get the grant (a file: document's cross-origin ones only), the
// preflight answered without the network, the request sent with a device's Origin (file://) and no file-origin
// Referer, the response's own Access-Control-* replaced (still granted to the page's real origin), and the JSON
// both ways.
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
    {
        const std::wstring e = wvuni::enable_params();
        wvuni::Json j;
        check("valid JSON", wvuni::JsonReader(e).parse(&j) && j.get(L"patterns") &&
                                j.get(L"patterns")->kind == wvuni::Json::kArray);
        check("script requests at the request stage (where a preflight comes, typed XHR)",
              has(e, L"\"resourceType\":\"XHR\",\"requestStage\":\"Request\"") &&
                  has(e, L"\"resourceType\":\"Fetch\",\"requestStage\":\"Request\""));
        check("cross-origin readable types at the response stage",
              has(e, L"\"resourceType\":\"XHR\",\"requestStage\":\"Response\"") &&
                  has(e, L"\"resourceType\":\"Font\",\"requestStage\":\"Response\""));
        check("documents never paused", !has(e, L"Document"));
        check("no type WebView2 158 refuses (Preflight, TextTrack)",
              !has(e, L"Preflight") && !has(e, L"TextTrack"));
    }
    std::printf("never left paused\n");
    check("requestId found without a full parse",
          wvuni::request_id_of(L"{\"requestId\":\"interception-job-7.0\",\"request\":{bad json") ==
              L"interception-job-7.0");
    check("decide() answers nothing for bad JSON (the caller continues by request_id_of)",
          decide(L"{\"requestId\":\"x\",\"request\":{bad", kOrigin).method.empty());
    check("no requestId: nothing", wvuni::request_id_of(L"{\"other\":1}").empty());
    {
        Answer a = decide(L"{\"requestId\":\"o1\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                          L"\"headers\":{\"Origin\":\"https://WINAPK-FILE.example:443\"}},\"responseStatusCode\":200,"
                          L"\"responseHeaders\":[]}",
                          kOrigin);
        check("the file origin written with another case or the default port is still it", a.granted);
        a = decide(L"{\"requestId\":\"o2\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                   L"\"headers\":{\"Origin\":\"https://winapk-file.example:8443\"}},\"responseStatusCode\":200,"
                   L"\"responseHeaders\":[]}",
                   kOrigin);
        check("another port is another origin: not granted", !a.granted);
    }
    {
        Answer a = decide(L"{\"requestId\":\"o3\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                          L"\"headers\":{\"Origin\":\"https://WINAPK-FILE.example:443\"}},\"responseStatusCode\":200,"
                          L"\"responseHeaders\":[]}",
                          kOrigin);
        check("the grant names the origin as the browser serializes it",
              has(a.params, L"\"Access-Control-Allow-Origin\",\"value\":\"https://winapk-file.example\"}"));
    }

    std::printf("file: document's request: sent as a device sends it (Origin: file://, no file-origin Referer)\n");
    {
        const std::wstring post =
            L"{\"requestId\":\"q2\",\"resourceType\":\"XHR\",\"request\":{\"url\":"
            L"\"https://ravkavonline.co.il/api/useraccount/login/\",\"method\":\"POST\",\"headers\":{"
            L"\"Content-Type\":\"application/json\",\"X-CSRFToken\":\"abc\",\"Origin\":\"https://winapk-file.example\","
            L"\"Referer\":\"https://winapk-file.example/android_asset/www/index.html\",\"Accept\":\"*/*\"}}}";
        Answer a = decide(post, kOrigin);
        check("continueRequest with headers", a.method == L"Fetch.continueRequest" && has(a.params, L"\"headers\":[") &&
                                                  a.device_origin && !a.granted);
        check("Origin: file://", has(a.params, L"{\"name\":\"Origin\",\"value\":\"file://\"}") &&
                                     !has(a.params, L"\"Origin\",\"value\":\"https://winapk-file.example\""));
        check("the file origin's Referer removed (empty value: not sent)",
              has(a.params, L"{\"name\":\"Referer\",\"value\":\"\"}") && !has(a.params, L"android_asset"));
        check("the other headers kept", has(a.params, L"{\"name\":\"X-CSRFToken\",\"value\":\"abc\"}") &&
                                            has(a.params, L"{\"name\":\"Content-Type\",\"value\":\"application/json\"}") &&
                                            has(a.params, L"{\"name\":\"Accept\",\"value\":\"*/*\"}"));
        wvuni::Json j;
        check("valid JSON, one Origin", wvuni::JsonReader(a.params).parse(&j) && j.get(L"headers") &&
                                            j.get(L"headers")->items.size() == 5 &&
                                            wvuni::request_id_of(a.params) == L"q2");
        a = decide(L"{\"requestId\":\"q1\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                   L"\"headers\":{\"origin\":\"https://winapk-file.example\"}}}",
                   kOrigin);
        check("a GET too (no Referer: none added)",
              a.device_origin && has(a.params, L"{\"name\":\"Origin\",\"value\":\"file://\"}") &&
                  !has(a.params, L"Referer") && !has(a.params, L"winapk-file"));
        a = decide(L"{\"requestId\":\"q3\",\"request\":{\"url\":\"https://api.example/\",\"method\":\"OPTIONS\","
                   L"\"headers\":{\"Origin\":\"https://winapk-file.example\"}}}",
                   kOrigin);
        check("the page's own OPTIONS request too", a.device_origin && has(a.params, L"\"value\":\"file://\""));
        a = decide(L"{\"requestId\":\"q4\",\"request\":{\"url\":\"https://api.example/\",\"method\":\"POST\","
                   L"\"headers\":{\"Origin\":\"https://winapk-file.example\",\"Referer\":\"https://other.example/\"}}}",
                   kOrigin);
        check("a Referer of another origin is not the file origin's: kept",
              has(a.params, L"{\"name\":\"Referer\",\"value\":\"https://other.example/\"}"));
        a = decide(L"{\"requestId\":\"q5\",\"request\":{\"url\":\"https://api.example/\",\"method\":\"POST\","
                   L"\"headers\":{\"Origin\":\"https://other.example\",\"Referer\":\"https://other.example/\"}}}",
                   kOrigin);
        check("a web page's request: untouched", !a.device_origin && a.params == L"{\"requestId\":\"q5\"}");
        a = decide(L"{\"requestId\":\"q6\",\"request\":{\"url\":\"https://api.example/\",\"method\":\"POST\","
                   L"\"headers\":{\"Origin\":\"null\"}}}",
                   kOrigin);
        check("Origin: null (an opaque origin, a redirect across origins): untouched",
              !a.device_origin && a.params == L"{\"requestId\":\"q6\"}");
        a = decide(L"{\"requestId\":\"q7\",\"request\":{\"url\":\"https://winapk-file.example/android_asset/x.json\","
                   L"\"method\":\"POST\",\"headers\":{\"Origin\":\"https://winapk-file.example\"}}}",
                   kOrigin);
        check("a request to the file origin itself: untouched", !a.device_origin && !has(a.params, L"headers"));
    }

    std::printf("after the request stage: Origin: file:// is still the file: document's\n");
    {
        Answer a = decide(L"{\"requestId\":\"s1\",\"request\":{\"url\":\"https://ravkavonline.co.il/api/x\","
                          L"\"method\":\"POST\",\"headers\":{\"Origin\":\"file://\",\"Content-Type\":\"application/json\"}},"
                          L"\"responseStatusCode\":200,\"responseHeaders\":["
                          L"{\"name\":\"access-control-allow-origin\",\"value\":\"file://\"},"
                          L"{\"name\":\"Content-Type\",\"value\":\"application/json\"}]}",
                          kOrigin);
        check("its response granted", a.method == L"Fetch.continueResponse" && a.granted);
        check("Allow-Origin is the page's real origin (what the browser checks), not file://",
              has(a.params, L"\"Access-Control-Allow-Origin\",\"value\":\"https://winapk-file.example\"}") &&
                  !has(a.params, L"file://"));
        a = decide(L"{\"requestId\":\"s2\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"OPTIONS\","
                   L"\"headers\":{\"Origin\":\"FILE://\",\"Access-Control-Request-Method\":\"PUT\"}}}",
                   kOrigin);
        check("a preflight with it: granted for the page's origin",
              a.method == L"Fetch.fulfillRequest" &&
                  has(a.params, L"\"Access-Control-Allow-Origin\",\"value\":\"https://winapk-file.example\"}"));
        a = decide(L"{\"requestId\":\"s3\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                   L"\"headers\":{\"Origin\":\"file://\"}}}",
                   kOrigin);
        check("a request paused again with it (a redirect's next hop): sent the same way",
              a.device_origin && has(a.params, L"{\"name\":\"Origin\",\"value\":\"file://\"}"));
        a = decide(L"{\"requestId\":\"s4\",\"request\":{\"url\":\"https://api.example/x\",\"method\":\"GET\","
                   L"\"headers\":{\"Origin\":\"file://evil\"}},\"responseStatusCode\":200,\"responseHeaders\":[]}",
                   kOrigin);
        check("anything else that is not a web origin: not granted", !a.granted);
    }

    if (g_failures) {
        std::printf("%d FAILED\n", g_failures);
        return 1;
    }
    std::printf("ALL PASSED\n");
    return 0;
}

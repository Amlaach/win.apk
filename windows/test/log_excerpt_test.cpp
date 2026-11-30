// log_excerpt_test.cpp -- winapk-log-excerpt-test: the lines of a log that "Report a problem" puts in the GitHub
// form (launcher/log_excerpt.h). No window and no Windows call.
//
//   winapk-log-excerpt-test

#include <cstdio>
#include <string>

#include "../launcher/log_excerpt.h"

namespace {

int g_failures = 0;

void check(const char* what, bool ok, const std::string& detail = "") {
    std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
    if (!ok) {
        ++g_failures;
        if (!detail.empty()) std::printf("----\n%s----\n", detail.c_str());
    }
}

using winapk::launcher::log_excerpt::anonymize;
using winapk::launcher::log_excerpt::escaped_size;
using winapk::launcher::log_excerpt::excerpt;

bool has(const std::string& s, const std::string& what) { return s.find(what) != std::string::npos; }

std::string noise(int n, const char* tag = "[I] Win.apk.AppCl: findLibrary(crashlytics) -> cached") {
    std::string s;
    for (int i = 0; i < n; ++i) s += "   1." + std::to_string(100 + i) + " " + tag + " " + std::to_string(i) + "\n";
    return s;
}

}  // namespace

int main() {
    std::printf("anonymize\n");
    check("profile folder", anonymize(R"(C:\Users\Moshe Cohen\AppData\Local\Win.apk\logs)", "") ==
                                R"(C:\Users\%USERNAME%\AppData\Local\Win.apk\logs)");
    check("another user's folder too",
          anonymize(R"(dump: C:\Users\netfree\AppData\Local\x.dmp)", "moshe") == R"(dump: C:\Users\%USERNAME%\AppData\Local\x.dmp)");
    check("forward slashes and lower case", anonymize("c:/users/moshe/x", "") == "c:/users/%USERNAME%/x");
    check("Public stays", anonymize(R"(C:\Users\Public\wt)", "") == R"(C:\Users\Public\wt)");
    check("bare user name", anonymize("signed in as moshe7 on PC", "Moshe7") == "signed in as %USERNAME% on PC");
    check("user name inside a word stays", anonymize("moshe7x", "moshe7") == "moshe7x");
    check("short user name is left", anonymize("ab cd", "ab") == "ab cd");
    check("e-mail", anonymize("account=someone.x@gmail.com ok", "") == "account=<email> ok");
    check("object hash is not an e-mail", anonymize("android.os.Binder@6d06d69c", "") == "android.os.Binder@6d06d69c");
    check("Israeli mobile", anonymize("phone 052-123-4567.", "") == "phone <phone>.");
    check("+972", anonymize("tel=+972 52 1234567", "") == "tel=<phone>");
    check("hex address is not a phone", anonymize("rip 0x7ffadd16325f, 0x0521234567", "") == "rip 0x7ffadd16325f, 0x0521234567");
    check("stack offset is not a phone", anonymize("stack[+1296]: libGLESv2.dll+0x64b000", "") ==
                                             "stack[+1296]: libGLESv2.dll+0x64b000");

    std::printf("excerpt: a Java crash in a long log\n");
    {
        std::string log = noise(2000);
        log += "   3.725 [E] Win.apk.Boot: FATAL EXCEPTION: main\n"
               "   3.725 Process: clalit.android, PID: 22936\n"
               "   3.725 java.lang.RuntimeException: Unable to start activity\n";
        for (int i = 0; i < 30; ++i) log += "   3.725 \tat a.b.C.m" + std::to_string(i) + "(Unknown Source)\n";
        log += "   3.725 Caused by: java.lang.UnsatisfiedLinkError: 'void q.a.b()'\n";
        for (int i = 0; i < 30; ++i) log += "   3.725 \tat x.y.Z.n" + std::to_string(i) + "(Unknown Source)\n";
        log += "   3.725 \n   3.725 [win.apk] exitProcess(268435466)\n";
        log += noise(40, "[I] cds: making the framework archive");
        const std::string out = excerpt(log, "moshe");
        check("names the exception", has(out, "FATAL EXCEPTION: main") && has(out, "Unable to start activity"), out);
        check("keeps Caused by", has(out, "Caused by: java.lang.UnsatisfiedLinkError"), out);
        check("first frames of both", has(out, "C.m0(") && has(out, "Z.n0(") && has(out, "Z.n7("), out);
        check("exitProcess", has(out, "exitProcess(268435466)"), out);
        check("the log's last line", has(out, "archive 39"), out);
        check("not the noise before", !has(out, "cached 10\n"), out);
        check("fits the budget", escaped_size(out) <= 4500 + 64, std::to_string(escaped_size(out)));
        check("marks the gaps", has(out, "...\n"), out);
        check("in the log's order", out.find("FATAL") < out.find("Caused by") && out.find("Caused by") < out.find("exitProcess"), out);
    }

    std::printf("excerpt: a native crash\n");
    {
        std::string log = noise(500);
        log += "[win.apk] crash: access violation writing 0x6c10 at igd10iumd64.dll+0xe325f (rip 0x7ffadd16325f)\n";
        for (int i = 0; i < 12; ++i) log += "[win.apk]   stack[+" + std::to_string(1296 + i * 8) + "]: libGLESv2.dll+0x64b000\n";
        log += "[win.apk] crash dump: C:\\Users\\Moshe\\AppData\\Local\\Win.apk\\logs\\crash-x.dmp; attach it\n";
        log += "[E] launcher: winapk-runtime.exe ended with 0xC0000005 (an access violation)\n";
        const std::string out = excerpt(log, "Moshe");
        check("the crash line", has(out, "access violation writing 0x6c10 at igd10iumd64.dll+0xe325f"), out);
        check("its stack", has(out, "stack[+1296]"), out);
        check("the dump, anonymous", has(out, R"(C:\Users\%USERNAME%\AppData)") && !has(out, "Moshe"), out);
        check("the launcher's line", has(out, "ended with 0xC0000005"), out);
    }

    std::printf("excerpt: no failure line\n");
    {
        std::string log = noise(300);
        log += "   2.000 [E] Win.apk.Net: connect failed: ECONNREFUSED\n";
        log += noise(300);
        const std::string out = excerpt(log, "");
        check("the [E] line", has(out, "ECONNREFUSED"), out);
        check("the last line", has(out, "cached 299\n"), out);
    }

    std::printf("excerpt: a small budget and an empty log\n");
    {
        std::string log = "[E] Win.apk.Boot: FATAL EXCEPTION: main\njava.lang.Error: x\n";
        for (int i = 0; i < 200; ++i) log += "\tat a.b.C.m" + std::to_string(i) + "(Unknown Source)\n";
        const std::string out = excerpt(log, "", 600);
        check("within 600", escaped_size(out) <= 600 + 64, std::to_string(escaped_size(out)));
        check("the exception still in", has(out, "java.lang.Error: x"), out);
        check("empty log", excerpt("", "").empty() && excerpt("\r\n\n  \n", "").empty());
        check("CRLF", !has(excerpt("a\r\nb\r\n", ""), "\r"));
    }

    std::printf(g_failures ? "%d FAILED\n" : "ALL PASSED\n", g_failures);
    return g_failures;
}

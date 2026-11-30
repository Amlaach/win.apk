// AppLinkCheck -- the launcher's questions about an installed app's App Links,
// for a link opened outside the app (GitHub #348: an e-mail sign-in link that
// opened in the browser and got the site's 404):
//
//     winapk-runtime --app-links <apk> hosts <app dir>
//     winapk-runtime --app-links <apk> check <url> <cache dir>
//
// `hosts` writes <app dir>\applinks.txt, the App Links the app declares
// (AppLinks.declaredLinks: its autoVerify hosts, each with the path prefixes its
// filters take; AppMeta writes it at install, this is for an app installed
// before it did), and prints them, one `LINK<tab>host<tab>prefix` line each.
// `check` answers whether `url` should start the app (AppLinks.outsideCheck:
// one of its VIEW + BROWSABLE + DEFAULT filters takes the URL, and the domain's
// assetlinks.json names the app and its certificate), printing
// `VERDICT<tab>ok|no-filter|no|fail` and `PACKAGE<tab>package`.
// Exit codes: 0 ok (or hosts written), 4 no filter takes it, 5 the site does
// not vouch for the app, 6 the site could not be asked, 1 unreadable, 2 usage.

package com.winapk.tools;

import com.macapk.loader.AppLinks;
import com.macapk.loader.Manifest;

import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class AppLinkCheck {
    private AppLinkCheck() {}

    public static int run(String[] args) {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        if (args.length == 3 && "hosts".equals(args[1])) {
            try {
                List<String> links = AppLinks.declaredLinks(args[0]);
                AppLinks.writeHostsFile(new File(args[2]), links);
                for (String l : links) out.println("LINK\t" + l);
                return 0;
            } catch (Throwable t) {
                System.err.println("[win.apk] app links of " + args[0] + ": " + t);
                return 1;
            }
        }
        if (args.length == 4 && "check".equals(args[1])) {
            // The roots an app trusts (the JDK's and Windows', a filtering proxy's among them), as GmsCli
            // does: with the JDK's alone a site behind such a proxy cannot be asked.
            try { com.macapk.loader.HostTrust.install(); } catch (Throwable ignored) {}
            String pkg = "";
            try {
                pkg = Manifest.parse(new File(""), args[0]).packageName;
            } catch (Throwable t) {
                System.err.println("[win.apk] app links of " + args[0] + ": " + t);
                return 1;
            }
            String v = AppLinks.outsideCheck(args[0], args[2], new File(args[3]));
            out.println("PACKAGE\t" + pkg);
            out.println("VERDICT\t" + v);
            switch (v) {
                case AppLinks.OUTSIDE_OK: return 0;
                case AppLinks.OUTSIDE_NO_FILTER: return 4;
                case AppLinks.OUTSIDE_NOT_VERIFIED: return 5;
                default: return 6;
            }
        }
        System.err.println("usage: winapk-runtime --app-links <apk> hosts <app dir>\n"
                + "       winapk-runtime --app-links <apk> check <url> <cache dir>");
        return 2;
    }
}

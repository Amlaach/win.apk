// NetworkSecurityConfigResTest -- `<application android:networkSecurityConfig>` reaches
// ApplicationInfo.networkSecurityConfigRes, and ApplicationInfo.dump() prints it the way AOSP does
// ("networkSecurityConfigRes=0x<hex>", only when set).
//
// TrustKit's initializeWithNetworkSecurityConfiguration (Arlo, issue #347) finds the manifest's policy
// by dumping the ApplicationInfo and parsing that line; without it the id read 0 and TrustKit threw
// ConfigurationException ("not properly configured for Android N") from Application.onCreate.
// A plain JVM:
//
//   javac -cp android-framework.jar;macapk-loader.jar -d out windows/test/java/com/macapk/loader/NetworkSecurityConfigResTest.java
//   java -cp android-framework.jar;macapk-loader.jar;out com.macapk.loader.NetworkSecurityConfigResTest <scratch dir>
//
// Prints ALL PASSED and exits 0 when every check passes.
package com.macapk.loader;

import android.content.pm.ApplicationInfo;
import android.util.Printer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public final class NetworkSecurityConfigResTest {

    static int failed = 0;

    static void eq(String what, Object got, Object want) {
        boolean ok = got == null ? want == null : got.equals(want);
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": got <" + got + "> want <" + want + ">"));
        if (!ok) failed++;
    }

    /** TrustKit 1.x's TrustKit$1NetSecConfigResIdRetriever, line for line: a Printer handed to
     *  ApplicationInfo.dump that keeps the hex after "networkSecurityConfigRes=0x". */
    static final class TrustKitRetriever implements Printer {
        static final String PREFIX = "networkSecurityConfigRes=0x";
        int id = -1;
        final List<String> lines = new ArrayList<>();
        @Override public void println(String x) {
            lines.add(x);
            if (id == -1 && x.contains(PREFIX)) id = Integer.parseInt(x.substring(PREFIX.length()), 16);
        }
    }

    /** The @hide field, read reflectively so this test also builds (and fails) without it. */
    static Object nsc(ApplicationInfo ai) {
        try { return ApplicationInfo.class.getField("networkSecurityConfigRes").getInt(ai); }
        catch (ReflectiveOperationException e) { return "missing field"; }
    }

    static File manifest(File root, String name, String appAttrs) throws Exception {
        File dir = new File(root, name);
        dir.mkdirs();
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"com.example." + name + "\">\n"
            + "  <application android:label=\"x\"" + appAttrs + "/>\n"
            + "</manifest>\n";
        Files.write(new File(dir, "AndroidManifest.xml").toPath(), xml.getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    public static void main(String[] args) throws Exception {
        File root = args.length > 0 ? new File(args[0]) : Files.createTempDirectory("nsc").toFile();
        root.mkdirs();

        // 1. A manifest that names a policy (the binary manifest hands the reference on as "@0x7f...").
        File pinned = manifest(root, "pinned", " android:networkSecurityConfig=\"@0x7f150004\"");
        MacApkPackageManager pm = new MacApkPackageManager("com.example.pinned", null, pinned.getPath(), null);
        ApplicationInfo ai = pm.getApplicationInfo("com.example.pinned", 0);
        eq("networkSecurityConfigRes from the manifest", nsc(ai), 0x7f150004);

        TrustKitRetriever r = new TrustKitRetriever();
        ai.dump(r, "");
        eq("dump has AOSP's line", r.lines.contains("networkSecurityConfigRes=0x7f150004"), true);
        eq("TrustKit's parse of the dump", r.id, 0x7f150004);

        // The line sits where AOSP prints it: after supportsRtl, before category.
        int rtl = -1, nsc = -1;
        for (int i = 0; i < r.lines.size(); i++) {
            if (r.lines.get(i).startsWith("supportsRtl=")) rtl = i;
            if (r.lines.get(i).startsWith("networkSecurityConfigRes=")) nsc = i;
        }
        eq("line after supportsRtl", rtl >= 0 && nsc == rtl + 1, true);

        // A copy keeps it.
        eq("copy constructor", nsc(new ApplicationInfo(ai)), 0x7f150004);

        // 2. No policy: 0 and no line (AOSP prints it only when set), so TrustKit reads its own "none".
        File plain = manifest(root, "plain", "");
        ApplicationInfo ai2 = new MacApkPackageManager("com.example.plain", null, plain.getPath(), null)
            .getApplicationInfo("com.example.plain", 0);
        eq("no networkSecurityConfig -> 0", nsc(ai2), 0);
        TrustKitRetriever r2 = new TrustKitRetriever();
        ai2.dump(r2, "");
        eq("no line without a policy", r2.id, -1);

        if (failed > 0) {
            System.out.println(failed + " check(s) failed");
            System.exit(1);
        }
        System.out.println("ALL PASSED");
    }
}

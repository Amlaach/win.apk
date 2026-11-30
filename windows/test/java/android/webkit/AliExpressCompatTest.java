package android.webkit;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * What AliExpress (Alibaba's SecurityGuard, ZCache, WindVane) needs from the framework:
 *
 *  - a @JavascriptInterface call sent in pieces (WebView.macapkSyncInjectionScript's shim, for a
 *    call longer than Chromium's 10240-character prompt message) is put back together by
 *    BridgeCallParts at its last piece, and each piece fits one prompt;
 *  - JSONObject.keySet() is there (ZCache's native code asks GetMethodID for it);
 *  - PathClassLoader takes a dex path element by what it holds: a zip of classes.dex named
 *    libsgmain.so is code, a jar of class files and a plain file are not;
 *  - a dex path list that holds a host path (SecurityGuard joins nativeLibraryDir + "/libsgmain.so"
 *    with ':') keeps the path's drive colon.
 *
 * Runs on a plain JVM with android-framework.jar and macapk-loader.jar on the class path.
 * Prints ALL PASSED, or the failures.
 */
public final class AliExpressCompatTest {
    private static int failures;

    private static void check(String what, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": " + detail));
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        // ---- long bridge calls, in pieces ----
        BridgeCallParts parts = new BridgeCallParts();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 4000; i++) big.append("א\"\\x").append(i % 10);  // quotes, backslashes, Hebrew
        String payload = new org.json.JSONObject()
            .put("ifc", "__windvane__").put("m", "take")
            .put("a", new org.json.JSONArray().put(big.toString())).toString();
        check("payload is longer than one prompt", payload.length() > 10240, "" + payload.length());

        // The shim's cut: 1500 characters a piece, each sent as JSON.stringify({__part,last,s}).
        org.json.JSONObject call = null;
        boolean earlyNull = true, fits = true;
        for (int i = 0; i < payload.length(); i += 1500) {
            boolean last = i + 1500 >= payload.length();
            String part = new org.json.JSONObject().put("__part", "t1").put("last", last)
                .put("s", payload.substring(i, Math.min(payload.length(), i + 1500))).toString();
            fits &= part.length() + 12 <= 10240;  // "macapk-jsb" + part
            org.json.JSONObject r = parts.take(new org.json.JSONObject(part));
            if (!last && r != null) earlyNull = false;
            if (last) call = r;
        }
        check("every piece fits one prompt", fits, "");
        check("pieces before the last run nothing", earlyNull, "");
        check("the last piece gives the whole call", call != null && "take".equals(call.optString("m"))
            && big.toString().equals(call.getJSONArray("a").getString(0)), String.valueOf(call).length() + " chars");
        org.json.JSONObject whole = new org.json.JSONObject(payload);
        check("a whole call is run as it is", parts.take(whole) == whole, "");

        // ---- JSONObject.keySet ----
        Method ks = org.json.JSONObject.class.getMethod("keySet");
        check("JSONObject.keySet() is public with AOSP's signature", ks.getReturnType() == Set.class, "" + ks);
        org.json.JSONObject jo = new org.json.JSONObject().put("a", 1).put("b", 2);
        check("keySet() gives the names", jo.keySet().equals(Set.of("a", "b")), "" + jo.keySet());

        // ---- PathClassLoader: a dex path element by what it holds ----
        Method holds = Class.forName("dalvik.system.PathClassLoader").getDeclaredMethod("holdsDex", File.class);
        holds.setAccessible(true);
        File dir = java.nio.file.Files.createTempDirectory("winapk-dexpath-").toFile();
        File sg = new File(dir, "libsgmain.so");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(sg))) {
            z.putNextEntry(new ZipEntry("classes.dex"));
            z.write("dex\n035\0".getBytes(StandardCharsets.ISO_8859_1));
            z.closeEntry();
        }
        File jar = new File(dir, "plain.jar");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(jar))) {
            z.putNextEntry(new ZipEntry("a/B.class"));
            z.write(new byte[] {(byte) 0xca, (byte) 0xfe});
            z.closeEntry();
        }
        File dex = new File(dir, "code.bin");
        java.nio.file.Files.write(dex.toPath(), "dex\n035\0rest".getBytes(StandardCharsets.ISO_8859_1));
        File elf = new File(dir, "libreal.so");
        java.nio.file.Files.write(elf.toPath(), new byte[] {0x7f, 'E', 'L', 'F', 2, 1, 1, 0});
        check("a zip of classes.dex named .so is code", (boolean) holds.invoke(null, sg), sg.toString());
        check("a dex file of any name is code", (boolean) holds.invoke(null, dex), dex.toString());
        check("a jar of class files is not dex", !(boolean) holds.invoke(null, jar), jar.toString());
        check("an ELF library is not", !(boolean) holds.invoke(null, elf), elf.toString());

        // ---- a dex path list with a host path keeps its drive colon ----
        Method split = Class.forName("dalvik.system.NativeLibraryPath").getDeclaredMethod("splitPathList", String.class);
        split.setAccessible(true);
        String list = "/data/app/~~a==/p-b==/base.apk:C:\\Users\\u\\data\\lib\\arm64/libsgmain.so";
        java.util.List<?> got = (java.util.List<?>) split.invoke(null, list);
        boolean windows = File.pathSeparatorChar == ';';
        check("SecurityGuard's dex path: two entries, the drive kept", !windows || (got.size() == 2
            && "C:\\Users\\u\\data\\lib\\arm64/libsgmain.so".equals(got.get(1))), String.valueOf(got));
        check("an Android list splits on ':'",
            ((java.util.List<?>) split.invoke(null, "/a/b.apk:/c/d.dex")).size() == 2, "");

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}

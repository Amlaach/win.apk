// ApacheHttpLegacyTest -- which org.apache.http class an app gets when it bundles
// its own (AppClassLoader.apacheHttpFromPlatform), as on a device: the boot class
// path's (HttpParams, SSLSocketFactory...) always the platform's; the
// org.apache.http.legacy library's the platform's for an app that has the library
// (<uses-library>, or targetSdk 27 or lower), else the app's own; Win.apk's 4.3-API
// stand-ins (SocketConfig) always the app's own. An app bundling httpcore that
// declares the library crashed with a LinkageError on HttpParams (GitHub #266).
// A plain JVM:
//
//   javac -cp "<android-framework.jar>;<macapk-loader.jar>" -d out windows/test/java/com/macapk/loader/ApacheHttpLegacyTest.java
//   java -cp "<android-framework.jar>;<macapk-loader.jar>;out" com.macapk.loader.ApacheHttpLegacyTest
//
// Prints ALL PASSED and exits 0 when every check passes.
package com.macapk.loader;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ApacheHttpLegacyTest {

    static int failed = 0;

    static void eq(String what, Object got, Object want) {
        if (got == null ? want == null : got.equals(want)) return;
        failed++;
        System.err.println("FAIL " + what + ": got <" + got + "> want <" + want + ">");
    }

    /** The "app": a class directory holding copies of the framework's classes, as
     *  an app's dex that bundles httpcore and httpclient 4.3 holds its own. */
    static final String[] BUNDLED = {
        "org.apache.http.params.HttpParams",            // boot class path
        "org.apache.http.conn.ssl.SSLSocketFactory",    // boot class path
        "org.apache.http.HttpResponse",                 // the legacy library
        "org.apache.http.params.BasicHttpParams",       // the legacy library
        "org.apache.http.config.SocketConfig",          // neither: Win.apk's 4.3 stand-in
    };

    static Manifest manifest(Path dir, String name, int targetSdk, boolean usesLegacy) throws Exception {
        Path xml = dir.resolve(name + ".xml");
        Files.writeString(xml, "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\""
                + " package=\"com.example.http\">\n"
                + "  <uses-sdk android:minSdkVersion=\"21\" android:targetSdkVersion=\"" + targetSdk + "\"/>\n"
                + "  <application>\n"
                + (usesLegacy ? "    <uses-library android:name=\"org.apache.http.legacy\""
                        + " android:required=\"false\"/>\n" : "")
                + "  </application>\n"
                + "</manifest>\n", StandardCharsets.UTF_8);
        return Manifest.parse(xml.toFile());
    }

    static void boot(Manifest m) throws Exception {
        Field f = Boot.class.getDeclaredField("sManifest");
        f.setAccessible(true);
        f.set(null, m);
    }

    /** Who defined each bundled class, for an app with this manifest: "platform" or "app". */
    static String[] origins(Path appClasses, Path appDir, Manifest m) throws Exception {
        boot(m);
        ClassLoader platform = ApacheHttpLegacyTest.class.getClassLoader();
        try (AppClassLoader app = new AppClassLoader(new URL[] {appClasses.toUri().toURL()}, platform,
                null, appDir.toFile(), null, null)) {
            String[] out = new String[BUNDLED.length];
            for (int i = 0; i < BUNDLED.length; i++) {
                ClassLoader l = app.loadClass(BUNDLED[i]).getClassLoader();
                out[i] = l == app ? "app" : l == platform ? "platform" : String.valueOf(l);
            }
            return out;
        }
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("apache-http-legacy-test");
        Path appClasses = Files.createDirectories(tmp.resolve("classes"));
        Path appDir = Files.createDirectories(tmp.resolve("app"));
        ClassLoader platform = ApacheHttpLegacyTest.class.getClassLoader();
        for (String c : BUNDLED) {
            String res = c.replace('.', '/') + ".class";
            try (InputStream in = platform.getResourceAsStream(res)) {
                if (in == null) throw new IllegalStateException("not in the framework: " + c);
                Path to = appClasses.resolve(res);
                Files.createDirectories(to.getParent());
                Files.write(to, in.readAllBytes());
            }
        }

        Manifest declares = manifest(tmp, "declares", 34, true);
        eq("<uses-library> parsed", declares.usesLibraries, java.util.List.of("org.apache.http.legacy"));
        eq("the library's class list is in macapk-loader.jar",
                AppClassLoader.class.getResource("apache-http-legacy.txt") != null, true);

        String[] o = origins(appClasses, appDir, declares);
        eq("declares: HttpParams", o[0], "platform");
        eq("declares: SSLSocketFactory", o[1], "platform");
        eq("declares: HttpResponse", o[2], "platform");
        eq("declares: BasicHttpParams", o[3], "platform");
        eq("declares: SocketConfig", o[4], "app");

        o = origins(appClasses, appDir, manifest(tmp, "none", 34, false));
        eq("targetSdk 34, no library: HttpParams", o[0], "platform");
        eq("targetSdk 34, no library: SSLSocketFactory", o[1], "platform");
        eq("targetSdk 34, no library: HttpResponse", o[2], "app");
        eq("targetSdk 34, no library: BasicHttpParams", o[3], "app");
        eq("targetSdk 34, no library: SocketConfig", o[4], "app");

        o = origins(appClasses, appDir, manifest(tmp, "old", 27, false));
        eq("targetSdk 27: HttpResponse", o[2], "platform");
        eq("targetSdk 27: BasicHttpParams", o[3], "platform");
        eq("targetSdk 27: SocketConfig", o[4], "app");

        boot(null);
        if (failed > 0) {
            System.err.println(failed + " check(s) failed");
            System.exit(1);
        }
        System.out.println("ApacheHttpLegacyTest: ALL PASSED");
    }
}

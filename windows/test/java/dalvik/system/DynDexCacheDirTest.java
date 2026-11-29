package dalvik.system;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * The directory dynamic DEX conversions go to (MacApkDexConverter.cacheDir) when
 * the app's data dir is its Android name, "/data/user/0/<package>", as Win.apk
 * hands it to VMRuntime: the same folder by its host name, winapk.data.dir, so
 * that a jar in it is one URLClassPath opens. On Windows URLClassPath turns
 * file:/data/... into \data\... (a folder at the drive's root, not the app's)
 * and drops a jar it cannot open without a word: every class of a packer's
 * in-memory DEX was a ClassNotFoundException (soundcore).
 *
 * Runs on a plain JVM with android-framework.jar and macapk-loader.jar on the
 * class path. Prints ALL PASSED, or the failures.
 */
public final class DynDexCacheDirTest {
    private static int failures;

    private static void check(String what, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": " + detail));
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        Path host = Files.createTempDirectory("winapk-data-");
        String pkg = "test.dyndex.p" + ProcessHandle.current().pid();
        System.setProperty("winapk.data.dir", host.toString());
        VMRuntime.setProcessDataDirectory("/data/user/0/" + pkg);

        Method m = MacApkDexConverter.class.getDeclaredMethod("cacheDir");
        m.setAccessible(true);
        Path dir = (Path) m.invoke(null);
        check("the cache dir is under the data dir's host name", dir.startsWith(host), String.valueOf(dir));
        check("it exists", Files.isDirectory(dir), String.valueOf(dir));

        // What the app loader does with a converted jar there: open it through its URL.
        Path jar = dir.resolve("probe.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("probe.txt"));
            out.write("ok".getBytes());
            out.closeEntry();
        }
        try (URLClassLoader l = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
            check("a jar there is found through its URL", l.getResource("probe.txt") != null, jar.toUri().toString());
        }

        // Without winapk.data.dir (a JVM that is not an app's), the Android path stays as it was.
        System.clearProperty("winapk.data.dir");
        Path plain = (Path) m.invoke(null);
        check("without winapk.data.dir the data dir is used as given",
                plain.toString().replace(File.separatorChar, '/').contains("/data/user/0/" + pkg), String.valueOf(plain));
        // The unfixed path made <drive root>/data/user/0/<pkg>: removed, and the folders above it when
        // that leaves them empty.
        File made = new File(new File(File.separator), "data" + File.separator + "user" + File.separator + "0"
                + File.separator + pkg);
        deleteTree(made);
        for (File up = made.getParentFile(); up != null && up.getParentFile() != null; up = up.getParentFile()) {
            if (!up.delete()) break;  // not empty, or not there
        }
        deleteTree(host.toFile());

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}

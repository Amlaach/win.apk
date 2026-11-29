// AndroidCAStoreTest -- the "AndroidCAStore" KeyStore (AndroidCAStoreSpi) splits the
// host's anchors as a device does: HostTrust's "jdk-<n>" entries are "system:" ones,
// its "windows-<n>" entries (the roots only Windows trusts: a filtering proxy's, a
// company's) are "user:<subject_hash_old>.<n>" ones, as Conscrypt names the CAs a
// user installed, and each is written to cacerts-added as PEM. A plain JVM:
//
//   javac -d out runtime/java/android/security/keystore/AndroidCAStoreSpi.java \
//         runtime/java/com/macapk/loader/NativeLog.java windows/test/java/AndroidCAStoreTest.java
//   java -cp out AndroidCAStoreTest
//
// Exits 0 when every check passes; prints and counts the failures otherwise.

import android.security.keystore.AndroidCAStoreSpi;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

public final class AndroidCAStoreTest {

    static int failed = 0;

    static void eq(String what, Object got, Object want) {
        if (got == null ? want == null : got.equals(want)) return;
        failed++;
        System.err.println("FAIL " + what + ": got <" + got + "> want <" + want + ">");
    }

    static void tru(String what, boolean cond) {
        if (cond) return;
        failed++;
        System.err.println("FAIL " + what + ": expected true");
    }

    // Let's Encrypt's ISRG Root X1; `openssl x509 -subject_hash_old` prints 6187b673 for it,
    // and Android ships it as /system/etc/security/cacerts/6187b673.0.
    static final String ISRG_X1 =
        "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"
        + "m+kXQ99b21/+jh5Xos1AnX5iItreGCc=";

    public static void main(String[] args) throws Exception {
        X509Certificate isrg = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(java.util.Base64.getDecoder().decode(ISRG_X1)));
        // A public root (from the JDK's own set) and the stand-in for a root only Windows trusts.
        X509Certificate pub = null;
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (!(tm instanceof X509TrustManager)) continue;
            for (X509Certificate c : ((X509TrustManager) tm).getAcceptedIssuers()) {
                if (!c.equals(isrg)) { pub = c; break; }
            }
        }
        tru("the JDK has public roots", pub != null);

        File tmp = Files.createTempDirectory("ca-store-test").toFile();
        File added = new File(tmp, "cacerts-added");
        tru("mkdir", added.mkdirs());
        File stale = new File(added, "0badc0de.0");
        Files.write(stale.toPath(), new byte[] {1});
        File unrelated = new File(added, "README");
        Files.write(unrelated.toPath(), new byte[] {1});

        KeyStore merged = KeyStore.getInstance("JKS");
        merged.load(null, null);
        merged.setCertificateEntry("jdk-0", pub);
        merged.setCertificateEntry("windows-0", isrg);
        File store = new File(tmp, "trust.jks");
        try (FileOutputStream out = new FileOutputStream(store)) {
            merged.store(out, "pw".toCharArray());
        }
        System.setProperty("javax.net.ssl.trustStore", store.getPath());
        System.setProperty("javax.net.ssl.trustStoreType", "JKS");
        System.setProperty("javax.net.ssl.trustStorePassword", "pw");
        System.setProperty("winapk.cacerts.added", added.getPath());

        KeyStore ks = KeyStore.getInstance("AndroidCAStore", new java.security.Provider("t", "1", "t") {
            { put("KeyStore.AndroidCAStore", AndroidCAStoreSpi.class.getName()); }
        });
        ks.load(null, null);
        List<String> aliases = Collections.list(ks.aliases());
        Collections.sort(aliases);
        eq("aliases", aliases, List.of("system:0", "user:6187b673.0"));
        eq("system:0", ks.getCertificate("system:0"), pub);
        eq("user:6187b673.0", ks.getCertificate("user:6187b673.0"), isrg);
        eq("alias of the Windows root", ks.getCertificateAlias(isrg), "user:6187b673.0");

        File pem = new File(added, "6187b673.0");
        tru("cacerts-added/6187b673.0 written", pem.isFile());
        X509Certificate back = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(Files.readAllBytes(pem.toPath())));
        eq("cacerts-added/6187b673.0 holds the root", back, isrg);
        tru("PEM", new String(Files.readAllBytes(pem.toPath()), "US-ASCII").startsWith("-----BEGIN CERTIFICATE-----\n"));
        tru("a CA Windows no longer trusts is removed", !stale.exists());
        tru("a file that is not a CA's is left", unrelated.exists());

        // A second store leaves an unchanged file alone.
        long before = pem.lastModified();
        tru("set an old time", pem.setLastModified(before - 60_000));
        KeyStore again = KeyStore.getInstance("AndroidCAStore", ks.getProvider());
        again.load(null, null);
        eq("unchanged file not rewritten", pem.lastModified(), before - 60_000);

        // Not HostTrust's store: every default anchor is a system one, as before.
        System.clearProperty("javax.net.ssl.trustStore");
        List<X509Certificate> system = new ArrayList<>(), user = new ArrayList<>();
        AndroidCAStoreSpi.split(system, user);
        tru("default anchors are system ones", !system.isEmpty() && user.isEmpty());

        if (failed > 0) {
            System.err.println(failed + " check(s) failed");
            System.exit(1);
        }
        System.out.println("AndroidCAStoreTest: all checks passed");
    }
}

package android.security.keystore;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.io.OutputStream;
import java.security.Key;
import java.security.KeyStore;
import java.security.KeyStoreSpi;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * The {@code "AndroidCAStore"} KeyStore type: the device's CA trust store, the system's CAs ("system:")
 * and the ones its user installed ("user:"; see split below).
 *
 * On a device this is Conscrypt's TrustedCertificateKeyStoreSpi, registered under
 * the literal type name "AndroidCAStore", and apps reach it as
 * {@code KeyStore.getInstance("AndroidCAStore")} to enumerate or pin the system
 * root CAs. Without it that call throws
 * {@code KeyStoreException: AndroidCAStore not found}.
 *
 * MEASURED on Instagram 445: Facebook's lacrima crash reporter builds its TLS
 * stack on the Lacrima_sender thread and does exactly that lookup; the throw was
 * wrapped in an AssertionError, uncaught, so the app's AOSP-style
 * KillApplicationHandler ended the process with System.exit(10). Generic -- this
 * is the standard way to read the system trust anchors, so any app doing cert
 * pinning or trust inspection needs it.
 *
 * We back it with the HOST's real trust anchors rather than inventing a set: the
 * default {@link TrustManagerFactory} initialised with a null KeyStore yields the
 * JDK's own CA list, which on this platform IS the machine's trusted set. That
 * keeps the answer honest (the app sees the CAs that will actually validate its
 * connections) instead of an empty store that would silently fail every pin.
 *
 * READ-ONLY, like the device's: the system trust store is not app-writable, so
 * the mutating operations throw {@link KeyStoreException} as Conscrypt's does.
 */
public class AndroidCAStoreSpi extends KeyStoreSpi {

    /** Built once on first use; an in-memory store holding the host CA set. */
    private KeyStore delegate;

    /** Where a device keeps the CAs its user added (Conscrypt's TrustedCertificateStore,
     *  {@code /data/misc/user/<user>/cacerts-added}); a property moves it for the test. */
    static String userCaDir() {
        return System.getProperty("winapk.cacerts.added", "/data/misc/user/0/cacerts-added");
    }

    private synchronized KeyStore delegate() {
        if (delegate != null) return delegate;
        KeyStore ks;
        try {
            ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            List<X509Certificate> system = new ArrayList<>();
            List<X509Certificate> user = new ArrayList<>();
            split(system, user);
            int n = 0;
            for (X509Certificate c : system) {
                // Conscrypt aliases system anchors "system:<file>"; the exact form is
                // not contractual, only that each anchor has a stable alias.
                ks.setCertificateEntry("system:" + (n++), c);
            }
            // The user's: "user:<subject_hash_old>.<n>", the name of its file in
            // cacerts-added, as Conscrypt's TrustedCertificateStore names them.
            Map<String, Integer> seen = new HashMap<>();
            List<String> names = new ArrayList<>();
            for (X509Certificate c : user) {
                String hash = subjectHashOld(c);
                String name = hash + "." + (seen.merge(hash, 1, Integer::sum) - 1);
                ks.setCertificateEntry("user:" + name, c);
                names.add(name);
            }
            writeUserCaDir(user, names);
            log(false, "system trust store built from the host's CA set (" + n + " system anchors, "
                    + user.size() + " that only Windows trusts as the user's)");
        } catch (Throwable t) {
            log(true, "could not build the system trust store (" + t + "); serving it empty");
            try { ks = KeyStore.getInstance(KeyStore.getDefaultType()); ks.load(null, null); }
            catch (Throwable t2) { ks = null; }
        }
        delegate = ks;
        return delegate;
    }

    /**
     * The host's anchors, split as a device splits them. The public CAs (the JDK's,
     * the kind of set a phone's system store ships) are "system:" entries. The roots
     * only Windows trusts -- a filtering proxy's, a company's TLS inspection, a CA
     * the user installed -- are what a phone has when its user installs a CA
     * (Settings > Security > Install a certificate), so they are "user:" entries.
     * The difference matters: Chrome verifies against the root store it ships and
     * takes the device's "user:" entries (X509Util.getUserAddedRoots) as locally
     * trusted roots; it ignores the "system:" ones. Behind a filtering proxy every
     * HTTPS page otherwise failed with ERR_CERT_AUTHORITY_INVALID (-202).
     *
     * HostTrust.install merged both into the JVM's default trust store, the JDK's as
     * "jdk-<n>" and the ones only Windows trusts as "windows-<n>": read that file when
     * it is the one in use. Without it (another trust store, or not on Windows) every
     * default anchor is a system one, as before.
     */
    public static void split(List<X509Certificate> system, List<X509Certificate> user) throws Exception {
        String path = System.getProperty("javax.net.ssl.trustStore");
        if (path != null && "JKS".equalsIgnoreCase(System.getProperty("javax.net.ssl.trustStoreType"))) {
            KeyStore merged = KeyStore.getInstance("JKS");
            String pw = System.getProperty("javax.net.ssl.trustStorePassword");
            try (InputStream in = new FileInputStream(path)) {
                merged.load(in, pw == null ? null : pw.toCharArray());
            }
            boolean hostTrust = false;
            for (String alias : Collections.list(merged.aliases())) {
                Certificate c = merged.getCertificate(alias);
                if (!(c instanceof X509Certificate)) continue;
                if (alias.startsWith("windows-")) {
                    user.add((X509Certificate) c);
                    hostTrust = true;
                } else {
                    system.add((X509Certificate) c);
                    hostTrust |= alias.startsWith("jdk-");
                }
            }
            if (hostTrust) return;
            system.clear();
            user.clear();
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);          // null => the platform default CAs
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) Collections.addAll(system, ((X509TrustManager) tm).getAcceptedIssuers());
        }
    }

    /** OpenSSL's X509_NAME_hash_old: the first four bytes of the MD5 of the subject's
     *  DER, little-endian, as eight hex digits; Android names a CA's file after it. */
    static String subjectHashOld(X509Certificate c) throws Exception {
        byte[] md5 = MessageDigest.getInstance("MD5").digest(c.getSubjectX500Principal().getEncoded());
        long h = (md5[0] & 0xffL) | (md5[1] & 0xffL) << 8 | (md5[2] & 0xffL) << 16 | (md5[3] & 0xffL) << 24;
        return String.format("%08x", h);
    }

    /**
     * The user's CAs where a device keeps them, one PEM file per CA named
     * <subject_hash_old>.<n>, for code that reads the directory itself (an app's
     * own TLS stack). Written from the Windows store only where it differs: a file
     * already there with the same bytes is left alone, and one Windows no longer
     * trusts is removed. Nothing of Windows' changes.
     */
    static void writeUserCaDir(List<X509Certificate> user, List<String> names) {
        try {
            File dir = new File(userCaDir());
            if (user.isEmpty() && !dir.isDirectory()) return;
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            Set<String> keep = new HashSet<>(names);
            String[] old = dir.list();
            if (old != null) {
                for (String f : old) {
                    if (!keep.contains(f) && HASH_NAME.matcher(f).matches()) new File(dir, f).delete();
                }
            }
            Base64.Encoder b64 = Base64.getMimeEncoder(64, new byte[] {'\n'});
            for (int i = 0; i < user.size(); i++) {
                byte[] pem = ("-----BEGIN CERTIFICATE-----\n" + b64.encodeToString(user.get(i).getEncoded())
                        + "\n-----END CERTIFICATE-----\n").getBytes(StandardCharsets.US_ASCII);
                File f = new File(dir, names.get(i));
                if (f.isFile() && Arrays.equals(Files.readAllBytes(f.toPath()), pem)) continue;
                File part = new File(dir, names.get(i) + ".part");
                Files.write(part.toPath(), pem);
                Files.move(part.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            log(true, "could not write the user's CAs to " + userCaDir() + " (" + t + ")");
        }
    }

    private static final Pattern HASH_NAME = Pattern.compile("[0-9a-f]{8}\\.[0-9]+");

    // NativeLog is a native: a bare JVM (the unit test) has none bound.
    private static void log(boolean warn, String m) {
        try {
            if (warn) com.macapk.loader.NativeLog.w("AndroidCAStore", m);
            else com.macapk.loader.NativeLog.i("AndroidCAStore", m);
        } catch (Throwable t) {
            System.err.println("[AndroidCAStore] " + m);
        }
    }

    @Override public Key engineGetKey(String alias, char[] password) { return null; }

    @Override public Certificate[] engineGetCertificateChain(String alias) {
        Certificate c = engineGetCertificate(alias);
        return c == null ? null : new Certificate[] { c };
    }

    @Override public Certificate engineGetCertificate(String alias) {
        KeyStore d = delegate();
        if (d == null || alias == null) return null;
        try { return d.getCertificate(alias); } catch (Throwable t) { return null; }
    }

    @Override public Date engineGetCreationDate(String alias) {
        KeyStore d = delegate();
        if (d == null || alias == null) return null;
        try { return d.getCreationDate(alias); } catch (Throwable t) { return null; }
    }

    @Override public Enumeration<String> engineAliases() {
        KeyStore d = delegate();
        if (d == null) return Collections.emptyEnumeration();
        try { return d.aliases(); } catch (Throwable t) { return Collections.emptyEnumeration(); }
    }

    @Override public boolean engineContainsAlias(String alias) {
        KeyStore d = delegate();
        if (d == null || alias == null) return false;
        try { return d.containsAlias(alias); } catch (Throwable t) { return false; }
    }

    @Override public int engineSize() {
        KeyStore d = delegate();
        if (d == null) return 0;
        try { return d.size(); } catch (Throwable t) { return 0; }
    }

    @Override public boolean engineIsKeyEntry(String alias) { return false; }

    @Override public boolean engineIsCertificateEntry(String alias) {
        return engineContainsAlias(alias);
    }

    @Override public String engineGetCertificateAlias(Certificate cert) {
        KeyStore d = delegate();
        if (d == null || cert == null) return null;
        try { return d.getCertificateAlias(cert); } catch (Throwable t) { return null; }
    }

    // ---- mutation: the system trust store is not app-writable ----
    @Override public void engineSetKeyEntry(String a, Key k, char[] p, Certificate[] c)
            throws java.security.KeyStoreException {
        throw new java.security.KeyStoreException("AndroidCAStore is read-only");
    }

    @Override public void engineSetKeyEntry(String a, byte[] k, Certificate[] c)
            throws java.security.KeyStoreException {
        throw new java.security.KeyStoreException("AndroidCAStore is read-only");
    }

    @Override public void engineSetCertificateEntry(String a, Certificate c)
            throws java.security.KeyStoreException {
        throw new java.security.KeyStoreException("AndroidCAStore is read-only");
    }

    @Override public void engineDeleteEntry(String a) throws java.security.KeyStoreException {
        throw new java.security.KeyStoreException("AndroidCAStore is read-only");
    }

    /** load/store are no-ops: the anchors come from the platform, not a stream. */
    @Override public void engineStore(OutputStream stream, char[] password) { }

    @Override public void engineLoad(InputStream stream, char[] password) { delegate(); }
}

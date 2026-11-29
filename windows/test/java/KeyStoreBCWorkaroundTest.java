// KeyStoreBCWorkaroundTest -- the "AndroidKeyStoreBCWorkaround" JCE provider, which
// AndroidKeyStoreProvider.install() registers next to "AndroidKeyStore" as on a device, and the
// calls apps make through it with AndroidKeyStore keys:
//
//  - flutter_secure_storage's RSACipher18Implementation: an RSA pair minted in AndroidKeyStore,
//    the AES key wrapped with the certificate's public key and unwrapped with the private key, by
//    Cipher.getInstance("RSA/ECB/PKCS1Padding", "AndroidKeyStoreBCWorkaround");
//  - its OAEP variant (RSA/ECB/OAEPWithSHA-256AndMGF1Padding, MGF1 SHA-1);
//  - AES/GCM/NoPadding and AES/CBC/PKCS7Padding with an AndroidKeyStore AES key;
//  - HmacSHA256 with an AndroidKeyStore HMAC key; SHA256withECDSA with an AndroidKeyStore EC key.
//
// Without the provider every one of these throws NoSuchProviderException (Dreamehome:
// "SecureStorageAndroid: StorageCipher initialization failed").
//
//   javac -cp android-framework.jar -d out windows/test/java/KeyStoreBCWorkaroundTest.java
//   MACAPK_LOG_LEVEL=7 winapk-runtime --data <scratch dir> --java-test "android-framework.jar;out" KeyStoreBCWorkaroundTest
//
// Exits 0 when every check passes.

import android.security.keystore.AndroidKeyStoreProvider;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Security;
import java.security.Signature;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

public final class KeyStoreBCWorkaroundTest {
    private static final String BCW = "AndroidKeyStoreBCWorkaround";
    private static final byte[] PLAIN = "The quick brown fox jumps over the lazy dog".getBytes();
    private static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) failures++;
    }

    private interface Step { boolean run() throws Exception; }

    private static void step(String what, Step s) {
        try {
            check(s.run(), what);
        } catch (Exception e) {
            check(false, what + " -- " + e);
            e.printStackTrace(System.out);
        }
    }

    private static KeyStore keyStore() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return ks;
    }

    private static KeyPair rsaPair(String alias, String padding) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
        g.initialize(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(2048)
            .setBlockModes(KeyProperties.BLOCK_MODE_ECB)
            .setEncryptionPaddings(padding)
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
            .build());
        return g.generateKeyPair();
    }

    /** RSACipher18Implementation.wrap/unwrap: public key from the certificate, private key from getKey. */
    private static boolean wrapRoundTrip(String alias, String transformation, OAEPParameterSpec spec) throws Exception {
        KeyStore ks = keyStore();
        PublicKey pub = ks.getCertificate(alias).getPublicKey();
        PrivateKey priv = (PrivateKey) ks.getKey(alias, null);
        SecretKey aes = new SecretKeySpec(Arrays.copyOf("0123456789abcdef".getBytes(), 16), "AES");

        Cipher wrap = Cipher.getInstance(transformation, BCW);
        if (spec == null) wrap.init(Cipher.WRAP_MODE, pub); else wrap.init(Cipher.WRAP_MODE, pub, spec);
        byte[] wrapped = wrap.wrap(aes);

        Cipher unwrap = Cipher.getInstance(transformation, BCW);
        if (spec == null) unwrap.init(Cipher.UNWRAP_MODE, priv); else unwrap.init(Cipher.UNWRAP_MODE, priv, spec);
        SecretKey back = (SecretKey) unwrap.unwrap(wrapped, "AES", Cipher.SECRET_KEY);
        return wrap.getProvider().getName().equals(BCW) && wrapped.length == 256
            && Arrays.equals(back.getEncoded(), aes.getEncoded());
    }

    private static SecretKey aesKey(String alias, String mode, String padding) throws Exception {
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(mode).setEncryptionPaddings(padding).setKeySize(256).build());
        return g.generateKey();
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("bcw-test").toFile();
        AndroidKeyStoreProvider.macapkConfigure(dir);
        AndroidKeyStoreProvider.install();

        check(Security.getProvider("AndroidKeyStore") != null, "AndroidKeyStore provider is installed");
        check(Security.getProvider(BCW) != null, BCW + " provider is installed");
        step("install() is idempotent", () -> {
            AndroidKeyStoreProvider.install();
            return Arrays.stream(Security.getProviders()).filter(p -> p.getName().equals(BCW)).count() == 1;
        });
        // Appended last, as AndroidKeyStore is: unqualified lookups never resolve to it.
        step("unqualified AES/GCM/NoPadding does not resolve to " + BCW,
            () -> !Cipher.getInstance("AES/GCM/NoPadding").getProvider().getName().startsWith("AndroidKeyStore"));
        step("unqualified RSA/ECB/PKCS1Padding does not resolve to " + BCW,
            () -> !Cipher.getInstance("RSA/ECB/PKCS1Padding").getProvider().getName().startsWith("AndroidKeyStore"));

        // flutter_secure_storage, PKCS#1 (the plugin's default RSA cipher).
        rsaPair("fss_pkcs1", KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1);
        step("RSA/ECB/PKCS1Padding wraps with the cert public key, unwraps with the keystore private key",
            () -> wrapRoundTrip("fss_pkcs1", "RSA/ECB/PKCS1Padding", null));
        step("RSA/NONE/PKCS1Padding (AOSP alias) resolves",
            () -> Cipher.getInstance("RSA/NONE/PKCS1Padding", BCW).getProvider().getName().equals(BCW));

        // flutter_secure_storage, OAEP (RSACipherOAEPImplementation).
        rsaPair("fss_oaep", KeyProperties.ENCRYPTION_PADDING_RSA_OAEP);
        OAEPParameterSpec oaep = new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT);
        step("RSA/ECB/OAEPWithSHA-256AndMGF1Padding wrap/unwrap round trip",
            () -> wrapRoundTrip("fss_oaep", "RSA/ECB/OAEPWithSHA-256AndMGF1Padding", oaep));
        step("RSA/ECB/OAEPPadding resolves",
            () -> Cipher.getInstance("RSA/ECB/OAEPPadding", BCW).getProvider().getName().equals(BCW));

        // AES with an AndroidKeyStore key.
        SecretKey gcmKey = aesKey("aes_gcm", KeyProperties.BLOCK_MODE_GCM, KeyProperties.ENCRYPTION_PADDING_NONE);
        step("AES/GCM/NoPadding encrypt/decrypt round trip with a keystore key", () -> {
            Cipher enc = Cipher.getInstance("AES/GCM/NoPadding", BCW);
            enc.init(Cipher.ENCRYPT_MODE, gcmKey);
            byte[] ct = enc.doFinal(PLAIN);
            Cipher dec = Cipher.getInstance("AES/GCM/NoPadding", BCW);
            dec.init(Cipher.DECRYPT_MODE, keyStore().getKey("aes_gcm", null), new GCMParameterSpec(128, enc.getIV()));
            return enc.getIV().length == 12 && ct.length == PLAIN.length + 16 && Arrays.equals(dec.doFinal(ct), PLAIN);
        });
        SecretKey cbcKey = aesKey("aes_cbc", KeyProperties.BLOCK_MODE_CBC, KeyProperties.ENCRYPTION_PADDING_PKCS7);
        step("AES/CBC/PKCS7Padding encrypt/decrypt round trip with a keystore key", () -> {
            Cipher enc = Cipher.getInstance("AES/CBC/PKCS7Padding", BCW);
            enc.init(Cipher.ENCRYPT_MODE, cbcKey);
            byte[] ct = enc.doFinal(PLAIN);
            Cipher dec = Cipher.getInstance("AES/CBC/PKCS7Padding", BCW);
            dec.init(Cipher.DECRYPT_MODE, cbcKey, new IvParameterSpec(enc.getIV()));
            return ct.length == 48 && Arrays.equals(dec.doFinal(ct), PLAIN);
        });
        step("AES with a non-keystore key is refused (as on a device)", () -> {
            try {
                Cipher.getInstance("AES/GCM/NoPadding", BCW).init(Cipher.ENCRYPT_MODE, new SecretKeySpec(new byte[16], "AES"));
                return false;
            } catch (java.security.InvalidKeyException expected) {
                return true;
            }
        });

        // HMAC with an AndroidKeyStore key: same tag as the JDK's HmacSHA256 over the same key.
        step("HmacSHA256 with a keystore key", () -> {
            KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder("hmac", KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY).build());
            SecretKey k = g.generateKey();
            Mac mac = Mac.getInstance("HmacSHA256", BCW);
            mac.init(k);
            byte[] tag = mac.doFinal(PLAIN);
            Mac ref = Mac.getInstance("HmacSHA256", "SunJCE");
            ref.init(k);
            return mac.getProvider().getName().equals(BCW) && Arrays.equals(tag, ref.doFinal(PLAIN));
        });

        // Signature with an AndroidKeyStore EC key.
        step("SHA256withECDSA signs with the keystore key, verifies with the cert key", () -> {
            KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            g.initialize(new KeyGenParameterSpec.Builder("ec", KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256).build());
            g.generateKeyPair();
            KeyStore ks = keyStore();
            Signature s = Signature.getInstance("SHA256withECDSA", BCW);
            s.initSign((PrivateKey) ks.getKey("ec", null));
            s.update(PLAIN);
            byte[] sig = s.sign();
            Signature v = Signature.getInstance("SHA256withECDSA", BCW);
            v.initVerify(ks.getCertificate("ec").getPublicKey());
            v.update(PLAIN);
            return v.verify(sig);
        });

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}

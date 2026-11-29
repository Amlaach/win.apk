package android.security.keystore;

import java.security.Provider;

// android.security.keystore.AndroidKeyStoreBCWorkaroundProvider: the second JCE
// provider AndroidKeyStoreProvider.install() registers in every app process,
// named "AndroidKeyStoreBCWorkaround". On a device it holds the Cipher, Mac and
// Signature implementations that work with AndroidKeyStore keys (AOSP
// frameworks/base keystore/java/android/security/keystore2/
// AndroidKeyStoreBCWorkaroundProvider.java), and apps name it explicitly:
//
//   flutter_secure_storage (RSACipher18Implementation, the default cipher of the
//   most used Flutter secure-storage plugin):
//     Cipher.getInstance("RSA/ECB/PKCS1Padding", "AndroidKeyStoreBCWorkaround")
//   and its OAEP variant:
//     Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding", "AndroidKeyStoreBCWorkaround")
//
// Without the provider those calls throw NoSuchProviderException, the plugin
// cannot wrap its AES key and every read/write of secure storage fails
// (Dreamehome: "SecureStorageAndroid: StorageCipher initialization failed").
//
// The services are the ones AndroidKeyStoreProvider already routes for Win.apk's
// software-backed keys (AndroidKeyStoreAesCipherSpi / AndroidKeyStoreRsaCipherSpi /
// AndroidKeyStoreSignatureSpi), so a key minted through "AndroidKeyStore" works
// the same through either name. Registered under the base algorithm with the
// modes and paddings as attributes (AOSP lists each full transformation; the JCE
// resolves "AES/GCM/NoPadding" against "AES" + SupportedModes/Paddings the same
// way, and calls engineSetMode/engineSetPadding, which these SPIs need).
//
// As in AOSP: AES only accepts AndroidKeyStore AES keys; RSA encrypts/wraps with
// any RSA public key and decrypts/unwraps with the AndroidKeyStore private key;
// the HMAC Macs take the AndroidKeyStore HMAC key (here a software SecretKeySpec).
// DESede (3DES keystore keys) is not offered: Win.apk's KeyGenerator does not
// mint them.
public class AndroidKeyStoreBCWorkaroundProvider extends Provider {
    static final String PROVIDER_NAME = "AndroidKeyStoreBCWorkaround";
    private static final String PKG = "android.security.keystore.";

    public AndroidKeyStoreBCWorkaroundProvider() {
        super(PROVIDER_NAME, "1.0", "Android KeyStore security provider to work around Bouncy Castle");

        put("Cipher.AES", PKG + "AndroidKeyStoreAesCipherSpi");
        put("Cipher.AES SupportedKeyClasses", PKG + "AndroidKeyStoreAesKey");
        put("Cipher.AES SupportedModes", "GCM|CBC|CTR|ECB");
        put("Cipher.AES SupportedPaddings", "NOPADDING|PKCS5PADDING|PKCS7PADDING");

        put("Cipher.RSA", PKG + "AndroidKeyStoreRsaCipherSpi");
        put("Cipher.RSA SupportedKeyClasses", PKG + "AndroidKeyStorePrivateKey|java.security.PublicKey");
        put("Cipher.RSA SupportedModes", "ECB|NONE");
        put("Cipher.RSA SupportedPaddings",
            "NOPADDING|PKCS1PADDING|OAEPPADDING|OAEPWITHSHA-?(1|224|256|384|512)ANDMGF1PADDING");

        for (String digest : new String[]{"SHA1", "SHA224", "SHA256", "SHA384", "SHA512"}) {
            put("Mac.Hmac" + digest, PKG + "AndroidKeyStoreHmacSpi$" + digest);
            put("Signature." + digest + "withRSA", PKG + "AndroidKeyStoreSignatureSpi$" + digest + "RSA");
            put("Signature." + digest + "withRSA SupportedKeyClasses", PKG + "AndroidKeyStorePrivateKey|java.security.PublicKey");
            put("Signature." + digest + "withECDSA", PKG + "AndroidKeyStoreSignatureSpi$" + digest + "EC");
            put("Signature." + digest + "withECDSA SupportedKeyClasses", PKG + "AndroidKeyStorePrivateKey|java.security.PublicKey");
        }
        put("Signature.RSASSA-PSS", PKG + "AndroidKeyStoreSignatureSpi$PSS");
        put("Signature.RSASSA-PSS SupportedKeyClasses", PKG + "AndroidKeyStorePrivateKey|java.security.PublicKey");
    }
}

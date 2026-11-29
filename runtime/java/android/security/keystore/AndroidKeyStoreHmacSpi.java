package android.security.keystore;

import java.security.*;
import java.security.spec.AlgorithmParameterSpec;
import javax.crypto.Mac;
import javax.crypto.MacSpi;
import javax.crypto.SecretKey;

/** The HMAC Macs of "AndroidKeyStoreBCWorkaround" (AOSP AndroidKeyStoreHmacSpi):
 * the AndroidKeyStore HMAC key is a software SecretKeySpec here, so the work is
 * the JDK's HmacSHA*. Only secret keys of the matching HMAC algorithm are taken,
 * as on a device. */
public abstract class AndroidKeyStoreHmacSpi extends MacSpi {
    private final String algorithm;
    private Mac delegate;
    AndroidKeyStoreHmacSpi(String algorithm) { this.algorithm = algorithm; }
    public static final class SHA1 extends AndroidKeyStoreHmacSpi { public SHA1() { super("HmacSHA1"); } }
    public static final class SHA224 extends AndroidKeyStoreHmacSpi { public SHA224() { super("HmacSHA224"); } }
    public static final class SHA256 extends AndroidKeyStoreHmacSpi { public SHA256() { super("HmacSHA256"); } }
    public static final class SHA384 extends AndroidKeyStoreHmacSpi { public SHA384() { super("HmacSHA384"); } }
    public static final class SHA512 extends AndroidKeyStoreHmacSpi { public SHA512() { super("HmacSHA512"); } }

    private Mac mac() {
        if (delegate == null) throw new IllegalStateException("Not initialized");
        return delegate;
    }
    @Override protected int engineGetMacLength() {
        return switch (algorithm) {
            case "HmacSHA1" -> 20; case "HmacSHA224" -> 28; case "HmacSHA256" -> 32;
            case "HmacSHA384" -> 48; default -> 64;
        };
    }
    @Override protected void engineInit(Key key, AlgorithmParameterSpec params)
            throws InvalidKeyException, InvalidAlgorithmParameterException {
        if (!(key instanceof SecretKey) || !algorithm.equalsIgnoreCase(key.getAlgorithm()))
            throw new InvalidKeyException("Expected an AndroidKeyStore " + algorithm + " key");
        if (params != null) throw new InvalidAlgorithmParameterException("HMAC takes no parameters");
        try { delegate = Mac.getInstance(algorithm, "SunJCE"); }
        catch (GeneralSecurityException e) { throw new ProviderException(algorithm + " unavailable", e); }
        delegate.init(key);
    }
    @Override protected void engineUpdate(byte input) { mac().update(input); }
    @Override protected void engineUpdate(byte[] input, int offset, int len) { mac().update(input, offset, len); }
    @Override protected byte[] engineDoFinal() { return mac().doFinal(); }
    @Override protected void engineReset() { if (delegate != null) delegate.reset(); }
}

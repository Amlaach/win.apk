// android.net.wifi.WifiNetworkSpecifier -- the network a ConnectivityManager.requestNetwork asks to
// join (API 29): an SSID or SSID pattern, a BSSID or BSSID pattern, and its security. AOSP 14's
// public API, the Builder's checks and messages, and the hidden fields its WifiNetworkFactory reads
// (ssidPatternMatcher, bssidPatternMatcher, wifiConfiguration), which Win.apk's network request
// (android.net.WifiNetworkRequests, com.macapk.loader.WifiConnections) reads too.
//
// WPA2/WPA3 Enterprise (an 802.1X identity) is kept and refused at the join: the host joins only
// open, Enhanced Open and WPA/WPA2/WPA3 personal networks.
package android.net.wifi;

import android.net.MacAddress;
import android.net.NetworkSpecifier;
import android.os.PatternMatcher;
import android.util.Pair;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class WifiNetworkSpecifier extends NetworkSpecifier {
    private static final String MATCH_ALL_SSID_PATTERN_PATH = ".*";
    private static final String MATCH_EMPTY_SSID_PATTERN_PATH = "";
    private static final Pair<MacAddress, MacAddress> MATCH_NO_BSSID_PATTERN1 =
            new Pair<>(MacAddress.BROADCAST_ADDRESS, MacAddress.BROADCAST_ADDRESS);
    private static final Pair<MacAddress, MacAddress> MATCH_NO_BSSID_PATTERN2 =
            new Pair<>(MacAddress.ALL_ZEROS_ADDRESS, MacAddress.BROADCAST_ADDRESS);
    private static final Pair<MacAddress, MacAddress> MATCH_ALL_BSSID_PATTERN =
            new Pair<>(MacAddress.ALL_ZEROS_ADDRESS, MacAddress.ALL_ZEROS_ADDRESS);
    private static final MacAddress MATCH_EXACT_BSSID_PATTERN_MASK = MacAddress.BROADCAST_ADDRESS;

    /** @hide AOSP: the SSID or SSID pattern to match. */
    public final PatternMatcher ssidPatternMatcher;
    /** @hide AOSP: the BSSID pattern, (base address, mask). */
    public final Pair<MacAddress, MacAddress> bssidPatternMatcher;
    /** @hide AOSP: the network's security and credentials; SSID set only for an exact SSID. */
    public final WifiConfiguration wifiConfiguration;
    private final int mBand;
    private final int[] mChannelFreqs;

    private WifiNetworkSpecifier(PatternMatcher ssid, Pair<MacAddress, MacAddress> bssid, int band,
            WifiConfiguration config, int[] channelFreqs) {
        ssidPatternMatcher = ssid;
        bssidPatternMatcher = bssid;
        mBand = band;
        wifiConfiguration = config;
        mChannelFreqs = channelFreqs;
    }

    /** Not AOSP API (kept from before): the exact SSID asked for, null for a pattern. */
    public String getSsid() {
        return ssidPatternMatcher.getType() == PatternMatcher.PATTERN_LITERAL ? ssidPatternMatcher.getPath() : null;
    }

    /** AOSP getBand() (API 31): the band to look on, ScanResult.UNSPECIFIED when any. */
    public int getBand() { return mBand; }

    /** AOSP getPreferredChannelFrequenciesMhz() (API 34). */
    public int[] getPreferredChannelFrequenciesMhz() { return mChannelFreqs.clone(); }

    /** AOSP canBeSatisfiedBy: a network matched on an equal specifier satisfies it. */
    public boolean canBeSatisfiedBy(NetworkSpecifier other) {
        return equals(other);
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof WifiNetworkSpecifier)) return false;
        WifiNetworkSpecifier w = (WifiNetworkSpecifier) o;
        return ssidPatternMatcher.getType() == w.ssidPatternMatcher.getType()
                && Objects.equals(ssidPatternMatcher.getPath(), w.ssidPatternMatcher.getPath())
                && bssidPatternMatcher.first.equals(w.bssidPatternMatcher.first)
                && bssidPatternMatcher.second.equals(w.bssidPatternMatcher.second)
                && mBand == w.mBand
                && Objects.equals(wifiConfiguration.preSharedKey, w.wifiConfiguration.preSharedKey)
                && wifiConfiguration.allowedKeyManagement.equals(w.wifiConfiguration.allowedKeyManagement)
                && wifiConfiguration.hiddenSSID == w.wifiConfiguration.hiddenSSID;
    }

    @Override public int hashCode() {
        return Objects.hash(ssidPatternMatcher.getPath(), ssidPatternMatcher.getType(), bssidPatternMatcher.first,
                bssidPatternMatcher.second, mBand, wifiConfiguration.allowedKeyManagement);
    }

    /** AOSP's form, without the credentials. */
    @Override public String toString() {
        return "WifiNetworkSpecifier [, SSID Match pattern=" + ssidPatternMatcher.getPath()
                + ", BSSID Match pattern=" + bssidPatternMatcher.first + "/" + bssidPatternMatcher.second
                + ", SSID=" + wifiConfiguration.SSID + ", BSSID=" + wifiConfiguration.BSSID
                + ", band=" + mBand + "]";
    }

    public static final class Builder {
        private PatternMatcher mSsidPatternMatcher;
        private Pair<MacAddress, MacAddress> mBssidPatternMatcher;
        private boolean mIsEnhancedOpen;
        private String mWpa2PskPassphrase;
        private String mWpa3SaePassphrase;
        private WifiEnterpriseConfig mWpa2EnterpriseConfig;
        private WifiEnterpriseConfig mWpa3EnterpriseConfig;
        private boolean mIsHiddenSSID;
        private int mBand = ScanResult.UNSPECIFIED;
        private int[] mChannelFreqs = new int[0];

        public Builder() {}

        public Builder setSsidPattern(PatternMatcher ssidPattern) {
            Objects.requireNonNull(ssidPattern);
            mSsidPatternMatcher = ssidPattern;
            return this;
        }

        public Builder setSsid(String ssid) {
            Objects.requireNonNull(ssid);
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(ssid)) {
                throw new IllegalArgumentException("SSID is not Unicode encodable " + ssid);
            }
            mSsidPatternMatcher = new PatternMatcher(ssid, PatternMatcher.PATTERN_LITERAL);
            return this;
        }

        public Builder setBssidPattern(MacAddress baseAddress, MacAddress mask) {
            Objects.requireNonNull(baseAddress);
            Objects.requireNonNull(mask);
            mBssidPatternMatcher = Pair.create(baseAddress, mask);
            return this;
        }

        public Builder setBssid(MacAddress bssid) {
            Objects.requireNonNull(bssid);
            mBssidPatternMatcher = Pair.create(bssid, MATCH_EXACT_BSSID_PATTERN_MASK);
            return this;
        }

        public Builder setIsEnhancedOpen(boolean isEnhancedOpen) {
            mIsEnhancedOpen = isEnhancedOpen;
            return this;
        }

        public Builder setWpa2Passphrase(String passphrase) {
            mWpa2PskPassphrase = checkAscii(passphrase);
            return this;
        }

        public Builder setWpa3Passphrase(String passphrase) {
            mWpa3SaePassphrase = checkAscii(passphrase);
            return this;
        }

        private static String checkAscii(String passphrase) {
            Objects.requireNonNull(passphrase);
            if (!StandardCharsets.US_ASCII.newEncoder().canEncode(passphrase)) {
                throw new IllegalArgumentException("passphrase not ASCII encodable");
            }
            return passphrase;
        }

        public Builder setWpa2EnterpriseConfig(WifiEnterpriseConfig enterpriseConfig) {
            mWpa2EnterpriseConfig = new WifiEnterpriseConfig(Objects.requireNonNull(enterpriseConfig));
            return this;
        }

        public Builder setWpa3EnterpriseConfig(WifiEnterpriseConfig enterpriseConfig) {
            mWpa3EnterpriseConfig = new WifiEnterpriseConfig(Objects.requireNonNull(enterpriseConfig));
            return this;
        }

        public Builder setWpa3EnterpriseStandardModeConfig(WifiEnterpriseConfig enterpriseConfig) {
            return setWpa3EnterpriseConfig(enterpriseConfig);
        }

        public Builder setWpa3Enterprise192BitModeConfig(WifiEnterpriseConfig enterpriseConfig) {
            return setWpa3EnterpriseConfig(enterpriseConfig);
        }

        public Builder setIsHiddenSsid(boolean isHiddenSsid) {
            mIsHiddenSSID = isHiddenSsid;
            return this;
        }

        /** AOSP setBand (API 31). */
        public Builder setBand(int band) {
            if (band != ScanResult.UNSPECIFIED && band != ScanResult.WIFI_BAND_24_GHZ
                    && band != ScanResult.WIFI_BAND_5_GHZ && band != ScanResult.WIFI_BAND_6_GHZ
                    && band != ScanResult.WIFI_BAND_60_GHZ) {
                throw new IllegalArgumentException("Invalid band type: " + band);
            }
            mBand = band;
            return this;
        }

        /** AOSP (API 34): the channels to look on first; a hint the host's scan does not take. */
        public Builder setPreferredChannelsFrequenciesMhz(int[] channelFreqs) {
            Objects.requireNonNull(channelFreqs);
            mChannelFreqs = channelFreqs.clone();
            return this;
        }

        private boolean hasSetAnyPattern() {
            return mSsidPatternMatcher != null || mBssidPatternMatcher != null;
        }

        private void setMatchAnyPatternIfUnset() {
            if (mSsidPatternMatcher == null) {
                mSsidPatternMatcher = new PatternMatcher(MATCH_ALL_SSID_PATTERN_PATH,
                        PatternMatcher.PATTERN_SIMPLE_GLOB);
            }
            if (mBssidPatternMatcher == null) {
                mBssidPatternMatcher = MATCH_ALL_BSSID_PATTERN;
            }
        }

        private boolean hasSetMatchNonePattern() {
            if (mSsidPatternMatcher.getType() != PatternMatcher.PATTERN_PREFIX
                    && mSsidPatternMatcher.getPath().equals(MATCH_EMPTY_SSID_PATTERN_PATH)) {
                return true;
            }
            return samePair(mBssidPatternMatcher, MATCH_NO_BSSID_PATTERN1)
                    || samePair(mBssidPatternMatcher, MATCH_NO_BSSID_PATTERN2);
        }

        private boolean hasSetMatchAllPattern() {
            return mSsidPatternMatcher.match(MATCH_EMPTY_SSID_PATTERN_PATH)
                    && samePair(mBssidPatternMatcher, MATCH_ALL_BSSID_PATTERN);
        }

        private static boolean samePair(Pair<MacAddress, MacAddress> a, Pair<MacAddress, MacAddress> b) {
            return a.first.equals(b.first) && a.second.equals(b.second);
        }

        private WifiConfiguration buildWifiConfiguration() {
            WifiConfiguration c = new WifiConfiguration();
            if (mSsidPatternMatcher.getType() == PatternMatcher.PATTERN_LITERAL) {
                c.SSID = "\"" + mSsidPatternMatcher.getPath() + "\"";
            }
            if (mBssidPatternMatcher.second.equals(MATCH_EXACT_BSSID_PATTERN_MASK)) {
                c.BSSID = mBssidPatternMatcher.first.toString();
            }
            if (mIsEnhancedOpen) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_OWE);
            } else if (mWpa2PskPassphrase != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_PSK);
                c.preSharedKey = "\"" + mWpa2PskPassphrase + "\"";
            } else if (mWpa3SaePassphrase != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_SAE);
                c.preSharedKey = "\"" + mWpa3SaePassphrase + "\"";
            } else if (mWpa2EnterpriseConfig != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_EAP);
                c.enterpriseConfig = mWpa2EnterpriseConfig;
            } else if (mWpa3EnterpriseConfig != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_EAP_SUITE_B);
                c.enterpriseConfig = mWpa3EnterpriseConfig;
            } else {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_OPEN);
            }
            c.hiddenSSID = mIsHiddenSSID;
            return c;
        }

        public WifiNetworkSpecifier build() {
            if (!hasSetAnyPattern()) {
                throw new IllegalStateException("one of setSsidPattern/setSsid/setBssidPattern/setBssid should be "
                        + "invoked for specifier");
            }
            setMatchAnyPatternIfUnset();
            if (hasSetMatchNonePattern()) {
                throw new IllegalStateException("cannot set match-none pattern for specifier");
            }
            if (hasSetMatchAllPattern() && mBand == ScanResult.UNSPECIFIED) {
                throw new IllegalStateException("cannot set match-all pattern for specifier");
            }
            if (mIsHiddenSSID && mSsidPatternMatcher.getType() != PatternMatcher.PATTERN_LITERAL) {
                throw new IllegalStateException("setSsid should also be invoked when setIsHiddenSsid is invoked "
                        + "for network specifier");
            }
            int securities = (mIsEnhancedOpen ? 1 : 0) + (mWpa2PskPassphrase != null ? 1 : 0)
                    + (mWpa3SaePassphrase != null ? 1 : 0) + (mWpa2EnterpriseConfig != null ? 1 : 0)
                    + (mWpa3EnterpriseConfig != null ? 1 : 0);
            if (securities > 1) {
                throw new IllegalStateException("only one of setIsEnhancedOpen, setWpa2Passphrase, "
                        + "setWpa3Passphrase, setWpa2EnterpriseConfig or setWpa3EnterpriseConfig can be invoked "
                        + "for network specifier");
            }
            return new WifiNetworkSpecifier(mSsidPatternMatcher, mBssidPatternMatcher, mBand,
                    buildWifiConfiguration(), mChannelFreqs.clone());
        }
    }
}

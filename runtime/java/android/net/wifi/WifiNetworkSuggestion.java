// android.net.wifi.WifiNetworkSuggestion -- a network an app suggests the device may join on its own
// (API 29), handed to WifiManager.addNetworkSuggestions. AOSP 14's Builder, its checks and messages,
// and its getters, over the WifiConfiguration AOSP keeps it as. Passpoint (setPasspointConfig) is not
// here: there is no android.net.wifi.hotspot2.
//
// Win.apk keeps an app's suggestions and answers for them as AOSP does, but never joins one: on a PC
// the networks Windows joins on its own are the user's choice (WifiManager.addNetworkSuggestions).
package android.net.wifi;

import android.net.MacAddress;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class WifiNetworkSuggestion {
    /** AOSP's MAC randomization settings (API 33). */
    public static final int RANDOMIZATION_PERSISTENT = 0;
    public static final int RANDOMIZATION_NON_PERSISTENT = 1;

    private final WifiConfiguration mConfig;
    private final boolean mAppInteractionRequired;
    private final boolean mUserInteractionRequired;
    private final boolean mCredentialShared;
    private final boolean mInitialAutojoin;
    private final boolean mUntrusted;
    private final boolean mRestricted;
    private final boolean mOemPaid;
    private final boolean mOemPrivate;
    private final boolean mCarrierMerged;
    private final boolean mWifi7Enabled;
    private final int mPriorityGroup;
    private final int mSubscriptionId;
    private final int mMacRandomization;

    private WifiNetworkSuggestion(Builder b, WifiConfiguration config) {
        mConfig = config;
        mAppInteractionRequired = b.mAppInteractionRequired;
        mUserInteractionRequired = b.mUserInteractionRequired;
        mCredentialShared = b.mCredentialShared == null ? !b.mUserInteractionRequired : b.mCredentialShared;
        mInitialAutojoin = b.mInitialAutojoin;
        mUntrusted = b.mUntrusted;
        mRestricted = b.mRestricted;
        mOemPaid = b.mOemPaid;
        mOemPrivate = b.mOemPrivate;
        mCarrierMerged = b.mCarrierMerged;
        mWifi7Enabled = b.mWifi7Enabled;
        mPriorityGroup = b.mPriorityGroup;
        mSubscriptionId = b.mSubscriptionId;
        mMacRandomization = b.mMacRandomization;
    }

    /** AOSP getWifiConfiguration (a system API): the network as a WifiConfiguration. */
    public WifiConfiguration getWifiConfiguration() { return mConfig; }

    /** The SSID without its quotes, as AOSP's WifiInfo.sanitizeSsid gives it. */
    public String getSsid() {
        String s = mConfig.SSID;
        if (s == null) return null;
        return s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    public WifiSsid getWifiSsid() {
        String s = getSsid();
        return s == null ? null : WifiSsid.fromBytes(s.getBytes(StandardCharsets.UTF_8));
    }

    public MacAddress getBssid() { return mConfig.BSSID == null ? null : MacAddress.fromString(mConfig.BSSID); }

    public boolean isEnhancedOpen() { return mConfig.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.OWE); }

    public String getPassphrase() {
        String k = mConfig.preSharedKey;
        if (k == null) return null;
        return k.length() >= 2 && k.startsWith("\"") && k.endsWith("\"") ? k.substring(1, k.length() - 1) : k;
    }

    public boolean isHiddenSsid() { return mConfig.hiddenSSID; }
    public boolean isAppInteractionRequired() { return mAppInteractionRequired; }
    public boolean isUserInteractionRequired() { return mUserInteractionRequired; }
    public int getPriority() { return mConfig.priority; }
    public boolean isMetered() { return mConfig.meteredOverride == WifiConfiguration.METERED_OVERRIDE_METERED; }
    public boolean isCredentialSharedWithUser() { return mCredentialShared; }
    public boolean isInitialAutojoinEnabled() { return mInitialAutojoin; }
    public boolean isUntrusted() { return mUntrusted; }
    public boolean isRestricted() { return mRestricted; }
    public boolean isOemPaid() { return mOemPaid; }
    public boolean isOemPrivate() { return mOemPrivate; }
    public boolean isCarrierMerged() { return mCarrierMerged; }
    public boolean isWifi7Enabled() { return mWifi7Enabled; }
    public int getPriorityGroup() { return mPriorityGroup; }
    public int getSubscriptionId() { return mSubscriptionId; }
    public int getMacRandomizationSetting() { return mMacRandomization; }

    public WifiEnterpriseConfig getEnterpriseConfig() {
        boolean eap = mConfig.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_EAP)
                || mConfig.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.SUITE_B_192);
        return eap ? mConfig.enterpriseConfig : null;
    }

    /** AOSP: two suggestions are the same network when the SSID, the BSSID and the key management are. */
    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof WifiNetworkSuggestion)) return false;
        WifiNetworkSuggestion w = (WifiNetworkSuggestion) o;
        return Objects.equals(mConfig.SSID, w.mConfig.SSID) && Objects.equals(mConfig.BSSID, w.mConfig.BSSID)
                && mConfig.allowedKeyManagement.equals(w.mConfig.allowedKeyManagement);
    }

    @Override public int hashCode() {
        return Objects.hash(mConfig.SSID, mConfig.BSSID, mConfig.allowedKeyManagement);
    }

    @Override public String toString() {
        return "WifiNetworkSuggestion[ SSID=" + mConfig.SSID + ", BSSID=" + mConfig.BSSID
                + ", isAppInteractionRequired=" + mAppInteractionRequired
                + ", isUserInteractionRequired=" + mUserInteractionRequired + " ]";
    }

    public static final class Builder {
        private String mSsid;
        private MacAddress mBssid;
        private boolean mIsEnhancedOpen;
        private String mWpa2PskPassphrase;
        private String mWpa3SaePassphrase;
        private String mWapiPskPassphrase;
        private WifiEnterpriseConfig mWpa2EnterpriseConfig;
        private WifiEnterpriseConfig mWpa3EnterpriseConfig;
        private WifiEnterpriseConfig mWapiEnterpriseConfig;
        private boolean mIsHiddenSsid;
        private boolean mAppInteractionRequired;
        private boolean mUserInteractionRequired;
        private Boolean mCredentialShared;
        private boolean mInitialAutojoin = true;
        private boolean mUntrusted;
        private boolean mRestricted;
        private boolean mOemPaid;
        private boolean mOemPrivate;
        private boolean mCarrierMerged;
        private boolean mWifi7Enabled = true;
        private boolean mIsMetered;
        private int mPriority = -1;
        private int mPriorityGroup;
        private int mSubscriptionId = -1;   // SubscriptionManager.INVALID_SUBSCRIPTION_ID
        private int mMacRandomization = RANDOMIZATION_PERSISTENT;

        public Builder() {}

        public Builder setSsid(String ssid) {
            Objects.requireNonNull(ssid);
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(ssid)) {
                throw new IllegalArgumentException("SSID is not Unicode encodable " + ssid);
            }
            mSsid = ssid;
            return this;
        }

        public Builder setWifiSsid(WifiSsid wifiSsid) {
            Objects.requireNonNull(wifiSsid);
            mSsid = new String(wifiSsid.getBytes(), StandardCharsets.UTF_8);
            return this;
        }

        public Builder setBssid(MacAddress bssid) {
            mBssid = Objects.requireNonNull(bssid);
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

        public Builder setWapiPassphrase(String passphrase) {
            mWapiPskPassphrase = Objects.requireNonNull(passphrase);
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

        public Builder setWapiEnterpriseConfig(WifiEnterpriseConfig enterpriseConfig) {
            mWapiEnterpriseConfig = new WifiEnterpriseConfig(Objects.requireNonNull(enterpriseConfig));
            return this;
        }

        public Builder setIsHiddenSsid(boolean isHiddenSsid) {
            mIsHiddenSsid = isHiddenSsid;
            return this;
        }

        public Builder setMacRandomizationSetting(int setting) {
            if (setting != RANDOMIZATION_PERSISTENT && setting != RANDOMIZATION_NON_PERSISTENT) {
                throw new IllegalArgumentException();
            }
            mMacRandomization = setting;
            return this;
        }

        public Builder setIsAppInteractionRequired(boolean isAppInteractionRequired) {
            mAppInteractionRequired = isAppInteractionRequired;
            return this;
        }

        public Builder setIsUserInteractionRequired(boolean isUserInteractionRequired) {
            mUserInteractionRequired = isUserInteractionRequired;
            return this;
        }

        public Builder setPriority(int priority) {
            if (priority < 0) throw new IllegalArgumentException("Invalid priority value " + priority);
            mPriority = priority;
            return this;
        }

        public Builder setIsMetered(boolean isMetered) {
            mIsMetered = isMetered;
            return this;
        }

        public Builder setCredentialSharedWithUser(boolean isShared) {
            mCredentialShared = isShared;
            return this;
        }

        public Builder setIsInitialAutojoinEnabled(boolean enabled) {
            mInitialAutojoin = enabled;
            return this;
        }

        public Builder setUntrusted(boolean isUntrusted) {
            mUntrusted = isUntrusted;
            return this;
        }

        public Builder setRestricted(boolean isRestricted) {
            mRestricted = isRestricted;
            return this;
        }

        public Builder setOemPaid(boolean isOemPaid) {
            mOemPaid = isOemPaid;
            return this;
        }

        public Builder setOemPrivate(boolean isOemPrivate) {
            mOemPrivate = isOemPrivate;
            return this;
        }

        public Builder setCarrierMerged(boolean isCarrierMerged) {
            mCarrierMerged = isCarrierMerged;
            return this;
        }

        public Builder setIsWpa3SaeH2eOnlyModeEnabled(boolean enable) { return this; }

        public Builder setPriorityGroup(int priorityGroup) {
            mPriorityGroup = priorityGroup;
            return this;
        }

        public Builder setSubscriptionId(int subscriptionId) {
            mSubscriptionId = subscriptionId;
            return this;
        }

        public Builder setWifi7Enabled(boolean enabled) {
            mWifi7Enabled = enabled;
            return this;
        }

        public WifiNetworkSuggestion build() {
            if (mSsid == null) throw new IllegalStateException("setSsid should be invoked for suggestion");
            if (mSsid.getBytes(StandardCharsets.UTF_8).length > 32 || mSsid.isEmpty()) {
                throw new IllegalArgumentException("SSID must be 1 to 32 bytes");
            }
            int securities = (mIsEnhancedOpen ? 1 : 0) + (mWpa2PskPassphrase != null ? 1 : 0)
                    + (mWpa3SaePassphrase != null ? 1 : 0) + (mWapiPskPassphrase != null ? 1 : 0)
                    + (mWpa2EnterpriseConfig != null ? 1 : 0) + (mWpa3EnterpriseConfig != null ? 1 : 0)
                    + (mWapiEnterpriseConfig != null ? 1 : 0);
            if (securities > 1) {
                throw new IllegalStateException("only one of setIsEnhancedOpen, setWpa2Passphrase, setWpa3Passphrase, "
                        + "setWpa2EnterpriseConfig, setWpa3EnterpriseConfig or setPasspointConfig can be invoked for "
                        + "network suggestion");
            }
            if (!mInitialAutojoin && mUserInteractionRequired) {
                throw new IllegalStateException("Should not set both setIsInitialAutojoinEnabled to false and "
                        + "setIsUserInteractionRequired to true");
            }
            if (mUntrusted && (mRestricted || mOemPaid || mOemPrivate)) {
                throw new IllegalStateException("Should not be both untrusted and restricted, OEM paid or OEM "
                        + "private");
            }
            WifiConfiguration c = new WifiConfiguration();
            c.SSID = "\"" + mSsid + "\"";
            if (mBssid != null) c.BSSID = mBssid.toString();
            if (mIsEnhancedOpen) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_OWE);
            } else if (mWpa2PskPassphrase != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_PSK);
                c.preSharedKey = "\"" + mWpa2PskPassphrase + "\"";
            } else if (mWpa3SaePassphrase != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_SAE);
                c.preSharedKey = "\"" + mWpa3SaePassphrase + "\"";
            } else if (mWapiPskPassphrase != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_WAPI_PSK);
                c.preSharedKey = "\"" + mWapiPskPassphrase + "\"";
            } else if (mWpa2EnterpriseConfig != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_EAP);
                c.enterpriseConfig = mWpa2EnterpriseConfig;
            } else if (mWpa3EnterpriseConfig != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_EAP_SUITE_B);
                c.enterpriseConfig = mWpa3EnterpriseConfig;
            } else if (mWapiEnterpriseConfig != null) {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_WAPI_CERT);
                c.enterpriseConfig = mWapiEnterpriseConfig;
            } else {
                c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_OPEN);
            }
            c.hiddenSSID = mIsHiddenSsid;
            c.priority = mPriority;
            c.meteredOverride = mIsMetered ? WifiConfiguration.METERED_OVERRIDE_METERED
                    : WifiConfiguration.METERED_OVERRIDE_NONE;
            return new WifiNetworkSuggestion(this, c);
        }
    }
}

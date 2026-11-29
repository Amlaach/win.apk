// android.net.LinkProperties -- the link-layer config of a Network (DNS
// servers, search domains, private-DNS state, routes).
//
// THESE ANSWERS COME FROM THE HOST. The interface name, its addresses and its
// MTU are read from java.net.NetworkInterface for whichever interface carries
// macOS's default route, and the DNS servers from `scutil --dns` -- see
// MacApkHostNetwork. Previously every method here returned empty/null, which
// told a caller such as Chromium cronet's AndroidNetworkLibrary.getDnsStatus
// that the device had no resolver at all; a real Android device always reports
// one, so the empty answer was both untrue and the less-tested path.
//
// What is still absent: private-DNS state (macOS has no equivalent setting to
// report), the per-link ROUTE table, and the NAT64 prefix. Each returns
// AOSP's documented "none" value rather than a guess.
package android.net;

import java.net.InetAddress;
import java.util.Collections;
import java.util.List;

public class LinkProperties {
    // A link described in full (WifiNetworkRequests: a WifiNetworkSpecifier's Wi-Fi network), not the
    // default network's that every other instance answers for.
    private final boolean mExplicit;
    private final String mInterfaceName;
    private final List<LinkAddress> mLinkAddresses;
    private final List<InetAddress> mDnsServers;
    private final int mMtu;

    public LinkProperties() { this(false, null, null, null, 0); }
    LinkProperties(String interfaceName, List<LinkAddress> addresses, List<InetAddress> dnsServers, int mtu) {
        this(true, interfaceName, addresses, dnsServers, mtu);
    }
    private LinkProperties(boolean explicit, String interfaceName, List<LinkAddress> addresses,
            List<InetAddress> dnsServers, int mtu) {
        mExplicit = explicit;
        mInterfaceName = interfaceName;
        mLinkAddresses = addresses == null ? Collections.emptyList() : Collections.unmodifiableList(addresses);
        mDnsServers = dnsServers == null ? Collections.emptyList() : Collections.unmodifiableList(dnsServers);
        mMtu = mtu;
    }

    /** The resolvers macOS is actually using, in order. */
    public List<InetAddress> getDnsServers() {
        return mExplicit ? mDnsServers : MacApkHostNetwork.get().dnsServers;
    }

    /** macOS's search-domain list is not surfaced yet; AOSP's "none" is null. */
    public String getDomains() { return null; }

    /** macOS has no DNS-over-TLS setting to report, so this is not "off by
     *  assumption" -- there is genuinely no private-DNS mode configured. */
    public boolean isPrivateDnsActive() { return false; }

    public String getPrivateDnsServerName() { return null; }

    /** The BSD name of the interface carrying the default route (e.g. "en0"). */
    public String getInterfaceName() {
        return mExplicit ? mInterfaceName : MacApkHostNetwork.get().interfaceName;
    }

    // AOSP getLinkAddresses(): the IP addresses assigned on this link. Real:
    // read off the host interface, with the prefix length macOS reports.
    public List<LinkAddress> getLinkAddresses() {
        return mExplicit ? mLinkAddresses : MacApkHostNetwork.get().linkAddresses;
    }

    // AOSP getRoutes(): the routing table for this link. Empty here.
    public List<RouteInfo> getRoutes() { return Collections.emptyList(); }

    // AOSP getHttpProxy(): the per-network HTTP proxy, or null. We expose the
    // host system proxy if one is set (mirrors ConnectivityManager.getProxyForNetwork).
    public ProxyInfo getHttpProxy() { return ProxyInfo.macapkSystemProxyOrNull(); }

    // AOSP getMtu(): the link MTU, 0 if unknown. Read from the host interface.
    public int getMtu() { return mExplicit ? mMtu : MacApkHostNetwork.get().mtu; }

    // AOSP getNat64Prefix(): the NAT64 prefix for CLAT, or null when none.
    public IpPrefix getNat64Prefix() { return null; }
    /** AOSP getDhcpServerAddress() (API 30): null where it is not known; the host does not say. */
    public java.net.Inet4Address getDhcpServerAddress() { return null; }
}

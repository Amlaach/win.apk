// android.net.Network -- opaque handle for a specific network. API-21+
// APIs return / accept this; ConnectivityManager.NetworkCallback's
// onAvailable receives one. We just provide a stable identity; apps
// don't typically inspect this object beyond passing it back to other
// ConnectivityManager methods.
package android.net;

public class Network implements android.os.Parcelable {
    private final int netId;
    public Network() { this.netId = 1; }
    Network(int netId) { this.netId = netId; }

    @Override public int describeContents() { return 0; }
    /** AOSP parcels a Network as its netId. */
    @Override public void writeToParcel(android.os.Parcel dest, int flags) { dest.writeInt(netId); }
    public static final android.os.Parcelable.Creator<Network> CREATOR =
            new android.os.Parcelable.Creator<Network>() {
        @Override public Network createFromParcel(android.os.Parcel in) { return new Network(in.readInt()); }
        @Override public Network[] newArray(int size) { return new Network[size]; }
    };
    @Override public boolean equals(Object o) {
        return (o instanceof Network) && ((Network) o).netId == netId;
    }
    @Override public int hashCode() { return netId; }
    @Override public String toString() { return "Network:" + netId; }

    /** Returns netId as a long; used by some apps to key network state
     *  in their own caches. Stable for the lifetime of this Network. */
    public long getNetworkHandle() { return netId; }

    /** The netId, for ConnectivityManager. */
    int netId() { return netId; }

    /** AOSP: bind a socket so its traffic goes via THIS network. The default
     *  network is the host's one way out, so binding to it changes nothing
     *  (cronet's NetworkChangeNotifierAutoDetect calls it on its VPN-filter
     *  branch). A WifiNetworkSpecifier's network (WifiNetworkRequests) binds
     *  the socket to the Wi-Fi interface's address, so Windows sends its
     *  traffic out of that interface; a connected socket is refused, as AOSP
     *  refuses it. */
    public void bindSocket(java.net.Socket socket) throws java.io.IOException {
        java.net.InetAddress local = WifiNetworkRequests.localAddressOf(this);
        if (local == null) return;
        if (socket.isConnected()) throw new java.net.SocketException("Socket is connected");
        if (!socket.isBound()) socket.bind(new java.net.InetSocketAddress(local, 0));
    }
    public void bindSocket(java.net.DatagramSocket socket) throws java.io.IOException {
        java.net.InetAddress local = WifiNetworkRequests.localAddressOf(this);
        if (local == null) return;
        if (socket.isConnected()) throw new java.net.SocketException("Socket is connected");
        if (!socket.isBound()) socket.bind(new java.net.InetSocketAddress(local, 0));
    }
    /** AOSP also binds a raw FileDescriptor's traffic to this Network. A
     *  descriptor has no Java socket to bind here: unchanged. */
    public void bindSocket(java.io.FileDescriptor fd) throws java.io.IOException {}

    /** AOSP Network.openConnection(URL): opens a URLConnection whose traffic
     *  is routed via THIS network (per-network sockets + DNS). Mac.apk models
     *  a single host network, so routing is implicit: we delegate straight to
     *  the JDK's URL.openConnection(). This makes the common "fetch over the
     *  network I was handed in onAvailable()" pattern work instead of CNF/
     *  NoSuchMethodError. AOSP:
     *  packages/modules/Connectivity/.../android/net/Network.java. */
    public java.net.URLConnection openConnection(java.net.URL url) throws java.io.IOException {
        if (url == null) throw new IllegalArgumentException("url");
        return url.openConnection();
    }

    /** AOSP Network.openConnection(URL, Proxy): same as above but with an
     *  explicit proxy. Delegates to the JDK overload. */
    public java.net.URLConnection openConnection(java.net.URL url, java.net.Proxy proxy)
            throws java.io.IOException {
        if (url == null) throw new IllegalArgumentException("url");
        if (proxy == null) throw new IllegalArgumentException("proxy");
        return url.openConnection(proxy);
    }

    /** AOSP Network.getSocketFactory(): returns a SocketFactory whose sockets
     *  are bound to THIS network. With a single host network, the default TLS
     *  socket factory already routes correctly, so we hand back the JDK
     *  default SSLSocketFactory (a SocketFactory) -- OkHttp/HttpsURLConnection
     *  that call network.getSocketFactory() then create TLS sockets get a
     *  working factory. */
    public javax.net.SocketFactory getSocketFactory() {
        return javax.net.ssl.SSLSocketFactory.getDefault();
    }

    /** AOSP Network.getByName(host): like InetAddress.getByName but resolved
     *  on THIS network's DNS. Single host network => delegate to the JDK
     *  resolver. */
    public java.net.InetAddress getByName(String host) throws java.net.UnknownHostException {
        return java.net.InetAddress.getByName(host);
    }

    /** AOSP Network.getAllByName(host): all addresses for a host on this
     *  network. Delegates to the JDK resolver. */
    public java.net.InetAddress[] getAllByName(String host) throws java.net.UnknownHostException {
        return java.net.InetAddress.getAllByName(host);
    }

    /** AOSP static Network.fromNetworkHandle(networkHandle): reconstruct a
     *  Network from the opaque long returned by getNetworkHandle(). AOSP
     *  rejects 0 (the "no network" sentinel) with IllegalArgumentException and
     *  XORs out a per-version handle salt; we don't salt, so the handle IS the
     *  netId. Apps round-trip handles through Bundles / native code and call
     *  this to rebuild the object. */
    public static Network fromNetworkHandle(long networkHandle) {
        if (networkHandle == 0) {
            throw new IllegalArgumentException("networkHandle 0 is not a valid network handle");
        }
        return new Network((int) networkHandle);
    }
}

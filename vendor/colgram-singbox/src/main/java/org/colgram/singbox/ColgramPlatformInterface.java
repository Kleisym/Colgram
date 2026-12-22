package org.colgram.singbox;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.NeighborUpdateListener;
import io.nekohasekai.libbox.NetworkInterface;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.Notification;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

/**
 * The Android half of the sing-box binding.
 *
 * The engine is Go and calls back into this class for everything the operating system owns:
 * opening the TUN device, installing its routes and DNS, and noticing when the network underneath
 * changes. gomobile looks each method up BY NAME, so a missing one is not a compile error - it is a
 * crash the first time the engine reaches it, usually mid-connection while the user waits.
 *
 * Only the methods a phone needs do real work. Shell, bridge, SFTP and Tailscale answer "not
 * supported": they belong to a desktop client, and answering anything else would have Colgram
 * opening things it has no business opening.
 */
public final class ColgramPlatformInterface implements PlatformInterface {

    private static final String TAG = "ColgramSingbox";

    public interface PhysicalNetworkListener {
        void onPhysicalNetworkChanged(Network network, boolean metered);
    }

    private static final class TrackedNetwork {
        final Network network;
        NetworkCapabilities caps;
        int capsSig;
        LinkProperties linkProperties;

        TrackedNetwork(Network network, NetworkCapabilities caps, LinkProperties linkProperties) {
            this.network = network;
            this.caps = caps;
            this.capsSig = capsSignature(caps);
            this.linkProperties = linkProperties;
        }
    }

    private static final class CachedIfIndex {
        final String ifaceName;
        final int ifIndex;

        CachedIfIndex(String ifaceName, int ifIndex) {
            this.ifaceName = ifaceName;
            this.ifIndex = ifIndex;
        }
    }

    private static final class InterfaceMeta {
        final int type;
        final boolean metered;

        InterfaceMeta(int type, boolean metered) {
            this.type = type;
            this.metered = metered;
        }
    }

    private static final long LOST_DEBOUNCE_MS = 2_500L;

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<Network, TrackedNetwork> trackedNetworks = new LinkedHashMap<>();
    private final Map<Network, CachedIfIndex> ifIndexCache = new LinkedHashMap<>();
    private volatile Map<String, InterfaceMeta> latestInterfaceMeta = java.util.Collections.emptyMap();
    private volatile ParcelFileDescriptor tun;
    private volatile ColgramTunConfigurator configurator;
    private volatile PhysicalNetworkListener physicalNetworkListener;
    private volatile Network currentPhysicalNetwork;
    private volatile boolean currentPhysicalMetered;
    private volatile Boolean lastPublishedPhysicalV6;
    private ConnectivityManager.NetworkCallback networkCallback;
    private Runnable pendingLostRunnable;

    private static volatile java.lang.reflect.Method dohSetPhysicalIpv6Method;
    private static volatile boolean dohSetPhysicalIpv6LookedUp;

    public ColgramPlatformInterface(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setConfigurator(ColgramTunConfigurator configurator) {
        this.configurator = configurator;
    }

    public void setPhysicalNetworkListener(PhysicalNetworkListener listener) {
        this.physicalNetworkListener = listener;
    }

    public Network currentPhysicalNetwork() {
        return currentPhysicalNetwork;
    }

    public ParcelFileDescriptor currentTun() {
        return tun;
    }

    public void closeTun() {
        ParcelFileDescriptor descriptor = tun;
        tun = null;
        if (descriptor != null) {
            try { descriptor.close(); } catch (java.io.IOException ignored) { }
        }
    }

    // ---- the TUN, which is the whole point -------------------------------------------------

    @Override
    public int openTun(TunOptions options) {
        ColgramTunConfigurator target = configurator;
        if (target == null) {
            Log.e(TAG, "openTun called with no configurator installed");
            return -1;
        }
        try {
            ParcelFileDescriptor descriptor = target.open(options);
            if (descriptor == null) {
                Log.e(TAG, "openTun: the platform returned no descriptor");
                return -1;
            }
            closeTun();
            tun = descriptor;
            int fd = rawFd(descriptor);
            Log.i(TAG, "openTun: descriptor held here, fd " + fd);
            return fd;
        } catch (Throwable t) {
            Log.e(TAG, "cannot open the tun device", t);
            return -1;
        }
    }

    /**
     * The integer behind a FileDescriptor.
     *
     * <p>ParcelFileDescriptor.getFd(), not a reflected FileDescriptor.fd. The reflection is a
     * long-standing habit from the days when the field was the only way in, and it is simply
     * wrong now: on Android 15 there is no such field to find, and the failure is not a clean one.
     * openTun() returned -1, the engine was handed a bad file descriptor, and the tunnel died with
     *
     * <pre>configure tun interface: query tun name: failed to get name of TUN device:
     * bad file descriptor</pre>
     *
     * <p>which names the TUN device and says nothing at all about the missing field that caused it.
     * Measured on the device (API 35), after the VPN consent was granted and establish() finally
     * returned a real descriptor:
     *
     * <pre>java.lang.NoSuchFieldException: No field fd in class java.io.FileDescriptor
     * at ColgramPlatformInterface.rawFd(ColgramPlatformInterface.java:90)</pre>
     *
     * <p>getFd() has been public since API 1, so there was never a reason to reach past it.
     */
    private static int rawFd(ParcelFileDescriptor descriptor) {
        return descriptor.getFd();
    }

    @Override
    public void autoDetectInterfaceControl(int fd) {
        ColgramTunConfigurator target = configurator;
        if (target != null && !target.protectOutboundSocket(fd)) {
            Log.w(TAG, "VPN socket protection failed");
        }
    }

    @Override
    public boolean usePlatformAutoDetectInterfaceControl() {
        ColgramTunConfigurator target = configurator;
        return target != null && target.hasWholeDeviceConsent();
    }

    @Override
    public void registerMyInterface(String name) {
        // Nothing to register: the TUN belongs to VpnService, not to a name we picked.
    }

    // ---- network state, so a tunnel survives Wi-Fi becoming mobile data -------------------

    @Override
    public NetworkInterfaceIterator getInterfaces() {
        return new NetworkInterfaceIterator() {
            private final List<NetworkInterface> found = listInterfaces();
            private int index;

            @Override
            public boolean hasNext() {
                return index < found.size();
            }

            @Override
            public NetworkInterface next() {
                return found.get(index++);
            }
        };
    }

    /**
     * The live interfaces, as the engine's own wrapper objects.
     *
     * An interface can vanish between listing and reading it - the radio turns over on a phone all
     * the time - so a failure to describe one is skipped rather than propagated, which would take
     * the whole tunnel down over a network that came back a moment later.
     */
    private List<NetworkInterface> listInterfaces() {
        List<NetworkInterface> out = new ArrayList<>();
        Map<String, InterfaceMeta> metaMap = latestInterfaceMeta;
        try {
            Enumeration<java.net.NetworkInterface> all =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                java.net.NetworkInterface candidate = all.nextElement();
                try {
                    if (candidate.isLoopback() || !candidate.isUp()) continue;
                    String ifaceName = candidate.getName();
                    InterfaceMeta meta = ifaceName != null ? metaMap.get(ifaceName) : null;
                    NetworkInterface wrapper = new NetworkInterface();
                    wrapper.setName(ifaceName);
                    wrapper.setType(typeOf(candidate, meta));
                    wrapper.setIndex(candidate.getIndex());
                    wrapper.setMTU(candidate.getMTU());
                    int flags = android.system.OsConstants.IFF_UP | android.system.OsConstants.IFF_RUNNING;
                    if (candidate.supportsMulticast()) flags |= android.system.OsConstants.IFF_MULTICAST;
                    if (candidate.isPointToPoint()) flags |= android.system.OsConstants.IFF_POINTOPOINT;
                    wrapper.setFlags(flags);
                    wrapper.setMetered(meta != null && meta.metered);
                    wrapper.setAddresses(addresses(candidate));
                    wrapper.setGateway(null);
                    wrapper.setDNSServer(null);
                    out.add(wrapper);
                } catch (Throwable ignored) {
                    // Described a moment ago, gone now. Normal on a phone; not a reason to fail.
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "cannot enumerate interfaces: " + t.getClass().getSimpleName());
        }
        return out;
    }

    private static int typeOf(java.net.NetworkInterface candidate, InterfaceMeta meta) {
        if (meta != null) return meta.type;
        try {
            String name = candidate.getName();
            if (name != null) {
                String lower = name.toLowerCase(java.util.Locale.US);
                if (lower.startsWith("wlan") || lower.startsWith("wifi") || lower.startsWith("swlan") || lower.startsWith("ap")) {
                    return 0; // InterfaceTypeWIFI
                }
                if (lower.startsWith("rmnet") || lower.startsWith("ccmni") || lower.startsWith("wwan")
                        || lower.startsWith("pdp") || lower.startsWith("v4-rmnet") || lower.startsWith("clat")) {
                    return 1; // InterfaceTypeCellular
                }
                if (lower.startsWith("eth") || lower.startsWith("en") || lower.startsWith("usb") || lower.startsWith("rndis")) {
                    return 2; // InterfaceTypeEthernet
                }
            }
        } catch (Throwable ignored) {
            // Fall through to the generic answer below.
        }
        return 3; // InterfaceTypeOther
    }

    /** Every address on an interface, as the iterator the binding expects. */
    private static StringIterator addresses(java.net.NetworkInterface candidate) {
        final List<String> found = new ArrayList<>();
        try {
            for (java.net.InterfaceAddress entry : candidate.getInterfaceAddresses()) {
                java.net.InetAddress address = entry.getAddress();
                if (address == null) continue;
                int prefix = entry.getNetworkPrefixLength();
                int maximum = address instanceof java.net.Inet4Address ? 32 : 128;
                if (prefix < 0 || prefix > maximum) continue;
                String literal = address.getHostAddress();
                if (literal == null) continue;
                int zone = literal.indexOf('%');
                if (zone >= 0) literal = literal.substring(0, zone);
                // libbox parses every value using netip.MustParsePrefix: neither a bare
                // address nor an Android link-local zone is valid input to that contract.
                found.add(literal + "/" + prefix);
            }
        } catch (Throwable ignored) {
            // An interface with no readable address is simply one the engine should avoid.
        }
        return new StringIterator() {
            private int index;

            @Override
            public boolean hasNext() {
                return index < found.size();
            }

            @Override
            public int len() {
                return found.size();
            }

            @Override
            public String next() {
                return found.get(index++);
            }
        };
    }

    private volatile String lastPublishedIface = null;
    private volatile int lastPublishedIfIndex = Integer.MIN_VALUE;
    private volatile boolean lastPublishedMetered = false;

    @Override
    public synchronized void startDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        try {
            closeDefaultInterfaceMonitor(listener);
            lastPublishedIface = null;
            lastPublishedIfIndex = Integer.MIN_VALUE;
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            if (manager == null || listener == null) return;
            try {
                Network initialActive = manager.getActiveNetwork();
                if (initialActive != null) {
                    NetworkCapabilities initCaps = manager.getNetworkCapabilities(initialActive);
                    if (initCaps != null
                            && initCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            && initCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        trackedNetworks.put(initialActive, new TrackedNetwork(
                                initialActive, initCaps, manager.getLinkProperties(initialActive)));
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "initial active network lookup guarded: " + t.getClass().getSimpleName());
            }
            // When VPN is already active/reloading, getActiveNetwork() returns the TUN itself (lacking NOT_VPN).
            // Seed trackedNetworks from all physical NOT_VPN+INTERNET networks so libbox immediately knows the
            // real underlying interface instead of waiting or falling into LOST_DEBOUNCE_MS empty state.
            if (trackedNetworks.isEmpty()) {
                try {
                    Network[] all = manager.getAllNetworks();
                    if (all != null) {
                        for (Network net : all) {
                            if (net == null) continue;
                            try {
                                NetworkCapabilities caps = manager.getNetworkCapabilities(net);
                                if (caps != null
                                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                    trackedNetworks.put(net, new TrackedNetwork(
                                            net, caps, manager.getLinkProperties(net)));
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable ignored) {}
            }
            final ConnectivityManager.NetworkCallback activeCb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    try {
                        synchronized (ColgramPlatformInterface.this) {
                            if (networkCallback != this || network == null) return;
                            TrackedNetwork entry = trackedNetworks.get(network);
                            NetworkCapabilities caps = null;
                            LinkProperties lp = null;
                            try { caps = manager.getNetworkCapabilities(network); } catch (Throwable ignored) {}
                            try { lp = manager.getLinkProperties(network); } catch (Throwable ignored) {}
                            if (entry == null) {
                                trackedNetworks.put(network, new TrackedNetwork(network, caps, lp));
                            } else {
                                boolean changed = false;
                                if (caps != null) {
                                    int nextSig = capsSignature(caps);
                                    if (entry.caps == null || nextSig != entry.capsSig) changed = true;
                                    entry.caps = caps;
                                    entry.capsSig = nextSig;
                                }
                                if (lp != null) {
                                    if (!sameRelevantLinkProperties(entry.linkProperties, lp)) changed = true;
                                    entry.linkProperties = lp;
                                }
                                if (!changed) return;
                            }
                            publishPhysicalNetwork(manager, listener);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "interface monitor onAvailable guarded: " + t.getClass().getSimpleName());
                    }
                }

                @Override
                public void onLost(Network network) {
                    try {
                        synchronized (ColgramPlatformInterface.this) {
                            if (networkCallback != this || network == null) return;
                            trackedNetworks.remove(network);
                            ifIndexCache.remove(network);
                            publishPhysicalNetwork(manager, listener);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "interface monitor onLost guarded: " + t.getClass().getSimpleName());
                    }
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                    try {
                        synchronized (ColgramPlatformInterface.this) {
                            if (networkCallback != this || network == null) return;
                            TrackedNetwork entry = trackedNetworks.get(network);
                            if (entry == null) {
                                NetworkCapabilities caps = null;
                                try { caps = manager.getNetworkCapabilities(network); } catch (Throwable ignored) {}
                                trackedNetworks.put(network, new TrackedNetwork(network, caps, properties));
                            } else {
                                boolean lpChanged = !sameRelevantLinkProperties(entry.linkProperties, properties);
                                entry.linkProperties = properties;
                                boolean capsWasNull = entry.caps == null;
                                if (capsWasNull) {
                                    try {
                                        NetworkCapabilities fetched = manager.getNetworkCapabilities(network);
                                        if (fetched != null) {
                                            entry.caps = fetched;
                                            entry.capsSig = capsSignature(fetched);
                                        }
                                    } catch (Throwable ignored) {}
                                }
                                if (!lpChanged && !(capsWasNull && entry.caps != null)) {
                                    return;
                                }
                            }
                            publishPhysicalNetwork(manager, listener);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "interface monitor onLinkPropertiesChanged guarded: " + t.getClass().getSimpleName());
                    }
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    try {
                        synchronized (ColgramPlatformInterface.this) {
                            if (networkCallback != this || network == null) return;
                            TrackedNetwork entry = trackedNetworks.get(network);
                            if (entry == null) {
                                LinkProperties lp = null;
                                try { lp = manager.getLinkProperties(network); } catch (Throwable ignored) {}
                                trackedNetworks.put(network, new TrackedNetwork(network, caps, lp));
                            } else {
                                boolean prevHadCaps = entry.caps != null;
                                int prevSig = entry.capsSig;
                                int nextSig = capsSignature(caps);
                                entry.caps = caps;
                                entry.capsSig = nextSig;
                                boolean lpWasNull = entry.linkProperties == null;
                                if (lpWasNull) {
                                    try { entry.linkProperties = manager.getLinkProperties(network); } catch (Throwable ignored) {}
                                }
                                if (prevHadCaps && prevSig == nextSig
                                        && (!lpWasNull || entry.linkProperties == null)) {
                                    return;
                                }
                            }
                            publishPhysicalNetwork(manager, listener);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "interface monitor onCapabilitiesChanged guarded: " + t.getClass().getSimpleName());
                    }
                }
            };
            networkCallback = activeCb;
            try {
                manager.registerNetworkCallback(new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), activeCb);
            } catch (Throwable regErr) {
                networkCallback = null;
                Log.w(TAG, "registerNetworkCallback guarded: " + regErr.getClass().getSimpleName());
            }
            publishPhysicalNetwork(manager, listener);
        } catch (Throwable t) {
            Log.w(TAG, "startDefaultInterfaceMonitor guarded: " + t.getClass().getSimpleName());
        }
    }

    @Override
    public synchronized void closeDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        lastPublishedIface = null;
        lastPublishedIfIndex = Integer.MIN_VALUE;
        if (pendingLostRunnable != null) {
            mainHandler.removeCallbacks(pendingLostRunnable);
            pendingLostRunnable = null;
        }
        trackedNetworks.clear();
        ifIndexCache.clear();
        latestInterfaceMeta = java.util.Collections.emptyMap();
        currentPhysicalNetwork = null;
        currentPhysicalMetered = false;
        publishPhysicalIpv6ToDohResolver(null);
        if (networkCallback == null) return;
        final ConnectivityManager.NetworkCallback cb = networkCallback;
        networkCallback = null;
        if (context == null) return;
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            if (manager != null) manager.unregisterNetworkCallback(cb);
        } catch (Throwable ignored) { }
    }

    private void emitDefaultInterfaceIfChanged(InterfaceUpdateListener listener,
                                               String name, int ifIndex, boolean metered) {
        String safeName = name == null ? "" : name;
        // Ignore metered-only capability flaps so sing-box does not tear down all sockets mid-flow.
        lastPublishedMetered = metered;
        if (safeName.equals(lastPublishedIface)
                && ifIndex == lastPublishedIfIndex) {
            return;
        }
        lastPublishedIface = safeName;
        lastPublishedIfIndex = ifIndex;
        if (listener != null) {
            listener.updateDefaultInterface(safeName, ifIndex, metered, false);
        }
    }

    private void notifyPhysicalNetworkChanged(Network network, boolean metered) {
        Network prevNet = currentPhysicalNetwork;
        boolean prevMetered = currentPhysicalMetered;
        if (java.util.Objects.equals(prevNet, network) && prevMetered == metered) {
            return;
        }
        currentPhysicalNetwork = network;
        currentPhysicalMetered = metered;
        PhysicalNetworkListener listener = physicalNetworkListener;
        if (listener != null) {
            try {
                listener.onPhysicalNetworkChanged(network, metered);
            } catch (Throwable ignored) {}
        }
    }

    private void publishPhysicalNetwork(ConnectivityManager manager, InterfaceUpdateListener listener) {
        try {
            Map<String, InterfaceMeta> metaSnapshot = new LinkedHashMap<>();
            TrackedNetwork best = null;
            LinkProperties bestLinkProperties = null;
            String bestName = null;
            int bestIfIndex = -1;
            boolean bestMetered = false;
            int bestScore = Integer.MIN_VALUE;

            for (TrackedNetwork candidate : trackedNetworks.values()) {
                if (candidate.network == null) continue;
                try {
                    NetworkCapabilities caps = candidate.caps;
                    if (caps == null) {
                        caps = manager.getNetworkCapabilities(candidate.network);
                        if (caps != null) {
                            candidate.caps = caps;
                            candidate.capsSig = capsSignature(caps);
                        }
                    }
                    LinkProperties lp = candidate.linkProperties;
                    if (lp == null) {
                        lp = manager.getLinkProperties(candidate.network);
                        if (lp != null) {
                            candidate.linkProperties = lp;
                        }
                    }
                    if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        continue;
                    }
                    String name = lp == null ? null : lp.getInterfaceName();
                    if (name == null || name.isEmpty()) continue;
                    int ifIndex = -1;
                    CachedIfIndex cached = ifIndexCache.get(candidate.network);
                    if (cached != null && name.equals(cached.ifaceName) && cached.ifIndex > 0) {
                        ifIndex = cached.ifIndex;
                    } else {
                        java.net.NetworkInterface device;
                        try {
                            device = java.net.NetworkInterface.getByName(name);
                        } catch (java.net.SocketException ignored) {
                            continue;
                        }
                        if (device == null || device.getIndex() <= 0) {
                            ifIndexCache.remove(candidate.network);
                            continue;
                        }
                        ifIndex = device.getIndex();
                        ifIndexCache.put(candidate.network, new CachedIfIndex(name, ifIndex));
                    }

                    int transportType = transportTypeForCaps(caps);
                    boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                    metaSnapshot.put(name, new InterfaceMeta(transportType, metered));

                    boolean nonCaptive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
                    boolean hasUsableLink = lp.getLinkAddresses() != null && !lp.getLinkAddresses().isEmpty()
                            && lp.getRoutes() != null && !lp.getRoutes().isEmpty();
                    int score = 0;
                    // Prefer active Wi-Fi/Ethernet with internet, addresses, and routes over standby Cellular even
                    // when Android VALIDATED stalls on blocked Google connectivity checks in RU.
                    if (transportType == 0) score += (nonCaptive && hasUsableLink) ? 2000 : 300; // WIFI
                    else if (transportType == 2) score += (nonCaptive && hasUsableLink) ? 1800 : 200; // ETHERNET
                    else if (transportType == 1) score += 100; // CELLULAR
                    else score += 50;
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 400;
                    if (name.equals(lastPublishedIface)) score += 150;

                    if (score > bestScore) {
                        bestScore = score;
                        best = candidate;
                        bestLinkProperties = lp;
                        bestName = name;
                        bestIfIndex = ifIndex;
                        bestMetered = metered;
                    }
                } catch (Throwable ignored) {}
            }
            latestInterfaceMeta = java.util.Collections.unmodifiableMap(metaSnapshot);

            if (best != null) {
                if (pendingLostRunnable != null) {
                    mainHandler.removeCallbacks(pendingLostRunnable);
                    pendingLostRunnable = null;
                }
                publishPhysicalIpv6ToDohResolver(Boolean.valueOf(hasGlobalRoutableIpv6(bestLinkProperties)));
                notifyPhysicalNetworkChanged(best.network, bestMetered);
                emitDefaultInterfaceIfChanged(listener, bestName, bestIfIndex, bestMetered);
                return;
            }

            // Debounce transient network-lost gaps (~2_500ms) so mobile carrier handovers don't reset
            // every app's connections via an immediate ("", -1, false) update.
            if (pendingLostRunnable == null && listener != null) {
                final ConnectivityManager.NetworkCallback expectedCb = networkCallback;
                pendingLostRunnable = () -> {
                    try {
                        synchronized (ColgramPlatformInterface.this) {
                            pendingLostRunnable = null;
                            if (networkCallback != expectedCb || !trackedNetworks.isEmpty()) return;
                            publishPhysicalIpv6ToDohResolver(Boolean.FALSE);
                            notifyPhysicalNetworkChanged(null, false);
                            emitDefaultInterfaceIfChanged(listener, "", -1, false);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "pendingLostRunnable guarded: " + t.getClass().getSimpleName());
                    }
                };
                mainHandler.postDelayed(pendingLostRunnable, LOST_DEBOUNCE_MS);
            }
        } catch (Throwable t) {
            Log.w(TAG, "publishPhysicalNetwork guarded: " + t.getClass().getSimpleName());
        }
    }

    private void publishPhysicalIpv6ToDohResolver(Boolean hasGlobalV6) {
        if (java.util.Objects.equals(lastPublishedPhysicalV6, hasGlobalV6)) {
            return;
        }
        lastPublishedPhysicalV6 = hasGlobalV6;
        try {
            if (!dohSetPhysicalIpv6LookedUp) {
                dohSetPhysicalIpv6LookedUp = true;
                Class<?> doh = Class.forName("org.colgram.core.ColgramDohResolver");
                dohSetPhysicalIpv6Method = doh.getMethod("setActivePhysicalNetworkIpv6", Boolean.class);
            }
            if (dohSetPhysicalIpv6Method != null) {
                dohSetPhysicalIpv6Method.invoke(null, hasGlobalV6);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean hasGlobalRoutableIpv6(LinkProperties lp) {
        if (lp == null) return false;
        boolean hasGlobalAddr = false;
        java.util.List<android.net.LinkAddress> linkAddresses = lp.getLinkAddresses();
        if (linkAddresses != null) {
            for (android.net.LinkAddress la : linkAddresses) {
                java.net.InetAddress addr = la != null ? la.getAddress() : null;
                if (addr instanceof java.net.Inet6Address && isGlobalUnicastIpv6(addr)) {
                    hasGlobalAddr = true;
                    break;
                }
            }
        }
        if (!hasGlobalAddr) return false;
        java.util.List<android.net.RouteInfo> routes = lp.getRoutes();
        if (routes != null) {
            for (android.net.RouteInfo route : routes) {
                if (route == null) continue;
                android.net.IpPrefix dst = route.getDestination();
                java.net.InetAddress dstAddr = dst != null ? dst.getAddress() : null;
                if (dstAddr instanceof java.net.Inet6Address
                        && (route.isDefaultRoute() || dst.getPrefixLength() == 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isGlobalUnicastIpv6(java.net.InetAddress addr) {
        if (!(addr instanceof java.net.Inet6Address)) return false;
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return false;
        }
        byte[] raw = addr.getAddress();
        if (raw == null || raw.length != 16) return false;
        // Global unicast 2000::/3 (excludes ULA fc00::/7, link-local fe80::/10, loopback, reserved).
        return (raw[0] & 0xE0) == 0x20;
    }

    private static int capsSignature(NetworkCapabilities caps) {
        if (caps == null) return 0;
        int sig = 1;
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) sig |= 1 << 1;
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) sig |= 1 << 2;
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) sig |= 1 << 3;
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) sig |= 1 << 4;
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) sig |= 1 << 5;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) sig |= 1 << 6;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) sig |= 1 << 7;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) sig |= 1 << 8;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) sig |= 1 << 9;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) sig |= 1 << 10;
        return sig;
    }

    private static int routeSignature(LinkProperties lp) {
        if (lp == null) return 0;
        java.util.List<android.net.RouteInfo> routes = lp.getRoutes();
        if (routes == null || routes.isEmpty()) return 0;
        int mask = 1;
        for (android.net.RouteInfo route : routes) {
            if (route == null) continue;
            android.net.IpPrefix dst = route.getDestination();
            java.net.InetAddress dstAddr = dst != null ? dst.getAddress() : null;
            if (route.isDefaultRoute() || (dst != null && dst.getPrefixLength() == 0)) {
                if (dstAddr instanceof java.net.Inet6Address) mask |= 1 << 2;
                else if (dstAddr instanceof java.net.Inet4Address) mask |= 1 << 1;
                else mask |= (1 << 1) | (1 << 2);
            }
        }
        return mask;
    }

    private static boolean sameRelevantLinkProperties(LinkProperties a, LinkProperties b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (!java.util.Objects.equals(a.getInterfaceName(), b.getInterfaceName())) return false;
        if (routeSignature(a) != routeSignature(b)) return false;
        java.util.List<android.net.LinkAddress> addrsA = a.getLinkAddresses();
        java.util.List<android.net.LinkAddress> addrsB = b.getLinkAddresses();
        int sizeA = addrsA == null ? 0 : addrsA.size();
        int sizeB = addrsB == null ? 0 : addrsB.size();
        if (sizeA != sizeB) return false;
        for (int i = 0; i < sizeA; i++) {
            android.net.LinkAddress laA = addrsA.get(i);
            android.net.LinkAddress laB = addrsB.get(i);
            if (laA == laB) continue;
            if (laA == null || laB == null) return false;
            if (laA.getPrefixLength() != laB.getPrefixLength()) return false;
            if (!java.util.Objects.equals(laA.getAddress(), laB.getAddress())) return false;
        }
        return true;
    }

    private static int transportTypeForCaps(NetworkCapabilities caps) {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return 0; // InterfaceTypeWIFI
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return 1; // InterfaceTypeCellular
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return 2; // InterfaceTypeEthernet
        return 3; // InterfaceTypeOther
    }

    @Override
    public void startNeighborMonitor(NeighborUpdateListener listener) {
        // Neighbour discovery is IPv6 NDP. A phone VPN has no use for it, and doing nothing is the
        // correct answer rather than a partial implementation that half-works.
    }

    @Override
    public void closeNeighborMonitor(NeighborUpdateListener listener) {
    }

    @Override
    public void clearDNSCache() {
        try {
            Class<?> dpi = Class.forName("org.colgram.core.ColgramDpiBypass");
            dpi.getMethod("flushSystemDpiDnsCache").invoke(null);
        } catch (Throwable ignored) {}
    }

    @Override
    public WIFIState readWIFIState() {
        return new WIFIState("", "");
    }

    // ---- below belongs to a desktop client; a phone must not do any of it -----------------

    @Override
    public BridgeSession createBridge(BridgeOptions options) {
        return null;
    }

    @Override
    public boolean usePlatformBridge() {
        return false;
    }

    @Override
    public void checkPlatformShell() {
    }

    @Override
    public boolean usePlatformShell() {
        return false;
    }

    @Override
    public ShellSession openShellSession(PlatformUser user, String term,
                                        StringIterator environment, String path,
                                        int width, int height) {
        return null;
    }

    @Override
    public boolean useProcFS() {
        // The process table exists for per-process routing rules, which is a desktop feature.
        // Reporting false keeps those rules off instead of half-applying them.
        return false;
    }

    @Override
    public boolean underNetworkExtension() {
        return false;
    }

    @Override
    public boolean includeAllNetworks() {
        // True only when the app holds the consent that lets it route other apps too. The service
        // decides that, not this class, and claiming it would silently break per-app exclusions.
        return configurator != null && configurator.hasWholeDeviceConsent();
    }

    @Override
    public String lookupSFTPServer() {
        return "";
    }

    @Override
    public PlatformUser lookupUser(String name) {
        return null;
    }

    @Override
    public String readSystemSSHHostKey() {
        return "";
    }

    @Override
    public String tailscaleHostname() {
        return "";
    }

    @Override
    public LocalDNSTransport localDNSTransport() {
        return null;
    }

    @Override
    public ConnectionOwner findConnectionOwner(int uid, String processName, int protocol,
                                              String sourceAddress, int destinationPort) {
        // A real owner, not null, and the distinction is not a style preference.
        //
        // Per-app routing needs a process table, and without one there is no honest answer about
        // WHICH app a connection belongs to - so the fields that name a process stay empty, and the
        // uid is carried through because Android does hand that to us. The engine then has a valid
        // object to read and no per-app rule matches, which is the correct outcome for a phone.
        //
        // Returning null was a crash, measured on the device with a real packet in the TUN:
        //   panic: runtime error: invalid memory address or nil pointer dereference
        //   libbox.(*platformInterfaceWrapper).FindConnectionOwner service.go:226
        //   route.(*platformSearcher).FindProcessInfo platform_searcher.go:44
        //   route.(*Router).prepareMatchMetadata route.go:546
        // The Go side dereferences the return value without a nil check, so "no answer" here has to
        // be a valid object, not an absent one. This is the first time the engine got far enough to
        // route a packet and then died on us - everything before it failed earlier and more visibly.
        ConnectionOwner owner = new ConnectionOwner();
        try {
            owner.setUserId(uid);
            if (processName != null && !processName.isEmpty()) {
                owner.setProcessPath(processName);
            }
            // An empty package-name iterator, not a null one: the same wrapper dereferences this too.
            owner.setAndroidPackageNames(new StringIterator() {
                @Override
                public boolean hasNext() {
                    return false;
                }

                @Override
                public int len() {
                    return 0;
                }

                @Override
                public String next() {
                    throw new java.util.NoSuchElementException("no package names on a phone");
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "cannot describe the connection owner for uid " + uid + ": " + t);
        }
        return owner;
    }

    @Override
    public void sendNotification(Notification notification) {
        if (notification != null) new ColgramNotification(context).show(notification);
    }

    @Override
    public void cancelNotification(String tag, int id) {
        new ColgramNotification(context).cancel(tag, id);
    }
}

package org.colgram.core;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Consumer;

/** A temporary app-scoped TUN for private calls. No subscription state is written. */
public final class ColgramCallSocksTunnel {
    private static final String SERVICE = "org.colgram.singbox.ColgramVpnService";
    private static final String SOCKS = "colgram-call-socks";
    private static final String DPI = "colgram-call-dpi";
    private static final String SYSTEM_DPI = "colgram-system-dpi";
    private static final int SOCKET_TIMEOUT_MS = 2500;
    private static final Object SERVICE_CACHE_LOCK = new Object();

    private static final class ServiceMethods {
        final Class<?> serviceClass;
        final Method status1;
        final Method status2;
        final Method stopProfile2;
        final Method stopProfile3;
        final Method isSystemDpiLiveOrStopping;
        final Method forceStopAll;
        final Method stop;
        final Method lastError;
        final Method activeState;
        final Method startAppProfile;

        ServiceMethods(Class<?> cls) {
            this.serviceClass = cls;
            this.status1 = findMethod(cls, "status", String.class);
            this.status2 = findMethod(cls, "status", String.class, long.class);
            this.stopProfile2 = findMethod(cls, "stopProfile", Context.class, String.class);
            this.stopProfile3 = findMethod(cls, "stopProfile", Context.class, String.class, long.class);
            this.isSystemDpiLiveOrStopping = findMethod(cls, "isSystemDpiLiveOrStopping");
            this.forceStopAll = findMethod(cls, "forceStopAll", Context.class);
            this.stop = findMethod(cls, "stop", Context.class);
            this.lastError = findMethod(cls, "lastError");
            this.activeState = findMethod(cls, "activeState");
            this.startAppProfile = findMethod(cls, "startAppProfile", Context.class,
                    String.class, String.class, Consumer.class, Runnable.class);
        }

        private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
            try {
                return cls.getMethod(name, params);
            } catch (NoSuchMethodException | LinkageError ignored) {
                return null;
            }
        }
    }

    private static volatile ServiceMethods cachedServiceMethods;
    private static volatile ClassLoader lastMissedLoader;
    private static volatile Context lastAppContext;
    private static final Object STOP_LATCH_LOCK = new Object();
    private static volatile java.util.concurrent.CountDownLatch stopLatch =
            new java.util.concurrent.CountDownLatch(0);

    private static void rememberAppContext(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        lastAppContext = app != null ? app : context;
    }

    private static void markStopping() {
        synchronized (STOP_LATCH_LOCK) {
            if (stopLatch.getCount() == 0L) {
                stopLatch = new java.util.concurrent.CountDownLatch(1);
            }
        }
    }

    /** Signals completion of {@code colgram0} teardown to any {@link #awaitStopped(long)} waiters. */
    public static void markStopped() {
        synchronized (STOP_LATCH_LOCK) {
            stopLatch.countDown();
        }
    }

    static {
        ClassLoader defaultLoader = ColgramCallSocksTunnel.class.getClassLoader();
        try {
            Class<?> cls = Class.forName(SERVICE, true, defaultLoader);
            cachedServiceMethods = new ServiceMethods(cls);
        } catch (Throwable ignored) {
            lastMissedLoader = defaultLoader;
        }
    }

    private ColgramCallSocksTunnel() { }

    private static ServiceMethods serviceMethods(Context context) {
        ServiceMethods cached = cachedServiceMethods;
        if (cached != null) return cached;
        if (context == null) return null;
        ClassLoader loader = context.getClassLoader();
        if (loader != null && loader == lastMissedLoader) {
            return null;
        }
        synchronized (SERVICE_CACHE_LOCK) {
            cached = cachedServiceMethods;
            if (cached != null) return cached;
            if (loader != null && loader == lastMissedLoader) {
                return null;
            }
            try {
                Class<?> cls = Class.forName(SERVICE, true, loader);
                cached = new ServiceMethods(cls);
                cachedServiceMethods = cached;
                lastMissedLoader = null;
                return cached;
            } catch (Throwable unavailable) {
                lastMissedLoader = loader;
                return null;
            }
        }
    }

    /**
     * Resolve and check the exact chosen SOCKS5 endpoint before capturing traffic.
     * Call off main, after obtaining Android's VPN consent. A greeting verifies
     * protocol/authentication, not that media reaches the other caller.
     */
    public static long start(Context context, String host, int port, String user, String password)
            throws IOException {
        Context app = requireAvailable(context);
        long route = ColgramRouteEpoch.snapshot();
        ColgramProfileBuilder.forCallSocks(host, port, user, password);
        Network network = null;
        try {
            ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
            network = manager == null ? null : manager.getActiveNetwork();
        } catch (Throwable ignored) {}
        String address = resolveAndProbe(network, host, port, user, password);
        return launchIfCurrent(route, app, SOCKS,
                ColgramProfileBuilder.forCallSocks(address, port, user, password), null, null);
    }

    /** A separate authenticated loopback listener owned by this exact call tunnel. */
    public static long startLocalDpi(Context context) throws IOException {
        Context app = requireAvailable(context);
        if (isSystemDpiActiveOrStopping(app)) {
            stopSystemDpi(app);
            if (!awaitStopped(app, 3_500L)) {
                forceStopSystemDpi(app);
                if (!awaitStopped(app, 1_500L)) {
                    throw new IOException("Системный DPI-туннель не освободился перед звонком");
                }
            }
        }
        long route = ColgramRouteEpoch.snapshot();
        ColgramDpiBypass.CallListener local = new ColgramDpiBypass.CallListener(false);
        try {
            return launchIfCurrent(route, app, DPI, local.config(), local::attach, local::close);
        } catch (IOException | RuntimeException failure) {
            local.close();
            throw failure;
        }
    }

    /**
     * Whole-device Local DPI Bypass TUN: routes all phone apps (YouTube, Discord, browsers,
     * Telegram, calls) through local TLS SNI-splitting + DoH + QUIC fallback with zero external server.
     */
    public static long startSystemDpi(Context context) throws IOException {
        Context app = requireAvailable(context);
        String st = systemDpiStatus(app);
        if ("stopping".equals(st) || (!"starting".equals(st) && !"running".equals(st) && isSystemDpiActiveOrStopping(app))) {
            forceStopSystemDpi(app);
            awaitStopped(app, 3_500L);
        }
        ColgramProxyManager.invalidateSystemVpnCache();
        long route = ColgramRouteEpoch.snapshot();
        ColgramDpiBypass.CallListener local = new ColgramDpiBypass.CallListener(true);
        try {
            return launchIfCurrent(route, app, SYSTEM_DPI, local.config(), local::attach, local::close);
        } catch (IOException | RuntimeException failure) {
            local.close();
            ColgramProxyManager.invalidateSystemVpnCache();
            throw failure;
        }
    }

    public static String systemDpiStatus(Context context) {
        if (context == null) return "unavailable";
        try {
            ServiceMethods sm = serviceMethods(context);
            if (sm == null || sm.status1 == null) return "unavailable";
            Object st = sm.status1.invoke(null, SYSTEM_DPI);
            return st instanceof String ? (String) st : "unavailable";
        } catch (Throwable unavailable) {
            return "unavailable";
        }
    }

    public static boolean isSystemDpiRunning(Context context) {
        return "running".equals(systemDpiStatus(context));
    }

    public static boolean isSystemDpiStartingOrRunning(Context context) {
        String st = systemDpiStatus(context);
        return "starting".equals(st) || "running".equals(st);
    }

    /**
     * Authoritative check for whether System-Wide DPI VPN is active, starting, stopping,
     * or holding a live/zombie TUN or loopback listener.
     */
    public static boolean isSystemDpiActiveOrStopping(Context context) {
        if (ColgramDpiBypass.activeSystemDpiVpn() != null
                || ColgramDpiBypass.hasActiveSystemDpiListener()) {
            return true;
        }
        if (context == null) return false;
        String st = systemDpiStatus(context);
        if ("starting".equals(st) || "running".equals(st) || "stopping".equals(st)) {
            return true;
        }
        try {
            ServiceMethods sm = serviceMethods(context);
            if (sm != null && sm.isSystemDpiLiveOrStopping != null) {
                Object live = sm.isSystemDpiLiveOrStopping.invoke(null);
                if (Boolean.TRUE.equals(live)) return true;
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {}
        return false;
    }

    public static void stopSystemDpi(Context context) {
        if (context == null) return;
        rememberAppContext(context);
        markStopping();
        ColgramProxyManager.invalidateSystemVpnCache();
        ColgramDpiBypass.invalidateOverlayVpnCache();
        String st = systemDpiStatus(context);
        if (!"starting".equals(st) && !"running".equals(st) && isSystemDpiActiveOrStopping(context)) {
            forceStopSystemDpi(context);
            return;
        }
        try {
            ServiceMethods sm = serviceMethods(context);
            if (sm == null || sm.stopProfile2 == null) {
                ColgramDpiBypass.setActiveSystemDpiVpn(null);
                ColgramDpiBypass.closeActiveSystemDpiListener();
                return;
            }
            sm.stopProfile2.invoke(null, context.getApplicationContext(), SYSTEM_DPI);
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            // Backend unavailable: still clean up any orphan listener/reference.
            ColgramDpiBypass.setActiveSystemDpiVpn(null);
            ColgramDpiBypass.closeActiveSystemDpiListener();
        }
    }

    /**
     * Unconditional teardown for System-Wide DPI VPN, including zombie TUNs, stuck "stopping"
     * states, or orphaned loopback listeners when ColgramVpnService state desynced.
     */
    public static void forceStopSystemDpi(Context context) {
        rememberAppContext(context);
        markStopping();
        ColgramProxyManager.invalidateSystemVpnCache();
        ColgramDpiBypass.invalidateOverlayVpnCache();
        try {
            if (context != null) {
                Context app = context.getApplicationContext();
                ColgramConfig.init(app != null ? app : context);
            }
            ColgramConfig.setSystemDpiVpnEnabled(false);
        } catch (Throwable ignored) {}
        if (context != null) {
            Context app = context.getApplicationContext();
            Context target = app != null ? app : context;
            try {
                ServiceMethods sm = serviceMethods(target);
                if (sm != null && sm.forceStopAll != null) {
                    sm.forceStopAll.invoke(null, target);
                } else if (sm != null && sm.stop != null) {
                    sm.stop.invoke(null, target);
                }
            } catch (ReflectiveOperationException | LinkageError ignored) {}
        }
        ColgramDpiBypass.setActiveSystemDpiVpn(null);
        ColgramDpiBypass.closeActiveSystemDpiListener();
    }

    public static String systemDpiLastError(Context context) {
        if (context == null) return null;
        try {
            ServiceMethods sm = serviceMethods(context);
            if (sm == null || sm.lastError == null) return null;
            Object err = sm.lastError.invoke(null);
            return err == null ? null : String.valueOf(err);
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return null;
        }
    }

    /**
     * Waits up to {@code timeoutMs} for {@code colgram0} teardown to complete using the
     * stop-completion latch plus live service/tunnel state checks.
     */
    public static boolean awaitStopped(long timeoutMs) {
        Context app = lastAppContext;
        if (app != null) {
            return awaitStopped(app, timeoutMs);
        }
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (true) {
            boolean serviceBusy = false;
            try {
                ServiceMethods sm = serviceMethods(null);
                if (sm != null && sm.activeState != null) {
                    Object stObj = sm.activeState.invoke(null);
                    String st = stObj == null ? "stopped" : String.valueOf(stObj);
                    serviceBusy = "starting".equals(st) || "running".equals(st) || "stopping".equals(st);
                }
            } catch (ReflectiveOperationException | LinkageError ignored) {}
            boolean dpiLive = ColgramDpiBypass.activeSystemDpiVpn() != null
                    || ColgramDpiBypass.hasActiveSystemDpiListener();
            boolean warpBusy = ColgramWarpTunnel.isUp();
            if (!serviceBusy && !dpiLive && !warpBusy) {
                markStopped();
                return true;
            }
            long remainingMs = deadline - System.currentTimeMillis();
            if (remainingMs <= 0L) {
                return false;
            }
            java.util.concurrent.CountDownLatch latch = stopLatch;
            try {
                if (latch.getCount() > 0L) {
                    latch.await(Math.min(150L, remainingMs), java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    Thread.sleep(Math.min(150L, remainingMs));
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    public static boolean awaitStopped(Context context, long timeoutMs) {
        if (context == null) return awaitStopped(timeoutMs);
        rememberAppContext(context);
        Context app = context.getApplicationContext();
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (true) {
            boolean serviceBusy = false;
            try {
                ServiceMethods sm = serviceMethods(app);
                if (sm != null && sm.activeState != null) {
                    Object stObj = sm.activeState.invoke(null);
                    String st = stObj == null ? "stopped" : String.valueOf(stObj);
                    serviceBusy = "starting".equals(st) || "running".equals(st) || "stopping".equals(st);
                }
            } catch (ReflectiveOperationException | LinkageError ignored) {}
            boolean warpBusy = ColgramWarpTunnel.isUp();
            boolean vpnTransportUp = !serviceBusy && !warpBusy && hasActiveVpnTransport(app);
            if (!serviceBusy && !warpBusy && !vpnTransportUp) {
                markStopped();
                return true;
            }
            long remainingMs = deadline - System.currentTimeMillis();
            if (remainingMs <= 0L) {
                return false;
            }
            java.util.concurrent.CountDownLatch latch = stopLatch;
            try {
                if (latch.getCount() > 0L) {
                    latch.await(Math.min(150L, remainingMs), java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    Thread.sleep(Math.min(150L, remainingMs));
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private static boolean hasActiveVpnTransport(Context app) {
        try {
            ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
            if (manager == null) return false;
            Network active = manager.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities caps = manager.getNetworkCapabilities(active);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
            }
            Network[] all = manager.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    if (net == null) continue;
                    NetworkCapabilities caps = manager.getNetworkCapabilities(net);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static String status(Context context, boolean localDpi) {
        return status(context, localDpi, -1L);
    }

    public static String status(Context context, boolean localDpi, long generation) {
        if (context == null) return "unavailable";
        try {
            ServiceMethods sm = serviceMethods(context);
            if (sm == null) return "unavailable";
            String id = localDpi ? DPI : SOCKS;
            Method m = generation < 0 ? sm.status1 : sm.status2;
            if (m == null) return "unavailable";
            return generation < 0 ? (String) m.invoke(null, id)
                    : (String) m.invoke(null, id, generation);
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return "unavailable";
        }
    }

    public static void stop(Context context) {
        stop(context, false, -1L);
        stop(context, true, -1L);
    }

    public static void stop(Context context, boolean localDpi) {
        stop(context, localDpi, -1L);
    }

    public static void stop(Context context, boolean localDpi, long generation) {
        if (context == null) return;
        rememberAppContext(context);
        markStopping();
        try {
            ServiceMethods sm = serviceMethods(context);
            if (sm == null) return;
            String id = localDpi ? DPI : SOCKS;
            if (generation < 0) {
                if (sm.stopProfile2 != null) sm.stopProfile2.invoke(null, context.getApplicationContext(), id);
            } else {
                if (sm.stopProfile3 != null) sm.stopProfile3.invoke(null, context.getApplicationContext(), id, generation);
            }
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            // A build without the backend cannot own this tunnel.
        }
    }

    private static boolean isExternalVpnCaps(NetworkCapabilities caps, boolean ownSystemDpi) {
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                int ownerUid = caps.getOwnerUid();
                if (ownerUid > 0) {
                    return ownerUid != android.os.Process.myUid();
                }
            } catch (Throwable ignored) {}
        }
        // Fail-closed when ownerUid <= 0 (API < 30 or Android redacted Process.INVALID_UID = -1)
        // unless Colgram's own System-DPI VPN is active/stopping.
        return !ownSystemDpi;
    }

    private static boolean hasActiveExternalVpn(ConnectivityManager manager, boolean ownSystemDpi) {
        if (manager == null) return false;
        Network active = manager.getActiveNetwork();
        if (active != null && isExternalVpnCaps(manager.getNetworkCapabilities(active), ownSystemDpi)) {
            return true;
        }
        Network[] all = manager.getAllNetworks();
        if (all != null) {
            for (Network net : all) {
                if (net == null) continue;
                if (isExternalVpnCaps(manager.getNetworkCapabilities(net), ownSystemDpi)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Context requireAvailable(Context context) throws IOException {
        if (context == null) throw new IOException("Нет контекста приложения");
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        boolean ownSystemDpi = isSystemDpiActiveOrStopping(app);
        try {
            ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
            if (hasActiveExternalVpn(manager, ownSystemDpi)) {
                throw new IOException("Уже работает другой Android VPN");
            }
        } catch (IOException e) {
            throw e;
        } catch (Throwable ignored) {
            // Android 11-15 OEM ConnectivityManager SecurityException must not crash the process.
        }
        return app;
    }

    private static long launchIfCurrent(long route, Context app, String id, String json,
            Consumer<VpnService> attach, Runnable close) throws IOException {
        final long[] result = {-1L};
        final IOException[] failure = {null};
        if (!ColgramRouteEpoch.runIfCurrent(route, () -> {
            try {
                requireAvailable(app);
                ServiceMethods sm = serviceMethods(app);
                if (sm == null || sm.startAppProfile == null) {
                    throw new ClassNotFoundException(SERVICE);
                }
                result[0] = ((Number) sm.startAppProfile.invoke(null, app, id, json, attach, close)).longValue();
            } catch (InvocationTargetException busy) {
                String code = systemDpiLastError(app);
                if ((code == null || code.isEmpty()) && busy.getCause() != null) {
                    code = busy.getCause().getClass().getSimpleName();
                }
                failure[0] = new IOException(code != null && !code.isEmpty()
                        ? ("VPN для звонка не запустился (" + code + ")")
                        : "VPN для звонка не запустился");
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                failure[0] = new IOException("VPN-бэкенд недоступен");
            } catch (IOException noConsent) {
                failure[0] = noConsent;
            }
        })) throw new IOException("Выбран другой маршрут");
        if (failure[0] != null) throw failure[0];
        return result[0];
    }

    private static String resolveAndProbe(Network network, String host, int port, String user,
            String password) throws IOException {
        String name = host.trim();
        if (name.startsWith("[") && name.endsWith("]")) name = name.substring(1, name.length() - 1);
        InetAddress[] addresses;
        if (ColgramDohResolver.isIpLiteral(name)) {
            addresses = new InetAddress[]{InetAddress.getByName(name)};
        } else if (ColgramNetworkPolicy.mustForbidSystemDns()) {
            addresses = ColgramDohResolver.resolve(name);
            if (addresses == null || addresses.length == 0) {
                throw new IOException("DoH не смог разрешить адрес выбранного SOCKS5");
            }
        } else {
            addresses = network == null ? InetAddress.getAllByName(name) : network.getAllByName(name);
        }
        for (int i = 0; i < Math.min(2, addresses.length); i++) {
            try (Socket socket = network == null ? new Socket() : network.getSocketFactory().createSocket()) {
                socket.connect(new InetSocketAddress(addresses[i], port), SOCKET_TIMEOUT_MS);
                socket.setSoTimeout(SOCKET_TIMEOUT_MS);
                probeAuthentication(socket, user, password);
                return addresses[i].getHostAddress();
            } catch (IOException ignored) {
                // The next address still belongs to the exact selected host, not another proxy.
            }
        }
        throw new IOException("Выбранный SOCKS5 не прошёл проверку подключения");
    }

    static void probeAuthentication(Socket socket, String user, String password) throws IOException {
        boolean auth = user != null && !user.isEmpty();
        InputStream input = socket.getInputStream();
        OutputStream output = socket.getOutputStream();
        int expected = auth ? 2 : 0;
        output.write(new byte[]{5, 1, (byte) expected});
        output.flush();
        if (ColgramSocks5Codec.readByte(input) != 5 || ColgramSocks5Codec.readByte(input) != expected) {
            throw new IOException("SOCKS5 rejected the selected authentication method");
        }
        if (!auth) return;
        byte[] name = user.getBytes(StandardCharsets.UTF_8);
        byte[] secret = (password == null ? "" : password).getBytes(StandardCharsets.UTF_8);
        try {
            output.write(new byte[]{1, (byte) name.length});
            output.write(name);
            output.write(secret.length);
            output.write(secret);
            output.flush();
            if (ColgramSocks5Codec.readByte(input) != 1 || ColgramSocks5Codec.readByte(input) != 0) {
                throw new IOException("SOCKS5 authentication failed");
            }
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }
}

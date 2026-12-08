package org.colgram.core;

import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.ResultReceiver;
import android.util.Log;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;

/** Owns the only MASQUE runtime, its encrypted carrier and both TUN directions. */
public final class ColgramMasqueVpnService extends VpnService {
    private static final String TAG = "ColgramMasqueVpn";
    private static final String ACTION_START = "org.colgram.core.masque.START";
    private static final String ACTION_STOP = "org.colgram.core.masque.STOP";
    private static final String CHANNEL = "colgram_warp";
    private static final int FOREGROUND_ID = 0x4302;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.atomic.AtomicLong OWNERS = new java.util.concurrent.atomic.AtomicLong();
    private final long nativeOwner = OWNERS.incrementAndGet();
    private final java.util.concurrent.atomic.AtomicBoolean cleanupScheduled = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile ParcelFileDescriptor tun;
    private volatile Thread worker;
    private volatile Thread receiver;
    private volatile boolean running;
    private volatile long generation;
    private volatile long packetsHandled, repliesWritten;
    private volatile String warpVerdict;
    private volatile String lastTrace = "";
    private volatile String startupStage;
    private volatile ResultReceiver statusReceiver;
    private volatile String activeBind;
    private volatile String activeEdge;
    private volatile String activeSocks;
    private volatile boolean userStopped;
    private volatile int consecutiveHeartbeatMisses;
    private volatile int reconnectFailures;
    private volatile long lastPhysicalHandle = -1L;
    private android.net.ConnectivityManager.NetworkCallback physicalCallback;
    private Runnable pendingNetworkReconnect;
    private static final int MAX_RECONNECT_FAILURES = 3;
    private static final long NETWORK_RECONNECT_DEBOUNCE_MS = 1_500L;

    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!running || userStopped || cleanupScheduled.get()) return;
            String stage = ColgramMasqueNative.sessionProgress();
            if (stage == null || stage.startsWith("failed") || stage.startsWith("none")) {
                int misses = ++consecutiveHeartbeatMisses;
                boolean fatalStage = stage != null && stage.startsWith("failed");
                if (!fatalStage && misses < 2) {
                    handler.postDelayed(this, 3_000L);
                    return;
                }
                if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                    scheduleReconnect("heartbeat:" + stage, 500L);
                    return;
                }
                fail("Соединение WARP прервано: " + stage);
                return;
            }
            consecutiveHeartbeatMisses = 0;
            reconnectFailures = 0;
            report(ColgramWarpState.UP, null);
            long baseMs = ColgramUiBridge.isAppInForeground() ? 30_000L : 60_000L;
            int factor = Math.max(1, ColgramPowerGuard.intervalFactor(ColgramMasqueVpnService.this));
            handler.postDelayed(this, baseMs * factor);
        }
    };

    public static Intent start(Context context, String bind, String edge) {
        return start(context, bind, edge, null);
    }

    public static Intent start(Context context, String bind, String edge, String socks) {
        return start(context, bind, edge, socks, null);
    }

    public static Intent start(Context context, String bind, String edge, String socks, ResultReceiver receiver) {
        Intent consent = VpnService.prepare(context);
        if (consent != null) return consent;
        Intent intent = new Intent(context, ColgramMasqueVpnService.class).setAction(ACTION_START);
        intent.putExtra("bind", bind).putExtra("edge", edge).putExtra("socks", socks);
        if (receiver != null) intent.putExtra("status_receiver", receiver);
        android.content.ComponentName component;
        if (android.os.Build.VERSION.SDK_INT >= 26) component = context.startForegroundService(intent);
        else component = context.startService(intent);
        if (component == null) throw new IllegalStateException("Сервис WARP отсутствует в сборке");
        return null;
    }

    public static void stop(Context context) {
        if (context == null) return;
        // Android may still hold the VpnService binding. stopService alone defers
        // onDestroy until that binding disappears, leaving the TUN routing packets.
        // The explicit command closes the TUN immediately, before stopSelf/unbind.
        Intent stopIntent = new Intent(context, ColgramMasqueVpnService.class).setAction(ACTION_STOP);
        try {
            context.startService(stopIntent);
        } catch (Throwable ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            userStopped = true;
            stopTunnel(); stopSelf(); return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(intent.getAction())) return START_NOT_STICKY;
        userStopped = false;
        consecutiveHeartbeatMisses = 0;
        reconnectFailures = 0;
        statusReceiver = intent.getParcelableExtra("status_receiver");
        try {
            foreground("WARP: подключение и проверка защищённого канала");
        } catch (RuntimeException error) {
            fail("Запуск сервиса WARP: " + error.getMessage());
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (cleanupScheduled.get()) {
            report(ColgramWarpState.FAILED, "Предыдущий WARP ещё завершает работу; повторите подключение");
            stopForeground(true);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (running && tun != null) { report(ColgramWarpState.UP, null); return START_NOT_STICKY; }
        if (worker != null && worker.isAlive()) return START_NOT_STICKY;
        final long attempt = ++generation;
        final String bind = intent.getStringExtra("bind");
        final String edge = intent.getStringExtra("edge");
        final String socks = intent.getStringExtra("socks");
        activeBind = bind;
        activeEdge = edge;
        activeSocks = socks;
        registerPhysicalNetworkMonitor();
        launchBootstrapWorker(attempt, bind, edge, socks, "enrolling", false);
        return START_NOT_STICKY; // A killed process must not silently restore a user-disabled route.
    }

    private void launchBootstrapWorker(final long attempt, final String bind, final String edge,
                                       final String socks, final String initialStage,
                                       final boolean closePrevious) {
        report(ColgramWarpState.STARTING, null, initialStage);
        worker = new Thread(() -> bootstrap(attempt, bind, edge, socks, closePrevious), "colgram-masque-start");
        worker.setDaemon(true); worker.start();
        // Native starts on its worker. Relay only progress from this attempt, and
        // stop polling as soon as the service owns an established TUN.
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (generation != attempt || running || worker == null || !worker.isAlive()) return;
                if ("enrolling".equals(startupStage) && ColgramMasqueNative.isLoadedInThisProcess()) {
                    String progress = ColgramMasqueNative.sessionProgress();
                    if (progress != null && progress.startsWith("dialing")) {
                        report(ColgramWarpState.STARTING, null, "dialing");
                    }
                }
                if ("enrolling".equals(startupStage)) handler.postDelayed(this, 350L);
            }
        }, 350L);
    }

    private synchronized void scheduleReconnect(String reason, long delayMs) {
        if (userStopped || cleanupScheduled.get()) return;
        if (pendingNetworkReconnect != null) {
            handler.removeCallbacks(pendingNetworkReconnect);
        }
        Runnable task = () -> {
            synchronized (ColgramMasqueVpnService.this) {
                pendingNetworkReconnect = null;
                if (userStopped || cleanupScheduled.get()) return;
                if (!reason.startsWith("network")) {
                    reconnectFailures++;
                } else {
                    reconnectFailures = 0;
                }
                final long nextAttempt = ++generation;
                running = false;
                handler.removeCallbacks(heartbeat);
                ParcelFileDescriptor oldTun = tun;
                tun = null;
                if (oldTun != null) {
                    try { oldTun.close(); } catch (Exception ignored) {}
                }
                if (worker != null && worker != Thread.currentThread()) worker.interrupt();
                if (receiver != null && receiver != Thread.currentThread()) receiver.interrupt();
                worker = null;
                receiver = null;
                Log.i(TAG, "reconnecting WARP tunnel (" + reason + ")");
                launchBootstrapWorker(nextAttempt, activeBind, activeEdge, activeSocks, "dialing", true);
            }
        };
        pendingNetworkReconnect = task;
        handler.postDelayed(task, Math.max(0L, delayMs));
    }

    private boolean current(long attempt) { return generation == attempt && !Thread.currentThread().isInterrupted(); }

    private void bootstrap(long attempt, String bind, String edge, String socks, boolean closePrevious) {
        try {
            if (VpnService.prepare(this) != null) throw new IllegalStateException("Нужно разрешение Android на VPN");
            if (!ColgramMasqueNative.isAvailable()) throw new IllegalStateException(ColgramMasqueNative.unavailableReason());
            if (closePrevious && ColgramMasqueNative.isLoadedInThisProcess()) {
                ColgramMasqueNative.closeSessionOwned(nativeOwner);
                if (!current(attempt)) return;
            }
            // Bootstrap happens BEFORE installing any routes. The carrier's existing
            // socket stays on the physical network, without broad resolver exclusions.
            ColgramMasqueNative.setVpnService(this);
            ColgramMasqueNative.setSocksFront(socks);
            ColgramMasqueNative.openSessionOwned(bind, edge, nativeOwner);
            if (!current(attempt)) return;
            String address = ColgramMasqueNative.tunnelAddress();
            if (address == null || address.isEmpty()) throw new IllegalStateException(nativeFailure());
            InetAddress ip = InetAddress.getByName(address);
            if (!(ip instanceof Inet4Address)) throw new IllegalStateException("WARP не выдал IPv4-адрес");
            report(ColgramWarpState.STARTING, null, "trace");
            String trace = ColgramMasqueNative.trace(); // The SAME session, not a second measurement.
            if (!current(attempt)) return;
            if (!ColgramMasqueNative.traceIsWarpOn(trace)) {
                String detail = ColgramMasqueNative.lastError();
                throw new IllegalStateException(detail == null
                        ? "Cloudflare не подтвердил, что трафик идёт через WARP"
                        : describeStartupFailure(detail));
            }
            lastTrace = trace;
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.Network physical = findBestPhysicalNetwork(cm);
            if (physical != null) {
                lastPhysicalHandle = networkHandleOf(physical);
            }
            Builder builder = new Builder().setSession("Colgram WARP").setMtu(1280)
                    .addAddress(ip, 32).addRoute("0.0.0.0", 0).addDnsServer("1.1.1.1").setBlocking(true);
            try {
                builder.addDisallowedApplication(getPackageName());
            } catch (Throwable ignored) {}
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                try {
                    builder.setMetered(isPhysicalNetworkMetered(cm, physical));
                } catch (Throwable ignored) {}
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1
                    && physical != null) {
                try {
                    builder.setUnderlyingNetworks(new android.net.Network[]{physical});
                } catch (Throwable ignored) {}
            }
            // No IPv6 address/allowFamily: Android blocks IPv6 for this IPv4-only
            // transport rather than leaking it over the physical network.
            ParcelFileDescriptor descriptor = builder.establish();
            if (descriptor == null) throw new IllegalStateException("Android не создал интерфейс VPN");
            synchronized (this) {
                if (!current(attempt)) { descriptor.close(); return; }
                tun = descriptor;
                running = true;
                consecutiveHeartbeatMisses = 0;
                reconnectFailures = 0;
                warpVerdict = "warp=on";
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1) {
                try {
                    setUnderlyingNetworks(physical != null ? new android.net.Network[]{physical} : null);
                } catch (Throwable ignored) {}
            }
            receiver = new Thread(() -> receive(attempt, descriptor), "colgram-masque-receive");
            receiver.setDaemon(true); receiver.start();
            report(ColgramWarpState.UP, null);
            handler.post(() -> {
                if (generation == attempt && running) {
                    foreground("WARP: защищённый канал подключён");
                    handler.removeCallbacks(heartbeat);
                    long baseMs = ColgramUiBridge.isAppInForeground() ? 30_000L : 60_000L;
                    int factor = Math.max(1, ColgramPowerGuard.intervalFactor(ColgramMasqueVpnService.this));
                    handler.postDelayed(heartbeat, baseMs * factor);
                }
            });
            pump(attempt, descriptor);
        } catch (Throwable error) {
            if (current(attempt)) {
                if (!userStopped && !cleanupScheduled.get() && reconnectFailures < MAX_RECONNECT_FAILURES) {
                    scheduleReconnect("bootstrap:" + error.getClass().getSimpleName(), 1_000L);
                    return;
                }
                fail(error.getMessage() == null ? "Ошибка запуска WARP" : error.getMessage());
            }
        } finally {
            if (generation == attempt && (userStopped || cleanupScheduled.get() || reconnectFailures >= MAX_RECONNECT_FAILURES)) {
                stopTunnel();
                handler.post(this::stopSelf);
            }
        }
    }

    private static String nativeFailure() {
        String detail = ColgramMasqueNative.lastError();
        return detail == null ? "Транспорт WARP не запущен" : describeStartupFailure(detail);
    }

    static String describeStartupFailure(String detail) {
        String[] parts = detail.split(":", 3);
        if (parts.length != 3) return "Транспорт WARP не запущен";
        String stage;
        switch (parts[0]) {
            case "dns": stage = "DNS для API Cloudflare"; break;
            case "api-connect": stage = "TCP к API Cloudflare"; break;
            case "api-tls": stage = "TLS с API Cloudflare"; break;
            case "api-http": stage = "ответ HTTPS API Cloudflare"; break;
            case "register": stage = "регистрация в Cloudflare"; break;
            case "enrol": stage = "регистрация ключа WARP"; break;
            case "edge": stage = "подключение к шлюзу Cloudflare"; break;
            case "connect": stage = "открытие туннеля WARP"; break;
            case "trace-dns": stage = "DNS для проверки WARP"; break;
            case "trace": stage = "проверка трафика WARP"; break;
            default: return "Транспорт WARP не запущен";
        }
        String reason;
        switch (parts[1]) {
            case "timeout": reason = "нет ответа, время ожидания истекло"; break;
            case "tls": reason = "сертификат не прошёл проверку"; break;
            case "http":
                reason = parts[2].matches("[1-5][0-9][0-9]") ? "HTTP " + parts[2] : "ошибка HTTP";
                break;
            case "invalid": reason = "некорректный ответ"; break;
            case "closed": reason = "соединение прервано"; break;
            case "cancelled": reason = "отменено"; break;
            default: reason = "ошибка сети";
        }
        return stage + " — " + reason;
    }

    static byte[] copyPacketToPooledBuffer(byte[] src, int read, byte[][] exactPool,
                                             byte[][] oversizeSlot) {
        byte[] packet;
        if (read < exactPool.length) {
            packet = exactPool[read];
            if (packet == null) {
                packet = new byte[read];
                exactPool[read] = packet;
            }
        } else {
            packet = oversizeSlot[0];
            if (packet == null || packet.length != read) {
                packet = new byte[read];
                oversizeSlot[0] = packet;
            }
        }
        System.arraycopy(src, 0, packet, 0, read);
        return packet;
    }

    private void pump(long attempt, ParcelFileDescriptor descriptor) throws Exception {
        try (FileInputStream in = new FileInputStream(descriptor.getFileDescriptor())) {
            byte[] buffer = new byte[32767];
            byte[][] exactPool = new byte[1504][];
            byte[][] oversizeSlot = new byte[1][];
            int idleReads = 0;
            while (running && current(attempt)) {
                int read = in.read(buffer);
                if (read < 0) break;
                if (read == 0) {
                    idleReads = Math.min(8, idleReads + 1);
                    Thread.sleep(Math.min(250L, 10L + (idleReads * 30L)));
                    continue;
                }
                idleReads = 0;
                byte[] packet = copyPacketToPooledBuffer(buffer, read, exactPool, oversizeSlot);
                ColgramMasqueNative.exchangeIpPacket(packet, null, null);
                packetsHandled++;
            }
        }
    }

    private void receive(long attempt, ParcelFileDescriptor descriptor) {
        try (FileOutputStream out = new FileOutputStream(descriptor.getFileDescriptor())) {
            while (running && current(attempt)) {
                byte[] packet = ColgramMasqueNative.receiveIpPacket();
                if (packet == null || packet.length == 0) continue; // Native wait is bounded, not a busy loop.
                out.write(packet);
                repliesWritten++;
            }
        } catch (Throwable error) {
            if (running && current(attempt)) fail("Приём WARP: " + error.getMessage());
        }
    }

    private void report(int code, String error) {
        report(code, error, null);
    }

    private synchronized void report(int code, String error, String stage) {
        // The main-thread poll can finish just after the worker enters trace
        // or fails. Never let that observation overwrite the newer stage.
        if ("dialing".equals(stage) && !"enrolling".equals(startupStage)) return;
        startupStage = code == ColgramWarpState.STARTING ? stage : null;
        ResultReceiver callback = statusReceiver;
        if (callback == null) return;
        Bundle data = new Bundle();
        data.putString("trace", lastTrace);
        data.putString("error", error);
        if (stage != null) data.putString("stage", stage);
        callback.send(code, data);
    }

    private void fail(String error) {
        Log.e(TAG, error);
        report(ColgramWarpState.FAILED, error);
        stopTunnel(); handler.post(this::stopSelf);
    }

    private synchronized void registerPhysicalNetworkMonitor() {
        if (physicalCallback != null) return;
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            android.net.ConnectivityManager.NetworkCallback cb = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) {
                    onPhysicalTopologyEvent(cm);
                }

                @Override public void onLost(android.net.Network network) {
                    onPhysicalTopologyEvent(cm);
                }

                @Override public void onLinkPropertiesChanged(android.net.Network network, android.net.LinkProperties lp) {
                    onPhysicalTopologyEvent(cm);
                }
            };
            cm.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(), cb);
            physicalCallback = cb;
        } catch (Throwable ignored) {}
    }

    private synchronized void unregisterPhysicalNetworkMonitor() {
        android.net.ConnectivityManager.NetworkCallback cb = physicalCallback;
        physicalCallback = null;
        if (pendingNetworkReconnect != null) {
            handler.removeCallbacks(pendingNetworkReconnect);
            pendingNetworkReconnect = null;
        }
        if (cb == null) return;
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (Throwable ignored) {}
    }

    private void onPhysicalTopologyEvent(android.net.ConnectivityManager cm) {
        if (userStopped || cleanupScheduled.get()) return;
        android.net.Network best = findBestPhysicalNetwork(cm);
        if (best == null) return;
        long nextHandle = networkHandleOf(best);
        long prevHandle = lastPhysicalHandle;
        if (nextHandle == prevHandle) return;
        lastPhysicalHandle = nextHandle;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1) {
            try {
                setUnderlyingNetworks(new android.net.Network[]{best});
            } catch (Throwable ignored) {}
        }
        if (prevHandle != -1L && running) {
            scheduleReconnect("network-changed", NETWORK_RECONNECT_DEBOUNCE_MS);
        }
    }

    private static long networkHandleOf(android.net.Network network) {
        if (network == null) return -1L;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            try {
                return network.getNetworkHandle();
            } catch (Throwable ignored) {}
        }
        return network.hashCode();
    }

    private static android.net.Network findBestPhysicalNetwork(android.net.ConnectivityManager cm) {
        if (cm == null) return null;
        android.net.Network active = cm.getActiveNetwork();
        if (active != null) {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            if (caps != null
                    && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return active;
            }
        }
        try {
            android.net.Network[] all = cm.getAllNetworks();
            if (all == null) return null;
            android.net.Network best = null;
            int bestScore = Integer.MIN_VALUE;
            for (android.net.Network net : all) {
                if (net == null) continue;
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps == null
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue;
                }
                android.net.LinkProperties lp = cm.getLinkProperties(net);
                boolean nonCaptive = !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
                boolean hasUsableLink = lp != null
                        && lp.getLinkAddresses() != null && !lp.getLinkAddresses().isEmpty()
                        && lp.getRoutes() != null && !lp.getRoutes().isEmpty();
                int score = 0;
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                    score += (nonCaptive && hasUsableLink) ? 2000 : 300;
                } else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    score += (nonCaptive && hasUsableLink) ? 1800 : 200;
                } else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    score += 100;
                } else {
                    score += 50;
                }
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    score += 400;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = net;
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isPhysicalNetworkMetered(android.net.ConnectivityManager cm,
                                                    android.net.Network physical) {
        if (cm == null) return false;
        android.net.Network target = physical != null ? physical : findBestPhysicalNetwork(cm);
        if (target != null) {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(target);
            if (caps != null) {
                return !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            }
        }
        return false;
    }

    private synchronized void stopTunnel() {
        if (!cleanupScheduled.compareAndSet(false, true)) return;
        userStopped = true;
        ++generation; running = false;
        handler.removeCallbacks(heartbeat);
        unregisterPhysicalNetworkMonitor();
        ParcelFileDescriptor descriptor = tun; tun = null;
        if (descriptor != null) try { descriptor.close(); } catch (Exception ignored) { }
        if (worker != null) worker.interrupt();
        if (receiver != null) receiver.interrupt();
        worker = null; receiver = null;
        report(ColgramWarpState.STOPPED, null);
        // Only this isolated process owns the native library. Teardown never loads
        // a Go runtime into Telegram's UI and never blocks Android's lifecycle thread.
        if (ColgramMasqueNative.isLoadedInThisProcess()) {
            Thread cleanup = new Thread(() -> ColgramMasqueNative.closeSessionOwned(nativeOwner), "colgram-masque-close");
            cleanup.setDaemon(true); cleanup.start();
        }
        stopForeground(true);
    }

    private void foreground(String text) {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationManager manager = (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(new android.app.NotificationChannel(CHANNEL, "Colgram WARP", android.app.NotificationManager.IMPORTANCE_LOW));
            }
        }
        android.app.Notification.Builder builder = android.os.Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(this, CHANNEL) : new android.app.Notification.Builder(this);
        android.app.Notification notification = builder.setContentTitle("Colgram").setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync).setOngoing(true).setShowWhen(false).build();
        if (android.os.Build.VERSION.SDK_INT >= 34) startForeground(FOREGROUND_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(FOREGROUND_ID, notification);
    }

    @Override public void onDestroy() { userStopped = true; stopTunnel(); super.onDestroy(); }
    @Override public void onRevoke() { userStopped = true; stopTunnel(); stopSelf(); super.onRevoke(); }
}

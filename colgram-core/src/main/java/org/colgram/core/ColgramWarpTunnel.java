package org.colgram.core;

import android.content.Context;
import android.util.Log;

import java.io.StringReader;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * ColgramWarpTunnel — drives the embedded WireGuard userspace backend for WARP.
 *
 * The backend comes from the wireguard-android "tunnel" artifact (com.wireguard.android.backend
 * .GoBackend + its bundled libwg-go.so). Colgram talks to it ENTIRELY through reflection: this
 * module compiles before TMessagesProj against a bare android.jar and has never been allowed a
 * compile-time dependency on anything else, and reflection also means a future artifact bump
 * degrades into a logged "unavailable" instead of a broken build.
 *
 * The tunnel wraps the whole device (Android VpnService). ColgramWarp.provision() produced the
 * identity; this class applies the wg-quick profile, watches the receive counter, and rotates
 * the UDP endpoint port when the edge stays silent — on Russian networks :2408 is the port the
 * DPI drops first, while :500/:1701/:4500 on the same Cloudflare IPs frequently pass.
 *
 * Everything here fails LOUD: a state or config error is surfaced as an exception with a
 * human-readable message so the settings row can show why WARP did not come up instead of
 * leaving a toggle that does nothing.
 */
public final class ColgramWarpTunnel {

    private static final String TAG = "ColgramWarpTunnel";
    /**
     * Give each advertised UDP port time for several WireGuard handshake retries.
     *
     * wireguard-go retries an initiation every RekeyTimeout (5s), so 8s still covers two
     * attempts while cutting the worst case for a dead route from 4x15=60s to 4x8=32s.
     */
    private static final int STALE_AFTER_SECS = 8;

    /**
     * How long a WARP attempt keeps trying before it is called a dead route.
     *
     * The old budget was one pass over the advertised ports, about 32 seconds. That was written when
     * the block was assumed constant, and it is not: measured on this network the same host and port
     * have answered in one session and not in another, and two resolvers swapped places between
     * runs. A filter that moves on a scale of minutes cannot be outlasted by a 32-second budget, so a
     * route that was merely slow looked identical to a dead one and the tunnel was torn down
     * seconds before it would have worked.
     *
     * Five minutes is long enough to ride out the fluctuation measured so far and short enough that
     * a genuinely dead route still fails - and says why - rather than spinning forever.
     */
    private static final long WARP_PATIENCE_MS = 5L * 60L * 1000L;

    /**
     * Transmit bytes a working WireGuard session emits before its first reply is due.
     *
     * Measured on the emulator 2026-09-27: a healthy handshake puts ~444B on the wire within
     * 15s and the peer answers. When the port is filtered, tx stays at that same ~444B and rx
     * never moves off zero. tx is therefore only trusted as proof of real transmission once it
     * grows - a route whose tx never moves at all means the datagrams never left this device,
     * which is a different fault (no egress, or a captive portal) and worth saying out loud.
     */
    private static final long MIN_HANDSHAKE_TX_BYTES = 64L;

    private static Object backend;
    private static Object tunnel;
    private static Object activeProfile;
    private static volatile Context lastWireguardContext;
    /** Whether libwg-go.so has been executed, so it may safely be loaded after libbox.so. */
    private static boolean wireguardGoReady = false;
    /** Whether a session was ever started through the WireGuard backend, so teardown need not load it. */
    private static boolean wireguardSessionStarted = false;
    /** The session's byte counters at the last watchdog look, so RX replies and TX blackouts are distinguished. */
    private static long lastSessionBytes = -1L;
    private static long lastSessionRx = -1L;
    private static long lastSessionTx = -1L;
    private static volatile boolean up;
    private static volatile boolean connected;
    private static volatile boolean masqueSession;
    private static volatile long rxAtStart = -1;
    private static volatile boolean rotating;
    /** Why the last attempt died, shown to the user instead of a silent dead toggle. */
    private static volatile String lastFailure;
    /** Non-fatal failover state: WARP was blocked/dropped so polymorphic WSS/DPI bypass keeps Telegram online. */
    private static volatile boolean failoverBypassActive;
    private static volatile boolean autoRecoverWanted;
    private static volatile boolean pendingForegroundWarpRestore;
    private static volatile String failoverNotice;
    private static volatile long lastAutoRecoverAttemptAtMs;
    private static final java.util.concurrent.atomic.AtomicBoolean autoRecoverInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    static final long AUTO_RECOVER_COOLDOWN_MS = 30_000L;

    static final int ACTIVE_KEEPALIVE_SEC = 25;
    static final int BACKGROUND_IDLE_KEEPALIVE_SEC = 180;
    static final long WG_HEALTH_POLL_ACTIVE_MS = 15_000L;
    static final long WG_HEALTH_POLL_IDLE_WARM_MS = 180_000L;
    private static volatile long lastWireguardTrafficAtMs = 0L;

    private ColgramWarpTunnel() {}

    public static boolean isFailoverBypassActive() {
        return failoverBypassActive && !isUp();
    }

    public static boolean isAutoRecoverWanted() {
        return autoRecoverWanted && !isUp();
    }

    public static boolean isPendingForegroundWarpRestore() {
        return pendingForegroundWarpRestore && !isUp();
    }

    private static String activeFailoverTransportLabel() {
        try {
            return ColgramDpiBypass.isNetPulseV2Active() ? "WARP MASQUE H2" : "WSS/DPI";
        } catch (Throwable ignored) {
            return "WSS/DPI";
        }
    }

    public static String failoverStatus() {
        if (!isFailoverBypassActive()) return null;
        String msg = failoverNotice;
        return (msg == null || msg.isEmpty())
                ? ("WARP заблокирован сетью · работает авто-обход (" + activeFailoverTransportLabel() + ")")
                : msg;
    }

    static String buildFailoverStatusMessage(String reason) {
        String label = activeFailoverTransportLabel();
        if (reason == null || reason.trim().isEmpty()) {
            return "WARP недоступен в этой сети · активен авто-обход (" + label + ")";
        }
        String trimmed = reason.trim();
        if (trimmed.contains("авто-обход") || trimmed.contains("Kill-Switch")) return trimmed;
        if (trimmed.length() > 72) trimmed = trimmed.substring(0, 72) + "…";
        return "WARP недоступен (" + trimmed + ") · активен авто-обход (" + label + ")";
    }

    private static void postKillSwitchNotification(Context ctx, String reason) {
        if (ctx == null) return;
        try {
            if (android.os.Build.VERSION.SDK_INT < 16) return;
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String chId = "colgram_warp";
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(chId) == null) {
                nm.createNotificationChannel(new android.app.NotificationChannel(
                        chId, "Colgram WARP", android.app.NotificationManager.IMPORTANCE_HIGH));
            }
            android.app.Notification.Builder nb = android.os.Build.VERSION.SDK_INT >= 26
                    ? new android.app.Notification.Builder(ctx, chId)
                    : new android.app.Notification.Builder(ctx);
            String detail = (reason == null || reason.trim().isEmpty())
                    ? "Прямой выход заблокирован политикой приватности"
                    : reason.trim();
            nb.setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle("WARP Kill-Switch активен")
                    .setContentText(detail)
                    .setOngoing(false)
                    .setAutoCancel(true);
            nm.notify(0x4309, nb.build());
        } catch (Throwable ignored) {}
    }

    /** True when failure reason indicates Android revoked VPN consent. */
    static boolean isRevokeReasonOnly(String reason) {
        if (reason == null || reason.isEmpty()) return false;
        String lower = reason.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("отозвано")
                || lower.contains("revoked")
                || lower.contains("разрешение android")
                || lower.contains("разрешение на vpn")
                || lower.contains("vpn permission")
                || lower.contains("vpn consent");
    }

    /** True when failure reason indicates another VPN holds the Android VPN slot. */
    static boolean isExternalVpnReasonOnly(String reason) {
        if (reason == null || reason.isEmpty()) return false;
        String lower = reason.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("другой android vpn")
                || lower.contains("внешний vpn")
                || lower.contains("external vpn")
                || lower.contains("не создал интерфейс vpn");
    }

    /** True when failure reason indicates Android revoked VPN consent or another VPN is active. */
    static boolean isRevokeOrExternalVpnReason(String reason) {
        return isRevokeReasonOnly(reason) || isExternalVpnReasonOnly(reason);
    }

    /** Pure gate: never re-arm background WARP auto-recovery after revoke or while another VPN is active. */
    static boolean shouldAllowAutoRecover(boolean requested, String reason,
                                          boolean externalVpnActive, boolean vpnPermissionRevoked) {
        return requested && !externalVpnActive && !vpnPermissionRevoked
                && !isRevokeOrExternalVpnReason(reason);
    }

    private static boolean isVpnPermissionRevokedSafe(Context ctx) {
        if (ctx == null) return false;
        try {
            return ColgramWarpMasqueTunnel.hasRevokedMarker(ctx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasExternalVpnSafe(Context ctx) {
        if (ctx == null) return false;
        try {
            return ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(ctx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasExternalSystemVpnSafe(Context ctx) {
        if (ctx == null) return false;
        try {
            return ColgramProxyManager.hasExternalSystemVpn(ctx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Immediately yields the Android VPN slot when another VPN app takes over or consent is revoked:
     * disarms auto-recovery, clears persisted WARP desired state, and stops any pending/stale session
     * without ever attempting to re-establish.
     */
    public static void yieldToExternalVpn(Context ctx, String reason) {
        final String effectiveReason = (reason == null || reason.trim().isEmpty())
                ? "Активен другой Android VPN"
                : reason.trim();
        if (ctx != null && isRevokeReasonOnly(effectiveReason)) {
            try {
                ColgramWarpMasqueTunnel.setRevokedMarker(ctx, true);
            } catch (Throwable ignored) {}
        }
        boolean hadState = up || connected || masqueSession || autoRecoverWanted
                || ColgramWarpMasqueTunnel.isStartingOrReconnecting()
                || ColgramWarpMasqueTunnel.isStateUpRaw();
        try {
            if (ColgramConfig.isWarpEnabled()) hadState = true;
        } catch (Throwable ignored) {}
        autoRecoverWanted = false;
        pendingForegroundWarpRestore = false;
        if (!hadState) {
            return;
        }
        engageBypassFailover(ctx, effectiveReason, false);
    }

    /** Pure decision gate for network-change WARP auto-recovery after bypass failover. */
    static boolean shouldAttemptAutoRecovery(boolean wanted, boolean warpUp, boolean inForeground,
                                             long lastAttemptMs, long nowMs) {
        if (!wanted || warpUp || !inForeground) return false;
        if (lastAttemptMs > 0L && nowMs >= lastAttemptMs
                && (nowMs - lastAttemptMs) < AUTO_RECOVER_COOLDOWN_MS) {
            return false;
        }
        return true;
    }

    private static long safeElapsedMs() {
        try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    static void resetFailoverStateForTest() {
        failoverBypassActive = false;
        autoRecoverWanted = false;
        pendingForegroundWarpRestore = false;
        failoverNotice = null;
        lastAutoRecoverAttemptAtMs = 0L;
        autoRecoverInFlight.set(false);
        up = false;
        connected = false;
        masqueSession = false;
        rotating = false;
        lastFailure = null;
        lastSessionBytes = -1L;
        lastSessionRx = -1L;
        lastSessionTx = -1L;
        lastWireguardTrafficAtMs = 0L;
        ColgramWarpMasqueTunnel.resetForTest();
    }

    static void setMasqueSessionForTest(boolean active) {
        masqueSession = active;
        if (active) {
            up = ColgramWarpMasqueTunnel.isUp();
            connected = up;
        }
    }

    /**
     * Zero-crash automatic failover: when WARP cannot handshake or drops on a hard-blocked carrier,
     * never crash or leave Telegram dead — immediately clear any zombie MASQUE/WireGuard state,
     * keep Telegram connected via Colgram's polymorphic MTProto-WSS/DPI bypass, and remember to
     * auto-recover when the network changes.
     */
    public static void engageBypassFailover(Context ctx, String reason, boolean enableAutoRecover) {
        boolean hadMasque = masqueSession;
        boolean failClosed = false;
        try {
            failClosed = ColgramNetworkPolicy.isFailClosedPrivacyActive();
        } catch (Throwable ignored) {}
        up = false;
        connected = false;
        masqueSession = false;
        rotating = false;
        lastFailure = reason;
        failoverBypassActive = true;
        pendingForegroundWarpRestore = false;
        if (failClosed) {
            failoverNotice = "Kill-Switch: WARP прерван · прямой выход и авто-обход заблокированы настройками приватности";
        } else {
            failoverNotice = buildFailoverStatusMessage(reason);
            try {
                if (ctx != null) {
                    ColgramConfig.setWarpEnabled(ctx, false);
                } else {
                    ColgramConfig.setWarpEnabled(false);
                }
            } catch (Throwable ignored) {}
        }
        if (hadMasque || ColgramWarpMasqueTunnel.isStartingOrReconnecting() || ColgramWarpMasqueTunnel.isUp()) {
            try {
                ColgramWarpMasqueTunnel.cancelPendingStart();
            } catch (Throwable ignored) {}
        }
        if (wireguardSessionStarted && ctx != null) {
            stopWireguardSession(ctx);
        }
        boolean revoked = isVpnPermissionRevokedSafe(ctx);
        boolean externalVpn = hasExternalVpnSafe(ctx) || hasExternalSystemVpnSafe(ctx);
        autoRecoverWanted = shouldAllowAutoRecover(
                enableAutoRecover, reason, externalVpn, revoked);
        if (failClosed) {
            postKillSwitchNotification(ctx, failoverNotice);
            if (ctx != null) {
                try {
                    ColgramProxyManager.notifyProxySettingsChanged();
                } catch (Throwable ignored) {}
            }
            return;
        }
        boolean skipLocalBaseForExternalOrRevoke = isRevokeOrExternalVpnReason(reason) || externalVpn;
        if (skipLocalBaseForExternalOrRevoke) {
            try {
                ColgramProxyManager.clearOwnWarpVpnStopping();
            } catch (Throwable ignored) {}
            if (ctx != null) {
                try {
                    ColgramProxyManager.notifyProxySettingsChanged();
                } catch (Throwable ignored) {}
            }
            return;
        }
        try {
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.startImmediately();
            }
            ColgramDpiBypass.clearConnectionFailureBackoff();
            ColgramDpiBypass.clearTransientCooldowns();
        } catch (Throwable ignored) {}
        if (ctx != null) {
            final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            try {
                ColgramProxyManager.onOverlayTransportChanged(app, ColgramRouteEpoch.snapshot());
                ColgramProxyManager.ensureLocalBaseRoute(app);
                ColgramProxyManager.notifyProxySettingsChanged();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Non-destructive transient bypass used when Android 12-16 restricts starting the WARP
     * VpnService from a background boot context (ForegroundServiceStartNotAllowedException).
     * Engages the local NetPulse V2 route in RAM and arms foreground recovery WITHOUT clearing
     * persisted {@code warp_enabled = true} on disk.
     */
    public static void engageTransientBootBypass(Context ctx) {
        engageTransientBootBypass(ctx, "Запуск WARP в фоне ограничен Android; восстановление при открытии");
    }

    public static void engageTransientBootBypass(Context ctx, String reason) {
        boolean hadMasque = masqueSession;
        boolean failClosed = false;
        try {
            failClosed = ColgramNetworkPolicy.isFailClosedPrivacyActive();
        } catch (Throwable ignored) {}
        up = false;
        connected = false;
        masqueSession = false;
        rotating = false;
        lastFailure = reason;
        failoverBypassActive = true;
        pendingForegroundWarpRestore = true;
        autoRecoverWanted = true;
        failoverNotice = failClosed
                ? "Kill-Switch: WARP ожидает запуска · прямой выход заблокирован настройками приватности"
                : buildFailoverStatusMessage(reason);
        if (hadMasque || ColgramWarpMasqueTunnel.isStartingOrReconnecting() || ColgramWarpMasqueTunnel.isUp()) {
            try {
                ColgramWarpMasqueTunnel.cancelPendingStart();
            } catch (Throwable ignored) {}
        }
        if (failClosed) {
            postKillSwitchNotification(ctx, failoverNotice);
            if (ctx != null) {
                try {
                    ColgramProxyManager.notifyProxySettingsChanged();
                } catch (Throwable ignored) {}
            }
            return;
        }
        try {
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.startImmediately();
            }
            ColgramDpiBypass.clearConnectionFailureBackoff();
            ColgramDpiBypass.clearTransientCooldowns();
        } catch (Throwable ignored) {}
        if (ctx != null) {
            final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            try {
                ColgramProxyManager.onOverlayTransportChanged(app, ColgramRouteEpoch.snapshot());
                ColgramProxyManager.ensureLocalBaseRoute(app);
                ColgramProxyManager.notifyProxySettingsChanged();
            } catch (Throwable ignored) {}
        }
    }

    static void onBackgroundWarpDropped(Context ctx, String reason, boolean enableAutoRecover) {
        try {
            Log.w(TAG, "WARP dropped in background (" + reason + "); engaging zero-crash WSS/DPI bypass failover");
        } catch (Throwable ignored) {}
        engageBypassFailover(ctx, reason, enableAutoRecover);
    }

    /** Reconciles cached WARP tunnel state against live process, VPN permission, and interface state. */
    public static void verifyLiveState(Context ctx) {
        if (masqueSession) {
            ColgramWarpMasqueTunnel.verifyLiveState(ctx, false);
        } else if (up && ctx != null) {
            if (isVpnPermissionRevokedSafe(ctx)) {
                disableStalledTunnel(ctx, "Разрешение Android VPN отозвано");
                return;
            }
            if (hasExternalVpnSafe(ctx)) {
                disableStalledTunnel(ctx, "Активен другой Android VPN");
                return;
            }
        }
        if (ColgramConfig.isWarpEnabled()
                && !isUp()
                && !isReconnecting()
                && !pendingForegroundWarpRestore
                && !ColgramRouteControl.WARP_GATE.isPending()
                && !ColgramWarpMasqueTunnel.isStartingOrReconnecting()
                && !autoRecoverInFlight.get()) {
            try {
                ColgramConfig.setWarpEnabled(false);
                ColgramProxyManager.notifyProxySettingsChanged();
            } catch (Throwable ignored) {}
        }
    }

    /** Verifies live tunnel health and refreshes MASQUE heartbeat when waking from Doze / returning to foreground. */
    public static void onForegroundOrWake(Context ctx) {
        if (masqueSession) {
            if (ctx != null && ColgramWarpMasqueTunnel.isStateUpRaw()) {
                ColgramMasqueVpnService.ping(ctx);
            }
            ColgramWarpMasqueTunnel.verifyLiveStateOnWake(ctx, false);
        } else {
            verifyLiveState(ctx);
        }
        if (ctx != null && pendingForegroundWarpRestore && ColgramUiBridge.isAppInForeground()) {
            onNetworkAvailableForAutoRecovery(ctx);
        }
    }

    /** Attempts silent background WARP recovery on a new network if previous attempt failed over to bypass. */
    public static void onNetworkAvailableForAutoRecovery(Context ctx) {
        if (ctx == null) return;
        final long now = safeElapsedMs();
        if (!shouldAttemptAutoRecovery(autoRecoverWanted || pendingForegroundWarpRestore, isUp(),
                ColgramUiBridge.isAppInForeground(), lastAutoRecoverAttemptAtMs, now)) {
            return;
        }
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        if (isVpnPermissionRevokedSafe(app)
                || hasExternalVpnSafe(app)
                || hasExternalSystemVpnSafe(app)) {
            autoRecoverWanted = false;
            pendingForegroundWarpRestore = false;
            return;
        }
        if (!autoRecoverInFlight.compareAndSet(false, true)) return;
        lastAutoRecoverAttemptAtMs = now;
        final long epoch = ColgramRouteEpoch.snapshot();
        Thread t = new Thread(() -> {
            try {
                if (!ColgramRouteEpoch.isCurrent(epoch)
                        || !(autoRecoverWanted || pendingForegroundWarpRestore)
                        || isUp()) {
                    return;
                }
                if (isVpnPermissionRevokedSafe(app)
                        || hasExternalVpnSafe(app)
                        || hasExternalSystemVpnSafe(app)) {
                    autoRecoverWanted = false;
                    return;
                }
                Log.i(TAG, "network changed; attempting silent WARP auto-recovery after bypass failover");
                bringUp(app, epoch);
                if (isUp() && ColgramRouteEpoch.isCurrent(epoch)) {
                    ColgramConfig.setWarpEnabled(true);
                    ColgramProxyManager.notifyProxySettingsChanged();
                    Log.i(TAG, "WARP auto-recovery succeeded on new network");
                }
            } catch (Throwable failed) {
                Log.w(TAG, "WARP auto-recovery deferred (staying on WSS/DPI bypass): " + failed.getMessage());
                engageBypassFailover(app, failed.getMessage(),
                        !isRevokeOrExternalVpnReason(failed.getMessage()));
            } finally {
                autoRecoverInFlight.set(false);
            }
        }, "colgram-warp-autorecover");
        t.setDaemon(true);
        t.start();
    }

    /** Reflectively resolved backend class, or null when the artifact is missing. */
    public static boolean isBackendAvailable() {
        // Whether a transport exists at all. It must not START one.
        //
        // This used to answer the question with ColgramMasqueNative.isAvailable(), which calls
        // System.loadLibrary - so asking it from the UI process loaded a second Go runtime into the
        // process that also holds libbox. Two of them decide whether each other's heap is valid, and
        // the first allocation by the engine afterwards is the one that dies:
        //
        //   fatal error: addspecial on invalid pointer
        //   runtime.setprofilebucket -> runtime.mProf_Malloc -> runtime.slicebytetostring
        //   main.decodeString  libbox/seq_android.go:58
        //   proxylibbox__CheckConfig
        //
        // which is the crash the report called "everything crashes when WARP starts": the toggle was
        // asked a question and the answer cost the process. The manifest comment above
        // ColgramMasqueVpnService already says the client lives in :colgram_masque for exactly this
        // reason, and the gate was undoing it.
        //
        // isAvailableForProbe() answers without loading. Where a start really is wanted, the caller
        // is the service in the other process, which is where the library belongs.
        try {
            if (ColgramConfig.isNetPulseMobileV2Enabled()) {
                return true;
            }
        } catch (Throwable ignored) {}
        if (ColgramMasqueNative.isAvailableForProbe()) {
            return true;
        }
        try {
            Class.forName("com.wireguard.android.backend.GoBackend");
            Class.forName("com.wireguard.config.Config");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The WARP profile, in the shape the one remaining engine accepts.
     *
     * An endpoint rather than an outbound, because the WireGuard outbound was removed in
     * sing-box 1.13.0 - the engine states that itself, by name, when given one - and an address
     * list the endpoint carries itself, because the direct outbound's destination override was
     * removed at the same time. Both were measured, not read: each one was accepted only after
     * the engine named the field it refused.
     */
    private static String warpProfile() throws Exception {
        String priv = ColgramWarp.getPrivateKey();
        if (priv == null) throw new Exception("нет ключа WARP");
        String addresses = ColgramWarp.interfaceAddresses();
        if (addresses == null || addresses.trim().isEmpty()) {
            throw new Exception("нет адреса WARP");
        }
        // A relay, when one is configured, REPLACES Cloudflare's ingress rather than sitting in
        // front of it. The settings row already says "через релей" for a configured relay, so a
        // profile that quietly dialled Cloudflare anyway would be the app disagreeing with its own
        // UI - and the user would have no way to tell which one was true.
        //
        // The address and the key are decided together, from hasUsableRelay(), and never
        // separately. Asking hasRelay() for the address while asking hasUsableRelay() for the key
        // produces exactly the broken combination: the relay's address carrying Cloudflare's peer
        // key, which the relay rejects, and which reads from the outside as a relay that simply
        // does not work. Measured on the device as a profile that named the relay and did not
        // carry its key.
        boolean viaRelay = ColgramWarp.hasUsableRelay();
        // A LITERAL address for the endpoint, never the name. This is the fix for the fault that had
        // every run in this project reporting zero handshakes with a healthy tunnel: a WireGuard
        // endpoint whose peer's address is a hostname does not send its first initiation at all.
        // Measured on the device against a live tunnel and a peer that answers a real handshake -
        // the shipped shape sent nothing, a keepalive alone sent nothing, and a keepalive with a
        // literal address sent a real 148-byte initiation, twice.
        //
        // The name is kept as the fallback, not as the primary: if the resolution has not happened
        // yet, a profile carrying the name is exactly the shape that does not work, and saying so in
        // the log beats a tunnel that looks fine and carries nothing.
        String host = viaRelay ? ColgramWarp.relayAddress() : resolvedEndpointAddress();
        if (host == null || host.trim().isEmpty()) {
            throw new Exception("нет адреса сервера WARP");
        }
        int port = viaRelay ? ColgramWarp.relayPort() : ColgramWarp.currentEndpointPort();
        String[] parts = addresses.split(",");
        return ColgramWarpProfileBuilder.build(priv, parts[0].trim(),
                parts.length > 1 ? parts[1].trim() : null,
                ColgramWarp.reservedHex(), host, port, null,
                viaRelay ? ColgramWarp.relayPublicKey() : null,
                viaRelay ? ColgramWarp.relayPresharedKey() : null);
    }

    /** The same profile on the next advertised port, for rotation. */
    private static String nextProfile() {
        // The sing-box profile is no longer what carries WARP - libwg-go does, through the session this
        // class brings up. It is still built, because the settings row and the watchdog describe the
        // tunnel through it and a null here would read as a configuration failure, but nothing starts
        // it: the VPN slot is single-occupancy and the session owns it.
        try {
            String priv = ColgramWarp.getPrivateKey();
            String addresses = ColgramWarp.interfaceAddresses();
            if (priv == null || addresses == null || addresses.trim().isEmpty()) return null;
            String[] parts = addresses.split(",");
            // A relay has one fixed port, so rotating Cloudflare's ports through it would only
            // produce profiles that cannot connect. The relay path is left alone.
            boolean viaRelay = ColgramWarp.hasUsableRelay();
            // CG41: Advance KEY_ENDPOINT_INDEX exactly ONCE per rotation step, then read the aligned
            // (address, port) pair without double-incrementing.
            if (!viaRelay) {
                ColgramWarp.advanceEndpointIndex();
            }
            return ColgramWarpProfileBuilder.build(priv, parts[0].trim(),
                    parts.length > 1 ? parts[1].trim() : null,
                    ColgramWarp.reservedHex(),
                    viaRelay ? ColgramWarp.relayAddress() : ColgramWarp.currentEndpointAddress(),
                    viaRelay ? ColgramWarp.relayPort() : ColgramWarp.currentEndpointPort(), null,
                    viaRelay ? ColgramWarp.relayPublicKey() : null,
                    viaRelay ? ColgramWarp.relayPresharedKey() : null);
        } catch (Throwable t) {
            Log.w(TAG, "cannot build the next WARP profile: " + t.getMessage());
            return null;
        }
    }

    private static synchronized Object backend(Context ctx) throws Exception {
        if (backend != null) return backend;
        Class<?> goCls = Class.forName("com.wireguard.android.backend.GoBackend");
        backend = goCls.getConstructor(Context.class).newInstance(ctx.getApplicationContext());
        return backend;
    }

    /**
     * Load libwg-go.so and make it EXECUTE before anything touches libbox.so.
     *
     * <p>This is the whole fix, and it is one ordering constraint rather than a workaround. Both
     * libraries are already in the same APK - libbox.so, libwg-go.so, libwg.so and libwg-quick.so for
     * four ABIs - so nothing about packaging was ever the obstacle.
     *
     * <p>Measured on the device, in three separate runs because a segfault takes the process with it.
     * With libbox.so first and a live tunnel up, the first native call into libwg-go.so -
 * getVersion() returning wgVersion() - killed the process with signal 11, which is the collision the
     * comment above this class has described all along. With libwg-go.so first and a real call made
     * through it, libbox.so then started, tun0 came up, and a second call into libwg-go.so still
     * worked. So the collision is one-sided and it is about INITIALISATION ORDER: whichever Go
     * runtime sets up its thread-local and TLS state first owns it, and the second one faults trying
     * to set it up again.
     *
     * <p>getVersion() is used deliberately rather than System.loadLibrary, because a load only maps
     * the library and a call is what proves the runtime actually initialises and runs. A version string
     * is the cheapest call in the whole surface - no VPN, no tun fd, no configuration - and it is
     * exactly the one that used to segfault, so it is the one worth having succeed here.
     *
     * <p>It is safe to call more than once: the first call is the one that faults or succeeds, and
     * after a success the runtime is already initialised. Failing is not fatal either - it is logged
     * and the class-load path is left to try the constructor as before, because a version call that
     * cannot happen should not by itself stop the tunnel from being attempted.
     */
    private static void preloadWireguardGo(Context ctx) {
        if (wireguardGoReady) return;
        try {
            Class<?> backendClass = Class.forName("com.wireguard.android.backend.GoBackend");
            Object instance = backendClass.getConstructor(Context.class)
                    .newInstance(ctx.getApplicationContext());
            Object version = backendClass.getMethod("getVersion").invoke(instance);
            wireguardGoReady = true;
            Log.i(TAG, "libwg-go.so was executed before libbox.so; wireguard-go " + version);
        } catch (Throwable t) {
            // A Go runtime that could not run is a fact worth having, and not a reason to refuse the
            // tunnel: the constructor path is still tried below, and a failure there is reported on
            // its own terms.
            Log.w(TAG, "could not run libwg-go.so first: " + t.getClass().getSimpleName());
        }
    }

    /**
     * This device's WARP configuration in the wg-quick text the Go backend parses.
     *
     * <p>Built from the same registration everything else reads - the interface addresses, the three
     * reserved bytes Cloudflare assigns, the private key this device registered, and the peer - so
     * there is one identity and one source of truth for it. A relay replaces the peer address and
     * port and the peer's own public and preshared keys, because a relay owns the handshake itself:
     * pinning Cloudflare's peer key at a relay that does not hold it produces a profile that names
     * the relay and can never complete.
     *
     * <p>The endpoint address is a LITERAL. A name here is the same defect the sing-box profile had -
     * a peer address that has to resolve before it can be dialled - and in this backend there is no
     * field to give it a resolver either, so a name would simply never send. The address is pinned,
     * and the pin is rotated by nextEndpointAddress() rather than being permanent, because
     * Cloudflare's addresses are anycast and move.
     */
    /**
     * Adaptive WireGuard keepalive interval (seconds):
     * - 25s when screen is interactive & cool or when an active call/transfer is running
     * - 180s when screen is on under background/thermal throttling with no active call/transfer
     * - 0 (disabled) when screen is off with no active call/transfer so pocketed devices sleep cold
     */
    static int computeAdaptiveKeepaliveSec(boolean screenInteractive,
                                           boolean throttleBackgroundWork,
                                           boolean hasActiveCallOrTransfer) {
        if (hasActiveCallOrTransfer) {
            return ACTIVE_KEEPALIVE_SEC;
        }
        if (!screenInteractive) {
            return 0;
        }
        if (throttleBackgroundWork) {
            return BACKGROUND_IDLE_KEEPALIVE_SEC;
        }
        return ACTIVE_KEEPALIVE_SEC;
    }

    /** Adaptive WireGuard counter poll interval: stretches 15s -> 180s when idle/screen-off/warm. */
    static long computeCounterPollIntervalMs(boolean screenInteractive,
                                             boolean throttleBackgroundWork,
                                             boolean warmOrHotThermal,
                                             boolean recentTraffic) {
        if (!recentTraffic && (!screenInteractive || throttleBackgroundWork || warmOrHotThermal)) {
            return WG_HEALTH_POLL_IDLE_WARM_MS;
        }
        return WG_HEALTH_POLL_ACTIVE_MS;
    }

    private static boolean hasActiveCallOrRecentTransfer(Context ctx) {
        if (ColgramDpiBypass.hasRecentRxWithin(15_000L)) {
            return true;
        }
        long lastWg = lastWireguardTrafficAtMs;
        if (lastWg > 0L) {
            long now = safeElapsedMs();
            if (now >= lastWg && (now - lastWg) < 15_000L) {
                return true;
            }
        }
        if (ctx != null) {
            try {
                android.media.AudioManager am = (android.media.AudioManager)
                        ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    int mode = am.getMode();
                    if (mode == android.media.AudioManager.MODE_IN_COMMUNICATION
                            || mode == android.media.AudioManager.MODE_IN_CALL) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    static int resolveAdaptiveKeepaliveSec(Context ctx) {
        boolean screenOn = ctx == null || ColgramPowerGuard.isScreenInteractive(ctx);
        boolean throttleNet = ctx != null && ColgramOptimizer.shouldThrottleBackgroundNetwork(ctx);
        boolean active = hasActiveCallOrRecentTransfer(ctx);
        return computeAdaptiveKeepaliveSec(screenOn, throttleNet, active);
    }

    private static String wireguardQuickConfig() throws Exception {
        String privateKey = ColgramWarp.getPrivateKey();
        if (privateKey == null || privateKey.trim().isEmpty()) {
            throw new Exception("нет ключа WARP");
        }
        String addresses = ColgramWarp.interfaceAddresses();
        if (addresses == null || addresses.trim().isEmpty()) {
            throw new Exception("нет адреса WARP");
        }
        String host = ColgramWarp.hasUsableRelay()
                ? ColgramWarp.relayAddress()
                : resolvedEndpointAddress();
        if (host == null || host.trim().isEmpty()) {
            throw new Exception("нет адреса сервера WARP");
        }
        int port = ColgramWarp.hasUsableRelay()
                ? ColgramWarp.relayPort()
                : ColgramWarp.currentEndpointPort();
        String peerKey = ColgramWarp.hasUsableRelay()
                ? ColgramWarp.relayPublicKey()
                : ColgramWarp.WARP_PEER_PUBLIC_KEY;

        StringBuilder sb = new StringBuilder();
        sb.append("[Interface]\n");
        sb.append("PrivateKey = ").append(privateKey.trim()).append('\n');
        for (String address : addresses.split(",")) {
            String trimmed = address.trim();
            if (trimmed.isEmpty()) continue;
            sb.append("Address = ").append(trimmed)
                    .append(trimmed.indexOf(':') >= 0 ? "/128" : "/32").append('\n');
        }
        sb.append("MTU = 1280\n");
        sb.append("DNS = 1.1.1.1\n");

        sb.append("\n[Peer]\n");
        sb.append("PublicKey = ").append(peerKey).append('\n');
        sb.append("Endpoint = ").append(host.trim()).append(':').append(port).append('\n');
        sb.append("AllowedIPs = 0.0.0.0/0, ::/0\n");
        // Cloudflare's three reserved bytes are NOT a preshared key and do not go in one. This fork
        // carries them as its own UAPI line, set through GoBackend.setClientReserved and prepended to
        // the userspace configuration - so putting them in PresharedKey would have produced a key the
        // peer rejects, and the tunnel would fail in a way that looks like a wrong identity.
        String relayPsk = ColgramWarp.relayPresharedKey();
        if (relayPsk != null && !relayPsk.trim().isEmpty()) {
            sb.append("PresharedKey = ").append(relayPsk.trim()).append('\n');
        }
        int keepaliveSec = resolveAdaptiveKeepaliveSec(lastWireguardContext);
        if (keepaliveSec == ACTIVE_KEEPALIVE_SEC) {
            sb.append("PersistentKeepalive = 25\n");
        } else {
            sb.append("PersistentKeepalive = ").append(keepaliveSec).append('\n');
        }
        return sb.toString();
    }

    /**
     * The address the endpoint peer should be given: a literal when one is known, the name if not.
     *
     * <p>Falling back to the name is deliberate and loud rather than silent. The failure it produces
     * is the documented one - a tunnel that comes up and sends nothing - and it is logged at the point
     * of the decision, so the log says which shape the profile went out with instead of leaving it
     * to be inferred from a peer that never answered.
     */
    private static String resolvedEndpointAddress() {
        String name = ColgramWarp.endpointHost();
        // Always return a numeric Cloudflare IP literal (never the hostname "engage.cloudflareclient.com").
        String literal = ColgramWarp.currentEndpointAddress();
        if (literal != null && !literal.trim().isEmpty()) {
            String trimmed = literal.trim();
            if (ColgramDohResolver.isIpLiteral(trimmed)) {
                return trimmed;
            }
        }
        try {
            java.net.InetAddress doh = ColgramDohResolver.resolveOrNull(name);
            if (doh != null) {
                String ip = doh.getHostAddress();
                if (ColgramWarp.isPlausibleCloudflareWarpIp(ip)) {
                    return ip;
                }
            }
        } catch (Throwable ignored) {}
        if (!ColgramNetworkPolicy.mustForbidSystemDns() && name != null && !name.trim().isEmpty()) {
            try {
                java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(name.trim());
                if (addrs != null) {
                    for (java.net.InetAddress addr : addrs) {
                        if (addr != null && ColgramWarp.isPlausibleCloudflareWarpIp(addr.getHostAddress())) {
                            return addr.getHostAddress();
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        Log.w(TAG, "no numeric IP literal resolved for WARP endpoint: " + name);
        return (literal != null && ColgramDohResolver.isIpLiteral(literal.trim())) ? literal.trim() : "";
    }

    /** True only when the platform resolver resolves {@code name} to a genuine Cloudflare WARP IP. */
    static boolean systemResolvesToCloudflare(String name) {
        if (name == null || name.trim().isEmpty()) return false;
        String trimmed = name.trim();
        if (trimmed.indexOf(':') < 0 && trimmed.split("\\.").length == 4) {
            return ColgramWarp.isPlausibleCloudflareWarpIp(trimmed);
        }
        if (ColgramNetworkPolicy.mustForbidSystemDns()) {
            return false;
        }
        try {
            java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(trimmed);
            if (addrs == null || addrs.length == 0) return false;
            for (java.net.InetAddress addr : addrs) {
                if (addr != null && ColgramWarp.isPlausibleCloudflareWarpIp(addr.getHostAddress())) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object ensureTunnel() throws Exception {
        if (tunnel != null) return tunnel;
        Class<?> tunnelCls = Class.forName("com.wireguard.android.backend.Tunnel");
        final Class<?> stateCls = Class.forName("com.wireguard.android.backend.Tunnel$State");
        tunnel = Proxy.newProxyInstance(tunnelCls.getClassLoader(), new Class<?>[]{tunnelCls},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getName".equals(name)) return "ColgramWarp";
                    if ("onStateChange".equals(name)) {
                        // State callbacks arrive on backend threads; just mirror them.
                        if (args != null && args.length == 1 && args[0] != null) {
                            Log.i(TAG, "backend state -> " + args[0]);
                        }
                        return null;
                    }
                    return defaultFor(method);
                });
        return tunnel;
    }

    private static Object defaultFor(Method m) {
        Class<?> r = m.getReturnType();
        if (r == boolean.class) return false;
        if (r == int.class) return 0;
        if (r == long.class) return 0L;
        return null;
    }

    /**
     * Bring the WARP tunnel up.
     *
     * The caller MUST have completed the Android {@code VpnService} consent flow first — Android
     * shows the consent dialog there, and the backend refuses to start otherwise.
     *
     * @throws IllegalStateException when the user declined the VPN dialog
     * @throws Exception for missing registration, missing backend or backend errors
     */
    public static void bringUp(Context ctx) throws Exception {
        bringUp(ctx, ColgramRouteEpoch.snapshot(), false);
    }

    public static void bringUp(Context ctx, long routeEpoch) throws Exception {
        bringUp(ctx, routeEpoch, false);
    }

    public static void bringUp(Context ctx, long routeEpoch, boolean explicitUserStart) throws Exception {
        if (!ColgramRouteEpoch.isCurrent(routeEpoch)) throw new InterruptedException("Запуск WARP отменён");
        if (!explicitUserStart && isVpnPermissionRevokedSafe(ctx)) {
            autoRecoverWanted = false;
            throw new IllegalStateException("Разрешение Android VPN отозвано");
        }
        if (hasExternalVpnSafe(ctx)) {
            autoRecoverWanted = false;
            throw new IllegalStateException("Активен другой Android VPN");
        }
        // MASQUE first, and it is not a preference. Every WireGuard edge address is silent on this
        // network - 162.159.192.1 and 162.159.198.2 on 443, 500, 4500, 4443, 8443 and 8095 answer
        // no initiation at all - while the same 162.159.198.2 answers a QUIC Initial with a Retry in
        // about 100 ms. So the protocol that reaches the edge here is MASQUE, and the transport
        // below is used only when the native client is genuinely unavailable.
        if (ColgramWarpMasqueTunnel.isAvailable(ctx)) {
            masqueSession = true;
            ColgramWarpMasqueTunnel.bringUp(ctx, routeEpoch, explicitUserStart);
            up = ColgramWarpMasqueTunnel.isUp();
            connected = up;
            if (!up) throw new IllegalStateException(ColgramWarpMasqueTunnel.failure());
            lastFailure = null;
            failoverBypassActive = false;
            autoRecoverWanted = false;
            pendingForegroundWarpRestore = false;
            failoverNotice = null;
            ColgramProxyManager.onOverlayTransportChanged(ctx, routeEpoch);
            Log.i(TAG, "WARP up over MASQUE, verdict " + ColgramWarpMasqueTunnel.trace());
            return;
        }
        masqueSession = false;
        if (explicitUserStart) {
            clearWireguardRevokedBestEffort();
        }
        bringUpWireGuard(ctx);
        if (up && explicitUserStart && !hasExternalVpnSafe(ctx)) {
            ColgramWarpMasqueTunnel.setRevokedMarker(ctx, false);
        }
    }

    private static void clearWireguardRevokedBestEffort() {
        try {
            Class<?> goCls = Class.forName("com.wireguard.android.backend.GoBackend");
            goCls.getMethod("clearRevoked").invoke(null);
        } catch (Throwable ignored) {}
    }

    /** Returns true when this process runs on 32-bit ARM ({@code armeabi-v7a} / {@code armeabi}). */
    static boolean isProcess32BitArm() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23 && android.os.Process.is64Bit()) {
                return false;
            }
        } catch (Throwable ignored) {}
        try {
            String arch = System.getProperty("os.arch", "");
            if (arch != null) {
                String low = arch.toLowerCase(java.util.Locale.US);
                if (low.contains("64")) return false;
                if (low.contains("arm")) return true;
            }
        } catch (Throwable ignored) {}
        try {
            String[] abis = android.os.Build.SUPPORTED_ABIS;
            if (abis != null && abis.length > 0 && abis[0] != null) {
                return abis[0].toLowerCase(java.util.Locale.US).startsWith("armeabi");
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Checks whether {@code libbox.so} is already mapped into this process without loading
     * {@code Libbox} (whose static initializer would load {@code libbox.so}).
     */
    static boolean isLibboxLoadedInCurrentProcess() {
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains("libbox.so")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> vpnCls = Class.forName("org.colgram.singbox.ColgramVpnService");
            Object live = vpnCls.getMethod("isAnyLiveOrStopping").invoke(null);
            if (Boolean.TRUE.equals(live)) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Pure collision guard: never load {@code libwg-go.so} after {@code libbox.so} in the same process. */
    static boolean shouldBlockWireguardForLibboxCollision(boolean wireguardAlreadyReady,
                                                          boolean libboxLoaded,
                                                          boolean arm32Process) {
        if (wireguardAlreadyReady || !libboxLoaded) {
            return false;
        }
        // On 32-bit armeabi-v7a (and any ABI where libbox initialized its Go runtime first),
        // loading libwg-go.so second in the same address space causes SIGSEGV.
        return arm32Process || libboxLoaded;
    }

    /**
     * The original WireGuard path, kept as the fallback.
     *
     * It is unreachable on this network - measured, not assumed - so it is not removed: a device on
     a network where WireGuard does answer would otherwise lose WARP entirely, and this code was
     written against a real peer and a real session.
     */
    private static void bringUpWireGuard(Context ctx) throws Exception {
        // The instrumentation builds the WireGuard session on its own, so the pieces that bringUp
        // uses are reachable from a test without bringUp dragging the whole engine profile up with
        // it. They are public for that reason and are not called from anywhere in the app.
        // A verdict from a previous attempt must never be shown against a fresh one.
        lastFailure = null;
        boolean arm32 = isProcess32BitArm();
        if (shouldBlockWireguardForLibboxCollision(wireguardGoReady, isLibboxLoadedInCurrentProcess(), arm32)) {
            String msg = "WireGuard недоступен после запуска VPN sing-box (активен авто-обход)";
            lastFailure = msg;
            Log.w(TAG, "blocking WireGuard fallback (arm32=" + arm32
                    + ") because libbox.so is already loaded in main process; failing over cleanly");
            throw new IllegalStateException(msg);
        }
        if (!ColgramWarp.isRegistered()) throw new Exception("WARP не зарегистрирован");
        // The embedded WireGuard backend is executed BEFORE the engine is started, and that ordering
        // is the whole reason it can be used at all. libwg-go.so and libbox.so are each a complete
        // cgo Go runtime, and the original note here said the two simply do not coexist - which was
        // measured, but only in ONE order. The other order works. With libbox.so first and a live
        // tunnel, the first native call into libwg-go.so killed the process with signal 11 in about a
        // second, with no Java exception and no stack. With libwg-go.so executed first, libbox.so
        // started normally, tun0 came up, and a second call into libwg-go.so still worked: the
        // collision is one-sided and it is about which runtime initialises its thread-local and TLS
        // state first. So the second runtime is not gone - it was being initialised second.
        preloadWireguardGo(ctx);
        String profile = warpProfile();
        // The engine is NOT started while WARP is on, and that is forced rather than chosen.
        // GoBackend builds its own VpnService.Builder and calls establish() itself - it never
        // accepts a descriptor from the engine - and a device has exactly one VPN slot. Measured with
        // the engine first: it took the slot, tun0 came up, GoBackend then called establish(), and the
        // process died with signal 11. The reverse order is the one that was measured working: the
        // Go backend holds the slot, the tunnel comes up, and a real WireGuard initiation leaves the
        // device - which is why the carriage run was made with the engine absent.
        //
        // So a profile is still built and still logged, because it is what the watchdog and the
        // settings row describe, but nothing starts it here. The subscription tunnel is brought up
        // separately, and never at the same time as WARP.
        ColgramWarpServiceBridge.stop(ctx);

        // WARP's own WireGuard session, carried by libwg-go rather than by the sing-box endpoint. The
        // endpoint in this build creates a handshake and never puts it on the wire - measured with a
        // live tunnel carrying thousands of packets, a peer that answers a real 148-byte initiation,
        // routing correct in all three shapes tried, and keys taken from the peer itself. There is no
        // log channel to say why (writeLog is absent from PlatformInterface, a trace profile produces
        // nothing, the crash report is 0 bytes, the binding exposes no status API), so the path that
        // can be measured is used instead of the path that cannot.
        //
        // The same method the rotation calls, so there is one place that builds a session and one
        // place that can be wrong. A second copy here would drift from it, and a rotation that works
        // while a first start does not is the hardest kind of fault to find.
        String sessionState = startWireguardSession(ctx);
        Log.i(TAG, "wireguard-go session " + sessionState + " on " + resolvedEndpointAddress());

        activeProfile = profile;
        up = true;
        connected = false;
        ColgramProxyManager.onOverlayTransportChanged(ctx, ColgramRouteEpoch.snapshot());
        startEndpointWatchdog(ctx);
        // The address the profile actually carries, not the name it resolved from: a log that says
        // "engage.cloudflareclient.com" while the profile holds 162.159.192.1 is a log that cannot
        // tell a reader which route was judged.
        Log.i(TAG, "WARP tunnel up on " + resolvedEndpointAddress()
                + ":" + ColgramWarp.currentEndpointPort());
    }

    /** Immediate force-stop alias for UI cancellation and recovery flows. */
    public static void stop(Context ctx) {
        bringDown(ctx);
    }

    public static void bringDown(Context ctx) {
        final boolean hadOverlay = up || connected || masqueSession || activeProfile != null
                || ColgramWarpMasqueTunnel.isUp() || ColgramWarpMasqueTunnel.isStartingOrReconnecting();
        final long bringDownEpoch = ColgramRouteEpoch.snapshot();
        up = false;
        connected = false;
        masqueSession = false;
        rotating = false;
        failoverBypassActive = false;
        autoRecoverWanted = false;
        pendingForegroundWarpRestore = false;
        failoverNotice = null;
        // Single clean MASQUE teardown: marks own WARP stopping, un-suspends MasqueH2Engine,
        // clears device_wide pref, and dispatches ACTION_STOP at most once.
        ColgramWarpMasqueTunnel.bringDown(ctx);
        // The session is taken down FIRST, and through the same runtime that brought it up. This used
        // to stop the sing-box profile and never touch the WireGuard backend, on the belief that
        // loading libwg-go.so beside libbox.so segfaults the process. That belief was half right: the
        // collision is real but it is about ORDER, measured both ways, and libwg-go is already
        // running by the time this is called. Without this the toggle leaves the tunnel up - a user who
        // turns WARP off would keep sending traffic through it, and nothing would say so.
        stopWireguardSession(ctx);
        // The engine profile is stopped too, because bringUp explicitly released the slot for WARP and
        // this is the other end of that same release. Harmless if it was never started.
        try {
            ColgramWarpServiceBridge.stop(ctx);
        } catch (Throwable ignored) {}
        try {
            Log.i(TAG, "WARP tunnel down, and the VPN slot is free again");
        } catch (Throwable ignored) {}
        activeProfile = null;
        if ((hadOverlay || !ColgramConfig.isWarpEnabled()) && !ColgramProxyManager.isProxySelectionPending()) {
            try {
                ColgramProxyManager.onOverlayTransportChanged(ctx, bringDownEpoch);
            } catch (Throwable ignored) {}
        }
    }

    /** Take the WireGuard session down, and say why if it will not. */
    private static void stopWireguardSession(Context ctx) {
        // Only a session that was actually started may be stopped, and saying so costs one flag.
        //
        // This reached for the WireGuard backend on every teardown, including the ones where WARP came
        // up over MASQUE and never touched it. Loading it means Class.forName on com.wireguard.android
        // .backend.GoBackend, whose constructor executes libwg-go.so - a second cgo Go runtime, in a
        // process that already has this client's own runtime running the tunnel. Two Go runtimes in
        // one process collide over their thread-local and TLS bookkeeping, and the crash lands in the
        // scheduler rather than in anything that names a cause:
        //
        //   ColgramWarpMasque: warp=on via ORD from 104.28.227.110
        //   ColgramWarpTunnel: WARP tunnel down, and the VPN slot is free again
        //   ColgramWarpMasque: bringing up: bind=10.0.2.15 edge=default
        //   Zygote: Process 13350 exited due to signal 11 (Segmentation fault)
        //
        // So the backend is never constructed when nothing started a session through it, and a
        // library is never loaded by a teardown that has no business loading one.
        if (!wireguardSessionStarted) {
            return;
        }
        try {
            Object goBackend = backend(ctx);
            Class<?> stateClass = Class.forName("com.wireguard.android.backend.Tunnel$State");
            goBackend.getClass()
                    .getMethod("setState", Class.forName("com.wireguard.android.backend.Tunnel"),
                            stateClass, Class.forName("com.wireguard.config.Config"))
                    .invoke(goBackend, ensureTunnel(), stateState(stateClass, "DOWN"), null);
            connected = false;
            wireguardSessionStarted = false;
        } catch (Throwable t) {
            // Reported rather than swallowed: a tunnel that will not come down is a tunnel the user
            // believes they turned off, and that is exactly the kind of state this class has spent
            // the whole project refusing to leave ambiguous.
            Log.w(TAG, "the WireGuard session did not go down cleanly: "
                    + t.getClass().getSimpleName());
        }
    }

    /**
     * Is the live WireGuard session carrying bytes?
     *
     * <p>Read from the Go backend's own statistics rather than from a probe outside the tunnel, and
     * held between two samples so the answer is MOVEMENT rather than a non-zero total. A tunnel that
     * came up once and has been idle since still reports a non-zero byte count forever, and a test
     * that only checks for non-zero would call a dead tunnel healthy on the strength of the handshake
     * that set it up - which is the same "nothing moved, so it looks fine" shape this class has spent
     * the whole project refusing to accept.
     *
     * <p>The first sample has nothing to compare against, so it is recorded and the answer is false:
     * a watchdog that declared success before it had evidence would break out of its loop on the
     * first tick and never rotate at all.
     */
    /**
     * Evaluates a WireGuard byte-counter sample: returns true only when inbound RX genuinely advanced.
     */
    static boolean hasWireguardRxMovement(long prevRx, long currentRx) {
        return prevRx >= 0L && currentRx > prevRx;
    }

    /**
     * Evaluates whether a connected WireGuard session has entered a TX-only blackout
     * (outbound traffic advancing while inbound peer replies stay completely frozen).
     */
    static boolean isWireguardBlackoutSample(long prevRx, long prevTx, long currentRx, long currentTx) {
        if (prevRx < 0L || prevTx < 0L) return false;
        long rxDelta = Math.max(0L, currentRx - prevRx);
        long txDelta = Math.max(0L, currentTx - prevTx);
        return rxDelta == 0L && txDelta >= MIN_HANDSHAKE_TX_BYTES;
    }

    private static long[] readWireguardCounters(Context ctx) {
        try {
            Context targetCtx = ctx != null ? ctx
                    : (lastWireguardContext != null ? lastWireguardContext : ColgramPythonEngine.appContext());
            Object goBackend = backend(targetCtx);
            Object stats = goBackend.getClass()
                    .getMethod("getStatistics", Class.forName("com.wireguard.android.backend.Tunnel"))
                    .invoke(goBackend, ensureTunnel());
            // totalRx() and totalTx(), not getRxBytes()/getTxBytes(): a first draft used the getter
            // names, every call threw NoSuchMethodException, and the catch turned that into a quiet
            // "no evidence" - so the watchdog would have rotated on schedule and looked deliberate
            // while never having asked the session anything at all.
            long rx = ((Number) stats.getClass().getMethod("totalRx").invoke(stats)).longValue();
            long tx = ((Number) stats.getClass().getMethod("totalTx").invoke(stats)).longValue();
            return new long[]{rx, tx};
        } catch (Throwable t) {
            // No statistics means no evidence, and no evidence is not health. The rotation below is
            // the safe answer here: a session that cannot be asked is one whose liveness is unknown.
            Log.i(TAG, "the session would not report statistics: "
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    private static boolean sessionCarryingTraffic(Context ctx) {
        long[] counters = readWireguardCounters(ctx);
        if (counters == null) return false;
        long rx = counters[0];
        long tx = counters[1];
        long total = rx + tx;
        boolean moved = hasWireguardRxMovement(lastSessionRx, rx);
        lastSessionRx = rx;
        lastSessionTx = tx;
        lastSessionBytes = total;
        return moved;
    }

    /** Bring the session up again on the next address and port the rotation chose. */
    private static void restartWireguardSession(Context ctx) {
        try {
            String state = startWireguardSession(ctx);
            Log.i(TAG, "WARP rotated; the session is " + state + " on " + resolvedEndpointAddress()
                    + ":" + ColgramWarp.currentEndpointPort());
        } catch (Throwable t) {
            Throwable cause = t.getCause() == null ? t : t.getCause();
            Log.w(TAG, "the rotated session did not come up: "
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    public static void cancelPendingStart() {
        up = false;
        connected = false;
        ColgramWarpMasqueTunnel.cancelPendingStart();
    }

    public static boolean isUp() {
        return masqueSession ? ColgramWarpMasqueTunnel.isUp() : up;
    }

    /** Raw non-recursive WireGuard session-up flag (avoids recursion with MASQUE live checks). */
    static boolean isWireguardUpRaw() {
        return !masqueSession && up;
    }

    public static boolean isStartingOrUp() {
        return isUp() || ColgramWarpMasqueTunnel.isStartingOrUp();
    }

    public static boolean isReconnecting() {
        return masqueSession && ColgramWarpMasqueTunnel.isReconnecting();
    }

    /** True only after the embedded backend reports actual bytes from the WARP peer. */
    public static boolean isConnected() {
        return isUp() && (masqueSession || connected);
    }

    /**
     * Why the last attempt to bring WARP up failed, or null when there is nothing to report.
     *
     * The toggle used to sit on "подключается" for a full minute while a filtered route could
     * never answer, and then quietly switch itself off. This is what the settings row and the
     * proxy screen show instead, so the failure is named at the moment it happens.
     */
    public static String transportDescription() {
        return masqueSession ? "MASQUE · TLS" : "WireGuard · UDP";
    }

    public static String lastFailureReason() {
        if (masqueSession && ColgramWarpMasqueTunnel.failure() != null) return ColgramWarpMasqueTunnel.failure();
        return lastFailure;
    }

    public static void clearFailure() {
        lastFailure = null;
        failoverBypassActive = false;
        autoRecoverWanted = false;
        pendingForegroundWarpRestore = false;
        failoverNotice = null;
    }

    /**
     * Watch the receive counter: an endpoint whose handshake never lands gets rotated off.
     *
     * A DPI that silently drops UDP leaves the tunnel "UP" forever with zero traffic — the
     * rotator is what separates a working route from a lit toggle that carries nothing.
     */
    private static void startEndpointWatchdog(Context ctx) {
        if (rotating) return;
        rotating = true;
        Thread w = new Thread(() -> {
            int failedEndpoints = 0;
            // A relay has a single fixed endpoint, so there is nothing to rotate through: the
            // budget is one, and a silent relay is reported as itself rather than as four failed
            // Cloudflare ports that were never dialled.
            // The whole product, not the ports alone. A pass that only counts ports finishes after
            // endpointPortCount restarts, and with 4 ports and 2 resolved addresses that is halfway
            // through the combinations that actually exist - the watchdog would declare the route
            // dead while two thirds of it had never been dialled. The addresses are only counted when
            // there are any: with the endpoint name unresolvable there is one shape to try, and
            // multiplying by an empty list would give a budget of zero and no rotation at all.
            int endpointCount = ColgramWarp.hasUsableRelay()
                    ? 1
                    : ColgramWarp.endpointPortCount() * ColgramWarp.endpointAddressCount();
            // How long to keep trying before calling it a dead route. The old budget was one pass
            // over the advertised ports - about 32 seconds - which was written when the block was
            // assumed constant. It is not: measured on this network, the SAME host and port have
            // answered in one session and not in another, and 8.8.8.8:443 and 1.1.1.1:443 swapped
            // places between runs. A filter that moves on a scale of minutes cannot be outlasted by
            // a 32-second budget, so a route that is merely slow looks identical to a dead one and
            // the tunnel is torn down seconds before it would have worked.
            //
            // So the tunnel keeps trying, quietly, in the background, and only reports failure once
            // the patience is exhausted. The user sees "connecting" rather than a toggle that
            // gives up before the network has finished deciding.
            long patienceUntil = System.currentTimeMillis() + WARP_PATIENCE_MS;
            int portRounds = 0;
            try {
                while (up && System.currentTimeMillis() < patienceUntil) {
                    boolean initScreenOffIdle = ctx != null
                            && !ColgramPowerGuard.isScreenInteractive(ctx)
                            && !ColgramUiBridge.isAppInForeground();
                    Thread.sleep(initScreenOffIdle ? Math.max(STALE_AFTER_SECS * 1000L, 60_000L) : STALE_AFTER_SECS * 1000L);
                    if (!up) break;
                    // The endpoint to judge is the one the profile actually names. With a relay
                    // configured that is the relay, and Cloudflare's host is not in the path at all:
                    // the probe dialed engage.cloudflareclient.com:2408, got UnknownHostException
                    // because the tunnel it had just built no longer resolved that name, and then
                    // reported the tunnel silent. It was measuring a host the tunnel does not use,
                    // through a tunnel that had just been pointed somewhere else.
                    //
                    // Worse, the answer also drove a restart, so a probe that cannot succeed was
                    // tearing down the session it was supposed to be evaluating. Measured on the
                    // device: three restarts inside one measurement window, handshakes 0.
                    String judgedHost = ColgramWarp.hasUsableRelay()
                            ? ColgramWarp.relayAddress()
                            : resolvedEndpointAddress();
                    int judgedPort = ColgramWarp.hasUsableRelay()
                            ? ColgramWarp.relayPort()
                            : ColgramWarp.currentEndpointPort();
                    // Ask the SESSION, not the port. ColgramWarpEndpointProbe sends a 1200-byte
                    // datagram and waits for any reply; a WireGuard peer answers only a handshake it
                    // can decrypt, never a stranger, so that probe is silent BY CONSTRUCTION on a
                    // tunnel that is working perfectly. Silence drove a rotation, which tore the
                    // session down and rebuilt it - and each rebuild advanced the rotation index, so
                    // a working endpoint was walked away from rather than kept. Measured as the
                    // arithmetic of the constants themselves: 8s between rounds over a 5 minute
                    // patience is 37 restarts of a healthy session.
                    //
                    // The Go backend can be asked directly: getStatistics reports bytes received
                    // by the live session, which is a fact about the tunnel rather than a guess from
                    // outside it, and a moving counter is a session that is carrying something.
                    if (sessionCarryingTraffic(ctx)) {
                        connected = true;
                        Log.i(TAG, "the WARP session is carrying traffic; keeping it");
                        ColgramProxyManager.onOverlayTransportChanged(ctx, ColgramRouteEpoch.snapshot());
                        ColgramProxyManager.notifyProxySettingsChanged();
                        // Continue monitoring live WireGuard health so a post-connect blackout or
                        // VPN revocation never leaves a zombie "connected" status.
                        int blackoutStrikes = 0;
                        boolean recentTraffic = true;
                        lastWireguardTrafficAtMs = safeElapsedMs();
                        while (up && connected && !masqueSession) {
                            boolean screenOn = ctx == null || ColgramPowerGuard.isScreenInteractive(ctx);
                            boolean throttleBg = ctx != null && ColgramOptimizer.shouldThrottleBackgroundWork(ctx);
                            boolean warmOrHot = ctx != null && ColgramPowerGuard.isWarmOrHotThermal(ctx);
                            boolean activeTraffic = recentTraffic || hasActiveCallOrRecentTransfer(ctx);
                            long pollSleepMs = computeCounterPollIntervalMs(
                                    screenOn, throttleBg, warmOrHot, activeTraffic);
                            Thread.sleep(pollSleepMs);
                            if (!up || masqueSession) break;
                            if (ctx != null && isVpnPermissionRevokedSafe(ctx)) {
                                disableStalledTunnel(ctx, "Разрешение Android VPN отозвано");
                                return;
                            }
                            if (ctx != null && hasExternalVpnSafe(ctx)) {
                                disableStalledTunnel(ctx, "Активен другой Android VPN");
                                return;
                            }
                            if (!screenOn && !activeTraffic) {
                                continue;
                            }
                            long prevRx = lastSessionRx;
                            long prevTx = lastSessionTx;
                            long[] cur = readWireguardCounters(ctx);
                            if (cur == null) {
                                blackoutStrikes++;
                                recentTraffic = false;
                            } else {
                                lastSessionRx = cur[0];
                                lastSessionTx = cur[1];
                                lastSessionBytes = cur[0] + cur[1];
                                boolean rxMoved = hasWireguardRxMovement(prevRx, cur[0]);
                                boolean txMoved = prevTx >= 0L && cur[1] > prevTx;
                                recentTraffic = rxMoved || txMoved;
                                if (recentTraffic) {
                                    lastWireguardTrafficAtMs = safeElapsedMs();
                                }
                                if (rxMoved) {
                                    blackoutStrikes = 0;
                                } else if (isWireguardBlackoutSample(prevRx, prevTx, cur[0], cur[1])) {
                                    blackoutStrikes++;
                                }
                            }
                            if (blackoutStrikes >= ColgramWarpState.BLACKOUT_STRIKE_LIMIT) {
                                connected = false;
                                ColgramProxyManager.notifyProxySettingsChanged();
                                Log.w(TAG, "WireGuard WARP data-plane blackout detected; rotating endpoint");
                                patienceUntil = System.currentTimeMillis() + WARP_PATIENCE_MS;
                                break;
                            }
                        }
                        if (!up || connected || masqueSession) {
                            break;
                        }
                    }
                    failedEndpoints++;
                    // A relay has one fixed endpoint, so there is nothing to rotate through: the
                    // engine's own WireGuard retry is the only retry there is, and restarting it
                    // resets a handshake that is in flight.
                    if (ColgramWarp.hasUsableRelay()) {
                        Log.w(TAG, "the relay stayed silent for " + STALE_AFTER_SECS
                                + "s; attempt " + failedEndpoints
                                + ", leaving the engine to retry its own handshake");
                        continue;
                    }
                    Log.w(TAG, "WARP endpoint silent for " + STALE_AFTER_SECS
                            + "s; attempt " + failedEndpoints + ", still within patience");
                    // Rotation re-brings the session on the next advertised address and port. It
                    // used to restart the sing-box profile, which is no longer what carries WARP: the
                    // session lives in libwg-go now, so restarting the profile rotated nothing and
                    // left a dead tunnel looking alive. The configuration is rebuilt from the same
                    // registration and the session is stopped and started again around it.
                    portRounds++;
                    String next = nextProfile();
                    if (next == null) {
                        Log.e(TAG, "WARP rotation produced no profile; retrying the same one");
                        if (portRounds > endpointCount * 3) {
                            // Nothing can be built at all, so retrying cannot help. Say so rather
                            // than spinning quietly on something that will never work.
                            Log.e(TAG, "WARP cannot build any profile; giving up");
                            break;
                        }
                    } else if (portRounds % endpointCount == 0) {
                        if (ctx != null && isVpnPermissionRevokedSafe(ctx)) {
                            disableStalledTunnel(ctx, "Разрешение Android VPN отозвано");
                            return;
                        }
                        if (ctx != null && hasExternalVpnSafe(ctx)) {
                            disableStalledTunnel(ctx, "Активен другой Android VPN");
                            return;
                        }
                        // A full pass over every advertised port has failed. Restarting on the same
                        // profile is what re-attempts the handshake - the engine does its own
                        // WireGuard retry, and rotating only helps if another port is genuinely
                        // open, which on a moving filter is sometimes true.
                        stopWireguardSession(ctx);
                        restartWireguardSession(ctx);
                        activeProfile = next;
                    } else {
                        if (ctx != null && isVpnPermissionRevokedSafe(ctx)) {
                            disableStalledTunnel(ctx, "Разрешение Android VPN отозвано");
                            return;
                        }
                        if (ctx != null && hasExternalVpnSafe(ctx)) {
                            disableStalledTunnel(ctx, "Активен другой Android VPN");
                            return;
                        }
                        stopWireguardSession(ctx);
                        restartWireguardSession(ctx);
                        activeProfile = next;
                    }
                    connected = false;
                }
                if (up && System.currentTimeMillis() >= patienceUntil) {
                    // Never leave a zero-receive WireGuard tunnel installed indefinitely. Once
                    // every distinct Cloudflare-advertised UDP port has timed out, take WARP
                    // down, clear its persisted selection and refresh the settings row.
                    disableStalledTunnel(ctx, "no traffic after " + failedEndpoints
                            + " attempts over " + (WARP_PATIENCE_MS / 60000L) + " minutes");
                }
            } catch (Throwable t) {
                Log.e(TAG, "endpoint watchdog failed; disabling the stalled tunnel", t);
                if (up) {
                    String errReason = (ctx != null && isVpnPermissionRevokedSafe(ctx))
                            ? "Разрешение Android VPN отозвано"
                            : ((ctx != null && hasExternalVpnSafe(ctx))
                                    ? "Активен другой Android VPN"
                                    : "endpoint watchdog failed");
                    disableStalledTunnel(ctx, errReason);
                }
            } finally {
                rotating = false;
            }
        }, "colgram-warp-watchdog");
        w.setDaemon(true);
        w.start();
    }

    private static void disableStalledTunnel(Context ctx, String reason) {
        Log.e(TAG, "Disabling stalled WARP and engaging WSS/DPI bypass failover: " + reason);
        bringDown(ctx);
        engageBypassFailover(ctx, reason, !isRevokeOrExternalVpnReason(reason));
    }

    private static Object stateState(Class<?> stateCls, String name) throws Exception {
        return stateCls.getMethod("valueOf", String.class).invoke(null, name);
    }

    // ===================================================================================
    // Instrumentation entry points
    //
    // These expose the two halves bringUp uses - the preloading that makes the second cgo runtime
    // safe, and the session call itself - so a device test can drive them without starting the whole
    // engine profile. They are public because instrumentation lives in another package, and nothing
    // in the app calls them.
    // ===================================================================================

    /** Execute libwg-go.so before anything touches libbox.so, which is the ordering the fix is. */
    public static void preloadForTest(Context ctx) {
        preloadWireguardGo(ctx);
    }

    /**
     * Build the configuration and bring the session up. Public for instrumentation, which drives it
     * in a device test; bringUp and the rotation call the same private method, so a test and the app
     * exercise identical code rather than a copy of it.
     *
     * @return the state the backend reports, so a test reads what the engine says rather than
     *         assuming that no exception means it came up
     */
    public static String startSessionForTest(Context ctx) throws Exception {
        return startWireguardSession(ctx);
    }

    /**
     * Build this device's configuration and bring the WireGuard session up through the Go backend.
     *
     * @return the state the backend reports afterwards, so a test reads what the engine says rather
     *         than assuming that no exception means it came up
     */
    private static String startWireguardSession(Context ctx) throws Exception {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            lastWireguardContext = app != null ? app : ctx;
        }
        // Recorded before the call, not after: a session that came up and then lost its connection
        // still has to be stopped, and a flag written on success would leave that one running.
        wireguardSessionStarted = true;
        // A fresh session has its own byte total, and comparing it against the previous session's would
        // either hide real movement or invent it. Starting from -1 makes the first watchdog look a
        // sample rather than a verdict.
        lastSessionBytes = -1L;
        lastSessionRx = -1L;
        lastSessionTx = -1L;
        lastWireguardTrafficAtMs = 0L;
        String config = wireguardQuickConfig();
        Object goBackend = backend(ctx);
        String reserved = ColgramWarp.reservedHex();
        if (reserved != null && !reserved.trim().isEmpty()) {
            goBackend.getClass().getMethod("setClientReserved", String.class)
                    .invoke(goBackend, reserved);
        }
        Class<?> configClass = Class.forName("com.wireguard.config.Config");
        Object parsed = configClass.getMethod("parse", java.io.InputStream.class)
                .invoke(null, new java.io.ByteArrayInputStream(config.getBytes("UTF-8")));
        Class<?> stateClass = Class.forName("com.wireguard.android.backend.Tunnel$State");
        Object newState = goBackend.getClass()
                .getMethod("setState", Class.forName("com.wireguard.android.backend.Tunnel"),
                        stateClass, configClass)
                .invoke(goBackend, ensureTunnel(), stateState(stateClass, "UP"), parsed);
        return String.valueOf(newState);
    }

    /** Take the session down, so a test leaves nothing running behind it. */
    public static void stopSessionForTest() {
        stopSessionForTest(lastWireguardContext != null ? lastWireguardContext : ColgramPythonEngine.appContext());
    }

    public static void stopSessionForTest(Context ctx) {
        try {
            Context targetCtx = ctx != null ? ctx
                    : (lastWireguardContext != null ? lastWireguardContext : ColgramPythonEngine.appContext());
            Object goBackend = backend(targetCtx);
            Class<?> stateClass = Class.forName("com.wireguard.android.backend.Tunnel$State");
            goBackend.getClass()
                    .getMethod("setState", Class.forName("com.wireguard.android.backend.Tunnel"),
                            stateClass, Class.forName("com.wireguard.config.Config"))
                    .invoke(goBackend, ensureTunnel(), stateState(stateClass, "DOWN"), null);
        } catch (Throwable t) {
            Log.w(TAG, "could not take the test session down: " + t.getClass().getSimpleName());
        }
    }
}

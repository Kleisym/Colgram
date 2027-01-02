package org.colgram.core;

/**
 * Centralized fail-closed network privacy policy for DNS, clearnet, and tunnel routing.
 * Keeps every subsystem (tgnet, WebSearch, Translator, ModelManager, Proxy Scanner,
 * WARP failover, and Local DNS Proxy) aligned on a single source of truth.
 */
public final class ColgramNetworkPolicy {

    private ColgramNetworkPolicy() {}

    /** True when Max Anonymity mode is enabled (hard fail-closed clearnet kill-switch). */
    public static boolean isFailClosedPrivacyActive() {
        return ColgramConfig.isMaxAnonymityEnabled();
    }

    /** True when OS plaintext UDP/53 DNS resolution must never be used. */
    public static boolean mustForbidSystemDns() {
        return ColgramConfig.isDohEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()
                || ColgramConfig.isStrictProxySecurityEnabled();
    }

    /** True when direct unproxied clearnet sockets are forbidden without an active system tunnel. */
    public static boolean mustForbidDirectClearnet() {
        return isFailClosedPrivacyActive();
    }

    /** True when a Colgram-managed device-wide tunnel (WARP or System-DPI VPN) is active. */
    public static boolean isSystemTunnelActive() {
        return ColgramWarpTunnel.isUp()
                || ColgramWarpMasqueTunnel.isUp()
                || ColgramDpiBypass.activeSystemDpiVpn() != null;
    }

    /** Context-aware variant also querying {@link ColgramCallSocksTunnel#isSystemDpiRunning}. */
    public static boolean isSystemTunnelActive(android.content.Context ctx) {
        return ColgramWarpTunnel.isUp()
                || ColgramWarpMasqueTunnel.isUp()
                || ColgramDpiBypass.activeSystemDpiVpn() != null
                || (ctx != null && ColgramCallSocksTunnel.isSystemDpiRunning(ctx));
    }

    /** True when falling back to direct sockets is permitted under current privacy settings. */
    public static boolean isDirectFallbackAllowed() {
        return !mustForbidDirectClearnet() || isSystemTunnelActive();
    }

    /** Context-aware variant of {@link #isDirectFallbackAllowed()}. */
    public static boolean isDirectFallbackAllowed(android.content.Context ctx) {
        return !mustForbidDirectClearnet() || isSystemTunnelActive(ctx);
    }
}

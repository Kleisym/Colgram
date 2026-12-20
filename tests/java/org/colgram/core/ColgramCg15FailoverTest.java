package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JVM verification suite for CG15 transport & failover fixes:
 * - Default-install internal L3 rescue gating vs zero split-DC leakage
 * - Max-anonymity override & immediate WARP/VPN prompt
 * - Bounded 4-state upstreamStatusForBound & 10s L3 search exhaustion
 * - PINNED_L3_RELAY hysteresis escape, WSS-over-L3 egress pin, and Bot API exclusion
 * - WSS spoof-SNI fallback ordering & connected-socket mode promotion
 * - Non-destructive probeDirectWssEdgeSync failure/recovery semantics
 * - DoH strict-L3 Comss/Yandex Wave-0 extraction & max-anonymity isolation
 */
public final class ColgramCg15FailoverTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg15FailoverTest failed [" + checks + "]: " + msg);
        }
    }

    private static SharedPreferences createSimplePrefs(final Map<String, Object> backing) {
        final Class<?> spClass = SharedPreferences.class;
        final Class<?> edClass = SharedPreferences.Editor.class;
        return (SharedPreferences) Proxy.newProxyInstance(
                spClass.getClassLoader(),
                new Class<?>[]{spClass},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getBoolean".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof Boolean) ? v : args[1];
                    } else if ("getString".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof String) ? v : args[1];
                    } else if ("getInt".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof Integer) ? v : args[1];
                    } else if ("getLong".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof Long) ? v : args[1];
                    } else if ("contains".equals(name)) {
                        return backing.containsKey(args[0]);
                    } else if ("getAll".equals(name)) {
                        return new HashMap<>(backing);
                    } else if ("edit".equals(name)) {
                        final Map<String, Object> pending = new HashMap<>();
                        final Set<String> removals = new HashSet<>();
                        return Proxy.newProxyInstance(
                                edClass.getClassLoader(),
                                new Class<?>[]{edClass},
                                (edProxy, edMethod, edArgs) -> {
                                    String em = edMethod.getName();
                                    if ("putBoolean".equals(em) || "putString".equals(em)
                                            || "putInt".equals(em) || "putLong".equals(em)) {
                                        pending.put((String) edArgs[0], edArgs[1]);
                                        removals.remove(edArgs[0]);
                                        return edProxy;
                                    } else if ("remove".equals(em)) {
                                        removals.add((String) edArgs[0]);
                                        pending.remove(edArgs[0]);
                                        return edProxy;
                                    } else if ("clear".equals(em)) {
                                        backing.clear();
                                        pending.clear();
                                        removals.clear();
                                        return edProxy;
                                    } else if ("commit".equals(em) || "apply".equals(em)) {
                                        for (String r : removals) backing.remove(r);
                                        backing.putAll(pending);
                                        return "commit".equals(em) ? Boolean.TRUE : null;
                                    }
                                    return null;
                                });
                    }
                    return null;
                });
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            testDefaultInstallInternalL3RescueAndNoSplitDc();
            testMaxAnonymityBlocksInternalL3AndPromptsWarp();
            testBoundedUpstreamStatusAndExhaustionTransitions();
            testWssRelayEgressPinBotApiExclusionAndHysteresisEscape();
            testWssSpoofSniFallbackOrderingAndConnectedMode();
            testProbeDirectWssEdgeSyncNonDestructiveAndRecovery();
            testDohStrictL3ComssYandexWaveExtraction();
            System.out.println("ColgramCg15FailoverTest PASSED (" + checks + " checks)");
        } finally {
            ColgramDpiBypass.onDirectLayer1Success();
            ColgramSessionHygiene.resetEgressForNetworkChange();
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }

    private static void testDefaultInstallInternalL3RescueAndNoSplitDc() {
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramDpiBypass.onDirectLayer1Success();
        ColgramSessionHygiene.resetEgressForNetworkChange(1_000L);

        check(!ColgramConfig.isAutoProxyEnabled(), "autoProxyEnabled must remain false by default");
        check(!ColgramConfig.isMaxAnonymityEnabled(), "maxAnonymityEnabled must remain false by default");
        check(ColgramDpiBypass.isInternalL3RelayRescueAllowed(),
                "Default install allows internal single-pinned encrypted L3 relay rescue");

        check(!ColgramSessionHygiene.shouldAllowL3RelayFallback(
                        true, false, ColgramConfig.isAutoProxyEnabled(),
                        ColgramDpiBypass.isInternalL3RelayRescueAllowed(),
                        ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Must never spill individual DC to L3 relay while Layer-1 DCs work");
        check(ColgramSessionHygiene.shouldAllowL3RelayFallback(
                        true, true, ColgramConfig.isAutoProxyEnabled(),
                        ColgramDpiBypass.isInternalL3RelayRescueAllowed(),
                        ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Default install allows internal single-pinned L3 rescue once ALL Layer-1 DCs fail");
    }

    private static void testMaxAnonymityBlocksInternalL3AndPromptsWarp() {
        Map<String, Object> backing = new HashMap<>();
        backing.put("max_anonymity_enabled", Boolean.TRUE);
        backing.put("auto_proxy_enabled", Boolean.FALSE);
        try {
            ColgramConfig.migrateAndLoadForTest(createSimplePrefs(backing));
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
            check(ColgramConfig.isMaxAnonymityEnabled(), "maxAnonymity enabled from prefs");
            check(!ColgramDpiBypass.isInternalL3RelayRescueAllowed(),
                    "maxAnonymity must block automatic public L3 relay rescue when autoProxy is off");
            check(!ColgramSessionHygiene.shouldAllowL3RelayFallback(
                            true, true, ColgramConfig.isAutoProxyEnabled(),
                            ColgramDpiBypass.isInternalL3RelayRescueAllowed(),
                            ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                    "shouldAllowL3RelayFallback returns false under maxAnonymity without opt-in");

            ColgramDpiBypass.setStrictL3WhitelistForTest(true);
            check(ColgramDpiBypass.isL3SearchExhausted(),
                    "maxAnonymity marks L3 relay search immediately exhausted without spinning");
            check("Вышка блокирует Telegram (TCP SYN) · включите WARP или VPN"
                            .equals(ColgramDpiBypass.upstreamStatusForBound(true)),
                    "maxAnonymity reports actionable WARP/VPN prompt: "
                            + ColgramDpiBypass.upstreamStatusForBound(true));
        } finally {
            ColgramDpiBypass.onDirectLayer1Success();
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }

    private static void testBoundedUpstreamStatusAndExhaustionTransitions() throws Exception {
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramDpiBypass.onDirectLayer1Success();
        check("локальный транспорт не запущен".equals(ColgramDpiBypass.upstreamStatusForBound(false)),
                "Unbound status preserved");

        check(ColgramDpiBypass.L3_SEARCH_EXHAUSTED_MS == 10_000L,
                "L3_SEARCH_EXHAUSTED_MS must be 10_000L");

        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        long base = 500_000L;
        ColgramDpiBypass.setStrictL3ZeroRelaysSinceForTest(base);
        check(!ColgramDpiBypass.isL3SearchExhaustedAt(base),
                "Not exhausted at t=0");
        check(!ColgramDpiBypass.isL3SearchExhaustedAt(base + 9_999L),
                "Not exhausted at t=9999ms");
        check(ColgramDpiBypass.isL3SearchExhaustedAt(base + 10_000L),
                "Exhausted at t=10000ms");

        // Fresh strict L3 detection with current clock reports searching state
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        check(!ColgramDpiBypass.isL3SearchExhausted(), "Fresh L3 state not yet exhausted");
        check("TCP SYN блокируется вышкой · ищу L3-мост…"
                        .equals(ColgramDpiBypass.upstreamStatusForBound(true)),
                "Searching status during <10s window");

        // Simulate >=10s with 0 relays using real clock basis
        long realNow = System.currentTimeMillis();
        ColgramDpiBypass.setStrictL3ZeroRelaysSinceForTest(Math.max(1L, realNow - 15_000L));
        check(ColgramDpiBypass.isL3SearchExhausted(), "Clock-backed 15s zero-relays is exhausted");
        check("Вышка блокирует Telegram (TCP SYN) · мосты недоступны · включите WARP или VPN"
                        .equals(ColgramDpiBypass.upstreamStatusForBound(true)),
                "Exhausted status instructs WARP/VPN: " + ColgramDpiBypass.upstreamStatusForBound(true));

        // Active relay clears exhaustion and transitions to connected status
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            final int port = ss.getLocalPort();
            Thread srv = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(2000);
                    java.io.InputStream in = s.getInputStream();
                    java.io.OutputStream out = s.getOutputStream();
                    int ver = in.read();
                    int nMethods = in.read();
                    if (ver != 5 || nMethods < 1) return;
                    ColgramSocks5Codec.readFully(in, nMethods);
                    out.write(new byte[]{5, 0});
                    out.flush();
                    byte[] hdr = ColgramSocks5Codec.readFully(in, 4);
                    int atyp = hdr[3] & 0xFF;
                    int addrLen = (atyp == 1) ? 4 : (atyp == 4 ? 16 : (atyp == 3 ? in.read() : -1));
                    if (addrLen <= 0) return;
                    ColgramSocks5Codec.readFully(in, addrLen + 2);
                    out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
                    out.flush();
                    try {
                        in.read();
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
            });
            srv.setDaemon(true);
            srv.start();

            ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay("127.0.0.1", port, true);
            relay.rttMs = 15;
            try (Socket tunneled = ColgramDpiBypass.connectViaL3RelayCascade(
                    "149.154.167.51", 443, 2000, null, Collections.singletonList(relay))) {
                check(tunneled != null, "Loopback SOCKS5 L3 relay connected");
                check(ColgramDpiBypass.isL3RelayCascadeActive(), "Cascade active after relay connect");
                check(!ColgramDpiBypass.isL3SearchExhausted(), "Active relay clears exhausted flag");
                check(("Авто-обход (L3-мост 127.0.0.1:" + port + ") · подключён")
                                .equals(ColgramDpiBypass.upstreamStatusForBound(true)),
                        "Connected relay status matches contract");
            }
        }

        // Direct Layer-1 recovery clears strict L3 and exhausted state
        ColgramDpiBypass.onDirectLayer1Success();
        check(!ColgramDpiBypass.isStrictL3WhitelistDetected(), "Direct success clears strict L3");
        check(!ColgramDpiBypass.isL3SearchExhausted(), "Direct success clears exhaustion");
        check(ColgramSessionHygiene.getActiveEgressMode() == ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS,
                "Direct success resets egress to LOCAL_DIRECT_OR_WSS");
    }

    private static void testWssRelayEgressPinBotApiExclusionAndHysteresisEscape() throws Exception {
        ColgramDpiBypass.onDirectLayer1Success();
        ColgramSessionHygiene.resetEgressForNetworkChange(10_000L);

        // Bot API must NEVER cascade through scraped L3 relays
        check(!ColgramDpiBypass.isEligibleForL3RelayCascade("api.telegram.org", 443),
                "api.telegram.org:443 strictly excluded from L3 relay cascade");
        check(!ColgramDpiBypass.isEligibleForL3RelayCascade("API.TELEGRAM.ORG.", 443),
                "Normalized api.telegram.org strictly excluded from L3 relay cascade");
        check(ColgramDpiBypass.isEligibleForL3RelayCascade("149.154.167.51", 443),
                "Telegram DC IP:443 remains eligible for L3 relay cascade");

        // Hysteresis escape predicate
        check(ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(
                        ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, true),
                "Must probe direct recovery when all L3 relays fail inside PINNED_L3_RELAY");
        check(!ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(
                        ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, false),
                "Must not probe when relay succeeded");
        check(!ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(
                        ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS, true),
                "Not needed when already in LOCAL_DIRECT_OR_WSS");

        // Verify dialWssViaL3RelayCascade traverses SOCKS5 ATYP=0x03 kws2.web.telegram.org:443
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        final AtomicBoolean sawWssHostRequest = new AtomicBoolean(false);
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            final int port = ss.getLocalPort();
            Thread srv = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(2000);
                    java.io.InputStream in = s.getInputStream();
                    java.io.OutputStream out = s.getOutputStream();
                    if (in.read() != 5) return;
                    int nMethods = in.read();
                    for (int i = 0; i < nMethods; i++) in.read();
                    out.write(new byte[]{5, 0});
                    out.flush();
                    int v = in.read();
                    int c = in.read();
                    in.read(); // rsv
                    int atyp = in.read();
                    if (v == 5 && c == 1 && atyp == 3) {
                        int len = in.read();
                        byte[] hostBytes = ColgramSocks5Codec.readFully(in, len);
                        int pHi = in.read();
                        int pLo = in.read();
                        int reqPort = ((pHi & 0xFF) << 8) | (pLo & 0xFF);
                        String reqHost = new String(hostBytes, java.nio.charset.StandardCharsets.US_ASCII);
                        if ("kws2.web.telegram.org".equals(reqHost) && reqPort == 443) {
                            sawWssHostRequest.set(true);
                        }
                        out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
                        out.flush();
                    }
                } catch (Throwable ignored) {}
            });
            srv.setDaemon(true);
            srv.start();

            ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay("127.0.0.1", port, true);
            relay.rttMs = 10;
            ColgramTelegramWsBridge.WsSession nullWs = ColgramDpiBypass.dialWssViaL3RelayCascade(
                    "149.154.167.51", 443, false, null, Collections.singletonList(relay));
            check(nullWs == null, "Loopback mock closes cleanly at TLS without fake cert");
            check(sawWssHostRequest.get(),
                    "dialWssViaL3RelayCascade sent segmented SOCKS5 CONNECT kws2.web.telegram.org:443");
        }

        // Verify recordWssL3RelaySuccess pins EgressMode.PINNED_L3_RELAY with wss-relay:<label> & clears zero-relay timer
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        ColgramDpiBypass.setStrictL3ZeroRelaysSinceForTest(System.currentTimeMillis() - 20_000L);
        Method recWss = ColgramDpiBypass.class.getDeclaredMethod(
                "recordWssL3RelaySuccess", ColgramProxyChain.Relay.class, String.class, int.class, boolean.class);
        recWss.setAccessible(true);
        ColgramProxyChain.Relay fakeRelay = new ColgramProxyChain.Relay("203.0.113.10", 1080, true);
        recWss.invoke(null, fakeRelay, "kws2.web.telegram.org", 2, false);

        check(ColgramSessionHygiene.getActiveEgressMode() == ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY,
                "recordWssL3RelaySuccess must pin EgressMode.PINNED_L3_RELAY");
        check("wss-relay:203.0.113.10:1080".equals(ColgramSessionHygiene.getActiveEgressLabel()),
                "recordWssL3RelaySuccess must record wss-relay:<host>:<port> label");
        check(!ColgramDpiBypass.isL3SearchExhausted(),
                "recordWssL3RelaySuccess must clear zero-relay exhaustion");
        ColgramDpiBypass.onDirectLayer1Success();
    }

    private static void testWssSpoofSniFallbackOrderingAndConnectedMode() {
        int[] nativeFallbacks = ColgramTelegramWsBridge.fallbackFragModes(
                ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, true);
        check(nativeFallbacks.length >= 2
                        && nativeFallbacks[0] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC
                        && nativeFallbacks[1] == ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                "Native fallbackFragModes must promote FRAG_SPOOF_SNI_TLSREC [0] and FRAG_NO_SNI_TLSREC [1]");

        int[] javaFallbacks = ColgramTelegramWsBridge.fallbackFragModes(
                ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, false);
        check(javaFallbacks.length >= 2
                        && javaFallbacks[0] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC
                        && javaFallbacks[1] == ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                "Java fallbackFragModes must promote FRAG_SPOOF_SNI_TLSREC [0] and FRAG_NO_SNI_TLSREC [1]");

        int promoted = ColgramTelegramWsBridge.selectConnectedSocketFragMode(
                ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, false, true, false, 1);
        check(promoted == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC,
                "Cellular cold real-SNI failure must promote dialWithConnectedSocket to FRAG_SPOOF_SNI_TLSREC");

        int promotedFromNative = ColgramTelegramWsBridge.selectConnectedSocketFragMode(
                ColgramTelegramWsBridge.FRAG_NATIVE_MULTI_SPLIT_TLSREC, false, true, false, 2);
        check(promotedFromNative == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC,
                "Non-native socket fallback from native mode also promotes to FRAG_SPOOF_SNI_TLSREC after failures");

        int keptReal = ColgramTelegramWsBridge.selectConnectedSocketFragMode(
                ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, true, true, false, 0);
        check(keptReal == ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI,
                "Zero prior transport failures keeps FRAG_TLS_RECORD_SNI");
    }

    private static void testProbeDirectWssEdgeSyncNonDestructiveAndRecovery() throws Exception {
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        ColgramSessionHygiene.recordEgressMode(
                ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, "socks5:198.51.100.7:1080", 42_000L);

        int closedPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = tmp.getLocalPort();
        }
        boolean failed = ColgramDpiBypass.probeDirectWssEdgeSync(
                Collections.singletonList("127.0.0.1"), closedPort, 250);
        check(!failed, "Closed local port must fail direct WSS edge SYN probe");
        check(ColgramDpiBypass.isStrictL3WhitelistDetected(),
                "Failed probeDirectWssEdgeSync MUST NOT clear strictL3WhitelistDetected");
        check(ColgramSessionHygiene.getActiveEgressMode() == ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY,
                "Failed probeDirectWssEdgeSync MUST NOT wipe PINNED_L3_RELAY");

        try (ServerSocket open = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            int openPort = open.getLocalPort();
            Thread acceptor = new Thread(() -> {
                try (Socket ignored = open.accept()) {} catch (Throwable ignored2) {}
            });
            acceptor.setDaemon(true);
            acceptor.start();

            boolean ok = ColgramDpiBypass.probeDirectWssEdgeSync(
                    Collections.singletonList("127.0.0.1"), openPort, 500);
            check(ok, "Open port must succeed direct WSS edge SYN probe");
            check(!ColgramDpiBypass.isStrictL3WhitelistDetected(),
                    "Successful probeDirectWssEdgeSync clears strictL3WhitelistDetected via onDirectLayer1Success");
            check(ColgramSessionHygiene.getActiveEgressMode() == ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS,
                    "Successful probeDirectWssEdgeSync restores LOCAL_DIRECT_OR_WSS");
        }
    }

    private static void testDohStrictL3ComssYandexWaveExtraction() {
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        List<ColgramDohResolver.Endpoint> remaining = ColgramDohResolver.orderedCandidatesForHost("vk.com");
        int initialCount = remaining.size();
        List<ColgramDohResolver.Endpoint> wave0 = ColgramDohResolver.extractStrictL3RuWave(remaining);
        check(wave0.size() == 3, "Strict-L3 Wave-0 must extract Comss + 2 Yandex DoT endpoints");
        check("141.133.184.24:443".equals(wave0.get(0).key()), "Wave-0[0] is Comss DoH");
        check("77.88.8.8:853".equals(wave0.get(1).key()), "Wave-0[1] is Yandex primary DoT");
        check("77.88.8.1:853".equals(wave0.get(2).key()), "Wave-0[2] is Yandex secondary DoT");
        check(remaining.size() == initialCount - 3, "Extracted Wave-0 endpoints removed from remaining");

        // Max-anonymity strips Comss & Yandex completely
        Map<String, Object> backing = new HashMap<>();
        backing.put("max_anonymity_enabled", Boolean.TRUE);
        try {
            ColgramConfig.migrateAndLoadForTest(createSimplePrefs(backing));
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
            List<ColgramDohResolver.Endpoint> anonRemaining = ColgramDohResolver.orderedCandidatesForHost("vk.com");
            List<ColgramDohResolver.Endpoint> anonWave = ColgramDohResolver.extractStrictL3RuWave(anonRemaining);
            check(anonWave.isEmpty(), "Max-anonymity must exclude Comss & Yandex RU endpoints");
        } finally {
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }
}

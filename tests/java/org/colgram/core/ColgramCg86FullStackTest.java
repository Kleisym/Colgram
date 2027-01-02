package org.colgram.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.colgram.core.net.MasqueH2Engine;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM regression tests for CG86 full-stack upgrades:
 * 1) ColgramNetworkPolicy fail-closed DNS & clearnet helpers.
 * 2) ColgramDpiBypass proactive AnyDesk L3 MASQUE routing & 10-min failover cache.
 * 3) ColgramProfileBuilder forSystemDpiSocks MTU 1280/1400 (never 4096) & masque-udp rules.
 * 4) ColgramWarpMasqueTunnel reconnecting marker & monotonic session generation revoke guard.
 * 5) ColgramCloak runtime app version override & suffix stripping.
 * 6) ColgramAiContextEngine unified tool system prompt & broadened open-knowledge detection.
 * 7) ColgramAiConfig idle unload default (180s) & active SAM default (true).
 * 8) ColgramUpdater 24h pending install TTL & EXTRA_OPEN_OTA_INSTALL constant.
 * 9) MasqueH2Engine UI health helper & bound port getter safety when stopped.
 */
public final class ColgramCg86FullStackTest {

    private static int checks = 0;

    private ColgramCg86FullStackTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg86FullStackTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg86FullStackTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            test1NetworkPolicy();
            test2AnyDeskAndMasqueFailoverCache();
            test3SystemDpiProfileMtuAndMasqueUdp();
            test4WarpReconnectingAndSessionGenMarkers();
            test5CloakRuntimeAppVersion();
            test6KolitiSystemPromptAndOpenKnowledge();
            test7UpdaterConstantsAndUiHealthSafety();
        } finally {
            ColgramConfig.resetForTest();
            ColgramCloak.setRuntimeAppVersion(null);
            MasqueH2Engine.resetStateForTest();
        }
        System.out.println("ColgramCg86FullStackTest PASSED (" + checks + " checks)");
    }

    private static void test1NetworkPolicy() {
        ColgramConfig.resetForTest();
        check(ColgramConfig.isStrictProxySecurityEnabled(), "default strict proxy security is true");
        check(!ColgramConfig.isMaxAnonymityEnabled(), "default max anonymity is false");
        check(ColgramNetworkPolicy.mustForbidSystemDns(), "default strict proxy forbids system DNS");
        check(!ColgramNetworkPolicy.isFailClosedPrivacyActive(), "default fail-closed false");
        check(!ColgramNetworkPolicy.mustForbidDirectClearnet(), "default direct clearnet allowed");
        check(ColgramNetworkPolicy.isDirectFallbackAllowed(), "default direct fallback allowed");

        ColgramConfig.setMaxAnonymityEnabled(true);
        check(ColgramNetworkPolicy.isFailClosedPrivacyActive(), "max anonymity triggers fail-closed");
        check(ColgramNetworkPolicy.mustForbidSystemDns(), "max anonymity forbids system DNS");
        check(ColgramNetworkPolicy.mustForbidDirectClearnet(), "max anonymity forbids direct clearnet");
        check(!ColgramNetworkPolicy.isDirectFallbackAllowed(), "max anonymity blocks direct fallback w/o tunnel");

        ColgramConfig.setMaxAnonymityEnabled(false);
        ColgramConfig.setStrictProxySecurityEnabled(false);
        ColgramConfig.setDohEnabled(true);
        check(ColgramNetworkPolicy.mustForbidSystemDns(), "DoH forbids system DNS");
        check(!ColgramNetworkPolicy.mustForbidDirectClearnet(), "DoH alone does not block clearnet");

        ColgramConfig.setDohEnabled(false);
        check(!ColgramNetworkPolicy.mustForbidSystemDns(), "all false allows system DNS");
        check(!ColgramNetworkPolicy.mustForbidDirectClearnet(), "all false allows direct clearnet");
    }

    private static void test2AnyDeskAndMasqueFailoverCache() {
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("boot.net.anydesk.com", 443),
                "boot.net.anydesk.com proactive MASQUE");
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("relay-abc123.net.anydesk.com", 80),
                "relay-*.net.anydesk.com proactive MASQUE");
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("198.51.100.10", 6568),
                "TCP 6568 proactive MASQUE");
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("198.51.100.10", 7070),
                "TCP 7070 proactive MASQUE");
        check(!ColgramDpiBypass.shouldProactivelyRouteViaMasque("example.org", 443),
                "unrelated host not proactive before failover");

        ColgramDpiBypass.recordMasqueL3Failover("203.0.113.42");
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("203.0.113.42", 443),
                "recorded host hits failover cache");
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("203.0.113.99", 443),
                "same /24 IPv4 prefix hits failover cache");
        check(!ColgramDpiBypass.shouldProactivelyRouteViaMasque("192.0.2.5", 443),
                "unrelated /24 does not hit cache");
    }

    private static void test3SystemDpiProfileMtuAndMasqueUdp() throws Exception {
        try {
            String wifiV4 = ColgramProfileBuilder.forSystemDpiSocks(
                    "127.0.0.1", 10808, "u", "p", 10853, false, 0, false, 9876);
            check(wifiV4.contains("\"mtu\":1400") || wifiV4.contains("\"mtu\": 1400"),
                    "Wi-Fi IPv4 TUN MTU must be 1400");
            check(!wifiV4.contains("\"mtu\":4096") && !wifiV4.contains("\"mtu\": 4096"),
                    "TUN MTU must NEVER be 4096");
            check(wifiV4.contains("masque-udp"), "masque-udp outbound emitted when masqueUdpPort > 0");
            check(wifiV4.contains("anydesk.com"), "AnyDesk UDP route present");
            check(wifiV4.contains("discord.media"), "Discord Voice UDP route present");
            check(wifiV4.contains("8443"), "TCP sniff scoped to TLS/HTTP ports");

            String hotspot = ColgramProfileBuilder.forSystemDpiSocks(
                    "127.0.0.1", 10808, "u", "p", 10853, false, 0, true, 9876);
            check(hotspot.contains("\"mtu\":1280") || hotspot.contains("\"mtu\": 1280"),
                    "metered hotspot TUN MTU must be 1280");

            String v6 = ColgramProfileBuilder.forSystemDpiSocks(
                    "127.0.0.1", 10808, "u", "p", 10853, true, 0, false, 0);
            check(v6.contains("\"mtu\":1280") || v6.contains("\"mtu\": 1280"),
                    "IPv6 TUN MTU must be 1280");
            check(!v6.contains("\"tag\":\"masque-udp\"") && !v6.contains("\"tag\": \"masque-udp\""),
                    "masque-udp omitted when masqueUdpPort == 0");
        } catch (RuntimeException stub) {
            if (!"Stub!".equals(stub.getMessage())) {
                throw stub;
            }
            // Host JVM runs against android.jar org.json stubs; verify directly from source.
            String pb = Files.readString(Path.of("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"));
            int fn = pb.indexOf("int localDnsPort, boolean enableIpv6, int masqueTelegramPort)");
            check(fn > 0, "forSystemDpiSocks 7-arg signature present");
            String body = pb.substring(fn, Math.min(pb.length(), fn + 5600));
            check(body.contains("(enableIpv6 || isCellularOrMetered) ? 1280 : 1400"),
                    "TUN MTU must be 1280 for IPv6/metered hotspot and 1400 for IPv4 Wi-Fi");
            check(!body.contains("4096"), "TUN MTU must NEVER be 4096");
            check(body.contains("appendMasqueUdpRules(rules);") && body.contains("if (hasMasqueUdp)"),
                    "masque-udp outbound/rules gated by hasMasqueUdp");
            check(pb.contains("\"masque-udp\""), "masque-udp tag present");
            check(pb.contains("\"anydesk.com\""), "AnyDesk UDP route present");
            check(pb.contains("\"discord.media\""), "Discord Voice UDP route present");
            check(body.contains(".put(80).put(443).put(853).put(8443)"),
                    "TCP sniff scoped to TLS/HTTP ports [80, 443, 853, 8443]");
        }
    }

    private static void test4WarpReconnectingAndSessionGenMarkers() throws Exception {
        Path tmp = Files.createTempDirectory("cg86-warp-");
        try {
            Context ctx = createMockDirContext(tmp.toFile());
            long g1 = ColgramWarpMasqueTunnel.nextSessionGeneration(ctx);
            long g2 = ColgramWarpMasqueTunnel.nextSessionGeneration(ctx);
            check(g2 > g1, "session generation monotonically increases");

            // Stale older generation revoke must NOT mark current session revoked.
            ColgramWarpMasqueTunnel.setRevokedMarkerForGeneration(ctx, g1);
            check(!ColgramWarpMasqueTunnel.hasRevokedMarker(ctx),
                    "older session gen revoke ignored");
            ColgramWarpMasqueTunnel.setRevokedMarkerForGeneration(ctx, g2);
            check(ColgramWarpMasqueTunnel.hasRevokedMarker(ctx),
                    "current session gen revoke honored");
            long g3 = ColgramWarpMasqueTunnel.nextSessionGeneration(ctx);
            check(!ColgramWarpMasqueTunnel.hasRevokedMarker(ctx),
                    "new session gen clears prior revoke");
            check(g3 > g2, "g3 > g2");

            long future = System.currentTimeMillis() + 10_000L;
            ColgramWarpMasqueTunnel.markReconnectingUntil(ctx, future);
            check(ColgramWarpMasqueTunnel.isReconnectingMarkerActive(ctx),
                    "reconnecting marker active");
            ColgramWarpMasqueTunnel.clearReconnectingMarker(ctx);
            check(!ColgramWarpMasqueTunnel.isReconnectingMarkerActive(ctx),
                    "reconnecting marker cleared");
        } finally {
            try {
                try (java.util.stream.Stream<Path> s = Files.walk(tmp)) {
                    s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void test5CloakRuntimeAppVersion() {
        ColgramCloak.setRuntimeAppVersion(null);
        check("13.5.0".equals(ColgramCloak.getEffectiveAppVersion()),
                "default cloak app version is 13.5.0");
        ColgramCloak.setRuntimeAppVersion("13.6.0-colgram.ci440");
        check("13.6.0".equals(ColgramCloak.getEffectiveAppVersion()),
                "runtime cloak version strips -colgram.* suffix");
        ColgramCloak.setRuntimeAppVersion(null);
    }

    private static void test6KolitiSystemPromptAndOpenKnowledge() throws Exception {
        String pNoTools = ColgramAiContextEngine.buildSystemPrompt(
                ColgramAiContextEngine.AssistantMode.CHAT, false, false, false);
        String pWithTools = ColgramAiContextEngine.buildSystemPrompt(
                ColgramAiContextEngine.AssistantMode.CHAT, false, false, true);
        check(pNoTools.equals(pWithTools),
                "system prompt stays stable across includeToolGuide toggle for KV reuse");
        check(pWithTools.contains("WEB_SEARCH") && pWithTools.contains("FETCH_URL") && pWithTools.contains("READ_CHAT"),
                "unified system prompt always lists core tools");

        Method m = ColgramAiContextEngine.class.getDeclaredMethod(
                "looksLikeOpenKnowledgeQuestion", String.class, boolean.class);
        m.setAccessible(true);
        check(Boolean.TRUE.equals(m.invoke(null, "кто президент франции", false)),
                "broadened open-knowledge detects 'кто президент ...'");
        check(Boolean.TRUE.equals(m.invoke(null, "когда вышел android 16", false)),
                "broadened open-knowledge detects 'когда вышел ...'");

        Map<String, Object> backing = new HashMap<>();
        Context ctx = createMockPrefsContext(backing);
        checkEq(180L, ColgramAiConfig.getIdleUnloadSeconds(ctx), "default idle unload is 180s");
        check(ColgramAiConfig.isNexusSamDraftEnabled(ctx), "SAM speculative drafter defaults true");
    }

    private static void test7UpdaterConstantsAndUiHealthSafety() throws Exception {
        check("colgram_open_ota_install".equals(ColgramUpdater.EXTRA_OPEN_OTA_INSTALL),
                "EXTRA_OPEN_OTA_INSTALL constant matches");
        Field ttlF = ColgramUpdater.class.getDeclaredField("PENDING_INSTALL_MAX_AGE_MS");
        ttlF.setAccessible(true);
        checkEq(24L * 60L * 60L * 1000L, ttlF.getLong(null), "pending install TTL is 24h");

        MasqueH2Engine.resetStateForTest();
        check(!MasqueH2Engine.isHealthyForUserUi(), "stopped MasqueH2Engine not healthy for UI");
        check(MasqueH2Engine.getBoundPort() >= 0, "getBoundPort safe when stopped");
    }

    private static final class MockDirContext extends ContextWrapper {
        java.io.File filesDir;
        java.io.File cacheDir;
        MockDirContext() { super(null); }
        @Override public Context getApplicationContext() { return this; }
        @Override public java.io.File getFilesDir() { return filesDir; }
        @Override public java.io.File getCacheDir() { return cacheDir; }
        @Override public java.io.File getNoBackupFilesDir() { return filesDir; }
    }

    private static Context createMockDirContext(java.io.File root) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        MockDirContext ctx = (MockDirContext) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, MockDirContext.class);
        ctx.filesDir = root;
        ctx.cacheDir = root;
        return ctx;
    }

    private static final class MockPrefsContext extends ContextWrapper {
        SharedPreferences prefs;
        MockPrefsContext() { super(null); }
        @Override public Context getApplicationContext() { return this; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    private static Context createMockPrefsContext(Map<String, Object> backing) throws Exception {
        SharedPreferences sp = new InMemoryPrefs(backing);
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        MockPrefsContext ctx = (MockPrefsContext) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, MockPrefsContext.class);
        ctx.prefs = sp;
        return ctx;
    }

    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data;
        InMemoryPrefs(Map<String, Object> data) { this.data = data; }
        @Override public Map<String, ?> getAll() { synchronized (data) { return new HashMap<>(data); } }
        @Override public String getString(String k, String d) { synchronized (data) { Object v = data.get(k); return v instanceof String ? (String) v : d; } }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String k, Set<String> d) { synchronized (data) { Object v = data.get(k); return v instanceof Set ? new HashSet<>((Set<String>) v) : d; } }
        @Override public int getInt(String k, int d) { synchronized (data) { Object v = data.get(k); return v instanceof Integer ? (Integer) v : d; } }
        @Override public long getLong(String k, long d) { synchronized (data) { Object v = data.get(k); return v instanceof Long ? (Long) v : d; } }
        @Override public float getFloat(String k, float d) { synchronized (data) { Object v = data.get(k); return v instanceof Float ? (Float) v : d; } }
        @Override public boolean getBoolean(String k, boolean d) { synchronized (data) { Object v = data.get(k); return v instanceof Boolean ? (Boolean) v : d; } }
        @Override public boolean contains(String k) { synchronized (data) { return data.containsKey(k); } }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> puts = new HashMap<>();
                private final Set<String> removes = new HashSet<>();
                private boolean clear;
                @Override public Editor putString(String k, String v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { puts.put(k, v == null ? null : new HashSet<>(v)); removes.remove(k); return this; }
                @Override public Editor putInt(String k, int v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putLong(String k, long v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putFloat(String k, float v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putBoolean(String k, boolean v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor remove(String k) { removes.add(k); puts.remove(k); return this; }
                @Override public Editor clear() { clear = true; puts.clear(); removes.clear(); return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    synchronized (data) {
                        if (clear) data.clear();
                        for (String r : removes) data.remove(r);
                        for (Map.Entry<String, Object> e : puts.entrySet()) {
                            if (e.getValue() == null) data.remove(e.getKey());
                            else data.put(e.getKey(), e.getValue());
                        }
                    }
                }
            };
        }
    }
}

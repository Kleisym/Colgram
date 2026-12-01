package org.colgram.core;

public final class ColgramSessionHygieneTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void assertFalse(boolean cond, String msg) {
        if (cond) {
            throw new AssertionError(msg);
        }
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) {
        testVersionStrippingPreservingBuild();
        testSystemVersionNormalization();
        testDeviceModelBuilder();
        testDeviceTokenAndInstallerHygiene();
        testResolveConnectionIdentity();
        testLoopbackAndPrivateProxyDetection();
        testSingleEgressAndHysteresis();
        testBotApiIsolationAndRedaction();
        testReadReceiptPacing();
        testStableAndroidWebUa();
        testSettingsSummary();
        System.out.println("ColgramSessionHygieneTest PASSED");
    }

    private static void testVersionStrippingPreservingBuild() {
        assertEq(
                "12.10.6 (71129)",
                ColgramSessionHygiene.stripColgramVersionPreservingBuild("12.10.6-colgram.ci195 (71129)"),
                "Build code suffix must be preserved when stripping -colgram.*");
        assertEq(
                "12.10.6 (71129)",
                ColgramSessionHygiene.stripColgramVersionPreservingBuild("12.10.6-colgram.20261128-1135 (71129)"),
                "Timestamped -colgram tag must be stripped preserving build code");
        assertEq(
                "12.10.6",
                ColgramSessionHygiene.stripColgramVersionPreservingBuild("12.10.6-colgram.ci42"),
                "Version without build code strips -colgram cleanly");
        assertEq(
                "12.10.6 beta",
                ColgramSessionHygiene.stripColgramVersionPreservingBuild("12.10.6-colgram.ci195 beta"),
                "Beta tag preserved cleanly");
        assertEq(
                "12.10.6 (71129)",
                ColgramSessionHygiene.formatWireAppVersion("12.10.6-colgram.ci195", 71129),
                "formatWireAppVersion appends missing build code");
        assertEq(
                "12.10.6 (71129)",
                ColgramSessionHygiene.formatWireAppVersion("12.10.6 (71129)", 71129),
                "formatWireAppVersion avoids duplicate build code");
    }

    private static void testSystemVersionNormalization() {
        assertEq("SDK 34", ColgramSessionHygiene.normalizeAndroidSystemVersion("SDK 34 (Android 14)"), "Must strip parenthetical suffix");
        assertEq("SDK 35", ColgramSessionHygiene.normalizeAndroidSystemVersion("Android 15"), "Android release maps to SDK 35");
        assertEq("SDK 35", ColgramSessionHygiene.normalizeAndroidSystemVersion("SDK 35"), "SDK 35 stays unchanged");
        assertEq("SDK 33", ColgramSessionHygiene.normalizeAndroidSystemVersion("33 (Android 13)"), "Fallback numeric or empty");
        assertTrue(ColgramSessionHygiene.normalizeAndroidSystemVersion("").matches("^SDK \\d+$"), "Empty falls back to SDK <N>");
        assertTrue(ColgramSessionHygiene.normalizeAndroidSystemVersion("weird string").matches("^SDK \\d+$"), "Junk falls back to SDK <N>");
    }

    private static void testDeviceModelBuilder() {
        assertEq("samsung SM-S928B", ColgramSessionHygiene.buildRealDeviceModel("samsung", "SM-S928B"), "Real manufacturer+model");
        assertEq("Google Pixel 8 Pro", ColgramSessionHygiene.buildRealDeviceModel("Google", "Google Pixel 8 Pro"), "No duplicate manufacturer");
        assertEq("TECNO POVA 6 Neo", ColgramSessionHygiene.buildRealDeviceModel("Tecno", "TECNO POVA 6 Neo"), "No duplicate manufacturer case-insensitive");
        assertEq("Android unknown", ColgramSessionHygiene.buildRealDeviceModel("", ""), "Empty fallback");
    }

    private static void testDeviceTokenAndInstallerHygiene() {
        assertEq(
                ColgramSessionHygiene.UPSTREAM_FIREBASE_FAILED,
                ColgramSessionHygiene.sanitizeDeviceToken("__FIREBASE_DISABLED__"),
                "__FIREBASE_DISABLED__ must convert to upstream __FIREBASE_FAILED__");
        assertEq("", ColgramSessionHygiene.sanitizeDeviceToken("fcm-token-abc", true, false), "MaxAnonymity clears token if push off");
        assertEq("fcm-token-abc", ColgramSessionHygiene.sanitizeDeviceToken("fcm-token-abc", true, true), "MaxAnonymity preserves token if push on");

        assertEq("", ColgramSessionHygiene.resolveInstaller("com.android.vending", false, "org.colgram.messenger", true), "Standalone build cannot report Play Store installer");
        assertEq("", ColgramSessionHygiene.resolveInstaller("", true, "org.telegram.messenger", true), "Standalone build cannot fabricate com.android.vending under max anonymity");
        assertEq("com.android.vending", ColgramSessionHygiene.resolveInstaller("com.android.vending", false, "org.telegram.messenger", false), "Non-standalone keeps real installer");
    }

    private static void testResolveConnectionIdentity() {
        ColgramSessionHygiene.ConnectionIdentity honest = ColgramSessionHygiene.resolveConnectionIdentity(
                false, false,
                "samsung SM-S928B", "SDK 34 (Android 14)", "12.10.6-colgram.ci195 (71129)",
                "ru", "ru",
                "com.android.vending", "org.colgram.messenger", "AA:BB",
                "__FIREBASE_DISABLED__", 10800, 1,
                false, true,
                "Google Pixel 8 Pro", "SDK 35", "en", 2);
        assertEq("samsung SM-S928B", honest.deviceModel, "Cloak OFF uses real model");
        assertEq("SDK 34", honest.systemVersion, "Cloak OFF normalizes systemVersion");
        assertEq("12.10.6 (71129)", honest.appVersion, "Cloak OFF strips -colgram tag while keeping (71129)");
        assertEq("ru", honest.langCode, "Cloak OFF keeps real langCode");
        assertEq("ru", honest.systemLangCode, "Cloak OFF keeps real systemLangCode");
        assertEq("", honest.installer, "Standalone honest installer is empty");
        assertEq("__FIREBASE_FAILED__", honest.deviceToken, "Custom __FIREBASE_DISABLED__ sanitized");
        assertEq(10800, honest.timezoneOffset, "Timezone untouched when not maxAnonymity");
        assertTrue(honest.isValidWireIdentity(), "Honest standalone identity is wire-coherent");

        ColgramSessionHygiene.ConnectionIdentity cloaked = ColgramSessionHygiene.resolveConnectionIdentity(
                true, false,
                "samsung SM-S928B", "SDK 34", "12.10.6-colgram.ci195 (71129)",
                "ru", "ru",
                "", "org.colgram.messenger", "AA:BB",
                "", 10800, 1,
                false, true,
                "Xiaomi 24030PN60G", "SDK 35 (Android 15)", "en", 2);
        assertEq("Xiaomi 24030PN60G", cloaked.deviceModel, "Cloak ON uses preset hardware model");
        assertEq("SDK 35", cloaked.systemVersion, "Cloak ON normalizes spoofed SDK");
        assertEq("ru", cloaked.langCode, "Cloak ON preserves real langCode");
        assertEq("ru", cloaked.systemLangCode, "Cloak ON preserves real systemLangCode");
        assertEq(10800, cloaked.timezoneOffset, "Cloak ON preserves tz when maxAnonymity OFF");
        assertTrue(cloaked.isValidWireIdentity(), "Cloaked identity is wire-coherent");

        ColgramSessionHygiene.ConnectionIdentity maxAnon = ColgramSessionHygiene.resolveConnectionIdentity(
                true, true,
                "samsung SM-S928B", "SDK 34", "12.10.6-colgram.ci195 (71129)",
                "ru", "ru",
                "", "org.colgram.messenger", "AA:BB",
                "__FIREBASE_FAILED__", 10800, 1,
                false, true,
                "Nothing A065", "SDK 34", "en", 2);
        assertEq("org.telegram.messenger", maxAnon.packageId, "MaxAnonymity spoofs official packageId");
        assertEq("", maxAnon.certFingerprint, "MaxAnonymity scrubs cert fingerprint");
        assertEq("", maxAnon.deviceToken, "MaxAnonymity clears deviceToken when push disabled");
        assertEq(0, maxAnon.timezoneOffset, "MaxAnonymity zeros tz offset");
        assertEq("", maxAnon.installer, "Standalone maxAnonymity never fabricates com.android.vending");
        assertTrue(maxAnon.isValidWireIdentity(), "MaxAnonymity identity stays wire-coherent");
    }

    private static void testLoopbackAndPrivateProxyDetection() {
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("127.0.0.1"), "127.0.0.1 is loopback");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("127.0.1.5"), "127.x is loopback");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("::1"), "::1 is loopback");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("[::1]"), "[::1] is loopback");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("localhost"), "localhost is loopback");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("LOCALHOST"), "LOCALHOST is loopback");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("0.0.0.0"), "0.0.0.0 unspecified");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("10.1.2.3"), "RFC1918 10/8");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("192.168.0.1"), "RFC1918 192.168/16");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("172.16.0.1"), "RFC1918 172.16/12 lower");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("172.31.255.1"), "RFC1918 172.16/12 upper");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("169.254.1.2"), "Link-local");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("fc00::1"), "ULA IPv6");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("fe80::1"), "Link-local IPv6");
        assertTrue(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost(""), "Empty treated unsafe");

        assertFalse(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("1.1.1.1"), "Public IPv4");
        assertFalse(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("172.15.0.1"), "172.15 is public");
        assertFalse(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("172.32.0.1"), "172.32 is public");
        assertFalse(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("91.108.56.100"), "Telegram DC IP is public");
        assertFalse(ColgramSessionHygiene.isLoopbackOrPrivateProxyHost("relay.example.org"), "Public hostname");
    }

    private static void testSingleEgressAndHysteresis() {
        ColgramSessionHygiene.resetEgressForNetworkChange(10_000L);
        assertEq(ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS, ColgramSessionHygiene.getActiveEgressMode(), "Network change resets egress to local");

        assertFalse(ColgramSessionHygiene.shouldAllowL3RelayFallback(true, false, true, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Must not spill individual DC to public L3 relay while other Layer-1 DCs work");
        assertFalse(ColgramSessionHygiene.shouldAllowL3RelayFallback(true, true, false, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Must not cascade to public L3 relay when autoProxy opt-in is false");
        assertTrue(ColgramSessionHygiene.shouldAllowL3RelayFallback(true, true, true, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Allowed when ALL Layer-1 DCs failed and autoProxy opt-in is true");
        assertTrue(ColgramSessionHygiene.shouldAllowL3RelayFallback(true, false, false, ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY),
                "Allowed when already pinned to PINNED_L3_RELAY");
        assertTrue(ColgramSessionHygiene.shouldAllowL3RelayFallback(false, false, false, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Non-DC requests unrestricted here");
        assertFalse(ColgramSessionHygiene.shouldAllowL3RelayFallback(true, false, false, true, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Must not spill individual DC onto internal L3 relay while Layer-1 DCs work");
        assertTrue(ColgramSessionHygiene.shouldAllowL3RelayFallback(true, true, false, true, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Internal single-pinned encrypted L3 failover allowed when ALL Layer-1 DCs fail");
        assertFalse(ColgramSessionHygiene.shouldAllowL3RelayFallback(true, true, false, false, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS),
                "Blocked when neither autoProxy opt-in nor internal L3 rescue is allowed");
        assertTrue(ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, true),
                "Must allow direct recovery probe when pinned L3 relays fail");
        assertFalse(ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, false),
                "Must not probe when relays did not all fail");
        assertFalse(ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS, true),
                "Only breaks PINNED_L3_RELAY hysteresis deadlock");

        ColgramSessionHygiene.recordEgressMode(ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, "socks5:1.2.3.4:1080", 50_000L);
        assertEq(ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, ColgramSessionHygiene.getActiveEgressMode(), "Mode switches to PINNED_L3_RELAY");

        assertFalse(ColgramSessionHygiene.shouldRaceDirectAgainstL3Relay(ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, 50_000L, 60_000L, 1),
                "Never race direct against L3 while MTProto session is active");
        assertFalse(ColgramSessionHygiene.shouldRaceDirectAgainstL3Relay(ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, 50_000L, 90_000L, 0),
                "Never race direct inside 60s hysteresis window");
        assertTrue(ColgramSessionHygiene.shouldRaceDirectAgainstL3Relay(ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, 50_000L, 110_000L, 0),
                "Allowed after 60s hysteresis with zero active sessions");

        ColgramSessionHygiene.resetEgressForNetworkChange(120_000L);
        assertEq(ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS, ColgramSessionHygiene.getActiveEgressMode(), "Reset restores local egress");
    }

    private static void testBotApiIsolationAndRedaction() {
        String botUrl = "https://api.telegram.org/bot123456789:AAH_abcdefghijklmnopqrstuvwxyz12/getMe";
        assertTrue(ColgramSessionHygiene.isBotApiTokenUrl(botUrl), "Detects Bot API token URL");
        assertFalse(ColgramSessionHygiene.allowUntrustedRelayForUrl(botUrl), "Bot API token URL blocked from third-party relays");
        assertTrue(ColgramSessionHygiene.isBotApiHost("api.telegram.org"), "Bot API host detected");
        assertTrue(ColgramSessionHygiene.isBotApiHost("  API.TELEGRAM.ORG. "), "Bot API host normalized");
        assertFalse(ColgramSessionHygiene.isBotApiHost("kws2.web.telegram.org"), "WSS edge is not Bot API host");
        assertFalse(ColgramSessionHygiene.isBotApiHost(null), "Null is not Bot API host");

        String normalUrl = "https://core.telegram.org/bots/api";
        assertFalse(ColgramSessionHygiene.isBotApiTokenUrl(normalUrl), "Non-token URL allowed");
        assertTrue(ColgramSessionHygiene.allowUntrustedRelayForUrl(normalUrl), "Non-token URL permits relay");

        assertTrue(ColgramSessionHygiene.isSafeBotApiProxy(true, false, false), "Local DPI loopback proxy safe for Bot API");
        assertTrue(ColgramSessionHygiene.isSafeBotApiProxy(false, true, false), "Explicit user proxy safe for Bot API");
        assertFalse(ColgramSessionHygiene.isSafeBotApiProxy(false, false, true), "Auto-selected public relay unsafe for Bot API");
        assertFalse(ColgramSessionHygiene.isSafeBotApiProxy(false, true, true), "Auto-flagged proxy unsafe for Bot API");

        String redacted = ColgramSessionHygiene.redactBotToken("GET https://api.telegram.org/bot123456789:AAH_abcdefghijklmnopqrstuvwxyz12/getMe failed");
        assertFalse(redacted.contains("AAH_abcdefghijklmnopqrstuvwxyz12"), "Secret portion must be redacted");
        assertTrue(redacted.contains("bot123456789:<REDACTED>"), "Bot prefix preserved with <REDACTED>");
    }

    private static void testReadReceiptPacing() {
        ColgramSessionHygiene.resetReadReceiptPacingForTest();
        assertTrue(ColgramSessionHygiene.allowReadReceiptRpc(0, 10_000L), "Initial call allowed");
        assertFalse(ColgramSessionHygiene.allowReadReceiptRpc(0, 10_500L), "500ms later blocked by 2s pacing");
        assertFalse(ColgramSessionHygiene.allowReadReceiptRpc(0, 11_999L), "1999ms later blocked by 2s pacing");
        assertTrue(ColgramSessionHygiene.allowReadReceiptRpc(1, 10_500L), "Separate account allowed independently");
        assertTrue(ColgramSessionHygiene.allowReadReceiptRpc(0, 12_000L), "2000ms later allowed");
        ColgramSessionHygiene.resetReadReceiptPacingForTest();
    }

    private static void testStableAndroidWebUa() {
        String ua1 = ColgramSessionHygiene.getStableAndroidWebUa();
        String ua2 = ColgramSessionHygiene.getStableAndroidWebUa();
        assertEq(ua1, ua2, "Web UA must be stable process-wide");
        assertTrue(ua1.contains("Linux; Android "), "Must identify Android Linux");
        assertTrue(ua1.contains("Chrome/") && ua1.contains("Mobile Safari/"), "Must match Android Mobile Chrome");
        assertFalse(ua1.contains("Windows NT") || ua1.contains("Edg/") || ua1.contains("YaBrowser") || ua1.contains("iPhone OS"),
                "Must never spoof desktop Windows/Edge/YaBrowser or legacy iOS");

        assertTrue(ColgramSessionHygiene.buildStableAndroidWebUa(35).contains("Android 15;"), "SDK 35 maps to Android 15");
    }

    private static void testSettingsSummary() {
        String enHonest = ColgramSessionHygiene.getSettingsSummary(false, false, false, ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS);
        String ruMax = ColgramSessionHygiene.getSettingsSummary(true, true, true, ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY);
        assertTrue(enHonest.contains("Honest Identity") && enHonest.contains("Bot Isolated"), "EN summary complete");
        assertTrue(ruMax.contains("Макс. анонимность") && ruMax.contains("Единый L3-выход"), "RU summary complete");
    }
}

package org.colgram.core;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Pure-JVM unit tests for CG28 Track 1 fixes:
 *  - ColgramBase64 pure-Java RFC 4648 codec + ColgramMtprotoSecrets / ColgramBackupCodec
 *  - SocksUdpRelay RFC 1928 IPv4 & IPv6 framing with non-zero payload offset
 *  - ColgramBrowserRoutePolicy WARP/VPN up vs down & Max Anonymity LOCAL_DPI gating
 *  - ColgramSecurityPolicy WebRTC blocking decoupled from cloakEnabled
 *  - ColgramHttp cross-host Bearer stripping & HTTPS->HTTP redirect downgrade rejection
 *  - ColgramSubscriptionStore UA, untrusted relay block, & direct policy
 *  - ColgramLocalTranslator Max Anonymity fail-closed policy
 *  - ColgramPostButtonsStore userId-scoped keys & AAD isolation
 *  - Zero Set.of / List.of in ColgramNotificationFilter, ColgramSpamGuard, ColgramTempMailDiscovery, WireGuard
 */
public class ColgramCg28CrashPrivacyTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void testColgramBase64AndConsumers() {
        // RFC 4648 Section 10 test vectors
        String[][] vectors = {
                {"", ""},
                {"f", "Zg=="},
                {"fo", "Zm8="},
                {"foo", "Zm9v"},
                {"foob", "Zm9vYg=="},
                {"fooba", "Zm9vYmE="},
                {"foobar", "Zm9vYmFy"}
        };
        for (String[] vec : vectors) {
            byte[] raw = vec[0].getBytes(StandardCharsets.UTF_8);
            String enc = ColgramBase64.encodeToString(raw);
            checkEq(vec[1], enc, "RFC4648 encode '" + vec[0] + "'");
            byte[] dec = ColgramBase64.decode(enc);
            check(Arrays.equals(raw, dec), "RFC4648 decode '" + vec[0] + "'");

            String urlNoPad = ColgramBase64.encodeUrlNoPad(raw);
            check(!urlNoPad.contains("="), "encodeUrlNoPad omits '=' padding");
            check(Arrays.equals(raw, ColgramBase64.decodeUrl(urlNoPad)), "decodeUrl roundtrip '" + vec[0] + "'");
        }

        // Full 0..255 byte range ensuring '+', '/', '-', '_' handling
        byte[] allBytes = new byte[256];
        for (int i = 0; i < 256; i++) allBytes[i] = (byte) i;
        String std = ColgramBase64.encodeToString(allBytes);
        check(std.contains("+") && std.contains("/") && std.endsWith("=="), "std alphabet + padding");
        check(Arrays.equals(allBytes, ColgramBase64.decode(" \n" + std + "\r\n ")), "std decode tolerates whitespace");

        String urlNoPad = ColgramBase64.encodeUrlNoPad(allBytes);
        check(!urlNoPad.contains("+") && !urlNoPad.contains("/") && !urlNoPad.contains("="), "url no-pad alphabet");
        check(urlNoPad.contains("-") && urlNoPad.contains("_"), "url alphabet uses - and _");
        check(Arrays.equals(allBytes, ColgramBase64.decodeUrl(urlNoPad)), "url decode roundtrip 256B");

        boolean rejectedBadChar = false;
        try {
            ColgramBase64.decode("Zg$=");
        } catch (IllegalArgumentException expected) {
            rejectedBadChar = true;
        }
        check(rejectedBadChar, "invalid base64 char throws IllegalArgumentException");

        boolean rejectedBadLen = false;
        try {
            ColgramBase64.decode("A");
        } catch (IllegalArgumentException expected) {
            rejectedBadLen = true;
        }
        check(rejectedBadLen, "mod-4 == 1 base64 length throws IllegalArgumentException");

        // ColgramMtprotoSecrets via ColgramBase64 (base64url FakeTLS secret starting with 0xEE)
        byte[] secretBytes = new byte[24];
        secretBytes[0] = (byte) 0xee;
        for (int i = 1; i < 17; i++) secretBytes[i] = (byte) (i * 11);
        byte[] host = "vk.com".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(host, 0, secretBytes, 17, host.length);
        secretBytes[23] = 'x';
        String b64Secret = ColgramBase64.encodeUrlNoPad(secretBytes);
        check(ColgramMtprotoSecrets.isFakeTls(b64Secret), "MTProxy base64url FakeTLS decoded without java.util.Base64");
        String hex = ColgramMtprotoSecrets.canonicalHex(b64Secret);
        check(hex != null && hex.startsWith("ee") && hex.length() == 48, "MTProxy canonical hex valid");

        // ColgramBackupCodec Telethon StringSession roundtrip via ColgramBase64
        byte[] authKey = new byte[256];
        for (int i = 0; i < 256; i++) authKey[i] = (byte) ((i * 37) ^ 0x5A);
        ColgramBackupCodec.TgnetSessionInfo info = new ColgramBackupCodec.TgnetSessionInfo(
                2, false, "149.154.167.51", 443, authKey, 0L);
        String telethon = ColgramBackupCodec.toTelethonStringSession(info);
        check(telethon != null && telethon.startsWith("1") && telethon.length() == 353,
                "Telethon StringSession formatted via ColgramBase64");
        ColgramBackupCodec.TgnetSessionInfo parsed = ColgramBackupCodec.parseTelethonStringSession(telethon);
        check(parsed != null && parsed.dcId == 2 && "149.154.167.51".equals(parsed.dcAddress)
                && parsed.dcPort == 443 && Arrays.equals(authKey, parsed.authKeyPerm),
                "Telethon StringSession parsed back via ColgramBase64");
    }

    private static void testSocksUdpRelayFraming() throws Exception {
        // Simulate ColgramUdpTunnel.pumpFront(): body has a 10-byte prefix header before payload
        byte[] body = new byte[20];
        for (int i = 0; i < 10; i++) body[i] = (byte) (0xAA);
        byte[] expectedPayload = new byte[]{0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        System.arraycopy(expectedPayload, 0, body, 10, expectedPayload.length);

        InetAddress ipv4 = InetAddress.getByAddress(new byte[]{(byte) 162, (byte) 159, (byte) 192, 1});
        byte[] pkt4 = SocksUdpRelay.buildUdpPacket(body, 10, expectedPayload.length, ipv4, 2408);
        checkEq(10 + expectedPayload.length, pkt4.length, "IPv4 SOCKS5 UDP packet length = 10 + payload");
        checkEq((byte) 0x00, pkt4[0], "IPv4 RSV[0]=0");
        checkEq((byte) 0x00, pkt4[1], "IPv4 RSV[1]=0");
        checkEq((byte) 0x00, pkt4[2], "IPv4 FRAG=0");
        checkEq((byte) 0x01, pkt4[3], "IPv4 ATYP=0x01");
        checkEq((byte) 162, pkt4[4], "IPv4 addr[0]");
        checkEq((byte) 159, pkt4[5], "IPv4 addr[1]");
        checkEq((byte) 192, pkt4[6], "IPv4 addr[2]");
        checkEq((byte) 1, pkt4[7], "IPv4 addr[3]");
        checkEq((byte) ((2408 >>> 8) & 0xFF), pkt4[8], "IPv4 port hi");
        checkEq((byte) (2408 & 0xFF), pkt4[9], "IPv4 port lo");
        check(Arrays.equals(expectedPayload, Arrays.copyOfRange(pkt4, 10, pkt4.length)),
                "IPv4 payload copied from payloadOffset (not stripped header)");

        byte[] raw6 = new byte[16];
        raw6[0] = 0x26;
        raw6[1] = 0x06;
        raw6[15] = 0x01;
        InetAddress ipv6 = InetAddress.getByAddress(raw6);
        byte[] pkt6 = SocksUdpRelay.buildUdpPacket(body, 10, expectedPayload.length, ipv6, 443);
        checkEq(22 + expectedPayload.length, pkt6.length, "IPv6 SOCKS5 UDP packet length = 22 + payload");
        checkEq((byte) 0x00, pkt6[0], "IPv6 RSV[0]=0");
        checkEq((byte) 0x00, pkt6[1], "IPv6 RSV[1]=0");
        checkEq((byte) 0x00, pkt6[2], "IPv6 FRAG=0");
        checkEq((byte) 0x04, pkt6[3], "IPv6 ATYP=0x04");
        check(Arrays.equals(raw6, Arrays.copyOfRange(pkt6, 4, 20)), "IPv6 addr copied at [4..19]");
        checkEq((byte) ((443 >>> 8) & 0xFF), pkt6[20], "IPv6 port hi");
        checkEq((byte) (443 & 0xFF), pkt6[21], "IPv6 port lo");
        check(Arrays.equals(expectedPayload, Arrays.copyOfRange(pkt6, 22, pkt6.length)),
                "IPv6 payload copied from payloadOffset");
    }

    private static void testBrowserRoutePolicyWarpVpn() {
        // WARP up -> proxyRule is null, tunnelUp is true, MUST be allowed even under strict + maxAnon
        ColgramBrowserRoutePolicy.Decision warpUp = ColgramBrowserRoutePolicy.evaluate(
                ColgramBrowserRoutePolicy.Mode.WARP, 0, true, false, 0, false, false, true);
        check(warpUp.proxyRule == null && warpUp.tunnelUp, "WARP up has null proxyRule & tunnelUp=true");
        check(ColgramBrowserRoutePolicy.usesSystemTunnel(warpUp), "WARP up usesSystemTunnel=true");
        check(ColgramBrowserRoutePolicy.isRouteAllowed(warpUp, true, false), "WARP up allowed under strict");
        check(ColgramBrowserRoutePolicy.isRouteAllowed(warpUp, true, true), "WARP up allowed under maxAnon");

        // WARP down -> MUST fail closed
        ColgramBrowserRoutePolicy.Decision warpDown = ColgramBrowserRoutePolicy.evaluate(
                ColgramBrowserRoutePolicy.Mode.WARP, 0, false, false, 0, false, false, true);
        check(!warpDown.tunnelUp, "WARP down has tunnelUp=false");
        check(!ColgramBrowserRoutePolicy.usesSystemTunnel(warpDown), "WARP down usesSystemTunnel=false");
        check(!ColgramBrowserRoutePolicy.isRouteAllowed(warpDown, false, false), "WARP down fails closed");
        check(!ColgramBrowserRoutePolicy.isRouteAllowed(warpDown, true, true), "WARP down fails closed under maxAnon");

        // Subscription VPN up vs down
        ColgramBrowserRoutePolicy.Decision vpnUp = ColgramBrowserRoutePolicy.evaluate(
                ColgramBrowserRoutePolicy.Mode.VPN, 0, false, true, 0, false, false, true);
        check(ColgramBrowserRoutePolicy.usesSystemTunnel(vpnUp), "VPN up usesSystemTunnel=true");
        check(ColgramBrowserRoutePolicy.isRouteAllowed(vpnUp, true, true), "VPN up allowed under strict+maxAnon");

        ColgramBrowserRoutePolicy.Decision vpnDown = ColgramBrowserRoutePolicy.evaluate(
                ColgramBrowserRoutePolicy.Mode.VPN, 0, false, false, 0, false, false, true);
        check(!ColgramBrowserRoutePolicy.usesSystemTunnel(vpnDown), "VPN down usesSystemTunnel=false");
        check(!ColgramBrowserRoutePolicy.isRouteAllowed(vpnDown, false, false), "VPN down fails closed");
        check(!ColgramBrowserRoutePolicy.isRouteAllowed(vpnDown, true, true), "VPN down fails closed under maxAnon");

        // LOCAL_DPI up: allowed under normal strict, DISALLOWED under Max Anonymity (real ISP IP exit)
        ColgramBrowserRoutePolicy.Decision dpiUp = ColgramBrowserRoutePolicy.evaluate(
                ColgramBrowserRoutePolicy.Mode.LOCAL_DPI, 10801, false, false, 0, false, false, true);
        check(ColgramBrowserRoutePolicy.isRouteAllowed(dpiUp, true, false), "LOCAL_DPI up allowed under strict");
        check(!ColgramBrowserRoutePolicy.isRouteAllowed(dpiUp, true, true), "LOCAL_DPI blocked under maxAnon");
    }

    private static void testSecurityPolicyWebRtcDecoupled() {
        // Cloak OFF + WebRTC block ON -> emits WebRTC block without device cloak
        String rtcOnlyJs = ColgramSecurityPolicy.buildWebViewSpoofJs(
                "Google Pixel 9 Pro", "SDK 35 (Android 15)", false, false, true);
        check(rtcOnlyJs.contains("RTCPeerConnection") && rtcOnlyJs.contains("webkitRTCPeerConnection"),
                "WebRTC blocked when cloak=false and blockWebRtc=true");
        check(!rtcOnlyJs.contains("userAgentData"), "device cloak NOT injected when cloak=false");
        check(!rtcOnlyJs.contains("getTimezoneOffset"), "UTC tz NOT injected when maskTimezoneUtc=false");

        // Cloak OFF + UTC ON + WebRTC ON
        String rtcAndUtcJs = ColgramSecurityPolicy.buildWebViewSpoofJs(
                "Google Pixel 9 Pro", "SDK 35 (Android 15)", false, true, true);
        check(rtcAndUtcJs.contains("RTCPeerConnection") && rtcAndUtcJs.contains("getTimezoneOffset"),
                "WebRTC + UTC injected when cloak=false, maskTimezoneUtc=true, blockWebRtc=true");
        check(!rtcAndUtcJs.contains("userAgentData"), "device cloak still omitted when cloak=false");

        // All OFF -> empty
        checkEq("", ColgramSecurityPolicy.buildWebViewSpoofJs(
                "Google Pixel 9 Pro", "SDK 35 (Android 15)", false, false, false),
                "all disabled returns empty JS");
    }

    private static void testHttpCrossHostBearerAndDowngrade() throws Exception {
        URL origin = new URL("https://api.mail.tm/messages");
        URL sameOriginPath = new URL("https://api.mail.tm:443/v2/messages");
        URL diffHost = new URL("https://cdn.other-domain.test/messages");
        URL diffPort = new URL("https://api.mail.tm:8443/messages");
        URL downgraded = new URL("http://api.mail.tm/messages");

        check(!ColgramHttp.isRedirectDowngrade(origin, sameOriginPath), "https->https not downgrade");
        check(ColgramHttp.isSameOrigin(origin, sameOriginPath), "explicit 443 matches default https port");
        checkEq("jwt-secret-123", ColgramHttp.bearerForRedirect(origin, sameOriginPath, "jwt-secret-123"),
                "same-origin redirect keeps Bearer");

        check(!ColgramHttp.isSameOrigin(origin, diffHost), "different host is cross-origin");
        checkEq(null, ColgramHttp.bearerForRedirect(origin, diffHost, "jwt-secret-123"),
                "cross-host redirect strips Bearer");

        check(!ColgramHttp.isSameOrigin(origin, diffPort), "different port is cross-origin");
        checkEq(null, ColgramHttp.bearerForRedirect(origin, diffPort, "jwt-secret-123"),
                "cross-port redirect strips Bearer");

        check(ColgramHttp.isRedirectDowngrade(origin, downgraded), "https->http detected as downgrade");
        checkEq(null, ColgramHttp.bearerForRedirect(origin, downgraded, "jwt-secret-123"),
                "downgrade strips Bearer");
    }

    private static void testSubscriptionAndTranslatorPolicies() {
        String subUa = ColgramSubscriptionStore.userAgent();
        checkEq(ColgramSessionHygiene.getStableAndroidWebUa(), subUa,
                "Subscription UA matches standard Android Web UA");
        check(!subUa.toLowerCase(java.util.Locale.US).contains("colgram"),
                "Subscription UA has no Colgram fingerprint");
        check(!ColgramSubscriptionStore.allowUntrustedRelays(),
                "Subscription store never permits scraped/Worker relays");
        check(!ColgramSubscriptionStore.canOpenWithoutProxy(true, true, false, true),
                "Subscription maxAnon fails closed without external VPN");
        check(ColgramSubscriptionStore.canOpenWithoutProxy(true, true, true, false),
                "Subscription maxAnon allows active external VPN");
        check(!ColgramSubscriptionStore.canOpenWithoutProxy(false, true, false, false),
                "Subscription strict rejects unpinned direct without DoH/VPN");
        check(ColgramSubscriptionStore.canOpenWithoutProxy(false, true, false, true),
                "Subscription strict allows DoH-pinned HTTPS when maxAnon=false");

        Proxy localDpi = new Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", 10808));
        Proxy extSocks = new Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("198.51.100.10", 1080));
        check(!ColgramLocalTranslator.isProxyAllowedUnderPolicy(Proxy.NO_PROXY, true, false),
                "Translator blocks NO_PROXY under maxAnon without external VPN");
        check(!ColgramLocalTranslator.isProxyAllowedUnderPolicy(localDpi, true, false),
                "Translator blocks local 127.0.0.1 DPI SOCKS under maxAnon without external VPN");
        check(ColgramLocalTranslator.isProxyAllowedUnderPolicy(extSocks, true, false),
                "Translator allows external SOCKS5 under maxAnon");
        check(ColgramLocalTranslator.isProxyAllowedUnderPolicy(Proxy.NO_PROXY, true, true),
                "Translator allows active external VPN under maxAnon");
    }

    private static void testPostButtonsStoreUserScoping() throws Exception {
        checkEq("bot_record_global_u101", ColgramPostButtonsStore.globalBotKey(101L), "scoped global key");
        checkEq("bot_record_dialog_u101_-100555",
                ColgramPostButtonsStore.channelBotKey(101L, -100555L), "scoped dialog key");
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) key[i] = (byte) (i + 7);
        ColgramPostButtonsStore.BotRecord rec = new ColgramPostButtonsStore.BotRecord(
                "123456789:AAH_test_valid_token_0123456789abcdef", 123456789L, "posterbot", "Poster", 1000L, false);
        String enc = ColgramPostButtonsStore.encryptBotRecord(key, rec, ColgramPostButtonsStore.aadForGlobalBot(101L));
        ColgramPostButtonsStore.BotRecord ok = ColgramPostButtonsStore.decryptBotRecord(
                key, enc, ColgramPostButtonsStore.aadForGlobalBot(101L), false);
        check(ok != null && rec.token.equals(ok.token), "decrypt succeeds with matching userId AAD");

        boolean failedCrossAccount = false;
        try {
            ColgramPostButtonsStore.decryptBotRecord(
                    key, enc, ColgramPostButtonsStore.aadForGlobalBot(202L), false);
        } catch (GeneralSecurityException expected) {
            failedCrossAccount = true;
        }
        check(failedCrossAccount, "cross-userId AAD rejected by AES-GCM");
    }

    private static void testApi24NoSetOfListOf() throws Exception {
        // Trigger <clinit> on all three API 24-fixed core classes
        check(ColgramNotificationFilter.supportsPackage("org.colgram.messenger"),
                "ColgramNotificationFilter <clinit> succeeds without Set.of");
        check(!ColgramNotificationFilter.supportsPackage("com.example.other"),
                "ColgramNotificationFilter rejects unknown package");
        ColgramSpamGuard.NormalizedResult spamCheck = ColgramSpamGuard.normalizeText("Привет, как дела?");
        check(spamCheck != null, "ColgramSpamGuard <clinit> succeeds without Set.of");
        checkEq("482910", ColgramTempMailDiscovery.extractOtp("Code", "Your verification code: 482910"),
                "ColgramTempMailDiscovery <clinit> succeeds without Set.of");

        // Source-level verification that none of the fixed API 24-29 files use Set.of / List.of / java.util.Base64
        String[] noSetOfFiles = {
                "colgram-core/src/main/java/org/colgram/core/ColgramNotificationFilter.java",
                "colgram-core/src/main/java/org/colgram/core/ColgramSpamGuard.java",
                "colgram-core/src/main/java/org/colgram/core/ColgramTempMailDiscovery.java",
                "vendor/colgram-wireguard/src/main/java/com/wireguard/config/Interface.java",
                "vendor/colgram-wireguard/src/main/java/com/wireguard/android/backend/WgQuickBackend.java"
        };
        for (String rel : noSetOfFiles) {
            if (Files.isRegularFile(Paths.get(rel))) {
                String src = new String(Files.readAllBytes(Paths.get(rel)), StandardCharsets.UTF_8);
                check(!src.contains("Set.of("), rel + " must not contain Set.of(");
                check(!src.contains("List.of("), rel + " must not contain List.of(");
            }
        }
        String[] noJavaBase64Files = {
                "colgram-core/src/main/java/org/colgram/core/ColgramBase64.java",
                "colgram-core/src/main/java/org/colgram/core/ColgramMtprotoSecrets.java",
                "colgram-core/src/main/java/org/colgram/core/ColgramBackupCodec.java"
        };
        for (String rel : noJavaBase64Files) {
            if (Files.isRegularFile(Paths.get(rel))) {
                String src = new String(Files.readAllBytes(Paths.get(rel)), StandardCharsets.UTF_8);
                // Ignore comments when checking for java.util.Base64 / android.util.Base64 imports or usages
                String noComments = src.replaceAll("/\\*.*?\\*/", "").replaceAll("(?s)/\\*.*?\\*/", "")
                        .replaceAll("//[^\n]*", "");
                check(!noComments.contains("java.util.Base64"), rel + " must not use java.util.Base64");
                check(!noComments.contains("android.util.Base64"), rel + " must not use android.util.Base64");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        testColgramBase64AndConsumers();
        testSocksUdpRelayFraming();
        testBrowserRoutePolicyWarpVpn();
        testSecurityPolicyWebRtcDecoupled();
        testHttpCrossHostBearerAndDowngrade();
        testSubscriptionAndTranslatorPolicies();
        testPostButtonsStoreUserScoping();
        testApi24NoSetOfListOf();
        System.out.println("ColgramCg28CrashPrivacyTest: ALL PASSED");
    }
}

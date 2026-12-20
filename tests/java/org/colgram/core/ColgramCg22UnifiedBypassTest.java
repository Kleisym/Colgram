package org.colgram.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Pure-JVM verification suite for CG22 unified bypass, all-apps VPN safety,
 * unified user-facing statuses, and zero-nag lifecycle policies.
 */
public final class ColgramCg22UnifiedBypassTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg22UnifiedBypassTest failed [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            testCellularTimeoutsAndThreeStrikeWsPolicy();
            testSystemWideNonTelegramNeverRoutesToL3Relay();
            testOwnVpnIsExcludedFromOverlayVpnAcrossStates();
            testComplementaryIpv4RoutesExcludeLanForApiBelow33();
            testUnifiedUserStatusPrecedenceAndPlainLabels();
            testOfferBatteryExemptionOnceIsNoOp();
            System.out.println("ColgramCg22UnifiedBypassTest PASSED (" + checks + " checks)");
        } finally {
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramDpiBypass.onDirectLayer1Success();
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }

    private static void testCellularTimeoutsAndThreeStrikeWsPolicy() throws Exception {
        Method firstReply = ColgramDpiBypass.class.getDeclaredMethod("firstReplyTimeoutMs");
        firstReply.setAccessible(true);
        Method dialBudget = ColgramDpiBypass.class.getDeclaredMethod("telegramDialBudgetMs");
        dialBudget.setAccessible(true);

        ColgramDpiBypass.setCellularNetwork(true);
        check(((Number) firstReply.invoke(null)).intValue() == 1800,
                "Cellular first-reply timeout must be 1800ms");
        check(((Number) dialBudget.invoke(null)).intValue() == 2400,
                "Cellular Telegram dial budget must be 2400ms");

        ColgramDpiBypass.setCellularNetwork(false);
        check(((Number) firstReply.invoke(null)).intValue() == 750,
                "Wi-Fi first-reply timeout stays 750ms");
        check(((Number) dialBudget.invoke(null)).intValue() == 1100,
                "Wi-Fi Telegram dial budget stays 1100ms");

        // On cellular with rawReplied == 0, rawFailed 1 & 2 must keep ByeDPI cycling; >= 3 defers to WSS
        check(!ColgramDpiBypass.shouldSkipRawForWs(false, true, true, false, false, false, true, 1, 0, true),
                "Cellular 1st failure must keep raw ByeDPI active");
        check(!ColgramDpiBypass.shouldSkipRawForWs(false, true, true, false, false, false, true, 2, 0, true),
                "Cellular 2nd failure must keep raw ByeDPI active");
        check(ColgramDpiBypass.shouldSkipRawForWs(false, true, true, false, false, false, true, 3, 0, true),
                "Cellular 3rd failure with 0 replies allows WSS fast-path");
        check(!ColgramDpiBypass.shouldSkipRawForWs(false, true, true, false, false, false, true, 3, 1, true),
                "Cellular with prior raw reply keeps raw active even at rawFailed=3");
        // Overlay active keeps non-DC135 protected without prematurely skipping raw solely on wsWorked
        check(!ColgramDpiBypass.shouldSkipRawForWs(false, true, false, false, false, true, true, 0, 0, false),
                "overlayActive suppresses non-DC135 WS fast-path jump");
    }

    private static void testSystemWideNonTelegramNeverRoutesToL3Relay() {
        check(!ColgramDpiBypass.isL3RelayEligibleForRequest(
                        false, true, false, false, "www.youtube.com", 443, true),
                "System-wide non-Telegram app traffic must NEVER enter L3 relay cascade");
        check(ColgramDpiBypass.isL3RelayEligibleForRequest(
                        false, true, true, false, "149.154.167.51", 443, true),
                "System-wide Telegram traffic remains eligible when Telegram L3 fallback is permitted");
        check(!ColgramDpiBypass.isL3RelayEligibleForRequest(
                        true, false, false, false, "www.youtube.com", 443, false),
                "Overlay VPN suppresses L3 relay eligibility");
        check(ColgramDpiBypass.isL3RelayEligibleForRequest(
                        false, false, false, false, "www.youtube.com", 443, false),
                "In-app non-system-wide HTTPS remains eligible on strict L3 networks");
        check(!ColgramDpiBypass.isTelegramDcIp("youtube.com"),
                "Non-Telegram host must not be classified as Telegram DC IP");
        check(ColgramDpiBypass.isTelegramDcIp("149.154.167.51"),
                "Official DC IP is classified as Telegram DC IP");
    }

    private static void testOwnVpnIsExcludedFromOverlayVpnAcrossStates() throws Exception {
        check(ColgramDpiBypass.isOverlayVpnActive(true, false, false), "WARP active => overlayActive");
        check(ColgramDpiBypass.isOverlayVpnActive(false, false, true), "External VPN => overlayActive");
        check(!ColgramDpiBypass.isOverlayVpnActive(false, true, true),
                "Own colgram-system-dpi TUN must NOT classify as external overlay VPN");
        check(!ColgramDpiBypass.isOverlayVpnActive(false, false, false),
                "Plain interface without VPN => not overlayActive");
        check(!ColgramDpiBypass.isOverlayVpnActive(false, true, false),
                "Own System-DPI in starting/stopping/pre-TUN state => not overlayActive");

        // Mutable volatile dualStack field and setDualStack(boolean) exist for dynamic IPv6 transitions
        Field dsField = ColgramDpiBypass.CallListener.class.getDeclaredField("dualStack");
        int mods = dsField.getModifiers();
        check(java.lang.reflect.Modifier.isVolatile(mods) && !java.lang.reflect.Modifier.isFinal(mods),
                "CallListener.dualStack must be mutable volatile");
        Method setDs = ColgramDpiBypass.CallListener.class.getDeclaredMethod("setDualStack", boolean.class);
        check(setDs.getReturnType() == void.class,
                "CallListener.setDualStack(boolean) signature present");
    }

    private static long ipv4ToLong(String ip) {
        String[] parts = ip.split("\\.", -1);
        long v = 0L;
        for (String p : parts) v = (v << 8) | Integer.parseInt(p);
        return v;
    }

    private static boolean cidrsContainIp(List<String> cidrs, String ip) {
        long target = ipv4ToLong(ip);
        for (String cidr : cidrs) {
            String[] sp = cidr.split("/");
            long base = ipv4ToLong(sp[0]);
            int prefix = Integer.parseInt(sp[1]);
            long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            if ((target & mask) == (base & mask)) return true;
        }
        return false;
    }

    private static void testComplementaryIpv4RoutesExcludeLanForApiBelow33() {
        List<String> defaultRoute = ColgramProfileBuilder.computeComplementaryIpv4Routes(null);
        check(defaultRoute.size() == 1 && "0.0.0.0/0".equals(defaultRoute.get(0)),
                "Null exclusions map to full 0.0.0.0/0");

        String[] excludes = ColgramProfileBuilder.systemDpiRouteExcludeCidrs(false);
        List<String> routes = ColgramProfileBuilder.computeComplementaryIpv4Routes(excludes);
        check(!routes.isEmpty() && !routes.contains("0.0.0.0/0"),
                "Complementary IPv4 routes split around RFC1918/LAN/multicast: count=" + routes.size());

        for (String lanIp : new String[]{"10.0.0.1", "10.255.255.254",
                "169.254.1.1", "172.16.0.1", "172.31.255.254", "192.168.1.1", "224.0.0.251"}) {
            check(!cidrsContainIp(routes, lanIp), "Excluded LAN/multicast IP must NOT be routed: " + lanIp);
        }
        String[] withLoopback = new String[excludes.length + 1];
        System.arraycopy(excludes, 0, withLoopback, 0, excludes.length);
        withLoopback[excludes.length] = "127.0.0.0/8";
        List<String> routesNoLoopback = ColgramProfileBuilder.computeComplementaryIpv4Routes(withLoopback);
        check(!cidrsContainIp(routesNoLoopback, "127.0.0.1"),
                "Loopback 127.0.0.1 must NOT be routed when 127.0.0.0/8 is excluded");
        for (String pubIp : new String[]{"1.1.1.1", "8.8.8.8", "149.154.167.51", "142.250.74.46"}) {
            check(cidrsContainIp(routes, pubIp), "Public IP must stay routed through TUN: " + pubIp);
            check(cidrsContainIp(routesNoLoopback, pubIp), "Public IP must stay routed with loopback excluded: " + pubIp);
        }

        // API < 33 complementary routes must still carry 172.19.0.2/32 (TUN DNS) & 172.19.0.0/30
        // while excluding the rest of RFC1918 172.16.0.0/12.
        List<String> routesWithTunDns = ColgramProfileBuilder.computeComplementaryIpv4Routes(
                withLoopback, new String[]{"172.19.0.1/30", "172.19.0.2/32"});
        check(cidrsContainIp(routesWithTunDns, "172.19.0.1"),
                "API < 33 routes must include TUN address 172.19.0.1");
        check(cidrsContainIp(routesWithTunDns, "172.19.0.2"),
                "API < 33 routes must include TUN DNS server 172.19.0.2");
        for (String restRfc1918 : new String[]{"172.16.0.1", "172.19.0.5", "172.31.255.254",
                "10.0.0.1", "127.0.0.1", "169.254.1.1", "192.168.1.1", "224.0.0.251"}) {
            check(!cidrsContainIp(routesWithTunDns, restRfc1918),
                    "Rest of RFC1918/LAN/multicast remains excluded alongside 172.19.0.2: " + restRfc1918);
        }
        for (String cidr : routesWithTunDns) {
            String[] sp = cidr.split("/");
            int prefix = Integer.parseInt(sp[1]);
            long base = ipv4ToLong(sp[0]);
            long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            check((base & ~mask & 0xFFFFFFFFL) == 0L,
                    "Complementary CIDR must have zero host bits: " + cidr);
        }
    }

    private static void testUnifiedUserStatusPrecedenceAndPlainLabels() throws Exception {
        check("WARP".equals(ColgramDpiBypass.unifiedUserStatus(true, true, true, true)),
                "WARP takes top user status precedence");
        check("VPN".equals(ColgramDpiBypass.unifiedUserStatus(true, true, false, true)),
                "External VPN takes precedence over System-DPI and proxy");
        check("ПРОКСИ".equals(ColgramDpiBypass.unifiedUserStatus(false, false, false, true)),
                "User proxy displays ПРОКСИ");

        Field boundField = ColgramDpiBypass.class.getDeclaredField("bound");
        boundField.setAccessible(true);
        Field sfField = ColgramDpiBypass.class.getDeclaredField("strategyFound");
        sfField.setAccessible(true);
        boolean prevBound = boundField.getBoolean(null);
        boolean prevSf = sfField.getBoolean(null);
        try {
            boundField.setBoolean(null, false);
            check("ПОДКЛЮЧЕНИЕ".equals(ColgramDpiBypass.unifiedUserStatus(false, false, false, false)),
                    "Unbound direct mode reports ПОДКЛЮЧЕНИЕ");

            boundField.setBoolean(null, true);
            check("ВСЕ ПРИЛОЖЕНИЯ".equals(ColgramDpiBypass.unifiedUserStatus(true, false, false, false)),
                    "Bound system-wide active reports ВСЕ ПРИЛОЖЕНИЯ");
            ColgramDpiBypass.onDirectLayer1Success();
            sfField.setBoolean(null, true);
            check("АКТИВЕН".equals(ColgramDpiBypass.unifiedUserStatus(false, false, false, false)),
                    "Bound active direct bypass reports АКТИВЕН");
        } finally {
            boundField.setBoolean(null, prevBound);
            sfField.setBoolean(null, prevSf);
        }
    }

    private static void testOfferBatteryExemptionOnceIsNoOp() {
        ColgramPowerGuard.offerBatteryExemptionOnce(null);
    }
}

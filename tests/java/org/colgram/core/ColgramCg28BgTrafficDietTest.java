package org.colgram.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-JVM regression tests for CG28 Background Metered Traffic Diet (#995/#996):
 * - ColgramBootJobService background cellular catalog suppression (while preserving outage/L3/autoProxy)
 * - ColgramProxyManager background cellular catalog/feed/sweep suppression
 * - ColgramProxyManager gzip feed decoding + byte-budget enforcement (anti-gzip-bomb)
 * - ColgramTelegramWsBridge & ColgramDohResolver background cellular bulk DNS refresh gating
 */
public final class ColgramCg28BgTrafficDietTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg28BgTrafficDietTest failed [" + checks + "]: " + msg);
        }
    }

    private static byte[] gzip(String text) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return baos.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        testBootJobBackgroundCellularCatalogGate();
        testProxyManagerBackgroundCellularCatalogGate();
        testProxyManagerGzipDecodeAndBudget();
        testWsBridgeAndDohBulkRefreshGates();
        System.out.println("ColgramCg28BgTrafficDietTest: " + checks + " checks PASS");
    }

    private static void testBootJobBackgroundCellularCatalogGate() {
        check(ColgramBootJobService.shouldSuppressBackgroundCellularCatalog(
                        false, true, true, true, false),
                "BG + cellular + localHealthy + connected + !autoProxy MUST suppress catalog scrape");
        check(!ColgramBootJobService.shouldSuppressBackgroundCellularCatalog(
                        true, true, true, true, false),
                "Foreground cellular MUST NOT suppress catalog scrape");
        check(!ColgramBootJobService.shouldSuppressBackgroundCellularCatalog(
                        false, false, true, true, false),
                "Background Wi-Fi MUST NOT suppress catalog scrape");
        check(!ColgramBootJobService.shouldSuppressBackgroundCellularCatalog(
                        false, true, true, false, false),
                "Disconnected Telegram on BG cellular MUST run recovery/catalog");
        check(!ColgramBootJobService.shouldSuppressBackgroundCellularCatalog(
                        false, true, false, true, false),
                "Unhealthy local bypass / L3 on BG cellular MUST NOT suppress catalog");
        check(!ColgramBootJobService.shouldSuppressBackgroundCellularCatalog(
                        false, true, true, true, true),
                "Explicit autoProxyEnabled=true MUST NOT suppress catalog");

        // Integrated with 9-arg shouldSkipBackgroundJob: suppressing needCatalogDiscovery skips BG job cleanly
        boolean suppressed = ColgramBootJobService.shouldSuppressBackgroundCellularCatalog(
                false, true, true, true, false);
        boolean needCatalog = true && !suppressed;
        check(ColgramBootJobService.shouldSkipBackgroundJob(
                        false, false, true, true, true, false, needCatalog, true, true),
                "Suppressed BG cellular catalog lets shouldSkipBackgroundJob return true while connected");
        check(!ColgramBootJobService.shouldSkipBackgroundJob(
                        false, false, true, true, false, false, false, true, true),
                "Disconnected alwaysBg still runs recovery even when catalog suppressed");
    }

    private static void testProxyManagerBackgroundCellularCatalogGate() {
        check(ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        false, false, true, true, true, false, false),
                "BG + !manual + cellular + connected + bound + !strictL3 + !autoProxy MUST suppress");
        check(!ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        false, true, true, true, true, false, false),
                "Manual scan MUST NEVER be suppressed");
        check(!ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        true, false, true, true, true, false, false),
                "Foreground MUST NOT be suppressed");
        check(!ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        false, false, false, true, true, false, false),
                "Wi-Fi MUST NOT be suppressed");
        check(!ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        false, false, true, false, true, false, false),
                "Disconnected Telegram MUST NOT be suppressed");
        check(!ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        false, false, true, true, false, false, false),
                "Unbound local DPI MUST NOT be suppressed");
        check(!ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        false, false, true, true, true, true, false),
                "Strict L3 whitelist MUST NOT be suppressed");
        check(!ColgramProxyManager.shouldSuppressBackgroundCellularCatalogWork(
                        false, false, true, true, true, false, true),
                "autoProxyEnabled=true MUST NOT be suppressed");
    }

    private static void testProxyManagerGzipDecodeAndBudget() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            sb.append("https://t.me/proxy?server=198.51.100.")
                    .append((i % 200) + 1)
                    .append("&port=443&secret=ee1234567890abcdef1234567890abcdef\n");
        }
        String sample = sb.toString();
        byte[] plain = sample.getBytes(StandardCharsets.UTF_8);
        byte[] gz = gzip(sample);
        check(gz.length * 4 < plain.length,
                "gzip sample feed shrinks >4x (" + plain.length + " -> " + gz.length + ")");

        check(sample.equals(ColgramProxyManager.decodeFeedBytesMaybeGzip(plain, false, plain.length + 16)),
                "plain feed decode round-trips verbatim");
        check(sample.equals(ColgramProxyManager.decodeFeedBytesMaybeGzip(gz, true, plain.length + 16)),
                "gzip feed decode round-trips verbatim");
        check("".equals(ColgramProxyManager.decodeFeedBytesMaybeGzip(null, true, 1024)),
                "null bytes decode to empty string");
        check("".equals(ColgramProxyManager.decodeFeedBytesMaybeGzip(new byte[0], false, 1024)),
                "empty bytes decode to empty string");

        boolean plainThrew = false;
        try {
            ColgramProxyManager.decodeFeedBytesMaybeGzip(plain, false, 128);
        } catch (IOException expected) {
            plainThrew = true;
        }
        check(plainThrew, "plain feed exceeding maxBytes throws IOException");

        boolean gzBombThrew = false;
        try {
            ColgramProxyManager.decodeFeedBytesMaybeGzip(gz, true, 1024);
        } catch (IOException expected) {
            gzBombThrew = true;
        }
        check(gzBombThrew, "gzip payload expanding past maxBytes throws IOException");
    }

    private static void testWsBridgeAndDohBulkRefreshGates() {
        check(ColgramTelegramWsBridge.shouldSkipBackgroundCellularBulkDnsRefresh(false, true, true),
                "WS bridge skips 20-host bulk DNS refresh on BG cellular when endpoints exist");
        check(!ColgramTelegramWsBridge.shouldSkipBackgroundCellularBulkDnsRefresh(true, true, true),
                "WS bridge allows bulk DNS refresh in foreground");
        check(!ColgramTelegramWsBridge.shouldSkipBackgroundCellularBulkDnsRefresh(false, false, true),
                "WS bridge allows bulk DNS refresh on Wi-Fi");
        check(!ColgramTelegramWsBridge.shouldSkipBackgroundCellularBulkDnsRefresh(false, true, false),
                "WS bridge allows refresh when no cached/fallback endpoints exist");

        check(ColgramDohResolver.shouldSkipBulkPrefetchOnBackgroundCellular(false, true, true),
                "DoH skips bulk critical-host prefetch on BG cellular with warm cache");
        check(!ColgramDohResolver.shouldSkipBulkPrefetchOnBackgroundCellular(true, true, true),
                "DoH allows critical-host prefetch in foreground");
        check(!ColgramDohResolver.shouldSkipBulkPrefetchOnBackgroundCellular(false, false, true),
                "DoH allows critical-host prefetch on Wi-Fi");
        check(!ColgramDohResolver.shouldSkipBulkPrefetchOnBackgroundCellular(false, true, false),
                "DoH allows critical-host prefetch on cold cache");
    }
}

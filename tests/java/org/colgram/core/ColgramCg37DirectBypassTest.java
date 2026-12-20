package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-JVM verification suite for Colgram CG37 Track 2 — True Direct NetPulse-Grade On-Device Bypass:
 * 1. Multi-frame fragmented WS reads (FIN=0 + opcode=0x00 + FIN=1 + interleaved 0x9 Ping -> 0x8A Pong)
 *    and large >64 KB (16-bit 126) / >128 KB (64-bit 127) frames over partial-chunk streams round-trip
 *    bit-exact with SoTimeout(0) enforced on both ssl & raw sockets.
 * 2. Zero silent fallback to external MTProxy / L3 catalog relays when local direct bypass is active.
 * 3. Stable loopback port (127.0.0.1:9876) across Wi-Fi <-> Cellular transport switches, hot pool
 *    wipe on transport change, sub-200ms parallel DC2+DC4 hot prewarm, parallel sticky-first race,
 *    and targeted Main-DC wedged-Updating (>8s 0 RX) TCP-RST recovery that leaves healthy sessions intact.
 * 4. DC1/DC3/DC5 strictly NEVER routed to 149.154.167.220 (even when deprioritized or poisoned).
 * 5. NetPulse PC parity: PQ X25519MLKEM768 + PSK Seg-2 split up to/past 1459 B, zero 0x89 client ping,
 *    512 KB buffers, <0.2ms QUIC VN+ICMP rejection, and 8-POP RTT DNS ranking.
 */
public final class ColgramCg37DirectBypassTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg37DirectBypassTest FAIL [" + checks + "]: " + msg);
        }
    }

    /** InputStream delivering small pseudo-random partial chunks (1..17 B) to stress partial TLS reads. */
    private static final class PartialChunkInputStream extends InputStream {
        private final byte[] data;
        private int pos = 0;
        private int step = 1;

        PartialChunkInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            if (pos >= data.length) return -1;
            return data[pos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            if (len <= 0) return 0;
            step = (step * 7 + 3) % 17 + 1;
            int chunk = Math.min(Math.min(len, step), data.length - pos);
            System.arraycopy(data, pos, b, off, chunk);
            pos += chunk;
            return chunk;
        }
    }

    private static final class TrackedTimeoutSocket extends Socket {
        private volatile boolean closed = false;
        private volatile int soTimeout = 1700;

        TrackedTimeoutSocket(int initialTimeoutMs) {
            this.soTimeout = initialTimeoutMs;
        }

        @Override public boolean isConnected() { return !closed; }
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isInputShutdown() { return closed; }
        @Override public boolean isOutputShutdown() { return closed; }
        @Override public void setSoTimeout(int timeout) { this.soTimeout = timeout; }
        @Override public int getSoTimeout() { return soTimeout; }
        @Override public void close() { closed = true; }
    }

    private static final class NoOpCloseable implements Closeable {
        private volatile boolean closed = false;
        @Override public void close() { closed = true; }
    }

    public static void main(String[] args) throws Exception {
        testFragmentedWsReadsInterleavedPingAndSoTimeoutZero();
        testLarge16BitAnd64BitWsFramesRoundTripBitExact();
        testObfuscated2LargeExtendedFrameSplitter();
        testZeroSilentExternalMtproxyOrL3Fallback();
        testStableLoopbackPortHotPrewarmAndStickyParallelRace();
        testTargetedWedgedUpdatingMainDcRstRecovery();
        testDc135StrictlyNeverRoutedTo220();
        testNetPulsePcParityPqPskSeg2AndDefaults();
        System.out.println("ColgramCg37DirectBypassTest: ALL " + checks + " CHECKS PASSED");
    }

    private static byte[] buildUnmaskedServerFrame(boolean fin, int opcode, byte[] payload, int off, int len) {
        int hdrLen = len < 126 ? 2 : (len <= 65535 ? 4 : 10);
        byte[] out = new byte[hdrLen + len];
        out[0] = (byte) ((fin ? 0x80 : 0x00) | (opcode & 0x0F));
        int p = 1;
        if (len < 126) {
            out[p++] = (byte) len;
        } else if (len <= 65535) {
            out[p++] = 126;
            out[p++] = (byte) ((len >>> 8) & 0xFF);
            out[p++] = (byte) (len & 0xFF);
        } else {
            out[p++] = 127;
            long l = len;
            for (int shift = 56; shift >= 0; shift -= 8) {
                out[p++] = (byte) ((l >>> shift) & 0xFF);
            }
        }
        if (len > 0) {
            System.arraycopy(payload, off, out, p, len);
        }
        return out;
    }

    private static void testFragmentedWsReadsInterleavedPingAndSoTimeoutZero() throws Exception {
        byte[] fullPayload = new byte[48_000];
        new Random(3701L).nextBytes(fullPayload);

        // Split into 4 RFC 6455 fragments: FIN=0 (0x02), interleaved Ping (0x89),
        // FIN=0 (0x00), FIN=0 (0x00), FIN=1 (0x00), followed by Close (0x88).
        byte[] pingData = "cg37-ping".getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        wire.write(buildUnmaskedServerFrame(false, 0x02, fullPayload, 0, 5_000));
        wire.write(buildUnmaskedServerFrame(true, 0x09, pingData, 0, pingData.length));
        wire.write(buildUnmaskedServerFrame(false, 0x00, fullPayload, 5_000, 17_000));
        wire.write(buildUnmaskedServerFrame(false, 0x00, fullPayload, 22_000, 19_000));
        wire.write(buildUnmaskedServerFrame(true, 0x00, fullPayload, 41_000, 7_000));
        wire.write(buildUnmaskedServerFrame(true, 0x08, new byte[0], 0, 0));

        TrackedTimeoutSocket ssl = new TrackedTimeoutSocket(1700);
        TrackedTimeoutSocket raw = new TrackedTimeoutSocket(2100);
        ByteArrayOutputStream wsOut = new ByteArrayOutputStream();
        ByteArrayOutputStream clientOut = new ByteArrayOutputStream();
        AtomicInteger callbackBytes = new AtomicInteger(0);

        ColgramTelegramWsBridge.WsSession sess = new ColgramTelegramWsBridge.WsSession(
                2, 2, "149.154.167.220", "kws2.web.telegram.org",
                ssl, raw, new PartialChunkInputStream(wire.toByteArray()), wsOut);

        long pumped = ColgramTelegramWsBridge.pumpUpstreamFrames(sess, clientOut, callbackBytes::addAndGet);
        check(pumped == fullPayload.length,
                "Fragmented WS pump must deliver exact 48000 bytes, got " + pumped);
        check(callbackBytes.get() == fullPayload.length,
                "onReply byte callback must account for all 48000 bytes, got " + callbackBytes.get());
        check(Arrays.equals(clientOut.toByteArray(), fullPayload),
                "Multi-frame fragmented WS payload with interleaved Ping must match bit-for-bit");
        check(ssl.getSoTimeout() == 0 && raw.getSoTimeout() == 0,
                "pumpUpstreamFrames MUST clear SoTimeout(0) on BOTH ssl & raw sockets (ssl="
                        + ssl.getSoTimeout() + ", raw=" + raw.getSoTimeout() + ")");

        // Verify interleaved 0x9 Ping elicited masked 0x8A Pong echoing pingData
        byte[] replyBytes = wsOut.toByteArray();
        check(replyBytes.length >= 2 + 4 + pingData.length, "Interleaved Ping must elicit Pong");
        check((replyBytes[0] & 0xFF) == 0x8A, "First client reply frame must be 0x8A Pong");
        byte[] pongEcho = new byte[pingData.length];
        for (int i = 0; i < pingData.length; i++) {
            pongEcho[i] = (byte) (replyBytes[6 + i] ^ replyBytes[2 + (i & 3)]);
        }
        check(Arrays.equals(pongEcho, pingData), "Interleaved Pong payload must match Ping payload");
        sess.close();
    }

    private static void testLarge16BitAnd64BitWsFramesRoundTripBitExact() throws Exception {
        // Test exact boundary sizes:
        // - 20_000 B (>16 KB, 16-bit extended length 126)
        // - 65_535 B (max 16-bit extended length 126)
        // - 65_536 B (min 64-bit extended length 127)
        // - 196_608 B (>128 KB large streaming-masked 64-bit extended length 127 across 2 chunks!)
        int[] sizes = {20_000, 65_535, 65_536, 196_608};
        Random rnd = new Random(3702L);
        for (int size : sizes) {
            byte[] payload = new byte[size];
            rnd.nextBytes(payload);

            // 1. Client -> Server sendBinary() encodes masked RFC 6455 frame; verify wire header + round-trip via pumpUpstreamFrames!
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            ColgramTelegramWsBridge.WsSession txSess = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    new TrackedTimeoutSocket(0), new TrackedTimeoutSocket(0),
                    new ByteArrayInputStream(new byte[0]), encoded);
            txSess.sendBinary(payload, 0, payload.length);
            byte[] wireFrame = encoded.toByteArray();

            int expectedLenCode = size <= 65535 ? 126 : 127;
            int expectedHdr = (size <= 65535 ? 4 : 10) + 4;
            check((wireFrame[0] & 0xFF) == 0x82, "sendBinary(" + size + ") must emit FIN+Binary 0x82");
            check((wireFrame[1] & 0x80) != 0 && (wireFrame[1] & 0x7F) == expectedLenCode,
                    "sendBinary(" + size + ") must emit masked length code " + expectedLenCode);
            check(wireFrame.length == expectedHdr + size,
                    "sendBinary(" + size + ") exact wire length mismatch: " + wireFrame.length);

            // Feed masked frame + Close into pumpUpstreamFrames over a partial-chunk stream -> proves bit-exact unmask + read!
            ByteArrayOutputStream rxStream = new ByteArrayOutputStream(wireFrame.length + 2);
            rxStream.write(wireFrame);
            rxStream.write(buildUnmaskedServerFrame(true, 0x08, new byte[0], 0, 0));

            ByteArrayOutputStream decoded = new ByteArrayOutputStream(size);
            ColgramTelegramWsBridge.WsSession rxSess = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    new TrackedTimeoutSocket(0), new TrackedTimeoutSocket(0),
                    new PartialChunkInputStream(rxStream.toByteArray()), new ByteArrayOutputStream());
            long got = ColgramTelegramWsBridge.pumpUpstreamFrames(rxSess, decoded, null);
            check(got == size, "Round-trip size mismatch for " + size + ": got " + got);
            check(Arrays.equals(decoded.toByteArray(), payload),
                    "Round-trip payload corrupted for size=" + size);

            // 2. Also verify unmasked server -> client 16-bit/64-bit frame over partial-chunk stream
            ByteArrayOutputStream srvWire = new ByteArrayOutputStream();
            srvWire.write(buildUnmaskedServerFrame(true, 0x02, payload, 0, payload.length));
            srvWire.write(buildUnmaskedServerFrame(true, 0x08, new byte[0], 0, 0));
            ByteArrayOutputStream srvDecoded = new ByteArrayOutputStream(size);
            ColgramTelegramWsBridge.WsSession srvSess = new ColgramTelegramWsBridge.WsSession(
                    4, 4, "149.154.167.220", "kws4.web.telegram.org",
                    new TrackedTimeoutSocket(0), new TrackedTimeoutSocket(0),
                    new PartialChunkInputStream(srvWire.toByteArray()), new ByteArrayOutputStream());
            long srvGot = ColgramTelegramWsBridge.pumpUpstreamFrames(srvSess, srvDecoded, null);
            check(srvGot == size && Arrays.equals(srvDecoded.toByteArray(), payload),
                    "Unmasked server frame round-trip failed for size=" + size);

            txSess.close();
            rxSess.close();
            srvSess.close();
        }
    }

    private static void testObfuscated2LargeExtendedFrameSplitter() throws Exception {
        // Build an obfuscated2 Abridged (0xef) stream with an 80,000-byte MTProto packet (>64 KB, 0x7f 4-byte header)
        byte[] initPlain = new byte[64];
        new Random(3703L).nextBytes(initPlain);
        initPlain[0] = 0x11;
        initPlain[56] = (byte) 0xef;
        initPlain[57] = (byte) 0xef;
        initPlain[58] = (byte) 0xef;
        initPlain[59] = (byte) 0xef;
        initPlain[60] = 0x02;
        initPlain[61] = 0x00;

        byte[] key = Arrays.copyOfRange(initPlain, 8, 40);
        byte[] iv = Arrays.copyOfRange(initPlain, 40, 56);
        Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
        ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] initEnc = ctr.update(initPlain);
        byte[] initWire = Arrays.copyOf(initPlain, 64);
        System.arraycopy(initEnc, 56, initWire, 56, 8);

        int payloadBytes = 80_000; // 20,000 32-bit words
        int words = payloadBytes / 4;
        byte[] pktPlain = new byte[4 + payloadBytes];
        pktPlain[0] = 0x7f;
        pktPlain[1] = (byte) (words & 0xFF);
        pktPlain[2] = (byte) ((words >>> 8) & 0xFF);
        pktPlain[3] = (byte) ((words >>> 16) & 0xFF);
        new Random(3704L).nextBytes(pktPlain);
        pktPlain[0] = 0x7f;
        pktPlain[1] = (byte) (words & 0xFF);
        pktPlain[2] = (byte) ((words >>> 8) & 0xFF);
        pktPlain[3] = (byte) ((words >>> 16) & 0xFF);
        byte[] pktCipher = ctr.update(pktPlain);

        ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter =
                ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(initWire, 64, 2, false);
        check(splitter != null, "Obfuscated2FrameSplitter must accept valid 0xef init header");

        java.util.ArrayList<byte[]> emitted = new java.util.ArrayList<>();
        // Feed encrypted 80 KB packet in small 1300-byte TCP chunks
        int off = 0;
        while (off < pktCipher.length) {
            int n = Math.min(1300, pktCipher.length - off);
            splitter.feed(pktCipher, off, n, (d, o, l) -> emitted.add(Arrays.copyOfRange(d, o, o + l)));
            off += n;
        }
        check(emitted.size() == 1, "80 KB Abridged packet must coalesce into exactly 1 WS frame, got " + emitted.size());
        check(Arrays.equals(emitted.get(0), pktCipher),
                "Coalesced 80 KB MTProto frame bytes must match ciphertext bit-for-bit");
    }

    private static void testZeroSilentExternalMtproxyOrL3Fallback() {
        ColgramConfig.resetForTest();
        ColgramDpiBypass.onDirectLayer1Success();
        try {
            // 1. Direct local bypass MUST NEVER silently escalate to third-party L3 relays when
            //    strict L3 carrier SYN blocking is NOT confirmed!
            check(!ColgramDpiBypass.shouldAttemptL3RelayCascadeInDial(false, false, false, false, false),
                    "Telegram traffic must NEVER escalate to external L3 relays when strictL3 == false");
            check(!ColgramDpiBypass.shouldAttemptL3RelayCascadeInDial(false, true, false, false, false),
                    "Even with autoProxy=true, Telegram must stay direct when strictL3 == false");
            check(!ColgramDpiBypass.shouldAttemptL3RelayCascadeInDial(true, false, true, false, false),
                    "When direct Layer-1 already succeeded on this epoch, NEVER degrade to external L3 relay");
            check(!ColgramDpiBypass.shouldAttemptL3RelayCascadeInDial(true, false, false, true, false),
                    "When a live Main-DC direct session exists, NEVER degrade to external L3 relay");
            check(ColgramDpiBypass.shouldAttemptL3RelayCascadeInDial(true, false, false, false, false),
                    "Only confirmed strict L3 with 0 direct success permits internal L3 rescue");

            // 2. Zero background MTProxy/catalog scraping churn during pure local direct bypass
            //    (even during cold startup / network switch / Updating before TG is connected!)
            check(ColgramProxyManager.shouldSuppressBackgroundCatalogForDirectBypass(
                            true, false, false, false, false),
                    "Pure local direct bypass MUST suppress background external proxy catalog churn");
            check(!ColgramProxyManager.shouldSuppressBackgroundCatalogForDirectBypass(
                            true, true, false, false, false),
                    "Opening ProxyListActivity allows user-visible catalog refresh");
            check(!ColgramProxyManager.shouldSuppressBackgroundCatalogForDirectBypass(
                            true, false, true, false, false),
                    "Explicit manual scan allows catalog refresh");
            check(!ColgramProxyManager.shouldSuppressBackgroundCatalogForDirectBypass(
                            true, false, false, true, false),
                    "Explicit autoProxy opt-in allows catalog discovery");
            check(!ColgramProxyManager.shouldSuppressBackgroundCatalogForDirectBypass(
                            false, false, false, false, false),
                    "Non-local custom proxy does not trigger direct-bypass suppression");

            // 3. Working local direct bypass MUST NEVER be replaced by a random external catalog proxy
            check(ColgramProxyManager.shouldPreferLocalDirectOverRemoteCatalog(true, true, false),
                    "Working local direct bypass strictly preferred over remote catalog proxy");
            check(!ColgramProxyManager.shouldPreferLocalDirectOverRemoteCatalog(true, true, true),
                    "User explicitly selecting a custom external proxy is respected");
            check(!ColgramProxyManager.shouldPreferLocalDirectOverRemoteCatalog(true, false, false),
                    "Unproven/broken local bypass may still fall back when autoProxy is opted in");
        } finally {
            ColgramDpiBypass.onDirectLayer1Success();
            ColgramConfig.resetForTest();
        }
    }

    private static void testStableLoopbackPortHotPrewarmAndStickyParallelRace() throws Exception {
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramWsBridge.setPrewarmEnabledForTest(true);
        ColgramTelegramWsBridge.setForegroundOverrideForTest(Boolean.TRUE);
        ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(s -> true);
        ColgramProxyManager.setNetworkOfflineForTest(false);
        try {
            // 1. Stable loopback port across Wi-Fi <-> Cellular onTransportSwitch!
            ColgramDpiBypass.startImmediately();
            long bindDeadline = System.currentTimeMillis() + 2_000L;
            while (!ColgramDpiBypass.isBound() && System.currentTimeMillis() < bindDeadline) {
                Thread.sleep(10L);
            }
            check(ColgramDpiBypass.isBound(), "Local DPI bypass listener must bind on loopback");
            int portBefore = ColgramDpiBypass.activePort();
            check(portBefore > 0, "Bound loopback port must be positive: " + portBefore);

            ColgramDpiBypass.onTransportSwitch(true);
            check(ColgramDpiBypass.isBound() && ColgramDpiBypass.activePort() == portBefore,
                    "Wi-Fi -> Cellular switch MUST keep loopback port permanently bound & stable ("
                            + portBefore + " vs " + ColgramDpiBypass.activePort() + ")");

            ColgramDpiBypass.onTransportSwitch(false);
            check(ColgramDpiBypass.isBound() && ColgramDpiBypass.activePort() == portBefore,
                    "Cellular -> Wi-Fi switch MUST keep loopback port permanently bound & stable ("
                            + portBefore + " vs " + ColgramDpiBypass.activePort() + ")");

            // 2. setCellularNetwork() MUST wipe BOTH HOT_MAIN_POOL and HOT_MEDIA_POOL so dead
            //    previous-interface sockets never poison reconnects!
            ColgramTelegramWsBridge.setCellularNetwork(false);
            long now = System.currentTimeMillis();
            ColgramTelegramWsBridge.WsSession oldMain = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    new TrackedTimeoutSocket(0), new TrackedTimeoutSocket(0),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            ColgramTelegramWsBridge.WsSession oldMedia = new ColgramTelegramWsBridge.WsSession(
                    2, -2, "149.154.167.220", "kws2-1.web.telegram.org",
                    new TrackedTimeoutSocket(0), new TrackedTimeoutSocket(0),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            check(ColgramTelegramWsBridge.offerHotMainForTest(oldMain, now), "Offer Wi-Fi hot Main socket");
            check(ColgramTelegramWsBridge.offerHotMediaForTest(oldMedia, now), "Offer Wi-Fi hot Media socket");
            ColgramTelegramWsBridge.setCellularNetwork(true);
            check(ColgramTelegramWsBridge.hotMainPoolSizeForTest(2) == 0 && oldMain.isClosed(),
                    "setCellularNetwork() MUST evict & close old-interface HOT_MAIN_POOL sockets");
            check(ColgramTelegramWsBridge.hotMediaPoolSizeForTest(2) == 0 && oldMedia.isClosed(),
                    "setCellularNetwork() MUST evict & close old-interface HOT_MEDIA_POOL sockets");

            // 3. Sub-200ms parallel DC2+DC4 hot prewarm readiness BEFORE kicking tgnet!
            ColgramTelegramWsBridge.setCellularNetwork(false);
            ColgramTelegramWsBridge.setHotPrewarmMainDialerForTest(dc -> {
                try { Thread.sleep(35L); } catch (InterruptedException ignored) {}
                return new ColgramTelegramWsBridge.WsSession(
                        dc, dc, "149.154.167.220", "kws" + dc + ".web.telegram.org",
                        new TrackedTimeoutSocket(0), new TrackedTimeoutSocket(0),
                        new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            });
            long t0 = System.nanoTime();
            int ready = ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(250L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            check(ready == 2, "Parallel racePrewarmMainDcsBlocking must warm BOTH DC2 & DC4, got " + ready);
            check(elapsedMs < 200L, "Parallel DC2+DC4 hot prewarm must complete in <200ms, took " + elapsedMs + "ms");

            // Immediate 0ms checkout for both DC2 and DC4
            ColgramTelegramWsBridge.WsSession dc2Hot = ColgramTelegramWsBridge.takePrewarmed(2, false);
            ColgramTelegramWsBridge.WsSession dc4Hot = ColgramTelegramWsBridge.takePrewarmed(4, false);
            check(dc2Hot != null && dc2Hot.dcId == 2 && dc2Hot.fromPrewarm,
                    "tgnet DC2 connect must claim 0ms hot prewarmed socket");
            check(dc4Hot != null && dc4Hot.dcId == 4 && dc4Hot.fromPrewarm,
                    "tgnet DC4 connect must claim 0ms hot prewarmed socket");
            dc2Hot.close();
            dc4Hot.close();

            // 4. Sticky-merged parallel cold race eliminates 2.85s sequential sticky stall
            int[] mergedWifi = ColgramTelegramWsBridge.buildStickyMergedColdRaceModes(
                    ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                    ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC,
                    true, false, false);
            long[] delaysWifi = ColgramTelegramWsBridge.buildStickyMergedColdRaceDelaysMs(mergedWifi.length, false);
            check(mergedWifi.length >= 3 && mergedWifi[0] == ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                    "Sticky winner must occupy slot 0 of parallel cold race");
            check(mergedWifi[1] != mergedWifi[0] && delaysWifi[0] == 0L && delaysWifi[1] <= 35L,
                    "Fallback mode must race in parallel within <=35ms instead of waiting 2.85s sequentially");
        } finally {
            ColgramTelegramWsBridge.setHotPrewarmMainDialerForTest(null);
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(null);
            ColgramTelegramWsBridge.setForegroundOverrideForTest(null);
            ColgramTelegramWsBridge.resetNetworkState(false);
            ColgramDpiBypass.stop();
        }
    }

    private static void testTargetedWedgedUpdatingMainDcRstRecovery() throws Exception {
        final int STATE_CONNECTED = 3;
        final int STATE_UPDATING = 5;

        // 1. Pure predicate checks: fires ONLY on TG_STATE_UPDATING + >=8s continuous + 0 Main-DC RX + cooldown
        check(!ColgramProxyManager.shouldTriggerTargetedUpdatingMainDcRst(
                        STATE_CONNECTED, 12_000L, false, 0L, 100_000L),
                "CONNECTED state must NEVER trigger wedged-Updating RST");
        check(!ColgramProxyManager.shouldTriggerTargetedUpdatingMainDcRst(
                        STATE_UPDATING, 7_999L, false, 0L, 100_000L),
                "Under 8s continuous Updating must not prematurely RST");
        check(!ColgramProxyManager.shouldTriggerTargetedUpdatingMainDcRst(
                        STATE_UPDATING, 12_000L, true, 0L, 100_000L),
                "Active Main-DC RX within 8s must suppress wedged-Updating RST");
        check(ColgramProxyManager.shouldTriggerTargetedUpdatingMainDcRst(
                        STATE_UPDATING, 8_000L, false, 0L, 100_000L),
                "8s continuous Updating with 0 Main-DC RX MUST trigger targeted Main-DC RST");
        check(!ColgramProxyManager.shouldTriggerTargetedUpdatingMainDcRst(
                        STATE_UPDATING, 12_000L, false, 95_000L, 100_000L),
                "10s anti-loop cooldown must suppress repeat RST within 5s");
        check(ColgramProxyManager.shouldTriggerTargetedUpdatingMainDcRst(
                        STATE_UPDATING, 18_000L, false, 90_000L, 100_000L),
                "After 10s cooldown elapses, persistent wedged Updating may RST again");

        // 2. Real loopback TCP sockets: prove ONLY wedged Main-DC socket gets TCP RST (SO_LINGER=0)
        //    while healthy Main-DC and Media-DC sessions stay 100% untouched!
        ColgramDpiBypass.closeAllActiveSessions();
        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
             Socket wedgedCli = new Socket("127.0.0.1", ss.getLocalPort());
             Socket wedgedSrv = ss.accept();
             Socket healthyCli = new Socket("127.0.0.1", ss.getLocalPort());
             Socket healthySrv = ss.accept();
             Socket mediaCli = new Socket("127.0.0.1", ss.getLocalPort());
             Socket mediaSrv = ss.accept()) {
            wedgedCli.setSoTimeout(500);
            healthyCli.setSoTimeout(50);
            mediaCli.setSoTimeout(50);

            long now = 500_000L;
            NoOpCloseable upWedged = new NoOpCloseable();
            NoOpCloseable upHealthy = new NoOpCloseable();
            NoOpCloseable upMedia = new NoOpCloseable();

            ColgramDpiBypass.ActiveSession sWedged =
                    ColgramDpiBypass.registerActiveSessionAt(wedgedSrv, upWedged, true, true, now - 30_000L);
            sWedged.onUpstreamRx(now - 26_000L); // CG50: Non-stalled established Main-DC wedged silent >= 25s
            sWedged.onClientTx(now - 25_500L); // Unreplied TX waiting >= 25s

            ColgramDpiBypass.ActiveSession sHealthy =
                    ColgramDpiBypass.registerActiveSessionAt(healthySrv, upHealthy, true, true, now - 10_000L);
            sHealthy.onUpstreamRx(now - 2_000L); // Healthy Main-DC (RX 2s ago)

            ColgramDpiBypass.ActiveSession sMedia =
                    ColgramDpiBypass.registerActiveSessionAt(mediaSrv, upMedia, true, false, now - 15_000L);
            sMedia.onUpstreamRx(now - 12_000L); // Media-DC silent 12s (NOT Main-DC!)

            long t0 = System.nanoTime();
            int reaped = ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(now, 8_000L);
            check(reaped == 1, "Must reap ONLY the 1 wedged Main-DC session, reaped=" + reaped);
            check(wedgedSrv.isClosed() && upWedged.closed,
                    "Wedged Main-DC socket and upstream must be closed");
            check(!healthySrv.isClosed() && !upHealthy.closed,
                    "Healthy Main-DC session must stay 100% open & untouched");
            check(!mediaSrv.isClosed() && !upMedia.closed,
                    "Media-DC session must stay 100% open & untouched");

            // Local client peer of wedged Main-DC must wake immediately (<200ms) on TCP RST / EOF
            boolean peerWokeFast = false;
            try {
                int r = wedgedCli.getInputStream().read();
                peerWokeFast = (r == -1);
            } catch (IOException rst) {
                peerWokeFast = true;
            }
            long wakeMs = (System.nanoTime() - t0) / 1_000_000L;
            check(peerWokeFast && wakeMs < 200L,
                    "Wedged Main-DC client must wake immediately on TCP RST (elapsed=" + wakeMs + "ms)");
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
        }
    }

    private static void testDc135StrictlyNeverRoutedTo220() throws Exception {
        check(ColgramTelegramWsBridge.isSharedEdgeAllowedForDc(2), "DC2 allowed on .220");
        check(ColgramTelegramWsBridge.isSharedEdgeAllowedForDc(-2), "Media DC-2 allowed on .220");
        check(ColgramTelegramWsBridge.isSharedEdgeAllowedForDc(4), "DC4 allowed on .220");
        check(ColgramTelegramWsBridge.isSharedEdgeAllowedForDc(-4), "Media DC-4 allowed on .220");
        for (int dc : new int[]{1, -1, 3, -3, 5, -5, 10001, -10003, 10005}) {
            check(!ColgramTelegramWsBridge.isSharedEdgeAllowedForDc(dc),
                    "DC " + dc + " MUST NEVER be allowed on shared .220 edge");
        }

        // Poison hostIps & lastWorking with 149.154.167.220, AND deprioritize all normal endpoints
        Map<String, List<String>> poisonedIps = new HashMap<>();
        poisonedIps.put("kws1.web.telegram.org", Arrays.asList("149.154.167.220", "149.154.174.100"));
        poisonedIps.put("kws1-1.web.telegram.org", Collections.singletonList("149.154.167.220"));
        poisonedIps.put("kws3.web.telegram.org", Arrays.asList("149.154.167.220", "149.154.174.200"));
        poisonedIps.put("kws5.web.telegram.org", Arrays.asList("149.154.167.220", "149.154.170.100"));

        for (int dc : new int[]{1, -1, 3, -3, 5, -5}) {
            boolean media = dc < 0;
            ColgramTelegramWsBridge.EdgeEndpoint poisonedLast =
                    new ColgramTelegramWsBridge.EdgeEndpoint("149.154.167.220",
                            ColgramTelegramWsBridge.primaryWssHostForSignedDc(dc));

            // Normal + includeIpv6=false + poisoned lastWorking + poisoned hostIps
            List<ColgramTelegramWsBridge.EdgeEndpoint> normal =
                    ColgramTelegramWsBridge.buildCandidateEndpoints(dc, poisonedLast, poisonedIps, null, media, false);
            check(!normal.isEmpty(), "DC " + dc + " must produce non-empty verified WSS endpoints");
            Set<String> deprioritizeAll = new HashSet<>();
            for (ColgramTelegramWsBridge.EdgeEndpoint ep : normal) {
                check(!"149.154.167.220".equals(ep.ip),
                        "DC " + dc + " MUST NEVER route to 149.154.167.220 (got " + ep + ")");
                check(!"kws2.web.telegram.org".equalsIgnoreCase(ep.sniHost),
                        "DC " + dc + " MUST NEVER fall back to kws2.web.telegram.org (got " + ep + ")");
                deprioritizeAll.add(ep.key());
            }

            // Even when EVERY endpoint is deprioritized (empty-list escape hatch!), DC1/3/5 must NEVER fall back to .220!
            List<ColgramTelegramWsBridge.EdgeEndpoint> fallback =
                    ColgramTelegramWsBridge.buildCandidateEndpoints(dc, null, null, deprioritizeAll, media, false);
            check(!fallback.isEmpty(), "DC " + dc + " deprioritized fallback must stay non-empty");
            for (ColgramTelegramWsBridge.EdgeEndpoint ep : fallback) {
                check(!"149.154.167.220".equals(ep.ip),
                        "DC " + dc + " fallback MUST NEVER route to 149.154.167.220 (got " + ep + ")");
                check(!"kws2.web.telegram.org".equalsIgnoreCase(ep.sniHost),
                        "DC " + dc + " fallback MUST NEVER route to kws2.web.telegram.org (got " + ep + ")");
            }
        }

        // DC2 & DC4 MUST rank 149.154.167.220 first!
        for (int dc : new int[]{2, -2, 4, -4}) {
            List<ColgramTelegramWsBridge.EdgeEndpoint> eps =
                    ColgramTelegramWsBridge.buildCandidateEndpoints(dc, null, null, null, dc < 0, false);
            check(!eps.isEmpty() && "149.154.167.220".equals(eps.get(0).ip),
                    "DC " + dc + " must rank 149.154.167.220 first, got " + (eps.isEmpty() ? "empty" : eps.get(0)));
        }

        // dialWithConnectedSocket must reject a .220 socket when targeting DC1/DC3/DC5
        Socket fake220 = new Socket() {
            private boolean closed = false;
            @Override public InetAddress getInetAddress() {
                try { return InetAddress.getByAddress(new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220}); }
                catch (Exception e) { return null; }
            }
            @Override public void close() { closed = true; }
            @Override public boolean isClosed() { return closed; }
        };
        check(ColgramTelegramWsBridge.dialWithConnectedSocket(fake220, "149.154.175.50", false) == null
                        && fake220.isClosed(),
                "dialWithConnectedSocket must reject 149.154.167.220 for DC1");
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    /** Builds a synthetic TLS 1.3 ClientHello with X25519MLKEM768 + Seg-2 SNI around offset ~1450 B + large PSK tail. */
    private static byte[] buildPqPskSeg2ClientHello(String host) {
        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        // 1. KeyShare (0x0033) with X25519MLKEM768 (0x11EC) + 1216B keyshare
        int keyShareBytes = 1216;
        writeU16(ext, 0x0033);
        writeU16(ext, 2 + 4 + keyShareBytes);
        writeU16(ext, 4 + keyShareBytes);
        writeU16(ext, 0x11EC);
        writeU16(ext, keyShareBytes);
        for (int i = 0; i < keyShareBytes; i++) ext.write((byte) (i * 13 + 5));

        // 2. Padding extension (0x0015) pushing SNI right into the ~1450 B Seg-2 boundary!
        int padBytes = 160;
        writeU16(ext, 0x0015);
        writeU16(ext, padBytes);
        for (int i = 0; i < padBytes; i++) ext.write(0);

        // 3. SNI extension (0x0000) straddling ~1430..1465 B!
        byte[] hostBytes = host.getBytes(StandardCharsets.US_ASCII);
        int sniListLen = 1 + 2 + hostBytes.length;
        writeU16(ext, 0x0000);
        writeU16(ext, 2 + sniListLen);
        writeU16(ext, sniListLen);
        ext.write(0x00);
        writeU16(ext, hostBytes.length);
        ext.write(hostBytes, 0, hostBytes.length);

        // 4. Large pre_shared_key extension (0x0029, 1000 bytes) after SNI -> total ~2500 B!
        int pskLen = 1000;
        writeU16(ext, 0x0029);
        writeU16(ext, pskLen);
        for (int i = 0; i < pskLen; i++) ext.write((byte) (0x5A ^ i));

        byte[] extBytes = ext.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU16(body, 0x0303);
        for (int i = 0; i < 32; i++) body.write((byte) (0xC0 + i));
        body.write(0);
        writeU16(body, 4);
        writeU16(body, 0x1301);
        writeU16(body, 0x1302);
        body.write(1);
        body.write(0);
        writeU16(body, extBytes.length);
        body.write(extBytes, 0, extBytes.length);

        byte[] bodyBytes = body.toByteArray();
        int hsLen = 4 + bodyBytes.length;
        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        rec.write(0x16);
        rec.write(0x03);
        rec.write(0x01);
        writeU16(rec, hsLen);
        rec.write(0x01);
        rec.write((bodyBytes.length >>> 16) & 0xFF);
        rec.write((bodyBytes.length >>> 8) & 0xFF);
        rec.write(bodyBytes.length & 0xFF);
        rec.write(bodyBytes, 0, bodyBytes.length);
        return rec.toByteArray();
    }

    private static void testNetPulsePcParityPqPskSeg2AndDefaults() throws Exception {
        // 1. PQ X25519MLKEM768 + PSK Seg-2 (SNI near 1459 B + 1000B PSK tail)
        String host = "rr2---sn-4g5ednsd.googlevideo.com";
        byte[] pqPskHello = buildPqPskSeg2ClientHello(host);
        int[] sni = ColgramTlsMimic.findTlsSniSpan(pqPskHello, pqPskHello.length);
        check(sni != null && sni[0] > 1400 && sni[0] <= 1459,
                "Synthetic PQ+PSK ClientHello SNI must sit in Seg-2 near 1459 B, got "
                        + (sni == null ? "null" : sni[0]));
        check(ColgramDpiBypass.isPostQuantumOrPskClientHello(pqPskHello, pqPskHello.length),
                "isPostQuantumOrPskClientHello must detect PQ+PSK Seg-2 ClientHello");

        byte[][] recs = ColgramDpiBypass.splitPostQuantumAndPskTlsRecords(pqPskHello, pqPskHello.length);
        check(recs != null && recs.length >= 4,
                "PQ+PSK Seg-2 splitter must break 2500B hello into >=4 MTU-safe RFC 8446 records");
        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        for (int i = 0; i < recs.length; i++) {
            byte[] r = recs[i];
            check(r.length >= 6 && r.length <= ColgramDpiBypass.PQ_PSK_MAX_RECORD_WIRE_BYTES,
                    "Every PQ+PSK TLS record must stay <= 1280B TUN MTU (rec " + i + " len=" + r.length + ")");
            check(r[0] == 0x16 && r[1] == 0x03, "Valid TLS Handshake record header");
            int decl = ((r[3] & 0xFF) << 8) | (r[4] & 0xFF);
            check(decl == r.length - 5, "Record length must match exact slice");
            String ascii = new String(r, 5, decl, StandardCharsets.ISO_8859_1);
            check(!ascii.contains(host),
                    "Full SNI hostname must NEVER appear intact inside any split record");
            reassembled.write(r, 5, decl);
        }
        check(Arrays.equals(Arrays.copyOfRange(pqPskHello, 5, pqPskHello.length), reassembled.toByteArray()),
                "Reassembled PQ+PSK ClientHello payloads must match original bit-for-bit");

        // 2. NetPulse PC core invariants intact
        check(ColgramTelegramWsBridge.isClientPingDisabledOnLiveApiws(),
                "Zero client-initiated 0x89 WS Ping on live /apiws");
        check(ColgramTelegramWsBridge.WS_SOCKET_BUFFER_BYTES == 524_288
                        && ColgramDpiBypass.HIGH_SPEED_TCP_IO_BUFFER_BYTES == 524_288
                        && ColgramLocalTcpFront.HIGH_SPEED_SOCKET_BUFFER_BYTES == 524_288,
                "512 KB socket buffers across WSS, DPI bypass, and LocalTcpFront");
        check(ColgramDpiBypass.HIGH_SPEED_RELAY_BUFFER_BYTES == 65_536
                        && ColgramTelegramWsBridge.WS_STREAM_BUFFER_BYTES == 65_536,
                "64 KB pooled relay & WS stream buffers");
        check(ColgramLocalDnsProxy.MAX_POP_CANDIDATES == 8,
                "8-POP RTT DNS ranking active");
    }
}

package org.colgram.core;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM unit tests for YouTube/CDN SLD midpoint TLS/TCP splitting, HTTPS/SVCB DNS blocking,
 * Google ECS DoH prioritization, MSS=88 protection, and Russian domestic fast-path classification.
 */
public final class ColgramYoutubeBypassTest {

    private static int checks;

    private static void check(boolean cond, String label) {
        checks++;
        if (!cond) throw new AssertionError("ColgramYoutubeBypassTest failed [" + checks + "]: " + label);
    }

    private static byte[] buildClientHello(String hostname, int keySharePadBytes) {
        byte[] hostBytes = hostname.getBytes(StandardCharsets.US_ASCII);
        int sniPayloadLen = 2 + 1 + 2 + hostBytes.length;
        int extBlockLen = (keySharePadBytes > 0 ? (4 + keySharePadBytes) : 0) + (4 + sniPayloadLen);
        int chBodyLen = 2 + 32 + 1 + 2 + 2 + 1 + 1 + 2 + extBlockLen;
        int recLen = 4 + chBodyLen;
        byte[] ch = new byte[5 + recLen];
        int p = 0;
        ch[p++] = 0x16; ch[p++] = 0x03; ch[p++] = 0x01;
        ch[p++] = (byte) (recLen >> 8); ch[p++] = (byte) recLen;
        ch[p++] = 0x01; ch[p++] = 0x00;
        ch[p++] = (byte) (chBodyLen >> 8); ch[p++] = (byte) chBodyLen;
        ch[p++] = 0x03; ch[p++] = 0x03;
        p += 32; // client_random
        ch[p++] = 0; // session_id len
        ch[p++] = 0; ch[p++] = 2; ch[p++] = 0x13; ch[p++] = 0x01; // TLS_AES_128_GCM_SHA256
        ch[p++] = 1; ch[p++] = 0; // compression null
        ch[p++] = (byte) (extBlockLen >> 8); ch[p++] = (byte) extBlockLen;
        if (keySharePadBytes > 0) {
            ch[p++] = 0x00; ch[p++] = 0x33;
            ch[p++] = (byte) (keySharePadBytes >> 8); ch[p++] = (byte) keySharePadBytes;
            p += keySharePadBytes;
        }
        ch[p++] = 0x00; ch[p++] = 0x00;
        ch[p++] = (byte) (sniPayloadLen >> 8); ch[p++] = (byte) sniPayloadLen;
        int listLen = 1 + 2 + hostBytes.length;
        ch[p++] = (byte) (listLen >> 8); ch[p++] = (byte) listLen;
        ch[p++] = 0x00;
        ch[p++] = (byte) (hostBytes.length >> 8); ch[p++] = (byte) hostBytes.length;
        System.arraycopy(hostBytes, 0, ch, p, hostBytes.length);
        return ch;
    }

    private static byte[] buildDnsQuery(int txid, String qname, int qtype) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((txid >> 8) & 0xFF); out.write(txid & 0xFF);
        out.write(0x01); out.write(0x00); // RD=1
        out.write(0x00); out.write(0x01); // QDCOUNT=1
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        for (String label : qname.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0x00);
        out.write((qtype >> 8) & 0xFF); out.write(qtype & 0xFF);
        out.write(0x00); out.write(0x01); // QCLASS IN
        return out.toByteArray();
    }

    private static void verifyRecordsReassembleAndSeverSld(byte[] origHello, byte[][] recs, String expectedForbiddenRoot,
                                                         String label) {
        check(recs != null && recs.length >= 2, label + ": non-null >=2 records");
        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        for (byte[] rec : recs) {
            check(rec.length > 5 && rec[0] == 0x16 && rec[1] == 0x03, label + ": valid TLS record header");
            int rLen = ((rec[3] & 0xFF) << 8) | (rec[4] & 0xFF);
            check(rLen + 5 == rec.length, label + ": exact TLS record length");
            String text = new String(rec, StandardCharsets.ISO_8859_1);
            check(!text.contains(expectedForbiddenRoot),
                    label + ": record must not contain unbroken '" + expectedForbiddenRoot + "'");
            reassembled.write(rec, 5, rLen);
        }
        check(Arrays.equals(Arrays.copyOfRange(origHello, 5, origHello.length), reassembled.toByteArray()),
                label + ": reassembled handshake bytes match original byte-for-byte");
    }

    public static void main(String[] args) throws Exception {
        // 1. SLD midpoint computation & TLS record splitting on long YouTube GGC hostname + 2-part ccTLD
        String ytCdn = "rr3---sn-jvhnu5g-c35z.googlevideo.com";
        byte[] ytHello = buildClientHello(ytCdn, 1216);
        int[] ytSni = ColgramTlsMimic.findTlsSniSpan(ytHello, ytHello.length);
        check(ytSni != null, "finds SNI span for " + ytCdn);
        int sldMid = ColgramTlsMimic.findSldMidpoint(ytHello, ytSni[0], ytSni[1]);
        String leftPart = new String(ytHello, ytSni[0], sldMid - ytSni[0], StandardCharsets.US_ASCII);
        String rightPart = new String(ytHello, sldMid, ytSni[1] - sldMid, StandardCharsets.US_ASCII);
        check("rr3---sn-jvhnu5g-c35z.googl".equals(leftPart) && "evideo.com".equals(rightPart),
                "SLD midpoint splits inside googlevideo -> googl|evideo.com, got=" + leftPart + "|" + rightPart);

        // 2-part ccTLD handling (.co.uk)
        byte[] ukBytes = "www.bbc.co.uk".getBytes(StandardCharsets.US_ASCII);
        int ukMid = ColgramTlsMimic.findSldMidpoint(ukBytes, 0, ukBytes.length);
        check("www.b".equals(new String(ukBytes, 0, ukMid, StandardCharsets.US_ASCII))
                        && "bc.co.uk".equals(new String(ukBytes, ukMid, ukBytes.length - ukMid, StandardCharsets.US_ASCII)),
                "findSldMidpoint handles 2-part ccTLD .co.uk (www.b|bc.co.uk)");

        byte[][] rec2 = ColgramTlsMimic.splitTlsRecordAtSni(ytHello, 2);
        check(rec2 != null && rec2.length == 2, "splitTlsRecordAtSni(2) produces 2 records");
        verifyRecordsReassembleAndSeverSld(ytHello, rec2, "googlevideo.com", "splitTlsRecordAtSni(2)");

        byte[][] rec3 = ColgramTlsMimic.splitTlsRecordAtSni(ytHello, 3);
        check(rec3 != null && rec3.length == 3, "splitTlsRecordAtSni(3) produces 3 records");
        verifyRecordsReassembleAndSeverSld(ytHello, rec3, "googlevideo.com", "splitTlsRecordAtSni(3)");

        byte[][] recSniAndSld = ColgramTlsMimic.splitTlsRecordAtSniAndSld(ytHello, 1);
        check(recSniAndSld != null && recSniAndSld.length == 3,
                "splitTlsRecordAtSniAndSld(1) produces 3 records for long YouTube CDN");
        verifyRecordsReassembleAndSeverSld(ytHello, recSniAndSld, "googlevideo.com", "splitTlsRecordAtSniAndSld(1)");

        // Short 2-label hostname falls back cleanly to 2-record SNI+1 split
        byte[] yaHello = buildClientHello("ya.ru", 0);
        byte[][] yaRecs = ColgramTlsMimic.splitTlsRecordAtSniAndSld(yaHello, 1);
        check(yaRecs != null && yaRecs.length == 2,
                "splitTlsRecordAtSniAndSld falls back to 2 records on short 2-label ya.ru");
        verifyRecordsReassembleAndSeverSld(yaHello, yaRecs, "ya.ru", "ya.ru fallback");

        // fragment() cuts across SLD midpoint for long CDN
        byte[][] tcpSegs = ColgramTlsMimic.fragment(ytHello, new Random(7));
        check(tcpSegs.length == 3, "fragment() produces 3 TCP segments");
        ByteArrayOutputStream tcpRe = new ByteArrayOutputStream();
        for (byte[] seg : tcpSegs) {
            check(!new String(seg, StandardCharsets.ISO_8859_1).contains("googlevideo.com"),
                    "TCP fragment must not contain unbroken googlevideo.com");
            tcpRe.write(seg, 0, seg.length);
        }
        check(Arrays.equals(ytHello, tcpRe.toByteArray()), "fragment() preserves bytes verbatim");

        // ColgramNativeDesync.prepareTlsOrRawPayload uses MTU-safe PQ multi-record split on >1100B ClientHellos
        ColgramNativeDesync.PreparedDesync prep3 =
                ColgramNativeDesync.prepareTlsOrRawPayload(ytHello, 0, ytHello.length, true, true, false, 0);
        check(prep3.payload.length >= ytHello.length + 10 && ((prep3.payload.length - ytHello.length) % 5 == 0),
                "prepareTlsOrRawPayload(PQ, sniPlusOne=true) adds >=2 TLS record headers (>=10B)");
        int cut1 = prep3.split1;
        check(cut1 + 5 < prep3.payload.length
                        && prep3.payload[cut1] == 0x16 && prep3.payload[cut1 + 1] == 0x03,
                "PQ record boundary header starts at split1");
        int p3Cursor = 0;
        while (p3Cursor < prep3.payload.length) {
            check(p3Cursor + 5 <= prep3.payload.length
                            && prep3.payload[p3Cursor] == 0x16 && prep3.payload[p3Cursor + 1] == 0x03,
                    "valid TLS record header in prep3");
            int p3RecLen = ((prep3.payload[p3Cursor + 3] & 0xFF) << 8) | (prep3.payload[p3Cursor + 4] & 0xFF);
            check(!new String(prep3.payload, p3Cursor + 5, p3RecLen, StandardCharsets.ISO_8859_1).contains("googlevideo.com"),
                    "no single TLS record in PQ prep3 contains unbroken googlevideo.com");
            p3Cursor += 5 + p3RecLen;
        }
        check(p3Cursor == prep3.payload.length, "prep3 TLS records tile exact payload length");
        check(!new String(prep3.payload, 0, cut1, StandardCharsets.ISO_8859_1).contains("googlevideo.com")
                        && !new String(prep3.payload, cut1, prep3.payload.length - cut1, StandardCharsets.ISO_8859_1).contains("googlevideo.com"),
                "PQ split1 severs googlevideo.com across the two halves");

        ColgramNativeDesync.PreparedDesync prep2 =
                ColgramNativeDesync.prepareTlsOrRawPayload(ytHello, 0, ytHello.length, true, false, false, 0);
        check(prep2.payload.length >= ytHello.length + 10 && ((prep2.payload.length - ytHello.length) % 5 == 0),
                "prepareTlsOrRawPayload(PQ, sniPlusOne=false) uses MTU-safe PQ multi-record split");
        int pCursor = 0;
        while (pCursor < prep2.payload.length) {
            check(pCursor + 5 <= prep2.payload.length && prep2.payload[pCursor] == 0x16 && prep2.payload[pCursor + 1] == 0x03,
                    "valid TLS record header in prep2");
            int pRecLen = ((prep2.payload[pCursor + 3] & 0xFF) << 8) | (prep2.payload[pCursor + 4] & 0xFF);
            check(!new String(prep2.payload, pCursor + 5, pRecLen, StandardCharsets.ISO_8859_1).contains("googlevideo.com"),
                    "no single TLS record in PQ prep2 contains unbroken googlevideo.com");
            pCursor += 5 + pRecLen;
        }
        check(pCursor == prep2.payload.length, "prep2 TLS records tile exact payload length");

        // 2. LocalDnsProxy blocks HTTPS (65) and SVCB (64) immediately with empty NOERROR
        AtomicInteger upstreamDnsCalls = new AtomicInteger(0);
        try (ColgramLocalDnsProxy dualStackDns = new ColgramLocalDnsProxy(false, wireQ -> {
            upstreamDnsCalls.incrementAndGet();
            byte[] resp = Arrays.copyOf(wireQ, wireQ.length + 16);
            resp[2] = (byte) 0x81; resp[3] = (byte) 0x80; resp[7] = 1;
            return resp;
        }); DatagramSocket cli = new DatagramSocket()) {
            cli.setSoTimeout(2000);
            InetAddress lo = InetAddress.getLoopbackAddress();
            for (int qtype : new int[]{65, 64}) {
                byte[] q = buildDnsQuery(0x7000 + qtype, "youtube.com", qtype);
                cli.send(new DatagramPacket(q, q.length, lo, dualStackDns.port()));
                byte[] rBuf = new byte[512];
                DatagramPacket rp = new DatagramPacket(rBuf, rBuf.length);
                cli.receive(rp);
                check((rBuf[0] & 0xFF) == ((0x7000 + qtype) >> 8)
                                && (rBuf[1] & 0xFF) == ((0x7000 + qtype) & 0xFF)
                                && (rBuf[2] & 0x80) != 0
                                && (rBuf[3] & 0x0F) == 0
                                && rBuf[6] == 0 && rBuf[7] == 0
                                && upstreamDnsCalls.get() == 0,
                        "LocalDnsProxy blocks qtype=" + qtype + " with empty NOERROR without upstream call");
            }
        }

        // 3. Google ECS DoH prioritization for YouTube/GoogleVideo/Discord Media
        check(ColgramDohResolver.prefersEcsDns(ytCdn), "prefersEcsDns true for googlevideo.com");
        check(ColgramDohResolver.prefersEcsDns("www.youtube.com"), "prefersEcsDns true for youtube.com");
        check(ColgramDohResolver.prefersEcsDns("cdn.discord.media"), "prefersEcsDns true for discord.media");
        check(!ColgramDohResolver.prefersEcsDns("example.com"), "prefersEcsDns false for generic domain");
        List<ColgramDohResolver.Endpoint> ytOrdered = ColgramDohResolver.orderedCandidatesForHost(ytCdn);
        check(!ytOrdered.isEmpty() && "google".equals(ytOrdered.get(0).providerGroup),
                "Google DoH ranked first for googlevideo.com, got=" + ytOrdered.get(0).ip);
        int googleCount = 0;
        int firstNonGoogle = -1;
        for (int i = 0; i < ytOrdered.size(); i++) {
            if ("google".equals(ytOrdered.get(i).providerGroup)) {
                googleCount++;
                check(firstNonGoogle == -1, "All Google DoH endpoints precede non-ECS resolvers");
            } else if (firstNonGoogle == -1) {
                firstNonGoogle = i;
            }
        }
        check(googleCount >= 2, "At least 8.8.8.8 and 8.8.4.4 prioritized first");

        // 4. MSS=88 protection on streaming/voice hosts + never globally promoted + domestic fast-path
        ColgramDpiBypass.resetStrategyStateForTest(true, ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC);
        try {
            // Even if MSS=88 succeeds for a non-streaming host with promoteGlobal=true, it MUST NOT promote globally!
            ColgramDpiBypass.reportHostStrategyResult(
                    "blocked-site.example", ColgramDpiBypass.STRATEGY_NATIVE_MSS_CLAMP_TLSREC, true, true);
            ColgramDpiBypass.reportHostStrategyResult(
                    "blocked-site2.example", ColgramDpiBypass.STRATEGY_NATIVE_MSS64_OOB1_TLSREC, true, true);
            check(ColgramDpiBypass.cellularPreferredStrategyForTest()
                            == ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
                    "MSS=88 must NEVER be promoted to cellularPreferredStrategy");

            for (String host : new String[]{"googlevideo.com", "discord.media", "youtube.com", "instagram.com"}) {
                check(ColgramDpiBypass.isStreamingOrVoiceDomain(host), "streaming domain matched: " + host);
                int[] plan = ColgramDpiBypass.buildReplayPlan(host, true, true, 14);
                check(plan.length > 0, "non-empty replay plan for " + host);
                for (int s : plan) {
                    check(ColgramDpiBypass.mssClampForStrategy(s) == 0,
                            "buildReplayPlan must exclude MSS=88 for " + host + ", found strat=" + s);
                }
            }

            check(ColgramDpiBypass.isDomesticDirectHost("vk.com"), "vk.com is domestic");
            check(ColgramDpiBypass.isDomesticDirectHost("api.vk.com"), "api.vk.com is domestic");
            check(ColgramDpiBypass.isDomesticDirectHost("gosuslugi.ru"), "gosuslugi.ru is domestic");
            check(ColgramDpiBypass.isDomesticDirectHost("site.xn--p1ai"), ".xn--p1ai is domestic");
            check(ColgramDpiBypass.isDomesticDirectHost("example.su"), ".su is domestic");
            check(ColgramDpiBypass.isDomesticDirectHost("mc.yandex.net"), "yandex.net is domestic");
            check(!ColgramDpiBypass.isDomesticDirectHost("googlevideo.com"), "googlevideo.com is NOT domestic");
            check(!ColgramDpiBypass.isDomesticDirectHost("discord.com"), "discord.com is NOT domestic");
            check(!ColgramDpiBypass.isDomesticDirectHost("notvk.com"), "notvk.com is NOT domestic");
        } finally {
            ColgramDpiBypass.resetStrategyStateForTest(false, ColgramDpiBypass.STRATEGY_SPLIT_1);
        }

        // 5. Round 2 upgrades: MAX_SAFE_FAKE_TTL=12, TTL8 promoted ahead of TTL3 in Wave 2,
        //    singleflight DNS coalescing, HTTP/1.1 Keep-Alive framing, Discord/STUN detection, fast HTTP break
        check(ColgramNativeDesync.MAX_SAFE_FAKE_TTL == 12, "ColgramNativeDesync.MAX_SAFE_FAKE_TTL == 12");
        int[] cellLadder2 = ColgramDpiBypass.activeLadderFor(true, true);
        int[] wifiLadder2 = ColgramDpiBypass.activeLadderFor(false, true);
        int cellTtl8Idx = -1, cellTtl3Idx = -1;
        for (int i = 0; i < cellLadder2.length; i++) {
            if (cellLadder2[i] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL8_TLSREC) cellTtl8Idx = i;
            if (cellLadder2[i] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL3_TLSREC) cellTtl3Idx = i;
        }
        check(cellTtl3Idx >= 0 && cellTtl3Idx <= 2 && cellTtl8Idx >= 3 && cellTtl8Idx <= 5,
                "CG86 CELLULAR_LADDER places FAKE_TTL3 in Wave 1 and FAKE_TTL8 in Wave 2");
        int wifiTtl8Idx = -1, wifiTtl3Idx = -1;
        for (int i = 0; i < wifiLadder2.length; i++) {
            if (wifiLadder2[i] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL8_TLSREC) wifiTtl8Idx = i;
            if (wifiLadder2[i] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL3_TLSREC) wifiTtl3Idx = i;
        }
        check(wifiTtl8Idx >= 3 && wifiTtl8Idx <= 5 && wifiTtl8Idx < wifiTtl3Idx,
                "WIFI_LADDER promotes FAKE_TTL8 into Wave 2 ahead of FAKE_TTL3");

        // 5a. LocalDnsProxy singleflight coalescing: 10 concurrent identical queries -> 1 upstream lookup
        final AtomicInteger coalesceUpstreamCount = new AtomicInteger(0);
        try (ColgramLocalDnsProxy coalesceProxy = new ColgramLocalDnsProxy(true, wireQ -> {
            coalesceUpstreamCount.incrementAndGet();
            try { Thread.sleep(60); } catch (InterruptedException ignored) {}
            byte[] resp = Arrays.copyOf(wireQ, wireQ.length + 16);
            resp[2] = (byte) 0x81; resp[3] = (byte) 0x80; resp[7] = 1;
            return resp;
        })) {
            final int proxyPort = coalesceProxy.port();
            final java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch doneGate = new java.util.concurrent.CountDownLatch(10);
            final AtomicInteger matchedReplies = new AtomicInteger(0);
            for (int t = 0; t < 10; t++) {
                final int txid = 0x4100 + t;
                Thread th = new Thread(() -> {
                    try (DatagramSocket s = new DatagramSocket()) {
                        s.setSoTimeout(3000);
                        byte[] q = buildDnsQuery(txid, "rr1---sn-coalesce.googlevideo.com", 1);
                        startGate.await();
                        s.send(new DatagramPacket(q, q.length, InetAddress.getLoopbackAddress(), proxyPort));
                        byte[] rb = new byte[512];
                        DatagramPacket rp = new DatagramPacket(rb, rb.length);
                        s.receive(rp);
                        if (((rb[0] & 0xFF) == (txid >> 8)) && ((rb[1] & 0xFF) == (txid & 0xFF))
                                && (rb[3] & 0x0F) == 0 && rb[7] == 1) {
                            matchedReplies.incrementAndGet();
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        doneGate.countDown();
                    }
                });
                th.setDaemon(true);
                th.start();
            }
            startGate.countDown();
            doneGate.await(4, java.util.concurrent.TimeUnit.SECONDS);
            check(coalesceUpstreamCount.get() == 1 && matchedReplies.get() == 10,
                    "Singleflight coalescing turned 10 concurrent identical DNS queries into 1 upstream call (got="
                            + coalesceUpstreamCount.get() + ", ok=" + matchedReplies.get() + ")");
        }

        // 5b. HTTP/1.1 Keep-Alive DoH response framing (Content-Length + chunked on same stream, and Connection: close)
        byte[] dnsPayload1 = new byte[14];
        dnsPayload1[0] = 0x11; dnsPayload1[1] = 0x22; dnsPayload1[2] = (byte) 0x81; dnsPayload1[3] = (byte) 0x80;
        byte[] dnsPayload2 = new byte[16];
        dnsPayload2[0] = 0x33; dnsPayload2[1] = 0x44; dnsPayload2[2] = (byte) 0x81; dnsPayload2[3] = (byte) 0x80;
        ByteArrayOutputStream twoHttp = new ByteArrayOutputStream();
        twoHttp.write(("HTTP/1.1 200 OK\r\nContent-Type: application/dns-message\r\nContent-Length: "
                + dnsPayload1.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        twoHttp.write(dnsPayload1);
        String chunkHex = Integer.toHexString(dnsPayload2.length);
        twoHttp.write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" + chunkHex + "\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        twoHttp.write(dnsPayload2);
        twoHttp.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        java.io.ByteArrayInputStream kaStream = new java.io.ByteArrayInputStream(twoHttp.toByteArray());
        boolean[] ka1 = new boolean[1];
        byte[] parsed1 = ColgramDohResolver.readHttp11KeepAliveResponse(kaStream, ka1);
        check(Arrays.equals(dnsPayload1, parsed1) && ka1[0],
                "HTTP/1.1 Content-Length response parsed cleanly with keepAlive=true");
        boolean[] ka2 = new boolean[1];
        byte[] parsed2 = ColgramDohResolver.readHttp11KeepAliveResponse(kaStream, ka2);
        check(Arrays.equals(dnsPayload2, parsed2) && ka2[0],
                "HTTP/1.1 sequential chunked response on same pooled stream parsed cleanly with keepAlive=true");
        ByteArrayOutputStream closeHttp = new ByteArrayOutputStream();
        closeHttp.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: "
                + dnsPayload1.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        closeHttp.write(dnsPayload1);
        boolean[] ka3 = new boolean[1];
        byte[] parsed3 = ColgramDohResolver.readHttp11KeepAliveResponse(
                new java.io.ByteArrayInputStream(closeHttp.toByteArray()), ka3);
        check(Arrays.equals(dnsPayload1, parsed3) && !ka3[0],
                "HTTP/1.1 Connection: close returns keepAlive=false");

        // 5c. Discord IP Discovery & STUN Binding Request classifiers (and SRTP exclusion)
        byte[] discordDisc = new byte[74];
        discordDisc[0] = 0x00; discordDisc[1] = 0x01; discordDisc[2] = 0x00; discordDisc[3] = 0x46;
        check(ColgramCallUdpRelay.isDiscordIpDiscovery(discordDisc, 0, discordDisc.length),
                "detects exact 74B Discord IP Discovery");
        check(!ColgramCallUdpRelay.isDiscordIpDiscovery(new byte[72], 0, 72),
                "rejects non-74B Discord packet");
        byte[] stunBind = new byte[20];
        stunBind[0] = 0x00; stunBind[1] = 0x01;
        stunBind[4] = 0x21; stunBind[5] = 0x12; stunBind[6] = (byte) 0xA4; stunBind[7] = 0x42;
        check(ColgramCallUdpRelay.isStunBindingRequest(stunBind, 0, stunBind.length),
                "detects STUN Binding Request magic cookie 0x2112A442");
        byte[] srtpAudio = new byte[64];
        srtpAudio[0] = (byte) 0x80; srtpAudio[1] = 0x78;
        check(!ColgramCallUdpRelay.isDiscordIpDiscovery(srtpAudio, 0, srtpAudio.length)
                        && !ColgramCallUdpRelay.isStunBindingRequest(srtpAudio, 0, srtpAudio.length),
                "SRTP audio frames excluded from UDP decoy injection");

        // 5d. ColgramInitialPacketReader returns immediately on short <64B HTTP request (no 250ms stall)
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final int httpPort = ss.getLocalPort();
            final byte[] shortHttp = "GET / HTTP/1.1\r\nHost: x.ru\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            Thread cliThread = new Thread(() -> {
                try (java.net.Socket c = new java.net.Socket(InetAddress.getLoopbackAddress(), httpPort)) {
                    c.setTcpNoDelay(true);
                    c.getOutputStream().write(shortHttp);
                    c.getOutputStream().flush();
                    Thread.sleep(350);
                } catch (Throwable ignored) {}
            });
            cliThread.setDaemon(true);
            cliThread.start();
            try (java.net.Socket acc = ss.accept()) {
                long tStart = System.currentTimeMillis();
                byte[] got = ColgramInitialPacketReader.readInitialPacket(acc, 2048, 8192, 250, 250);
                long dt = System.currentTimeMillis() - tStart;
                check(Arrays.equals(shortHttp, got) && dt < 150L,
                        "readInitialPacket exits immediately on short HTTP header in " + dt + "ms");
            }
        }

        // 6. IPv4-only overlay VPN (WARP tun0) & WSS failover contract
        check(!ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(false, true, true, false),
                "unprotected socket disables IPv6 under IPv4-only overlay VPN");
        check(ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(true, true, true, false),
                "VPN-protected socket keeps physical dual-stack IPv6 even when overlay VPN is IPv4-only");
        check(ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(false, true, true, true),
                "dual-stack VPN with global tun IPv6 keeps IPv6 enabled");
        check(ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(false, true, false, false),
                "raw dual-stack LTE/Wi-Fi without overlay VPN keeps IPv6 enabled");
        check(!ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(true, false, false, false),
                "IPv4-only physical network keeps IPv6 disabled");

        check(ColgramDpiBypass.isWsCapableForSession(false, false, false),
                "main local bypass keeps WSS failover enabled even under overlay VPN");
        check(ColgramDpiBypass.isWsCapableForSession(true, true, false),
                "whole-device DPI keeps WSS failover for Telegram DCs");
        check(!ColgramDpiBypass.isWsCapableForSession(true, true, true),
                "whole-device DPI skips WSS wrapping for 149.154.167.220 itself");
        check(!ColgramDpiBypass.isWsCapableForSession(true, false, false),
                "call-only SOCKS tunnel does not wrap traffic in WSS");

        // 7. Track 3: VIDEO_STREAM_STALL_DOMAINS isolation, late-SNI split1 alignment, YouTube ladder,
        //    weak-strategy throttle escalation, and Google ECS DoH backoff
        check(ColgramDpiBypass.isVideoStreamStallDomain("googlevideo.com"), "googlevideo.com in VIDEO_STREAM_STALL_DOMAINS");
        check(ColgramDpiBypass.isVideoStreamStallDomain("rr2---sn-4g5ednsd.googlevideo.com"), "subdomain googlevideo.com in VIDEO_STREAM_STALL_DOMAINS");
        check(!ColgramDpiBypass.isVideoStreamStallDomain("ytimg.com"), "ytimg.com MUST NOT be in VIDEO_STREAM_STALL_DOMAINS");
        check(!ColgramDpiBypass.isVideoStreamStallDomain("ggpht.com"), "ggpht.com MUST NOT be in VIDEO_STREAM_STALL_DOMAINS");
        check(!ColgramDpiBypass.isVideoStreamStallDomain("youtube.com"), "youtube.com MUST NOT be in VIDEO_STREAM_STALL_DOMAINS");
        check(ColgramDpiBypass.isStreamingOrVoiceDomain("youtubei.googleapis.com"), "youtubei.googleapis.com excluded from MSS=88");
        check(ColgramDpiBypass.isStreamingOrVoiceDomain("play.googleapis.com"), "play.googleapis.com excluded from MSS=88");

        byte[] lateYtHello = buildClientHello(ytCdn, 1850);
        int[] lateSni = ColgramTlsMimic.findTlsSniSpan(lateYtHello, lateYtHello.length);
        check(lateSni != null && ColgramTlsMimic.findSldMidpoint(lateYtHello, lateSni[0], lateSni[1]) > 1800,
                "synthetic late-SNI PQ ClientHello has sldMid > 1800");
        ColgramNativeDesync.PreparedDesync latePrep =
                ColgramNativeDesync.prepareTlsOrRawPayload(lateYtHello, 0, lateYtHello.length, true, true, false, 0);
        check(latePrep.split1 > 1800 && latePrep.split1 + 5 < latePrep.payload.length
                        && latePrep.payload[latePrep.split1] == 0x16
                        && latePrep.payload[latePrep.split1 + 1] == 0x03,
                "late-SNI PQ ClientHello aligns split1 to the TLS record boundary inside SNI");
        String leftWire = new String(latePrep.payload, 0, latePrep.split1, StandardCharsets.ISO_8859_1);
        String rightWire = new String(latePrep.payload, latePrep.split1,
                latePrep.payload.length - latePrep.split1, StandardCharsets.ISO_8859_1);
        check(!leftWire.contains("googlevideo.com") && !rightWire.contains("googlevideo.com"),
                "late-SNI split1 severs googlevideo.com across left/right halves");

        ColgramDpiBypass.resetStrategyStateForTest(true, ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC);
        try {
            int[] gvPlan = ColgramDpiBypass.buildReplayPlan("googlevideo.com", true, true, 12);
            check(gvPlan[0] == ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC
                            && gvPlan[1] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL3_TLSREC
                            && gvPlan[2] == ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC
                            && gvPlan[3] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL5_TLSREC
                            && gvPlan[4] == ColgramDpiBypass.STRATEGY_NATIVE_OOB1_ONLY_TLSREC
                            && gvPlan[5] == ColgramDpiBypass.STRATEGY_NATIVE_OOB_DISORDER_TLSREC,
                    "googlevideo.com plan uses CG86 GGC-safe Wave 1/2 ordering");
            check(ColgramDpiBypass.isWeakThrottleSusceptibleStrategy(ColgramDpiBypass.STRATEGY_PLAIN_TLS)
                            && ColgramDpiBypass.isWeakThrottleSusceptibleStrategy(ColgramDpiBypass.STRATEGY_SPLIT_1)
                            && ColgramDpiBypass.isWeakThrottleSusceptibleStrategy(ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC)
                            && !ColgramDpiBypass.isWeakThrottleSusceptibleStrategy(ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC),
                    "weak throttle-susceptible strategy classification");
            ColgramDpiBypass.reportHostStrategyResult("googlevideo.com", ColgramDpiBypass.STRATEGY_PLAIN_TLS, true, false);
            int[] preEsc = ColgramDpiBypass.buildReplayPlan("googlevideo.com", true, true, 6);
            check(preEsc[0] == ColgramDpiBypass.STRATEGY_PLAIN_TLS,
                    "pre-escalation confirmed weak strategy starts at plan[0]");
            ColgramDpiBypass.demoteAndEscalateVideoStrategy(
                    "googlevideo.com", "rr5.googlevideo.com", ColgramDpiBypass.STRATEGY_PLAIN_TLS, -1L);
            int[] escPlan = ColgramDpiBypass.buildReplayPlanForSni("googlevideo.com", "rr5.googlevideo.com", true, true, 6);
            check(escPlan[0] == ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC,
                    "demoteAndEscalateVideoStrategy escalates throttled weak strategy to DISORDER_TLSREC");
        } finally {
            ColgramDpiBypass.resetStrategyStateForTest(false, ColgramDpiBypass.STRATEGY_SPLIT_1);
        }

        ColgramDohResolver.resetGoogleEcsBackoffForTest();
        try {
            long t0 = 1_000_000L;
            check(!ColgramDohResolver.isGoogleEcsBackedOff(t0), "Google ECS starts un-backed-off");
            ColgramDohResolver.recordGoogleEcsSlowLoss(t0);
            check(!ColgramDohResolver.isGoogleEcsBackedOff(t0 + 10L), "single slow loss does not back off yet");
            ColgramDohResolver.recordGoogleEcsSlowLoss(t0 + 20L);
            check(ColgramDohResolver.isGoogleEcsBackedOff(t0 + 30_000L), "two consecutive slow losses back off Google ECS for 5m");
            check(!ColgramDohResolver.isGoogleEcsBackedOff(t0 + 5L * 60_000L + 100L), "Google ECS backoff expires after 5m");
            ColgramDohResolver.recordGoogleEcsFailure(t0 + 100L);
            check(ColgramDohResolver.isGoogleEcsBackedOff(t0 + 60_000L), "TCP/TLS failure immediately backs off Google ECS for 5m");
            ColgramDohResolver.recordGoogleEcsFastWin();
            check(!ColgramDohResolver.isGoogleEcsBackedOff(t0 + 60_000L), "fast Google ECS win clears backoff");
        } finally {
            ColgramDohResolver.resetGoogleEcsBackoffForTest();
        }

        System.out.println("ColgramYoutubeBypassTest: " + checks + " checks PASS");
    }
}

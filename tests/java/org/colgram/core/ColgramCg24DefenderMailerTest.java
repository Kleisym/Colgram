package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM verification suite for CG24 WS-3:
 *  - Expanded ColgramSecurityPolicy redaction, scoring, crash classifier, loopback drift, report export
 *  - Upgraded ColgramColemailerEngine SLOWMODE parsing, overflow-safe schedule parser, in-flight leases,
 *    rollback accounting, CAMPEX multi-folder serialization, candidate filtering, templates, delivery log,
 *    and opt-in Saved-Messages `!инструкция` command parser.
 */
public final class ColgramCg24DefenderMailerTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void testExpandedLogRedactionAndReportExport() {
        String raw = "bot=123456789:AAH_myRealSecretToken1234567890 "
                + "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abc.def\n"
                + "phone=+79161234567 "
                + "secret=ee0123456789abcdef0123456789abcdef "
                + "rawhex=ddabcdef0123456789abcdef0123456789\n"
                + "proxy_pass=s3cr3tPass! api_hash=abcdef1234567890 "
                + "socks5://alice:myUriPass@192.168.1.44:1080\n"
                + "Cookie: session_id=xyz987; auth=secret\n"
                + "openai=sk-testSecretKey1234567890abcd "
                + "gh=ghp_1234567890abcdefghij1234567890 "
                + "google=AIzaSyDummyKey12345678901234567\n"
                + "mail=user.name@example.org "
                + "public=149.154.167.51 local=127.0.0.1:9876 zero=0.0.0.0";
        String clean = ColgramSecurityPolicy.redactSensitiveLogs(raw);

        check(clean.contains("123456789:<REDACTED_TOKEN>"), "preserves bot token redaction marker");
        check(clean.contains("<REDACTED_BEARER>"), "preserves bearer marker");
        check(clean.contains("+<REDACTED_PHONE>"), "preserves phone marker");
        check(!clean.contains("ee0123456789abcdef"), "strips MTProxy kv secret");
        check(!clean.contains("ddabcdef0123456789"), "strips standalone dd hex MTProxy secret");
        check(!clean.contains("s3cr3tPass"), "strips proxy_pass");
        check(!clean.contains("abcdef1234567890"), "strips api_hash");
        check(!clean.contains("myUriPass"), "strips URI userinfo password");
        check(!clean.contains("session_id=xyz987"), "strips Cookie header");
        check(!clean.contains("sk-testSecretKey"), "strips OpenAI sk- key");
        check(!clean.contains("ghp_1234567890"), "strips GitHub ghp_ token");
        check(!clean.contains("AIzaSyDummyKey"), "strips AIza key");
        check(!clean.contains("user.name@example.org"), "strips email");
        check(!clean.contains("149.154.167.51"), "strips public IPv4");
        check(!clean.contains("192.168.1.44"), "strips LAN IPv4");
        check(clean.contains("127.0.0.1:9876"), "preserves loopback 127.0.0.1 for local diagnostics");
        check(clean.contains("0.0.0.0"), "preserves 0.0.0.0");

        List<ColgramSecurityPolicy.AuditFinding> list = Arrays.asList(
                new ColgramSecurityPolicy.AuditFinding("a", "net", "ok", "127.0.0.1:8888", ColgramSecurityPolicy.STATUS_SEALED),
                new ColgramSecurityPolicy.AuditFinding("b", "net", "fix", "restarted", ColgramSecurityPolicy.STATUS_AUTO_FIXED),
                new ColgramSecurityPolicy.AuditFinding("c", "sync", "act", "conflict", ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION),
                new ColgramSecurityPolicy.AuditFinding("d", "ota", "warn", "stale .part", ColgramSecurityPolicy.STATUS_WARNING)
        );
        checkEq(50, ColgramSecurityPolicy.computeScorePercent(list),
                "NEEDS_USER_ACTION and WARNING must both reduce score (2/4 = 50%)");
        checkEq("НУЖНО ДЕЙСТВИЕ", list.get(2).statusBadge(), "NEEDS_USER_ACTION Russian badge");

        String report = ColgramSecurityPolicy.formatRedactedDiagnosticReport(
                "manual", 50, list, "leaked phone=+79998887766 ip=8.8.8.8");
        check(!report.contains("79998887766") && !report.contains("8.8.8.8"), "exported report must redact extra context");
        check(report.contains("127.0.0.1:8888"), "exported report preserves loopback port");
    }

    private static void testCrashClassifierAndLoopbackDrift() {
        String sampleLog = ""
                + "===== 2026-12-06 10:00:00  note =====\n"
                + "informational note only\n"
                + "===== 2026-12-06 11:00:00  java =====\n"
                + "thread: main  id=1\n"
                + "java.lang.OutOfMemoryError: Failed to allocate 64MB\n"
                + "===== 2026-12-06 12:00:00  native_signal =====\n"
                + "SIGSEGV at 0x00000000\n"
                + "===== 2026-12-06 13:00:00  java =====\n"
                + "thread: worker  id=9\n"
                + "java.lang.IllegalStateException: boom\n";
        ColgramSecurityPolicy.CrashSummary sum = ColgramSecurityPolicy.analyzeCrashLog(sampleLog, 0L, 0L);
        checkEq(3, sum.totalRecent, "notes ignored; 3 crashes counted");
        checkEq(1, sum.oomCount, "1 OOM crash");
        checkEq(1, sum.nativeSignalCount, "1 native signal crash");
        checkEq(2, sum.javaExceptionCount, "2 java crashes (including OOM)");
        check(sum.latestSummary.contains("IllegalStateException"), "captures latest summary");

        check(ColgramSecurityPolicy.isLoopbackPortStale("127.0.0.1", 9001, 9002), "mismatched loopback port is stale");
        check(!ColgramSecurityPolicy.isLoopbackPortStale("127.0.0.1", 9002, 9002), "matching loopback port is healthy");
        check(!ColgramSecurityPolicy.isLoopbackPortStale("149.154.167.51", 443, 9002), "remote proxy is not loopback drift");
    }

    private static void testColemailerBugfixesAndExtendedCampaign() {
        // 1. SLOWMODE_WAIT parsing + overflow-safe schedule
        checkEq(900L, ColgramColemailerEngine.parseFloodWaitSeconds("SLOWMODE_WAIT_900"), "SLOWMODE_WAIT_900 must parse 900s");
        checkEq(45L, ColgramColemailerEngine.parseFloodWaitSeconds("FLOOD_WAIT_45"), "FLOOD_WAIT_45 must still parse 45s");
        ColgramColemailerEngine.ScheduleSpec huge = ColgramColemailerEngine.parseSchedule("99999999999999999999999999 сек");
        check(huge.intervalSec > 0L, "overflowing schedule digits must clamp without throwing");

        // 2. In-flight lease eliminates 0ms busy-spin & duplicate collectDueBroadcasts
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        ColgramColemailerEngine.BroadcastCampaign c = new ColgramColemailerEngine.BroadcastCampaign(
                "spin_guard", "Привет, {first_name}!", ColgramColemailerEngine.MODE_INTERVAL, 60L, 0, "Work");
        c.ownerAccount = 0;
        c.targetChats.add(-100500L);
        c.folderIds.add(2);
        c.folderIds.add(5);
        c.folderNames.add("Work");
        c.folderNames.add("Clients");
        c.includeChatIds.add(12345L);
        c.excludeChatIds.add(-100999L);
        c.filterFlags = ColgramColemailerEngine.FILTER_SKIP_MUTED | ColgramColemailerEngine.FILTER_SKIP_BOTS;
        c.minDelaySec = 3;
        c.maxDelaySec = 9;
        c.batchSize = 15;
        c.batchPauseSec = 45;
        c.repeatIntervalMin = 30;
        c.mediaPath = "/cache/promo.jpg";
        eng.addOrUpdateCampaign(c);
        eng.armMissingBaselines(0, 1000L);

        // At t=1065s, target is overdue -> delay 0ms
        checkEq(0L, eng.getNextDueCampaignDelayMs(0, 1_065_000L), "overdue campaign returns 0ms before lease");
        eng.reserveBroadcastInFlight(c, -100500L, 1_065_000L, 20_000L);
        checkEq(20_000L, eng.getNextDueCampaignDelayMs(0, 1_065_000L), "in-flight lease prevents 0ms UI spin");
        check(eng.collectDueBroadcasts(0, 1065L).isEmpty(), "in-flight chat must not be re-collected");
        eng.releaseBroadcastInFlight(c.name, -100500L);
        checkEq(1, eng.collectDueBroadcasts(0, 1065L).size(), "released chat becomes due again");

        // 3. Rollback accounting on async MTProto send failure
        eng.markBroadcastSent(c, -100500L, 1065L);
        eng.recordCampaignDispatchOutcome(c.name, true, null);
        checkEq(1, c.sentCount, "sentCount incremented");
        eng.rollbackClientSendAndRecordFailure(c.name, -100500L, 1000L, "SLOWMODE_WAIT_120");
        checkEq(0, c.sentCount, "rollback restores sentCount");
        checkEq(1, c.failedCount, "rollback increments failedCount");
        checkEq(1000L, c.chatLastSentAt.get(-100500L), "rollback restores previous lastSentAt");

        // 4. CAMPEX serialization round-trip preserves all extended fields & stats
        String state = eng.serializeState();
        ColgramColemailerEngine restored = ColgramColemailerEngine.newStandaloneForTest();
        restored.loadFromSerializedState(state);
        ColgramColemailerEngine.BroadcastCampaign rc = restored.getCampaign("spin_guard");
        check(rc != null, "campaign restored");
        check(rc.folderIds.contains(2) && rc.folderIds.contains(5), "multi-folder IDs restored");
        check(rc.folderNames.contains("Work") && rc.folderNames.contains("Clients"), "multi-folder names restored");
        check(rc.includeChatIds.contains(12345L) && rc.excludeChatIds.contains(-100999L), "include/exclude IDs restored");
        checkEq(c.filterFlags, rc.filterFlags, "filterFlags restored");
        checkEq(3, rc.minDelaySec, "minDelaySec restored");
        checkEq(9, rc.maxDelaySec, "maxDelaySec restored");
        checkEq(15, rc.batchSize, "batchSize restored");
        checkEq(45, rc.batchPauseSec, "batchPauseSec restored");
        checkEq(30, rc.repeatIntervalMin, "repeatIntervalMin restored");
        checkEq("/cache/promo.jpg", rc.mediaPath, "mediaPath restored");
        checkEq(1, rc.failedCount, "failedCount restored");
        checkEq("SLOWMODE_WAIT_120", rc.lastError, "lastError restored");

        // 5. Delivery log ring buffer bounded to 1024 (MAX_DELIVERY_LOG)
        int maxLog = 1024;
        int totalLogs = maxLog + 22;
        for (int i = 0; i < totalLogs; i++) {
            eng.recordDelivery("spin_guard", -1000L - i, "Chat " + i, ColgramColemailerEngine.DELIVERY_SENT, "ok");
        }
        List<ColgramColemailerEngine.DeliveryEntry> log = eng.listDeliveryLog(totalLogs + 50);
        checkEq(maxLog, log.size(), "delivery log bounded at 1024 entries");
        checkEq("Chat " + (totalLogs - 1), log.get(0).chatTitle, "newest entry first");
        eng.clearDeliveryLog();
        check(eng.listDeliveryLog(10).isEmpty(), "clearDeliveryLog empties buffer");
    }

    private static void testCandidateFilteringTemplatesAndBangCommands() {
        long selfId = 55555L;
        List<ColgramColemailerEngine.DialogCandidate> raw = Arrays.asList(
                new ColgramColemailerEngine.DialogCandidate(selfId, "Saved", "me", false, false, false, false, true, false),
                new ColgramColemailerEngine.DialogCandidate(777000L, "Telegram", "", false, false, false, false, true, false),
                new ColgramColemailerEngine.DialogCandidate(101L, "Alice", "alice", false, false, false, false, true, false),
                new ColgramColemailerEngine.DialogCandidate(102L, "MutedBob", "bob", true, false, false, false, true, false),
                new ColgramColemailerEngine.DialogCandidate(103L, "HelperBot", "hbot", false, true, false, false, true, false),
                new ColgramColemailerEngine.DialogCandidate(-201L, "ArchiveGrp", "", false, false, true, false, false, true),
                new ColgramColemailerEngine.DialogCandidate(-202L, "ReadOnlyCh", "news", false, false, false, true, false, true),
                new ColgramColemailerEngine.DialogCandidate(-203L, "ActiveGrp", "team", false, false, false, false, false, true),
                new ColgramColemailerEngine.DialogCandidate(104L, "ExcludedUser", "ex", false, false, false, false, true, false)
        );
        int flags = ColgramColemailerEngine.FILTER_SKIP_MUTED
                | ColgramColemailerEngine.FILTER_SKIP_BOTS
                | ColgramColemailerEngine.FILTER_SKIP_ARCHIVED
                | ColgramColemailerEngine.FILTER_SKIP_READONLY_CHANNELS;
        Set<Long> include = new HashSet<>(Collections.singletonList(102L)); // explicitly include MutedBob
        Set<Long> exclude = new HashSet<>(Collections.singletonList(104L)); // explicitly exclude 104
        List<ColgramColemailerEngine.DialogCandidate> filtered =
                ColgramColemailerEngine.filterCandidates(raw, selfId, flags, include, exclude);
        checkEq(3, filtered.size(), "expected Alice, included MutedBob, ActiveGrp; got " + filtered.size());
        checkEq(101L, filtered.get(0).dialogId, "Alice included");
        checkEq(102L, filtered.get(1).dialogId, "explicit include overrides muted filter");
        checkEq(-203L, filtered.get(2).dialogId, "ActiveGrp included");

        List<ColgramColemailerEngine.DialogCandidate> dmsOnly =
                ColgramColemailerEngine.filterCandidates(raw, selfId, flags | ColgramColemailerEngine.FILTER_DMS_ONLY, null, exclude);
        checkEq(1, dmsOnly.size(), "DMs only leaves Alice");

        String rendered = ColgramColemailerEngine.renderBroadcastTemplate(
                "Привет, {first_name} ({name}, {username}) в {time}!", "Иван Петров", "ivanp", 9, 5);
        check(rendered.contains("Иван") && rendered.contains("Иван Петров")
                && rendered.contains("@ivanp") && rendered.contains("09:05"),
                "template substitution failed: " + rendered);

        // !bang commands
        checkEq("help", ColgramColemailerEngine.parseBangCommand("!инструкция").action, "!инструкция");
        checkEq("help", ColgramColemailerEngine.parseBangCommand("!помощь").action, "!помощь");
        checkEq("status", ColgramColemailerEngine.parseBangCommand("!статус").action, "!статус");
        checkEq("folders", ColgramColemailerEngine.parseBangCommand("!папки").action, "!папки");
        ColgramColemailerEngine.BangCommand fCmd = ColgramColemailerEngine.parseBangCommand("!папка Работа");
        check(fCmd.valid && "folder".equals(fCmd.action) && "Работа".equals(fCmd.rawArg), "!папка arg");
        check(!ColgramColemailerEngine.parseBangCommand("!папка").valid, "!папка without arg invalid");
        ColgramColemailerEngine.BangCommand tCmd = ColgramColemailerEngine.parseBangCommand("!текст Строка 1\nСтрока 2");
        check(tCmd.valid && "Строка 1\nСтрока 2".equals(tCmd.rawArg), "!текст preserves multiline");
        ColgramColemailerEngine.BangCommand iCmd = ColgramColemailerEngine.parseBangCommand("!интервал 8-3");
        check(iCmd.valid && iCmd.intA == 3 && iCmd.intB == 8, "!интервал normalizes min..max");
        ColgramColemailerEngine.BangCommand bCmd = ColgramColemailerEngine.parseBangCommand("!пачка 12 40");
        check(bCmd.valid && bCmd.intA == 12 && bCmd.intB == 40, "!пачка parses N and sec");
        checkEq("filters", ColgramColemailerEngine.parseBangCommand("!фильтры мут").action, "!фильтры");
        checkEq("dry_run", ColgramColemailerEngine.parseBangCommand("!тест").action, "!тест");
        checkEq("start", ColgramColemailerEngine.parseBangCommand("!старт").action, "!старт");
        checkEq("pause", ColgramColemailerEngine.parseBangCommand("!пауза").action, "!пауза");
        checkEq("resume", ColgramColemailerEngine.parseBangCommand("!продолжить").action, "!продолжить");
        checkEq("stop", ColgramColemailerEngine.parseBangCommand("!стоп").action, "!стоп");
        checkEq("reset", ColgramColemailerEngine.parseBangCommand("!сброс").action, "!сброс");
        check(ColgramColemailerEngine.parseBangCommand("!неизвестная_команда") == null, "unknown ! text must pass through");
        check(ColgramColemailerEngine.parseBangCommand("Привет!") == null, "normal text must return null");
        String help = ColgramColemailerEngine.formatBangInstructionText();
        check(help.contains("!инструкция") && help.contains("Избранном") && help.contains("!папка") && help.contains("!старт"),
                "instruction text contains required Russian commands and safety warning");
    }

    private static void testCg24CoreBugfixRegressions() throws Exception {
        // 1. SecurityPolicy.inspectUrl must inspect URLs with unencoded spaces / Cyrillic paths (#876 P2)
        ColgramSecurityPolicy.UrlThreatReport phish = ColgramSecurityPolicy.inspectUrl(
                "http://admin:pass@раураl.com/привет мир?utm_source=tg&id=1", true);
        check(phish.isCleartextHttp, "unencoded Cyrillic path must still flag cleartext HTTP");
        check(phish.hasUserinfoTrick, "unencoded Cyrillic path must still flag userinfo deception");
        check(phish.isPunycodeHomograph, "unencoded Cyrillic path must still flag punycode homograph");
        checkEq(1, phish.strippedTrackers, "tracker must still be stripped");

        ColgramSecurityPolicy.UrlThreatReport punySpaced = ColgramSecurityPolicy.inspectUrl(
                "https://xn--e1afmkfd.xn--p1ai/каталог товаров", false);
        check(punySpaced.isPunycodeHomograph, "xn-- host with unencoded Cyrillic space path must flag punycode");
        check(!punySpaced.isCleartextHttp, "HTTPS must not flag cleartext");

        // 2. Colemailer media-only campaigns & syncFolderTargets filtering (#876 #16)
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        ColgramColemailerEngine.BroadcastCampaign mediaOnly = new ColgramColemailerEngine.BroadcastCampaign(
                "media_only", "", ColgramColemailerEngine.MODE_INTERVAL, 60L, 0, "Promo");
        mediaOnly.ownerAccount = 0;
        mediaOnly.mediaPath = "/cache/flyer.jpg";
        mediaOnly.includeChatIds.add(8888L);
        mediaOnly.excludeChatIds.add(-100222L);
        eng.addOrUpdateCampaign(mediaOnly);

        check(eng.hasActiveCampaigns(), "media-only campaign must count as active");
        checkEq(1, eng.getActiveCampaignCount(0), "media-only campaign counted for owner account");

        Set<Long> folderIds = new HashSet<>(Arrays.asList(
                -100111L,
                -100222L, // excluded
                0x4000000000000001L, // encrypted dialog high-bit
                0x2000000000000002L  // folder dialog high-bit
        ));
        eng.syncFolderTargets(0, "Promo", folderIds);
        check(mediaOnly.targetChats.contains(-100111L), "valid folder chat included");
        check(mediaOnly.targetChats.contains(8888L), "explicit includeChatIds merged by syncFolderTargets");
        check(!mediaOnly.targetChats.contains(-100222L), "excludeChatIds respected by syncFolderTargets");
        check(!mediaOnly.targetChats.contains(0x4000000000000001L), "encrypted dialog excluded by syncFolderTargets");
        check(!mediaOnly.targetChats.contains(0x2000000000000002L), "folder dialog excluded by syncFolderTargets");

        eng.armMissingBaselines(0, 1000L);
        checkEq(0L, eng.getNextDueCampaignDelayMs(0, 1_065_000L), "media-only campaign becomes due after interval");
        checkEq(2, eng.collectDueBroadcasts(0, 1065L).size(), "media-only campaign dispatches to both valid targets");

        ColgramColemailerEngine.BroadcastCampaign mediaRot = new ColgramColemailerEngine.BroadcastCampaign(
                "media_rot2", "", ColgramColemailerEngine.MODE_INTERVAL, 60L, 0, "Promo");
        mediaRot.mediaPath = "/cache/flyer2.jpg";
        eng.addOrUpdateCampaign(mediaRot);
        eng.setRotation("rot_media", Arrays.asList("media_rot2", "media_only"));
        ColgramColemailerEngine.BroadcastCampaign picked = eng.resolveRotatedCampaign(mediaOnly, -100111L);
        checkEq("media_rot2", picked.name, "rotation must accept media-only campaign");

        // 3. PersistentBackup strips KeyStore-bound keys from colgram_account_vault.xml (#876 #3)
        String rawVaultXml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                + "<map>\n"
                + "    <string name=\"wrapped_master_v1\">AAAA</string>\n"
                + "    <string name=\"wrapped_iv_v1\">BBBB</string>\n"
                + "    <string name=\"fallback_salt_v1\">CCCC</string>\n"
                + "    <string name=\"vault_index_v1\">[{\"k\":1}]</string>\n"
                + "    <int name=\"pin_counter\" value=\"3\" />\n"
                + "    <int name=\"pin_order_user_42\" value=\"1\" />\n"
                + "</map>\n";
        String strippedXml = new String(
                ColgramPersistentBackup.stripKeyStoreVaultKeysFromXml(rawVaultXml.getBytes(StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8);
        check(!strippedXml.contains("wrapped_master_v1"), "wrapped_master_v1 stripped");
        check(!strippedXml.contains("wrapped_iv_v1"), "wrapped_iv_v1 stripped");
        check(!strippedXml.contains("fallback_salt_v1"), "fallback_salt_v1 stripped");
        check(!strippedXml.contains("vault_index_v1"), "vault_index_v1 stripped");
        check(strippedXml.contains("pin_counter") && strippedXml.contains("pin_order_user_42"),
                "non-KeyStore pin preferences preserved");

        // 4. StorageCapEnforcer shadow preview key parser (#876 #20c)
        long[] parsed = ColgramStorageCapEnforcer.parseShadowPreviewKey("-1001234567890_42.webp");
        check(parsed != null && parsed[0] == -1001234567890L && parsed[1] == 42L,
                "parses negative channel dialogId + messageId");
        check(ColgramStorageCapEnforcer.parseShadowPreviewKey(".nomedia") == null, "ignores .nomedia");

        // 5. StorageOptimizer.atomicReplaceFile preserves backup integrity (#876 #5)
        File tmpDir = Files.createTempDirectory("cg24_atomic_test").toFile();
        try {
            File target = new File(tmpDir, "orig.dat");
            File tmpSrc = new File(tmpDir, "next.tmp");
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write("ORIGINAL".getBytes(StandardCharsets.UTF_8));
            }
            try (FileOutputStream fos = new FileOutputStream(tmpSrc)) {
                fos.write("UPDATED".getBytes(StandardCharsets.UTF_8));
            }
            check(ColgramStorageOptimizer.atomicReplaceFile(tmpSrc, target), "atomicReplaceFile succeeds");
            checkEq("UPDATED", new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8),
                    "target replaced with updated bytes");
            check(!new File(target.getAbsolutePath() + ".cgorig").exists(), "backup removed after success");
        } finally {
            File[] children = tmpDir.listFiles();
            if (children != null) {
                for (File f : children) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }

        // 6. ColgramUpdater .part filename version scoping (#876 #12)
        String p1 = ColgramUpdater.derivePartFileName("Colgram.apk", "12.10.6-ci234", "https://ex/Colgram.apk");
        String p2 = ColgramUpdater.derivePartFileName("Colgram.apk", "12.10.6-ci235", "https://ex/Colgram.apk");
        check(!p1.equals(p2) && p1.endsWith(".apk.part") && p2.endsWith(".apk.part"),
                "different versions must produce distinct .apk.part filenames");

        // 7. ColgramHttp.readHttpBody chunked decoding + multi-byte UTF-8 boundary + cap (#876 #14)
        byte[] utf8Bytes = "Привет 🚀 мир!".getBytes(StandardCharsets.UTF_8);
        // Split mid-UTF-8 codepoint across two chunks (byte 1 cuts inside 'П')
        byte[] chunk1 = Arrays.copyOfRange(utf8Bytes, 0, 1);
        byte[] chunk2 = Arrays.copyOfRange(utf8Bytes, 1, utf8Bytes.length);
        java.io.ByteArrayOutputStream wire = new java.io.ByteArrayOutputStream();
        wire.write((Integer.toHexString(chunk1.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        wire.write(chunk1);
        wire.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        wire.write((Integer.toHexString(chunk2.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        wire.write(chunk2);
        wire.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        byte[] decoded = ColgramHttp.readHttpBody(new ByteArrayInputStream(wire.toByteArray()), true, 4096);
        checkEq("Привет 🚀 мир!", new String(decoded, StandardCharsets.UTF_8),
                "chunked decoder preserves split multi-byte UTF-8");

        boolean capThrown = false;
        try {
            byte[] huge = new byte[2048];
            ColgramHttp.readHttpBody(new ByteArrayInputStream(huge), false, 1024);
        } catch (IOException expected) {
            capThrown = true;
        }
        check(capThrown, "readHttpBody must reject payload exceeding cap");

        // 8. ColgramAiChatStore defensive snapshot + CME-free messages iteration (#876 P2)
        ColgramAiChatStore.resetForTest();
        ColgramAiChatStore.ChatSession live = ColgramAiChatStore.createNewSession("TestCME");
        ColgramAiChatStore.appendMessage(live.id, "user", "msg1", "");
        List<ColgramAiChatStore.ChatSession> snapList = ColgramAiChatStore.listSessions();
        snapList.get(0).messages.clear();
        checkEq(1, ColgramAiChatStore.getSessionMessages(live.id).size(),
                "mutating listSessions() snapshot must not mutate store");
        for (ColgramAiChatStore.ChatMessage m : live.messages) {
            ColgramAiChatStore.appendMessage(live.id, "assistant", "reply_to_" + m.text, "");
        }
        checkEq(2, live.getMessagesSnapshot().size(), "concurrent iteration + append must not throw CME");
        ColgramAiChatStore.resetForTest();
    }

    private static void testCg25RichEntitiesPersistenceAndTemplateShifting() {
        // 1. TextEntity JSON round-trip across all 12 entity types + escaping & unknown-key tolerance
        List<ColgramColemailerEngine.TextEntity> allTypes = Arrays.asList(
                new ColgramColemailerEngine.TextEntity("bold", 0, 5, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("italic", 1, 4, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("underline", 6, 3, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("strike", 10, 4, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("code", 15, 3, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("pre", 19, 8, 0L, "", "java", false, 0L),
                new ColgramColemailerEngine.TextEntity("spoiler", 28, 6, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("blockquote", 35, 10, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("blockquote", 46, 12, 0L, "", "", true, 0L),
                new ColgramColemailerEngine.TextEntity("text_url", 59, 4, 0L, "https://example.com/a?x=1&q=\"hi\"", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("url", 64, 12, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("custom_emoji", 77, 2, 5368324170671202286L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("mention_name", 80, 5, 0L, "", "", false, 987654321L)
        );
        String json = ColgramColemailerEngine.serializeEntitiesJson(allTypes);
        check(json.contains("\"d\":5368324170671202286"), "serializes 64-bit custom_emoji doc id");
        check(json.contains("\"c\":true"), "serializes collapsed blockquote");
        check(json.contains("\"lang\":\"java\""), "serializes pre language");
        List<ColgramColemailerEngine.TextEntity> parsed = ColgramColemailerEngine.deserializeEntitiesJson(json);
        checkEq(allTypes.size(), parsed.size(), "all 13 entities round-trip through JSON");
        checkEq("https://example.com/a?x=1&q=\"hi\"", parsed.get(9).url, "escaped URL quotes round-trip");
        checkEq(5368324170671202286L, parsed.get(11).documentId, "64-bit custom_emoji documentId round-trip");
        checkEq(987654321L, parsed.get(12).userId, "mention_name userId round-trip");
        check(!parsed.get(7).collapsed && parsed.get(8).collapsed, "blockquote collapsed flag preserved");

        // Unknown keys & unicode escapes tolerated without throwing
        List<ColgramColemailerEngine.TextEntity> tolerant = ColgramColemailerEngine.deserializeEntitiesJson(
                "[{\"t\":\"text_url\",\"o\":0,\"l\":3,\"u\":\"https://t.me/\\u0061bc\",\"future\":{\"nested\":[1,2]}}]");
        checkEq(1, tolerant.size(), "parser ignores unknown nested keys");
        checkEq("https://t.me/abc", tolerant.get(0).url, "parser decodes \\uXXXX escape");
        check(ColgramColemailerEngine.deserializeEntitiesJson("not-json").isEmpty(), "malformed json returns empty safely");

        // 2. CAMPEX 17-col round-trip + backward compatibility with 13-col & 16-col saved states
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        ColgramColemailerEngine.BroadcastCampaign richCamp = new ColgramColemailerEngine.BroadcastCampaign(
                "rich_camp", "Привет, {first_name}! \uD83D\uDD25", ColgramColemailerEngine.MODE_INTERVAL, 120L, 0, "Work");
        richCamp.setEntities(Arrays.asList(
                new ColgramColemailerEngine.TextEntity("bold", 0, 21, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("custom_emoji", 22, 2, 5368324170671202286L, "", "", false, 0L)
        ));
        eng.addOrUpdateCampaign(richCamp);
        String serialized17 = eng.serializeState();
        ColgramColemailerEngine restored17 = ColgramColemailerEngine.newStandaloneForTest();
        restored17.loadFromSerializedState(serialized17);
        ColgramColemailerEngine.BroadcastCampaign rc17 = restored17.getCampaign("rich_camp");
        check(rc17 != null && rc17.getEntitiesSnapshot().size() == 2, "CAMPEX 17-col restores entities");
        checkEq(5368324170671202286L, rc17.getEntitiesSnapshot().get(1).documentId, "CAMPEX restores custom_emoji doc id");

        // resetCampaignSettings clears entities & entitiesJson
        restored17.resetCampaignSettings("rich_camp");
        check(rc17.getEntitiesSnapshot().isEmpty() && rc17.entities.isEmpty() && rc17.entitiesJson.isEmpty(),
                "resetCampaignSettings clears entities");

        // Legacy 13-col and 16-col CAMPEX states deserialize cleanly with empty entities
        String legacyStates = ""
                + "CAMP\tleg13\tHello\t0\t60\t0\tF1\t0\t1\t\t\t0\n"
                + "CAMPEX\tleg13\t2\tF1\t\t\t10\t2\t5\t10\t30\t0\t\n"
                + "CAMP\tleg16\tWorld\t0\t60\t0\tF2\t0\t1\t\t\t0\n"
                + "CAMPEX\tleg16\t3\tF2\t\t\t10\t3\t7\t12\t20\t0\t/a.jpg\t4\t1\terr\n";
        ColgramColemailerEngine legacyEng = ColgramColemailerEngine.newStandaloneForTest();
        legacyEng.loadFromSerializedState(legacyStates);
        ColgramColemailerEngine.BroadcastCampaign c13 = legacyEng.getCampaign("leg13");
        ColgramColemailerEngine.BroadcastCampaign c16 = legacyEng.getCampaign("leg16");
        check(c13 != null && c13.getEntitiesSnapshot().isEmpty() && c13.folderIds.contains(2),
                "13-col CAMPEX backward compatible");
        check(c16 != null && c16.getEntitiesSnapshot().isEmpty() && c16.sentCount == 4 && "err".equals(c16.lastError),
                "16-col CAMPEX backward compatible");

        // 3. Single-pass UTF-16 offset-safe template rendering (surrogate-pair emoji + overlapping styles)
        String tpl = "Привет, {first_name}! \uD83D\uDD25"; // len=24: "Привет, "=0..8, "{first_name}"=8..20, "! "=20..22, "🔥"=22..24
        List<ColgramColemailerEngine.TextEntity> tplEnts = Arrays.asList(
                new ColgramColemailerEngine.TextEntity("bold", 0, 21, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("italic", 8, 12, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("custom_emoji", 22, 2, 5368324170671202286L, "", "", false, 0L)
        );
        ColgramColemailerEngine.RenderedTemplate rt = ColgramColemailerEngine.renderBroadcastTemplateWithEntities(
                tpl, tplEnts, "Александр Иванов", "Александр", "alex", 9, 5);
        checkEq("Привет, Александр! \uD83D\uDD25", rt.text, "template text rendered");
        checkEq(3, rt.entities.size(), "all 3 entities preserved");
        checkEq(0, rt.entities.get(0).offset, "bold offset");
        checkEq(18, rt.entities.get(0).length, "bold length shrunk by -3 (21->18)");
        checkEq(8, rt.entities.get(1).offset, "italic offset");
        checkEq(9, rt.entities.get(1).length, "italic length matches 'Александр'");
        checkEq(19, rt.entities.get(2).offset, "custom_emoji shifted to 19");
        checkEq(2, rt.entities.get(2).length, "custom_emoji surrogate pair length=2 preserved");
        checkEq("\uD83D\uDD25", rt.text.substring(rt.entities.get(2).offset, rt.entities.get(2).offset + rt.entities.get(2).length),
                "custom_emoji slice matches exact UTF-16 surrogate pair");

        // Adjacent placeholders stay strictly disjoint & no double-expansion if user's name literally contains {time}
        String adjTpl = "{first_name}{time} \uD83D\uDE80";
        List<ColgramColemailerEngine.TextEntity> adjEnts = Arrays.asList(
                new ColgramColemailerEngine.TextEntity("bold", 0, 12, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("underline", 12, 6, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("custom_emoji", 19, 2, 111222333L, "", "", false, 0L)
        );
        ColgramColemailerEngine.RenderedTemplate adjRt = ColgramColemailerEngine.renderBroadcastTemplateWithEntities(
                adjTpl, adjEnts, "{time} \uD83D\uDE0E", "{time} \uD83D\uDE0E", "", 14, 30);
        checkEq("{time} \uD83D\uDE0E14:30 \uD83D\uDE80", adjRt.text, "single-pass prevents double expansion of literal {time}");
        checkEq(0, adjRt.entities.get(0).offset, "adjacent bold start");
        checkEq(9, adjRt.entities.get(0).length, "adjacent bold covers '{time} 😎' (9 UTF-16 units)");
        checkEq(9, adjRt.entities.get(1).offset, "adjacent underline starts disjoint at 9");
        checkEq(5, adjRt.entities.get(1).length, "adjacent underline covers '14:30'");
        checkEq("\uD83D\uDE80", adjRt.text.substring(adjRt.entities.get(2).offset, adjRt.entities.get(2).offset + adjRt.entities.get(2).length),
                "trailing custom_emoji aligned after surrogate-containing replacement");

        // Custom emoji overlapping placeholder is dropped safely
        ColgramColemailerEngine.RenderedTemplate overlapRt = ColgramColemailerEngine.renderBroadcastTemplateWithEntities(
                "Hi {name}!",
                Collections.singletonList(new ColgramColemailerEngine.TextEntity("custom_emoji", 3, 6, 999L, "", "", false, 0L)),
                "Bob", null, "", System.currentTimeMillis());
        checkEq("Hi Bob!", overlapRt.text, "nowMs overload renders text");
        check(overlapRt.entities.isEmpty(), "custom_emoji overlapping placeholder must be dropped");

        // 4. Bot API entities JSON mapping
        String botJson = ColgramColemailerEngine.toBotApiEntitiesJson(allTypes);
        check(botJson.contains("\"type\":\"strikethrough\""), "strike -> strikethrough");
        check(botJson.contains("\"type\":\"text_link\""), "text_url -> text_link");
        check(botJson.contains("\"type\":\"blockquote\""), "normal blockquote -> blockquote");
        check(botJson.contains("\"type\":\"expandable_blockquote\""), "collapsed blockquote -> expandable_blockquote");
        check(botJson.contains("\"type\":\"custom_emoji\"") && botJson.contains("\"custom_emoji_id\":\"5368324170671202286\""),
                "custom_emoji -> custom_emoji with string custom_emoji_id");
        check(botJson.contains("\"language\":\"java\""), "pre preserves language");
        check(botJson.contains("\"type\":\"text_mention\""), "mention_name -> text_mention");

        // 5. sliceAndShiftEntities trims prefix and drops partially-sliced custom_emoji
        List<ColgramColemailerEngine.TextEntity> sliced = ColgramColemailerEngine.sliceAndShiftEntities(
                Arrays.asList(
                        new ColgramColemailerEngine.TextEntity("bold", 0, 12, 0L, "", "", false, 0L),
                        new ColgramColemailerEngine.TextEntity("custom_emoji", 7, 2, 777L, "", "", false, 0L),
                        new ColgramColemailerEngine.TextEntity("custom_emoji", 5, 2, 888L, "", "", false, 0L)
                ),
                6, 12);
        checkEq(2, sliced.size(), "partially sliced custom_emoji (5..7) dropped, bold & full custom_emoji kept");
        checkEq(0, sliced.get(0).offset, "bold shifted to 0");
        checkEq(6, sliced.get(0).length, "bold clamped to slice len");
        checkEq(1, sliced.get(1).offset, "custom_emoji shifted 7-6=1");
        checkEq(2, sliced.get(1).length, "custom_emoji length preserved");
    }

    public static void main(String[] args) throws Exception {
        testExpandedLogRedactionAndReportExport();
        testCrashClassifierAndLoopbackDrift();
        testColemailerBugfixesAndExtendedCampaign();
        testCandidateFilteringTemplatesAndBangCommands();
        testCg24CoreBugfixRegressions();
        testCg25RichEntitiesPersistenceAndTemplateShifting();
        System.out.println("ColgramCg24DefenderMailerTest: PASS");
    }
}

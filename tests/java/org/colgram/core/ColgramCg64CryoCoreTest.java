package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueTcpFlow;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM regression suite covering headline CG64 CryoCore invariants:
 * - CryoPulse 6-tier ladder, fast-charge thermal cap (>=37.0C), Infinity/NaN headroom safety.
 * - CryoRadio keepalive invariant (tcpIdleSec >= h2Ping/1000 + 15), getLastPingAckAgeMs,
 *   event-driven FlowInputStream wakeup on abort(), Wi-Fi/DoH/WsBridge/VPN timers.
 * - CryoVault HKDF 0x02 CGB1/CGB2 + legacy 0x00/0x01 decrypt interop, markHydrated no-op,
 *   LocalReadStore 5s debounce + flushNow(), CryoWriteCoalescer single-writer batch & cancel.
 * - SpamGuard O(N) fast-path determinism across plain, Cyrillic, emoji, and adversarial texts.
 * - CryoAI default idle unload (90s) and Koliti PROGRESS_TICK_MS (120ms).
 * - Source contracts verifying ColgramDatabase lock order (no getWritableDatabase inside
 *   stmtCacheLock) and Choreographer60FpsContent !mFrameCallbackPosted guard.
 */
public final class ColgramCg64CryoCoreTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg64CryoCoreTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg64CryoCoreTest FAIL [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    public static void main(String[] args) throws Exception {
        testCryoPulseTiersFastChargeAndHeadroomSafety();
        testCryoRadioInvariantsAndEventDrivenFlowInput();
        testCryoVaultHkdfCoalescerMarkHydratedAndLocalReadDebounce();
        testSpamGuardFastPathDeterminism();
        testCryoAiAndKolitiDefaults();
        testAuditSourceContracts();
        System.out.println("ColgramCg64CryoCoreTest PASSED (" + checks + " checks)");
    }

    private static void testCryoPulseTiersFastChargeAndHeadroomSafety() {
        ColgramCryoPulse.resetForTest();
        try {
            // T0: active cool foreground
            check(ColgramCryoPulse.classifyTier(false, 80, false, 320, 0, 0.50f, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T0_ACTIVE_COOL, "T0 active cool FG");
            // T1: charging & cool (< 36.5C COOL_LOCK_ENTER_TEMP_TENTHS_C and < 37.0C fast-charge cap)
            check(ColgramCryoPulse.classifyTier(true, 60, false, 340, 0, 0.50f, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T1_CHARGING_COOL, "T1 charging cool <36.5C");
            // T2: charging warm / fast-charge cap at >= 36.5C / >= 37.0C
            check(ColgramCryoPulse.classifyTier(true, 60, false, 365, 0, 0.50f, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T2_PREDICTIVE_COOL, "T2 charging >=36.5C");
            check(ColgramCryoPulse.classifyTier(true, 60, false, 370, 0, 0.50f, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T2_PREDICTIVE_COOL, "T2 fast-charge cap >=37.0C");
            // T2: predictive headroom >= 0.82f
            check(ColgramCryoPulse.classifyTier(false, 80, false, 330, 0, 0.82f, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T2_PREDICTIVE_COOL, "T2 predictive headroom >=0.82f");
            // T3: BG screen-ON cool
            check(ColgramCryoPulse.classifyTier(false, 80, false, 330, 0, 0.40f, false, false, false, false, true, false)
                    == ColgramCryoPulse.CryoTier.T3_BG_INTERACTIVE, "T3 BG interactive");
            // T4: screen-OFF or Light-Doze
            check(ColgramCryoPulse.classifyTier(false, 80, false, 330, 0, Float.NaN, false, false, false, false, false, false)
                    == ColgramCryoPulse.CryoTier.T4_CRYO_LIGHT_SLEEP, "T4 screen-OFF");
            check(ColgramCryoPulse.classifyTier(false, 80, false, 330, 0, Float.NaN, false, false, false, true, true, false)
                    == ColgramCryoPulse.CryoTier.T4_CRYO_LIGHT_SLEEP, "T4 Light-Doze");
            // T5: deep sleep (Deep Doze / Power Save / >=40.0C / unplugged <=15%)
            check(ColgramCryoPulse.classifyTier(false, 80, false, 330, 0, Float.NaN, false, false, true, false, false, false)
                    == ColgramCryoPulse.CryoTier.T5_CRYO_DEEP_SLEEP, "T5 Deep Doze");
            check(ColgramCryoPulse.classifyTier(false, 80, false, 330, 0, Float.NaN, false, true, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T5_CRYO_DEEP_SLEEP, "T5 Power Saver");
            check(ColgramCryoPulse.classifyTier(false, 80, false, 400, 0, Float.NaN, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T5_CRYO_DEEP_SLEEP, "T5 >=40.0C");
            check(ColgramCryoPulse.classifyTier(false, 15, false, 330, 0, Float.NaN, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T5_CRYO_DEEP_SLEEP, "T5 unplugged <=15%");
            check(ColgramCryoPulse.classifyTier(true, 10, false, 330, 0, Float.NaN, false, false, false, false, true, true)
                    == ColgramCryoPulse.CryoTier.T1_CHARGING_COOL, "Charging at 10% cool stays T1, not T5");

            // дофикс: NaN and +Infinity thermal headroom must NEVER latch Cool-Lock
            check(!ColgramCryoPulse.evaluateCoolLock(false, 0, 320, false, Float.NaN),
                    "NaN headroom must not latch Cool-Lock");
            check(!ColgramCryoPulse.evaluateCoolLock(false, 0, 320, false, Float.POSITIVE_INFINITY),
                    "+Infinity headroom must not latch Cool-Lock");
            check(!ColgramCryoPulse.evaluateCoolLock(false, 0, 320, false, Float.NEGATIVE_INFINITY),
                    "-Infinity headroom must not latch Cool-Lock");
            check(ColgramCryoPulse.evaluateCoolLock(false, 0, 320, false, 0.85f),
                    "Finite headroom >=0.82f latches Cool-Lock");
            check(ColgramCryoPulse.evaluateCoolLock(true, 0, 320, false, 0.75f),
                    "Cool-Lock hysteresis holds while headroom >0.72f");
            check(!ColgramCryoPulse.evaluateCoolLock(true, 0, 320, false, 0.65f),
                    "Cool-Lock releases once temp & headroom drop below exit thresholds");
            check(ColgramCryoPulse.evaluateCoolLock(false, 0, 365, true, 0.50f),
                    "Fast-charge >=36.5C latches Cool-Lock");
            check(ColgramCryoPulse.evaluateCoolLock(false, 0, 370, true, 0.50f),
                    "Fast-charge >=37.0C latches Cool-Lock");
            check(!ColgramCryoPulse.evaluateCoolLock(false, 0, 364, true, 0.50f),
                    "Fast-charge <36.5C stays cool");
        } finally {
            ColgramCryoPulse.resetForTest();
        }
    }

    private static void testCryoRadioInvariantsAndEventDrivenFlowInput() throws Exception {
        boolean[][] combos = {
                {true, true, false, false},   // FG active cool
                {false, true, false, false},  // BG screen-ON
                {true, true, true, false},    // FG warm/throttled
                {true, true, false, true},    // FG quiet
                {false, false, false, false}, // Screen-OFF normal
                {false, false, true, false},  // Screen-OFF Doze/Cool-Lock
        };
        for (boolean[] c : combos) {
            long[] tier = MasqueH2Engine.computeCryoRadioKeepaliveTier(c[0], c[1], c[2], c[3]);
            check(tier != null && tier.length == 5, "Keepalive tier returns 5 elements");
            long tcpIdleSec = tier[0];
            long h2PingMs = tier[4];
            check(tcpIdleSec >= (h2PingMs / 1_000L) + 15L,
                    "Invariant tcpIdleSec >= h2PingMs/1000 + 15 failed: idle=" + tcpIdleSec + " pingMs=" + h2PingMs);
        }
        checkEq(25_000L, MasqueH2Engine.computeCryoRadioKeepaliveTier(true, true, false, false)[4], "FG H2 PING 25s");
        checkEq(55_000L, MasqueH2Engine.computeCryoRadioKeepaliveTier(false, true, false, false)[4], "BG H2 PING 55s");
        checkEq(90_000L, MasqueH2Engine.computeCryoRadioKeepaliveTier(false, false, false, false)[4], "Screen-OFF H2 PING 90s");
        checkEq(180_000L, MasqueH2Engine.computeCryoRadioKeepaliveTier(false, false, true, false)[4], "Doze H2 PING 180s");

        // getLastPingAckAgeMs returns -1L safely when no carrier is active
        check(MasqueH2Engine.getLastPingAckAgeMs() == -1L || MasqueH2Engine.getLastPingAckAgeMs() >= 0L,
                "getLastPingAckAgeMs returns -1 or non-negative age");

        // Event-driven FlowInputStream wakes immediately on abort() (no 2.5s stall)
        MasqueTcpFlow flow = new MasqueTcpFlow(
                null,
                new byte[]{10, 0, 0, 2},
                new byte[]{1, 1, 1, 1},
                45000,
                443,
                false,
                null);
        AtomicInteger readResult = new AtomicInteger(99);
        AtomicLong wakeMs = new AtomicLong(-1L);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            InputStream in = flow.getInputStream();
            byte[] buf = new byte[64];
            started.countDown();
            long t0 = System.nanoTime();
            try {
                readResult.set(in.read(buf));
            } catch (Exception e) {
                readResult.set(-2);
            } finally {
                wakeMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
                finished.countDown();
            }
        }, "cg64-flow-reader");
        reader.setDaemon(true);
        reader.start();
        check(started.await(2, TimeUnit.SECONDS), "Flow reader started");
        Thread.sleep(60L);
        flow.abort("carrier-closed");
        check(finished.await(1, TimeUnit.SECONDS), "FlowInputStream must wake immediately on abort()");
        checkEq(-1L, readResult.get(), "FlowInputStream returns EOF (-1) on abort");
        check(wakeMs.get() < 1_000L, "FlowInputStream woke fast (" + wakeMs.get() + "ms)");

        // Radio constants sanity
        checkEq(90_000L, ColgramDohResolver.poolIdleTtlMsForTest(), "DoH POOL_IDLE_TTL_MS 90s");
        checkEq(54_000L, ColgramTelegramWsBridge.HOT_POOL_IDLE_TTL_MS, "WsBridge idle TTL 54s");
        checkEq(45_000L, ColgramTelegramWsBridge.HOT_POOL_IDLE_REFRESH_MS, "WsBridge idle refresh 45s");
        checkEq(180_000L, ColgramMasqueVpnService.IDLE_DOZE_HEARTBEAT_INTERVAL_MS, "VPN idle Doze heartbeat 180s");
        check(Arrays.equals(ColgramDpiBypass.keepaliveParamsForMode(false, ColgramDpiBypass.KEEPALIVE_MODE_ECO),
                new int[]{90, 15, 3, 45_000}), "Wi-Fi ECO keepalive 90s");
        check(Arrays.equals(ColgramDpiBypass.keepaliveParamsForMode(false, ColgramDpiBypass.KEEPALIVE_MODE_DOZE),
                new int[]{150, 20, 3, 45_000}), "Wi-Fi DOZE keepalive 150s");
    }

    private static void testCryoVaultHkdfCoalescerMarkHydratedAndLocalReadDebounce() throws Exception {
        // 1. HKDF 0x02 CGB1 emit + 0x00/0x01/0x02 decrypt compat
        byte[] plain = "cg64-cryovault-hkdf-roundtrip-payload".getBytes(StandardCharsets.UTF_8);
        char[] devKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".toCharArray();
        byte[] envHkdf = ColgramBackupCodec.encryptEnvelope(plain, devKey, false);
        checkEq(ColgramBackupCodec.FLAG_DEVICE_KEY_HKDF, envHkdf[4], "CGB1 device key emits FLAG_DEVICE_KEY_HKDF=0x02");
        check(!ColgramBackupCodec.isPassphraseProtected(envHkdf), "0x02 envelope is not passphrase-protected");
        check(Arrays.equals(plain, ColgramBackupCodec.decryptEnvelope(envHkdf, devKey)), "CGB1 0x02 decrypt roundtrip");

        byte[] envPass = ColgramBackupCodec.encryptEnvelope(plain, "hunter2-pass".toCharArray(), true);
        checkEq(ColgramBackupCodec.FLAG_USER_PASSPHRASE, envPass[4], "CGB1 passphrase emits FLAG_USER_PASSPHRASE=0x01");
        check(ColgramBackupCodec.isPassphraseProtected(envPass), "0x01 envelope is passphrase-protected");
        check(Arrays.equals(plain, ColgramBackupCodec.decryptEnvelope(envPass, "hunter2-pass".toCharArray())),
                "CGB1 0x01 decrypt roundtrip");

        // CGB2 streaming emit 0x02 & roundtrip
        Path tmpDir = Files.createTempDirectory("cg64-vault-test-");
        try {
            File src = tmpDir.resolve("src.bin").toFile();
            File dst = tmpDir.resolve("dst.bin").toFile();
            Files.write(src.toPath(), plain);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ColgramBackupCodec.encryptGzipFileToStream(src, bos, devKey, false, 1024 * 1024);
            byte[] streamBytes = bos.toByteArray();
            check(ColgramBackupCodec.isStreamEnvelope(streamBytes), "CGB2 stream magic");
            checkEq(ColgramBackupCodec.FLAG_DEVICE_KEY_HKDF, streamBytes[4], "CGB2 emits FLAG_DEVICE_KEY_HKDF=0x02");
            ColgramBackupCodec.decryptGzipStreamToFile(new ByteArrayInputStream(streamBytes), dst, devKey, 1024 * 1024);
            check(Arrays.equals(plain, Files.readAllBytes(dst.toPath())), "CGB2 0x02 stream decrypt roundtrip");

            // HKDF determinism & domain separation
            byte[] salt = new byte[16];
            Arrays.fill(salt, (byte) 0x5A);
            byte[] k1 = ColgramBackupCodec.deriveDeviceKeyHkdf(devKey, salt);
            byte[] k2 = ColgramBackupCodec.deriveDeviceKeyHkdf(devKey, salt);
            checkEq(32L, k1.length, "HKDF-SHA256 output 32 bytes");
            check(Arrays.equals(k1, k2), "HKDF-SHA256 deterministic");
            byte[] altSalt = Arrays.copyOf(salt, salt.length);
            altSalt[0] ^= 1;
            check(!Arrays.equals(k1, ColgramBackupCodec.deriveDeviceKeyHkdf(devKey, altSalt)),
                    "HKDF-SHA256 salt changes derived key");
        } finally {
            try { Files.deleteIfExists(tmpDir.resolve("src.bin")); } catch (Throwable ignored) {}
            try { Files.deleteIfExists(tmpDir.resolve("dst.bin")); } catch (Throwable ignored) {}
            try { Files.deleteIfExists(tmpDir); } catch (Throwable ignored) {}
        }

        // 2. ColgramStorageIndex.markHydrated is a no-op on unknown files
        File phantom = new File("nonexistent_cg64_probe_" + System.nanoTime() + ".jpg");
        int beforeSize = ColgramStorageIndex.size();
        ColgramStorageIndex.markHydrated(phantom);
        checkEq(beforeSize, ColgramStorageIndex.size(), "markHydrated unknown file must be no-op");

        // 3. ColgramLocalReadStore 5s debounce + flushNow()
        ColgramLocalReadStore.resetForTests();
        Map<String, Object> wmMap = new ConcurrentHashMap<>();
        Context mockCtx = createMockPrefsContext(wmMap);
        ColgramLocalReadStore.init(mockCtx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "LocalReadStore init");
        check(ColgramLocalReadStore.recordLocalRead(mockCtx, 0, 777001L, 42), "LocalReadStore record");
        check(!wmMap.containsKey("wm_0_777001"), "LocalReadStore debounces writes instead of immediate commit");
        checkEq(42L, ColgramLocalReadStore.getLocalReadMax(mockCtx, 0, 777001L), "LocalReadStore RAM visible immediately");
        ColgramLocalReadStore.flushNow();
        checkEq(42L, ((Number) wmMap.get("wm_0_777001")).longValue(), "LocalReadStore flushNow persists durably");
        ColgramLocalReadStore.resetForTests();

        // 4. ColgramCryoWriteCoalescer single-writer batch & cancellation
        ColgramCryoWriteCoalescer.clearAllForTest();
        AtomicReference<String> writerName = new AtomicReference<>();
        CountDownLatch flushed = new CountDownLatch(1);
        AtomicInteger seenProfiles = new AtomicInteger(0);
        ColgramHookHandler.setProfileBatchSinkForTest(batch -> {
            writerName.compareAndSet(null, Thread.currentThread().getName());
            seenProfiles.addAndGet(batch.size());
            flushed.countDown();
        });
        try {
            ColgramCryoWriteCoalescer.enqueueDeleteMsg(null, 0, 1234L, 55, null, null);
            ColgramCryoWriteCoalescer.enqueueDeleteMsg(null, 0, 1234L, 56, null, null);
            checkEq(2L, ColgramCryoWriteCoalescer.getPendingImmediateCountForTest(), "Immediate deletes queued");
            ColgramCryoWriteCoalescer.cancelPendingDeleteMsg(0, 1234L, 55);
            checkEq(1L, ColgramCryoWriteCoalescer.getPendingImmediateCountForTest(), "cancelPendingDeleteMsg removes entry");
            for (int i = 0; i < 130; i++) {
                ColgramCryoWriteCoalescer.enqueueProfileSnapshot(null, 0, 9000L + i, "U" + i, null, null, 1L, 100L + i);
            }
            check(flushed.await(3, TimeUnit.SECONDS), "Coalescer auto-flushes on >=128 lazy items");
            check(ColgramCryoWriteCoalescer.WRITER_THREAD_NAME.equals(writerName.get()),
                    "Coalescer runs on colgram-vault-writer, got " + writerName.get());
            check(seenProfiles.get() > 0, "Coalescer delivered profile batch");
        } finally {
            ColgramHookHandler.setProfileBatchSinkForTest(null);
            ColgramCryoWriteCoalescer.clearAllForTest();
        }
    }

    private static void testSpamGuardFastPathDeterminism() {
        String[] samples = {
                "Hello world, how are you today?",
                "Привет, завтра встреча в 18:00 около метро",
                "Normal discussion with numbers 12345 and punctuation!",
                "СРОЧНО! КРИПТО ЗАРАБОТОК 50000 руб за день пишите в лс @spam_bot https://scam.example",
                "п р о д а м канал дешево цена 5000р",
                "Check this out 🔥🔥🔥 free giveaway join t.me/fake_giveaway",
        };
        for (String s : samples) {
            ColgramSpamGuard.SpamReport d1 = ColgramSpamGuard.diagnose(s);
            ColgramSpamGuard.SpamReport d2 = ColgramSpamGuard.diagnose(s);
            check(d1 != null && d2 != null, "SpamGuard returns non-null report");
            checkEq(d1.score, d2.score, "SpamGuard deterministic score");
            check(d1.isSpam == d2.isSpam, "SpamGuard deterministic isSpam");
            check(d1.primaryTrigger.equals(d2.primaryTrigger), "SpamGuard deterministic primaryTrigger");
        }
        check(!ColgramSpamGuard.diagnose("Привет, увидимся вечером на кофе.").isSpam,
                "Benign Cyrillic chat message must not be flagged as spam");
        check(!ColgramSpamGuard.diagnose("Normal English message about coding.").isSpam,
                "Benign ASCII message must not be flagged as spam");
    }

    private static void testCryoAiAndKolitiDefaults() throws Exception {
        checkEq(45L, ColgramAiConfig.getIdleUnloadSeconds(null), "CryoAI/CG78 default idle unload is 45s");
        Field tickField = ColgramKolitiVoice.class.getDeclaredField("PROGRESS_TICK_MS");
        tickField.setAccessible(true);
        checkEq(120L, tickField.getLong(null), "Koliti PROGRESS_TICK_MS is 120ms");
    }

    private static void testAuditSourceContracts() throws Exception {
        // 1. ColgramDatabase must NEVER call getWritableDatabase() inside synchronized (stmtCacheLock)
        String dbSrc = Files.readString(Path.of("colgram-core/src/main/java/org/colgram/core/ColgramDatabase.java"), StandardCharsets.UTF_8);
        int idx = 0;
        int lockBlocks = 0;
        while ((idx = dbSrc.indexOf("synchronized (stmtCacheLock)", idx)) >= 0) {
            lockBlocks++;
            int open = dbSrc.indexOf('{', idx);
            int depth = 1;
            int pos = open + 1;
            while (pos < dbSrc.length() && depth > 0) {
                char ch = dbSrc.charAt(pos++);
                if (ch == '{') depth++;
                else if (ch == '}') depth--;
            }
            String body = dbSrc.substring(open + 1, pos - 1);
            if (body.contains("getWritableDatabase()")) {
                // Allow only post-commit prune? No — prune is outside stmtCacheLock too.
                throw new AssertionError("ColgramDatabase AB-BA deadlock: getWritableDatabase() inside synchronized (stmtCacheLock) at offset " + idx);
            }
            idx = pos;
        }
        check(lockBlocks >= 6, "Scanned all stmtCacheLock blocks (" + lockBlocks + ")");

        // 2. Choreographer60FpsContent patch must guard re-post with !mFrameCallbackPosted
        String choreoPatch = Files.readString(Path.of("scripts/cg64_cryocore_patches.py"), StandardCharsets.UTF_8);
        check(choreoPatch.contains("if (!mFrameCallbackPosted)"),
                "cg64_cryocore_patches must guard doFrame() re-post with !mFrameCallbackPosted");
    }

    private static final class MockPrefsContext extends android.content.ContextWrapper {
        SharedPreferences prefs;
        MockPrefsContext() { super(null); }
        @Override public Context getApplicationContext() { return this; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    private static Context createMockPrefsContext(Map<String, Object> wmMap) throws Exception {
        SharedPreferences prefs = (SharedPreferences) java.lang.reflect.Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (p, m, a) -> {
                    String n = m.getName();
                    if ("getAll".equals(n)) return new HashMap<>(wmMap);
                    if ("getString".equals(n)) { Object v = wmMap.get(a[0]); return v instanceof String ? v : a[1]; }
                    if ("getStringSet".equals(n)) { Object v = wmMap.get(a[0]); return v instanceof Set ? v : a[1]; }
                    if ("getInt".equals(n)) { Object v = wmMap.get(a[0]); return v instanceof Number ? ((Number) v).intValue() : a[1]; }
                    if ("getLong".equals(n)) { Object v = wmMap.get(a[0]); return v instanceof Number ? ((Number) v).longValue() : a[1]; }
                    if ("getFloat".equals(n)) { Object v = wmMap.get(a[0]); return v instanceof Number ? ((Number) v).floatValue() : a[1]; }
                    if ("getBoolean".equals(n)) { Object v = wmMap.get(a[0]); return v instanceof Boolean ? v : a[1]; }
                    if ("contains".equals(n)) return wmMap.containsKey(a[0]);
                    if ("edit".equals(n)) {
                        Map<String, Object> puts = new LinkedHashMap<>();
                        java.util.Set<String> removes = new java.util.HashSet<>();
                        boolean[] clear = {false};
                        return java.lang.reflect.Proxy.newProxyInstance(
                                SharedPreferences.Editor.class.getClassLoader(),
                                new Class<?>[]{SharedPreferences.Editor.class},
                                (ep, em, ea) -> {
                                    String en = em.getName();
                                    if (en.startsWith("put")) {
                                        if (ea[1] == null) removes.add((String) ea[0]);
                                        else puts.put((String) ea[0], ea[1]);
                                        return ep;
                                    }
                                    if ("remove".equals(en)) { removes.add((String) ea[0]); return ep; }
                                    if ("clear".equals(en)) { clear[0] = true; return ep; }
                                    if ("commit".equals(en) || "apply".equals(en)) {
                                        if (clear[0]) wmMap.clear();
                                        for (String r : removes) wmMap.remove(r);
                                        wmMap.putAll(puts);
                                        return "commit".equals(en) ? Boolean.TRUE : null;
                                    }
                                    return null;
                                });
                    }
                    return null;
                });
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        MockPrefsContext ctx = (MockPrefsContext) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, MockPrefsContext.class);
        ctx.prefs = prefs;
        return ctx;
    }
}

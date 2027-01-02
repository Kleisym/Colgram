"""Contract and convergence tests for Track A (bypass stability, background sync, reactions, media, and native desync)."""
from __future__ import annotations

import importlib.util
import shutil
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
JNI_DIR = ROOT / "colgram-core/src/main/jniLibs"
TG_JNI_DIR = ROOT / "Telegram-Src/colgram-core/src/main/jniLibs"
CPP = ROOT / "colgram-core/src/main/cpp"

TRACK_A_TELEGRAM_RELS = (
    "TMessagesProj/src/main/AndroidManifest.xml",
    "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/Reactions/ReactionsLayoutInBubble.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/video/VideoAds.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stories/recorder/DualCameraView.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/PushListenerController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/PremiumPreviewFragment.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
    "TMessagesProj_Modules/webrtc/src/main/java/org/webrtc/NetworkMonitorAutoDetect.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/secretmedia/ExtendedDefaultDataSourceFactory.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/secretmedia/ExtendedDefaultDataSource.java",
    "TMessagesProj/src/main/java/org/telegram/ui/web/BotWebViewContainer.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/SharedConfig.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java",
    "TMessagesProj/jni/tgnet/ConnectionsManager.cpp",
    "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java",
)
IMAGE_LOADER_REL = TRACK_A_TELEGRAM_RELS[-1]


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore")


def extract_method(source: str, signature_prefix: str) -> str:
    idx = source.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method not found: {signature_prefix}")
    brace_open = source.find("{", idx)
    if brace_open < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for pos in range(brace_open, len(source)):
        ch = source[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[idx : pos + 1]
    raise AssertionError(f"Unbalanced braces for: {signature_prefix}")


class CoreBypassAndBackgroundContractsTest(unittest.TestCase):
    def test_dpi_bypass_pool_split_reverse_eviction_prewarm_and_buffers(self):
        dpi = read_text(CORE / "ColgramDpiBypass.java")
        self.assertIn("MAX_WORKER_POOL_THREADS = 24", dpi)
        self.assertIn("MAX_HANDSHAKE_POOL_THREADS = 32", dpi)
        self.assertIn("MAX_DIAL_RACE_THREADS = 96", dpi)
        self.assertIn("MAX_SYSTEM_WIDE_WORKER_THREADS = 512", dpi)
        self.assertIn("MAX_L3_PROBE_THREADS = 8", dpi)
        self.assertIn("MAX_ACTIVE_SESSIONS = 160", dpi)
        self.assertIn("handshakePool", dpi)
        self.assertIn("dialRacePool", dpi)
        self.assertIn("static boolean executeDialRace(", dpi)
        self.assertIn("public static boolean hasRecentRxWithin(long windowMs)", dpi)
        self.assertIn("STREAM_COPY_BUFFER_BYTES = 32768", dpi)
        self.assertNotIn("SOCKET_BUFFER_BYTES", dpi)
        self.assertIn("public static String getLiveModeLabel()", dpi)
        self.assertIn("public static int getActiveSessionCount()", dpi)
        self.assertIn("isBlockedLoopbackTarget(", dpi)
        self.assertIn("isMultiTenantSharedDomain(", dpi)

        evict = extract_method(dpi, "private static void evictOverflowSessionsLocked()")
        self.assertIn("sessionEvictTier(s, nowMs)", evict)
        tier = extract_method(dpi, "private static int sessionEvictTier(")
        self.assertIn("isClosed()", tier)
        self.assertIn("!s.writingUpstream", tier)
        self.assertIn(">= 15_000L", tier)
        reap = extract_method(dpi, "static int reapStaleSessionsAt(long nowMs, long maxPendingReplyMs, long maxIdleMs,\n")
        self.assertIn("s.writingUpstream", reap)
        self.assertIn("MAX_ACTIVE_UPLOAD_UNREPLIED_MS", reap)
        self.assertIn("static boolean shouldSkipDcBackoffSleep(", dpi)
        self.assertIn("static boolean shouldSkipRawForWs(", dpi)
        self.assertIn("static boolean shouldSkipRawForWsFast(", dpi)
        self.assertIn("persistWssTransportPreferred(", dpi)
        self.assertIn("speculativeWsByRawSocket", dpi)
        self.assertIn("public static boolean hasLiveEstablishedMainDcSession()", dpi)
        self.assertIn("ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;", dpi)
        self.assertIn("wsSession.forcePatchDc = ((call == null || call.systemWide) && !wsEdgeHost && signedDc != 0);", dpi)

        close_all = extract_method(dpi, "public static int closeAllActiveSessions()")
        self.assertIn("ColgramTelegramWsBridge.drainPrewarmedPool()", close_all)

        pipe = extract_method(
            dpi,
            "private static void pipeOverWebSocketWithPrefetch(final Socket client, final ColgramTelegramWsBridge.WsSession session,\n"
            "                                                      final CallListener call, final long generation,\n"
            "                                                      final boolean viaL3Relay, final byte[] prefetchedInit)",
        )
        self.assertIn("if (!viaL3Relay && totalS2C == 0L && clientSentInit.get() && !clientClosedFirst.get())", pipe)
        self.assertIn("stepSession.fromPrewarm", pipe)
        self.assertIn("tryRedialFreshPrewarmSession(", pipe)
        self.assertIn("evictPrewarmedBucket(", pipe)
        self.assertIn("tracked.writingUpstream = true;", pipe)
        self.assertIn("tracked.writingUpstream = false;", pipe)
        self.assertIn("session.forcePatchDc", pipe)
        self.assertIn("lastTxAtMs", dpi)
        self.assertIn("void setUpstream(", dpi)
        self.assertIn("probeClientClosedQuick(", dpi)
        self.assertIn("long wsHeadStartMs = (rawFailed < 3) ? 150L : (cellularNetwork ? 0L : 25L);", dpi)
        self.assertIn("ColgramSocks5Codec.readFully(in, 2)", dpi)
        self.assertIn("RELAY_BUF_POOL_MAX = 24;", dpi)
        self.assertIn("UDP_BUF_POOL_MAX = 4;", dpi)
        self.assertIn("borrowRelayBuffer()", dpi)
        self.assertIn("recycleRelayBuffer(", dpi)
        self.assertIn("borrowUdpBuffer()", dpi)
        self.assertIn("setThreadPriorityQuiet(", dpi)
        self.assertIn("THREAD_PRIORITY_LESS_FAVORABLE", dpi)
        self.assertIn("THREAD_PRIORITY_BACKGROUND", dpi)
        # Ensure hot relay / UDP loops no longer allocate per-loop 32KB/65KB arrays
        pump_assoc = extract_method(dpi, "private static void pumpAssociated(")
        self.assertIn("borrowUdpBuffer()", pump_assoc)
        self.assertNotIn("new byte[65500]", pump_assoc)

    def test_ws_bridge_native_keepalive_wrap_fix_and_prewarm_safety(self):
        ws = read_text(CORE / "ColgramTelegramWsBridge.java")
        self.assertIn("volatile boolean fromPrewarm = false;", ws)
        self.assertIn("volatile boolean forcePatchDc = false;", ws)
        self.assertIn("static final int MAX_PACKET_BYTES = 16 * 1024 * 1024;", ws)
        self.assertNotIn("MAX_OUTBOUND_FRAME_BYTES", ws)
        send_bin = extract_method(ws, "private void sendBinaryInternal(byte[] buf, int off, int len, boolean flush)")
        self.assertIn("if (len > MAX_PACKET_BYTES)", send_bin)
        self.assertIn("writeFrameLocked(0x82, buf, off, len, flush);", send_bin)
        self.assertNotIn("0x80 : 0x00", send_bin)
        self.assertIn("PREWARM_MAX_PER_BUCKET = 1;", ws)
        self.assertIn("PREWARM_MEDIA_MAX_PER_BUCKET = 2;", ws)
        self.assertIn("DEFAULT_EDGE_DEPRIORITIZE_TTL_MS = 8_000L;", ws)
        self.assertIn("DC135_DEAD_COOLDOWN_MS = 0L;", ws)
        self.assertIn("DC135_MAX_BACKOFF_MS = 0L;", ws)
        self.assertIn("DC135_WIFI_CONNECT_TIMEOUT_MS = 700;", ws)
        self.assertIn("DC135_CELLULAR_CONNECT_TIMEOUT_MS = 1000;", ws)
        dial_deleg = extract_method(ws, "private static WsSession dialFreshInternal(")
        self.assertIn("return dialFreshInternal(normDc, media, protector, fdProtector, deadlineMs, forPrewarm, softProtectFallback, null);", dial_deleg)
        dial_fresh = extract_method(
            ws,
            "private static WsSession dialFreshInternal(int normDc, boolean media,\n"
            "                                               ColgramDohResolver.SocketProtector protector,\n"
            "                                               ColgramNativeDesync.FdProtector fdProtector,\n"
            "                                               long deadlineMs, boolean forPrewarm,\n"
            "                                               boolean softProtectFallback,\n"
            "                                               AtomicBoolean cancelled)",
        )
        self.assertIn("Math.min(4, fastCands.size())", dial_fresh)
        self.assertIn("buildSecondaryDcRaceModes(preferredFragMode, canNative)", dial_fresh)
        self.assertIn("buildColdRaceModes(", dial_fresh)
        self.assertIn("preferredFragMode, canNative, cellularNetwork, hasPersistedCellHint", dial_fresh)
        self.assertIn("PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4, -5};", ws)
        self.assertIn("DNS_REFRESH_POOL", ws)
        self.assertIn("buildUniqueEdgeRacePlan(picked)", ws)
        self.assertIn("applyAdaptiveWsKeepalive(", ws)
        self.assertIn("applyAdaptiveWsKeepaliveToSocket(", ws)
        self.assertIn("ColgramDpiBypass.keepaliveParamsForMode(cellularNetwork, mode, mainDc)", ws)
        self.assertIn("ns.setKeepalive(p[0], p[1], p[2], p[3]);", ws)
        self.assertIn("public static Obfuscated2FrameSplitter create(byte[] initBuf, int initLen, int dcId,\n"
                      "                                                      boolean forcePatchDc)", ws)
        self.assertIn("PREWARM_TTL_MS = 75_000L;", ws)
        self.assertIn("PREWARM_REFRESH_MS = 60_000L;", ws)
        self.assertIn("maintainForegroundPrewarmIfNeeded(", ws)
        self.assertIn("replenishPrewarmedAsync(normDc, media, 1);", extract_method(ws, "public static void maintainForegroundPrewarmIfNeeded("))
        self.assertIn("wrapBufferedOutput(", ws)
        self.assertIn("public final Socket rawSocket;", ws)
        self.assertIn("EMPTY_BYTES = new byte[0];", ws)
        self.assertIn("createWsDaemonPool(", ws)
        self.assertIn("THREAD_PRIORITY_LESS_FAVORABLE", ws)
        self.assertIn("THREAD_PRIORITY_BACKGROUND", ws)
        self.assertIn("public static void onBackgroundPause()", ws)
        self.assertIn("public static void onForegroundResume()", ws)
        self.assertIn("public static String getLiveTelemetrySummary()", ws)
        self.assertIn("public static int getLastHandshakeRttMs()", ws)
        self.assertIn("public static int getPrewarmedTotalCount()", ws)
        replenish_wrapper = extract_method(ws, "private static void replenishPrewarmedAsync(")
        self.assertIn("replenishHotPoolAsync(normDc, media, maxToSpawn);", replenish_wrapper)
        replenish = extract_method(ws, "private static void replenishHotPoolAsync(final int normDc, final boolean media, final int maxToSpawn,")
        self.assertIn("!isForegroundActiveForPrewarm()", replenish)
        self.assertIn("int deficit = Math.min(Math.max(1, maxToSpawn), freeSlots);", replenish)
        self.assertIn(
            "hit.fromPrewarm = true;",
            extract_method(ws, "static WsSession takePrewarmed(int normDc, boolean media, boolean wantProtected)"),
        )
        self.assertIn("public static int drainPrewarmedPool()", ws)
        self.assertIn("public static void evictPrewarmedBucket(int dcId)", ws)
        self.assertIn("public static WsSession dialFreshForDc(", ws)
        build_cands = extract_method(
            ws,
            "static List<EdgeEndpoint> buildCandidateEndpoints(\n"
            "            int dcId,\n"
            "            EdgeEndpoint lastWorking,\n"
            "            Map<String, List<String>> hostIps,\n"
            "            Set<String> deprioritizedKeys,\n"
            "            boolean media,\n"
            "            boolean includeIpv6)",
        )
        self.assertIn("if (!includeIpv6 && ip.indexOf(':') >= 0) continue;", build_cands)
        self.assertIn("if (!includeIpv6 && secIp.indexOf(':') >= 0) continue;", build_cands)
        self.assertNotIn('contains("-1.")', build_cands)

        wrap = extract_method(ws, "private static Socket wrapSocketForMode(")
        self.assertIn("if (base instanceof ColgramNativeDesync.NativeSocket && isNativeFragMode(fragMode))", wrap)

        race_deleg = extract_method(ws, "private static DialedTcp connectEdgeRace(")
        self.assertIn("return connectEdgeRace(candidates, protector, fdProtector, fragMode, attemptTimeoutMs, softProtectFallback, null);", race_deleg)
        race = extract_method(
            ws,
            "private static DialedTcp connectEdgeRace(List<EdgeEndpoint> candidates,\n"
            "                                             final ColgramDohResolver.SocketProtector protector,\n"
            "                                             final ColgramNativeDesync.FdProtector fdProtector,\n"
            "                                             final int fragMode,\n"
            "                                             final int attemptTimeoutMs,\n"
            "                                             final boolean softProtectFallback,\n"
            "                                             final AtomicBoolean cancelled)",
        )
        self.assertIn("final boolean useNativeSocket = ColgramNativeDesync.isAvailable()", race)
        self.assertNotIn("setReceiveBufferSize(262144)", race)
        self.assertNotIn("setSendBufferSize(262144)", race)

        pump = extract_method(ws, "                                          OnBytes onReply, Runnable onControlActivity)")
        self.assertIn("ColgramDpiBypass.borrowHighSpeedRelayBuffer()", pump)
        self.assertIn("ColgramDpiBypass.recycleHighSpeedRelayBuffer(buf)", pump)
        self.assertIn("session.socket.setSoTimeout(0)", pump)
        self.assertNotIn("sendPing(", pump)

        write_frame = extract_method(ws, "private void writeFrameLocked(")
        self.assertIn("writeScratch.length > 8192 && needed <= 8192", write_frame)

    def test_proxy_manager_network_diff_watchdog_and_battery_timers(self):
        pm = read_text(CORE / "ColgramProxyManager.java")
        self.assertIn("pool.allowCoreThreadTimeOut(true);", pm)
        self.assertIn("sched.allowCoreThreadTimeOut(true);", pm)
        self.assertIn("lastCapTransportMask", pm)
        self.assertIn("mainDcStallSinceMs", pm)
        self.assertIn("colgramResetProxySignatureCached()", pm)

        inv = extract_method(pm, "private static void invalidateNetworkProbeState(String reason)")
        self.assertNotIn('"link properties changed".equals(reason)\n', inv)
        self.assertNotIn('"network validated".equals(reason)', inv)
        self.assertIn("ColgramTelegramWsBridge.drainPrewarmedPool()", inv)

        vpn = extract_method(pm, "private static boolean hasSystemVpn(Context context)")
        self.assertNotIn("return true;", vpn)

        wd = extract_method(pm, "private static void connectionWatchdogTick()")
        self.assertIn("mainDcStallTimedOut", wd)
        self.assertIn(">= 25_000L", wd)
        self.assertIn("hasRecentMainDcRxWithin(16_000L)", wd)
        self.assertIn("hasRecentMainDcRxWithin(45_000L)", wd)
        self.assertIn("hasLiveEstablishedMainDcSession()", wd)
        self.assertIn("hasRecentRxWithin(25_000L)", wd)
        self.assertIn("maintainForegroundPrewarmIfNeeded(", wd)
        self.assertIn("PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS = 15_000L;", pm)
        self.assertIn("shouldAllowLocalBypassForCatalogProbe(", pm)

        screen_on = extract_method(pm, "public static void onScreenTurnedOn(")
        self.assertIn("120_000L", screen_on)
        self.assertNotIn("tgnetForceReconnect(", screen_on)
        fg = extract_method(pm, "public static void onAppForegrounded(")
        self.assertIn(">= 45_000L", fg)
        self.assertIn("120_000L", fg)
        self.assertIn("6_500L", fg)
        self.assertNotIn("tgnetForceReconnect(", fg)
        fr = extract_method(pm, "private static void tgnetForceReconnect(String reason)")
        self.assertIn("currentForceReconnectBackoffMs()", fr)
        self.assertIn("FORCE_RECONNECT_COOLDOWN_MS = 4_500L;", pm)
        self.assertIn("FORCE_RECONNECT_MAX_BACKOFF_MS = 30_000L;", pm)
        self.assertIn("tgCmNativeResumeNetwork", pm)
        self.assertIn("public static void onTelegramProxyCleared()", pm)
        self.assertIn("isTgnetProxyDetached()", pm)

        stop_bg = extract_method(pm, "private static void stopBackgroundFeedScraping()")
        self.assertIn("watchdogTask", stop_bg)
        self.assertIn("healthCheckTask", stop_bg)

        lwatch = extract_method(pm, "private static void ensureLocalWatchSchedulerRunning()")
        self.assertIn("computeLocalWatchEffectivePeriodSec(appContext, foreground, screenOn)", lwatch)
        self.assertIn('tgnetSoftResume("bg-local-watch")', lwatch)
        self.assertIn("onBackgroundPause()", extract_method(pm, "public static void onAppBackgrounded()"))
        self.assertIn("reapStalledTcpSessions(", extract_method(pm, "public static void onAppForegrounded()"))

        act = extract_method(pm, "public static void activateBuiltinProxy(final Context context)")
        exec_idx = act.index("startupBootstrapExecutor.execute(() -> {")
        pre_exec = act[:exec_idx]
        post_exec = act[exec_idx:]
        self.assertNotIn("registerNetworkCallback(", pre_exec)
        self.assertNotIn("scheduleProxyRefresh(", pre_exec)
        self.assertNotIn("mainconfig", pre_exec)
        self.assertIn("ColgramDpiBypass.setAppContext(appContext);", post_exec)
        self.assertIn("registerNetworkCallback(appContext);", post_exec)
        self.assertIn("ColgramBootJobService.scheduleProxyRefresh(appContext);", post_exec)
        self.assertIn("ensureLocalWatchSchedulerRunning();", post_exec)

        act_now = extract_method(pm, "private static void activateBuiltinProxyNow(long startupEpoch)")
        self.assertLess(act_now.index("ColgramDpiBypass.startImmediately();"), act_now.index("mainHandler.post("))

    def test_helpers_doze_sync_build_flag_and_native_c(self):
        remap = read_text(CORE / "ColgramDcRemap.java")
        self.assertIn("STREAM_COPY_BUFFER_BYTES = 32768", remap)
        self.assertNotIn("SOCKET_BUFFER_BYTES", remap)
        self.assertIn("if (upstreamBytes < MIN_ANSWER_BYTES) {", remap)
        self.assertGreaterEqual(remap.count("setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_BACKGROUND)"), 5)

        front = read_text(CORE / "ColgramLocalTcpFront.java")
        self.assertIn("setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE)", front)

        doh = read_text(CORE / "ColgramDohResolver.java")
        self.assertGreaterEqual(doh.count("setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_BACKGROUND)"), 2)
        pref = extract_method(doh, "public static void prefetchCriticalHosts()")
        self.assertIn("ColgramDpiBypass.activeSystemDpiVpn() != null", pref)
        self.assertIn("shouldPrefetchCriticalHost(key, allowNonTelegramPrefetch, v2Mode)", pref)
        self.assertIn('".telegram.dog"', doh)

        job = read_text(CORE / "ColgramBootJobService.java")
        self.assertIn("ColgramDpiBypass.hasRecentRxWithin(180_000L)", job)
        self.assertNotIn("bytesFromTarget()", job)

        bot = read_text(CORE / "ColgramBotSync.java")
        bot_loop = extract_method(bot, "private static void ensureMtprotoBotLoop(")
        self.assertIn("ColgramPowerGuard.shouldThrottle(appCtx)", bot_loop)
        self.assertIn("180_000L", bot_loop)
        self.assertIn("stageQueue", bot)

        fgs = read_text(CORE / "ColgramForegroundService.java")
        self.assertIn("DOZE_KEEPALIVE_INTERVAL_MS = 900_000L", fgs)
        self.assertIn("DOZE_WAKELOCK_MS = 1_500L", fgs)
        self.assertIn("DOZE_PULSE_HOLD_MS = 250L", fgs)
        self.assertIn("cachedStageQueuePostRunnable", fgs)
        trim = extract_method(fgs, "public void onTrimMemory(int level)")
        self.assertIn("ColgramBuildFlags.KOLITI_ENABLED", trim)
        doze = extract_method(fgs, "public static void handleDozeKeepalivePulse(Context context)")
        self.assertIn("ColgramDpiBypass.reapStaleSessions(30_000L, 0L)", doze)
        self.assertEqual(doze.count("kickActiveHumanAccounts(true, true)"), 1)
        self.assertIn("if (!isServiceRunning() && !tgConnectedFast)", doze)
        self.assertIn("DOZE_PULSE_HOLD_MS", doze)

        c_src = read_text(CPP / "colgram_desync.c")
        self.assertIn("atomic_int window_clamped;", c_src)
        self.assertIn("if (off > arr_len || len > arr_len - off)", c_src)
        self.assertIn("ExceptionCheck", c_src)
        self.assertNotIn("buf_sz = 262144", c_src)
        self.assertNotIn("buf_sz = 131072", c_src)
        self.assertNotIn("SO_SNDBUF", c_src)
        self.assertIn("int keepidle = 120;", c_src)
        self.assertIn("int keepintvl = 10;", c_src)
        self.assertIn("int keepcnt = 4;", c_src)
        self.assertIn("int user_timeout = 35000;", c_src)
        self.assertIn("wait_pollout_slices(", c_src)
        self.assertIn("TCP_QUICKACK", c_src)
        self.assertIn("nativeIsSocketIdleClean(", c_src)
        self.assertIn("nativeSetKeepalive(", c_src)
        native_java = read_text(CORE / "ColgramNativeDesync.java")
        self.assertIn("setSessionCacheSize(32)", native_java)
        self.assertIn("setSessionTimeout(3600)", native_java)

        for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
            so_core = JNI_DIR / abi / "libcolgramdesync.so"
            so_tg = TG_JNI_DIR / abi / "libcolgramdesync.so"
            self.assertTrue(so_core.exists() and so_core.stat().st_size > 16384, str(so_core))
            self.assertTrue(so_tg.exists() and so_tg.stat().st_size == so_core.stat().st_size, str(so_tg))


class BypassBgPatchesDryRunTest(unittest.TestCase):
    def test_bypass_bg_patches_converge_and_satisfy_contracts(self):
        sys.path.insert(0, str(ROOT / "scripts"))
        import bypass_bg_patches

        ap_spec = importlib.util.spec_from_file_location("apply_patches_track_a", ROOT / "scripts/apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            for rel in TRACK_A_TELEGRAM_RELS:
                dst = tmp_path / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(ROOT / "Telegram-Src" / rel, dst)

            ap.PATCH_MISSES.clear()
            ap.inject_bypass_boot_and_manifest_hotfixes(str(tmp_path))
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [])
            ap.inject_bypass_boot_and_manifest_hotfixes(str(tmp_path))
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [])

            manifest_path = tmp_path / TRACK_A_TELEGRAM_RELS[0]
            manifest_txt = read_text(manifest_path)
            self.assertIn('android.permission.POST_NOTIFICATIONS', manifest_txt)
            self.assertNotIn("stripped POST_NOTIFICATIONS", manifest_txt)
            self.assertIn('android:allowBackup="false"', manifest_txt)
            self.assertNotIn("READ_CLIPBOARD", manifest_txt)
            self.assertNotIn(".BackupAgent", manifest_txt)
            self.assertNotIn(".SmsReceiver", manifest_txt)
            self.assertNotIn(".RefererReceiver", manifest_txt)
            self.assertNotIn(".WearAuthListenerService", manifest_txt)
            self.assertNotIn("PROPERTY_SPECIAL_USE_FGS_SUBJECT", manifest_txt)
            self.assertGreaterEqual(manifest_txt.count("PROPERTY_SPECIAL_USE_FGS_SUBTYPE"), 2)
            self.assertIn('<action android:name="android.net.VpnService" />', manifest_txt)
            ET.parse(manifest_path)

            al = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[1])
            self.assertIn("ColgramForegroundService.start(applicationContext)", al)
            self.assertIn("colgramLastCapRefreshMs", al)
            self.assertLess(al.index("ColgramUiBridge.install(this)"), al.index("ColgramHookHandler.init(applicationContext)"))
            self.assertIn("if (level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL)", al)
            self.assertNotIn("TRIM_MEMORY_RUNNING_MODERATE", al)

            cm = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[2]).replace("\r\n", "\n")
            self.assertEqual(cm.count("public static void colgramResetProxySignature()"), 1)
            self.assertEqual(cm.count("public static String colgramGetLastProxySignature()"), 1)
            self.assertEqual(cm.count("TL_contacts_sponsoredPeersEmpty"), 1)
            self.assertEqual(cm.count("org.telegram.tgnet.Vector.Int::TLDeserialize"), 1)
            self.assertIn('installer = "";\n            regId = "";', cm)
            if "private static class ResolveHostByNameTask" in cm:
                doh_task = extract_method(cm, "private static class ResolveHostByNameTask")
                self.assertEqual(doh_task.count("ColgramDohResolver.resolve("), 1)
                self.assertEqual(doh_task.count("ColgramDohResolver.resolveOrSystem("), 1)
            self.assertNotIn("colgramIsDirectSendResponseSafe", cm)
            online_trig = extract_method(cm, "private static boolean colgramIsOnlineTriggeringRequest(")
            self.assertIn("TL_messages_sendMedia", online_trig)
            self.assertIn("TL_messages_sendMultiMedia", online_trig)
            instant_send = extract_method(cm, "private static boolean colgramIsInstantSendRequest(")
            if "// colgram-cg43-instant-send-media" in instant_send:
                self.assertIn("TL_messages_sendMedia", instant_send)
            else:
                self.assertNotIn("TL_messages_sendMedia", instant_send)
            if "// colgram-cg44-instant-media-chat-rpcs" in instant_send:
                self.assertIn("TL_messages_sendMultiMedia", instant_send)
                self.assertIn("TL_messages_sendEncrypted", instant_send)
                self.assertIn("TL_messages_getHistory", instant_send)
                self.assertIn("TL_messages_getPeerDialogs", instant_send)
                self.assertIn("TL_messages_getReplies", instant_send)
            else:
                self.assertNotIn("TL_messages_sendMultiMedia", instant_send)
            self.assertNotIn("TL_messages_uploadMedia", instant_send)
            self.assertIn(
                "org.colgram.core.ColgramHookHandler.canAutoRestartDpiBypass()\n"
                "                        && !org.colgram.core.ColgramDpiBypass.isBound()",
                cm,
            )
            self.assertNotIn('installer = "com.android.vending";', cm)
            self.assertIn(
                "        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);\n"
                "        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);\n"
                "        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);\n"
                "        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
                '            packageId = "org.telegram.messenger";',
                cm,
            )
            self.assertIn("if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) return 0;", cm)
            self.assertIn(
                'if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n'
                '            native_receivedIntegrityCheckClassic(',
                cm,
            )
            self.assertIn("colgramShouldDropFirewallRequest", cm)
            self.assertIn("isAllowingSpamMentionClear()", cm)

            mc = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[3])
            self.assertIn("AndroidUtilities.runOnUIThread(() -> colgramDialogsRetryPending.put(folderId, false));", mc)
            self.assertIn("colgramDialogsRetryPending.put(folderId, true);", mc)
            self.assertIn("NotificationCenter.didUpdateConnectionState", mc)
            if "public void logDeviceStats()" in mc:
                self.assertIn("if (false && collectDeviceStats && !loggedDeviceStats)", mc)
            else:
                # TG 13.4.6+ deleted logDeviceStats() outright from MessagesController.java.
                self.assertNotIn("logDeviceStats(", mc)
                self.assertNotIn("TL_help_saveAppLog", mc)
            dcv_path = tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/Stories/recorder/DualCameraView.java"
            if dcv_path.is_file():
                dcv = read_text(dcv_path)
                self.assertIn("if (false && MessagesController.getInstance(UserConfig.selectedAccount).", dcv)
            self.assertGreaterEqual(mc.count('"BOT_METHOD_INVALID".equals(error.text)'), 3)
            self.assertIn('"CHAT_ADMIN_REQUIRED".equals(error.text)', mc)
            self.assertGreaterEqual(mc.count("NotificationCenter.loadingMessagesFailed"), 6)

            mdc = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[4])
            self.assertIn("reactionsFallbackActive", mdc)
            self.assertIn("enabledReactionsList.isEmpty() || reactionsFallbackActive", mdc)
            self.assertIn("item.static_icon == null", mdc)
            self.assertIn("reaction.activate_animation != null", mdc)
            self.assertIn("colgramReactionsRetryAttempt", mdc)
            self.assertIn("colgramReactionsRetryRunnable", mdc)
            self.assertIn("1500L", mdc)
            self.assertIn("3000L", mdc)
            self.assertIn("8000L", mdc)
            self.assertIn("20000L", mdc)

            rb = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[5])
            self.assertIn("Emoji.getEmojiDrawable(visibleReaction.emojicon)", rb)

            flo = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[6])
            self.assertIn("if (downloadedBytes > 0 && downloadedBytes % currentDownloadChunkSize == 0)", flo)
            self.assertIn("req.cdn_supported = colgramIsCdnAllowed();", flo)
            self.assertIn("colgramMarkCdnFailedOnCurrentNetwork();", flo)
            self.assertIn('error.text.startsWith("CDN_")', flo)
            self.assertIn("requestedBytesCount = Math.max(downloadedBytes, requestedBytesCount - requestInfo.chunkSize);", flo)
            self.assertIn("if (isSmallOrThumbOrAvatar)", flo)
            self.assertIn("maxDownloadRequests = 2;", flo)
            self.assertIn("maxDownloadRequestsBig = 2;", flo)
            self.assertIn("maxDownloadRequestsAnimation = 2;", flo)
            self.assertIn("colgramIsLargeStream", flo)
            self.assertIn("maxDownloadRequests = colgramIsLargeStream ? 6 : 4;", flo)
            self.assertIn("int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);", flo)
            self.assertIn("maxDownloadRequests = colgramCellReqs;", flo)
            self.assertNotIn("maxDownloadRequests = isSmallOrThumbOrAvatar ? 2 : 3;", flo)

            fl = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[7])
            self.assertIn("long colgramLargeQueueThreshold = ApplicationLoader.isConnectedToWiFi() ? (2L * 1024L * 1024L) : (20L * 1024L * 1024L);", fl)
            self.assertIn("operation.totalBytesCount > colgramLargeQueueThreshold || isStory", fl)
            load_int_idx = fl.rfind("private FileLoadOperation loadFileInternal(")
            load_int = extract_method(fl[load_int_idx:], "private FileLoadOperation loadFileInternal(")
            self.assertNotIn("priority = PRIORITY_HIGH;", load_int)
            self.assertEqual(load_int.count("if (priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_MAX)"), 2)

            fpq = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[8])
            self.assertIn("PRIORITY_VALUE_NORMAL_UP = PRIORITY_VALUE_NORMAL + 1;", fpq)
            self.assertIn("boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()", fpq)
            if "COLGRAM_CG84_SMALL_QUEUE_CAP = 1" in fpq:
                self.assertIn("? (type == TYPE_LARGE ? 4 : 12)", fpq)
                self.assertIn(": (type == TYPE_LARGE ? 2 : colgramCellSmall));", fpq)
            else:
                self.assertIn("? (type == TYPE_LARGE ? 4 : 8)", fpq)
                self.assertIn(": (type == TYPE_LARGE ? 2 : 4));", fpq)
            self.assertIn("? (ApplicationLoader.isConnectedToWiFi() ? 10 : 16)", fpq)

            sm = read_text(tmp_path / TRACK_A_TELEGRAM_RELS[9])
            self.assertIn("// colgram-cg42-no-dup-instant-checkconn", sm)

            il = read_text(tmp_path / IMAGE_LOADER_REL)
            self.assertIn('new DispatchQueuePriority("cacheOutQueue", 3)', il)
            self.assertIn('new DispatchQueuePriority("cacheThumbOutQueue", 2)', il)
            self.assertIn('new DispatchQueuePriority("colgramLottieOutQueue", 2)', il)
            self.assertIn("int colgramHttpTaskCap = ApplicationLoader.isConnectedToWiFi() ? 10 : 6;", il)
            self.assertIn("int colgramArtworkTaskCap = ApplicationLoader.isConnectedToWiFi() ? 8 : 6;", il)
            self.assertIn("int colgramHttpFileTaskCap = ApplicationLoader.isConnectedToWiFi() ? 6 : 4;", il)
            self.assertIn("synchronized (colgramLottiePrecacheLock)", il)
            self.assertIn("colgramLottiePrecacheLockFor(", il)
            self.assertIn("int fitzModifier, boolean isSingleChannel", il)
            self.assertNotIn("int[] fitzModifier", il)
            self.assertIn("boolean unlimited = true;", il)
            self.assertIn("int lottieCacheSize = memoryClass >= 512 ? 24 * 1024 * 1024 : 512 * 512 * 2 * 4 * 5;", il)
            self.assertNotIn("ColgramConfig.isUnlimitedMemoryEnabled()", il)

            chat_src = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            self.assertIn("ColgramPremiumConfig.isBlockSponsoredAdsEnabled()", chat_src)
            self.assertNotIn("scheduledLoadIndex", chat_src)
            self.assertNotIn("waitingForLoad.remove(scheduledLoadIndex)", chat_src)
            self.assertIn("colgramParticipantsChatId", chat_src)
            self.assertIn("350", chat_src)
            self.assertIn("TLRPC.TL_messages_getScheduledHistory && chatMode != MODE_SCHEDULED", chat_src)

            va_src = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/video/VideoAds.java")
            self.assertIn("ColgramPremiumConfig.isBlockSponsoredAdsEnabled()", va_src)

            ae_src = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java")
            self.assertIn("loadFromServerIds.size() > 100", ae_src)
            if "COLGRAM_CG84_EMOJI_FETCH_NO_IDLE = 1" in ae_src:
                self.assertIn("AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds));", ae_src)
            else:
                self.assertIn("NotificationCenter.getInstance(currentAccount).doOnIdle(", ae_src)
            self.assertIn("50L", ae_src)
            self.assertIn("2500L", ae_src)
            self.assertIn("6000L", ae_src)
            self.assertIn("colgramRetryCounts", ae_src)
            self.assertIn("colgramEnsureConnObserver", ae_src)

            ext_ds_src = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/secretmedia/ExtendedDefaultDataSource.java")
            self.assertNotIn("Mode.DIRECT", ext_ds_src)
            self.assertIn("org.colgram.core.ColgramBrowserRoutePolicy.Mode.CURRENT", ext_ds_src)
            self.assertEqual(ext_ds_src.count("dataSource = getColgramHttpDataSource();"), 1)
            self.assertEqual(ext_ds_src.count("private DataSource getColgramHttpDataSource()"), 1)
            self.assertEqual(ext_ds_src.count("DataSource colgramHttpDataSource;"), 1)
            self.assertIn("if (!colgramHandedOff)", ext_ds_src)
            self.assertIn("hasCallerUa", ext_ds_src)

            shared_cfg = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/SharedConfig.java")
            self.assertIn("ColgramProxyManager.onTelegramProxyCleared()", shared_cfg)
            launch_src = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java")
            self.assertIn("ColgramProxyManager.onTelegramProxyCleared()", launch_src)
            proxy_act = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java")
            self.assertIn("ColgramCallSocksTunnel.awaitStopped(app, 3000L)", proxy_act)
            self.assertIn("ColgramCallSocksTunnel.systemDpiLastError(", proxy_act)
            self.assertIn("ColgramProxyManager.recheckBypassListener()", proxy_act)
            cpp_src = read_text(tmp_path / "TMessagesProj/jni/tgnet/ConnectionsManager.cpp")
            self.assertLess(
                cpp_src.index("networkManager->checkPendingTasks();"),
                cpp_src.index("createPushConnection()"),
            )

    def test_image_loader_converges_on_fresh_upstream_clone(self):
        sys.path.insert(0, str(ROOT / "scripts"))
        import bypass_bg_patches

        ap_spec = importlib.util.spec_from_file_location("apply_patches_fresh_il", ROOT / "scripts/apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)

        fresh_upstream_image_loader = """package org.telegram.messenger;

public class ImageLoader {
    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 4);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 2);
    void schedule1() {
                        queue.postRunnable(new Runnable() {
                            @Override
                            public void run() {
                                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {
                                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);
                                } else {
                                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);
                                }
                            }
                        });
                    }
                    long currentTime = SystemClock.elapsedRealtime();
    void schedule2() {
                        if (thumb != 0) {
                            cacheThumbOutQueue.postRunnable(img.cacheTask, img.priority);
                        } else {
                            img.runningTask = cacheOutQueue.postRunnable(img.cacheTask, img.priority);
                        }
    }
    void schedule3() {
                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {
                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);
                } else {
                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);
                }
            }
        });
    }
    void makeLottie() {
                    if (compressed) {
                        lottieDrawable = new RLottieDrawable(cacheImage.finalFilePath, decompressGzip(cacheImage.finalFilePath), w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
                    } else {
                        lottieDrawable = new RLottieDrawable(cacheImage.finalFilePath, null, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
                    }
    }
    public void clearMemory() {
        smallImagesMemCache.evictAll();
        memCache.evictAll();
        lottieMemCache.evictAll();
    }
    private void runHttpTasks(boolean complete) {
        while (currentHttpTasksCount < 4 && !httpTasks.isEmpty()) {
            currentHttpTasksCount++;
        }
    }
    private void runArtworkTasks(boolean complete) {
        while (currentArtworkTasksCount < 4 && !artworkTasks.isEmpty()) {
            currentArtworkTasksCount++;
        }
    }
    private void runHttpFileLoadTasks() {
        AndroidUtilities.runOnUIThread(() -> {
            while (currentHttpFileLoadTasksCount < 2 && !httpFileLoadTasks.isEmpty()) {
                currentHttpFileLoadTasksCount++;
            }
        });
    }
}
"""

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            for rel in TRACK_A_TELEGRAM_RELS[:-1]:
                dst = tmp_path / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(ROOT / "Telegram-Src" / rel, dst)

            il_path = tmp_path / IMAGE_LOADER_REL
            il_path.parent.mkdir(parents=True, exist_ok=True)
            il_path.write_text(fresh_upstream_image_loader, encoding="utf-8")

            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [])

            cm_pass1 = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
            self.assertNotIn("colgramIsDirectSendResponseSafe", cm_pass1)
            self.assertIn("colgramNeedConnCheck = colgramIsRawDisconnected()", cm_pass1)
            self.assertIn("ColgramHookHandler.canAutoRestartDpiBypass()", cm_pass1)

            sm_pass1 = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java")
            prep_pass1 = extract_method(sm_pass1, "private void colgramPrepareInstantSend()")
            self.assertIn("// colgram-cg42-no-dup-instant-checkconn", prep_pass1)
            self.assertNotIn("checkConnection", prep_pass1)

            il_pass1 = read_text(il_path)
            self.assertIn('new DispatchQueuePriority("cacheOutQueue", 3)', il_pass1)
            self.assertIn('new DispatchQueuePriority("cacheThumbOutQueue", 2)', il_pass1)
            self.assertIn('new DispatchQueuePriority("colgramLottieOutQueue", 2)', il_pass1)
            self.assertIn("int colgramHttpTaskCap = ApplicationLoader.isConnectedToWiFi() ? 10 : 6;", il_pass1)
            self.assertIn("int colgramArtworkTaskCap = ApplicationLoader.isConnectedToWiFi() ? 8 : 6;", il_pass1)
            self.assertIn("int colgramHttpFileTaskCap = ApplicationLoader.isConnectedToWiFi() ? 6 : 4;", il_pass1)
            self.assertIn("synchronized (colgramLottiePrecacheLock)", il_pass1)
            self.assertIn("colgramLottiePrecacheLockFor(", il_pass1)
            self.assertEqual(il_pass1.count("private static RLottieDrawable colgramCreateRLottieDrawable("), 1)
            self.assertGreaterEqual(il_pass1.count("colgramCreateRLottieDrawable("), 2)
            self.assertIn("int fitzModifier, boolean isSingleChannel", il_pass1)
            self.assertNotIn("int[] fitzModifier", il_pass1)

            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [])
            self.assertEqual(read_text(il_path), il_pass1)
            self.assertEqual(
                read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"),
                cm_pass1,
            )
            self.assertEqual(
                read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"),
                sm_pass1,
            )

    def test_bypass_bg_patches_converge_two_pass_from_010_and_apply_patches_baseline(self):
        sys.path.insert(0, str(ROOT / "scripts"))
        import bypass_bg_patches

        ap_spec = importlib.util.spec_from_file_location("apply_patches_010_baseline", ROOT / "scripts/apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            for rel in TRACK_A_TELEGRAM_RELS:
                dst = tmp_path / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(ROOT / "Telegram-Src" / rel, dst)

            # Reset FileLoadOperation.java to apply-patches.py perf #1 (isAvatarOrSmall) + cdn_supported=true baseline
            flo_path = tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java"
            flo_src = read_text(flo_path).replace("\r\n", "\n")
            flo_cg46_hol_params = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        boolean colgramIsLargeStream = !isSmallOrThumbOrAvatar && totalBytesCount > 1024L * 1024L;
        if (boost && !forceSmallChunk) {
            if (isSmallOrThumbOrAvatar) {
                downloadChunkSize = 1024 * 32;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 2;
                maxDownloadRequestsBig = 2;
                maxDownloadRequestsAnimation = 2;
            } else if (colgramWifi) {
                downloadChunkSize = 1024 * 128;
                downloadChunkSizeBig = colgramIsLargeStream ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsBig = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsAnimation = colgramIsLargeStream ? 6 : 4;
            } else {
                boolean colgramFastCellStream = colgramIsLargeStream && !ApplicationLoader.isConnectionSlow();
                downloadChunkSize = 1024 * 64;
                downloadChunkSizeBig = colgramFastCellStream ? 1024 * 256 : 1024 * 128;
                maxDownloadRequests = colgramFastCellStream ? 6 : 3;
                maxDownloadRequestsBig = colgramFastCellStream ? 6 : 3;
                maxDownloadRequestsAnimation = colgramFastCellStream ? 6 : 3;
            }"""
            flo_cg46_params = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        if (boost && !forceSmallChunk) {
            if (colgramWifi) {
                downloadChunkSize = isSmallOrThumbOrAvatar
                        ? (totalBytesCount > 64 * 1024 ? 1024 * 128 : 1024 * 64)
                        : 1024 * 128;
                downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = 8;
                maxDownloadRequestsBig = 8;
                maxDownloadRequestsAnimation = 8;
            } else {
                downloadChunkSize = isSmallOrThumbOrAvatar
                        ? (totalBytesCount > 64 * 1024 ? 1024 * 64 : 1024 * 32)
                        : 1024 * 64;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 6;
                maxDownloadRequestsBig = 6;
                maxDownloadRequestsAnimation = 6;
            }"""
            flo_cg30_params = flo_cg46_params.replace(
                "maxDownloadRequests = 6;\n                maxDownloadRequestsBig = 6;\n                maxDownloadRequestsAnimation = 6;",
                "maxDownloadRequests = isSmallOrThumbOrAvatar ? 2 : 3;\n                maxDownloadRequestsBig = 4;\n                maxDownloadRequestsAnimation = 4;",
                1,
            )
            flo_cg27_params = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar
                    ? (totalBytesCount > 64 * 1024 ? 1024 * 128 : 1024 * 64)
                    : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 8;
            maxDownloadRequestsBig = 8;
            maxDownloadRequestsAnimation = 8;"""
            flo_new_params = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar ? (totalBytesCount >= 1024 * 128 ? 1024 * 64 : 1024 * 32) : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 4;
            maxDownloadRequestsBig = 4;
            maxDownloadRequestsAnimation = 4;"""
            flo_old_params = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar ? (totalBytesCount >= 1024 * 32 ? 1024 * 64 : 1024 * 32) : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 6;
            maxDownloadRequestsBig = 6;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);"""
            flo_010_params = """        boolean isAvatarOrSmall = location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || (totalBytesCount > 0 && totalBytesCount <= 256 * 1024);
        if (boost && !forceSmallChunk) {
            downloadChunkSize = (isAvatarOrSmall && (totalBytesCount <= 0 || totalBytesCount > 64 * 1024))
                    || totalBytesCount >= 256 * 1024 ? 1024 * 128 : 1024 * 64;
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = 12;
            maxDownloadRequestsBig = 12;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 12);"""
            flo_cg47_hol_params_1346 = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        boolean colgramIsLargeStream = !isSmallOrThumbOrAvatar && totalBytesCount > 1024L * 1024L;
        if (boost && org.colgram.core.ColgramTrafficSaver.shouldSuppressSpeedBoost(
                isPreloadVideoOperation, colgramNetType == StatsController.TYPE_WIFI, priority <= FileLoader.PRIORITY_LOW)) {
            boost = false;
        }
        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).config.getfileExperimentalParams.get();
        boolean bigOrStory = isStory || totalBytesCount >= bigFileSizeFrom;
        if (boost && !forceSmallChunk) {
            if (isSmallOrThumbOrAvatar) {
                downloadChunkSize = 1024 * 32;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 2;
                maxDownloadRequestsBig = 2;
                maxDownloadRequestsAnimation = 2;
            } else if (colgramWifi) {
                downloadChunkSize = 1024 * 128;
                downloadChunkSizeBig = colgramIsLargeStream ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsBig = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsAnimation = colgramIsLargeStream ? 6 : 4;
            } else {
                boolean colgramSmartOrUltra = org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ApplicationLoader.applicationContext);
                boolean colgramFastCellStream = colgramIsLargeStream && !ApplicationLoader.isConnectionSlow()
                        && priority > FileLoader.PRIORITY_LOW && !colgramSmartOrUltra;
                downloadChunkSize = 1024 * 64;
                downloadChunkSizeBig = colgramFastCellStream ? 1024 * 256 : 1024 * 128;
                int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);
                maxDownloadRequests = colgramCellReqs;
                maxDownloadRequestsBig = colgramCellReqs;
                maxDownloadRequestsAnimation = colgramCellReqs;
            }"""
            flo_cg47_hol_params = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        boolean colgramIsLargeStream = !isSmallOrThumbOrAvatar && totalBytesCount > 1024L * 1024L;
        if (boost && !forceSmallChunk) {
            if (isSmallOrThumbOrAvatar) {
                downloadChunkSize = 1024 * 32;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 2;
                maxDownloadRequestsBig = 2;
                maxDownloadRequestsAnimation = 2;
            } else if (colgramWifi) {
                downloadChunkSize = 1024 * 128;
                downloadChunkSizeBig = colgramIsLargeStream ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsBig = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsAnimation = colgramIsLargeStream ? 6 : 4;
            } else {
                boolean colgramSmartOrUltra = org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ApplicationLoader.applicationContext);
                boolean colgramFastCellStream = colgramIsLargeStream && !ApplicationLoader.isConnectionSlow()
                        && priority > FileLoader.PRIORITY_LOW && !colgramSmartOrUltra;
                downloadChunkSize = 1024 * 64;
                downloadChunkSizeBig = colgramFastCellStream ? 1024 * 256 : 1024 * 128;
                int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);
                maxDownloadRequests = colgramCellReqs;
                maxDownloadRequestsBig = colgramCellReqs;
                maxDownloadRequestsAnimation = colgramCellReqs;
            }"""
            # Normalize CG84 medium-sticker block back to plain CG47 shape before matching baseline
            flo_cg84_v2_med = """            if (isSmallOrThumbOrAvatar) {
                // COLGRAM_CG84_MEDIUM_STICKER_CHUNKS = 1
                // COLGRAM_CG84_MEDIUM_STICKER_CHUNKS_V2 = 1
                boolean colgramMedSticker = allowDisordererFileSave
                        && totalBytesCount > 32L * 1024L && totalBytesCount <= 512L * 1024L
                        && !ApplicationLoader.isConnectionSlow()
                        && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation)
                        && !(location instanceof TLRPC.TL_inputStickerSetThumb);
                if (colgramMedSticker) {
                    downloadChunkSize = colgramWifi ? 1024 * 128 : 1024 * 64;
                    downloadChunkSizeBig = 1024 * 128;
                    maxDownloadRequests = 4;
                    maxDownloadRequestsBig = 4;
                    maxDownloadRequestsAnimation = 4;
                } else {
                    downloadChunkSize = 1024 * 32;
                    downloadChunkSizeBig = 1024 * 128;
                    maxDownloadRequests = 2;
                    maxDownloadRequestsBig = 2;
                    maxDownloadRequestsAnimation = 2;
                }
            } else if (colgramWifi) {"""
            flo_cg84_v1_med = """            if (isSmallOrThumbOrAvatar) {
                // COLGRAM_CG84_MEDIUM_STICKER_CHUNKS = 1
                boolean colgramMedSticker = allowDisordererFileSave
                        && totalBytesCount > 32L * 1024L && totalBytesCount <= 512L * 1024L
                        && !ApplicationLoader.isConnectionSlow()
                        && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation)
                        && !(location instanceof TLRPC.TL_inputStickerSetThumb);
                downloadChunkSize = colgramMedSticker ? (colgramWifi ? 1024 * 128 : 1024 * 64) : 1024 * 32;
                downloadChunkSizeBig = 1024 * 128;
                int colgramMedReqs = colgramMedSticker ? 4 : 2;
                maxDownloadRequests = colgramMedReqs;
                maxDownloadRequestsBig = colgramMedReqs;
                maxDownloadRequestsAnimation = colgramMedReqs;
            } else if (colgramWifi) {"""
            flo_plain_small = """            if (isSmallOrThumbOrAvatar) {
                downloadChunkSize = 1024 * 32;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 2;
                maxDownloadRequestsBig = 2;
                maxDownloadRequestsAnimation = 2;
            } else if (colgramWifi) {"""
            flo_src = flo_src.replace(flo_cg84_v2_med, flo_plain_small, 1).replace(flo_cg84_v1_med, flo_plain_small, 1)
            matched_flo = (
                flo_cg47_hol_params_1346 if flo_cg47_hol_params_1346 in flo_src
                else (
                    flo_cg47_hol_params if flo_cg47_hol_params in flo_src
                    else (
                        flo_cg46_hol_params if flo_cg46_hol_params in flo_src
                        else (
                            flo_cg46_params if flo_cg46_params in flo_src
                            else (
                                flo_cg30_params if flo_cg30_params in flo_src
                                else (
                                    flo_cg27_params if flo_cg27_params in flo_src
                                    else (flo_new_params if flo_new_params in flo_src else flo_old_params)
                                )
                            )
                        )
                    )
                )
            )
            self.assertIn(matched_flo, flo_src)
            replacement_flo = flo_010_params
            if matched_flo == flo_cg47_hol_params_1346:
                # Exact 010-colgram-13.4.6-consolidated.patch FileLoadOperation.updateParams() hunk
                replacement_flo = (
                    "        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).config.getfileExperimentalParams.get();\n"
                    "        boolean bigOrStory = isStory || totalBytesCount >= bigFileSizeFrom;\n"
                    "        if ((experimental || (boost && bigOrStory)) && !forceSmallChunk) {\n"
                    "            downloadChunkSizeBig = 1024 * 512;\n"
                    "            maxDownloadRequests = boost ? 6 : 8;\n"
                    "            maxDownloadRequestsBig = boost ? 6 : 8;\n"
                    "            if (boost) {\n"
                    "                maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);\n"
                    "            }\n"
                    "        } else if (boost && !forceSmallChunk) {\n"
                    "            downloadChunkSizeBig = 1024 * 128;\n"
                    "            maxDownloadRequests = 6;\n"
                    "            maxDownloadRequestsBig = 6;\n"
                    "            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);"
                )
            flo_src = flo_src.replace(matched_flo, replacement_flo, 1)
            flo_src = flo_src.replace("req.cdn_supported = colgramIsCdnAllowed();", "req.cdn_supported = true;", 1)
            flo_src = flo_src.replace("req.cdn_supported = !org.colgram.core.ColgramDpiBypass.isBound();", "req.cdn_supported = true;", 1)
            flo_path.write_text(flo_src, encoding="utf-8", newline="\n")

            # Reset FileLoaderPriorityQueue.java to pre-PRIORITY_VALUE_NORMAL_UP / 20ms checkDelayMs / 8:24 cap
            fpq_path = tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java"
            fpq_src = read_text(fpq_path).replace("\r\n", "\n")
            fpq_src = fpq_src.replace(
                "    public final static int PRIORITY_VALUE_NORMAL_UP = PRIORITY_VALUE_NORMAL + 1;\n",
                "",
                1,
            ).replace(
                "        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()\n"
                "                ? (ApplicationLoader.isConnectedToWiFi() ? 10 : 16)\n"
                "                : 20;\n"
                "        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);",
                "        workerQueue.postRunnable(checkOperationsRunnable, 20);",
                1,
            ).replace(
                "        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()\n"
                "                ? (type == TYPE_SMALL ? 0 : 8)\n"
                "                : 20;\n"
                "        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);",
                "        workerQueue.postRunnable(checkOperationsRunnable, 20);",
                1,
            ).replace(
                "        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled() ? 8 : 20;\n"
                "        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);",
                "        workerQueue.postRunnable(checkOperationsRunnable, 20);",
                1,
            ).replace(
                "        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled() ? 1 : 20;\n"
                "        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);",
                "        workerQueue.postRunnable(checkOperationsRunnable, 20);",
                1,
            ).replace(
                "            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()\n"
                "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);\n"
                "            max = Math.max(max, colgramWifiQueue\n"
                "                    ? (type == TYPE_LARGE ? 3 : 6)\n"
                "                    : (type == TYPE_LARGE ? 2 : 4));",
                "            max = Math.max(max, type == TYPE_LARGE ? 8 : 24);",
                1,
            ).replace(
                "            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()\n"
                "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);\n"
                "            max = Math.max(max, colgramWifiQueue\n"
                "                    ? (type == TYPE_LARGE ? 4 : 8)\n"
                "                    : (type == TYPE_LARGE ? 4 : 8));",
                "            max = Math.max(max, type == TYPE_LARGE ? 8 : 24);",
                1,
            ).replace(
                "            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()\n"
                "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);\n"
                "            // COLGRAM_CG84_SMALL_QUEUE_CAP = 1\n"
                "            int colgramCellSmall = ApplicationLoader.isConnectionSlow() ? 4 : 6;\n"
                "            max = Math.max(max, colgramWifiQueue\n"
                "                    ? (type == TYPE_LARGE ? 4 : 12)\n"
                "                    : (type == TYPE_LARGE ? 2 : colgramCellSmall));",
                "            max = Math.max(max, type == TYPE_LARGE ? 8 : 24);",
                1,
            ).replace(
                "            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()\n"
                "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);\n"
                "            max = Math.max(max, colgramWifiQueue\n"
                "                    ? (type == TYPE_LARGE ? 4 : 8)\n"
                "                    : (type == TYPE_LARGE ? 2 : 4));",
                "            max = Math.max(max, type == TYPE_LARGE ? 8 : 24);",
                1,
            ).replace(
                "            boolean colgramThrottleSmall = org.colgram.core.ColgramDpiBypass.isCellularNetwork()\n"
                "                    || org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);\n"
                "            max = Math.max(max, type == TYPE_LARGE ? 4 : (colgramThrottleSmall ? 12 : 16));",
                "            max = Math.max(max, type == TYPE_LARGE ? 8 : 24);",
                1,
            ).replace("max = Math.max(max, type == TYPE_LARGE ? 3 : 6);", "max = Math.max(max, type == TYPE_LARGE ? 8 : 24);", 1).replace("max = Math.max(max, type == TYPE_LARGE ? 3 : 12);", "max = Math.max(max, type == TYPE_LARGE ? 8 : 24);", 1)
            fpq_path.write_text(fpq_src, encoding="utf-8", newline="\n")

            # Reset AnimatedEmojiDrawable.java to fresh 010-consolidated baseline (doOnIdle present, no >100 chunking)
            ae_path = tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java"
            ae_src = read_text(ae_path).replace("\r\n", "\n")
            ae_010_full = """        private void processDatabaseResult(ArrayList<Object> documents, HashSet<Long> loadFromServerIds) {
            if (Thread.currentThread() == Looper.getMainLooper().getThread()) {
                processDocumentsAndLoadMore(documents, loadFromServerIds);
            } else {
                NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds)));
            }
        }

        private void loadFromServer(ArrayList<Long> loadFromServerIds) {
            if (loadFromServerIds.isEmpty()) {
                return;
            }
            TLRPC.User colgramSelf = org.telegram.messenger.UserConfig.getInstance(currentAccount).getCurrentUser();
            if (colgramSelf != null && colgramSelf.bot) {
                org.colgram.core.ColgramBotSync.fetchCustomEmojiForBot(
                        org.telegram.messenger.ApplicationLoader.applicationContext,
                        currentAccount,
                        new ArrayList<>(loadFromServerIds),
                        objects -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                            if (objects != null && !objects.isEmpty()) {
                                putToStorage(objects);
                                processDocuments(objects);
                            } else if (loadingDocuments != null) {
                                for (int i = 0; i < loadFromServerIds.size(); i++) {
                                    loadingDocuments.remove(loadFromServerIds.get(i));
                                }
                            }
                        })));
                return;
            }
            final TLRPC.TL_messages_getCustomEmojiDocuments req = new TLRPC.TL_messages_getCustomEmojiDocuments();
            req.document_id = loadFromServerIds;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                HashSet<Long> loadedFromServer = new HashSet<>(loadFromServerIds);
                if (res instanceof Vector) {
                    ArrayList<Object> objects = ((Vector) res).objects;
                    putToStorage(objects);
                    processDocuments(objects);
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLRPC.Document) {
                            TLRPC.Document document = (TLRPC.Document) objects.get(i);
                            loadedFromServer.remove(document.id);
                        }
                    }

                    if (!loadedFromServer.isEmpty() && loadedFromServer.size() < loadFromServerIds.size()) {
                        loadFromServer(new ArrayList<>(loadedFromServer));
                    } else if (!loadedFromServer.isEmpty() && loadingDocuments != null) {
                        for (Long missingId : loadedFromServer) {
                            loadingDocuments.remove(missingId);
                        }
                    }
                } else if (loadingDocuments != null) {
                    for (int i = 0; i < loadFromServerIds.size(); i++) {
                        loadingDocuments.remove(loadFromServerIds.get(i));
                    }
                }
            })));
        }

"""
            ae_start = ae_src.index("        private void processDatabaseResult(")
            ae_end = ae_src.index("        private void putToStorage(")
            ae_path.write_text(ae_src[:ae_start] + ae_010_full + ae_src[ae_end:], encoding="utf-8", newline="\n")

            # Reset ConnectionsManager.java native_init cloak block to 010 baseline
            cm_path = tmp_path / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"
            cm_src = read_text(cm_path).replace("\r\n", "\n")
            cm_cloak_new = """        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }"""
            cm_cloak_max = """        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            installer = "com.android.vending";
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }"""
            cm_cloak_cur = """        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }"""
            cm_cloak_cg28 = """        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            packageId = "org.telegram.messenger";
            installer = "";
            regId = "";
            cFingerprint = "";
            timezoneOffset = 0;
        } else if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            if (!installer.isEmpty() && !installer.startsWith("com.android.")) {
                installer = "";
            }
        }"""
            cm_cloak_010 = """        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }"""
            matched_cm = next((cand for cand in (cm_cloak_cg28, cm_cloak_new, cm_cloak_max, cm_cloak_cur) if cand in cm_src), None)
            self.assertIsNotNone(matched_cm)
            cm_cg86_ver = (
                "        // COLGRAM_CG86_CLOAK_RUNTIME_VERSION = 1\n"
                "        org.colgram.core.ColgramCloak.setRuntimeAppVersion(BuildVars.BUILD_VERSION_STRING);\n"
            )
            cm_reverted = cm_src.replace(cm_cg86_ver, "", 1).replace(matched_cm, cm_cloak_010, 1)
            cm_path.write_text(cm_reverted, encoding="utf-8", newline="\n")

            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [])

            snap1 = {rel: read_text(tmp_path / rel) for rel in TRACK_A_TELEGRAM_RELS}
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [])
            for rel in TRACK_A_TELEGRAM_RELS:
                self.assertEqual(read_text(tmp_path / rel), snap1[rel], f"Pass 2 drifted on {rel}")


if __name__ == "__main__":
    unittest.main()

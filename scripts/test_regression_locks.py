"""Master Hard Non-Regression Lock Matrix for ci194 Preservation + cg12 Fixes across Workstreams A, B, and C."""
from __future__ import annotations

import os
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore")


def _extract_method(source: str, signature_prefix: str) -> str:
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


class Ci194HardPreservationLocksTest(unittest.TestCase):
    """Locks all 16 verified ci194 fixes so future edits or merges never regress them."""

    def test_01_r8_go_keep_and_ci_usage_gate(self):
        ksp = _read(SCRIPTS / "koliti_split_patches.py")
        for rule in ("-keep class go.** { *; }", "-keep class io.nekohasekai.** { *; }", "-keep class org.colgram.** { *; }"):
            self.assertIn(rule, ksp)
        wf = _read(ROOT / ".github/workflows/build-colgram.yml")
        self.assertGreaterEqual(wf.count(r"^go\.(Seq|Universe|error)"), 2)
        if TG_SRC.is_dir():
            pro = _read(TG_SRC / "TMessagesProj/proguard-rules.pro")
            self.assertIn("-keep class go.** { *; }", pro)
            self.assertIn("-keep class io.nekohasekai.** { *; }", pro)

    def test_02_fgs_subtype_and_vpn_intent_filter(self):
        core_manifest = _read(ROOT / "colgram-core/src/main/AndroidManifest.xml")
        self.assertIn("PROPERTY_SPECIAL_USE_FGS_SUBTYPE", core_manifest)
        self.assertNotIn("PROPERTY_SPECIAL_USE_FGS_SUBJECT", core_manifest)
        self.assertIn('<action android:name="android.net.VpnService" />', core_manifest)
        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("PROPERTY_SPECIAL_USE_FGS_SUBTYPE", ap)
        self.assertIn("org.colgram.singbox.ColgramVpnService", ap)
        if TG_SRC.is_dir():
            tg_manifest = _read(TG_SRC / "TMessagesProj/src/main/AndroidManifest.xml")
            self.assertNotIn("PROPERTY_SPECIAL_USE_FGS_SUBJECT", tg_manifest)
            self.assertGreaterEqual(tg_manifest.count("PROPERTY_SPECIAL_USE_FGS_SUBTYPE"), 2)
            self.assertIn('<action android:name="android.net.VpnService" />', tg_manifest)

    def test_03_standalone_release_sourceset_and_stale_native_cleanup(self):
        ksp = _read(SCRIPTS / "koliti_split_patches.py")
        self.assertIn("sourceSets.release", ksp)
        self.assertIn("AndroidManifest_standalone.xml", ksp)
        wf = _read(ROOT / ".github/workflows/build-colgram.yml")
        self.assertIn("merged_native_libs", wf)
        self.assertIn("stripped_native_libs", wf)

    def test_04_dpi_bypass_daemon_explicit_stop_and_transport_vpn(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for token in ("setDaemon(true)", "stoppedExplicitly", "MAX_WORKER_POOL_THREADS = 24", "MAX_ACTIVE_SESSIONS = 160", "NetworkCapabilities.TRANSPORT_VPN"):
            self.assertIn(token, dpi)
        hh = _read(CORE / "ColgramHookHandler.java")
        auto_restart = _extract_method(hh, "public static boolean canAutoRestartDpiBypass()")
        self.assertIn("isWarpEnabled()", auto_restart)
        self.assertIn("wasExplicitlyStopped()", auto_restart)

    def test_05_proxy_list_activity_stable_ids_and_system_dpi(self):
        ksp = _read(SCRIPTS / "koliti_split_patches.py")
        self.assertIn("colgramTelemetryRow", ksp)
        self.assertIn("return -26;", ksp)
        self.assertIn("return -25;", ksp)
        if TG_SRC.is_dir():
            pa = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java")
            self.assertIn("colgramTelemetryRow", pa)
            self.assertIn("-26", pa)
            self.assertIn("-25", pa)
            self.assertIn("ColgramCallSocksTunnel.awaitStopped(app, 3000L)", pa)
            self.assertIn("ColgramProxyManager.recheckBypassListener()", pa)

    def test_06_proxy_manager_detach_recovery_and_backoff(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        for token in ("isTgnetProxyDetached()", '"colgramGetLastProxySignature"', "onTelegramProxyCleared()", "tgnetSoftResume", "FORCE_RECONNECT_COOLDOWN_MS = 4_500L", "FORCE_RECONNECT_MAX_BACKOFF_MS = 30_000L"):
            self.assertIn(token, pm)

    def test_07_doh_resolver_strict_encrypted_dns_and_ru_fallback(self):
        doh = _read(CORE / "ColgramDohResolver.java")
        self.assertIn("isStrictEncryptedDnsOnly()", doh)
        self.assertIn("ColgramConfig.isMaxAnonymityEnabled()", doh)
        self.assertIn("141.133.184.24", doh)

    def test_08_explicit_is_auto_download_and_manual_safety_sheet(self):
        ssp = _read(SCRIPTS / "spam_storage_patches.py")
        self.assertIn("final boolean isAutoDownload", ssp)
        self.assertIn("ColgramUiKit.showMalwareWarningSheet(", ssp)
        if TG_SRC.is_dir():
            fl = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
            self.assertIn("final boolean isAutoDownload", fl)

    def test_09_native_tgnet_check_pending_tasks_before_push(self):
        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("networkManager->checkPendingTasks();", ap)
        if TG_SRC.is_dir():
            cpp = _read(TG_SRC / "TMessagesProj/jni/tgnet/ConnectionsManager.cpp")
            self.assertLess(cpp.index("networkManager->checkPendingTasks();"), cpp.index("createPushConnection()"))

    def test_10_application_loader_isolated_bootstrap_order(self):
        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("ColgramUiBridge.install(this)", ap)
        self.assertIn("ColgramHookHandler.init(applicationContext)", ap)
        if TG_SRC.is_dir():
            al = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java")
            self.assertLess(al.index("ColgramUiBridge.install(this)"), al.index("ColgramHookHandler.init(applicationContext)"))

    def test_11_storage_sandbox_single_root_and_nomedia(self):
        sb = _read(CORE / "ColgramStorageSandbox.java")
        for token in ("ensureDirWithNoMedia(", "canUseRootFast(", "getCanonicalPath()"):
            self.assertIn(token, sb)

    def test_12_auto_delete_media_task_dedup_and_protections(self):
        ssp = _read(SCRIPTS / "spam_storage_patches.py")
        for token in ("colgramMergeSandboxDirsDedup(", "isProtectedDirectoryName(", "isProtectedFile(", "maxCacheGb < 0"):
            self.assertIn(token, ssp)
        if TG_SRC.is_dir():
            adt = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/AutoDeleteMediaTask.java")
            for token in ("colgramMergeSandboxDirsDedup(", "isProtectedDirectoryName(", "maxCacheGb < 0"):
                self.assertIn(token, adt)

    def test_13_file_upload_operation_concurrency_and_64bit_offset(self):
        adp = _read(SCRIPTS / "attach_del_perf_patches.py")
        for token in ("colgram-unlock-in-cleanup", "volatile int state", "colgramFailedNotified", "(long) currentRequestPartNum * (long) uploadChunkSize"):
            self.assertIn(token, adp)
        if TG_SRC.is_dir():
            fuo = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileUploadOperation.java")
            self.assertIn("colgram-unlock-in-cleanup", fuo)
            self.assertIn("volatile int state", fuo)

    def test_14_unlimited_memory_strict_codec_fidelity(self):
        um = _read(CORE / "ColgramUnlimitedMemory.java")
        for token in ("!outWebp && !outJpg", "Bitmap.CompressFormat.JPEG", "Bitmap.CompressFormat.WEBP"):
            self.assertIn(token, um)

    def test_15_messages_storage_tx_outside_loop_and_self_heal(self):
        adp = _read(SCRIPTS / "attach_del_perf_patches.py")
        self.assertIn("colgram-tx-outside-loop", adp)
        self.assertIn("colgram_purged_neg_mids_acc_", adp)
        if TG_SRC.is_dir():
            ms = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
            self.assertIn("colgram-tx-outside-loop", ms)
            self.assertIn("colgram_purged_neg_mids_acc_", ms)

    def test_16_chat_attach_alert_qualified_hud_and_dismiss(self):
        adp = _read(SCRIPTS / "attach_del_perf_patches.py")
        self.assertIn("org.telegram.ui.ColgramUiKit.ProgressHudHandle", adp)
        self.assertIn("colgramImportHud.dismiss();", adp)
        if TG_SRC.is_dir():
            ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java")
            self.assertIn("org.telegram.ui.ColgramUiKit.ProgressHudHandle", ca)
            self.assertIn("colgramImportHud.dismiss();", ca)


class Cg12FixLocksTest(unittest.TestCase):
    """Locks every cg12 fix across Workstream A (Upload/Transport), Workstream B (Channels/Storage), and Workstream C (Tags/Read)."""

    def test_workstream_a_core_transport_and_import_locks(self):
        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        send_internal = _extract_method(ws, "private void sendBinaryInternal(")
        self.assertNotIn("MAX_OUTBOUND_FRAME_BYTES", send_internal)
        self.assertIn("writeFrameLocked(0x82", send_internal)
        dc135_cd = re.search(r"DC135_DEAD_COOLDOWN_MS\s*=\s*([\d_]+)L;", ws)
        self.assertIsNotNone(dc135_cd)
        self.assertLessEqual(int(dc135_cd.group(1).replace("_", "")), 4000)
        dc135_max = re.search(r"DC135_MAX_BACKOFF_MS\s*=\s*([\d_]+)L;", ws)
        self.assertIsNotNone(dc135_max)
        self.assertLessEqual(int(dc135_max.group(1).replace("_", "")), 5000)
        build_cands = _extract_method(ws, "static List<EdgeEndpoint> buildCandidateEndpoints(")
        self.assertNotIn('lastWorking.sniHost.toLowerCase(Locale.US).contains("-1.")', build_cands)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        self.assertIn("volatile boolean writingUpstream", dpi)
        pipe_ws = _extract_method(dpi, "                                                      final boolean viaL3Relay, final byte[] prefetchedInit) {")
        self.assertLess(pipe_ws.index("tracked.onClientTx("), pipe_ws.index("splitter.feedToSession("))
        self.assertLess(pipe_ws.index("tracked.writingUpstream = true"), pipe_ws.index("splitter.feedToSession("))

        fi = _read(CORE / "ColgramFileImport.java")
        import_fn = _extract_method(fi, "private static boolean importUrisAsync(")
        self.assertLess(import_fn.index("openAssetFileDescriptor"), import_fn.index("IMPORT_EXECUTOR.execute("))

        tr = _read(CORE / "ColgramLocalTranslator.java")
        self.assertIn("ColgramConfig.isMaxAnonymityEnabled()", tr)

    def test_workstream_a_telegram_src_locks(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not cloned")
        cm = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
        self.assertNotIn("colgramIsDirectSendResponseSafe", cm)
        self.assertIn("ColgramHookHandler.canAutoRestartDpiBypass()", cm)
        integrity = _extract_method(cm, "public static void onIntegrityCheckClassic(")
        self.assertIn("ColgramConfig.isMaxAnonymityEnabled()", integrity)

        ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
        self.assertNotIn("waitingForLoad.remove(scheduledLoadIndex)", ca)

        fl = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
        fl_internal = fl.split("private FileLoadOperation loadFileInternal(", 1)[1].split("\n    public static boolean canSaveAsFile(", 1)[0]
        self.assertIn("priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_MAX", fl_internal)

        il = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java")
        self.assertIn("512 * 512 * 2 * 4 * 5", il)
        self.assertNotIn("512 * 512 * 2 * 4 * 2", il)

    def test_workstream_b_channels_spam_and_storage_locks(self):
        br = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        intercept = _extract_method(br, "public static boolean interceptIncomingSpamPing(")
        self.assertIn("ChatObject.isChannelAndNotMegaGroup(chat)", intercept)
        self.assertIn("if (msg.post) return false;", intercept)
        self.assertIn("if (!isPing) return false;", intercept)
        self.assertIn("86400", intercept)

        sg = _read(CORE / "ColgramSpamGuard.java")
        diag = _extract_method(sg[sg.rfind("public static SpamReport diagnose("):], "public static SpamReport diagnose(")
        self.assertIn("if (viaBot && isPing)", diag)
        self.assertTrue(
            "isPing && (cf & CF_GHOST) != 0 && hasStrictOrSuspiciousGhostChars(text)" in diag
            or ("(cf & CF_GHOST) != 0 && hasStrictOrSuspiciousGhostChars(text)" in diag
                and "if (isPing && hasInvisible)" in diag),
            "ghost-char invisible ping check missing from ColgramSpamGuard.diagnose",
        )

        cfg = _read(CORE / "ColgramConfig.java")
        self.assertIn("colgram_pre_v4_unlimited_optin", cfg)
        self.assertIn("wasPreV4UnlimitedOptIn()", cfg)
        sc = _read(CORE / "ColgramShieldConfig.java")
        self.assertIn("ColgramConfig.wasPreV4UnlimitedOptIn()", sc)
        ce = _read(CORE / "ColgramStorageCapEnforcer.java")
        self.assertIn("isUiEssentialCacheAsset(", ce)
        self.assertIn("1.15d", ce)

        if TG_SRC.is_dir():
            dc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java")
            self.assertNotIn("Math.min(600,", dc)
            self.assertNotIn("!org.colgram.core.ColgramShieldConfig.isMalwareDownloadShieldEnabled()", dc)
            au = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/AndroidUtilities.java")
            self.assertIn("ColgramStorageSandbox.getCacheRootDir(", au)
            self.assertIn("ColgramStorageSandbox.getSandboxRootDir(", au)

    def test_workstream_c_native_tags_and_read_symbiosis_locks(self):
        self.assertFalse((TEMPLATES / "ColgramSavedTagsBarView.java").exists(), "Duplicate ColgramSavedTagsBarView must be deleted")
        self.assertTrue((TEMPLATES / "ColgramNativeTagsBridge.java").is_file())
        self.assertTrue((TEMPLATES / "ColgramReadReceiptsHelper.java").is_file())
        self.assertTrue((CORE / "ColgramLocalReadStore.java").is_file())
        self.assertTrue((SCRIPTS / "read_symbiosis_patches.py").is_file())

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertNotIn("ColgramSavedTagsBarView.java", ap)
        self.assertIn("ColgramNativeTagsBridge.java", ap)
        self.assertIn("ColgramReadReceiptsHelper.java", ap)
        self.assertIn("read_symbiosis_patches", ap)

        seen_sheet = _read(TEMPLATES / "ColgramMessageSeenSheet.java")
        self.assertIn("ColgramReadReceiptsHelper", seen_sheet)

        if TG_SRC.is_dir():
            ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            cmc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java")
            for forbidden in ("ColgramSavedTagsBarView", "OPTION_COLGRAM_SAVED_TAG", "colgramDrawSavedTagPills"):
                self.assertNotIn(forbidden, ca)
                self.assertNotIn(forbidden, cmc)

            for rel in (
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
                "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
            ):
                self.assertIn("ColgramNativeTagsBridge", _read(TG_SRC / rel), rel)
            self.assertIn(
                "colgramLocalTagOnly",
                _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java"),
            )

            for rel in (
                "TMessagesProj/src/main/java/org/telegram/ui/MessageSeenView.java",
                "TMessagesProj/src/main/java/org/telegram/ui/Components/ReactedHeaderView.java",
                "TMessagesProj/src/main/java/org/telegram/ui/Components/MessagePrivateSeenView.java",
            ):
                self.assertIn("ColgramReadReceiptsHelper", _read(TG_SRC / rel), rel)

            dc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java")
            self.assertIn("isOutboxMessageRead(", dc)
            trans_path = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageTransitionParams.java"
            a11y_path = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageAccessibilityNodeProvider.java"
            if trans_path.is_file():
                self.assertIn("isOutboxMessageRead(", _read(trans_path))
            else:
                self.assertIn("isOutboxMessageRead(", cmc)
            if a11y_path.is_file():
                self.assertEqual(2, _read(a11y_path).count("isOutboxMessageRead("))

            ms = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
            mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
            self.assertIn("ColgramLocalReadStore", ms)
            self.assertIn("ColgramLocalReadStore", mc)


class Cg13FixLocksTest(unittest.TestCase):
    """Hard regression locks for CG13 Workstreams A (Anti-Detect), B (Back-Nav/QR/Polish), and C (Post Buttons)."""

    def test_workstream_a_session_hygiene_and_anti_detect_locks(self):
        sh = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramSessionHygiene.java")
        for sym in (
            "resolveConnectionIdentity(",
            "stripColgramVersionPreservingBuild(",
            "normalizeAndroidSystemVersion(",
            "isLoopbackOrPrivateProxyHost(",
            "isBotApiTokenUrl(",
            "allowUntrustedRelayForUrl(",
            "isSafeBotApiProxy(",
            "redactBotToken(",
            "allowReadReceiptRpc(",
            "buildStableAndroidWebUa(",
            "getSettingsSummary(",
        ):
            self.assertIn(sym, sh, sym)

        shp = _read(ROOT / "scripts/session_hygiene_patches.py")
        for sym in (
            "def apply(",
            "isLoopbackProxy",
            "SUPPORTS_PASSKEYS = false",
            "__FIREBASE_FAILED__",
            "scheduleGhostOfflineAfterActivity",
            "ColgramSessionHygiene.sanitizeDeviceToken",
        ):
            self.assertIn(sym, shp, sym)

        ap = _read(ROOT / "scripts/apply-patches.py")
        self.assertNotIn("if (true) return true;", ap)
        self.assertNotIn("__FIREBASE_DISABLED__", ap)
        self.assertNotIn('installer = "com.android.vending"', ap)
        self.assertIn("SUPPORTS_PASSKEYS = false", ap)
        self.assertIn("COLGRAM_API_ID", ap)
        self.assertIn("COLGRAM_API_HASH", ap)
        self.assertIn("from session_hygiene_patches import apply as inject_session_hygiene_patches", ap)

        csa = _read(ROOT / "scripts/templates/ColgramSettingsActivity.java")
        self.assertIn("cloakEnabledRow", csa)
        self.assertIn("cloakModelRow", csa)
        self.assertIn("sessionHygieneRow", csa)
        self.assertIn("ColgramSessionHygiene.getSettingsSummary(", csa)

        gp = _read(ROOT / "scripts/templates/ColgramGuestProxyService.java")
        self.assertNotIn("UserConfig", gp)

        wf = _read(ROOT / ".github/workflows/build-colgram.yml")
        self.assertIn("COLGRAM_API_ID: ${{ secrets.COLGRAM_API_ID }}", wf)
        self.assertIn("COLGRAM_API_HASH: ${{ secrets.COLGRAM_API_HASH }}", wf)

    def test_workstream_b_backnav_qr_and_polish_locks(self):
        bnp = _read(ROOT / "scripts/backnav_patches.py")
        for sym in (
            "def apply(",
            "colgramPruneStaleAuthBelowTop",
            "colgramPurgeAuthFragmentsFromAllStacks",
            "colgramResetToMainTabsAfterAuth",
            "colgramIsLoginMode",
            "isSwipeBackEnabled",
            "canBeginSlide",
        ):
            self.assertIn(sym, bnp, sym)

        ap = _read(ROOT / "scripts/apply-patches.py")
        self.assertIn("presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), true);", ap)
        self.assertNotIn("presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), false);\n            destroyed = true;", ap)
        self.assertIn("from backnav_patches import apply as inject_backnav_patches", ap)

        qr = _read(ROOT / "scripts/templates/ColgramQRLoginBottomSheet.java")
        self.assertNotIn("startAutoConfirm", qr)
        self.assertNotIn("Toast.makeText", qr)
        self.assertIn("MANUAL_CHECK_DEBOUNCE_MS", qr)
        self.assertIn("activity.showDialog(bottomSheet", qr)

        csa = _read(ROOT / "scripts/templates/ColgramSettingsActivity.java")
        self.assertIn("checkCell.setColgramWrapTitle(true);", csa)
        self.assertIn("if (destroyed || isFinishing() || listAdapter == null || getParentActivity() == null) return;", csa)
        self.assertIn("LiveTelemetryCardView", csa)
        self.assertIn(".bindTheme()", csa)

    def test_workstream_c_multi_row_post_buttons_locks(self):
        model = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramPostButtonsModel.java")
        payload = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramBotApiPayload.java")
        store = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramPostButtonsStore.java")
        client = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramBotApiClient.java")
        bridge = _read(ROOT / "scripts/templates/ColgramPostButtonsBridge.java")
        sheet = _read(ROOT / "scripts/templates/ColgramPostButtonsSheet.java")
        pbp = _read(ROOT / "scripts/post_buttons_patches.py")

        for pure_src in (model, payload):
            self.assertNotIn("import org.json.", pure_src)
            self.assertNotIn("import android.", pure_src)
            self.assertNotIn("java.util.Base64", pure_src)
        self.assertIn("colgram_post_bot_vault_key", store)
        self.assertIn("setChunkedStreamingMode(", client)
        self.assertIn("setInstanceFollowRedirects(false)", client)
        self.assertFalse(
            any("ColgramHttp" in ln and not ln.lstrip().startswith(("*", "//")) for ln in client.splitlines()),
            "ColgramBotApiClient must never call ColgramHttp",
        )

        self.assertIn("TLObject.FLAG_3", bridge)
        self.assertIn("TLObject.FLAG_10", bridge)
        self.assertIn("KeyboardButtonStyle", bridge)
        self.assertIn("ColgramBotChatIdPolicy.resolveChatIds", bridge)

        self.assertNotIn("ColgramAiOrbView", sheet)
        self.assertNotIn("ColgramAiSheet", sheet)
        self.assertIn("ColgramBuildFlags.KOLITI_ENABLED", sheet)
        self.assertIn("ColgramGlobalOrbController", sheet)

        self.assertIn("def apply(", pbp)
        pbp_body = pbp.split('"""', 2)[-1]
        self.assertIn("ChatAttachAlert.java", pbp_body)
        self.assertIn("GlassTabView.java", pbp_body)
        for forbidden in ("colgramImportHud", "dismissInternal", "ChatAttachAlertPhotoLayout"):
            self.assertNotIn(forbidden, pbp_body)
        self.assertIn(r'params != null ? params.get(\"bot\") : null', pbp)

        ap = _read(ROOT / "scripts/apply-patches.py")
        self.assertIn("ColgramPostButtonsBridge.java", ap)
        self.assertIn("ColgramPostButtonsSheet.java", ap)
        self.assertIn("from post_buttons_patches import apply as inject_post_buttons_patches", ap)

        csa = _read(ROOT / "scripts/templates/ColgramSettingsActivity.java")
        self.assertIn("postButtonsRow", csa)
        self.assertIn("ColgramPostButtonsSheet.showGlobalSetup(", csa)


class Cg14FixLocksTest(unittest.TestCase):
    """Hard regression locks for CG14 Workstream A (Default-ON Live Cloak + Pre-Login UI) and Workstream B (Multi-Surface Post Buttons)."""

    def test_workstream_a_cg14_cloak_and_prelogin_locks(self):
        cfg = _read(CORE / "ColgramConfig.java")
        for sym in (
            "KEY_CLOAK_USER_EXPLICIT",
            "colgram_cloak_v3_default_on",
            "INIT_LOCK",
            "volatile boolean initialized",
            "public static void reloadFromDisk()",
            "public static boolean isCloakUserExplicit()",
            ".apply()",
        ):
            self.assertIn(sym, cfg, sym)

        cloak = _read(CORE / "ColgramCloak.java")
        for sym in (
            '"samsung SM-S918B"',
            "getPresetProfiles()",
            "canonicalizeModel(",
            "getDisplayNameForModel(",
        ):
            self.assertIn(sym, cloak, sym)
        self.assertNotIn("ColgramConfig.getSpoofLang()", cloak)

        sh = _read(CORE / "ColgramSessionHygiene.java")
        self.assertIn("cleanRealLang", sh)
        self.assertIn("cleanRealSysLang", sh)
        self.assertNotIn("ColgramConfig.getSpoofLang()", sh)

        shp = _read(SCRIPTS / "session_hygiene_patches.py")
        for sym in (
            "ConnectionsManager::setDeviceIdentity(",
            "native_setDeviceIdentity",
            "if (Instance[a] != null)",
            "colgramReloadDeviceIdentity()",
            "colgramIsDeviceIdentityRestartPending()",
            "colgramGetConfiguredWireModel()",
            "colgramGetConfiguredWireSystemVersion()",
            "colgramGetLiveWireIdentity()",
            "ColgramPreLoginCloakSheet.show(",
            "colgramCloakButton",
            "ColgramConfig.init(",
            "helloWorld",
        ):
            self.assertIn(sym, shp, sym)

        sheet = _read(TEMPLATES / "ColgramPreLoginCloakSheet.java")
        for sym in (
            "ColgramCloak.getPresetProfiles()",
            "ConnectionsManager.colgramReloadDeviceIdentity()",
            "ConnectionsManager.colgramIsDeviceIdentityRestartPending()",
            "restartApplicationCleanly(",
            "Перезапустить и применить",
            "ColgramConfig.setCloakEnabled(",
        ):
            self.assertIn(sym, sheet, sym)
        for forbidden in ("ColgramAiOrbView", "ColgramAiSheet", "ColgramGlobalOrbController"):
            self.assertNotIn(forbidden, sheet, forbidden)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertGreaterEqual(ap.count("ColgramPreLoginCloakSheet.java"), 2)
        self.assertIn("colgramLastWireDeviceModel", ap)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "ConnectionsManager.colgramReloadDeviceIdentity()",
            "ConnectionsManager.colgramIsDeviceIdentityRestartPending()",
            "ConnectionsManager.colgramGetConfiguredWireModel()",
            "ColgramCloak.getPresetProfiles()",
            "ConnectionsManager.colgramGetLiveWireModel()",
            "ColgramPreLoginCloakSheet.show(",
            "promptRestartForCloakChange(",
            "restartApplicationCleanly(",
            "ColgramSessionHygiene.getSettingsSummary(",
        ):
            self.assertIn(sym, csa, sym)

    def test_workstream_b_cg14_post_buttons_multisurface_locks(self):
        model = _read(CORE / "ColgramPostButtonsModel.java")
        for sym in (
            "isForwardCompatibleButtonType(",
            "hasForwardIncompatibleButtons()",
            "onlyForwardCompatibleButtons()",
            "withoutIconCustomEmojiIds()",
            "stagedMediaPath",
            "hasStagedMedia()",
        ):
            self.assertIn(sym, model, sym)

        payload = _read(CORE / "ColgramBotApiPayload.java")
        for sym in (
            "canPostInChat(",
            "canEditInChat(",
            "messageThreadId > 1L",
            "isCustomEmojiRejectedError(",
            "isChatUnavailableForDirectBotError(",
            "isBotDmNotStartedError(",
            "formatErrorForBot(",
        ):
            self.assertIn(sym, payload, sym)

        client = _read(CORE / "ColgramBotApiClient.java")
        for sym in (
            "performHttpsViaAuthSocksBridge",
            "sendMessageWithGridFallback(",
            "editReplyMarkupWithGridFallback(",
            "sendMediaWithGridFallback(",
            "withoutIconCustomEmojiIds()",
        ):
            self.assertIn(sym, client, sym)
        r1 = client.index("// Rung 1: Local DPI bypass listener")
        r2 = client.index("// Rung 2: Explicit user-selected SOCKS5 proxy")
        r3 = client.index("// Rung 3:", r2)
        self.assertIn("performHttpsViaAuthSocksBridge", client[r1:r2])
        self.assertNotIn("Proxy.Type.SOCKS", client[r1:r2])
        self.assertIn("performHttpsViaAuthSocksBridge", client[r2:r3])
        self.assertNotIn("Proxy.Type.SOCKS", client[r2:r3])

        bridge = _read(TEMPLATES / "ColgramPostButtonsBridge.java")
        for sym in (
            "enum DeliveryMode",
            "BOT_DM_FORWARD",
            "DIRECT_GROUP",
            "TL_messages_getHistory",
            "TL_messages_startBot",
            "TL_messages_forwardMessages",
            "drop_author",
            "discoverAvailableColgramBots",
            "openBotFather",
            "bindDraftPreviewBar",
            "sendStagedBotMediaFromDraft",
            "interceptComposerAttachPhotos",
            "interceptComposerPhotoEntry",
            "interceptComposerMediaSend",
            "colgramClearComposerAfterExternalSend",
            "fetchLatestBotDmMsgIdSync",
            "prevMaxMsgId > 0 && m.id <= prevMaxMsgId",
        ):
            self.assertIn(sym, bridge, sym)
        self.assertNotIn("bestFallbackId", bridge)

        sheet = _read(TEMPLATES / "ColgramPostButtonsSheet.java")
        for sym in (
            "hostFragment.showDialog(",
            "inlineStatusBanner",
            "forwardWarnBanner",
            "discoverAvailableColgramBots",
            "openBotFather",
            "botQuickConnectRow",
            "initialPostText",
            "onlyForwardCompatibleButtons",
        ):
            self.assertIn(sym, sheet, sym)
        self.assertNotIn(
            "if (mode != MODE_GLOBAL_SETUP) {\n            body.addView(buildGridPreviewCard()",
            sheet.replace("\r\n", "\n"),
        )

        pbp = _read(SCRIPTS / "post_buttons_patches.py")
        for sym in (
            "colgramDraftButtonsBar",
            "colgramSendPopupButtonsItem",
            "colgramDeferClearOnExternalSend",
            "colgramHasPendingStagedMedia()",
            "checkUi_TopViewVisibility()",
            "calculateIslandTotalHeight(",
            "onShowSubMenu()",
            "updateBottomOverlay",
            "chatMode == MODE_SAVED",
            "interceptComposerAttachPhotos",
            "interceptComposerPhotoEntry",
            "interceptComposerMediaSend",
            "COLGRAM_BUTTONS",
            "num == 17",
            "openComposerBuilder(colgramChat)",
        ):
            self.assertIn(sym, pbp, sym)
        pbp_body = pbp.split('"""', 2)[-1]
        for forbidden in ("colgramImportHud", "dismissInternal", "ChatAttachAlertPhotoLayout"):
            self.assertNotIn(forbidden, pbp_body)


class Cg15FixLocksTest(unittest.TestCase):
    """Hard regression locks for CG15 cell-tower TCP SYN blackhole failover & 1-tap recovery UI."""

    def test_workstream_a_transport_failover_wss_doh_and_hygiene_locks(self):
        if TG_SRC.is_dir():
            for fname in (
                "ColgramSessionHygiene.java",
                "ColgramDpiBypass.java",
                "ColgramTelegramWsBridge.java",
                "ColgramDohResolver.java",
                "ColgramProxyManager.java",
            ):
                self.assertEqual(
                    (CORE / fname).read_bytes(),
                    (TG_SRC / "colgram-core/src/main/java/org/colgram/core" / fname).read_bytes(),
                    f"colgram-core mirror drift on {fname}",
                )

        sh = _read(CORE / "ColgramSessionHygiene.java")
        for sym in (
            "boolean internalEncryptedL3Allowed",
            "return autoProxyOptIn || internalEncryptedL3Allowed;",
            "public static boolean shouldProbeDirectRecoveryAfterL3Failure(",
            "public static boolean isBotApiHost(String host)",
        ):
            self.assertIn(sym, sh, sym)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "static final long L3_SEARCH_EXHAUSTED_MS = 10_000L;",
            "public static boolean isInternalL3RelayRescueAllowed()",
            "public static boolean isL3SearchExhausted()",
            "static boolean isL3SearchExhaustedAt(long nowMs)",
            "public static boolean probeDirectWssEdgeSync()",
            "private static void recordWssL3RelaySuccess(",
            "private static void handleStrictL3ZeroRelaysProgress()",
            "ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(",
            '"Вышка блокирует Telegram (TCP SYN) · мосты недоступны · включите WARP или VPN"',
            '"Вышка блокирует Telegram (TCP SYN) · включите WARP или VPN"',
        ):
            self.assertIn(sym, dpi, sym)

        wss_rec = _extract_method(dpi, "private static void recordWssL3RelaySuccess(")
        self.assertIn("EgressMode.PINNED_L3_RELAY", wss_rec)
        self.assertIn('"wss-relay:"', wss_rec)

        eligible = _extract_method(dpi, "static boolean isEligibleForL3RelayCascade(String targetHost, int targetPort)")
        self.assertIn("if (ColgramSessionHygiene.isBotApiHost(trimmed)) return false;", eligible)

        probe_direct = _extract_method(dpi, "static boolean probeDirectWssEdgeSync(java.util.List<String> edgeIps, int port, int timeoutMs)")
        self.assertIn("if (ok) {", probe_direct)
        self.assertIn("onDirectLayer1Success();", probe_direct)

        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        for sym in (
            "FRAG_SPOOF_SNI_TLSREC",
            "FRAG_NO_SNI_TLSREC",
            "selectConnectedSocketFragMode(",
            "PREWARM_MAX_PER_BUCKET = 1;",
            "PREWARM_TTL_MS = 75_000L;",
            "PREWARM_REFRESH_MS = 60_000L;",
        ):
            self.assertIn(sym, ws, sym)
        fb = _extract_method(ws, "static int[] fallbackFragModes(int primary, boolean canNative)")
        self.assertLess(fb.index("FRAG_SPOOF_SNI_TLSREC"), fb.index("FRAG_NATIVE_MULTI_SPLIT_TLSREC"))
        self.assertLess(fb.index("FRAG_NO_SNI_TLSREC"), fb.index("FRAG_NATIVE_MULTI_SPLIT_TLSREC"))
        dial_deleg = _extract_method(ws, "private static WsSession dialFreshInternal(")
        self.assertIn("return dialFreshInternal(normDc, media, protector, fdProtector, deadlineMs, forPrewarm, softProtectFallback, null);", dial_deleg)
        dial_fresh = _extract_method(
            ws,
            "private static WsSession dialFreshInternal(int normDc, boolean media,\n"
            "                                               ColgramDohResolver.SocketProtector protector,\n"
            "                                               ColgramNativeDesync.FdProtector fdProtector,\n"
            "                                               long deadlineMs, boolean forPrewarm,\n"
            "                                               boolean softProtectFallback,\n"
            "                                               AtomicBoolean cancelled)",
        )
        self.assertIn("raceHandshakeModes(", dial_fresh)
        self.assertIn("FRAG_SPOOF_SNI_TLSREC", dial_fresh)

        doh = _read(CORE / "ColgramDohResolver.java")
        ru_wave = _extract_method(doh, "static List<Endpoint> extractStrictL3RuWave(List<Endpoint> remaining)")
        for sym in ('"141.133.184.24:443"', "EMERGENCY_RU_DOT.key()", "EMERGENCY_RU_DOT_SECONDARY.key()"):
            self.assertIn(sym, ru_wave, sym)
        self.assertIn("extractStrictL3RuWave(", doh)
        self.assertIn("ColgramDpiBypass.isStrictL3WhitelistDetected() && !ColgramConfig.isMaxAnonymityEnabled()", doh)

    def test_workstream_b_proxy_manager_l3_rescue_watchdog_and_protocol_locks(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        if TG_SRC.is_dir():
            tg_pm = _read(TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java")
            self.assertEqual(
                (CORE / "ColgramProxyManager.java").read_bytes(),
                (TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java").read_bytes(),
                "ColgramProxyManager.java mirror drift",
            )
            self.assertIn("probeRelayProtocol(", tg_pm)

        rescue_needed = _extract_method(pm, "private static boolean isL3RelayRescueWorkNeeded()")
        for sym in (
            "ColgramDpiBypass.isStrictL3WhitelistDetected()",
            "ColgramDpiBypass.isInternalL3RelayRescueAllowed()",
            "getReachableRelays().size() < 2",
        ):
            self.assertIn(sym, rescue_needed)

        bg_needed = _extract_method(pm, "private static boolean backgroundRelayOrProxyWorkNeeded(boolean manual)")
        self.assertIn("isL3RelayRescueWorkNeeded()", bg_needed)
        cat_allowed = _extract_method(pm, "private static boolean catalogChecksAllowed()")
        self.assertIn("isL3RelayRescueWorkNeeded()", cat_allowed)
        fetch_all = _extract_method(pm, "private static void fetchAndVerifyAllSources(boolean foreground)")
        self.assertIn("isL3RelayRescueWorkNeeded()", fetch_all)

        auto_conn = _extract_method(pm, "private static void autoConnectIfBlocked()")
        self.assertIn("if (!ColgramConfig.isAutoProxyEnabled()) return;", auto_conn)
        guest_probe = _extract_method(pm, "private static boolean startBackgroundGuestProbe(")
        self.assertIn("ColgramConfig.isAutoProxyEnabled()", guest_probe)

        relay_http = pm.split("private static final String[] RELAY_SOURCES_HTTP = {", 1)[1].split("};", 1)[0]
        self.assertIn("https://fastly.jsdelivr.net/", relay_http)
        self.assertIn("https://gcore.jsdelivr.net/", relay_http)

        proto_probe = _extract_method(pm, "static int probeRelayProtocol(ColgramProxyChain.Relay relay, int timeoutMs)")
        for sym in (
            "ColgramDpiBypass.activeSystemDpiVpn()",
            "new byte[]{5, 1, 0}",
            "ver != 5 || method != 0",
            "ColgramSocks5Codec.writeHttpConnectSegmented(",
            '"kws2.web.telegram.org"',
            "readHttpConnect2xxResponse(",
        ):
            self.assertIn(sym, proto_probe, sym)

        self.assertIn("probeRelayProtocol(", _extract_method(pm, "private static void harvestRelays()"))
        self.assertIn("probeRelayProtocol(", _extract_method(pm, "private static void fastProbeCachedRelaysForL3()"))

        stall_helper = _extract_method(pm, "private static void refreshBypassAfterLocalStall()")
        self.assertIn("ColgramDpiBypass.probeDirectWssEdgeSync()", stall_helper)
        self.assertIn("triggerImmediateL3RelayRefresh()", stall_helper)
        l3_branch = stall_helper.split("if (ColgramDpiBypass.isStrictL3WhitelistDetected())", 1)[1].split("} else {", 1)[0]
        self.assertNotIn("resetL3WhitelistCache()", l3_branch)

        watchdog = _extract_method(pm, "private static void connectionWatchdogTick()")
        self.assertIn("refreshBypassAfterLocalStall()", watchdog)
        self.assertIn('requestFreshDcAddresses("local base stalled")', watchdog)

        recheck = _extract_method(pm, "public static void recheckBypassListener()")
        for sym in (
            "ColgramDpiBypass.probeStrictL3WhitelistStatus()",
            "ColgramDpiBypass.isInternalL3RelayRescueAllowed()",
            "getReachableRelays().isEmpty()",
            "lastL3RelayRefreshAt = 0L;",
            "triggerImmediateL3RelayRefresh();",
        ):
            self.assertIn(sym, recheck, sym)

    def test_workstream_b_settings_and_proxylist_recovery_ui_locks(self):
        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        click = csa.split("listView.setOnItemClickListener((view, position) -> {", 1)[1].split("return fragmentView;", 1)[0]
        auto_block = click.split("} else if (position == autoProxyRow) {", 1)[1].split("} else if (position == dcRemapRow)", 1)[0]
        self.assertIn("ColgramProxyManager.triggerImmediateL3RelayRefresh();", auto_block)
        self.assertIn("ColgramProxyManager.checkPoolNow(false);", auto_block)

        dpi_block = click.split("} else if (position == dpiBypassRow) {", 1)[1].split("} else if (position == sandboxFilesRow)", 1)[0]
        self.assertIn("ColgramProxyManager.recheckBypassListener();", dpi_block)
        self.assertIn("ColgramDpiBypass.isL3SearchExhausted()", dpi_block)
        self.assertIn("showStrictL3RecoverySheet();", dpi_block)

        sheet = _extract_method(csa, "private void showStrictL3RecoverySheet()")
        for sym in (
            "ColgramUiKit.showInfoSheet(",
            '"Включить Cloudflare WARP"',
            "this::openCloudflareWarp",
            '"Выбрать рабочий прокси"',
            "this::showPublicProxyNodes",
        ):
            self.assertIn(sym, sheet, sym)

        bgp = _read(SCRIPTS / "bypass_bg_patches.py")
        for sym in (
            "private void colgramShowStrictL3RecoverySheet()",
            "ColgramDpiBypass.isL3SearchExhausted()",
            "ColgramMenuChrome.COLOR_CRIMSON",
            "ColgramMenuChrome.COLOR_AMBER",
            '"L3 · WARP/VPN"',
            '"L3 · ПОИСК"',
            "ColgramProxyManager.recheckBypassListener();",
            "this::startWarpFromProxyScreen",
            "selectPublicProxy(getContext())",
            "colgramShowStrictL3RecoverySheet();",
        ):
            self.assertIn(sym, bgp, sym)


class Cg16FixLocksTest(unittest.TestCase):
    """CG16 permanent locks: fast L3 bypass (<3-6s cold), real CONNECT probing, and ProxyList/TextCheckCell polish."""

    def test_fast_l3_bypass_and_buffer_locks(self):
        tg_core = TG_SRC / "colgram-core/src/main/java/org/colgram/core"
        dpi = _read(CORE / "ColgramDpiBypass.java")
        tg_dpi = _read(tg_core / "ColgramDpiBypass.java")
        self.assertEqual(dpi, tg_dpi)
        for sym in (
            "L3_CELLULAR_SYN_PROBE_TIMEOUT_MS = 1800",
            "notifyL3RelayReady()",
            "awaitL3RelayReady(L3_ZERO_RELAY_AWAIT_MS)",
            "strictL3ShortCircuited",
            "rememberProvenL3Relay(relay);",
            "else if (!telegramTarget)",
            "TCP_IO_BUFFER_BYTES = 262_144",
            "HIGH_SPEED_TCP_IO_BUFFER_BYTES = 524_288",
            "setReceiveBufferSize(HIGH_SPEED_TCP_IO_BUFFER_BYTES)",
            "setSendBufferSize(HIGH_SPEED_TCP_IO_BUFFER_BYTES)",
            "L3_SEARCH_EXHAUSTED_MS = 10_000L",
            "STREAM_COPY_BUFFER_BYTES = 32768",
        ):
            self.assertIn(sym, dpi, sym)
        self.assertNotIn("SOCKET_BUFFER_BYTES", dpi)

        pm = _read(CORE / "ColgramProxyManager.java")
        tg_pm = _read(tg_core / "ColgramProxyManager.java")
        self.assertEqual(pm, tg_pm)
        for sym in (
            "l3FeedFetchers",
            "l3RelayProbers",
            "rememberProvenL3Relay(",
            "onL3RelayVerifiedLive(",
            "httpGetL3Fast(",
            "l3RelayRefreshCooldownMs()",
            "tgnetSoftResume(\"l3-first-relay-ready\")",
            "ColgramSocks5Codec.requestDomainConnectAfterAuth(",
        ):
            self.assertIn(sym, pm, sym)

        wss = _read(CORE / "ColgramTelegramWsBridge.java")
        self.assertIn("wrapBufferedOutput(", wss)
        self.assertIn("WS_STREAM_BUFFER_BYTES = 65_536", wss)

    def test_proxylist_and_ui_chrome_locks(self):
        tg_ui = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui"
        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        self.assertIn("applyCheckIcon(cell, iconColor, iconRes, true);", chrome)
        self.assertIn("setPadding(dp(12), dp(10), dp(12), dp(8));", chrome)

        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        self.assertIn("setPadding(dp(12), dp(6), dp(12), dp(8));", uikit)

        pl = _read(tg_ui / "ProxyListActivity.java")
        for sym in (
            "colgramSubscriptionShadowRow",
            "colgramUseProxySubtitle()",
            "colgramSeedLastRouteState()",
            "useProxyShadowRow = -1;",
            "return -27;",
            "cell.updateStatus();",
            "view.setTag(RecyclerListView.TAG_NOT_SECTION);",
            "LiveTelemetryCardView) ch).bindTheme()",
        ):
            self.assertIn(sym, pl, sym)
        self.assertNotIn("FLAG_CELLBACKGROUNDCOLOR", pl)

        tcc = _read(tg_ui / "Cells" / "TextCheckCell.java")
        self.assertIn("// colgram-textcheck-dynamic-layout-v2", tcc)
        self.assertIn("boolean colgramHasValue = !TextUtils.isEmpty(valueTextView.getText());", tcc)
        self.assertIn("AndroidUtilities.dp(64)", tcc)
        self.assertIn("AndroidUtilities.dp(padding)", tcc)


class Cg17FixLocksTest(unittest.TestCase):
    """CG17 permanent locks: Paperclip 'Кнопки' attach tab, lossless rich-text EditTextCaption, EmojiView drawer, and progressive custom_emoji fallback."""

    def test_bot_api_payload_and_progressive_fallback_locks(self):
        payload = _read(CORE / "ColgramBotApiPayload.java")
        for pure_forbidden in ("import org.json.", "import android.", "java.util.Base64"):
            self.assertNotIn(pure_forbidden, payload, pure_forbidden)
        for sym in (
            "hasCustomEmojiEntities(",
            "withoutCustomEmojiEntities(",
            "isButtonIconSpecificEmojiError(",
            "isCustomEmojiRejectedError(",
            '"expandable_blockquote"',
        ):
            self.assertIn(sym, payload, sym)
        map_err = _extract_method(
            payload,
            "                                      int retryAfterSec, boolean notModified,\n"
            "                                      String botHandle, boolean ru) {",
        )
        self.assertLess(
            map_err.index("isCustomEmojiDesc(lower)"),
            map_err.index('lower.contains("not enough rights")'),
            "custom emoji error mapping must take precedence over generic not enough rights",
        )

        client = _read(CORE / "ColgramBotApiClient.java")
        for sym in (
            "executeWithProgressiveCustomEmojiFallback(",
            "hasCustomEmojiEntities(",
            "withoutCustomEmojiEntities(",
            "isButtonIconSpecificEmojiError(",
            "withoutIconCustomEmojiIds()",
        ):
            self.assertIn(sym, client, sym)
        self.assertFalse(
            any("ColgramHttp" in ln and not ln.lstrip().startswith(("*", "//")) for ln in client.splitlines()),
            "ColgramBotApiClient must never call ColgramHttp",
        )

        if TG_SRC.is_dir():
            tg_core = TG_SRC / "colgram-core/src/main/java/org/colgram/core"
            for fname in ("ColgramBotApiPayload.java", "ColgramBotApiClient.java", "ColgramPostButtonsModel.java"):
                self.assertEqual(
                    (CORE / fname).read_bytes(),
                    (tg_core / fname).read_bytes(),
                    f"colgram-core mirror drift on {fname}",
                )

    def test_rich_bridge_and_sheet_locks(self):
        bridge = _read(TEMPLATES / "ColgramPostButtonsBridge.java")
        for sym in (
            "getAttachTabLabel()",
            "openComposerBuilder(ChatActivity chat)",
            "class ExtractedRichText",
            "extractRichTextAndEntities(int currentAccount, CharSequence rawText)",
            "QuoteSpan.stripNewlineHacks(",
            "new SpannableStringBuilder(",
            "sanitizeTlEntities(",
            "toEntitySpecs(currentAccount, sanitizedTl, finalText.length())",
            "getEditField().getTextToUse()",
            "missingBotTokenNotice(",
            "formatCustomEmojiStrippedSuffix(",
        ):
            self.assertIn(sym, bridge, sym)
        self.assertNotIn("getEditField().getText()", bridge)
        for koliti_sym in ("ColgramAi", "ColgramKoliti", "ColgramNativeLlama"):
            self.assertNotIn(koliti_sym, bridge, koliti_sym)

        sheet = _read(TEMPLATES / "ColgramPostButtonsSheet.java")
        for sym in (
            "new EditTextCaption(activity, resourcesProvider)",
            "setAllowTextEntitiesIntersection(true)",
            "ChatActivity.fillActionModeMenu(",
            "CharSequence initialPostText;",
            "AnimatedEmojiSpan.cloneSpans(",
            "QuoteSpan.normalizeQuotes(",
            "MediaDataController.stringsEqual(",
            "richTextDiffers(",
            "new EmojiView(",
            "allowEmojisForNonPremium(true)",
            "forceHideSettingsButton()",
            "EMOJI_TARGET_POST_TEXT",
            "EMOJI_TARGET_BUTTON_ICON",
            "SwapAnimatedEmojiDrawable",
            "scrollEmojisToAnimated",
            "public void onBackPressed()",
            "closeEmojiDrawer()",
            "detachEmojiViewObservers(",
            "NotificationCenter.stickersDidLoad",
            "NotificationCenter.recentDocumentsDidLoad",
            "NotificationCenter.groupStickersDidLoad",
            "emojiView.onDestroy()",
            "hideActionMode()",
            "closeCreationLinkDialog(true)",
            "recycleEmojis()",
            "ColgramBuildFlags.KOLITI_ENABLED",
            "ColgramGlobalOrbController",
        ):
            self.assertIn(sym, sheet, sym)
        for koliti_sym in ("ColgramAiActivity", "ColgramAiSheet", "ColgramAiOrbView", "ColgramAiEngine", "ColgramKoliti"):
            self.assertNotIn(koliti_sym, sheet, koliti_sym)

        if TG_SRC.is_dir():
            tg_ui = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui"
            for fname in ("ColgramPostButtonsBridge.java", "ColgramPostButtonsSheet.java"):
                self.assertEqual(
                    (TEMPLATES / fname).read_bytes(),
                    (tg_ui / fname).read_bytes(),
                    f"template mirror drift on {fname}",
                )

    def test_attach_tab_and_composer_cleanup_locks(self):
        pbp = _read(SCRIPTS / "post_buttons_patches.py")
        cg17_h7 = pbp.split("cg17_h7 = (", 1)[1].split("    _upgrade_any(", 1)[0]
        self.assertNotIn("colgramPostButtonsButton", cg17_h7)
        self.assertIn("colgramDraftButtonsBar", cg17_h7)
        self.assertIn("colgramPostButtonsBadge", cg17_h7)
        self.assertIn("// colgram-post-buttons-premium-emoji-bypass", pbp)
        self.assertIn("COLGRAM_BUTTONS(TabAnimationType.STATIC, R.drawable.msg_customize),", pbp)
        self.assertIn("num == 17", pbp)
        self.assertIn("openComposerBuilder(colgramChat)", pbp)
        self.assertIn("getAttachTabLabel()", pbp)

        if TG_SRC.is_dir():
            gtv = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Components/glass/GlassTabView.java")
            self.assertIn("COLGRAM_BUTTONS(TabAnimationType.STATIC, R.drawable.msg_customize),", gtv)

            caa = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java")
            for sym in (
                "colgramPostButtonsButton",
                "num == 17",
                "ColgramPostButtonsBridge.getAttachTabLabel()",
                "ColgramPostButtonsBridge.openComposerBuilder(colgramChat)",
                "colgramImportHud.dismiss();",
                "org.colgram.core.ColgramFileImport.cancelActiveImport();",
            ):
                self.assertIn(sym, caa, sym)

            enter = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java")
            self.assertNotIn("colgramPostButtonsButton", enter)
            self.assertNotIn("// colgram-post-buttons-field-right", enter)
            self.assertIn("// colgram-post-buttons-premium-emoji-bypass", enter)
            self.assertIn("colgramDraftButtonsBar", enter)
            self.assertIn("colgramPostButtonsBadge", enter)

            ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            self.assertIn("QuoteSpan.stripNewlineHacks", ca)
            self.assertIn("AndroidUtilities.getTrimmedString", ca)


class Cg18FixLocksTest(unittest.TestCase):
    """Hard regression locks for CG18 Workstreams A (Local Stability), B (System VPN), and C (Signup/SMS/3DS)."""

    def test_workstream_a_local_stability_and_system_dpi_locks(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        tick = _extract_method(pm, "private static void connectionWatchdogTick()")
        self.assertIn("boolean sysVpn = hasSystemVpn(ctx);", tick)
        self.assertIn("if (sysVpn || state < 0", tick)
        self.assertIn("if (liveForState)", tick)
        self.assertLess(tick.index("if (liveForState)"), tick.index("reapStaleSessions(45_000L, 0L)"))
        self.assertNotIn("reapStaleSessions(12_000L", tick)
        sched = _extract_method(pm, "private static void ensureLocalWatchSchedulerRunning()")
        self.assertIn("if (!isAnyAccountTelegramConnected())", sched)
        self.assertIn("ColgramDpiBypass.reapStaleSessions(45_000L, 0L);", sched)
        stall = _extract_method(pm, "private static void refreshBypassAfterLocalStall()")
        self.assertIn("reapStaleSessions(25_000L, 120_000L);", stall)
        ncb = pm.split("private static final class NetworkCallbackBridge", 1)[1].split("private static boolean isOwnSystemDpiVpn", 1)[0]
        self.assertIn("boolean meteredHotspot = isMeteredWifiHotspot(caps);", ncb)
        self.assertNotIn("!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)", ncb)
        self.assertIn("lastCapTransportMask", ncb)
        own_vpn = _extract_method(pm, "private static boolean isOwnSystemDpiVpn(")
        self.assertIn("systemDpiStatus(", own_vpn)
        self.assertIn("triggerEmergencyWarpProbeIfAvailable(", pm)
        self.assertIn("selectUserProxyForEpoch(", pm)
        self.assertIn("stopSystemDpi(", pm)

        fg = _read(CORE / "ColgramForegroundService.java")
        doze = _extract_method(fg, "static void handleDozeKeepalivePulse(")
        self.assertIn("isAnyAccountTelegramConnected()", doze)
        self.assertIn("boolean disconnected = !tgConnectedNow;", doze)
        self.assertIn("ColgramDpiBypass.reapStaleSessions(30_000L, 0L);", doze)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "L3_PIN_MONITOR",
            "compareRelaysByStability",
            "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "SYSTEM_WIDE_SESSIONS",
            "MAX_SYSTEM_WIDE_SESSIONS = 384",
            "systemWideWorkerPool",
            "ipToSniHint",
            "isDualStackActive(",
        ):
            self.assertIn(sym, dpi, sym)
        clear_cd = _extract_method(dpi, "public static void clearTransientCooldowns()")
        self.assertNotIn("l3RelayPenaltyUntil.clear()", clear_cd)

        wss = _read(CORE / "ColgramTelegramWsBridge.java")
        self.assertIn("applyAdaptiveWsKeepalive(", wss)
        self.assertIn("PREWARM_TTL_MS = 75_000L;", wss)
        self.assertIn("CELLULAR_PREWARM_TTL_MS = 90_000L;", wss)

        pc = _read(CORE / "ColgramProxyChain.java")
        for sym in ("compareRelaysByStability", "successfulSessions", "dropCount", "activeSystemDpiVpn()"):
            self.assertIn(sym, pc, sym)

        bbp = _read(SCRIPTS / "bypass_bg_patches.py")
        al_repl = bbp.split('"""                        networkCallback = new ConnectivityManager.NetworkCallback() {', 3)[3]
        self.assertNotIn("NET_CAPABILITY_NOT_METERED", al_repl.split("private int colgramCapsMask", 1)[1].split("return mask;", 1)[0])
        self.assertIn("Build.VERSION.SDK_INT < Build.VERSION_CODES.N", bbp)
        if TG_SRC.is_dir():
            al = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java")
            al_mask = _extract_method(al, "private int colgramCapsMask(")
            self.assertNotIn("NET_CAPABILITY_NOT_METERED", al_mask)
            self.assertIn("Build.VERSION.SDK_INT < Build.VERSION_CODES.N", al)

    def test_workstream_b_sysvpn_and_socket_protection_locks(self):
        sb_dir = ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox"
        vpn = _read(sb_dir / "ColgramVpnService.java")
        for sym in ("setMetered(", "setUnderlyingNetworks(", "vpnExecutor", "stopOwnedGeneration(", "releaseResources()"):
            self.assertIn(sym, vpn, sym)
        self.assertNotIn("setMetered(false)", vpn)

        pif = _read(sb_dir / "ColgramPlatformInterface.java")
        for sym in ("trackedNetworks", "500L", "PhysicalNetworkListener", "currentPhysicalNetwork(", "TRANSPORT_WIFI"):
            self.assertIn(sym, pif, sym)
        self.assertNotIn('type.startsWith("/0.0.0.0")', pif)

        pb = _read(CORE / "ColgramProfileBuilder.java")
        for sym in ("systemDpiRouteExcludeCidrs(", "route_exclude_address", "10.0.0.0/8", "192.168.0.0/16"):
            self.assertIn(sym, pb, sym)

        cst = _read(CORE / "ColgramCallSocksTunnel.java")
        self.assertIn("public static boolean isSystemDpiStartingOrRunning(Context context)", cst)

        udp = _read(CORE / "ColgramCallUdpRelay.java")
        for sym in ("UDP_EXECUTOR", "HOST_DNS_CACHE", "vpn.protect(upstream)"):
            self.assertIn(sym, udp, sym)

        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        for sym in ("tryReplyFast(", "isEffectiveIpv4Only(", "setIpv4Only("):
            self.assertIn(sym, dns, sym)

        doh = _read(CORE / "ColgramDohResolver.java")
        for sym in ("resolveUdpProtector(", "activeSystemDpiVpn() != null", "openProtectedHttpConnection(", "createProtectedConnectProxy("):
            self.assertIn(sym, doh, sym)

        for fname in (
            "ColgramLocalTcpFront.java",
            "ColgramHttp.java",
            "ColgramPinnedConnection.java",
            "ColgramBotApiClient.java",
            "ColgramDcRemap.java",
            "ColgramUdpTunnel.java",
            "SocksUdpRelay.java",
            "ColgramEndpoints.java",
        ):
            self.assertIn("activeSystemDpiVpn()", _read(CORE / fname), fname)

        for tname in ("ColgramSettingsActivity.java", "ColgramSubscriptionControls.java"):
            self.assertIn("stopSystemDpi(", _read(TEMPLATES / tname), tname)

    def test_workstream_c_signup_hardening_and_3ds_locks(self):
        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("from signup_hardening_patches import apply as inject_signup_hardening_patches", ap)
        self.assertGreaterEqual(ap.count("ColgramLoginPayHelper.java"), 2)

        shp = _read(SCRIPTS / "signup_hardening_patches.py")
        for sym in (
            "def apply(",
            "settings.allow_missed_call = AndroidUtilities.isSimAvailable();",
            "settings.allow_app_hash = false;",
            "TLRPC.auth_SentCode nextCodeAuth;",
            "response instanceof TLRPC.auth_SentCode",
            "public boolean needBackButton()",
            "support_email_address",
            "SMSFeeTitle",
            "ColgramLoginPayHelper.createPayEscapeHatchCard(",
            "ColgramLoginPayHelper.createPhoneEgressBanner(",
            "ColgramLoginPayHelper.onGoogleSignInApiException(",
            "ColgramBrowserRoutes.allowPaymentThirdPartyCookies(webView);",
        ):
            self.assertIn(sym, shp, sym)

        lph = _read(TEMPLATES / "ColgramLoginPayHelper.java")
        self.assertNotIn("Toast.makeText", lph)
        self.assertNotIn("koliti", lph.lower())
        self.assertNotIn("colgramai", lph.lower())
        for sym in (
            "Войти по QR-коду",
            "Новый аккаунт без подписки",
            "Сменить маршрут / выкл. прокси",
            "Временно отключить Cloak",
            "createPhoneEgressBanner(",
            "onGoogleSignInApiException(",
        ):
            self.assertIn(sym, lph, sym)

        cbr = _read(TEMPLATES / "ColgramBrowserRoutes.java")
        self.assertIn("public static void allowPaymentThirdPartyCookies(WebView webView)", cbr)
        self.assertIn("ColgramConfig.isMaxAnonymityEnabled()", _extract_method(cbr, "public static void allowPaymentThirdPartyCookies("))

        if TG_SRC.is_dir():
            la = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java")
            for sym in (
                "settings.allow_missed_call = AndroidUtilities.isSimAvailable();",
                "settings.allow_app_hash = false;",
                "ColgramLoginPayHelper.createPayEscapeHatchCard(",
                "ColgramLoginPayHelper.createPhoneEgressBanner(",
                "ColgramLoginPayHelper.onGoogleSignInApiException(",
            ):
                self.assertIn(sym, la, sym)
            self.assertNotIn("private TLRPC.TL_auth_sentCode nextCodeAuth;", la)
            sent_code_casts = la.count("(TLRPC.TL_auth_sentCode) response")
            if sent_code_casts:
                self.assertEqual(1, sent_code_casts)
                self.assertIn(
                    "if (response instanceof TLRPC.TL_auth_sentCode) {\n"
                    "                        nextCodeAuth = (TLRPC.TL_auth_sentCode) response;",
                    la.replace("\r\n", "\n"),
                )
                self.assertIn("} else if (response instanceof TLRPC.TL_auth_sentCodePaymentRequired) {", la)
            self.assertIn("nextCodeAuth = (TLRPC.auth_SentCode) response;", la)
            self.assertNotIn("support_email_email", la)

            pfa = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/PaymentFormActivity.java")
            self.assertEqual(2, pfa.count("ColgramBrowserRoutes.applyToWebView(webView);"))
            self.assertEqual(2, pfa.count("ColgramBrowserRoutes.allowPaymentThirdPartyCookies(webView);"))

            ru = _read(TG_SRC / "TMessagesProj/src/main/res/values-ru/strings.xml")
            self.assertIn('name="SMSFeeTitle"', ru)
            self.assertIn('name="SMSFeeContact"', ru)


class Cg19FixLocksTest(unittest.TestCase):
    """Hard regression locks for CG19 Workstreams A (Handoff/Battery), B (Singular Storage), C (UI/Anti-Slop), and D (CI/Build Speed)."""

    def test_workstream_a_cg19_handoff_and_battery_locks(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "lastConfirmedTransport",
            "lastConfirmedIface",
            "onTransportSwitch(",
            "closeAllSystemWideSessions(",
            "onScreenTurnedOff(",
            "onAppBackgrounded(",
            "onVpnPhysicalNetworkChanged(",
        ):
            self.assertIn(sym, pm, sym)

        on_lost = _extract_method(pm, "public void onLost(Network network) {")
        self.assertNotIn("setCellularNetwork", on_lost)
        self.assertNotIn('lastConfirmedIface = ""', on_lost)
        self.assertIn("closeAllActiveSessions();", on_lost)
        self.assertIn("closeAllSystemWideSessions();", on_lost)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "onTransportSwitch(",
            "retuneLiveSocketsKeepalive(",
            "onClientTx(long",
            "txBytesSinceReply",
            "flushSystemDpiDnsCache(",
            "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "ECO_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
        ):
            self.assertIn(sym, dpi, sym)

        vpn = _read(ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java")
        self.assertIn("onVpnPhysicalNetworkChanged", vpn)
        self.assertIn("PhysicalNetworkListener", vpn)

        for fname in ("ColgramLocalDnsProxy.java", "ColgramDohResolver.java", "ColgramCallUdpRelay.java"):
            self.assertIn("onNetworkChanged(", _read(CORE / fname), fname)

        bbp = _read(SCRIPTS / "bypass_bg_patches.py")
        self.assertIn("ACTION_SCREEN_OFF", bbp)
        self.assertIn("onScreenTurnedOff(", bbp)

        if TG_SRC.is_dir():
            tg_pm = TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java"
            self.assertEqual((CORE / "ColgramProxyManager.java").read_bytes(), tg_pm.read_bytes())

    def test_workstream_b_cg19_singular_storage_locks(self):
        sc = _read(CORE / "ColgramShieldConfig.java")
        self.assertIn("DEFAULT_STORAGE_HARD_CAP_MB = 1536;", sc)

        cfg = _read(CORE / "ColgramConfig.java")
        self.assertIn("colgram_singular_storage_v5_migrated", cfg)

        ce = _read(CORE / "ColgramStorageCapEnforcer.java")
        for sym in (
            "class DiskBreakdown",
            "computeDiskBreakdown(",
            "runSingularVacuumNow(",
            "formatSingularSettingsSubtitle(",
            "isSingularInfiniteModeEnabled(",
            "setSingularInfiniteModeEnabled(",
        ):
            self.assertIn(sym, ce, sym)

        files_act = _read(TEMPLATES / "ColgramFilesActivity.java")
        self.assertIn("setupTelegramSectionsList(", files_act)
        self.assertIn("runSingularVacuumNow(", files_act)

        bridge = _read(CORE / "ColgramUiBridge.java")
        bg_fn = _extract_method(bridge, "public void onActivityPaused(Activity activity)")
        self.assertIn("ColgramStorageCapEnforcer.onAppBackgrounded(activity);", bg_fn)

    def test_workstream_c_cg19_ui_polish_and_antislop_locks(self):
        upp_path = SCRIPTS / "ui_polish_patches.py"
        self.assertTrue(upp_path.is_file())
        upp = _read(upp_path)
        for sym in ("def apply(", "PhoneNumberConfirmView", "colgramCyberOverride"):
            self.assertIn(sym, upp, sym)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("from ui_polish_patches import apply as inject_ui_polish_patches", ap)
        self.assertIn("inject_ui_polish_patches(", ap)

        for removed in ("ColgramEasterEggs.java", "ColgramColaSlideView.java", "ColgramConfettiView.java"):
            self.assertFalse((TEMPLATES / removed).exists(), f"{removed} must not exist in templates")
            if TG_SRC.is_dir():
                self.assertFalse(
                    (TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui" / removed).exists(),
                    f"{removed} must not exist in Telegram-Src",
                )

        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        self.assertIn("setupTelegramSectionsList(", chrome)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "ColgramStorageCapEnforcer.formatSingularSettingsSubtitle",
            "ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled",
            "ColgramStorageCapEnforcer.setSingularInfiniteModeEnabled",
        ):
            self.assertIn(sym, csa, sym)

    def test_workstream_d_cg19_parallel_ci_and_speed_locks(self):
        wf = _read(ROOT / ".github/workflows/build-colgram.yml")
        for job in ("host-verify:", "build-main:", "build-koliti:", "publish-release:"):
            self.assertIn(job, wf, job)
        self.assertGreaterEqual(wf.count("needs: host-verify"), 2)
        self.assertIn("needs: [host-verify, build-main, build-koliti]", wf)
        self.assertIn("compression-level: 0", wf)
        self.assertNotIn("github.event_name == 'schedule'", wf)

        su_path = SCRIPTS / "sync_utils.py"
        self.assertTrue(su_path.is_file())
        su = _read(su_path)
        for fn in ("def sync_file_if_changed(", "def write_text_if_changed(", "def sync_tree_if_changed(", "def file_sha256("):
            self.assertIn(fn, su, fn)

        for script_name in ("apply-patches.py", "koliti_split_patches.py", "guest_proxy_patches.py"):
            self.assertIn("sync_utils", _read(SCRIPTS / script_name), script_name)

        self.assertIn("ndk.debugSymbolLevel = 'NONE'", _read(SCRIPTS / "koliti_split_patches.py"))
        self.assertIn("ndk.debugSymbolLevel = 'NONE'", _read(SCRIPTS / "apply-patches.py"))


class Cg20FixLocksTest(unittest.TestCase):
    """Permanent regression locks across all 4 CG20 workstreams (append-only)."""

    def test_workstream_a_cg20_bypass_proxy_and_vpn_transition_locks(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "enum Reachability { UNKNOWN, DIRECT, VIA_LOCAL_BYPASS, DEAD }",
            "private static String httpGet(",
            "private static String httpGetL3Fast(",
            "lastThirdPartyVpnActive",
            "ColgramLocalTcpFront",
            "VIA_LOCAL_BYPASS",
        ):
            self.assertIn(sym, pm, sym)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "PROXY_HOP_BYPASS_METHOD",
            "clearStaleL3WhitelistIfRecovered()",
            "invalidateOverlayVpnCache()",
            "isEligibleForL3RelayCascade(String targetHost, int targetPort, boolean isProxyHop)",
        ):
            self.assertIn(sym, dpi, sym)

        ltf = _read(CORE / "ColgramLocalTcpFront.java")
        self.assertIn("boolean viaLocalBypass", ltf)

        vpn_path = ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"
        vpn = _read(vpn_path)
        on_revoke = _extract_method(vpn, "public void onRevoke()")
        self.assertIn("setActiveSystemDpiVpn", on_revoke)

    def test_workstream_b_cg20_storage_zerocopy_ota_and_upstream_locks(self):
        cpp = _read(ROOT / "vendor/colgram-llama/cpp/colgram_llama_jni.cpp")
        eng_cpp = _read(ROOT / "vendor/colgram-llama/cpp/nexus/nexus_engine.cpp")
        for sym in (
            "Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd",
            "load_from_fd(",
        ):
            self.assertIn(sym, cpp, sym)
        self.assertIn("::mmap(", eng_cpp)

        nl = _read(CORE / "ColgramNativeLlama.java")
        self.assertIn("nativeInitFromFd(", nl)

        self.assertTrue((SCRIPTS / "align_gguf_apk.py").is_file())
        self.assertIn("scripts/align_gguf_apk.py", _read(ROOT / ".github/workflows/build-colgram.yml"))
        self.assertIn("align_gguf_apk.py", _read(SCRIPTS / "build-apk.ps1"))

        voice = _read(CORE / "ColgramKolitiVoice.java")
        self.assertIn(".newInstance(am, cfg)", voice)
        self.assertIn("com.k2fsa.sherpa.onnx.OfflineTts", voice)
        self.assertIn("com.k2fsa.sherpa.onnx.OnlineRecognizer", voice)

        pinned = _read(CORE / "ColgramPinnedConnection.java")
        self.assertIn("copy.setInstanceFollowRedirects(false);", pinned)

        http = _read(CORE / "ColgramHttp.java")
        self.assertIn("openConnectedBinaryStream(", http)

        updater = _read(CORE / "ColgramUpdater.java")
        self.assertIn("public static boolean isDownloadActive()", updater)
        self.assertIn("public static boolean resumePendingInstallIfAllowed(", updater)

        up_patches = _read(SCRIPTS / "updater_patches.py")
        self.assertIn("def apply(", up_patches)
        self.assertTrue((ROOT / ".github/workflows/upstream-check.yml").is_file())

    def test_workstream_c_cg20_qr_auth_and_gmail_sms_locks(self):
        qr_pol = _read(CORE / "ColgramQrAuthPolicy.java")
        self.assertIn("computeNextRefreshDelayMs(", qr_pol)

        qr_sheet = _read(TEMPLATES / "ColgramQRLoginBottomSheet.java")
        for sym in (
            "computeNextRefreshDelayMs(",
            "except_ids",
            "migrate.dc_id",
            "cancelRefresh()",
            "Utilities.stageQueue",
            '"Обновить QR"',
        ):
            self.assertIn(sym, qr_sheet, sym)

        qr_patches = _read(SCRIPTS / "qr_login_patches.py")
        for sym in ("TL_updateShort", "TL_updates", "TL_updatesCombined"):
            self.assertIn(sym, qr_patches, sym)

        pay_helper = _read(TEMPLATES / "ColgramLoginPayHelper.java")
        self.assertIn("public static boolean isOfficialGoogleSignInSupported()", pay_helper)
        self.assertIn('"Перезапустить и применить"', pay_helper)

        signup = _read(SCRIPTS / "signup_hardening_patches.py")
        self.assertIn("proxyButtonView", signup)
        self.assertIn("signInWithGoogleView", signup)

    def test_workstream_d_cg20_bottom_bar_and_apply_wiring_locks(self):
        bb_pol = _read(CORE / "ColgramBottomBarPolicy.java")
        for sym in ("classifyNativeTab(", "computeProjection(", "computeAdaptiveDockWidthPx("):
            self.assertIn(sym, bb_pol, sym)

        bb_ctrl = _read(TEMPLATES / "ColgramBottomBarController.java")
        self.assertIn("class ColgramBottomBarController", bb_ctrl)

        bb_patches = _read(SCRIPTS / "bottom_bar_patches.py")
        for sym in (
            "def apply(",
            'ColgramBottomBarConfig.isNativeTabEnabled("settings")',
            "0.99f",
        ):
            self.assertIn(sym, bb_patches, sym)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        self.assertIn("infiniteStorageRow", csa)
        self.assertNotIn("unlimitedMemoryRow", csa)
        self.assertIn("ColgramMenuChrome.styleActionBar(actionBar);", csa)

        ap = _read(SCRIPTS / "apply-patches.py")
        for sym in (
            "qr_login_patches",
            "bottom_bar_patches",
            "updater_patches",
            "set_ui_polish_eol_patch_fn",
            "inject_ui_polish_patches(target_repo)",
        ):
            self.assertIn(sym, ap, sym)


class Cg21FixLocksTest(unittest.TestCase):
    """Permanent regression locks for CG21 real-phone hotfixes (shield flicker & false local-bypass banner)."""

    def test_cg21_login_shield_and_egress_banner_locks(self):
        shp = _read(SCRIPTS / "signup_hardening_patches.py")
        for sym in (
            "radialProgressView.setVisibility(View.INVISIBLE);",
            "emailChangeSkipButton.getVisibility() == View.VISIBLE",
            "emailChangeSkipButton.getAlpha() > 0.05f",
            "doneProgressVisible[DONE_TYPE_ACTION]",
            "radialProgressView.getVisibility() == View.VISIBLE",
            "radialProgressView.getAlpha() > 0.05f",
            "onAnimationCancel(Animator animation)",
        ):
            self.assertIn(sym, shp, sym)
        helper_block = shp.rsplit("    private boolean colgramShouldHideProxyButton() {", 1)[1].split(
            "    private boolean proxyButtonVisible;", 1
        )[0]
        self.assertNotIn(
            "radialProgressView.getVisibility() == View.VISIBLE || radialProgressView.getAlpha() > 0.05f",
            helper_block,
        )

        qr_pol = _read(CORE / "ColgramQrAuthPolicy.java")
        self.assertIn("public static boolean shouldShowForeignEgressWarning(", qr_pol)
        self.assertIn("return l3RelayActive && !(localDpiEnabled && localDpiBound);", qr_pol)

        lph = _read(TEMPLATES / "ColgramLoginPayHelper.java")
        for sym in (
            "ColgramQrAuthPolicy.shouldShowForeignEgressWarning(",
            "SharedConfig.isProxyEnabled()",
            "SharedConfig.currentProxy",
            "ColgramConfig.setDpiBypassEnabled(true);",
            "ColgramSessionHygiene.resetEgressForNetworkChange(",
            "ColgramProxyManager.onStockProxyToggle(false);",
            "ColgramProxyManager.ensureLocalBaseRoute(appCtx);",
        ):
            self.assertIn(sym, lph, sym)

        if TG_SRC.is_dir():
            self.assertEqual(
                (CORE / "ColgramQrAuthPolicy.java").read_bytes(),
                (TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramQrAuthPolicy.java").read_bytes(),
                "ColgramQrAuthPolicy mirror drift",
            )
            self.assertEqual(
                (TEMPLATES / "ColgramLoginPayHelper.java").read_bytes(),
                (TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramLoginPayHelper.java").read_bytes(),
                "ColgramLoginPayHelper mirror drift",
            )
            la = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java")
            self.assertIn("radialProgressView.setVisibility(View.INVISIBLE);", la)
            la_helper = _extract_method(la, "    private boolean colgramShouldHideProxyButton() {")
            self.assertIn("radialProgressView.getVisibility() == View.VISIBLE", la_helper)
            self.assertIn("radialProgressView.getAlpha() > 0.05f", la_helper)
            self.assertNotIn("|| radialProgressView.getAlpha() > 0.05f", la_helper)


class Cg22FixLocksTest(unittest.TestCase):
    """CG22 permanent locks: cellular multi-lane ByeDPI race, system-wide VPN leak plugs, unified UX, zero-nag lifecycle."""

    def test_cg22_unified_bypass_and_zero_nag_locks(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "CELLULAR_FIRST_REPLY_TIMEOUT_MS = 1800;",
            "CELLULAR_TELEGRAM_DIAL_BUDGET_MS = 2400;",
            "int minRawFailures = cellularNetwork ? 3 : 1;",
            "public static String unifiedUserStatus(",
            "private static final java.util.concurrent.atomic.AtomicBoolean l3AwaitInFlight",
            "static final long L3_AWAIT_REARM_COOLDOWN_MS = 4_000L;",
            "private static volatile long l3AwaitCooldownUntilMs = 0L;",
            "replayRawMtprotoMultiLane(",
            "winningRawStrategy = rawOutcome.winningStrategy;",
            "return systemWide && dualStack;",
            "buildL3ProbeDcIps(includeIpv6)",
            "isL3RelayEligibleForRequest(",
        ):
            self.assertIn(sym, dpi, sym)

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "public static void invalidateSystemVpnCache()",
            "public static void onSystemDpiTransition(final boolean active)",
            "boolean loopback = isLoopbackHost(host);",
            "if (!loopback && sysVpn != null && !sysVpn.protect(socket)) {",
            "if (targetAddr == null && sysVpn == null && !ColgramConfig.isStrictProxySecurityEnabled()) {",
        ):
            self.assertIn(sym, pm, sym)
        self.assertNotIn("private static boolean hasSystemVpn(Context context) {\n        return true;", pm)

        pb = _read(CORE / "ColgramProfileBuilder.java")
        self.assertIn("computeComplementaryIpv4Routes(String[] excludeCidrs)", pb)

        pg = _read(CORE / "ColgramPowerGuard.java")
        self.assertIn("public static void offerBatteryExemptionOnce(Context context)", pg)

        bgp = _read(SCRIPTS / "bypass_bg_patches.py")
        for sym in (
            "createSniFragmentingFactory(pinnedIp, host, protector)",
            "DialogsActivity.java suppress MIUI lockscreen prompt on resume",
            "DialogsActivity.java suppress Android 14 FSI lockscreen prompt on resume",
            "LaunchActivity.java remove post-launch battery prompt and guard ColgramForegroundService start",
            '"Универсальный обход Colgram"',
            "unifiedUserStatus(",
        ):
            self.assertIn(sym, bgp, sym)


class Cg23FixLocksTest(unittest.TestCase):
    """CG23 permanent locks: API 33+ TUN DNS, system-DPI package exclusion + VoIP handoff,
    1500ms initial-packet timeout, ATYP=3 feed fetching, independent bypass budgets, byte-preserving hop desync.
    """

    def test_cg23_vpn_dns_and_proxy_discovery_locks(self):
        vpn = _read(ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java")
        open_fn = _extract_method(vpn, "public ParcelFileDescriptor open(TunOptions options)")
        self.assertNotIn("Build.VERSION.SDK_INT < 33 && !v4Excludes.isEmpty()", open_fn)
        for sym in (
            'builder.addRoute("0.0.0.0", 0);',
            "subtractIpv4CidrsViaCore(",
            "subtractIpv6CidrsViaCore(",
            "v6TunCidrs",
            "v6DnsIps",
            "builder.addRoute(dnsIp, 128);",
            "applyPackage(builder, getPackageName(), false);",
        ):
            self.assertIn(sym, open_fn, sym)

        pb = _read(CORE / "ColgramProfileBuilder.java")
        sys_dpi_profile = _extract_method(
            pb,
            "public static String forSystemDpiSocks(String host, int port, String username, String password,\n"
            "                                           int localDnsPort, boolean enableIpv6, int masqueTelegramPort)",
        )
        self.assertIn('"stack", "gvisor"', sys_dpi_profile)
        self.assertNotIn(
            '.put("log", new JSONObject().put("disabled", true))',
            sys_dpi_profile,
        )

        tun = _read(CORE / "ColgramCallSocksTunnel.java")
        self.assertNotIn("systemDpiStatus", _extract_method(tun, "public static String status(Context context, boolean localDpi)"))
        self.assertIn("stopSystemDpi(app);", _extract_method(tun, "public static long startLocalDpi(Context context)"))

        routes = _read(TEMPLATES / "ColgramCallRoutes.java")
        for sym in ("wasSystemDpiRunning", "ColgramCallSocksTunnel.stopSystemDpi(work.app);", "ColgramCallSocksTunnel.startSystemDpi(work.app);"):
            self.assertIn(sym, routes, sym)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "initialPacketWaitMs(destPort)",
            "extractLateInitialDesyncPayload(",
            "selectProxyHopNativeMode(",
            "((ColgramNativeDesync.NativeSocket) dest).sendProxyHopDesync(",
        ):
            self.assertIn(sym, dpi, sym)
        self.assertNotIn(
            ", 80, 220)",
            _extract_method(
                dpi,
                "private static void pipeWithAdvancedDesync(final Socket client, final Socket dest, final CallListener call,\n"
                "                                               final long generation, final boolean telegram,\n"
                "                                               final String destHost, final int destPort,\n"
                "                                               final boolean isMedia, final long startEpoch,\n"
                "                                               final boolean proxyHop)",
            ),
        )

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "newBgPool(14, \"colgram-feed\")",
            "SOURCE_BATCH_TIMEOUT_MS = 18_000L;",
            "BYPASS_SELECTION_TCP_TIMEOUT_MS = 2_800;",
            "CELLULAR_BYPASS_SELECTION_TCP_TIMEOUT_MS = 3_500;",
            "DIRECT_BYPASS_RETRY_DELAY_MS = 5_000L;",
            "httpGetViaDpiBypassBridge(",
            "ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(ctx)",
        ):
            self.assertIn(sym, pm, sym)
        self.assertNotIn('"vk.com"', _extract_method(pm, "private static String httpGetViaNativeMultiSplit("))


class Cg24FixLocksTest(unittest.TestCase):
    """Locks CG24 invariants across WS-1 (Sync/Auth/Export/Deleted-Reply), WS-2 (MiniApp/News/Storage),
    WS-3 (Zero-Placebo Defender & Folder Broadcaster), and WS-4 (Flexible Notification Center)."""

    def test_ws1_sync_presence_contact_export_deleted_reply_and_muted_dm_locks(self):
        cfg = _read(CORE / "ColgramConfig.java")
        for sym in (
            "public static boolean isAlwaysOnlineEnabled()",
            "public static void setAlwaysOnlineEnabled(boolean enabled)",
            "public static boolean isContactSyncOptInEnabled()",
            "public static void setContactSyncOptInEnabled(boolean enabled)",
            "public static boolean isKeepDeletedForMutedDm(long dialogId)",
            "public static void setKeepDeletedForMutedDm(long dialogId, boolean keep)",
            "public static boolean isColemailerCommandsEnabled()",
            "public static boolean isDefenderBackgroundHealEnabled()",
            "return isGhostOnlineEnabled()",
        ):
            self.assertIn(sym, cfg, sym)

        hh = _read(CORE / "ColgramHookHandler.java")
        self.assertEqual(4, hh.count("THREAD_PRIORITY_BACKGROUND"))
        self.assertIn("shouldPreserveDeletedForDialog(long dialogId, boolean isDialogMuted)", hh)
        self.assertIn("shouldStayAlwaysOnline()", hh)
        self.assertIn('"/scan".equalsIgnoreCase(cmdToken)', hh)
        self.assertIn("ColgramNotificationCenter.notifyDeletedMessage(", hh)
        self.assertIn("ColgramNotificationCenter.notifyEditedMessage(", hh)

        drp = _read(CORE / "ColgramDeletedReplyPolicy.java")
        self.assertNotIn("import android.", drp)
        self.assertNotIn("import org.telegram.", drp)
        self.assertIn("composeDeletedReply(", drp)

        bc = _read(CORE / "ColgramBackupCodec.java")
        self.assertIn("encodeSingleAccountArchive(", bc)
        self.assertIn("decodeSingleAccountArchive(", bc)
        self.assertIn("parseTgnetDat(", bc)
        self.assertIn("toTelethonStringSession(", bc)

        ash = _read(TEMPLATES / "ColgramAccountSwitcherHelper.java")
        self.assertIn("public static void showAccountExportImportSheet(BaseFragment fragment)", ash)
        self.assertNotIn("backupNow(ctx, null)", ash)

        rsp = _read(SCRIPTS / "read_symbiosis_patches.py")
        self.assertIn("colgramFlushPendingLocalReadsIfGhostOff()", rsp)
        self.assertIn("ColgramConfig.isGhostReadEnabled()", rsp)

        cg24_sync = _read(SCRIPTS / "cg24_sync_auth_patches.py")
        for sym in (
            "TLRPC.TL_messages_readEncryptedHistory",
            "COLGRAM_ALWAYS_ONLINE_INTERVAL_MS = 240_000L",
            "ColgramConfig.isContactSyncOptInEnabled()",
            "colgramBuildDeletedReplyPayload(",
            "Сохранять удалённые (в муте)",
        ):
            self.assertIn(sym, cg24_sync, sym)

    def test_ws2_miniapp_archive_news_tab_and_storage_traffic_locks(self):
        cg24_mt = _read(SCRIPTS / "cg24_miniapp_traffic_patches.py")
        self.assertIn("isColgramFloatingPinned()", cg24_mt)
        self.assertIn("activeSheets.remove(this);", cg24_mt)
        self.assertNotIn("Math.min(600,", cg24_mt)

        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        self.assertIn("class ColgramNewsFeedActivity extends BaseFragment", news)
        self.assertNotIn("Toast.makeText", news)
        self.assertNotIn("AlertDialog.Builder", news)

        bbp = _read(SCRIPTS / "bottom_bar_patches.py")
        self.assertIn("POSITION_NEWS = 1", bbp)
        self.assertIn("ColgramNewsFeedActivity", bbp)

        upd = _read(SCRIPTS / "update_upstream.py")
        self.assertIn("/commits?per_page=", upd)

        shield = _read(CORE / "ColgramShieldConfig.java")
        self.assertIn("isDataSaverModeEnabled()", shield)

    def test_ws3_defender_zero_placebo_and_broadcaster_locks(self):
        sec_def = _read(CORE / "ColgramSecurityDefender.java")
        self.assertIn("public static synchronized AuditReport runFullAuditAndHeal(", sec_def)
        self.assertNotIn("ColgramConfig.setAutoUpdateEnabled(true)", sec_def)
        self.assertNotIn("ColgramConfig.setCloakEnabled(true)", sec_def)
        self.assertIn("ColgramNotificationCenter.notifyDefenderEvent(", sec_def)

        bjs = _read(CORE / "ColgramBootJobService.java")
        self.assertIn("DEFENDER_HEAL_JOB_ID = 8804", bjs)
        self.assertIn("ColgramDpiBypass.restartIfDeadAndWait(1500L)", bjs)

        bcast = _read(TEMPLATES / "ColgramBroadcastActivity.java")
        self.assertIn("public ColgramBroadcastActivity()", bcast)
        self.assertNotIn("Toast.makeText", bcast)
        self.assertNotIn("AlertDialog.Builder", bcast)

        cme = _read(CORE / "ColgramColemailerEngine.java")
        self.assertIn("parseBangCommand(", cme)
        self.assertIn("ColgramNotificationCenter.notifyColemailerEvent(", cme)

        bridge = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        self.assertIn("tryHandleSelfSavedCommand(", bridge)

    def test_ws4_flexible_colgram_notification_center_locks(self):
        np = _read(CORE / "ColgramNotificationPrefs.java")
        for sym in (
            "CAT_DELETED = 1",
            "CAT_OTA = 7",
            "isMasterEnabled()",
            "isInQuietHours(",
            "evaluate(",
            "formatSummary()",
        ):
            self.assertIn(sym, np, sym)

        nc = _read(CORE / "ColgramNotificationCenter.java")
        for sym in (
            "notifyDeletedMessage(",
            "notifyEditedMessage(",
            "notifyDefenderEvent(",
            "notifyBypassEvent(",
            "notifyColemailerEvent(",
            "notifyStorageEvent(",
            "notifyOtaEvent(",
        ):
            self.assertIn(sym, nc, sym)

        na = _read(TEMPLATES / "ColgramNotificationsActivity.java")
        self.assertIn("public ColgramNotificationsActivity()", na)
        self.assertNotIn("Toast.makeText", na)
        self.assertNotIn("AlertDialog.Builder", na)

        if os.name == "nt":
            for tpl_name in (
                "ColgramReadReceiptsHelper.java",
                "ColgramAccountSwitcherHelper.java",
                "ColgramNewsFeedActivity.java",
                "ColgramBroadcastActivity.java",
                "ColgramNotificationsActivity.java",
            ):
                raw = (TEMPLATES / tpl_name).read_bytes()
                crlf = raw.count(b"\r\n")
                self.assertGreater(crlf, 0, tpl_name)
                self.assertEqual(0, raw.count(b"\n") - crlf, tpl_name)

        bbp = _read(SCRIPTS / "bypass_bg_patches.py")
        self.assertIn('"CHAT_ADMIN_REQUIRED".equals(error.text)', bbp)
        self.assertIn("TLRPC.TL_messages_getScheduledHistory && chatMode != MODE_SCHEDULED", bbp)

        if (TG_SRC / "TMessagesProj").is_dir():
            ap = _read(SCRIPTS / "apply-patches.py")
            for mod in (
                "cg24_sync_auth_patches",
                "cg24_miniapp_traffic_patches",
                "cg24_def_mail_patches",
                "cg24_notifications_patches",
            ):
                self.assertIn(mod, ap, mod)
            mc_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
            ca_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            self.assertIn('"CHAT_ADMIN_REQUIRED".equals(error.text)', mc_src)
            self.assertIn("TLRPC.TL_messages_getScheduledHistory && chatMode != MODE_SCHEDULED", ca_src)

    def test_phase26_mega_fix_streams_mf1_mf2_mf3_mf4_locks(self):
        # MF-1a & MF-1b: Observed Presence Store, DB v8 media_tl, M1..M6 & S1..S7, 16-flag MaxAnon restore
        obs = _read(CORE / "ColgramObservedPresenceStore.java")
        for sym in (
            'PREFS_NAME = "colgram_observed_presence_v1"',
            "MAX_ENTRIES = 2000",
            "isHiddenStatus(int expires)",
            "recordObservedActivity(Context ctx, long userId, int unixSec, int nowSec)",
            "getObservedLastSeenSec(Context ctx, long userId)",
            "formatObservedSuffix(",
        ):
            self.assertIn(sym, obs, sym)
        self.assertNotIn("import org.telegram.", obs)

        cfg = _read(CORE / "ColgramConfig.java")
        self.assertIn("public static boolean isObservedLastSeenEnabled()", cfg)
        self.assertIn("KEY_MAX_ANON_PREV_BYPASS_FLAG_SECURE", cfg)
        self.assertIn("KEY_MAX_ANON_PREV_CONFIRM_LINKS", cfg)

        db = _read(CORE / "ColgramDatabase.java")
        self.assertIn("DATABASE_VERSION = 10;", db)
        self.assertIn('COL_MEDIA_TL = "media_tl";', db)
        self.assertIn("updateMediaRevisionLocalPath(", db)

        hh = _read(CORE / "ColgramHookHandler.java")
        self.assertIn("peekLiveMediaSnapshot(", hh)
        self.assertIn("backfillMediaRevisionFileAsync(", hh)
        self.assertIn("pruneAutoReplyCooldownMapLocked(", hh)
        self.assertNotIn("colgramAutoReplyAt.clear()", hh)

        sheet = _read(TEMPLATES / "ColgramEditHistorySheet.java")
        self.assertIn("Скачать из Telegram", sheet)
        self.assertIn("MediaController.saveFile(", sheet)
        self.assertIn("ColgramThemePolicy.contrastInkOn(accentColor)", sheet)
        self.assertNotIn("Toast.makeText", sheet)

        rsp = _read(SCRIPTS / "read_symbiosis_patches.py")
        self.assertIn("// Colgram S4: durable retry queue across >1.5s reconnect gaps", rsp)
        self.assertNotIn("if _raw_mc_read in _mc_norm:", rsp)

        cg24_sync = _read(SCRIPTS / "cg24_sync_auth_patches.py")
        for sym in (
            "// Colgram S2: overflow-only folder pins",
            "// Colgram S2: clear local pin on server success",
            "ColgramObservedPresenceStore.recordObservedActivity(",
            "ColgramObservedPresenceStore.formatObservedSuffix(",
        ):
            self.assertIn(sym, cg24_sync, sym)

        # MF-2: gVisor stack, 0.0.0.0/0 + disjoint CIDR subtraction, passive catalog discovery, EDNS0 & UDP splice
        pb = _read(CORE / "ColgramProfileBuilder.java")
        self.assertIn('"stack", "gvisor"', pb)
        self.assertIn("subtractIpv4Cidrs(", pb)
        self.assertIn("subtractIpv6Cidrs(", pb)

        pm = _read(CORE / "ColgramProxyManager.java")
        self.assertIn("catalogDiscoveryNeeded()", pm)

        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        self.assertIn("questionSectionEndOffset(", dns)

        udp = _read(CORE / "ColgramUdpTunnel.java")
        self.assertIn("copyStream(", udp)
        self.assertNotIn(".transferTo(", udp)

        # MF-3: Translucent scrim exemption + WCAG-AA contrastInkOn, Theme/Manifest/Notification deep-link patches
        tp = _read(CORE / "ColgramThemePolicy.java")
        self.assertIn("(lightDefaultColor >>> 24) < 0xee", tp)
        self.assertIn("contrastInkOn(", tp)

        ap = _read(SCRIPTS / "apply-patches.py")
        for sym in (
            "inject_cg24_theme_contrast_patches",
            "colgramIsScrimOrOverlayBgKey",
            "colgramIsWhiteForegroundKey",
            "strip_variant_manifest_privacy_leaks",
            "ensure_buildvars_proguard_keep",
        ):
            self.assertIn(sym, ap, sym)

        notif_p = _read(SCRIPTS / "cg24_notifications_patches.py")
        self.assertIn("colgram_dialog_id", notif_p)

        # MF-4: NotificationFilter API<34, EXTRA_MESSAGES, BotSync GET/Vector/getMessage, PythonEngine, Defender, UiBridge, AiEngine
        nf = _read(CORE / "ColgramNotificationFilter.java")
        self.assertIn("collapseSpaced(", nf)
        self.assertIn('"org.colgram.messenger.beta"', nf)
        self.assertNotIn(".replaceAll(m ->", nf)

        nls = _read(TEMPLATES / "ColgramNotificationListenerService.java")
        self.assertIn("EXTRA_MESSAGES", nls)

        bs = _read(CORE / "ColgramBotSync.java")
        self.assertIn('Class.forName("org.telegram.tgnet.Vector")', bs)
        self.assertIn('getMethod("getMessage", long.class, long.class)', bs)

        pye = _read(CORE / "ColgramPythonEngine.java")
        self.assertIn("PY_EXEC_LOCK", pye)

        sec_def = _read(CORE / "ColgramSecurityDefender.java")
        self.assertIn("colgramFlushPendingLocalReadsIfGhostOff", sec_def)
        self.assertIn("DIRECTORY_DOWNLOADS", sec_def)
        self.assertIn("colgram_ota", sec_def)

        uib = _read(CORE / "ColgramUiBridge.java")
        self.assertIn("startedActivityCount", uib)

        aie = _read(CORE / "ColgramAiEngine.java")
        self.assertIn("rc != -2", aie)

        if os.name == "nt":
            for tpl_name in (
                "ColgramEditHistorySheet.java",
                "ColgramQuickBarView.java",
                "ColgramSettingsActivity.java",
                "ColgramNotificationListenerService.java",
            ):
                raw = (TEMPLATES / tpl_name).read_bytes()
                crlf = raw.count(b"\r\n")
                self.assertGreater(crlf, 0, tpl_name)
                self.assertEqual(0, raw.count(b"\n") - crlf, tpl_name)

        if (TG_SRC / "TMessagesProj").is_dir():
            lc_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/LocaleController.java")
            la_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java")
            th_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java")
            self.assertIn("ColgramObservedPresenceStore.formatObservedSuffix(", lc_src)
            self.assertIn("colgram_dialog_id", la_src)
            self.assertIn("colgramIsScrimOrOverlayBgKey", th_src)


class Cg25FixLocksTest(unittest.TestCase):
    """Locks all 7 CG25 upgrades across CG25-1 (Turbo Instant Bypass & Zero Flap),
    CG25-2 (News Edge-to-Edge/No-Toast, Settings Crop Fix & Nested Deleted-Reply 4A-4F),
    and CG25-3 (Colemailer Rich Composer, Premium Emoji & 1-Tap Chat/Folder Menus)."""

    def test_cg25_stream1_turbo_instant_bypass_zero_flap_and_passive_catalog_isolation(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "shouldSkipRawForWsFast(",
            "persistWssTransportPreferred(",
            "speculativeWsByRawSocket",
            "hasLiveEstablishedMainDcSession()",
            "MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES = 48L;",
            "CONNECT_FAILURE_BASE_DELAY_MS = 400L;",
            "CONNECT_FAILURE_MAX_DELAY_MS = 4000L;",
            "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "private static boolean ownsListener(ServerSocket listener, long generation)",
        ):
            self.assertIn(sym, dpi, sym)

        wss = _read(CORE / "ColgramTelegramWsBridge.java")
        for sym in (
            "PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4, -5};",
            "DNS_REFRESH_POOL",
            "buildSecondaryDcRaceModes(",
            "buildColdRaceModes(",
            "buildUniqueEdgeRacePlan(",
            "effectivePrewarmCapFor(",
            "applyAdaptiveWsKeepalive(",
        ):
            self.assertIn(sym, wss, sym)

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS = 15_000L;",
            "PASSIVE_FEED_CONCURRENCY = 3;",
            "PASSIVE_SELECTION_TCP_CONCURRENCY = 4;",
            "PASSIVE_GUEST_PROBE_CONCURRENCY = 2;",
            "shouldAllowLocalBypassForCatalogProbe(",
            "shouldThrottlePassiveCatalogForLiveDpi(",
            "passiveCatalogDeferDelayMs(",
            "isNetworkCallbackRegistered()",
            "hasRecentForceReconnectWithin(",
        ):
            self.assertIn(sym, pm, sym)

        doh = _read(CORE / "ColgramDohResolver.java")
        res_v6 = _extract_method(doh, "public static InetAddress[] resolveWithIpv6(String hostname)")
        self.assertIn("hasRoutableIpv6ForCurrentSocket(isProtected)", res_v6)

        race = _read(CORE / "ColgramSocketConnectRace.java")
        self.assertIn("MAX_RACE_POOL_THREADS = 192;", race)
        self.assertIn("submitRaceTask(", race)

        bbp = _read(SCRIPTS / "bypass_bg_patches.py")
        self.assertIn("hasRecentForceReconnectWithin(650L)", bbp)

    def test_cg25_stream2_news_ui_settings_crop_and_nested_deleted_reply_locks(self):
        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        self.assertNotIn("ColgramUiKit.showNotice(", _extract_method(news, "private void finishNetworkRefresh("))
        for sym in (
            "isSupportEdgeToEdge()",
            "drawEdgeNavigationBar()",
            "setOnApplyWindowInsetsListener(",
            "pullStartX",
            "pullStartY",
            "DefaultItemAnimator",
        ):
            self.assertIn(sym, news, sym)

        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        anim_fn = _extract_method(chrome, "public static void attachDynamicListAnimations(")
        self.assertIn("listView.hasSections()", anim_fn)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        self.assertIn("buildVisibleNetworkState()", csa)
        self.assertIn("NETWORK_STATE_POLL_INTERVAL_MS = 5000L;", csa)

        drp = _read(CORE / "ColgramDeletedReplyPolicy.java")
        self.assertIn("public static String stripLeadingQuotePrefix(String text, int leadingBlockquoteEnd)", drp)
        self.assertNotIn("import android.", drp)
        self.assertNotIn("import org.telegram.", drp)

        cg24_sync = _read(SCRIPTS / "cg24_sync_auth_patches.py")
        for sym in (
            "stripLeadingQuotePrefix(",
            "TL_inputUserFromMessage",
            "colgramSafeTop",
        ):
            self.assertIn(sym, cg24_sync, sym)

    def test_cg25_stream3_colemailer_rich_composer_premium_emoji_and_menus_locks(self):
        cme = _read(CORE / "ColgramColemailerEngine.java")
        for sym in (
            "class TextEntity",
            "class RenderedTemplate",
            "serializeEntitiesJson(",
            "deserializeEntitiesJson(",
            "toBotApiEntitiesJson(",
            "renderBroadcastTemplateWithEntities(",
        ):
            self.assertIn(sym, cme, sym)
        self.assertNotIn("import org.telegram.", cme)
        self.assertNotIn("import org.json.", cme)

        bcast = _read(TEMPLATES / "ColgramBroadcastActivity.java")
        for sym in (
            "public ColgramBroadcastActivity()",
            "openForChat(long dialogId, String title)",
            "openForFolder(int folderId, String folderName)",
            "EditTextCaption",
            "EmojiView",
        ):
            self.assertIn(sym, bcast, sym)
        self.assertNotIn("Toast.makeText", bcast)
        self.assertNotIn("AlertDialog.Builder", bcast)

        bridge = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        for sym in (
            "TL_messageEntityCustomEmoji",
            "prepareSendingVideo(",
            "prepareSendingDocuments(",
            "toBotApiEntitiesJson(",
        ):
            self.assertIn(sym, bridge, sym)

        def_mail = _read(SCRIPTS / "cg24_def_mail_patches.py")
        for sym in (
            "ColgramBroadcastActivity.openForChat(",
            "ColgramBroadcastActivity.openForFolder(",
            "Настроить рассылку на папку",
        ):
            self.assertIn(sym, def_mail, sym)

        if os.name == "nt":
            for tpl_name in (
                "ColgramNewsFeedActivity.java",
                "ColgramMenuChrome.java",
                "ColgramSettingsActivity.java",
                "ColgramBroadcastActivity.java",
                "ColgramNativeColemailerBridge.java",
                "ColgramAntiSpamActivity.java",
            ):
                raw = (TEMPLATES / tpl_name).read_bytes()
                crlf = raw.count(b"\r\n")
                self.assertGreater(crlf, 0, tpl_name)
                self.assertEqual(0, raw.count(b"\n") - crlf, tpl_name)

        if (TG_SRC / "TMessagesProj").is_dir():
            ca_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            da_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java")
            sm_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java")
            sa_src = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/SettingsActivity.java")
            self.assertIn("ColgramBroadcastActivity.openForChat(", ca_src)
            self.assertIn("ColgramBroadcastActivity.openForFolder(", da_src)
            self.assertIn("stripLeadingQuotePrefix(", sm_src)
            self.assertNotIn("ColgramMenuChrome.attachDynamicListAnimations(listView);", sa_src)


class Cg26FixLocksTest(unittest.TestCase):
    """CG26 locks: system-wide VPN bypass, local bypass catalog discovery, 24/7 pure-Java BG, UI waves/clipping."""

    def test_cg26_system_wide_vpn_bypass_locks(self):
        vpn = _read(ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java")
        self.assertIn("appProfileAttached", vpn)
        self.assertNotIn("t.getMessage()", vpn)
        start_fn = _extract_method(vpn, "private void startProfile(")
        self.assertNotIn("appProfile.attach.accept(this)", start_fn)
        open_fn = _extract_method(vpn, "public ParcelFileDescriptor open(TunOptions options)")
        self.assertLess(open_fn.index("builder.establish()"), open_fn.index("currentAppProfile.attach.accept(this)"))
        self.assertLess(open_fn.index("tunEstablished = true;"), open_fn.index("currentAppProfile.attach.accept(this)"))
        self.assertLess(open_fn.index("updateUnderlyingNetwork(physical);"), open_fn.index("currentAppProfile.attach.accept(this)"))

        pb = _read(CORE / "ColgramProfileBuilder.java")
        fn6 = pb.index("int localDnsPort, boolean enableIpv6, int masqueTelegramPort)")
        sys_dpi = pb[fn6:fn6 + 5000]
        idx_dns = sys_dpi.index('.put("port", 53).put("action", "hijack-dns")')
        idx_quic = sys_dpi.index('.put("network", "udp").put("port", 443).put("action", "reject")')
        idx_priv = sys_dpi.index('.put("ip_is_private", true).put("outbound", "direct")')
        idx_udp = sys_dpi.index('.put("network", "udp").put("outbound", "direct")')
        self.assertTrue(idx_dns < idx_quic < idx_priv < idx_udp)

        race = _read(CORE / "ColgramSocketConnectRace.java")
        for sym in ("applySocketProtector(", "softProtectFallback"):
            self.assertIn(sym, race, sym)

        doh = _read(CORE / "ColgramDohResolver.java")
        self.assertIn("shouldAllowSystemDnsFallbackForSelf(", doh)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "systemWideHandshakePool",
            "NON_TG_DIAL_GROUPS",
            "DIAL_GROUPS_TELEGRAM_RESERVED = 12;",
            "call != null && !call.systemWide",
            "isSessionListenerAlive(call, generation)",
            "call == null || call.systemWide",
        ):
            self.assertIn(sym, dpi, sym)
        redial_fn = _extract_method(dpi, "private static ColgramTelegramWsBridge.WsSession tryRedialFreshPrewarmSession(")
        self.assertIn("isSessionListenerAlive(call, generation)", redial_fn)

        pm = _read(CORE / "ColgramProxyManager.java")
        phys_fn = _extract_method(pm, "public static void onVpnPhysicalNetworkChanged(")
        self.assertIn("!transportChanged && !wasLost", phys_fn)

    def test_cg26_local_bypass_proxy_discovery_locks(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "catalogBypassPool",
            "CATALOG_BYPASS_SLOTS",
            "CATALOG_BYPASS_PASSIVE_CAP = 6;",
            "CATALOG_BYPASS_MANUAL_CAP = 12;",
            "relaySocks5MultiStageDesync(",
            "sendSocks5ConnectDesynced(",
            "isSocks5Greeting(",
            "isSocks5ConnectPacket(",
        ):
            self.assertIn(sym, dpi, sym)

        doh = _read(CORE / "ColgramDohResolver.java")
        for sym in ("FEED_BRIDGE_POOL", "MAX_BRIDGE_ACCEPTS = 3;"):
            self.assertIn(sym, doh, sym)

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "shouldStampLastSourceFetchAt(",
            "shouldAllowLocalBypassForCatalogProbe(",
            "DIRECT_MTPROTO_BYPASS_PREFER_THRESHOLD = 1;",
            "probeRelayViaWssOverSocksViaBypass",
        ):
            self.assertIn(sym, pm, sym)
        allow2 = _extract_method(pm, "static boolean shouldAllowLocalBypassForCatalogProbe(boolean manualOrExplicitSelection, boolean strictL3Whitelist)")
        self.assertIn("return true;", allow2)

    def test_cg26_background_connectivity_locks(self):
        bbp = _read(SCRIPTS / "bypass_bg_patches.py")
        for sym in ("colgramKeepGenericAlive", "colgramAlwaysBgWake", "UserConfig.MAX_ACCOUNT_COUNT"):
            self.assertIn(sym, bbp, sym)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "keepaliveParamsForMode(",
            "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "ECO_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "DOZE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "WIFI_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
        ):
            self.assertIn(sym, dpi, sym)

        wss = _read(CORE / "ColgramTelegramWsBridge.java")
        for sym in (
            "applyAdaptiveWsKeepalive(",
            "applyAdaptiveWsKeepaliveToSocket(",
            "ColgramDpiBypass.keepaliveParamsForMode(cellularNetwork, mode, mainDc)",
            "ns.setKeepalive(p[0], p[1], p[2], p[3]);",
        ):
            self.assertIn(sym, wss, sym)

        fg = _read(CORE / "ColgramForegroundService.java")
        self.assertIn("shouldKeepBackgroundAlive(", fg)
        self.assertEqual(fg.count("kickActiveHumanAccounts(true, true)"), 2)
        self.assertIn("if (!isServiceRunning() && !tgConnectedFast)", fg)

        boot = _read(CORE / "ColgramBootJobService.java")
        self.assertIn("shouldSkipBackgroundJob(", boot)

        pm = _read(CORE / "ColgramProxyManager.java")
        self.assertIn("computeLocalWatchPeriodSec(", pm)

        if (TG_SRC / "TMessagesProj").is_dir():
            cm = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
            sr = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ScreenReceiver.java")
            self.assertIn("colgramKeepGenericAlive", cm)
            self.assertIn("colgramAlwaysBgWake", cm)
            self.assertGreaterEqual(sr.count("UserConfig.MAX_ACCOUNT_COUNT"), 2)

    def test_cg26_design_effects_off_and_text_clipping_locks(self):
        dc = _read(CORE / "ColgramDesignConfig.java")
        for sym in ("KEY_MENU_EFFECTS_ENABLED", "isMenuEffectsEnabled()", "applyCleanTelegramPreset()"):
            self.assertIn(sym, dc, sym)

        cfg = _read(CORE / "ColgramConfig.java")
        self.assertIn("if (!sp.contains(KEY_LIVE_WALLPAPER_STYLE))", cfg)
        self.assertNotIn("cur = ColgramLiveWallpaper.STYLE_AURORA;", cfg)

        aero = _read(TEMPLATES / "ColgramAeroStyler.java")
        self.assertIn("isMenuEffectsEnabled()", aero)
        self.assertIn("STYLE_OFF", aero)
        self.assertNotIn("STYLE_AURORA", aero)

        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        self.assertIn("buildAdaptiveActionButtons(", uikit)
        tel_idx = uikit.index("public static final class LiveTelemetryCardView")
        self.assertIn("HorizontalScrollView", uikit[tel_idx:tel_idx + 4000])

        if os.name == "nt":
            for tpl_name in (
                "ColgramAccountSwitcherHelper.java",
                "ColgramAeroStyler.java",
                "ColgramDesignStudioActivity.java",
                "ColgramMenuChrome.java",
                "ColgramSettingsActivity.java",
                "ColgramUiKit.java",
            ):
                raw = (TEMPLATES / tpl_name).read_bytes()
                crlf = raw.count(b"\r\n")
                self.assertGreater(crlf, 0, tpl_name)
                self.assertEqual(0, raw.count(b"\n") - crlf, tpl_name)


class Cg27FixLocksTest(unittest.TestCase):
    """CG27 locks: Track A (TCP_INFO stall reap, 15 JNI exports, 8/8/8 media & emoji speed),
    Track B (Premium+ saved tags/folders/forward-folder, ColeMailer multi-line/commands, Silent Anti-Ping),
    and Track C (decoupled 6-tab Calls+Settings, QuickBar/Search/Done state machine, gated rich motion,
    and .colgram-settings v2 export/import with SHA-256 & secret stripping)."""

    def test_cg27_track_a_native_stall_and_speed_locks(self):
        c_src = _read(ROOT / "colgram-core/src/main/cpp/colgram_desync.c")
        for sym in (
            "nativeIsTcpStalled",
            "nativeIsFdTcpStalled",
            "nativeApplyFdKeepalive",
            "is_fd_tcp_stalled(",
            "monotonic_ms(",
            "int keepidle = 120;",
            "int user_timeout = 35000;",
        ):
            self.assertIn(sym, c_src, sym)

        for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
            so_bytes = (ROOT / "colgram-core/src/main/jniLibs" / abi / "libcolgramdesync.so").read_bytes()
            exports = set(re.findall(rb"Java_org_colgram_core_ColgramNativeDesync_[A-Za-z0-9_]+", so_bytes))
            self.assertEqual(len(exports), 17, f"{abi} expected 17 JNI exports, got {len(exports)}")
            for req in (
                b"Java_org_colgram_core_ColgramNativeDesync_nativeIsTcpStalled",
                b"Java_org_colgram_core_ColgramNativeDesync_nativeIsFdTcpStalled",
                b"Java_org_colgram_core_ColgramNativeDesync_nativeApplyFdKeepalive",
                b"Java_org_colgram_core_ColgramNativeDesync_nativeConnectBound",
                b"Java_org_colgram_core_ColgramNativeDesync_nativeProtectHandle",
            ):
                self.assertIn(req, exports, f"{abi} missing {req.decode()}")

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "reapStalledTcpSessions(",
            "LIVE_MAIN_DC_RX_FRESHNESS_MS = 45_000L;",
            "LIVE_MAIN_DC_MAX_PENDING_TX_MS = 20_000L;",
            "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "WIFI_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "clearConnectionFailureBackoff(boolean wipePersistedHints, boolean runWsWarmup)",
        ):
            self.assertIn(sym, dpi, sym)

        wss = _read(CORE / "ColgramTelegramWsBridge.java")
        for sym in (
            "PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4, -5};",
            "PREWARM_MEDIA_MAX_PER_BUCKET = 2;",
            "applyAdaptiveWsKeepalive(",
            "applyAdaptiveWsKeepaliveToSocket(",
        ):
            self.assertIn(sym, wss, sym)

        vpn = _read(ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java")
        self.assertIn("colgram_vpn_always_on", vpn)

    def test_cg27_track_b_premium_folders_colemailer_and_silent_antiping_locks(self):
        fms = _read(CORE / "ColgramFolderMetaStore.java")
        for sym in ("colgram_folder_meta", "reloadFromDisk(Context"):
            self.assertIn(sym, fms, sym)
        fpp = _read(CORE / "ColgramForwardPacingPolicy.java")
        self.assertIn("shouldWarnLargeBatch(", fpp)

        sc = _read(CORE / "ColgramShieldConfig.java")
        for sym in (
            "DEFAULT_COLLAPSE_SPAM_PINGS = false;",
            "shield_cg27_silent_antiping_v1",
            "shield_cg27_purge_false_collapsed_v1",
            "resolveEffectiveGroupParticipants(",
            "reloadFromDisk(Context",
        ):
            self.assertIn(sym, sc, sym)

        sg = _read(CORE / "ColgramSpamGuard.java")
        self.assertIn("shouldCollapseAsSpamPing(", sg)
        self.assertIn("else if (ent.targetUrl.isEmpty())", sg)

        db = _read(CORE / "ColgramDatabase.java")
        self.assertIn("public void clearAllCollapsedSpam()", db)

        br = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        self.assertIn("shouldCollapseAsSpamPing(", br)
        self.assertIn("ColgramSpamGuard.isUserMentionUrl(url)", br)

        cfg = _read(CORE / "ColgramConfig.java")
        self.assertIn("colemailerCommandsEnabled = true;", cfg)
        self.assertIn("reloadFromDisk(Context", cfg)

        cme = _read(CORE / "ColgramColemailerEngine.java")
        for sym in ("startsWithBangCommand(", "normalizeFolderQuery(", "syncFolderTargets("):
            self.assertIn(sym, cme, sym)

        for name in ("ColgramForwardFolderSheet.java", "ColgramFolderForwarder.java"):
            txt = _read(TEMPLATES / name)
            self.assertNotIn("new AlertDialog.Builder", txt)
            self.assertNotIn("Toast.makeText", txt)

    def test_cg27_track_c_calls_tab_quickbar_motion_and_settings_v2_locks(self):
        bb_pol = _read(CORE / "ColgramBottomBarPolicy.java")
        self.assertIn("totalTabCount == 6 && (maxOriginalPagerPos == 5 || maxOriginalPagerPos == 4)", bb_pol)

        dc = _read(CORE / "ColgramDesignConfig.java")
        self.assertIn("public static synchronized void reloadFromDisk(Context context)", dc)

        sb = _read(CORE / "ColgramSettingsBackup.java")
        for sym in (
            "public static final int SCHEMA_VERSION = 2;",
            'FORMAT_ID = "colgram-settings"',
            '"colgram_folder_meta"',
            "isBlockedKey(",
            "isAllowedStoreKey(",
            "sha256Hex(",
            "reloadAllCoreStores(",
        ):
            self.assertIn(sym, sb, sym)
        self.assertNotIn("import org.json.", sb)

        pb = _read(CORE / "ColgramPersistentBackup.java")
        for pref in ("colgram_design_studio.xml", "colgram_folder_meta.xml", "colgram_shield_config.xml"):
            self.assertIn(pref, pb, pref)

        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        for sym in (
            "public static boolean canRunRichMotion(Context ctx)",
            "SpringAnimation",
            "SPRING_PRESS_STIFFNESS = 550f",
            "SPRING_RELEASE_DAMPING = 0.62f",
            "triggerOneShotSheen(",
        ):
            self.assertIn(sym, chrome, sym)
        self.assertIn("if (listView.hasSections())", _extract_method(chrome, "public static void attachDynamicListAnimations("))

        qb = _read(TEMPLATES / "ColgramQuickBarView.java")
        for sym in ("updatePillStatesInPlace()", "playExpandMicroStagger()", "dismissActivePopup()"):
            self.assertIn(sym, qb, sym)

        ash = _read(TEMPLATES / "ColgramAccountSwitcherHelper.java")
        for sym in ("REQ_EXPORT_SETTINGS = 9477", "REQ_IMPORT_SETTINGS = 9478", "notifySettingsImportedLiveReload("):
            self.assertIn(sym, ash, sym)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "Экспорт всех настроек (.colgram-settings)",
            "Импорт настроек (.colgram-settings)",
            "Включить подписку VPN и ручные прокси",
            "colemailerCommandsRow",
            "Анти-пинг в группах (без звука и @)",
            "Скрывать текст спам-пингов",
        ):
            self.assertIn(sym, csa, sym)

        if os.name == "nt":
            for tpl_name in (
                "ColgramBottomBarConfig.java",
                "ColgramBottomBarController.java",
                "ColgramQuickBarView.java",
                "ColgramMenuChrome.java",
                "ColgramAeroStyler.java",
                "ColgramUiKit.java",
                "ColgramAccountSwitcherHelper.java",
                "ColgramSettingsActivity.java",
                "ColgramForwardFolderSheet.java",
                "ColgramFolderForwarder.java",
            ):
                raw = (TEMPLATES / tpl_name).read_bytes()
                crlf = raw.count(b"\r\n")
                lf_only = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or lf_only == 0, f"mixed EOL in {tpl_name}")

        if (TG_SRC / "TMessagesProj").is_dir():
            mta = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java")
            self.assertIn("public static final int TABS_COUNT = 6;", mta)
            self.assertIn("private static final int POSITION_SETTINGS = 3;", mta)
            self.assertIn("private static final int POSITION_CALLS = 4;", mta)
            mta_code_refs = [
                ln.strip()
                for ln in mta.splitlines()
                if "POSITION_CALLS_OR_SETTINGS" in ln
                and not ln.lstrip().startswith(("*", "//"))
                and ln.strip() != "private static final int POSITION_CALLS_OR_SETTINGS = POSITION_SETTINGS;"
            ]
            self.assertEqual([], mta_code_refs, f"Executable references to POSITION_CALLS_OR_SETTINGS remain: {mta_code_refs}")

            da = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java")
            for sym in (
                "COLGRAM_MENU_ID_PROXY = 9002",
                "COLGRAM_MENU_ID_QUICKBAR = 9004",
                "checkUi_itemColgramProxyVisibility()",
                "animatorQuickBarButtonVisible",
                "colgramOpenForwardFolderSheet(",
            ):
                self.assertIn(sym, da, sym)

            tp = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Components/DialogsActivityTopPanelLayout.java")
            self.assertIn("getMetadata().getTotalVisibility() <= 0.01f", tp)
            self.assertIn("backgroundDrawable.setBounds(0, 0, 0, 0);", tp)


class Cg28FixLocksTest(unittest.TestCase):
    """CG28 locks across all 5 tracks:
    Track 1 (Post-Buttons crash/scoping, API 24-29 Base64/Set.of, UDP/FD leaks, network privacy, vault & group call watch),
    Track 2 (DB v9 multi-account isolation, Ghost Read / GMS / Firewall / WebView / Anti-Delete / Forward No-Quote),
    Track 3 (Theme polarity/contrast, Aero badge gating, insets/motion/EditTextBoldCursor, Settings wiring),
    Track 4 (Local Profile Gifts & Visual Cosmetics Studio), and
    Track 5 (Local Fake Chat Sandbox)."""

    def test_cg28_track1_crash_minsdk_privacy_vault_and_calls_locks(self):
        b64 = _read(CORE / "ColgramBase64.java")
        for sym in ("encodeToString(", "decode(", "encodeUrlNoPad("):
            self.assertIn(sym, b64, sym)
        self.assertNotIn("import java.util.Base64", b64)
        self.assertNotIn("java.util.Base64.", b64)
        self.assertNotIn("import android.util.Base64", b64)
        self.assertNotIn("android.util.Base64.", b64)

        udp = _read(CORE / "SocksUdpRelay.java")
        for sym in ("buildUdpPacket(", "sendTo(byte[]"):
            self.assertIn(sym, udp, sym)

        sub = _read(CORE / "ColgramSubscriptionStore.java")
        self.assertIn("getStableAndroidWebUa()", sub)
        self.assertNotIn("Colgram/Subscription", sub)

        brp = _read(CORE / "ColgramBrowserRoutePolicy.java")
        for sym in ("usesSystemTunnel", "isRouteAllowed"):
            self.assertIn(sym, brp, sym)

        br = _read(TEMPLATES / "ColgramBrowserRoutes.java")
        for sym in ("setRequestedWithHeaderOriginAllowList", "REQUESTED_WITH_HEADER_ALLOW_LIST"):
            self.assertIn(sym, br, sym)

        sp = _read(CORE / "ColgramSecurityPolicy.java")
        self.assertIn("boolean blockWebRtc", sp)

        http = _read(CORE / "ColgramHttp.java")
        self.assertIn("isExternalAnonymizingVpnActive()", http)

        ai_cfg = _read(CORE / "ColgramAiConfig.java")
        self.assertIn("ColgramBase64", ai_cfg)

        am = _read(CORE / "ColgramAccountManager.java")
        self.assertNotIn("|colgram_vault_v1", am)

        pbs = _read(CORE / "ColgramPostButtonsStore.java")
        self.assertIn("bot_record_global_u", pbs)

        pbb = _read(TEMPLATES / "ColgramPostButtonsBridge.java")
        self.assertIn("clearAllForAccount(", pbb)

        pbp = _read(SCRIPTS / "post_buttons_patches.py")
        for sym in ("// colgram-post-buttons-badge-deferred", "slowModeButton != null"):
            self.assertIn(sym, pbp, sym)

        crp = _read(SCRIPTS / "call_route_patches.py")
        for sym in ("COLGRAM_GROUP_CALL_ROUTE_PREFLIGHT", "COLGRAM_GROUP_CALL_ROUTE_WATCH"):
            self.assertIn(sym, crp, sym)

        vp = _read(SCRIPTS / "verify-privacy.py")
        self.assertIn("Colgram/Subscription", vp)

    def test_cg28_track2_db_v9_ghost_protocol_and_antidelete_locks(self):
        db = _read(CORE / "ColgramDatabase.java")
        for sym in ("DATABASE_VERSION = 10;", "accountDialogKey(", "accountMsgKey("):
            self.assertIn(sym, db, sym)

        hh = _read(CORE / "ColgramHookHandler.java")
        for sym in (
            "purgeMessagesFromDiskOnly(acc, dialogId, toPurge)",
            "unmarkDialogDeleted(",
            "editHistoryExecutor",
        ):
            self.assertIn(sym, hh, sym)

        nc = _read(CORE / "ColgramNotificationCenter.java")
        for sym in ("VISIBILITY_PRIVATE", '"currentAccount"'):
            self.assertIn(sym, nc, sym)

        cfg = _read(CORE / "ColgramConfig.java")
        for sym in ("isFakeChatEnabled()", "setFakeChatEnabled(boolean", "ColgramLocalProfileStore.init("):
            self.assertIn(sym, cfg, sym)

        pp = _read(SCRIPTS / "cg28_privacy_protocol_patches.py")
        for sym in (
            "TL_stories_incrementStoryViews",
            "RECAPTCHA_FAILED_PRIVACY_BLOCKED",
            "shouldBlockBotLocation",
            "// colgram-cg28-allow-manual-clear",
            "// colgram-cg28-no-active-channel-tombstone",
        ):
            self.assertIn(sym, pp, sym)

    def test_cg28_track3_track4_track5_ui_local_profile_and_fake_chat_locks(self):
        aero = _read(TEMPLATES / "ColgramAeroStyler.java")
        self.assertIn("Palette resolve(Theme.ResourcesProvider", aero)

        sb = _read(CORE / "ColgramSettingsBackup.java")
        for sym in ('"colgram_local_profile"', "ColgramLocalProfileStore.reloadFromDisk("):
            self.assertIn(sym, sb, sym)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "ColgramLocalProfileActivity",
            "ColgramFakeChatListActivity",
            "Спец. настройки профиля и подарки",
            "Локальный фейк-чат (Песочница)",
        ):
            self.assertIn(sym, csa, sym)

        ap = _read(SCRIPTS / "apply-patches.py")
        for sym in (
            "inject_cg28_visual_ui_patches",
            "cg28_privacy_protocol_patches",
            "cg28_local_profile_patches",
            "cg28_fake_chat_patches",
        ):
            self.assertIn(sym, ap, sym)

        lps = _read(CORE / "ColgramLocalProfileStore.java")
        for sym in ('PREFS_NAME = "colgram_local_profile"', "exportAccountJson(", "importAccountJson("):
            self.assertIn(sym, lps, sym)
        self.assertNotIn("import org.telegram.", lps)
        self.assertNotIn("import org.json.", lps)
        self.assertNotIn("java.util.Base64", lps)

        lph = _read(TEMPLATES / "ColgramLocalProfileHelper.java")
        for sym in ("isLocalGift(", "isLocalSlug(", "mergeIntoGiftsList(", "colgram_local_"):
            self.assertIn(sym, lph, sym)

        lpa = _read(TEMPLATES / "ColgramLocalProfileActivity.java")
        for sym in ("class ColgramLocalProfileActivity extends BaseFragment", "Локально · видите только вы"):
            self.assertIn(sym, lpa, sym)
        self.assertNotIn("Toast.makeText", lpa)
        self.assertNotIn("AlertDialog.Builder", lpa)

        lpp = _read(SCRIPTS / "cg28_local_profile_patches.py")
        for sym in ("colgramOfflineDrawable", "setColgramAllowNonPremium", "isLocalGift"):
            self.assertIn(sym, lpp, sym)

        fcs = _read(CORE / "ColgramFakeChatStore.java")
        for sym in (
            'DB_NAME = "colgram_fake_chats.db"',
            "SYNTHETIC_PEER_BASE = 9_000_000_000_000L",
            'MEDIA_ROOT_DIR = "colgram_fake_chat_media"',
        ):
            self.assertIn(sym, fcs, sym)
        self.assertNotIn("import org.telegram.", fcs)
        self.assertNotIn("import org.json.", fcs)
        self.assertNotIn("import java.util.Base64", fcs)
        self.assertNotIn("java.util.Base64.", fcs)

        for name in ("ColgramFakeChatListActivity.java", "ColgramFakeChatActivity.java"):
            txt = _read(TEMPLATES / name)
            self.assertNotIn("Toast.makeText", txt, name)
            self.assertNotIn("AlertDialog.Builder", txt, name)
        fca = _read(TEMPLATES / "ColgramFakeChatActivity.java")
        for sym in ("openThread(", "openForUser("):
            self.assertIn(sym, fca, sym)

        fcp = _read(SCRIPTS / "cg28_fake_chat_patches.py")
        for sym in ("colgram_open_fake_chat = 197", "ColgramConfig.isFakeChatEnabled()", "Открыть в фейк-чате"):
            self.assertIn(sym, fcp, sym)

        if os.name == "nt":
            for tpl_name in (
                "ColgramLocalProfileHelper.java",
                "ColgramLocalProfileActivity.java",
                "ColgramFakeChatListActivity.java",
                "ColgramFakeChatActivity.java",
            ):
                raw = (TEMPLATES / tpl_name).read_bytes()
                crlf = raw.count(b"\r\n")
                lf_only = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or lf_only == 0, f"mixed EOL in {tpl_name}")

        if (TG_SRC / "TMessagesProj").is_dir():
            th = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java")
            self.assertIn("boolean isDarkOutCur = customSurf != 0", th)
            self.assertIn("boolean darkOutEff = customSurface != 0", th)

            dc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java")
            self.assertIn("boolean useAeroBadgeBg = paint.getShader() == null", dc)

            cm = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
            self.assertIn("TL_stories_incrementStoryViews", cm)
            self.assertIn('installer = "";\n            regId = "";', cm)

            ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            self.assertIn("colgram_open_fake_chat = 197", ca)
            self.assertIn("org.telegram.ui.ColgramEditHistorySheet.show(\n                    getParentActivity(),\n                    currentAccount,", ca)

            se = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/SelectAnimatedEmojiDialog.java")
            self.assertIn("setColgramAllowNonPremium(boolean allow)", se)

            vh = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Components/voip/VoIPHelper.java")
            self.assertIn("// COLGRAM_GROUP_CALL_ROUTE_PREFLIGHT", vh)

            vs = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPService.java")
            self.assertIn("// COLGRAM_GROUP_CALL_ROUTE_WATCH", vs)

    def test_cg28_bg_metered_traffic_diet_locks(self):
        boot = _read(CORE / "ColgramBootJobService.java")
        self.assertIn("shouldSuppressBackgroundCellularCatalog(", boot)
        self.assertIn("suppressBgCellularCatalog", boot)

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "shouldSuppressBackgroundCellularCatalogWork(",
            "isBackgroundCellularCatalogSuppressed()",
            "decodeFeedBytesMaybeGzip(",
            "Accept-Encoding: gzip",
            '"Accept-Encoding", "gzip"',
            "GZIPInputStream",
        ):
            self.assertIn(sym, pm, sym)
        self.assertNotIn("Accept-Encoding: identity", pm)
        self.assertNotIn('"Accept-Encoding", "identity"', pm)

        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        self.assertIn("shouldSkipBackgroundCellularBulkDnsRefresh(", ws)

        doh = _read(CORE / "ColgramDohResolver.java")
        self.assertIn("shouldSkipBulkPrefetchOnBackgroundCellular(", doh)

        pp = _read(SCRIPTS / "cg28_privacy_protocol_patches.py")
        for sym in (
            "def _patch_bg_metered_traffic_diet(",
            "isColgramBackgroundMeteredDietActive()",
            "colgramReevaluatePriorityQueues()",
            "colgramBgMetered && operation.getPriority() <= PRIORITY_VALUE_LOW",
            "!ApplicationLoader.mainInterfacePaused && shortPollChannels.size() != 0",
            "!ApplicationLoader.mainInterfacePaused && shortPollOnlines.size() != 0",
            "!ApplicationLoader.mainInterfacePaused && pollsToCheckSize > 0",
            "long colgramHotCap =",
        ):
            self.assertIn(sym, pp, sym)

        if (TG_SRC / "TMessagesProj").is_dir():
            dc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java")
            self.assertIn("public static boolean isColgramBackgroundMeteredDietActive()", dc)
            self.assertIn("// colgram-cg47-antidelete-bg-dl-seal", dc)
            self.assertIn("boolean colgramBgDiet = isColgramBackgroundMeteredDietActive();", dc)
            self.assertIn("public boolean isColgramStoryTrafficBlocked() {\n        if (isColgramBackgroundMeteredDietActive())", dc)

            flpq = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java")
            self.assertIn("else if (colgramBgMetered && operation.getPriority() <= PRIORITY_VALUE_LOW)", flpq)

            fl = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
            self.assertIn("public void colgramReevaluatePriorityQueues()", fl)

            flo = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java")
            self.assertIn("if (boost && DownloadController.isColgramBackgroundMeteredDietActive())", flo)

            la = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java")
            self.assertIn("// colgram-bg-diet-pause-queues", la)
            self.assertIn("// colgram-bg-diet-resume-queues", la)

            mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
            self.assertIn("long colgramHotCap =", mc)
            self.assertIn("// colgram-cg45-responsive-short-poll", mc)
            self.assertIn("if (colgramPollActive && shortPollChannels.size() != 0)", mc)
            self.assertIn("!ApplicationLoader.mainInterfacePaused", mc)
            self.assertIn("!ApplicationLoader.mainInterfacePaused && pollsToCheckSize > 0", mc)

            nc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java")
            self.assertIn("messageObject.getDocument().size <= 128L * 1024L", nc)


class Cg29FixLocksTest(unittest.TestCase):
    """CG29 real-device bugfix locks:
    1. Infinite 'Updating...' fix (native TCP_INFO retransmit threshold >=6/backoff>=4, resilient
       keepalive & Main DC stall quiet window, stageQueue serialization for sync RPCs, 4s
       checkConnection debounce, MessagesController resetDialogs error recovery + 35s watchdog).
    2. Default bottom bar hides Calls + Contacts by default (clean 4-tab layout, toggleable ON).
    3. VPN-less Telegram & Colgram versions loading (RFC 1928 ATYP=3 SOCKS5 in ColgramHttp,
       direct native multi-split SNI fallback, no catalog-slot starvation for non-proxyHop HTTPS,
       GitHub releases.atom & tags.atom zero-rate-limit fallbacks).
    4. Proxy list working-proxy persistence (no lastCheckAt=0 wipe on transient link events,
       no proxyListLoaded=false runtime wipe, synchronous hydrateStockProxyListNow on open/resume)."""

    def test_cg29_infinite_updating_and_connectivity_locks(self):
        c_src = _read(ROOT / "colgram-core/src/main/cpp/colgram_desync.c")
        self.assertIn("((ti.tcpi_retransmits >= 6 && ti.tcpi_backoff >= 6) || ti.tcpi_retransmits >= 7)", c_src)
        self.assertNotIn("ti.tcpi_retransmits >= 3", c_src)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "ACTIVE_KEEPALIVE_IDLE_SEC = 28;",
            "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "WIFI_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "LIVE_MAIN_DC_RX_FRESHNESS_MS = 45_000L;",
            "LIVE_MAIN_DC_MAX_PENDING_TX_MS = 20_000L;",
            "MAIN_DC_STALLED_REAP_QUIET_RX_MS = 20_000L;",
            "boolean isCatalogProbeSession = (call == null) && proxyHop;",
        ):
            self.assertIn(sym, dpi, sym)

        cg24 = _read(SCRIPTS / "cg24_sync_auth_patches.py")
        self.assertIn(
            'marker="|| object instanceof TLRPC.TL_messages_readEncryptedHistory;\\n    }"',
            cg24,
        )

        cg29 = _read(SCRIPTS / "cg29_fixes_patches.py")
        for sym in (
            "colgramLastInstantConnCheckMs",
            "colgramGettingDifferenceSinceMs",
            "recovered stalled getDifference (>35s in Updating)",
            "hydrateStockProxyListNow()",
        ):
            self.assertIn(sym, cg29, sym)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("cg29_fixes_patches", ap)

        if (TG_SRC / "TMessagesProj").is_dir():
            cm = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
            self.assertIn("colgramWakeNow - colgramLastInstantConnCheckMs >= 4_000L", cm)
            inst_fn = _extract_method(cm, "private static boolean colgramIsInstantSendRequest(")
            self.assertNotIn("TL_updates_getDifference", inst_fn)
            self.assertNotIn("TL_messages_getDialogs", inst_fn)

            mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
            self.assertIn("recovered stalled getDifference (>35s in Updating)", mc)
            self.assertIn("Utilities.stageQueue.postRunnable(this::loadCurrentState, 2000);", mc)

    def test_cg29_bottom_bar_calls_and_contacts_default_off_locks(self):
        pol = _read(CORE / "ColgramBottomBarPolicy.java")
        for sym in (
            "DEFAULT_DISABLED_NATIVE_KEYS_SERIALIZED = KEY_CONTACTS + \",\" + KEY_CALLS;",
            "DEFAULT_DISABLED_NATIVE_KEYS;",
            "public static boolean isDefaultDisabled(String key)",
        ):
            self.assertIn(sym, pol, sym)

        cfg = _read(TEMPLATES / "ColgramBottomBarConfig.java")
        for sym in (
            "ColgramBottomBarPolicy.DEFAULT_DISABLED_NATIVE_KEYS",
            "bottom_bar_user_customized",
            "bottom_bar_cg29_default_migrated",
            "Стандартно · Чаты, Новости, Настройки, Профиль",
        ):
            self.assertIn(sym, cfg, sym)

    def test_cg29_vpnless_versions_and_proxy_persistence_locks(self):
        http = _read(CORE / "ColgramHttp.java")
        for sym in (
            "openViaSocks5(",
            "openDirectWithNativeDesync(",
            "acceptHeaderForUrl(",
            "application/vnd.github+json",
            "ColgramSocks5Codec.requestConnectHost(",
            "ColgramNativeDesync.createEngineSslSocketFactory()",
            "isRateLimitedGithubApi(",
        ):
            self.assertIn(sym, http, sym)

        up_pol = _read(CORE / "ColgramUpdatePolicy.java")
        for sym in (
            "parseGithubAtomEntries(",
            "isColgramAppReleaseTag(",
            "expectedReleaseApkName(",
            "buildGithubReleaseAssetUrl(",
        ):
            self.assertIn(sym, up_pol, sym)

        upd = _read(CORE / "ColgramUpdater.java")
        for sym in ("/releases.atom", "/tags.atom", "parseGithubAtomEntries("):
            self.assertIn(sym, upd, sym)

        ver = _read(TEMPLATES / "ColgramVersionsActivity.java")
        for sym in (
            "fetchReleasesFromAtomFallback(",
            "fetchUpstreamTagsFromAtomFallback(",
            "/releases.atom",
            "/tags.atom",
        ):
            self.assertIn(sym, ver, sym)

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "public static void hydrateStockProxyListNow()",
            "hydrateExistingStockRuntimeStatus(",
            "REMEMBERED_VALID_MS = 1_800_000L;",
            "proxy.catalogProtocolAt = 0L;",
        ):
            self.assertIn(sym, pm, sym)
        upd_sc = _extract_method(pm, "private static void updateSharedConfigProxyState(")
        self.assertNotIn("loaded.setBoolean(null, false);", upd_sc)

        if os.name == "nt":
            for tpl_name in ("ColgramBottomBarConfig.java", "ColgramVersionsActivity.java"):
                raw = (TEMPLATES / tpl_name).read_bytes()
                crlf = raw.count(b"\r\n")
                lf_only = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or lf_only == 0, f"mixed EOL in {tpl_name}")

        if (TG_SRC / "TMessagesProj").is_dir():
            pl = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java")
            self.assertIn("org.colgram.core.ColgramProxyManager.hydrateStockProxyListNow();", pl)


class Cg30FixLocksTest(unittest.TestCase):
    """CG30 permanent regression locks covering all 7 pillars:
    1. Transport / SOCKS5 framing / native desync / urltest & gzip HTTP.
    2. Mode-A bypass-first proxy discovery / Updating watchdog / Defender / 1536 MB cap / background power.
    3. Wallpaper ALPHA_8 / SpamGuard LRU / LTE-tiered media concurrency & story Wi-Fi gate.
    4. Archive-escape elimination / per-folder local pins (f0/f1) / resetDialogs sync recovery.
    5. Active-only & per-account notification policy + zero-phone UI.
    6. 1:1 Stealth FakeChats + 3-dot overflow stealth sender switch.
    7. 1:1 Local Profile Gifts + StarGiftSheet local-only actions.
    """

    def test_cg30_pillar1_transport_socks5_desync_urltest_locks(self):
        c_src = _read(ROOT / "colgram-core/src/main/cpp/colgram_desync.c")
        for sym in (
            "((ti.tcpi_retransmits >= 6 && ti.tcpi_backoff >= 6) || ti.tcpi_retransmits >= 7)",
            "int keepidle = 120;",
            "int keepintvl = 10;",
            "int keepcnt = 4;",
            "int user_timeout = 35000;",
        ):
            self.assertIn(sym, c_src, sym)

        ipr = _read(CORE / "ColgramInitialPacketReader.java")
        for sym in ("isCompleteSocks5Frame(", "nonTlsShortIdleMs"):
            self.assertIn(sym, ipr, sym)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "isSessionEffectivelyStalled(",
            "MAIN_DC_STALLED_REAP_QUIET_RX_MS = 20_000L;",
            "MAX_WORKER_POOL_THREADS = 24;",
            "MAX_HANDSHAKE_POOL_THREADS = 32;",
            "MAX_DIAL_RACE_THREADS = 96;",
            "MAX_SYSTEM_WIDE_WORKER_THREADS = 512;",
            "CATALOG_BYPASS_PASSIVE_CAP = 6;",
            "CATALOG_BYPASS_MANUAL_CAP = 12;",
            "ACTIVE_KEEPALIVE_IDLE_SEC = 28;",
            "ECO_KEEPALIVE_IDLE_SEC = 90;",
            "DOZE_KEEPALIVE_IDLE_SEC = 150;",
            "resolveHandoffHeaderDc(",
            "selectRawMtprotoReplayLanes(",
        ):
            self.assertIn(sym, dpi, sym)

        wss = _read(CORE / "ColgramTelegramWsBridge.java")
        for sym in (
            "CELLULAR_PREWARM_TTL_MS = 90_000L;",
            "CELLULAR_PREWARM_REFRESH_MS = 120_000L;",
            "CELLULAR_PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4};",
            "CELLULAR_PRIMARY_EDGE_HOSTS",
            "isSocketTcpStalled(",
        ):
            self.assertIn(sym, wss, sym)

        pb = _read(CORE / "ColgramProfileBuilder.java")
        for sym in ('"10m"', "150", "interrupt_exist_connections"):
            self.assertIn(sym, pb, sym)

        http = _read(CORE / "ColgramHttp.java")
        for sym in ("Accept-Encoding", "gzip", "GZIPInputStream"):
            self.assertIn(sym, http, sym)

    def test_cg30_pillar2_mode_a_bypass_watchdog_defender_bg_locks(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "shouldPreferBypassForProtocolProbe(",
            "shouldPreferBypassForBackgroundProbe(",
            "shouldExtendBackgroundGraceDrain(",
            "computeAutoCatalogCooldownMs(",
            "evaluateUpdatingWatchdog(",
            "COLD_START_SWEEP_GRACE_MS",
            "SWEEP_BYPASS_SLOTS",
        ):
            self.assertIn(sym, pm, sym)

        gpp = _read(CORE / "ColgramGuestProxyProbe.java")
        for sym in ("shouldPreferLocalBypass(", "releaseIdleConnection()"):
            self.assertIn(sym, gpp, sym)

        sd = _read(CORE / "ColgramSecurityDefender.java")
        self.assertIn("shouldProbeL3InDefender(", sd)

        fgs = _read(CORE / "ColgramForegroundService.java")
        for sym in (
            "SCREEN_OFF_HEARTBEAT_MS = 600_000L;",
            "HUMAN_DOZE_KEEPALIVE_INTERVAL_MS = 60L * 60L * 1000L;",
            "cancelDozeKeepalive(",
        ):
            self.assertIn(sym, fgs, sym)

        sc = _read(CORE / "ColgramShieldConfig.java")
        for sym in ("DEFAULT_STORAGE_HARD_CAP_MB = 1536;", "colgram_shield_cg30_cap_1536_v1"):
            self.assertIn(sym, sc, sym)

        ce = _read(CORE / "ColgramStorageCapEnforcer.java")
        for sym in ("CELLULAR_YOUNG_FILE_GRACE_MS", "effectiveYoungFileGraceMs("):
            self.assertIn(sym, ce, sym)

    def test_cg30_pillar3_wallpaper_spamguard_lte_media_locks(self):
        wp = _read(CORE / "ColgramWallpaper.java")
        self.assertIn("ALPHA_8", wp)

        br = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        self.assertIn("recordSenderBurstVerdict(", br)

        p30 = _read(SCRIPTS / "cg30_perf_battery_patches.py")
        for sym in ("def apply_cg30_perf_battery_patches(", "setIndeterminateAnimation(false)"):
            self.assertIn(sym, p30, sym)

        uip = _read(SCRIPTS / "ui_premium_patches.py")
        for sym in ("isStoryQualityFullOnAccount", "ApplicationLoader.isConnectedToWiFi()"):
            self.assertIn(sym, uip, sym)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("cg30_perf_battery_patches", ap)

        if (TG_SRC / "TMessagesProj").is_dir():
            flo = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java")
            self.assertIn("req.cdn_supported = colgramIsCdnAllowed();", flo)
            self.assertIn("boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();", flo)
            fl = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
            self.assertIn("long colgramLargeQueueThreshold = ApplicationLoader.isConnectedToWiFi() ? (2L * 1024L * 1024L) : (20L * 1024L * 1024L);", fl)
            fpq = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java")
            self.assertIn("boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()", fpq)
            il = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java")
            self.assertIn("int colgramHttpTaskCap = ApplicationLoader.isConnectedToWiFi() ? 10 : 6;", il)
            theme = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java")
            self.assertIn("setIndeterminateAnimation(false)", theme)

    def test_cg30_pillar4_archive_pins_and_reset_dialogs_locks(self):
        arc = _read(SCRIPTS / "cg30_archive_pin_patches.py")
        for sym in (
            "def apply_cg30_archive_pin_patches(",
            "colgramLocalPins_f0",
            "colgramLocalPins_f1",
            "colgramLocalPinsMigratedV2",
            "colgramClearLocalPin(",
            "colgramReapplyLocalPinsForFolder(",
            "colgramServerPinCap(",
            "isUnknownDialog(",
            "colgramRecoverResetDialogsStorageError()",
        ):
            self.assertIn(sym, arc, sym)

        cg29 = _read(SCRIPTS / "cg29_fixes_patches.py")
        for sym in ("colgramResetDialogsSinceMs", "colgramResetDialogsGen", "colgramRecoverResetDialogsStorageError"):
            self.assertIn(sym, cg29, sym)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("cg30_archive_pin_patches", ap)

        if (TG_SRC / "TMessagesProj").is_dir():
            mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
            for sym in ("colgramLocalPins_f0", "colgramLocalPins_f1", "colgramClearLocalPin(", "colgramRecoverResetDialogsStorageError()"):
                self.assertIn(sym, mc, sym)
            ms = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
            self.assertIn("public boolean isUnknownDialog(long dialogId)", ms)

    def test_cg30_pillar5_multi_account_notifications_locks(self):
        np = _read(CORE / "ColgramNotificationPrefs.java")
        for sym in (
            "KEY_ALL_ACCOUNTS_NOTIFICATIONS",
            "KEY_MUTED_ACCOUNT_KEYS",
            "syncAllAccountsFromLegacy(",
            "shouldAllowAccountNotifications(",
            "formatAccountsSummary()",
        ):
            self.assertIn(sym, np, sym)

        nc_core = _read(CORE / "ColgramNotificationCenter.java")
        for sym in ("cancelNotificationsForAccount(", "POSTED_ACCOUNT_BY_NOTIF_ID"):
            self.assertIn(sym, nc_core, sym)

        n30 = _read(SCRIPTS / "cg30_account_notifications_patches.py")
        for sym in (
            "def apply_cg30_account_notifications_patches(",
            "isAccountNotificationAllowed(",
            "syncAllAccountsNotificationsState()",
        ):
            self.assertIn(sym, n30, sym)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("cg30_account_notifications_patches", ap)

        if (TG_SRC / "TMessagesProj").is_dir():
            nc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java")
            self.assertIn("public static boolean isAccountNotificationAllowed(int account)", nc)
            self.assertIn("public static void syncAllAccountsNotificationsState()", nc)

    def test_cg30_pillar6_stealth_fakechat_and_3dot_switch_locks(self):
        store = _read(CORE / "ColgramFakeChatStore.java")
        for sym in (
            "isStealthModeEnabled(",
            "isDirectorMenuItemEnabled(",
            "shouldUseSyntheticProfile()",
            "exportThreadToJson(",
        ):
            self.assertIn(sym, store, sym)

        act = _read(TEMPLATES / "ColgramFakeChatActivity.java")
        for sym in (
            "SUB_TOGGLE_SENDER",
            "SUB_AUTO_REPLY",
            "SUB_STATUS_PROFILE",
            "SUB_EVENT_CALL",
            "SUB_DIRECTOR_TOGGLE",
            "toggleActiveSenderStealthily(",
            "addColoredGap()",
        ):
            self.assertIn(sym, act, sym)

        fp = _read(SCRIPTS / "cg28_fake_chat_patches.py")
        for sym in ("colgram_open_fake_chat", "colgramFromFakeChat"):
            self.assertIn(sym, fp, sym)

        if (TG_SRC / "TMessagesProj").is_dir():
            pa = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java")
            self.assertIn("colgram_open_fake_chat", pa)
            self.assertIn("colgramFromFakeChat", pa)

    def test_cg30_pillar7_local_profile_gifts_and_stargiftsheet_locks(self):
        store = _read(CORE / "ColgramLocalProfileStore.java")
        for sym in (
            "COLLECTIBLE_SHOWCASE_PRESETS",
            "getCosmeticsReadOnly(",
            "getWornThemeGiftReadOnly(",
            "setWearAsTheme(",
            "setHidden(",
            "duplicateGift(",
        ):
            self.assertIn(sym, store, sym)

        helper = _read(TEMPLATES / "ColgramLocalProfileHelper.java")
        for sym in ("PEER_COLOR_CACHE", "toggleLocalGiftWear(", "toggleLocalGiftHidden(", "getLocalGiftVisualKey("):
            self.assertIn(sym, helper, sym)

        act = _read(TEMPLATES / "ColgramLocalProfileActivity.java")
        self.assertIn("showLiveTelegramCatalogSheet", act)

        lp = _read(SCRIPTS / "cg28_local_profile_patches.py")
        for sym in ("StarGiftSheet.java", "colgramVisualKey", "ProfileGiftsContainer.java"):
            self.assertIn(sym, lp, sym)

        if (TG_SRC / "TMessagesProj").is_dir():
            sgs = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarGiftSheet.java")
            self.assertIn("toggleLocalGiftWear", sgs)
            self.assertIn("toggleLocalGiftHidden", sgs)


if __name__ == "__main__":
    unittest.main()

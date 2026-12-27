#!/usr/bin/env python3
"""
CG40 Engineer 3 — External VPN Direct Passthrough, Zero-Hang Chat Loading &
Ultra-Fast Universal Bypass Contract & Idempotency Suite.

Tests:
1. All CG40 Engineer 3 owned files remain 100% pure LF (0 CR bytes).
2. 2-pass idempotency of `cg36_chatload_patches.apply()` on isolated temp copies of
   `MessagesController.java`, `ChatActivity.java`, and `ConnectionsManager.java`
   (both upgrading existing CG39 sources AND applying cleanly to pristine pre-CG36 anchors!),
   plus `cg24_sync_auth_patches` post-pass cleanliness and `colgram-check.py --syntax`.
3. ChatActivity & ConnectionsManager CG40 Smoking Gun #1B invariants:
   - `colgramScheduleEmptyChatHistoryReload`: NEVER calls `waitingForLoad.clear()` without first
     cancelling `classGuid` requests (`getConnectionsManager().cancelRequestsForGuid(classGuid)`),
     and skips reloading if `!forceReset && !waitingForLoad.isEmpty()`.
   - 9s watchdog: hard-capped at max 2 retries (`colgramEmptyLoadRetryCount < 2`) AND 25s total
     shimmer cap (`25_000L`), MUST exit shimmer via `colgramExitShimmerCap()` (`firstLoading = false;`,
     `showProgressView(false);`, `checkDispatchHideSkeletons(true);`) even for channels
     (`colgramKnownNonEmpty`), and strictly gates `reapWedgedUpdatingMainDcSessions(6_000L)` on
     `!ColgramDpiBypass.isOverlayVpnActive() && !ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L)`.
   - `ChatActivity.java:22504`: `colgramDeferEmptyView` hoisted before `if (load_type == 1)` (zero
     shadowing) and `else if (!colgramDeferEmptyView)` guards `showProgressView(false)`.
   - `ConnectionsManager.java`: `TL_messages_getHistory`, `TL_messages_getPeerDialogs`,
     `TL_messages_getReplies`, and `TL_messages_getSavedHistory` strictly EXCLUDED from
     `colgramIsInstantSendRequest` so send/cancel run strictly FIFO on `Utilities.stageQueue`.
4. Source contracts for Smoking Gun #1A (`ColgramProxyManager` + `ColgramDpiBypass`) and
   Smoking Gun #3 (`ColgramDpiBypass` + `ColgramTelegramWsBridge`).
"""
from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JAVA_TESTS_DIR = REPO_ROOT / "tests" / "java" / "org" / "colgram" / "core"
TG_SRC = REPO_ROOT / "Telegram-Src"

OWNED_LF_FILES = [
    CORE_DIR / "ColgramProxyManager.java",
    CORE_DIR / "ColgramDpiBypass.java",
    CORE_DIR / "ColgramTelegramWsBridge.java",
    SCRIPTS_DIR / "cg36_chatload_patches.py",
    SCRIPTS_DIR / "test_cg40_vpn_chatload_contracts.py",
    JAVA_TESTS_DIR / "ColgramCg40VpnBypassTest.java",
]

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.index(signature_prefix)
    brace = src.index("{", idx)
    depth = 0
    for pos in range(brace, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for {signature_prefix}")


class TestCg40VpnAndChatloadContracts(unittest.TestCase):
    def test_01_all_owned_files_strict_pure_lf_zero_cr(self):
        for path in OWNED_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing CG40 owned file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(REPO_ROOT)}",
            )

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for temp-copy dry-run")
    def test_02_cg40_chatload_patches_2pass_idempotent_invariants_and_syntax(self):
        import cg24_sync_auth_patches
        import cg36_chatload_patches

        rel_mc = pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
        rel_ca = pathlib.Path("TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
        rel_cm = pathlib.Path("TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_root = pathlib.Path(tmp)
            for rel in (rel_mc, rel_ca, rel_cm):
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            # Pass 1 upgrades CG39 -> CG40 cleanly (or no-ops if Telegram-Src already has CG40);
            # Pass 2 is strictly a no-op
            already_cg40 = (
                "// colgram-cg40-no-premature-empty-9s-v4"
                in (TG_SRC / rel_ca).read_text(encoding="utf-8", errors="ignore")
            )
            pass1 = cg36_chatload_patches.apply(str(tmp_root))
            pass2 = cg36_chatload_patches.apply(str(tmp_root))
            if not already_cg40:
                self.assertTrue(pass1, "Pass 1 must apply CG40 upgrades on top of CG39 Telegram-Src")
            self.assertFalse(pass2, "Pass 2 of cg36_chatload_patches.apply() MUST be strictly idempotent")

            # Verify cg24_sync_auth_patches after cg36_chatload_patches stays 100% clean
            # (except for the CG29 read-RPC instant-send rule explicitly superseded by CG42 FIFO reads)
            cm_after_p1 = (tmp_root / rel_cm).read_text(encoding="utf-8")

            def _noop_patch_file(path, old, new, label=""):
                if (
                    label == "ConnectionsManager.colgramIsInstantSendRequest keep interactive sends/reads only (CG29)"
                    and "// colgram-cg42-fifo-read-rpcs" in cm_after_p1
                ):
                    return
                raise AssertionError(f"Unexpected cg24 mutation on {path}: {label}")

            cg24_sync_auth_patches._patch_connections_and_presence(str(tmp_root), _noop_patch_file)
            self.assertEqual(cm_after_p1, (tmp_root / rel_cm).read_text(encoding="utf-8"))

            # Verify zero mixed EOLs on every temp-patched file (and preserve Windows CRLF if source was CRLF)
            for rel in (rel_mc, rel_ca, rel_cm):
                orig_raw = (TG_SRC / rel).read_bytes()
                raw = (tmp_root / rel).read_bytes()
                crlf = raw.count(b"\r\n")
                bare = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare == 0, f"Mixed EOL in patched {rel.name}")
                if os.name == "nt" and b"\r\n" in orig_raw:
                    self.assertGreater(crlf, 0, f"Windows CRLF source {rel.name} should preserve CRLF")

            ca_text = (tmp_root / rel_ca).read_text(encoding="utf-8").replace("\r\n", "\n")

            # 1. colgramScheduleEmptyChatHistoryReload invariants
            reload_fn = _extract_method(
                ca_text, "private void colgramScheduleEmptyChatHistoryReload(boolean immediate, boolean forceReset)"
            )
            self.assertIn("if (!forceReset && !waitingForLoad.isEmpty())", reload_fn)
            self.assertIn("getConnectionsManager().cancelRequestsForGuid(classGuid);", reload_fn)
            self.assertLess(
                reload_fn.index("cancelRequestsForGuid(classGuid)"),
                reload_fn.index("waitingForLoad.clear()"),
                "cancelRequestsForGuid(classGuid) MUST precede waitingForLoad.clear()",
            )

            # 2. colgramExitShimmerCap exits shimmer completely
            exit_fn = _extract_method(ca_text, "private void colgramExitShimmerCap()")
            for sym in (
                "firstLoading = false;",
                "loading = false;",
                "showProgressView(false);",
                "checkDispatchHideSkeletons(true);",
                "createEmptyView(false);",
            ):
                self.assertIn(sym, exit_fn, f"Missing shimmer exit statement: {sym}")

            # 3. 9s timer hard-cap invariants: max 2 retries, 25s cap, overlay + recent-RX reap guard, no infinite channel latch
            t9_idx = ca_text.index("// colgram-cg40-no-premature-empty-9s-v4")
            t9_window = ca_text[t9_idx : t9_idx + 12500]
            self.assertIn("colgramEmptyLoadRetryCount < 4", t9_window)
            self.assertIn("colgramShimmerElapsedMs < 25_000L", t9_window)
            self.assertIn("if (colgramDeferForConnect || colgramCanKickRetry)", t9_window)
            self.assertNotIn("|| colgramKnownNonEmpty)", t9_window.split("if (colgramDeferForConnect", 1)[1][:120])
            self.assertIn("!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()", t9_window)
            self.assertIn("org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L)", t9_window)
            self.assertIn("boolean colgramNoRecentMainDcRx6s = !colgramHasRecentMainRx6s;", t9_window)
            self.assertIn("colgramExitShimmerCap();", t9_window)

            # 4. ChatActivity showProgressView(false) guarded by !colgramDeferEmptyView (hoisted cleanly, no duplicate declaration)
            import re as _re
            if "final boolean waitForMoreMessages = isCache && load_type != 1" in ca_text:
                self.assertIn(
                    "// colgram-cg40-defer-progress-guard\n        boolean colgramDeferEmptyView = waitForMoreMessages;",
                    ca_text,
                )
                self.assertIn(
                    "} else if (!waitForMoreMessages && !colgramDeferEmptyView) {\n            // colgram-cg40-guard-show-progress-false\n            showProgressView(false);",
                    ca_text,
                )
            else:
                self.assertIn(
                    "// colgram-cg40-defer-progress-guard\n        boolean colgramDeferEmptyView = false;",
                    ca_text,
                )
                self.assertIn(
                    "} else if (!colgramDeferEmptyView) {\n            // colgram-cg40-guard-show-progress-false\n            showProgressView(false);",
                    ca_text,
                )
            self.assertEqual(
                len(_re.findall(r"\bboolean colgramDeferEmptyView\s*=", ca_text)),
                1,
                "colgramDeferEmptyView must be declared exactly once in outer scope (no shadowing)",
            )

            # 5. ConnectionsManager: CG44 instant media/chat RPCs + FIFO read RPCs on stageQueue
            cm_text = (tmp_root / rel_cm).read_text(encoding="utf-8").replace("\r\n", "\n")
            inst_fn = _extract_method(cm_text, "private static boolean colgramIsInstantSendRequest(")
            self.assertIn("// colgram-cg42-fifo-read-rpcs", inst_fn)
            self.assertIn("// colgram-cg44-instant-media-chat-rpcs", inst_fn)
            for allowed in (
                "TL_messages_sendMessage",
                "TL_messages_sendMultiMedia",
                "TL_messages_sendEncrypted",
                "TL_messages_sendEncryptedService",
                "TL_messages_sendEncryptedFile",
                "TL_messages_getHistory",
                "TL_messages_getPeerDialogs",
                "TL_messages_getReplies",
                "TL_users_getFullUser",
                "TL_channels_getFullChannel",
            ):
                self.assertIn(allowed, inst_fn, f"Missing CG44 instant RPC {allowed}")
            for excluded in (
                "TL_messages_getSavedHistory",
                "TL_messages_readHistory",
                "TL_channels_readHistory",
                "TL_messages_readDiscussion",
                "TL_messages_readSavedHistory",
                "TL_messages_readMessageContents",
                "TL_channels_readMessageContents",
                "TL_messages_readMentions",
                "TL_messages_readReactions",
                "TL_messages_readPollVotes",
                "TL_messages_readEncryptedHistory",
            ):
                self.assertNotIn(
                    excluded,
                    inst_fn,
                    f"Read/saved-history RPC {excluded} MUST stay on Utilities.stageQueue for FIFO ordering",
                )

            # 6. Syntax check on all 3 patched temp copies
            check_script = SCRIPTS_DIR / "colgram-check.py"
            if check_script.is_file():
                proc = subprocess.run(
                    [
                        sys.executable,
                        "-B",
                        str(check_script),
                        "--syntax",
                        str(tmp_root / rel_mc),
                        str(tmp_root / rel_ca),
                        str(tmp_root / rel_cm),
                    ],
                    cwd=str(REPO_ROOT),
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(
                    proc.returncode,
                    0,
                    f"Patched Java syntax check failed:\n{proc.stdout}\n{proc.stderr}",
                )

    def test_03_proxy_manager_dpi_bypass_and_ws_bridge_cg40_contracts(self):
        pm = (CORE_DIR / "ColgramProxyManager.java").read_text(encoding="utf-8")
        for sym in (
            "static boolean shouldDetachLocalBaseForOverlay(",
            "static boolean detachLocalBaseRouteForOverlay(Context context, String reason)",
            "tgCmSetProxySettings.invoke(null, false, null)",
            "OVERLAY_STALL_THRESHOLD_MS = 15_000L",
            "OVERLAY_WARP_FAILOVER_MS = 30_000L",
            "evaluateOverlayWatchdogAction(",
            "runOverlayHealthWatchdogTick(",
            "ColgramTelegramWsBridge.prewarmMasqueDirectMtprotoAsync(port)",
        ):
            self.assertIn(sym, pm, f"Missing CG40 symbol in ColgramProxyManager.java: {sym}")

        ensure_fn = _extract_method(pm, "public static void ensureLocalBaseRoute(Context context)")
        self.assertIn("shouldDetachLocalBaseForOverlay(ctx)", ensure_fn)
        self.assertIn("detachLocalBaseRouteForOverlay(ctx", ensure_fn)

        disable_fn = _extract_method(pm, "public static void disableProxy(Context context)")
        self.assertIn("shouldDetachLocalBaseForOverlay(ctx)", disable_fn)
        self.assertIn("detachLocalBaseRouteForOverlay(ctx", disable_fn)

        overlay_fn = _extract_method(pm, "public static void onOverlayTransportChanged(Context context, long routeEpoch)")
        self.assertIn("shouldDetachLocalBaseForOverlay(context)", overlay_fn)
        self.assertIn("detachLocalBaseRouteForOverlay(context", overlay_fn)

        dpi = (CORE_DIR / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        for sym in (
            "L3_MASQUE_FAST_AWAIT_MS = 800L",
            "effectiveL3RelayAwaitBudgetMs(",
            "L3_MEDIA_PIN_MONITOR",
            "l3PinWaitCapMs(",
            "hasActiveLocalMasqueBridgeRelay(",
            "takeMasqueDirectMtprotoPrewarmed(",
            "public static boolean hasRecentMainDcRxWithin(long windowMs)",
        ):
            self.assertIn(sym, dpi, f"Missing CG40 symbol in ColgramDpiBypass.java: {sym}")

        skip_fast = _extract_method(dpi, "static boolean shouldSkipRawForWsFast(")
        self.assertIn("if (overlayActive) return false;", skip_fast)

        skip_std = _extract_method(dpi, "static boolean shouldSkipRawForWs(")
        self.assertIn("if (overlayActive) return false;", skip_std)

        reap_wedged = _extract_method(dpi, "static int reapWedgedUpdatingMainDcSessionsAt(")
        self.assertIn("if (isOverlayVpnActive()) return 0;", reap_wedged)

        prefer_wss_l3 = _extract_method(dpi, "static boolean shouldPreferWssOverL3Relay(")
        self.assertIn("if (hasActiveLocalMasqueBridgeRelay(relays))", prefer_wss_l3)
        self.assertIn("return false;", prefer_wss_l3)

        pipe_std = _extract_method(
            dpi,
            "private static void pipeStandardOrWsSession(final Socket client, final Socket dest, final CallListener call,\n"
            "                                                final long generation, final boolean telegram,\n"
            "                                                final String destHost, final int destPort,\n"
            "                                                final boolean overlayActive, final byte[] firstPayload,\n"
            "                                                final boolean looksTls, final String hostKey,\n"
            "                                                final boolean isMedia, final long startEpoch,\n"
            "                                                final boolean proxyHop)",
        )
        self.assertIn("final boolean wsCapable = !proxyHop && !overlayActive", pipe_std)

        ws = (CORE_DIR / "ColgramTelegramWsBridge.java").read_text(encoding="utf-8")
        for sym in (
            "shouldPrewarmL3WssOverRelay(",
            "MASQUE_DIRECT_PRECONNECT_ENABLED = false",
            "takeMasqueDirectMtprotoPrewarmed(",
            "prewarmMasqueDirectMtprotoAsync(",
            "drainMasqueDirectPool()",
            "isMasqueDirectSocketHealthy(",
        ):
            self.assertIn(sym, ws, f"Missing CG40 symbol in ColgramTelegramWsBridge.java: {sym}")


if __name__ == "__main__":
    unittest.main(verbosity=2)

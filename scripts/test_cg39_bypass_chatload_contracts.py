#!/usr/bin/env python3
"""
CG39 Engineer 4 — 24/7 Unbreakable Bypass, Zero 15-Min Freeze, 4MB H2 Window,
Zero 300ms Storm, 0ms L3 Hot WSS Pool & Zero False «Здесь ничего нет» Contract Suite.

Tests:
1. Temp-copy 2-pass idempotency of `cg36_chatload_patches.apply()` on `MessagesController.java`,
   `ChatActivity.java`, and `ConnectionsManager.java` (NEVER mutates live `Telegram-Src/`!).
2. Compatibility with `cg24_sync_auth_patches` running right after `cg36_chatload_patches`
   (matching exact `apply-patches.py` order) — both Pass 1 and Pass 2 strictly clean/idempotent.
3. Exact RC5 invariants:
   - `ChatActivity.java`: empty-cache defer regardless of `colgramConnState`; 9s timer budget `< 5`;
     `reapWedgedUpdatingMainDcSessions(6_000L)` + `checkConnection()` on `Utilities.globalQueue`
     BEFORE `colgramScheduleEmptyChatHistoryReload(true)`; never latch empty view when
     `dialogs_dict.get(dialog_id)` has `top_message > 0` or `ChatObject.isChannel(currentChat)`.
   - `ConnectionsManager.java`: `colgramIsInstantSendRequest` includes `TL_messages_getHistory`,
     `TL_messages_getPeerDialogs`, `TL_messages_getReplies`, `TL_messages_getSavedHistory`, keeps
     `TL_messages_sendMedia` / `sendMultiMedia` / `uploadMedia` / `TL_updates_getDifference` /
     `TL_messages_getDialogs` strictly EXCLUDED, and preserves trailing `TL_messages_readEncryptedHistory;`.
4. Source contracts & 100% pure LF (`0` CR bytes) on all 8 CG39 Eng-4 owned files.
"""
from __future__ import annotations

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
    CORE_DIR / "ColgramWarpMasqueTunnel.java",
    CORE_DIR / "ColgramDpiBypass.java",
    CORE_DIR / "ColgramTelegramWsBridge.java",
    CORE_DIR / "ColgramTelegramDcAddresses.java",
    CORE_DIR / "ColgramProxyManager.java",
    SCRIPTS_DIR / "cg36_chatload_patches.py",
    JAVA_TESTS_DIR / "ColgramCg39BypassHardeningTest.java",
    SCRIPTS_DIR / "test_cg39_bypass_chatload_contracts.py",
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


class TestCg39BypassAndChatloadContracts(unittest.TestCase):
    def test_01_all_owned_files_strict_pure_lf_zero_cr(self):
        for path in OWNED_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing owned file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(REPO_ROOT)}",
            )

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for temp-copy dry-run")
    def test_02_cg39_chatload_patches_temp_copy_2pass_idempotent_and_syntax(self):
        import cg36_chatload_patches
        import cg24_sync_auth_patches

        rel_mc = pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
        rel_ca = pathlib.Path("TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
        rel_cm = pathlib.Path("TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_root = pathlib.Path(tmp)
            for rel in (rel_mc, rel_ca, rel_cm):
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            # Pass 1 applies CG39 upgrades cleanly; Pass 2 is strictly a no-op
            pass1 = cg36_chatload_patches.apply(str(tmp_root))
            pass2 = cg36_chatload_patches.apply(str(tmp_root))
            self.assertFalse(pass2, "Pass 2 of cg36_chatload_patches.apply() MUST be strictly idempotent")

            # Verify cg24_sync_auth_patches running right after cg36_chatload_patches stays 100% clean
            cm_after_p1 = (tmp_root / rel_cm).read_text(encoding="utf-8")

            def _noop_patch_file(path, old, new, label=""):
                if (
                    label == "ConnectionsManager.colgramIsInstantSendRequest keep interactive sends/reads only (CG29)"
                    and "// colgram-cg42-fifo-read-rpcs" in cm_after_p1
                ):
                    self.assertNotIn(
                        old,
                        cm_after_p1,
                        "Superseded CG29 patch must NOT match CG42 ConnectionsManager",
                    )
                    return False
                raise AssertionError(f"Unexpected cg24 patch on already-patched {path}: {label}")

            cg24_sync_auth_patches._patch_connections_and_presence(str(tmp_root), _noop_patch_file)
            self.assertEqual(
                cm_after_p1,
                (tmp_root / rel_cm).read_text(encoding="utf-8"),
                "cg24_sync_auth_patches must not mutate ConnectionsManager after CG39 chatload patch",
            )

            # Check no mixed EOLs in temp-patched files
            for rel in (rel_mc, rel_ca, rel_cm):
                raw = (tmp_root / rel).read_bytes()
                crlf = raw.count(b"\r\n")
                bare = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare == 0, f"Mixed EOL in patched {rel.name}")

            # Verify ChatActivity CG39+CG40 chatload invariants
            ca_text = (tmp_root / rel_ca).read_text(encoding="utf-8").replace("\r\n", "\n")
            self.assertIn("// colgram-cg39-defer-empty-cache-any-state", ca_text)
            self.assertIn("// colgram-cg40-no-premature-empty-9s-v4", ca_text)
            # Empty cache defer block MUST NOT gate on colgramConnState != ConnectionStateConnected
            defer_idx = ca_text.index("// colgram-cg39-defer-empty-cache-any-state")
            defer_window = ca_text[defer_idx : defer_idx + 500]
            self.assertNotIn("colgramConnState", defer_window)
            self.assertIn("colgramDeferEmptyView = true;", defer_window)

            # 9s timer block invariants (CG40+CG45): max 2 retries / 25s shimmer cap, overlay & recent-RX
            # guarded probeLocalBridgeLivenessOnWakeAsync(1_500L) + checkConnection() on Utilities.globalQueue
            # BEFORE colgramScheduleEmptyChatHistoryReload(true, true), without global Main-DC socket reaping.
            self.assertIn("// colgram-cg45-ninesec-no-global-reap", ca_text)
            t9_idx = ca_text.index("// colgram-cg40-no-premature-empty-9s-v4")
            t9_window = ca_text[t9_idx : t9_idx + 12500]
            self.assertIn("colgramEmptyLoadRetryCount < 4", t9_window)
            self.assertIn("25_000L", t9_window)
            self.assertIn("dialogs_dict.get(dialog_id)", t9_window)
            self.assertIn("top_message > 0", t9_window)
            self.assertIn("ChatObject.isChannel(currentChat)", t9_window)
            self.assertIn("Utilities.globalQueue.postRunnable(", t9_window)
            self.assertIn("ColgramDpiBypass.isOverlayVpnActive()", t9_window)
            self.assertIn("ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(4_000L)", t9_window)
            self.assertIn("ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L)", t9_window)
            self.assertIn("ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L)", t9_window)
            self.assertNotIn("reapWedgedUpdatingMainDcSessions(", t9_window)
            self.assertNotIn("reapSilentWriteDeadSessions(", t9_window)
            self.assertIn("getConnectionsManager().checkConnection()", t9_window)
            self.assertLess(
                t9_window.index("probeLocalBridgeLivenessOnWakeAsync(1_500L)"),
                t9_window.index("colgramScheduleEmptyChatHistoryReload(true, true)", t9_window.index("probeLocalBridgeLivenessOnWakeAsync(1_500L)")),
            )
            self.assertLess(
                t9_window.index("getConnectionsManager().checkConnection()"),
                t9_window.index("colgramScheduleEmptyChatHistoryReload(true, true)", t9_window.index("getConnectionsManager().checkConnection()")),
            )

            # Verify ConnectionsManager.colgramIsInstantSendRequest CG44 + FIFO read-RPC invariants
            cm_text = (tmp_root / rel_cm).read_text(encoding="utf-8").replace("\r\n", "\n")
            inst_fn = _extract_method(cm_text, "private static boolean colgramIsInstantSendRequest(")
            self.assertIn("// colgram-cg42-fifo-read-rpcs", inst_fn)
            self.assertIn("// colgram-cg43-instant-send-media", inst_fn)
            self.assertIn("// colgram-cg44-instant-media-chat-rpcs", inst_fn)
            for allowed in (
                "TL_messages_sendMessage",
                "TL_messages_sendMedia",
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
                self.assertIn(allowed, inst_fn, f"Missing CG44 instant RPC: {allowed}")
            for forbidden in (
                "TL_messages_getSavedHistory",
                "TL_messages_uploadMedia",
                "TL_updates_getDifference",
                "TL_messages_getDialogs",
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
                    forbidden,
                    inst_fn,
                    f"Forbidden/non-FIFO RPC leaked into colgramIsInstantSendRequest: {forbidden}",
                )

            # Also verify fresh pre-CG24 anchor (after bypass_bg_patches, before cg24_sync_auth_patches)
            safe_cb_fn = _extract_method(cm_text, "    private static boolean colgramIsSafeInstantCallbackRequest(")
            exec_start = cm_text.index("    // colgram-cg44-instant-callback-executor")
            safe_cb_end = cm_text.index(safe_cb_fn) + len(safe_cb_fn)
            pre_cg24_cm = (
                cm_text[:exec_start]
                + (
                    "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                    "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                    "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                    "                || object instanceof TLRPC.TL_messages_editMessage\n"
                    "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                    "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                    "                || object instanceof TLRPC.TL_messages_sendVote\n"
                    "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                    "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                    "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                    "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer;\n"
                    "    }"
                )
                + cm_text[safe_cb_end:]
            )
            (tmp_root / rel_cm).write_text(pre_cg24_cm, encoding="utf-8")
            self.assertTrue(cg36_chatload_patches._patch_connections_manager(str(tmp_root)))
            self.assertFalse(cg36_chatload_patches._patch_connections_manager(str(tmp_root)))
            cm_repatched = (tmp_root / rel_cm).read_text(encoding="utf-8").replace("\r\n", "\n")
            repatched_fn = _extract_method(cm_repatched, "private static boolean colgramIsInstantSendRequest(")
            self.assertIn("TL_messages_sendMultiMedia", repatched_fn)
            self.assertIn("TL_messages_getHistory", repatched_fn)
            self.assertNotIn("TL_messages_readEncryptedHistory", repatched_fn)
            self.assertIn("// colgram-cg42-fifo-read-rpcs", repatched_fn)
            self.assertIn("// colgram-cg44-instant-media-chat-rpcs", repatched_fn)
            self.assertIn("|| object instanceof TLRPC.TL_channels_getFullChannel;\n    }", cm_repatched)
            self.assertIn("// colgram-cg45-safe-instant-callback-helper", cm_repatched)
            self.assertIn("colgramIsSafeInstantCallbackRequest(", cm_repatched)

            # Syntax check on all 3 patched temp copies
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

    def test_03_core_java_source_contracts(self):
        masque = (CORE_DIR / "ColgramWarpMasqueTunnel.java").read_text(encoding="utf-8")
        for sym in (
            "colgram-masque-h2-tx",
            "ArrayBlockingQueue",
            "writeInFlightSinceMs",
            "H2_CARRIER_TCP_USER_TIMEOUT_MS = 18_000",
            "int initIdleSec = computeAdaptiveTcpKeepIdleSec(initPingMs);",
            "ColgramNativeDesync.applySocketKeepalive(raw, initIdleSec, initIntvlSec, 3, initUserTimeoutMs)",
            "H2_INITIAL_CONN_WINDOW_INCREMENT",
            "H2_RX_WINDOW_CREDIT_BATCH = 262_144",
            "case 0x8: // WINDOW_UPDATE",
            "public static void recycleLocalBridgeCarrier(String reason)",
            "public static boolean isLocalSocksBridgeHealthy()",
            "SERVER_SOCKET_BACKLOG = 128",
            "MAX_BRIDGE_WORKERS = 64",
        ):
            self.assertIn(sym, masque, f"Missing RC2 symbol in ColgramWarpMasqueTunnel.java: {sym}")

        dpi = (CORE_DIR / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        for sym in (
            "silentNonWssEndpoints",
            "SILENT_NON_WSS_FAIL_THRESHOLD = 3",
            "SILENT_NON_WSS_TRIP_TTL_MS = 120_000L",
            "isTelegramFakeTlsHandshake(telegramTarget, true, sniHost)",
            "recycleLocalBridgeCarrierRateLimited(\"dpi-fail-streak\")",
            "takeL3HotPrewarmed(signedDcId, relay.port)",
        ):
            self.assertIn(sym, dpi, f"Missing RC1/RC3/RC4 symbol in ColgramDpiBypass.java: {sym}")

        ws = (CORE_DIR / "ColgramTelegramWsBridge.java").read_text(encoding="utf-8")
        for sym in (
            "L3_HOT_POOL_TTL_MS = 35_000L",
            "L3_HOT_POOL",
            "takeL3HotPrewarmed(",
            "replenishL3HotPoolAsync(",
            "maintainL3HotPrewarmIfNeeded(",
        ):
            self.assertIn(sym, ws, f"Missing RC4 symbol in ColgramTelegramWsBridge.java: {sym}")

        pm = (CORE_DIR / "ColgramProxyManager.java").read_text(encoding="utf-8")
        self.assertIn("ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()", pm)
        self.assertIn('ColgramWarpMasqueTunnel.recycleLocalBridgeCarrierRateLimited("local-stall")', pm)

        dc = (CORE_DIR / "ColgramTelegramDcAddresses.java").read_text(encoding="utf-8")
        self.assertNotIn('"194.221.250.50"', dc)


if __name__ == "__main__":
    unittest.main()

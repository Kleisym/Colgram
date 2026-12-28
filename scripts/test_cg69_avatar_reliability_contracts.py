# -*- coding: utf-8 -*-
"""Contract and 2-pass idempotency tests for CG69 avatar reliability patches."""
from __future__ import annotations

import os
import pathlib
import re
import shutil
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import cg69_avatar_reliability_patches as cg69  # noqa: E402

TG_SRC = ROOT / "Telegram-Src"
CORE_DIR = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"

TARGET_REL_PATHS = (
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileRefController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ImageLocation.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
)


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg69AvatarReliabilityContracts(unittest.TestCase):
    def test_colgram_core_symbols_and_no_unicode_regex_flag(self):
        dc_addr = _read(CORE_DIR / "ColgramTelegramDcAddresses.java")
        self.assertIn("dynamicSignedDcIdForIpv4(", dc_addr)
        self.assertIn("dynamicIpv6ForSignedDc(", dc_addr)
        self.assertIn("DYNAMIC_IPV4_SIGNED_DC", dc_addr)
        self.assertIn("DYNAMIC_IPV6_BY_SIGNED_DC", dc_addr)
        self.assertIn("isEligiblePrimaryIpv6(", dc_addr)
        self.assertIn("reloadIfStale(", dc_addr)
        self.assertIn("colgram_dc_map_v2.dat", dc_addr)

        udp = _read(CORE_DIR / "net" / "MasqueUdpSession.java")
        self.assertIn("ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(", udp)
        self.assertIn("ColgramTelegramDcAddresses.dynamicIpv6ForSignedDc(", udp)
        self.assertIn("0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3D, (byte) 0xF0, 0x01,\n            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0B", udp)
        self.assertIn("0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3D, (byte) 0xF0, 0x03,\n            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0B", udp)

        nat = _read(CORE_DIR / "net" / "MasqueTelegramNat64.java")
        self.assertIn("if (dstPort == PORT_ALT_MTPROTO && isTelegramDcIpv6(dstIpv6))", nat)
        self.assertIn("if (!isTelegramDcIpv6(pkt, off + 24))", nat)

        vpn = _read(CORE_DIR / "ColgramMasqueVpnService.java")
        self.assertIn("ColgramTelegramDcAddresses.init(getApplicationContext())", vpn)
        self.assertIn("ColgramTelegramDcAddresses.reloadIfStale(getApplicationContext())", vpn)

        carrier = _read(CORE_DIR / "net" / "MasqueH2Carrier.java")
        self.assertIn("ACTIVE_RX_SILENCE_PING_MS", carrier)
        self.assertIn("unrepliedTxSinceMs", carrier)
        self.assertIn("if (wroteReplyExpectingData)", carrier)
        self.assertIn("isReplyExpectingPacket(", carrier)

        engine = _read(CORE_DIR / "net" / "MasqueH2Engine.java")
        self.assertIn("BULK_WEDGED_SILENT_RX_MS", engine)
        self.assertIn("reapWedgedBulkFlowsAt(", engine)
        self.assertIn("bulk-carrier-stalled", engine)
        # Existing reapWedgedInteractiveFlowsAt must still ignore bulk flows
        reap_int = engine.split("int reapWedgedInteractiveFlowsAt(", 1)[1].split("return reaped;", 1)[0]
        self.assertIn("f.isBulk()", reap_int)

        for p in (
            CORE_DIR / "ColgramTelegramDcAddresses.java",
            CORE_DIR / "net" / "MasqueUdpSession.java",
            CORE_DIR / "net" / "MasqueH2Carrier.java",
            CORE_DIR / "net" / "MasqueH2Engine.java",
        ):
            src = _read(p)
            self.assertNotIn("UNICODE_CHARACTER_CLASS", src)
            self.assertIsNone(re.search(r"\(\?U\)", src))

    def test_patch_module_two_pass_idempotency_and_markers(self):
        with tempfile.TemporaryDirectory(prefix="cg69-patch-") as tmp:
            work = pathlib.Path(tmp)
            for rel in TARGET_REL_PATHS:
                src = TG_SRC / rel
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            # First pass on already-patched or unpatched Telegram-Src copy
            cg69.apply(str(work))
            pass1 = {rel: (work / rel).read_bytes() for rel in TARGET_REL_PATHS}

            # Second pass must make zero changes
            changed_pass2 = cg69.apply(str(work))
            self.assertEqual(0, changed_pass2)
            for rel in TARGET_REL_PATHS:
                self.assertEqual(pass1[rel], (work / rel).read_bytes(), f"Non-idempotent write on {rel}")

            flpq = _read(work / TARGET_REL_PATHS[0])
            self.assertIn("public final static int PRIORITY_VALUE_MAX = (1 << 20);", flpq)
            self.assertIn("public final static int PRIORITY_VALUE_AVATAR = (1 << 24);", flpq)

            fl = _read(work / TARGET_REL_PATHS[1])
            self.assertIn("public static final int PRIORITY_AVATAR = 5;", fl)
            self.assertIn("else if (priorityType == PRIORITY_AVATAR)", fl)
            self.assertIn("FileLoaderPriorityQueue.PRIORITY_VALUE_AVATAR + priorityIncreasePointer", fl)

            flo = _read(work / TARGET_REL_PATHS[2])
            self.assertIn("// colgram-cg69-avatar-small-chunk", flo)
            self.assertIn("&& !isSmallOrThumbOrAvatar)", flo)
            self.assertIn("// colgram-cg70-dc-accessor", flo)
            self.assertIn("// colgram-cg70-delete-zero-final", flo)
            self.assertIn("// colgram-cg69-avatar-peer-ref-refresh", flo)
            self.assertIn("colgram-cg70-peer-ref-errors", flo)
            self.assertIn('"LOCATION_INVALID".equals(error.text)', flo)
            self.assertIn('"PHOTO_ID_INVALID".equals(error.text)', flo)
            self.assertIn('"PEER_ID_INVALID".equals(error.text)', flo)
            self.assertIn('"VOLUME_LOC_NOT_FOUND".equals(error.text)', flo)
            self.assertIn('"PHOTO_EXT_INVALID".equals(error.text)', flo)
            self.assertIn('"USER_ID_INVALID".equals(error.text)', flo)
            self.assertIn('"CHAT_ID_INVALID".equals(error.text)', flo)
            self.assertIn('"CHANNEL_PRIVATE".equals(error.text)', flo)
            self.assertIn('"AUTH_BYTES_INVALID".equals(error.text)', flo)
            self.assertIn("FileRefController.isFileRefError(error.text)", flo)
            self.assertIn("// colgram-cg69-cleanup-zero-temp", flo)

            frc = _read(work / TARGET_REL_PATHS[3])
            for marker in (
                "// colgram-cg70-chat-forbidden-cleanup",
                "// colgram-cg70-req-cleanup",
                "// colgram-cg70-req-end-cleanup",
                "// colgram-cg70-peer-loc-helpers",
                "// colgram-cg70-update-ref-peer-cmp",
                "// colgram-cg70-onreq-vector-peers",
                "// colgram-cg70-onreq-chats",
                "// colgram-cg70-cache-ref-peer-cmp",
                "// colgram-cg70-peer-photo-user-chat",
            ):
                self.assertIn(marker, frc, marker)

            iloc = _read(work / TARGET_REL_PATHS[4])
            self.assertIn("// colgram-cg70-chat-from-message-peer", iloc)

            il = _read(work / TARGET_REL_PATHS[5])
            self.assertIn("// colgram-cg69-peer-avatar-priority", il)
            self.assertIn("// colgram-cg70-reject-zero-cache-file", il)
            self.assertIn("// colgram-cg70-retry-fresh-peer", il)
            self.assertIn("FileLoader.PRIORITY_AVATAR", il)
            self.assertIn("COLGRAM_MAX_AVATAR_RETRIES = 3", il)
            self.assertIn("colgramScheduleReconnectAvatarReload", il)
            self.assertIn("NotificationCenter.didUpdateConnectionState", il)
            self.assertIn("boolean isPeerAvatar = img.imageLocation != null", il)
            self.assertIn("colgramAvatarRetryRunnable", il)
            self.assertIn("isAvatarRequest", il)

            mc = _read(work / TARGET_REL_PATHS[6])
            self.assertIn("boolean colgramUpdateAvatar = false; // colgram-cg69-put-peer-avatar-notify", mc)
            self.assertIn("boolean colgramUpdateChatAvatar = false; // colgram-cg69-put-peer-avatar-notify", mc)
            self.assertIn("// colgram-cg70-snapshot-peer-photo", mc)
            self.assertIn("// colgram-cg70-snapshot-chat-photo", mc)
            self.assertIn("UPDATE_MASK_AVATAR", mc)
            self.assertIn("UPDATE_MASK_CHAT_AVATAR", mc)

            cm = _read(work / TARGET_REL_PATHS[7])
            self.assertIn("// colgram-cg70-dc-options-filter", cm)
            self.assertIn("ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports", cm)

    def test_apply_patches_wires_cg69_module(self):
        ap_src = _read(ROOT / "scripts" / "apply-patches.py")
        self.assertIn("from cg69_avatar_reliability_patches import apply as inject_cg69_avatar_reliability_patches", ap_src)
        self.assertIn("inject_cg69_avatar_reliability_patches(target_repo, eol_patch_fn=_patch_file_eol)", ap_src)


if __name__ == "__main__":
    unittest.main()

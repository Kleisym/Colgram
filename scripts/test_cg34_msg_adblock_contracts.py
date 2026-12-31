# -*- coding: utf-8 -*-
"""CG34 Messaging, Channel Anti-Delete, Ghost Read/Mentions & Ad-Blocker Contract + 2-Pass Idempotency Tests.

Verifies:
1. Core stores (ColgramConfig.java, ColgramHookHandler.java, ColgramLocalReadStore.java)
   contracts & pure LF EOL preservation.
2. Templates (ColgramNativeColemailerBridge.java, ColgramPremiumActivity.java)
   contracts & strict CRLF EOL preservation.
3. Strict 2-pass idempotency (0 misses on Pass 1, 0 rewrites on Pass 2) of
   `cg34_msg_adblock_patches.apply()` on an isolated copy of live Telegram-Src.
4. Semantic wiring locks across ApplicationLoader, VideoAds, MessagesController,
   MessagesStorage, ChatMessageCell, and ChatActivity + balanced Java brace/paren syntax.
"""
from __future__ import annotations

import hashlib
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

TARGET_RELS = (
    "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/video/VideoAds.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
)


def _read_norm(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _assert_uniform_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    bare_lf = raw.count(b"\n") - crlf
    if expect_crlf:
        tc.assertEqual(bare_lf, 0, f"{path.name} must be pure CRLF (found {bare_lf} bare LF)")
        tc.assertGreater(crlf, 0, f"{path.name} must have CRLF lines")
    else:
        tc.assertEqual(crlf, 0, f"{path.name} must be pure LF (found {crlf} CRLF)")
        tc.assertGreater(bare_lf, 0, f"{path.name} must have LF lines")


def _check_java_brace_balance(src: str, name: str) -> None:
    depth_curly = 0
    depth_paren = 0
    in_str = False
    in_char = False
    in_line_comment = False
    in_block_comment = False
    escape = False
    i = 0
    n = len(src)
    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line_comment:
            if ch == "\n":
                in_line_comment = False
        elif in_block_comment:
            if ch == "*" and nxt == "/":
                in_block_comment = False
                i += 1
        elif in_str:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == '"':
                in_str = False
        elif in_char:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == "'":
                in_char = False
        else:
            if ch == "/" and nxt == "/":
                in_line_comment = True
                i += 1
            elif ch == "/" and nxt == "*":
                in_block_comment = True
                i += 1
            elif ch == '"':
                in_str = True
            elif ch == "'":
                in_char = True
            elif ch == "{":
                depth_curly += 1
            elif ch == "}":
                depth_curly -= 1
                if depth_curly < 0:
                    raise AssertionError(f"Negative curly depth in {name} at offset {i}")
            elif ch == "(":
                depth_paren += 1
            elif ch == ")":
                depth_paren -= 1
                if depth_paren < 0:
                    raise AssertionError(f"Negative paren depth in {name} at offset {i}")
        i += 1
    if depth_curly != 0 or depth_paren != 0:
        raise AssertionError(f"Unbalanced delimiters in {name}: curly={depth_curly}, paren={depth_paren}")


def _make_eol_recorder(misses: list[str], rewrites: list[str]):
    def _eol_patch(path: str, old: str, new: str, label: str = "") -> bool:
        p = Path(path)
        if not p.is_file():
            misses.append(f"MISSING {label} ({p.name})")
            return False
        raw = p.read_bytes()
        use_crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        old_norm = old.replace("\r\n", "\n")
        new_norm = new.replace("\r\n", "\n")
        if new_norm and new_norm in norm:
            return False
        if old_norm not in norm:
            misses.append(f"ANCHOR MISS: {label} ({p.name})")
            return False
        updated = norm.replace(old_norm, new_norm, 1)
        out = updated.replace("\n", "\r\n") if use_crlf else updated
        p.write_bytes(out.encode("utf-8"))
        rewrites.append(f"{p.name}: {label}")
        return True

    return _eol_patch


class Cg34MsgAdblockContractsTest(unittest.TestCase):
    def test_core_and_template_contracts_and_eol(self) -> None:
        cfg_path = CORE / "ColgramConfig.java"
        hh_path = CORE / "ColgramHookHandler.java"
        lrs_path = CORE / "ColgramLocalReadStore.java"
        br_path = TEMPLATES / "ColgramNativeColemailerBridge.java"
        pr_path = TEMPLATES / "ColgramPremiumActivity.java"

        for p in (cfg_path, hh_path, lrs_path):
            _assert_uniform_eol(self, p, expect_crlf=False)
            _check_java_brace_balance(_read_norm(p), p.name)

        for p in (br_path, pr_path):
            _assert_uniform_eol(self, p, expect_crlf=(os.name == "nt"))
            _check_java_brace_balance(_read_norm(p), p.name)

        cfg = _read_norm(cfg_path)
        for sym in (
            'KEY_ALLOW_DELETE_DIALOG_PREFIX = "anti_delete_bypass_dialog_";',
            "public static boolean isAllowDeleteForDialog(long dialogId)",
            "public static void setAllowDeleteForDialog(long dialogId, boolean allow)",
            "allowDeleteDialogCache.clear();",
        ):
            self.assertIn(sym, cfg, sym)

        hh = _read_norm(hh_path)
        self.assertIn("if (ColgramConfig.isAllowDeleteForDialog(dialogId))", hh)
        self.assertIn("|| ColgramConfig.isAllowDeleteForDialog(dialogId)", hh)

        lrs = _read_norm(lrs_path)
        for sym in (
            'KEY_MENTION_WM_PREFIX = "mwm_";',
            'KEY_MENTION_IDS_PREFIX = "mids_";',
            "MAX_READ_MENTION_IDS_PER_DIALOG = 1024;",
            "public static boolean recordLocalMentionRead(",
            "public static boolean recordAllMentionsRead(",
            "public static boolean isMentionLocallyRead(",
            "public static int clampServerUnreadMentionsCount(",
            "public static Map<Long, Integer> getPendingMentionFlushDialogs(",
        ):
            self.assertIn(sym, lrs, sym)

        br = _read_norm(br_path)
        for sym in (
            "ColgramLocalReadStore.recordLocalMentionRead(",
            "colgramMaybeHasExplicitAdMarker(",
            "adReport.isExplicitAd && !adReport.isLead",
        ):
            self.assertIn(sym, br, sym)

        pr = _read_norm(pr_path)
        for sym in (
            "VideoAds.colgramClearCache();",
            "colgramPurgeSponsoredAds();",
        ):
            self.assertIn(sym, pr, sym)

    def test_patcher_two_pass_idempotency_and_wiring_on_live_tree(self) -> None:
        if not (TG_SRC / TARGET_RELS[0]).is_file():
            self.skipTest("Telegram-Src checkout absent")

        import cg34_msg_adblock_patches

        with tempfile.TemporaryDirectory(prefix="cg34-msg-adblock-") as tmp:
            work = Path(tmp)
            orig_crlf: dict[str, bool] = {}
            for rel in TARGET_RELS:
                src = TG_SRC / rel
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                orig_crlf[rel] = b"\r\n" in src.read_bytes()

            misses1: list[str] = []
            rewrites1: list[str] = []
            cg34_msg_adblock_patches.apply(str(work), eol_patch_fn=_make_eol_recorder(misses1, rewrites1))
            self.assertEqual(misses1, [], f"Pass 1 misses: {misses1}")

            snap1 = {rel: (work / rel).read_bytes() for rel in TARGET_RELS}
            sha1 = {rel: hashlib.sha256(snap1[rel]).hexdigest() for rel in TARGET_RELS}

            misses2: list[str] = []
            rewrites2: list[str] = []
            cg34_msg_adblock_patches.apply(str(work), eol_patch_fn=_make_eol_recorder(misses2, rewrites2))
            self.assertEqual(misses2, [], f"Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pass 2 must be a strict no-op, got: {rewrites2}")

            for rel in TARGET_RELS:
                p = work / rel
                self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(), sha1[rel], f"Pass 2 SHA-256 drifted on {rel}")
                self.assertEqual(snap1[rel], p.read_bytes(), f"Pass 2 modified {rel}")
                _assert_uniform_eol(self, p, expect_crlf=orig_crlf[rel])
                _check_java_brace_balance(_read_norm(p), Path(rel).name)

            # Semantic wiring checks
            al = _read_norm(work / TARGET_RELS[0])
            self.assertIn("ColgramPremiumConfig.init(colgramInitCtx);", al)
            self.assertIn("ColgramLocalReadStore.init(colgramInitCtx);", al)

            va = _read_norm(work / TARGET_RELS[1])
            self.assertIn("public static void colgramClearCache()", va)
            self.assertIn("// colgram-cg34-videoads-init-guard", va)
            self.assertIn("// colgram-cg34-videoads-schedule-guard", va)
            self.assertIn("// colgram-cg34-videoads-show-guard", va)

            mc = _read_norm(work / TARGET_RELS[2])
            for marker in (
                "// colgram-cg34-flush-mentions-check",
                "// colgram-cg34-flush-pending-mentions",
                "// colgram-cg34-clamp-dialog-mentions",
                "// colgram-cg34-clear-promo-dialog-on-boot",
                "// colgram-cg34-process-dialogs-update-clamp",
                "// colgram-cg34-persist-single-mention-read",
                "// colgram-cg34-persist-all-mentions-read",
                "// colgram-cg34-per-dialog-delete-ui-gate",
                "// colgram-cg34-clear-history-per-dialog",
                "// colgram-cg34-purge-sponsored-ads",
                "// colgram-cg34-is-sponsored-disabled",
            ):
                self.assertIn(marker, mc, marker)

            ms = _read_norm(work / TARGET_RELS[3])
            for marker in (
                "// colgram-cg34-guard-neg-top-msg-1",
                "// colgram-cg34-guard-neg-top-msg-2",
                "// colgram-cg34-guard-neg-top-msg-3",
                "// colgram-cg34-clamp-still-unread",
                "// colgram-cg34-pending-read-pos-last-mid",
                "// colgram-cg34-overwrite-channel-antidelete",
                "// colgram-cg34-not-in-clause-account",
                "// colgram-cg34-channel-sign-and-bypass",
                "// colgram-cg34-reconcile-deleted-channel-history",
                "// colgram-cg34-put-dialogs-clamp-mentions",
            ):
                self.assertIn(marker, ms, marker)
            self.assertIn("final long colgramChDid = channelId < 0 ? channelId : -channelId;", ms)

            cmc = _read_norm(work / TARGET_RELS[4])
            self.assertIn("isMessageMarkedDeleted(currentAccount, messageObject.getDialogId(), messageObject.getId())", cmc)
            self.assertIn("boolean antiDeleteMarked = colgramNowDeletedCheck;", cmc)
            self.assertIn("isMessageMarkedDeleted(currentAccount, currentMessageObject.getDialogId(), currentMessageObject.getId())", cmc)

            ca = _read_norm(work / TARGET_RELS[5])
            for marker in (
                "// colgram-cg34-allow-delete-field",
                "// colgram-cg34-allow-delete-submenu-refresh",
                "// colgram-cg34-allow-delete-header-item",
                "// colgram-cg34-allow-delete-helpers",
                "// colgram-cg34-did-load-sponsored-purge",
                "// colgram-cg34-clear-history-clamp-mentions",
                "// colgram-cg34-bot-ad-hide-sync-1",
                "// colgram-cg34-bot-ad-hide-sync-2",
                "// colgram-cg34-hide-ads-order-and-sync",
                "// colgram-cg34-skip-locally-read-mention",
                "// colgram-cg41-ghost-mention-probe",
            ):
                self.assertIn(marker, ca, marker)

    def test_patcher_real_anchor_rewrite_from_pre_cg34_strip(self) -> None:
        if not (TG_SRC / TARGET_RELS[0]).is_file():
            self.skipTest("Telegram-Src checkout absent")

        import cg34_msg_adblock_patches

        strip_pairs = {
            TARGET_RELS[0]: [
                (
                    "        try {\n"
                    "            final Context colgramInitCtx = applicationContext != null ? applicationContext : this;\n"
                    "            org.colgram.core.ColgramConfig.init(colgramInitCtx);\n"
                    "            // colgram-cg34-early-premium-init\n"
                    "            org.colgram.core.ColgramPremiumConfig.init(colgramInitCtx);\n"
                    "            org.colgram.core.ColgramLocalReadStore.init(colgramInitCtx);\n"
                    "        } catch (Throwable ignored) {}",
                    "        try {\n"
                    "            org.colgram.core.ColgramConfig.init(applicationContext != null ? applicationContext : this);\n"
                    "        } catch (Throwable ignored) {}",
                    "// colgram-cg34-early-premium-init",
                ),
            ],
            TARGET_RELS[1]: [
                (
                    "    public static void dropCache() {\n"
                    "        cached.evictAll();\n"
                    "    }\n\n"
                    "    // colgram-cg34-videoads-clear-cache\n"
                    "    public static void colgramClearCache() {\n"
                    "        dropCache();\n"
                    "    }",
                    "    public static void dropCache() {\n"
                    "        cached.evictAll();\n"
                    "    }",
                    "// colgram-cg34-videoads-clear-cache",
                ),
                (
                    "    private void init(BulletinFactory bulletinFactory) {\n"
                    "        this.bulletinFactory = bulletinFactory;\n"
                    "        this.lastTime = System.currentTimeMillis();\n"
                    "        this.first = true;\n"
                    "        // colgram-cg34-videoads-init-guard\n"
                    "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
                    "            ads.clear();\n"
                    "            loaded = true;\n"
                    "            return;\n"
                    "        }\n"
                    "        if (cache.loaded) {",
                    "    private void init(BulletinFactory bulletinFactory) {\n"
                    "        this.bulletinFactory = bulletinFactory;\n"
                    "        this.lastTime = System.currentTimeMillis();\n"
                    "        this.first = true;\n"
                    "        if (cache.loaded) {",
                    "// colgram-cg34-videoads-init-guard",
                ),
                (
                    "    private void schedule() {\n"
                    "        AndroidUtilities.cancelRunOnUIThread(showRunnable);\n"
                    "        // colgram-cg34-videoads-schedule-guard\n"
                    "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
                    "            ads.clear();\n"
                    "            return;\n"
                    "        }\n"
                    "        if (!loaded || ads.isEmpty()) return;",
                    "    private void schedule() {\n"
                    "        AndroidUtilities.cancelRunOnUIThread(showRunnable);\n"
                    "        if (!loaded || ads.isEmpty()) return;",
                    "// colgram-cg34-videoads-schedule-guard",
                ),
                (
                    "    private void show() {\n"
                    "        // colgram-cg34-videoads-show-guard\n"
                    "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
                    "            ads.clear();\n"
                    "            return;\n"
                    "        }\n"
                    "        if (ads.isEmpty()) return;",
                    "    private void show() {\n"
                    "        if (ads.isEmpty()) return;",
                    "// colgram-cg34-videoads-show-guard",
                ),
            ],
            TARGET_RELS[2]: [
                (
                    "        // colgram-cg34-flush-mentions-check\n"
                    "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)\n"
                    "                && !org.colgram.core.ColgramLocalReadStore.hasPendingMentionReads(ApplicationLoader.applicationContext, currentAccount)) {\n"
                    "            return;\n"
                    "        }",
                    "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)) {\n"
                    "            return;\n"
                    "        }",
                    "// colgram-cg34-flush-mentions-check",
                ),
                (
                    "    public boolean isSponsoredDisabled() {\n"
                    "        // colgram-cg34-is-sponsored-disabled\n"
                    "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
                    "            return true;\n"
                    "        }\n"
                    "        TLRPC.UserFull userFull = getUserFull(getUserConfig().getClientUserId());\n"
                    "        if (userFull == null) return false;\n"
                    "        return !userFull.sponsored_enabled;\n"
                    "    }",
                    "    public boolean isSponsoredDisabled() {\n"
                    "        TLRPC.UserFull userFull = getUserFull(getUserConfig().getClientUserId());\n"
                    "        if (userFull == null) return false;\n"
                    "        return !userFull.sponsored_enabled;\n"
                    "    }",
                    "// colgram-cg34-is-sponsored-disabled",
                ),
            ],
            TARGET_RELS[3]: [
                (
                    "                    // colgram-cg34-pending-read-pos-last-mid\n"
                    "                    if (last_mid > 0 && currentMaxId >= last_mid) {\n"
                    "                        unreadCount = 0;\n"
                    "                    } else {",
                    "                    if (currentMaxId >= last_mid) {\n"
                    "                        unreadCount = 0;\n"
                    "                    } else {",
                    "// colgram-cg34-pending-read-pos-last-mid",
                ),
            ],
            TARGET_RELS[4]: [
                (
                    "        boolean colgramNowDeletedCheck = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, messageObject.getDialogId(), messageObject.getId());",
                    "        boolean colgramNowDeletedCheck = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObject.getDialogId(), messageObject.getId());",
                    "isMessageMarkedDeleted(currentAccount, messageObject.getDialogId(), messageObject.getId())",
                ),
                (
                    "        boolean antiDeleteMarked = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, deleteDialogId, deleteMessageId);",
                    "        boolean antiDeleteMarked = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(deleteDialogId, deleteMessageId);",
                    "isMessageMarkedDeleted(currentAccount, deleteDialogId, deleteMessageId)",
                ),
                (
                    "        if (currentMessageObject != null\n"
                    "                && org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, currentMessageObject.getDialogId(), currentMessageObject.getId())) {",
                    "        if (currentMessageObject != null\n"
                    "                && org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentMessageObject.getDialogId(), currentMessageObject.getId())) {",
                    "isMessageMarkedDeleted(currentAccount, currentMessageObject.getDialogId(), currentMessageObject.getId())",
                ),
            ],
            TARGET_RELS[5]: [
                (
                    "    private long colgramLastAntiReactionsRev = -1L;\n"
                    "    // colgram-cg34-allow-delete-field\n"
                    "    private final static int colgram_toggle_allow_delete = 199;\n"
                    "    private ActionBarMenuItem.Item colgramAllowDeleteItem;\n"
                    "    private final static int tag_message = 28;",
                    "    private long colgramLastAntiReactionsRev = -1L;\n"
                    "    private final static int tag_message = 28;",
                    "// colgram-cg34-allow-delete-field",
                ),
                (
                    "        } else {\n"
                    "            final MessagesStorage messagesStorage = getMessagesStorage();\n"
                    "            // colgram-cg34-skip-locally-read-mention\n"
                    "            // colgram-cg41-ghost-mention-probe\n"
                    "            if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
                    "                colgramProbeGhostUnreadMention(messagesStorage, 0, 0);\n"
                    "                return;\n"
                    "            }\n"
                    "            TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();\n"
                    "            req.peer = getMessagesController().getInputPeer(dialog_id);\n"
                    "            req.limit = 1;\n"
                    "            if (isTopic) {\n"
                    "                req.top_msg_id = (int) threadMessageId;\n"
                    "                req.flags |= 1;\n"
                    "            }\n"
                    "            req.add_offset = newMentionsCount - 1;\n"
                    "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                    "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                    "                if (error != null || res.messages.isEmpty()) {\n"
                    "                    if (res != null) {\n"
                    "                        newMentionsCount = res.count;\n"
                    "                    } else {\n"
                    "                        newMentionsCount = 0;\n"
                    "                    }\n"
                    "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
                    "                    if (newMentionsCount == 0) {\n"
                    "                        hasAllMentionsLocal = true;\n"
                    "                        showMentionDownButton(false, true);\n"
                    "                    } else {\n"
                    "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                    "                        loadLastUnreadMention();\n"
                    "                    }\n"
                    "                } else {\n"
                    "                    int id = res.messages.get(0).id;\n"
                    "                    MessageObject object = messagesDict[0].get(id);\n"
                    "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
                    "                    if (object != null) {\n"
                    "                        object.messageOwner.media_unread = true;\n"
                    "                        object.messageOwner.mentioned = true;\n"
                    "                    }\n"
                    "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
                    "                }\n"
                    "            }));\n"
                    "        }\n"
                    "    }\n\n"
                    "    private void colgramProbeGhostUnreadMention(final MessagesStorage messagesStorage, final int probeOffsetId, final int pagesWalked) {\n"
                    "        if (finishing || getParentActivity() == null) {\n"
                    "            return;\n"
                    "        }\n"
                    "        final int batchLimit = 20;\n"
                    "        TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();\n"
                    "        req.peer = getMessagesController().getInputPeer(dialog_id);\n"
                    "        req.offset_id = probeOffsetId;\n"
                    "        req.add_offset = 0;\n"
                    "        req.limit = batchLimit;\n"
                    "        if (isTopic) {\n"
                    "            req.top_msg_id = (int) threadMessageId;\n"
                    "            req.flags |= 1;\n"
                    "        }\n"
                    "        getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                    "            if (finishing || getParentActivity() == null) {\n"
                    "                return;\n"
                    "            }\n"
                    "            if (error != null || !(response instanceof TLRPC.messages_Messages)) {\n"
                    "                return;\n"
                    "            }\n"
                    "            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                    "            if (res.messages == null || res.messages.isEmpty()) {\n"
                    "                newMentionsCount = 0;\n"
                    "                hasAllMentionsLocal = true;\n"
                    "                messagesStorage.resetMentionsCount(dialog_id, getTopicId(), 0);\n"
                    "                showMentionDownButton(false, true);\n"
                    "                return;\n"
                    "            }\n"
                    "            int targetId = 0;\n"
                    "            int oldestId = Integer.MAX_VALUE;\n"
                    "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
                    "                TLRPC.Message m = res.messages.get(i);\n"
                    "                if (m == null || m.id <= 0) continue;\n"
                    "                if (m.id < oldestId) oldestId = m.id;\n"
                    "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
                    "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
                    "                    targetId = m.id;\n"
                    "                }\n"
                    "            }\n"
                    "            if (targetId > 0) {\n"
                    "                MessageObject object = messagesDict[0].get(targetId);\n"
                    "                messagesStorage.markMessageAsMention(dialog_id, targetId);\n"
                    "                if (object != null) {\n"
                    "                    object.messageOwner.media_unread = true;\n"
                    "                    object.messageOwner.mentioned = true;\n"
                    "                }\n"
                    "                scrollToMessageId(targetId, 0, false, 0, true, 0);\n"
                    "                return;\n"
                    "            }\n"
                    "            if (res.messages.size() >= batchLimit && oldestId < Integer.MAX_VALUE && oldestId > 0 && pagesWalked < 10) {\n"
                    "                colgramProbeGhostUnreadMention(messagesStorage, oldestId, pagesWalked + 1);\n"
                    "                return;\n"
                    "            }\n"
                    "            newMentionsCount = 0;\n"
                    "            hasAllMentionsLocal = true;\n"
                    "            messagesStorage.resetMentionsCount(dialog_id, getTopicId(), 0);\n"
                    "            showMentionDownButton(false, true);\n"
                    "        }));\n"
                    "    }",
                    "        } else {\n"
                    "            final MessagesStorage messagesStorage = getMessagesStorage();\n"
                    "            TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();\n"
                    "            req.peer = getMessagesController().getInputPeer(dialog_id);\n"
                    "            req.limit = 1;\n"
                    "            if (isTopic) {\n"
                    "                req.top_msg_id = (int) threadMessageId;\n"
                    "                req.flags |= 1;\n"
                    "            }\n"
                    "            req.add_offset = newMentionsCount - 1;\n"
                    "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                    "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                    "                if (error != null || res.messages.isEmpty()) {\n"
                    "                    if (res != null) {\n"
                    "                        newMentionsCount = res.count;\n"
                    "                    } else {\n"
                    "                        newMentionsCount = 0;\n"
                    "                    }\n"
                    "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
                    "                    if (newMentionsCount == 0) {\n"
                    "                        hasAllMentionsLocal = true;\n"
                    "                        showMentionDownButton(false, true);\n"
                    "                    } else {\n"
                    "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                    "                        loadLastUnreadMention();\n"
                    "                    }\n"
                    "                } else {\n"
                    "                    int id = res.messages.get(0).id;\n"
                    "                    MessageObject object = messagesDict[0].get(id);\n"
                    "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
                    "                    if (object != null) {\n"
                    "                        object.messageOwner.media_unread = true;\n"
                    "                        object.messageOwner.mentioned = true;\n"
                    "                    }\n"
                    "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
                    "                }\n"
                    "            }));\n"
                    "        }\n"
                    "    }",
                    "// colgram-cg41-ghost-mention-probe",
                ),
            ],
        }
        cg35_chat_field_ext = (
            "    // COLGRAM_CG35_CLEAR_DELETED_FIELD = 1\n"
            "    private final static int colgram_clear_deleted_messages = 200;\n"
            "    private ActionBarMenuItem.Item colgramClearDeletedItem;\n"
        )
        cg37_chat_field_ext = (
            "    // COLGRAM_CG37_MAILER_PAUSE_FIELD = 1\n"
            "    private final static int colgram_broadcast_pause_toggle = 201;\n"
            "    private ActionBarMenuItem.Item colgramBroadcastPauseItem;\n"
            "    private View colgramBroadcastActiveBanner;\n"
            "    private Runnable colgramBroadcastStateObserver;\n"
        )
        cg50_cmc_check2 = (
            "        // colgram-cg50-reuse-deleted-check\n"
            "        boolean antiDeleteMarked = colgramNowDeletedCheck;"
        )
        cg34_cmc_check2 = (
            "        boolean antiDeleteMarked = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
            "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, deleteDialogId, deleteMessageId);"
        )
        cg64_cmc_time_check = (
            "        // colgram-cg64-reuse-marked-delete-time\n"
            "        if (currentMessageObject != null\n"
            "                && (colgramMarkedDeleteStateKnown\n"
            "                        && colgramMarkedDeleteDialogId == currentMessageObject.getDialogId()\n"
            "                        && colgramMarkedDeleteMessageId == currentMessageObject.getId()\n"
            "                        ? colgramMarkedDeleteVisible\n"
            "                        : (org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
            "                                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, currentMessageObject.getDialogId(), currentMessageObject.getId())))) {"
        )
        cg34_cmc_time_check = (
            "        if (currentMessageObject != null\n"
            "                && org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
            "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, currentMessageObject.getDialogId(), currentMessageObject.getId())) {"
        )

        with tempfile.TemporaryDirectory(prefix="cg34-msg-adblock-pre-") as tmp:
            work = Path(tmp)
            live_shas: dict[str, str] = {}
            orig_crlf: dict[str, bool] = {}
            for rel in TARGET_RELS:
                src = TG_SRC / rel
                raw = src.read_bytes()
                use_crlf = b"\r\n" in raw
                orig_crlf[rel] = use_crlf
                norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
                if rel == TARGET_RELS[0]:
                    norm = norm.replace(
                        "            // COLGRAM_CG65_ANTIPING_SHIELD_INIT = 1\n"
                        "            org.colgram.core.ColgramShieldConfig.init(colgramInitCtx);\n",
                        "",
                        1,
                    )
                if rel == TARGET_RELS[2]:
                    norm = norm.replace(
                        "        // colgram-cg34-flush-mentions-check\n"
                        "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)\n"
                        "                && !org.colgram.core.ColgramLocalReadStore.hasPendingMentionReads(ApplicationLoader.applicationContext, currentAccount)\n"
                        "                && !org.colgram.core.ColgramLocalReadStore.hasPendingReactionReads(ApplicationLoader.applicationContext, currentAccount)) { // COLGRAM_CG85_FLUSH_REACT_CHECK = 1\n"
                        "            return;\n"
                        "        }",
                        "        // colgram-cg34-flush-mentions-check\n"
                        "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)\n"
                        "                && !org.colgram.core.ColgramLocalReadStore.hasPendingMentionReads(ApplicationLoader.applicationContext, currentAccount)) {\n"
                        "            return;\n"
                        "        }",
                        1,
                    )
                if rel == TARGET_RELS[5]:
                    norm = norm.replace(
                        "                    // COLGRAM_CG81_EMPTY_MENTION_CLAMP = 1\n"
                        "                    TLRPC.Dialog colgramMentDlg = getMessagesController().dialogs_dict.get(dialog_id);\n"
                        "                    int colgramTopMsg = colgramMentDlg != null ? colgramMentDlg.top_message : 0;\n"
                        "                    newMentionsCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
                        "                            ApplicationLoader.applicationContext, currentAccount, dialog_id,\n"
                        "                            res.count, colgramTopMsg, 0, false);\n",
                        "                    newMentionsCount = res.count;\n",
                        1,
                    )
                if rel == TARGET_RELS[5] and "COLGRAM_CG65_ANTIPING_CHAT_JUMP_V4 = 1" in norm:
                    norm = norm.replace(
                        "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V2 = 1\n"
                        "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V3 = 1\n"
                        "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V4 = 1\n"
                        "            final int colgramReqOffset = colgramSpamMentionCursor >= 0 ? colgramSpamMentionCursor : Math.max(0, newMentionsCount - 1);\n"
                        "            req.add_offset = colgramReqOffset;\n"
                        "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                        "                if (error != null || !(response instanceof TLRPC.messages_Messages)) {\n"
                        "                    colgramSpamMentionSkipCount = 0;\n"
                        "                    colgramSpamMentionCursor = -1;\n"
                        "                    colgramSpamMentionEmptyRetries = 0;\n"
                        "                    return;\n"
                        "                }\n"
                        "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                        "                if (res.users != null && !res.users.isEmpty()) {\n"
                        "                    getMessagesController().putUsers(res.users, false);\n"
                        "                }\n"
                        "                if (res.chats != null && !res.chats.isEmpty()) {\n"
                        "                    getMessagesController().putChats(res.chats, false);\n"
                        "                }\n"
                        "                if (res.messages == null || res.messages.isEmpty()) {\n"
                        "                    colgramSpamMentionSkipCount = 0;\n"
                        "                    colgramSpamMentionCursor = -1;\n"
                        "                    newMentionsCount = res.count;\n"
                        "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
                        "                    if (newMentionsCount == 0) {\n"
                        "                        colgramSpamMentionEmptyRetries = 0;\n"
                        "                        hasAllMentionsLocal = true;\n"
                        "                        showMentionDownButton(false, true);\n"
                        "                    } else if (colgramSpamMentionEmptyRetries < 2) {\n"
                        "                        colgramSpamMentionEmptyRetries++;\n"
                        "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                        loadLastUnreadMention();\n"
                        "                    } else {\n"
                        "                        colgramSpamMentionEmptyRetries = 0;\n"
                        "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                    }\n"
                        "                } else {\n"
                        "                    colgramSpamMentionEmptyRetries = 0;\n"
                        "                    TLRPC.Message colgramMentMsg = res.messages.get(0);\n"
                        "                    int id = colgramMentMsg.id;\n"
                        "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, colgramMentMsg)) {\n"
                        "                        messagesStorage.markMentionMessageAsRead(dialog_id, id, dialog_id);\n"
                        "                        if (newMentionsCount > 0) {\n"
                        "                            newMentionsCount--;\n"
                        "                        }\n"
                        "                        int colgramNextOffset = Math.max(0, colgramReqOffset - 1);\n"
                        "                        if (res.count > 0 && res.count - 1 < colgramNextOffset) {\n"
                        "                            colgramNextOffset = res.count - 1;\n"
                        "                        }\n"
                        "                        if (colgramReqOffset > 0 && newMentionsCount > 0 && colgramSpamMentionSkipCount < 100) {\n"
                        "                            colgramSpamMentionSkipCount++;\n"
                        "                            colgramSpamMentionCursor = colgramNextOffset;\n"
                        "                            sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                            loadLastUnreadMention();\n"
                        "                        } else {\n"
                        "                            colgramSpamMentionSkipCount = 0;\n"
                        "                            colgramSpamMentionCursor = -1;\n"
                        "                            if (newMentionsCount <= 0) {\n"
                        "                                hasAllMentionsLocal = true;\n"
                        "                                showMentionDownButton(false, true);\n"
                        "                            } else {\n"
                        "                                sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                            }\n"
                        "                        }\n"
                        "                        return;\n"
                        "                    }\n"
                        "                    colgramSpamMentionSkipCount = 0;\n"
                        "                    colgramSpamMentionCursor = -1;\n"
                        "                    MessageObject object = messagesDict[0].get(id);\n",
                        "            req.add_offset = newMentionsCount - 1;\n"
                        "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                        "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                        "                if (error != null || res.messages.isEmpty()) {\n"
                        "                    if (res != null) {\n"
                        "                        newMentionsCount = res.count;\n"
                        "                    } else {\n"
                        "                        newMentionsCount = 0;\n"
                        "                    }\n"
                        "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
                        "                    if (newMentionsCount == 0) {\n"
                        "                        hasAllMentionsLocal = true;\n"
                        "                        showMentionDownButton(false, true);\n"
                        "                    } else {\n"
                        "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                        loadLastUnreadMention();\n"
                        "                    }\n"
                        "                } else {\n"
                        "                    int id = res.messages.get(0).id;\n"
                        "                    MessageObject object = messagesDict[0].get(id);\n",
                        1,
                    ).replace(
                        "            // COLGRAM_CG65_ANTIPING_GHOST_PROBE_PUT_CHATS = 1\n"
                        "            if (res.users != null && !res.users.isEmpty()) {\n"
                        "                getMessagesController().putUsers(res.users, false);\n"
                        "            }\n"
                        "            if (res.chats != null && !res.chats.isEmpty()) {\n"
                        "                getMessagesController().putChats(res.chats, false);\n"
                        "            }\n",
                        "",
                        1,
                    ).replace(
                        "            int oldestId = Integer.MAX_VALUE;\n"
                        "            int colgramSkippedInPage = 0;\n"
                        "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
                        "                TLRPC.Message m = res.messages.get(i);\n"
                        "                if (m == null || m.id <= 0) continue;\n"
                        "                if (m.id < oldestId) oldestId = m.id;\n"
                        "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
                        "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
                        "                    // COLGRAM_CG65_ANTIPING_GHOST_PROBE = 1\n"
                        "                    // COLGRAM_CG65_ANTIPING_GHOST_PROBE_V2 = 1\n"
                        "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, m)) {\n"
                        "                        org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(\n"
                        "                                ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id);\n"
                        "                        messagesStorage.markMentionMessageAsRead(dialog_id, m.id, dialog_id);\n"
                        "                        colgramSkippedInPage++;\n"
                        "                        continue;\n"
                        "                    }\n"
                        "                    targetId = m.id;\n"
                        "                }\n"
                        "            }\n"
                        "            if (colgramSkippedInPage > 0 && newMentionsCount > 0) {\n"
                        "                newMentionsCount = Math.max(0, newMentionsCount - colgramSkippedInPage);\n"
                        "                if (newMentionsCount > 0) {\n"
                        "                    sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                } else if (targetId == 0) {\n"
                        "                    hasAllMentionsLocal = true;\n"
                        "                    showMentionDownButton(false, true);\n"
                        "                }\n"
                        "            }\n",
                        "            int oldestId = Integer.MAX_VALUE;\n"
                        "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
                        "                TLRPC.Message m = res.messages.get(i);\n"
                        "                if (m == null || m.id <= 0) continue;\n"
                        "                if (m.id < oldestId) oldestId = m.id;\n"
                        "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
                        "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
                        "                    targetId = m.id;\n"
                        "                }\n"
                        "            }\n",
                        1,
                    )
                elif rel == TARGET_RELS[5] and "COLGRAM_CG65_ANTIPING_CHAT_JUMP_V2 = 1" in norm:
                    norm = norm.replace(
                        "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V2 = 1\n"
                        "            final int colgramReqOffset = colgramSpamMentionCursor >= 0 ? colgramSpamMentionCursor : Math.max(0, newMentionsCount - 1);\n"
                        "            req.add_offset = colgramReqOffset;\n",
                        "            req.add_offset = newMentionsCount - 1;\n",
                        1,
                    ).replace(
                        "                    colgramSpamMentionSkipCount = 0;\n"
                        "                    colgramSpamMentionCursor = -1;\n"
                        "                    if (res != null) {\n",
                        "                    if (res != null) {\n",
                        1,
                    ).replace(
                        "                    TLRPC.Message colgramMentMsg = res.messages.get(0);\n"
                        "                    int id = colgramMentMsg.id;\n"
                        "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, colgramMentMsg)) {\n"
                        "                        messagesStorage.markMentionMessageAsRead(dialog_id, id, dialog_id);\n"
                        "                        if (newMentionsCount > 0) {\n"
                        "                            newMentionsCount--;\n"
                        "                        }\n"
                        "                        int colgramNextOffset = Math.max(0, colgramReqOffset - 1);\n"
                        "                        if (res.count > 0 && res.count - 1 < colgramNextOffset) {\n"
                        "                            colgramNextOffset = res.count - 1;\n"
                        "                        }\n"
                        "                        if (colgramReqOffset > 0 && newMentionsCount > 0 && colgramSpamMentionSkipCount < 10) {\n"
                        "                            colgramSpamMentionSkipCount++;\n"
                        "                            colgramSpamMentionCursor = colgramNextOffset;\n"
                        "                            sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                            loadLastUnreadMention();\n"
                        "                        } else {\n"
                        "                            colgramSpamMentionSkipCount = 0;\n"
                        "                            colgramSpamMentionCursor = -1;\n"
                        "                            if (newMentionsCount <= 0) {\n"
                        "                                hasAllMentionsLocal = true;\n"
                        "                                showMentionDownButton(false, true);\n"
                        "                            } else {\n"
                        "                                sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                            }\n"
                        "                        }\n"
                        "                        return;\n"
                        "                    }\n"
                        "                    colgramSpamMentionSkipCount = 0;\n"
                        "                    colgramSpamMentionCursor = -1;\n"
                        "                    MessageObject object = messagesDict[0].get(id);\n",
                        "                    int id = res.messages.get(0).id;\n"
                        "                    MessageObject object = messagesDict[0].get(id);\n",
                        1,
                    ).replace(
                        "            int oldestId = Integer.MAX_VALUE;\n"
                        "            int colgramSkippedInPage = 0;\n"
                        "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
                        "                TLRPC.Message m = res.messages.get(i);\n"
                        "                if (m == null || m.id <= 0) continue;\n"
                        "                if (m.id < oldestId) oldestId = m.id;\n"
                        "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
                        "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
                        "                    // COLGRAM_CG65_ANTIPING_GHOST_PROBE = 1\n"
                        "                    // COLGRAM_CG65_ANTIPING_GHOST_PROBE_V2 = 1\n"
                        "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, m)) {\n"
                        "                        org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(\n"
                        "                                ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id);\n"
                        "                        messagesStorage.markMentionMessageAsRead(dialog_id, m.id, dialog_id);\n"
                        "                        colgramSkippedInPage++;\n"
                        "                        continue;\n"
                        "                    }\n"
                        "                    targetId = m.id;\n"
                        "                }\n"
                        "            }\n"
                        "            if (colgramSkippedInPage > 0 && newMentionsCount > 0) {\n"
                        "                newMentionsCount = Math.max(0, newMentionsCount - colgramSkippedInPage);\n"
                        "                if (newMentionsCount > 0) {\n"
                        "                    sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                        "                } else if (targetId == 0) {\n"
                        "                    hasAllMentionsLocal = true;\n"
                        "                    showMentionDownButton(false, true);\n"
                        "                }\n"
                        "            }\n",
                        "            int oldestId = Integer.MAX_VALUE;\n"
                        "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
                        "                TLRPC.Message m = res.messages.get(i);\n"
                        "                if (m == null || m.id <= 0) continue;\n"
                        "                if (m.id < oldestId) oldestId = m.id;\n"
                        "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
                        "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
                        "                    targetId = m.id;\n"
                        "                }\n"
                        "            }\n",
                        1,
                    )
                if rel == TARGET_RELS[5] and cg35_chat_field_ext in norm:
                    norm = norm.replace(cg35_chat_field_ext, "", 1)
                if rel == TARGET_RELS[5] and cg37_chat_field_ext in norm:
                    norm = norm.replace(cg37_chat_field_ext, "", 1)
                if rel == TARGET_RELS[4] and cg50_cmc_check2 in norm:
                    norm = norm.replace(cg50_cmc_check2, cg34_cmc_check2, 1)
                if rel == TARGET_RELS[4] and cg64_cmc_time_check in norm:
                    norm = norm.replace(cg64_cmc_time_check, cg34_cmc_time_check, 1)
                expected_bytes = (norm.replace("\n", "\r\n") if use_crlf else norm).encode("utf-8")
                live_shas[rel] = hashlib.sha256(expected_bytes).hexdigest()
                for patched_blk, pre_blk, marker in strip_pairs[rel]:
                    self.assertIn(patched_blk, norm, f"Live {rel} missing CG34 block for {marker}")
                    norm = norm.replace(patched_blk, pre_blk, 1)
                    self.assertNotIn(marker, norm, f"Strip failed to remove {marker} from {rel}")
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                out = norm.replace("\n", "\r\n") if use_crlf else norm
                dst.write_bytes(out.encode("utf-8"))

            misses1: list[str] = []
            rewrites1: list[str] = []
            cg34_msg_adblock_patches.apply(str(work), eol_patch_fn=_make_eol_recorder(misses1, rewrites1))
            self.assertEqual(misses1, [], f"Pre-CG34 Pass 1 misses: {misses1}")
            self.assertEqual(
                len(rewrites1),
                13,
                f"Expected 13 real-anchor rewrites on Pass 1 across all 6 files, got {len(rewrites1)}: {rewrites1}",
            )

            for rel in TARGET_RELS:
                p = work / rel
                self.assertEqual(
                    hashlib.sha256(p.read_bytes()).hexdigest(),
                    live_shas[rel],
                    f"Pre-CG34 Pass 1 did not converge identically to live {rel}",
                )
                _assert_uniform_eol(self, p, expect_crlf=orig_crlf[rel])
                _check_java_brace_balance(_read_norm(p), Path(rel).name)

            misses2: list[str] = []
            rewrites2: list[str] = []
            cg34_msg_adblock_patches.apply(str(work), eol_patch_fn=_make_eol_recorder(misses2, rewrites2))
            self.assertEqual(misses2, [], f"Pre-CG34 Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pre-CG34 Pass 2 must perform 0 rewrites, got: {rewrites2}")
            for rel in TARGET_RELS:
                self.assertEqual(
                    hashlib.sha256((work / rel).read_bytes()).hexdigest(),
                    live_shas[rel],
                    f"Pre-CG34 Pass 2 SHA-256 drifted on {rel}",
                )


if __name__ == "__main__":
    unittest.main()

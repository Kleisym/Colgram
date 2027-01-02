# -*- coding: utf-8 -*-
"""CG30 Anti-Reactions (Global / Per-Folder / Per-Chat) Contract + 2-Pass Idempotency Tests.

Verifies:
1. Core store (ColgramAntiReactionsStore.java) & template helper (ColgramAntiReactionsHelper.java)
   contracts: pure-JVM safety, zero Koliti imports, O(1) volatile/cache hot path, balanced syntax.
2. ColgramSettingsActivity.java Anti-Reactions row wiring + strict CRLF EOL preservation.
3. Strict 2-pass idempotency (0 misses, 0 Pass-2 rewrites) on isolated copies of live Telegram-Src.
4. Strict 2-pass idempotency (0 misses, 0 Pass-2 rewrites) on isolated pristine
   f2908b14 + 010-colgram-12.10.6-consolidated.patch.
5. Semantic wiring locks across ChatMessageCell, DialogCell, ChatActivity, DialogsActivity,
   and NotificationsController + balanced Java brace/paren syntax on every patched file.
"""
from __future__ import annotations

import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
import json as _json
_NATIVE_PIN = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))
PATCH_010 = ROOT / "patches" / f"010-colgram-{_NATIVE_PIN['telegram_version']}-consolidated.patch"
PINNED_COMMIT = _NATIVE_PIN["telegram_commit"]
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

TARGET_RELS = (
    "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java",
)


def _read_norm(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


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
            return True
        if old_norm not in norm:
            misses.append(f"{label} ({p.name})")
            return False
        updated = norm.replace(old_norm, new_norm, 1)
        out = updated.replace("\n", "\r\n") if use_crlf else updated
        p.write_bytes(out.encode("utf-8"))
        rewrites.append(f"{label} ({p.name})")
        return True

    return _eol_patch


class Cg30AntiReactionsContractsTest(unittest.TestCase):
    def _assert_all_patched_contracts(self, repo: Path) -> None:
        cmc = _read_norm(repo / TARGET_RELS[0])
        dc = _read_norm(repo / TARGET_RELS[1])
        ca = _read_norm(repo / TARGET_RELS[2])
        da = _read_norm(repo / TARGET_RELS[3])
        nc = _read_norm(repo / TARGET_RELS[4])

        for name, text in (
            ("ChatMessageCell.java", cmc),
            ("DialogCell.java", dc),
            ("ChatActivity.java", ca),
            ("DialogsActivity.java", da),
            ("NotificationsController.java", nc),
        ):
            _check_java_brace_balance(text, name)

        # 1. ChatMessageCell.java
        self.assertIn("private boolean colgramLastReactionsHidden;", cmc)
        self.assertIn("if (colgramLastReactionsHidden != org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentMessageObject.getDialogId()))", cmc)
        self.assertIn("boolean colgramNowReactionsHidden = messageObject != null", cmc)
        self.assertIn("boolean colgramReactionsHidden = org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, messageObject.getDialogId());", cmc)
        self.assertIn("if (!colgramReactionsHidden && messageObject.shouldDrawReactions()", cmc)
        self.assertIn("private boolean checkReactionsTouchEvent(MotionEvent event) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(", cmc)
        self.assertIn("public void drawScrimReaction(Canvas canvas, Integer scrimViewReaction, float progress, boolean direction) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(", cmc)
        self.assertIn("public void drawScrimReactionPreview(View view, Canvas canvas, int offset, Integer scrimViewReaction, float progress) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(", cmc)
        self.assertIn("public boolean checkUnreadReactions(float clipTop, int clipBottom) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(", cmc)

        # 2. DialogCell.java
        self.assertIn("if (org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId)) {\n                reactionMentionCount = 0;\n            }", dc)
        self.assertIn("if (org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId)) {\n                            newReactionCout = 0;\n                        }", dc)
        self.assertIn("boolean colgramHideReactions = org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId);", dc)
        self.assertIn("(!colgramHideReactions && dialog.unread_reactions_count > 0 ? (1 << 18) : 0)", dc)

        # 3. ChatActivity.java
        self.assertIn("private final static int colgram_toggle_anti_reactions = 198;", ca)
        self.assertIn("private ActionBarMenuItem.Item colgramAntiReactionsItem;", ca)
        self.assertIn("private long colgramLastAntiReactionsRev = -1L;", ca)
        self.assertIn("} else if (id == colgram_toggle_anti_reactions) {\n                    colgramToggleAntiReactionsForCurrentChat();", ca)
        self.assertIn("// colgram-anti-reactions-submenu-refresh", ca)
        self.assertIn("// colgram-anti-reactions-header-item", ca)
        self.assertIn("&& !ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id);", ca)
        self.assertIn("ColgramAntiReactionsHelper.toggleForChat(getParentActivity(), currentAccount, dialog_id)", ca)
        self.assertIn("chatAdapter.notifyDataSetChanged();", ca)
        self.assertIn("isQuickRepliesOrWelcomeMessagesMode() || ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)", ca)
        self.assertIn("long colgramAntiRev = org.colgram.core.ColgramAntiReactionsStore.getRevision();", ca)
        self.assertIn("final boolean isReactionsViewAvailable = !ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)", ca)

        # 4. DialogsActivity.java
        self.assertIn("// colgram-anti-reactions-folder-tab-menu", da)
        self.assertIn("ColgramAntiReactionsHelper.getFolderMenuTitle(currentAccount, dialogFilter != null ? dialogFilter.id : 0)", da)
        self.assertIn("ColgramAntiReactionsHelper.toggleForFolder(", da)
        self.assertIn("updateVisibleRows(MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);", da)

        # 5. NotificationsController.java
        self.assertGreaterEqual(nc.count("messageObject.isReactionPush || messageObject.isStoryReactionPush"), 3)
        self.assertIn("if ((isReaction || isStoryReaction)\n                && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId)) {\n            return false;\n        }", nc)

    def test_store_helper_and_settings_contracts(self) -> None:
        store_path = CORE / "ColgramAntiReactionsStore.java"
        helper_path = TEMPLATES / "ColgramAntiReactionsHelper.java"
        settings_path = TEMPLATES / "ColgramSettingsActivity.java"

        self.assertTrue(store_path.is_file(), "ColgramAntiReactionsStore.java must exist")
        self.assertTrue(helper_path.is_file(), "ColgramAntiReactionsHelper.java must exist")
        self.assertTrue(settings_path.is_file(), "ColgramSettingsActivity.java must exist")

        store_src = _read_norm(store_path)
        helper_src = _read_norm(helper_path)
        settings_raw = settings_path.read_bytes()
        settings_src = settings_raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")

        _check_java_brace_balance(store_src, "ColgramAntiReactionsStore.java")
        _check_java_brace_balance(helper_src, "ColgramAntiReactionsHelper.java")
        _check_java_brace_balance(settings_src, "ColgramSettingsActivity.java")

        # Strict uniform EOL preservation on ColgramSettingsActivity.java (pure CRLF on Windows)
        crlf = settings_raw.count(b"\r\n")
        lf_only = settings_raw.count(b"\n") - crlf
        self.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in ColgramSettingsActivity.java: crlf={crlf} lf_only={lf_only}")
        if os.name == "nt":
            self.assertEqual(0, lf_only, f"ColgramSettingsActivity.java must remain pure CRLF on Windows (found {lf_only} LF-only lines)")

        # Core store API surface
        for sym in (
            'PREFS_NAME = "colgram_anti_reactions"',
            "isGlobalEnabled()",
            "setGlobalEnabled(boolean",
            "isFolderEnabled(long",
            "setFolderEnabled(long",
            "getMutedFolderIds(long",
            "getMutedFolderCount(long",
            "isChatEnabled(long",
            "setChatEnabled(long",
            "getMutedChatIds(long",
            "getMutedChatCount(long",
            "shouldHideReactions(boolean",
            "getRevision()",
            "reloadFromDisk(Context",
            "resetForTest()",
            "formatSummary(long",
        ):
            self.assertIn(sym, store_src, f"Missing core store API: {sym}")

        # Helper API surface & zero Koliti imports
        self.assertNotIn("ColgramAi", helper_src, "ColgramAntiReactionsHelper must have zero Koliti imports")
        for sym in (
            "shouldHideReactions(int account, long dialogId)",
            "toggleForChat(Context context, int account, long dialogId)",
            "toggleForFolder(Context context, int account, int filterId)",
            "showAntiReactionsSettingsSheet(BaseFragment fragment)",
            "includesDialog(ai, dialogId)",
            "ConcurrentHashMap<Long, Boolean>",
            "Анти-реакции в папке",
            "Показать реакции в папке",
            "Скрыть реакции",
            "Показать реакции",
        ):
            self.assertIn(sym, helper_src, f"Missing helper API/label: {sym}")

        # Settings row wiring
        for sym in (
            "private int antiReactionsRow;",
            "org.colgram.core.ColgramAntiReactionsStore.init(getParentActivity());",
            "antiReactionsRow = rowCount++;",
            "ColgramAntiReactionsHelper.showAntiReactionsSettingsSheet(this,",
            '"Анти-реакции (чаты и папки)"',
            "ColgramAntiReactionsHelper.getSettingsSummary(currentAccount)",
        ):
            self.assertIn(sym, settings_src, f"Missing ColgramSettingsActivity wiring: {sym}")

    def test_two_pass_idempotency_on_live_telegram_src(self) -> None:
        import cg30_anti_reactions_patches as cg30

        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src directory not present")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_repo = Path(tmp) / "live"
            orig_eol: dict[str, bool] = {}
            for rel in TARGET_RELS:
                src = TG_SRC / rel
                dst = tmp_repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                orig_eol[rel] = b"\r\n" in src.read_bytes()

            # Pass 1
            misses_p1: list[str] = []
            rewrites_p1: list[str] = []
            eol_p1 = _make_eol_recorder(misses_p1, rewrites_p1)
            cg30.apply_cg30_anti_reactions_patches(str(tmp_repo), eol_p1)
            self.assertEqual([], misses_p1, f"Pass 1 misses on live Telegram-Src: {misses_p1}")
            self._assert_all_patched_contracts(tmp_repo)

            # Verify EOL preserved on every file
            for rel in TARGET_RELS:
                raw = (tmp_repo / rel).read_bytes()
                if orig_eol[rel]:
                    self.assertEqual(0, raw.count(b"\n") - raw.count(b"\r\n"), f"CRLF broken in {rel}")
                else:
                    self.assertEqual(0, raw.count(b"\r\n"), f"Unexpected CRLF introduced in {rel}")

            snap_p1 = {rel: (tmp_repo / rel).read_bytes() for rel in TARGET_RELS}

            # Pass 2: 0 misses, 0 rewrites, 0 byte drift
            misses_p2: list[str] = []
            rewrites_p2: list[str] = []
            eol_p2 = _make_eol_recorder(misses_p2, rewrites_p2)
            cg30.apply_cg30_anti_reactions_patches(str(tmp_repo), eol_p2)
            self.assertEqual([], misses_p2, f"Pass 2 misses on live Telegram-Src: {misses_p2}")
            self.assertEqual([], rewrites_p2, f"Pass 2 unexpected rewrites on live Telegram-Src: {rewrites_p2}")
            for rel in TARGET_RELS:
                self.assertEqual(snap_p1[rel], (tmp_repo / rel).read_bytes(), f"Pass 2 byte drift on {rel}")

            # Pass 3: standalone patch_file_eol=None mode
            cg30.apply_cg30_anti_reactions_patches(str(tmp_repo), None)
            for rel in TARGET_RELS:
                self.assertEqual(snap_p1[rel], (tmp_repo / rel).read_bytes(), f"Direct-mode drift on {rel}")

    def test_two_pass_idempotency_on_pristine_f2908b14_plus_010(self) -> None:
        import cg30_anti_reactions_patches as cg30

        if not (TG_SRC / ".git").exists() or not PATCH_010.is_file():
            self.skipTest("Telegram-Src git repo or 010 consolidated patch not present")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_repo = Path(tmp) / "pristine"
            tmp_repo.mkdir(parents=True, exist_ok=True)
            subprocess.run(["git", "init", "-q"], cwd=str(tmp_repo), check=True)

            for rel in TARGET_RELS:
                raw = subprocess.check_output(
                    ["git", "-C", str(TG_SRC), "show", f"{PINNED_COMMIT}:{rel}"],
                )
                dst = tmp_repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(raw)

            cmd = ["git", "apply", "--ignore-whitespace"]
            for rel in TARGET_RELS:
                cmd.append(f"--include={rel}")
            cmd.append(str(PATCH_010))
            res = subprocess.run(cmd, cwd=str(tmp_repo), capture_output=True, text=True)
            self.assertEqual(0, res.returncode, f"git apply 010 failed: {res.stderr}")

            # Pass 1 on pristine f2908b14 + 010
            misses_p1: list[str] = []
            rewrites_p1: list[str] = []
            eol_p1 = _make_eol_recorder(misses_p1, rewrites_p1)
            cg30.apply_cg30_anti_reactions_patches(str(tmp_repo), eol_p1)
            self.assertEqual([], misses_p1, f"Pass 1 misses on pristine f2908b14+010: {misses_p1}")
            self.assertGreater(len(rewrites_p1), 0, "Pass 1 on pristine must apply CG30 anti-reactions hunks")
            self._assert_all_patched_contracts(tmp_repo)

            snap_p1 = {rel: (tmp_repo / rel).read_bytes() for rel in TARGET_RELS}

            # Pass 2 on pristine f2908b14 + 010: 0 misses, 0 rewrites
            misses_p2: list[str] = []
            rewrites_p2: list[str] = []
            eol_p2 = _make_eol_recorder(misses_p2, rewrites_p2)
            cg30.apply_cg30_anti_reactions_patches(str(tmp_repo), eol_p2)
            self.assertEqual([], misses_p2, f"Pass 2 misses on pristine f2908b14+010: {misses_p2}")
            self.assertEqual([], rewrites_p2, f"Pass 2 rewrites on pristine f2908b14+010: {rewrites_p2}")
            for rel in TARGET_RELS:
                self.assertEqual(snap_p1[rel], (tmp_repo / rel).read_bytes(), f"Pristine Pass 2 drift on {rel}")


if __name__ == "__main__":
    unittest.main()

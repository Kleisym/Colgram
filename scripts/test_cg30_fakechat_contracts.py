#!/usr/bin/env python3
"""
CG30 FakeChat contract & 2-pass idempotency test suite.

Verifies:
1. All CG28 & CG30 FakeChat symbols, stealth defaults, 1:1 profile, all 10 statuses,
   auto-reply, pinned banner, unread divider, and isolation invariants.
2. Uniform LF EOL on all 4 FakeChat files (zero mixed EOLs).
3. Strictly 2-pass idempotency of `cg28_fake_chat_patches.apply(...)` on isolated
   copies of `ChatActivity.java` and `ProfileActivity.java` (0 misses on Pass 1,
   0 rewrites + identical SHA-256 & mtime on Pass 2, CRLF preserved).
4. Java syntax check of the isolated patched `ChatActivity.java` & `ProfileActivity.java`.
"""
from __future__ import annotations

import hashlib
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
TEMPLATES_DIR = SCRIPTS_DIR / "templates"
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SRC = REPO_ROOT / "Telegram-Src"

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import cg28_fake_chat_patches


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _make_eol_patcher(stats: dict):
    def patch_file_eol(path: str, old: str, new: str, label: str = "") -> bool:
        raw = pathlib.Path(path).read_bytes()
        is_crlf = b"\r\n" in raw
        text = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        old_n = old.replace("\r\n", "\n")
        new_n = new.replace("\r\n", "\n")
        if new_n in text and old_n not in text:
            return False
        if old_n not in text:
            stats["misses"].append(f"{os.path.basename(path)}: {label}")
            return False
        updated = text.replace(old_n, new_n, 1)
        if updated == text:
            return False
        out_bytes = (updated.replace("\n", "\r\n") if is_crlf else updated).encode("utf-8")
        pathlib.Path(path).write_bytes(out_bytes)
        stats["rewrites"].append(f"{os.path.basename(path)}: {label}")
        return True

    return patch_file_eol


class TestCg30FakeChatContracts(unittest.TestCase):
    def test_01_uniform_eol_and_isolation_locks(self):
        files = [
            CORE_DIR / "ColgramFakeChatStore.java",
            TEMPLATES_DIR / "ColgramFakeChatActivity.java",
            TEMPLATES_DIR / "ColgramFakeChatListActivity.java",
            SCRIPTS_DIR / "cg28_fake_chat_patches.py",
        ]
        for f in files:
            self.assertTrue(f.is_file(), f"missing {f}")
            raw = f.read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            self.assertEqual(crlf, 0, f"expected pure LF in {f.name}, found {crlf} CRLF")
            self.assertGreater(lf_only, 0, f"empty file {f.name}")

        store_txt = (CORE_DIR / "ColgramFakeChatStore.java").read_text(encoding="utf-8")
        for forbidden in ("import org.telegram.", "import org.json.", "import java.util.Base64", "java.util.Base64.", "android.util.Base64"):
            self.assertNotIn(forbidden, store_txt, f"forbidden {forbidden} in Store")
        for required in (
            'DB_NAME = "colgram_fake_chats.db"',
            "DB_VERSION = 3",
            "SYNTHETIC_PEER_BASE = 9_000_000_000_000L",
            'MEDIA_ROOT_DIR = "colgram_fake_chat_media"',
            "PEER_TYPE_GROUP",
            "PEER_TYPE_CHANNEL",
            "createOrGetThreadForDialog(",
            "createCustomGroupOrChannelThread(",
            "insertImportedMessages(",
            "getMessageSchemaUpgradeStatements(",
            "STATUS_RECORDING_VIDEO",
            "STATUS_UPLOADING_PHOTO",
            "STATUS_CHOOSING_STICKER",
            "KIND_UNREAD_DIVIDER",
            "isStealthModeEnabled(",
            "setStealthModeEnabled(",
            "getSchemaUpgradeStatements(",
            "exportThreadToJson(",
            "parseThreadBackupJson(",
            "importThreadFromJson(",
            "duplicateMessage(",
            "ensureTablesCreated(",
            "ensureIndexesCreated(",
            "ensureAllColumnsPresent(",
            "buildSchemaUpgradePlan(",
            "public void onDowngrade(",
            "public void onOpen(",
            "sortMessagesChronologically(",
            "normalizeChronologicalSortOrders(",
            "resequenceThreadSortOrdersLocked(",
            "getReplyQuoteText(",
            "setReplyQuoteText(",
            "getReplyDeletedFallbackName(",
            "ORDER BY date_sec ASC, sort_order ASC, id ASC",
        ):
            self.assertIn(required, store_txt, f"missing {required} in Store")

        upg_start = store_txt.index("public void onUpgrade(SQLiteDatabase db")
        upg_end = store_txt.index("@Override", upg_start + 20)
        upg_body = store_txt[upg_start:upg_end]
        self.assertNotIn("onCreate(db)", upg_body, "onUpgrade must not invoke onCreate(db) before ALTER TABLE")
        self.assertLess(
            upg_body.index("ensureTablesCreated(db)"),
            upg_body.index("ensureAllColumnsPresent(db)"),
            "ensureTablesCreated must precede ensureAllColumnsPresent",
        )
        self.assertLess(
            upg_body.index("ensureAllColumnsPresent(db)"),
            upg_body.index("ensureIndexesCreated(db)"),
            "ensureAllColumnsPresent must precede ensureIndexesCreated",
        )

        list_txt = (TEMPLATES_DIR / "ColgramFakeChatListActivity.java").read_text(encoding="utf-8")
        for required in (
            'false, false, false, "Импортировать"',
            "DialogObject.isEncryptedDialog(",
            "ColgramGuideSheet.showGuide(",
            "ColgramGuideSheet.GUIDE_FAKECHAT",
            "ColgramSpotlightOverlay.TAG_GUIDE_KEY",
        ):
            self.assertIn(required, list_txt, f"missing {required} in ColgramFakeChatListActivity")

        for name in ("ColgramFakeChatListActivity.java", "ColgramFakeChatActivity.java"):
            txt = (TEMPLATES_DIR / name).read_text(encoding="utf-8")
            self.assertNotIn("AlertDialog.Builder", txt, name)
            self.assertNotIn("Toast.makeText", txt, name)

        chat_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")
        for required in (
            "openThread(",
            "openForUser(",
            "openForDialog(",
            "showImportOrOpenSheet(",
            "showPartialMessagePickerSheet(",
            "actionBar.setupGlass(",
            "layoutManager.setStackFromEnd(false);",
            "Theme.createChatResources(context, false);",
            "BlurredBackgroundProviderImpl.topPanelChatActivity(",
            "BlurredBackgroundProviderImpl.bottomPanelChatActivity(",
            "resolveWallpaperDialogId()",
            "ChatThemeController.getInstance(currentAccount)",
            "getDialogWallpaper(linkedDialogId)",
            "getDialogTheme(linkedDialogId)",
            "ColgramConfig.getChatVideoWallpaper(linkedDialogId)",
            "ColgramConfig.getChatImageWallpaper(linkedDialogId)",
            "fakeVideoWallpaperView.releasePlayer()",
            "allowEmojisForNonPremium(true)",
            "msg.media_unread = false",
            "Integer.MIN_VALUE",
            "mo.customReplyName",
            "mo.sendPreviewEntry",
            "new ProfileActivity(",
            "class FakeProfileFragment extends BaseFragment",
            "showStealthDirectorPopup(",
            "showAutoReplySchedulerSheet(",
            "showFakeCallPreviewSheet(",
            "ChatUnreadCell",
            "class FakeChatListView extends RecyclerListView",
            "SpringAnimation",
            "cell.drawBackgroundInParent()",
            "cell.drawBackgroundInternal(canvas, true)",
            "cell.setSlidingOffset(0f);",
            "cell.setTranslationX(0f);",
            "buildDeletedReplyStub(",
            "\"Удалённое сообщение\"",
            "resolveReplyAuthorTitle(",
            "promptReplyQuoteSheet(",
            "rh.quote = true;",
            "rh.quote_text = quoteText;",
            "cell.replyImageReceiver.setImage(",
            "cell.setHighlighted(",
            "LinearSmoothScroller",
            "chatAdapter.setHasStableIds(true);",
            "DiffUtil.calculateDiff(",
            "int firstMessageIdx = -1;",
            "cur.firstInChat = (i == firstMessageIdx);",
            "a.fakeMessage.fwdFromUserId != b.fakeMessage.fwdFromUserId",
            "BlurredBackgroundSourceRenderNode",
            "DownscaleScrollableNoiseSuppressor",
            "class FakeChatHeaderContainer extends FrameLayout",
            "startVoiceRecordingForHold()",
            "ColgramFakeChatStore.sortMessagesChronologically(",
            "R.drawable.msg_calls",
            "R.drawable.input_mic",
            "R.drawable.send_plane_24",
            "R.raw.sound_in",
            "SUB_TOGGLE_SENDER",
            "SUB_AUTO_REPLY",
            "SUB_STATUS_PROFILE",
            "SUB_EVENT_CALL",
            "SUB_DIRECTOR_TOGGLE",
            "moreMenuItem.addColoredGap()",
            "\"Писать от: Вы\"",
            "\"Авто-ответ собеседника\"",
            "\"Статус и профиль\"",
            "\"Событие / Звонок\"",
            "\"Доп. инструменты\"",
            "toggleActiveSenderStealthily()",
            "showStatusAndProfileChooserSheet()",
            "directorBarVisible = false;",
            "editText.setHint(LocaleController.getString(R.string.Message));",
            "mo.viewsReloaded = true",
            "protected Drawable getNewDrawable()",
            "protected boolean getNewDrawableMotion()",
            "cell.isChat",
            "getStorageQueue()",
            "src.media instanceof TLRPC.TL_messageMediaPhoto && src.media.photo != null",
            "doc.attributes != null",
            "SELECT data, mid, date, read_state, send_state FROM messages_v2",
            "MessageObject.setUnreadFlags(",
            "ChatObject.isMegagroup(realChat)",
            "mo.customName",
            "mo.customAvatarDrawable",
            "isRoundVideoDocument(doc)",
            "thread != null && thread.isChannel() ? View.GONE : View.VISIBLE",
        ):
            self.assertIn(required, chat_txt, f"missing {required} in ColgramFakeChatActivity")
        # Composer hint must stay strictly native "Message" — never leak sender identity
        self.assertEqual(
            chat_txt.count("editText.setHint("),
            1,
            "composer editText.setHint() must only be set once to native R.string.Message",
        )
        # AndroidX ItemTouchHelper must NOT be used (replaced with bounded FakeChatListView swipe-to-reply)
        self.assertNotIn("ItemTouchHelper", chat_txt, "ItemTouchHelper must be replaced by FakeChatListView swipe-to-reply")
        # Permanent zero-canvas-bar stealth: directorBarScroll & dirKolitiTipPill must never exist on chat canvas
        self.assertNotIn("directorBarScroll", chat_txt, "directorBarScroll must NOT exist on FakeChat canvas")
        self.assertNotIn("dirKolitiTipPill", chat_txt, "dirKolitiTipPill must NOT exist on FakeChat canvas")

    def test_02_patch_script_2pass_idempotency_and_syntax(self):
        chat_src = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
        profile_src = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java"
        if not chat_src.is_file() or not profile_src.is_file():
            self.skipTest("Telegram-Src checkout not present")

        with tempfile.TemporaryDirectory(prefix="cg30_fakechat_patch_") as tmp:
            tmp_root = pathlib.Path(tmp)
            ui_dir = tmp_root / "TMessagesProj/src/main/java/org/telegram/ui"
            ui_dir.mkdir(parents=True, exist_ok=True)
            dst_chat = ui_dir / "ChatActivity.java"
            dst_profile = ui_dir / "ProfileActivity.java"
            shutil.copy2(chat_src, dst_chat)
            shutil.copy2(profile_src, dst_profile)

            # Pass 1
            stats1 = {"misses": [], "rewrites": []}
            p1 = _make_eol_patcher(stats1)
            cg28_fake_chat_patches.apply(str(tmp_root), p1, p1)
            self.assertEqual(stats1["misses"], [], f"Pass 1 misses: {stats1['misses']}")

            # Verify markers and CRLF preservation on both targets
            for fpath, markers in (
                (
                    dst_chat,
                    (
                        "colgram_open_fake_chat = 197;",
                        "id == colgram_open_fake_chat",
                        "// colgram-fake-chat-submenu-refresh",
                        "// colgram-fake-chat-header-item",
                        "// colgram-fake-chat-helpers-v2",
                        "ColgramFakeChatActivity.showImportOrOpenSheet(",
                    ),
                ),
                (
                    dst_profile,
                    (
                        "colgram_open_fake_chat = 199;",
                        "id == colgram_open_fake_chat",
                        "// colgram-fake-chat-profile-menu",
                        "// colgram-fake-chat-profile-chat-menu",
                        "// colgram-fake-chat-profile-return",
                        "colgramFromFakeChat",
                    ),
                ),
            ):
                raw = fpath.read_bytes()
                crlf = raw.count(b"\r\n")
                lf_only = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or lf_only == 0, f"{fpath.name} has mixed EOLs after patching (crlf={crlf}, lf_only={lf_only})")
                if os.name == "nt":
                    self.assertGreater(crlf, 0, f"{fpath.name} should preserve CRLF on Windows")
                txt = raw.decode("utf-8", errors="ignore")
                for m in markers:
                    self.assertIn(m, txt, f"missing marker {m} in {fpath.name}")

            sha_chat_1 = _sha256(dst_chat)
            sha_prof_1 = _sha256(dst_profile)
            mtime_chat_1 = dst_chat.stat().st_mtime_ns
            mtime_prof_1 = dst_profile.stat().st_mtime_ns

            # Pass 2 (strict idempotency: 0 misses, 0 rewrites, same hash & mtime)
            stats2 = {"misses": [], "rewrites": []}
            p2 = _make_eol_patcher(stats2)
            cg28_fake_chat_patches.apply(str(tmp_root), p2, p2)
            self.assertEqual(stats2["misses"], [], f"Pass 2 misses: {stats2['misses']}")
            self.assertEqual(stats2["rewrites"], [], f"Pass 2 rewrites: {stats2['rewrites']}")
            self.assertEqual(_sha256(dst_chat), sha_chat_1, "ChatActivity SHA-256 drifted on Pass 2")
            self.assertEqual(_sha256(dst_profile), sha_prof_1, "ProfileActivity SHA-256 drifted on Pass 2")
            self.assertEqual(dst_chat.stat().st_mtime_ns, mtime_chat_1, "ChatActivity mtime drifted on Pass 2")
            self.assertEqual(dst_profile.stat().st_mtime_ns, mtime_prof_1, "ProfileActivity mtime drifted on Pass 2")

            # Verify pristine (unpatched) ProfileActivity.java also patches cleanly in 2 passes
            pristine_dir = tmp_root / "pristine_check" / "TMessagesProj/src/main/java/org/telegram/ui"
            pristine_dir.mkdir(parents=True, exist_ok=True)
            pristine_prof = pristine_dir / "ProfileActivity.java"
            prof_raw = profile_src.read_bytes()
            prof_eol = "\r\n" if b"\r\n" in prof_raw else "\n"
            prof_norm = prof_raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
            for snippet in (
                "\n    private final static int colgram_open_fake_chat = 199;",
                (
                    "\n                } else if (id == colgram_open_fake_chat) {\n"
                    "                    long colgramFakeDid = chatId != 0 ? -chatId : userId;\n"
                    "                    if (colgramFakeDid != 0 && org.colgram.core.ColgramConfig.isFakeChatEnabled()) {\n"
                    "                        ColgramFakeChatActivity.showImportOrOpenSheet(ProfileActivity.this, currentAccount, colgramFakeDid, null);\n"
                    "                    }"
                ),
                (
                    "\n                // colgram-fake-chat-profile-menu\n"
                    "                boolean colgramFromFakeChat = parentLayout != null\n"
                    "                        && parentLayout.getFragmentStack() != null\n"
                    "                        && parentLayout.getFragmentStack().size() >= 2\n"
                    "                        && parentLayout.getFragmentStack().get(parentLayout.getFragmentStack().size() - 2) instanceof ColgramFakeChatActivity;\n"
                    "                if (!colgramFromFakeChat\n"
                    "                        && org.colgram.core.ColgramConfig.isFakeChatEnabled()\n"
                    "                        && !isBot\n"
                    "                        && currentEncryptedChat == null\n"
                    "                        && userId != UserObject.VERIFY\n"
                    "                        && userId != UserObject.REPLY_BOT) {\n"
                    "                    otherItem.addSubItem(colgram_open_fake_chat, R.drawable.msg_secret, \"Открыть в фейк-чате\");\n"
                    "                }"
                ),
                (
                    "        // colgram-fake-chat-profile-return\n"
                    "        if (parentLayout != null && parentLayout.getFragmentStack() != null && parentLayout.getFragmentStack().size() >= 2 && parentLayout.getFragmentStack().get(parentLayout.getFragmentStack().size() - 2) instanceof ColgramFakeChatActivity) {\n"
                    "            finishFragment();\n"
                    "            return true;\n"
                    "        }\n"
                ),
            ):
                prof_norm = prof_norm.replace(snippet, "")
            pristine_prof.write_bytes((prof_norm.replace("\n", prof_eol)).encode("utf-8"))

            pristine_stats_1 = {"misses": [], "rewrites": []}
            pp1 = _make_eol_patcher(pristine_stats_1)
            cg28_fake_chat_patches.apply(str(tmp_root / "pristine_check"), pp1, pp1)
            self.assertEqual(pristine_stats_1["misses"], [], f"Pristine Pass 1 misses: {pristine_stats_1['misses']}")
            pristine_sha_1 = _sha256(pristine_prof)

            pristine_stats_2 = {"misses": [], "rewrites": []}
            pp2 = _make_eol_patcher(pristine_stats_2)
            cg28_fake_chat_patches.apply(str(tmp_root / "pristine_check"), pp2, pp2)
            self.assertEqual(pristine_stats_2["misses"], [], f"Pristine Pass 2 misses: {pristine_stats_2['misses']}")
            self.assertEqual(pristine_stats_2["rewrites"], [], f"Pristine Pass 2 rewrites: {pristine_stats_2['rewrites']}")
            self.assertEqual(_sha256(pristine_prof), pristine_sha_1, "Pristine ProfileActivity drifted on Pass 2")

            # Syntax check patched copies via colgram-check.py
            check_script = SCRIPTS_DIR / "colgram-check.py"
            if check_script.is_file():
                proc = subprocess.run(
                    [sys.executable, "-B", str(check_script), "--syntax", str(dst_chat), str(dst_profile)],
                    cwd=str(REPO_ROOT),
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(
                    proc.returncode,
                    0,
                    f"colgram-check syntax failed:\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}",
                )


if __name__ == "__main__":
    unittest.main(verbosity=2)

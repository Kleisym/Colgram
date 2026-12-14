#!/usr/bin/env python3
"""Contract, 2-pass idempotency, EOL, upstream-marker preservation, and javac syntax tests
for CG39 Grand Finale Engineer 2:
  - FakeChat Premium Custom Emojis + Custom Emoji Reactions (all 9 gates)
  - Max Safe Local Free Telegram Premium (instant Translate bar, upsell suppression, Ghost Stories)
  - Unified ColgramPremiumActivity Free Premium Hub & ColgramPremiumConfig
"""

import hashlib
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent
REPO = SCRIPTS.parent
TG_SRC = REPO / "Telegram-Src"

PATCHER_FILE = SCRIPTS / "cg39_premium_emoji_patches.py"
FAKECHAT_TEMPLATE = SCRIPTS / "templates" / "ColgramFakeChatActivity.java"
PREMIUM_CONFIG_FILE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramPremiumConfig.java"
PREMIUM_ACTIVITY_TEMPLATE = SCRIPTS / "templates" / "ColgramPremiumActivity.java"
JVM_TEST_FILE = REPO / "tests" / "java" / "org" / "colgram" / "core" / "ColgramCg39PremiumConfigTest.java"
SELF_FILE = pathlib.Path(__file__).resolve()

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg39_premium_emoji_patches  # noqa: E402


TARGET_REL_FILES = (
    "TMessagesProj/src/main/java/org/telegram/ui/Components/EmojiView.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/Reactions/CustomEmojiReactionsWindow.java",
    "TMessagesProj/src/main/java/org/telegram/ui/SelectAnimatedEmojiDialog.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/ReactionsContainerLayout.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stories/PeerStoriesView.java",
)


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class Cg39FakeChatPremiumContractsTest(unittest.TestCase):

    def test_01_owned_files_exact_eols_and_core_boundary(self):
        # Pure LF files
        for p in (PATCHER_FILE, FAKECHAT_TEMPLATE, PREMIUM_CONFIG_FILE, JVM_TEST_FILE, SELF_FILE):
            self.assertTrue(p.is_file(), f"Missing owned file: {p}")
            raw = p.read_bytes()
            self.assertNotIn(b"\r\n", raw, f"Expected pure LF (found CRLF) in {p.name}")
            self.assertNotIn(b"\r", raw, f"Expected pure LF (found CR) in {p.name}")
            self.assertIn(b"\n", raw, f"Expected non-empty LF file: {p.name}")

        # ColgramPremiumActivity.java MUST remain uniform EOL (pure CRLF on Windows checkouts)
        self.assertTrue(PREMIUM_ACTIVITY_TEMPLATE.is_file(), f"Missing owned file: {PREMIUM_ACTIVITY_TEMPLATE}")
        pa_raw = PREMIUM_ACTIVITY_TEMPLATE.read_bytes()
        pa_crlf = pa_raw.count(b"\r\n")
        pa_bare_lf = pa_raw.count(b"\n") - pa_crlf
        self.assertFalse(pa_crlf > 0 and pa_bare_lf > 0, "ColgramPremiumActivity.java has mixed EOL")
        if os.name == "nt":
            self.assertGreater(pa_crlf, 0, "ColgramPremiumActivity.java must use CRLF on Windows")
            self.assertEqual(0, pa_bare_lf, "ColgramPremiumActivity.java has mixed bare LF")

        # Pure colgram-core boundary check
        core_src = PREMIUM_CONFIG_FILE.read_text(encoding="utf-8")
        self.assertNotIn("org.telegram.", core_src, "ColgramPremiumConfig must have zero org.telegram.* refs")
        for required in (
            "KEY_HIDE_PREMIUM_UPSELLS",
            "hidePremiumUpsellsEnabled = true",
            "public static boolean isHidePremiumUpsellsEnabled()",
            "public static void setHidePremiumUpsellsEnabled(boolean v)",
            "public static int getActiveFeatureCount()",
            "public static int getActiveFeatureCount(boolean freeStickersEnabled, boolean downloadSpeedBoostEnabled)",
        ):
            self.assertIn(required, core_src, f"ColgramPremiumConfig missing: {required}")

    def test_02_fakechat_and_premium_hub_template_contracts(self):
        fake_src = FAKECHAT_TEMPLATE.read_text(encoding="utf-8")
        for required in (
            "import org.telegram.ui.Components.EmojiPacksAlert;",
            "mdc.checkFeaturedEmoji();",
            "AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).putDocument(document);",
            "editText.updateAnimatedEmoji(true);",
            "new EmojiPacksAlert(ColgramFakeChatActivity.this, act, resourceProvider, sets)",
            "public void sendCustomEmojiDirect(TLRPC.Document emoji)",
            "playReactionBurstSpring(",
            "class FakeReactionBurstView extends View",
            "clearActiveReactionBursts();",
            "SpringForce.DAMPING_RATIO_LOW_BOUNCY",
            "directorBarVisible = false;",
            "final boolean[] hideDirectorIcon = new boolean[]{true};",
            "callOptionsBtn.setVisibility(View.GONE);",
            "mdc.checkStickers(MediaDataController.TYPE_EMOJIPACKS);",
            "ColgramGuideSheet.show(ColgramFakeChatActivity.this, ColgramGuideSheet.GUIDE_FAKECHAT)",
        ):
            self.assertIn(required, fake_src, f"ColgramFakeChatActivity missing: {required}")

        # CG40 100% Pure Telegram Stealth: ZERO on-canvas director/sandbox/Koliti chrome EVER
        fake_src_lower = fake_src.lower()
        for forbidden in (
            "dirKolitiTipPill",
            "directorBarScroll",
            "Подсказка Колити",
            "Песочница",
            "песочниц",
            "панель режиссёра",
            "Режим режиссёра",
        ):
            self.assertNotIn(forbidden, fake_src, f"ColgramFakeChatActivity must NOT contain: {forbidden}")
            self.assertNotIn(forbidden.lower(), fake_src_lower, f"ColgramFakeChatActivity must NOT contain (ci): {forbidden}")

        fake_list_src = (SCRIPTS / "templates" / "ColgramFakeChatListActivity.java").read_text(encoding="utf-8")
        self.assertIn("mdc.checkFeaturedEmoji();", fake_list_src, "ColgramFakeChatListActivity missing checkFeaturedEmoji()")
        self.assertIn("mdc.checkStickers(MediaDataController.TYPE_EMOJIPACKS);", fake_list_src)
        fake_list_lower = fake_list_src.lower()
        for forbidden in ("песочниц", "панель режиссёра", "режим режиссёра"):
            self.assertNotIn(forbidden, fake_list_lower, f"ColgramFakeChatListActivity must NOT contain: {forbidden}")

        prem_src = PREMIUM_ACTIVITY_TEMPLATE.read_text(encoding="utf-8")
        for required in (
            "import org.colgram.core.ColgramDesignConfig;",
            "import org.colgram.core.ColgramFreePremiumStickers;",
            "freePremiumStickersRow",
            "downloadSpeedBoostRow",
            "hidePremiumUpsellsRow",
            "localProfileCosmeticsRow",
            "fakeChatPremiumEmojiRow",
            "ColgramPremiumConfig.getActiveFeatureCount(freeStickers, speedBoost)",
            "presentFragment(new ColgramLocalProfileActivity());",
            "presentFragment(new ColgramFakeChatListActivity());",
            "ColgramFreePremiumStickers.setEnabled(appCtx, next);",
            "ColgramDesignConfig.setDownloadSpeedBoostEnabled(next);",
            "ColgramPremiumConfig.setHidePremiumUpsellsEnabled(next);",
            "kolitiGuideTipRow",
            'ColgramGuideSheet.show(ColgramPremiumActivity.this, "premium");',
        ):
            self.assertIn(required, prem_src, f"ColgramPremiumActivity missing: {required}")

    def test_03_two_pass_idempotency_eol_and_javac_syntax_on_temp_copies(self):
        for rel in TARGET_REL_FILES:
            if not (TG_SRC / rel).is_file():
                self.skipTest(f"Missing Telegram-Src target: {rel}")

        with tempfile.TemporaryDirectory(prefix="cg39_fakechat_prem_") as td:
            tmp_root = pathlib.Path(td)
            copied = []
            orig_eols = {}
            for rel in TARGET_REL_FILES:
                src = TG_SRC / rel
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                copied.append(dst)
                raw = src.read_bytes()
                orig_eols[rel] = (b"\r\n" in raw)

            ev_before = (tmp_root / TARGET_REL_FILES[0]).read_text(encoding="utf-8", errors="ignore")
            already_applied = "COLGRAM_CG39_EMOJI_ALLOW_NON_PREMIUM_REFRESH = 1" in ev_before

            # Pass 1 with pathlib.Path contract!
            changed_1 = cg39_premium_emoji_patches.apply(tmp_root)
            if already_applied:
                self.assertFalse(changed_1, "Pass 1 must be no-op when markers already exist")
            else:
                self.assertTrue(changed_1, "Pass 1 must return True on unpatched temp copies")

            # Verify EmojiView markers + upstream marker preservation
            ev_src = (tmp_root / TARGET_REL_FILES[0]).read_text(encoding="utf-8", errors="ignore")
            for required in (
                "COLGRAM_CG39_EMOJI_ALLOW_NON_PREMIUM_REFRESH = 1",
                "COLGRAM_CG39_EMOJI_DIFF_CONTENTS_REFRESH = 1",
                "COLGRAM_CG39_EMOJI_BIND_ALLOW_NON_PREMIUM = 1",
                "COLGRAM_CG39_EMOJI_TABS_INCLUDE_FEATURED = 1",
                "COLGRAM_CG39_EMOJI_PACK_HEADER_DIVIDER = 1",
                "COLGRAM_CG39_EMOJI_SEARCH_CATEGORIES = 1",
                "COLGRAM_CG39_EMOJI_SEARCH_ADAPTER = 1",
                "COLGRAM_CG39_EMOJI_PREVIEW_SEND = 1",
                "COLGRAM_CG39_EMOJI_PREVIEW_NEED_SEND = 1",
                "mdc.checkFeaturedEmoji();",
                "emojiTabs.updateEmojiPacks(getEmojipacks());",
                "return !colgramAllowChanged;",
                "sendCustomEmojiDirect(emoji);",
                # Upstream cg28 markers preserved verbatim
                "TLRPC.User colgramCurUser = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();",
                "UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n                boolean botSelf",
            ):
                self.assertIn(required.replace("\n", "\r\n") if "\r\n" in ev_src else required, ev_src, f"EmojiView missing: {required}")

            # Verify CustomEmojiReactionsWindow markers + upstream ui_premium_patches marker preservation
            cerw_src = (tmp_root / TARGET_REL_FILES[1]).read_text(encoding="utf-8", errors="ignore")
            for required in (
                "COLGRAM_CG39_FAKECHAT_REACTION_SELECT = 1",
                "COLGRAM_CG39_FAKECHAT_REACTION_DIALOG_UNLOCK = 1",
                "boolean colgramSavedTagsFree = reactionsContainerLayout.getWindowType() == SelectAnimatedEmojiDialog.TYPE_TAGS",
                "boolean colgramFakeChatFree = baseFragment instanceof org.telegram.ui.ColgramFakeChatActivity;",
                "selectAnimatedEmojiDialog.setColgramAllowNonPremium(true);",
            ):
                self.assertIn(required, cerw_src, f"CustomEmojiReactionsWindow missing: {required}")

            # Verify SelectAnimatedEmojiDialog markers + upstream markers preservation
            saed_src = (tmp_root / TARGET_REL_FILES[2]).read_text(encoding="utf-8", errors="ignore")
            for required in (
                "COLGRAM_CG39_SELECT_DIALOG_NON_PREMIUM_REFRESH = 1",
                "COLGRAM_CG39_SELECT_DIALOG_FAKECHAT_CTOR = 1",
                "COLGRAM_CG39_SELECT_DIALOG_LONGPRESS_UNLOCK = 1",
                "COLGRAM_CG39_SELECT_DIALOG_HEADER_UNLOCK = 1",
                "public SelectAnimatedEmojiDialog setColgramAllowNonPremium(boolean allow)",
                "!imageViewEmoji.isDefaultReaction && !colgramAllowNonPremium && !UserConfig.getInstance(currentAccount).isPremium()",
                "lock = !pack.free && !colgramAllowNonPremium && !UserConfig.getInstance(currentAccount).isPremium();",
            ):
                self.assertIn(required, saed_src, f"SelectAnimatedEmojiDialog missing: {required}")
            saed_norm = saed_src.replace("\r\n", "\n")
            self.assertIn(
                "!(type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n                        lock = !pack.free",
                saed_norm,
                "SelectAnimatedEmojiDialog must preserve ui_premium_patches marker verbatim",
            )

            # Verify ReactionsContainerLayout markers + upstream marker preservation
            rcl_src = (tmp_root / TARGET_REL_FILES[3]).read_text(encoding="utf-8", errors="ignore")
            for required in (
                "COLGRAM_CG39_FAKECHAT_TOP_REACTIONS = 1",
                "COLGRAM_CG39_FAKECHAT_CHECK_PREMIUM_REACTIONS = 1",
                "fragment instanceof org.telegram.ui.ColgramFakeChatActivity",
                "UserConfig.getInstance(currentAccount).isPremium() || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
            ):
                self.assertIn(required, rcl_src, f"ReactionsContainerLayout missing: {required}")

            # Verify ChatActivity markers
            chat_src = (tmp_root / TARGET_REL_FILES[4]).read_text(encoding="utf-8", errors="ignore")
            for required in (
                "COLGRAM_CG39_INSTANT_TRANSLATE_BAR = 1",
                "COLGRAM_CG39_SUPPRESS_SPEED_PROMO = 1",
                "COLGRAM_CG39_SUPPRESS_VOICE_TRANSCRIBE_UPSELL = 1",
                "org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()",
                "org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled() && org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()",
                "org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled() && org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()",
            ):
                self.assertIn(required, chat_src, f"ChatActivity missing: {required}")

            # Verify DialogsActivity markers
            dlg_src = (tmp_root / TARGET_REL_FILES[5]).read_text(encoding="utf-8", errors="ignore")
            for required in (
                "COLGRAM_CG39_HIDE_DIALOGS_PREMIUM_HINTS = 1",
                "COLGRAM_CG39_HIDE_DIALOGS_SPEED_PILL = 1",
                "org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled()",
            ):
                self.assertIn(required, dlg_src, f"DialogsActivity missing: {required}")

            # Verify PeerStoriesView unlocked stealth icon + direct Ghost Stories toggle
            psv_src = (tmp_root / TARGET_REL_FILES[6]).read_text(encoding="utf-8", errors="ignore")
            self.assertIn("COLGRAM_CG39_GHOST_STORIES_UNLOCKED_STEALTH = 1", psv_src)
            self.assertNotIn("R.drawable.msg_stealth_locked", psv_src, "Padlock msg_stealth_locked must be replaced")
            self.assertIn("org.colgram.core.ColgramConfig.isStealthStoriesEnabled()", psv_src)
            self.assertIn("org.colgram.core.ColgramConfig.setStealthStoriesEnabled(next)", psv_src)

            # Verify EOL preservation on every patched target
            for rel in TARGET_REL_FILES:
                raw = (tmp_root / rel).read_bytes()
                has_crlf = b"\r\n" in raw
                has_bare_lf = raw.replace(b"\r\n", b"").count(b"\n") > 0
                if orig_eols[rel]:
                    self.assertTrue(has_crlf and not has_bare_lf, f"Mixed/broken CRLF in {rel}")
                else:
                    self.assertFalse(has_crlf, f"Unexpected CRLF introduced in LF file {rel}")

            hashes_after_p1 = {rel: _sha256(tmp_root / rel) for rel in TARGET_REL_FILES}

            # Pass 2: strictly idempotent (also verifies str repo_path compatibility!)
            changed_2 = cg39_premium_emoji_patches.apply(str(tmp_root))
            self.assertFalse(changed_2, "Pass 2 must be strictly idempotent (return False)")
            for rel in TARGET_REL_FILES:
                self.assertEqual(hashes_after_p1[rel], _sha256(tmp_root / rel), f"Byte drift on Pass 2 in {rel}")

            # Real javac syntax gate on all 7 patched temp files
            cmd = [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *[str(p) for p in copied]]
            res = subprocess.run(cmd, cwd=str(REPO), capture_output=True, text=True, encoding="utf-8", errors="replace")
            self.assertEqual(
                0,
                res.returncode,
                f"colgram-check.py --syntax failed on patched temp copies:\n{res.stdout}\n{res.stderr}",
            )


if __name__ == "__main__":
    unittest.main()

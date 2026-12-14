#!/usr/bin/env python3
"""CG37 ColeMailer 1-Tap Pause / Resume / Edit / Delete UX Contract Tests.

Verifies:
1. Pure EOL compliance:
   - ColgramBroadcastActivity.java & ColgramNativeColemailerBridge.java: pure CRLF
   - ColgramGuideSheet.java, ColgramColemailerEngine.java, cg37_mailer_ux_patches.py,
     ColgramCg37MailerPauseTest.java: pure LF
2. 2-pass idempotency of `cg37_mailer_ux_patches.apply(...)` AND chained
   `cg34_settings_patches.apply(...)` on isolated temp copy of `Telegram-Src/.../ChatActivity.java`
   (0 misses, 0 Pass-2 rewrites, byte-identical Pass 1 vs Pass 2, preserves CG24/CG28/CG30/CG34/CG35 markers).
3. Telegram-Src symbol & resource verification:
   - `ChatActivityTopPanelLayout`, `AnimatedLinearLayout.setViewVisible/setPriority/setDebugName`
   - `ActionBarMenuItem.Item.setText/setIcon/setColors/setVisibility`
   - `BulletinFactory.createSimpleBulletin`, `MessagesController.dialogs_dict`, `Switch`
   - `R.drawable.msg_round_pause_m`, `R.drawable.msg_round_play_m`, `R.drawable.msg_chats_remove`,
     `R.raw.chats_infotip`, and all `Theme.key_*` constants referenced.
4. UX contracts in engine, bridge, `ColgramBroadcastActivity.java`, and `ColgramGuideSheet.java`.
"""
from __future__ import annotations

import hashlib
import os
import pathlib
import shutil
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS = REPO_ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TESTS_JAVA = REPO_ROOT / "tests" / "java" / "org" / "colgram" / "core"
TG_SRC = REPO_ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg34_settings_patches  # noqa: E402
import cg37_mailer_ux_patches  # noqa: E402


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _read_norm(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg37MailerPauseContracts(unittest.TestCase):
    def test_01_pure_eols(self):
        crlf_files = (
            TEMPLATES / "ColgramBroadcastActivity.java",
            TEMPLATES / "ColgramNativeColemailerBridge.java",
        )
        lf_files = (
            TEMPLATES / "ColgramGuideSheet.java",
            CORE / "ColgramColemailerEngine.java",
            SCRIPTS / "cg37_mailer_ux_patches.py",
            SCRIPTS / "cg34_settings_patches.py",
            TESTS_JAVA / "ColgramCg37MailerPauseTest.java",
            pathlib.Path(__file__),
        )
        for p in crlf_files:
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"{p.name} mixes CRLF ({crlf}) and bare LF ({bare_lf})")
            if os.name == "nt":
                self.assertEqual(bare_lf, 0, f"{p.name} must be pure CRLF on Windows (found {bare_lf} bare LF)")
                self.assertGreater(crlf, 0, f"{p.name} expected CRLF lines on Windows")

        for p in lf_files:
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertEqual(crlf, 0, f"{p.name} must be pure LF (found {crlf} CRLF)")
            self.assertGreater(bare_lf, 0, f"{p.name} expected LF lines")

    def test_02_engine_and_bridge_pause_apis(self):
        eng = _read_norm(CORE / "ColgramColemailerEngine.java")
        for banned in ("import org.telegram.", "import org.json.", "import android."):
            self.assertNotIn(banned, eng, f"ColgramColemailerEngine must stay pure Java ({banned})")
        for token in (
            "public static boolean isSavedBroadcastCampaign(",
            "public synchronized List<BroadcastCampaign> listSavedCampaigns(",
            "public static boolean campaignTargetsDialog(",
            "public synchronized List<BroadcastCampaign> getCampaignsForDialog(",
            "public synchronized List<BroadcastCampaign> getActiveCampaignsForDialog(",
            "public synchronized boolean setCampaignEnabled(",
            "public synchronized int setCampaignsEnabledByName(",
            "public synchronized List<String> pauseCampaignsForDialogNames(",
            "public synchronized int pauseCampaignsForDialog(",
            "public synchronized int resumeCampaignsForDialog(",
            "public synchronized List<String> pauseAllActiveCampaignNames(",
            "public synchronized int pauseAllActiveCampaigns(",
            "public synchronized boolean excludeDialogFromCampaign(",
        ):
            self.assertIn(token, eng, f"ColgramColemailerEngine.java missing {token}")

        bridge = _read_norm(TEMPLATES / "ColgramNativeColemailerBridge.java")
        for token in (
            "public static void addBroadcastStateListener(",
            "public static void removeBroadcastStateListener(",
            "public static void notifyBroadcastStateChanged(",
            "public static String resolveDialogTitlePublic(",
            "public static boolean isCampaignActivelyRunning(",
            "public static boolean hasAnyActiveBroadcast(",
            "public static boolean isDialogTargetedByCampaign(",
            "public static List<ColgramColemailerEngine.BroadcastCampaign> getCampaignsForDialog(",
            "public static List<ColgramColemailerEngine.BroadcastCampaign> getActiveCampaignsForDialog(",
            "public static List<String> pauseCampaignsForDialog(",
            "public static List<String> resumePausedCampaignsForDialog(",
            "public static int resumeCampaignsByName(",
            "public static List<String> pauseAllActiveCampaigns(",
            "public static boolean setCampaignPausedState(",
            "public static boolean excludeDialogFromCampaign(",
            "public static boolean deleteCampaignPermanently(",
            "public static String formatCampaignScheduleSummary(",
        ):
            self.assertIn(token, bridge, f"ColgramNativeColemailerBridge.java missing {token}")

    def test_03_broadcast_activity_and_guide_ux_contracts(self):
        bc = _read_norm(TEMPLATES / "ColgramBroadcastActivity.java")
        self.assertNotIn("Toast.makeText", bc)
        self.assertNotIn("import android.widget.Toast;", bc)
        self.assertNotIn("AlertDialog.Builder", bc)
        self.assertNotIn("ColgramGlobalOrbController", bc)
        self.assertEqual(1, bc.count("executor.execute("))

        for token in (
            "public static ColgramBroadcastActivity openForCampaign(",
            "public static void showBroadcastBulletin(",
            "public static boolean hasSavedBroadcastsForDialog(",
            "public static boolean hasActiveBroadcastsForDialog(",
            "public static void bindChatBroadcastMenuItems(",
            "public static void handleChatQuickPauseAction(",
            "public static void showChatBroadcastControlSheet(",
            "public static void showCampaignQuickActionsSheet(",
            "public static void showExcludeSingleChatSheet(",
            "public static View createChatActiveBannerView(",
            "public static void bindChatActiveBannerView(",
            "BulletinFactory.of(fragment)",
            "Приостановить рассылку",
            "Возобновить рассылку",
            "Управление рассылками",
            "Рассылка на паузе (сохранена)",
            "Приостановить все рассылки (сохранить)",
            "Приостановить все в этом чате (сохранить)",
            "На паузе (сохранена)",
            "Рассылка на паузе — настройки сохранены",
            "Приостановить (сохранить)",
            "Запустить снова",
            "Отключить только в чате",
            "Удалить навсегда",
            "Рассылка активна",
            "SavedCampaignRowCell",
            "ChatActiveBannerView",
        ):
            self.assertIn(token, bc, f"ColgramBroadcastActivity.java missing UX token: {token}")

        guide = _read_norm(TEMPLATES / "ColgramGuideSheet.java")
        self.assertIn(
            "Чтобы остановить рассылку без удаления — нажмите «Пауза» в меню ⋮ чата или выключите тумблер в ColeMailer: рассылка сохранится, её можно снова включить, изменить или удалить.",
            guide,
            "ColgramGuideSheet.java must document 1-tap pause without deletion",
        )

    def test_04_telegram_src_symbols_and_resources_exist(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not present")

        java_root = TG_SRC / "TMessagesProj/src/main/java"
        res_root = TG_SRC / "TMessagesProj/src/main/res"

        # Verify Telegram-Src Java symbols
        checks = [
            (
                java_root / "org/telegram/ui/Components/ChatActivityTopPanelLayout.java",
                ("public class ChatActivityTopPanelLayout extends AnimatedLinearLayout",),
            ),
            (
                java_root / "org/telegram/ui/Components/AnimatedLinearLayout.java",
                ("public void setPriority(View child, int priority)", "public void setViewVisible(View child, boolean visible, boolean animated)", "public void setDebugName(View child, String tag)"),
            ),
            (
                java_root / "org/telegram/ui/ActionBar/ActionBarMenuItem.java",
                ("public static class Item", "public void setText(CharSequence text)", "public void setIcon(int icon)", "public void setColors(int textColor, int iconColor)", "public void setVisibility(int visibility)"),
            ),
            (
                java_root / "org/telegram/ui/Components/BulletinFactory.java",
                ("public Bulletin createSimpleBulletin(int iconRawId, CharSequence text, CharSequence subtext, CharSequence button, Runnable onButtonClick)", "public static boolean canShowBulletin("),
            ),
            (
                java_root / "org/telegram/messenger/MessagesController.java",
                ("public LongSparseArray<TLRPC.Dialog> dialogs_dict =",),
            ),
            (
                java_root / "org/telegram/ui/Components/Switch.java",
                ("public Switch(Context context, Theme.ResourcesProvider resourcesProvider)", "public void setChecked(boolean checked, boolean animated)"),
            ),
            (
                java_root / "org/telegram/ui/ActionBar/Theme.java",
                ("key_color_orange", "key_chat_topPanelTitle", "key_actionBarDefaultSubmenuItem", "key_featuredStickers_addButton", "key_switchTrack", "key_switchTrackChecked"),
            ),
        ]
        for path, symbols in checks:
            self.assertTrue(path.is_file(), f"Missing Telegram-Src file: {path}")
            src = _read_norm(path)
            for sym in symbols:
                self.assertIn(sym, src, f"{path.name} missing symbol: {sym}")

        # Verify drawable and raw resources exist
        for drawable in ("msg_round_pause_m", "msg_round_play_m", "msg_chats_remove", "msg_send", "msg_edit", "msg_delete"):
            matches = list(res_root.glob(f"drawable*/{drawable}.*"))
            self.assertTrue(matches, f"Missing Telegram-Src drawable resource: {drawable}")
        raw_matches = list((res_root / "raw").glob("chats_infotip.*"))
        self.assertTrue(raw_matches, "Missing Telegram-Src raw Lottie resource: chats_infotip")

    def test_05_chat_activity_patch_two_pass_idempotency_isolated(self):
        real_chat = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
        real_already_patched = (
            real_chat.is_file()
            and "COLGRAM_CG37_MAILER_PAUSE_FIELD = 1" in _read_norm(real_chat)
        )
        expected_markers = (
            "COLGRAM_CG37_MAILER_PAUSE_FIELD = 1",
            "colgram_broadcast_pause_toggle = 201;",
            "COLGRAM_CG37_MAILER_PAUSE_CLICK = 1",
            "COLGRAM_CG37_MAILER_PAUSE_REFRESH = 1",
            "COLGRAM_CG37_MAILER_PAUSE_ITEM = 1",
            "COLGRAM_CG37_MAILER_PAUSE_INIT = 1",
            "COLGRAM_CG37_MAILER_TOP_BANNER = 1",
            "COLGRAM_CG37_MAILER_RESUME = 1",
            "COLGRAM_CG37_MAILER_PAUSE_DETACH = 1",
            "COLGRAM_CG37_MAILER_DESTROY = 1",
            "COLGRAM_CG37_MAILER_CAN_SHOW = 1",
            "COLGRAM_CG37_MAILER_HELPERS = 1",
            "ColgramBroadcastActivity.bindChatBroadcastMenuItems(",
            "ColgramBroadcastActivity.handleChatQuickPauseAction(",
            "ColgramBroadcastActivity.createChatActiveBannerView(",
            "ColgramBroadcastActivity.bindChatActiveBannerView(",
            # Existing markers strictly preserved
            "// colgram-broadcast-header-item",
            "// colgram-broadcast-submenu-refresh",
            "// colgram-broadcast-chat-helpers",
            "// colgram-post-buttons-chat-helpers",
            "// colgram-fake-chat-header-item",
            "// colgram-cg34-allow-delete-field",
        )

        with tempfile.TemporaryDirectory(prefix="cg37_mailer_ux_") as tmp:
            tmp_root = pathlib.Path(tmp)
            target_chat = tmp_root / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
            target_chat.parent.mkdir(parents=True, exist_ok=True)
            if real_chat.is_file() and not real_already_patched:
                shutil.copy2(real_chat, target_chat)
            else:
                target_chat.write_text(
                    "public class ChatActivity {\r\n"
                    "    // colgram-cg34-allow-delete-field\r\n"
                    "    private final static int colgram_toggle_allow_delete = 199;\r\n"
                    "    void onItem(int id) {\r\n"
                    "                } else if (id == topic_close) {\r\n"
                    "                }\r\n"
                    "    }\r\n"
                    "    void onShowSubMenu() {\r\n"
                    "                    // colgram-broadcast-submenu-refresh\r\n"
                    "                    colgramUpdateBroadcastHeaderItem();\r\n"
                    "                    // colgram-fake-chat-submenu-refresh\r\n"
                    "    }\r\n"
                    "    void createMenu() {\r\n"
                    "            // colgram-broadcast-header-item\r\n"
                    "            colgramBroadcastItem = headerItem.lazilyAddSubItem(colgram_broadcast_config, R.drawable.msg_send, \"Настроить рассылку\");\r\n"
                    "            colgramUpdateBroadcastHeaderItem();\r\n"
                    "            // colgram-fake-chat-header-item\r\n"
                    "    }\r\n"
                    "    void updateTopPanel(boolean animated) {\r\n"
                    "        topPanelLayout.setViewVisible(topChatPanelView, show, animated);\r\n"
                    "\r\n"
                    "        checkListViewPaddings();\r\n"
                    "    }\r\n"
                    "    public void onResume() {\r\n"
                    "        checkShowBlur(false);\r\n"
                    "        activityResumeTime = System.currentTimeMillis();\r\n"
                    "    }\r\n"
                    "    public void onPause() {\r\n"
                    "        scrolling = false;\r\n"
                    "        if (scrimPopupWindow != null) {\r\n"
                    "        }\r\n"
                    "    }\r\n"
                    "    public void onFragmentDestroy() {\r\n"
                    "        ColgramPostButtonsSheet.detachForChat(this);\r\n"
                    "    }\r\n"
                    "    // colgram-broadcast-chat-helpers\r\n"
                    "    public boolean colgramCanShowBroadcastConfig() {\r\n"
                    "        if (!org.colgram.core.ColgramConfig.isBroadcasterEnabled()) {\r\n"
                    "            return false;\r\n"
                    "        }\r\n"
                    "        return true;\r\n"
                    "    }\r\n"
                    "    // colgram-post-buttons-chat-helpers\r\n"
                    "}\r\n",
                    encoding="utf-8",
                    newline="",
                )

            misses = []
            writes = [0]

            def eol_patch(filepath, old, new, label=""):
                raw = pathlib.Path(filepath).read_bytes()
                use_crlf = b"\r\n" in raw
                norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
                old_n = old.replace("\r\n", "\n")
                new_n = new.replace("\r\n", "\n")
                if new_n in norm:
                    return False
                if old_n not in norm:
                    misses.append(label)
                    return False
                updated = norm.replace(old_n, new_n, 1)
                out = updated.replace("\n", "\r\n") if use_crlf else updated
                pathlib.Path(filepath).write_bytes(out.encode("utf-8"))
                writes[0] += 1
                return True

            # Pass 1 via chained cg34_settings_patches.apply
            cg34_settings_patches.apply(str(tmp_root), eol_patch_fn=eol_patch)
            self.assertEqual([], misses, f"Pass 1 misses: {misses}")
            self.assertGreater(writes[0], 0, "Pass 1 must patch ChatActivity.java")
            hash_after_p1 = _sha256(target_chat)
            p1_text = _read_norm(target_chat)

            for marker in expected_markers:
                self.assertIn(marker, p1_text, f"Patched ChatActivity missing {marker}")

            # Pass 2: strictly 0 writes, 0 misses, byte-identical!
            writes[0] = 0
            cg34_settings_patches.apply(str(tmp_root), eol_patch_fn=eol_patch)
            self.assertEqual([], misses, f"Pass 2 misses: {misses}")
            self.assertEqual(0, writes[0], "Pass 2 must perform 0 rewrites")
            self.assertEqual(hash_after_p1, _sha256(target_chat), "Pass 2 must be byte-identical to Pass 1")

            # Direct invocation of cg37_mailer_ux_patches is also 0-write no-op
            cg37_mailer_ux_patches.apply(str(tmp_root), eol_patch_fn=eol_patch)
            self.assertEqual([], misses)
            self.assertEqual(0, writes[0])

            # When live Telegram-Src ChatActivity.java is already patched, also verify live idempotency
            if real_already_patched:
                live_root = tmp_root / "live_patched"
                live_copy = live_root / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
                live_copy.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(real_chat, live_copy)
                live_hash = _sha256(live_copy)
                live_text = _read_norm(live_copy)
                for marker in expected_markers:
                    self.assertIn(marker, live_text, f"Live patched ChatActivity missing {marker}")
                writes[0] = 0
                cg34_settings_patches.apply(str(live_root), eol_patch_fn=eol_patch)
                cg37_mailer_ux_patches.apply(str(live_root), eol_patch_fn=eol_patch)
                self.assertEqual([], misses, f"Live patched ChatActivity Pass-2 misses: {misses}")
                self.assertEqual(0, writes[0], "Live patched ChatActivity Pass-2 must perform 0 rewrites")
                self.assertEqual(live_hash, _sha256(live_copy), "Live patched ChatActivity must remain byte-identical")


if __name__ == "__main__":
    unittest.main()

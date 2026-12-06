#!/usr/bin/env python3
"""Contract & isolated 2-pass patcher tests for CG24 WS-4 (Colgram Notification Center)."""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg24_notifications_patches  # noqa: E402


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _make_eol_patcher(misses: list[str], rewrites: list[str]):
    def _patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        p = Path(filepath)
        if not p.is_file():
            misses.append(description or filepath)
            return False
        raw = p.read_bytes()
        crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        t_norm = target.replace("\r\n", "\n")
        r_norm = replacement.replace("\r\n", "\n")
        if r_norm and r_norm in norm:
            return True
        if t_norm not in norm:
            misses.append(description or filepath)
            return False
        updated = norm.replace(t_norm, r_norm, 1)
        if updated != norm:
            out = updated.replace("\n", "\r\n") if crlf else updated
            p.write_bytes(out.encode("utf-8"))
            rewrites.append(description or p.name)
        return True

    return _patch


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.index(signature_prefix)
    brace_open = src.index("{", idx)
    depth = 0
    for pos in range(brace_open, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for {signature_prefix}")


class Cg24NotificationsContractsTest(unittest.TestCase):
    def test_01_notification_prefs_pinned_api_and_uniform_eol(self):
        path = CORE / "ColgramNotificationPrefs.java"
        self.assertTrue(path.is_file(), f"Missing {path}")
        raw = path.read_bytes()
        crlf = raw.count(b"\r\n")
        bare_lf = raw.count(b"\n") - crlf
        self.assertTrue(crlf == 0 or bare_lf == 0, "Mixed EOL in ColgramNotificationPrefs.java")

        src = _read(path)
        for token in (
            "CAT_DELETED = 1",
            "CAT_EDITED = 2",
            "CAT_DEFENDER = 3",
            "CAT_BYPASS = 4",
            "CAT_COLEMAILER = 5",
            "CAT_STORAGE = 6",
            "CAT_OTA = 7",
            "STYLE_HEADS_UP = 0",
            "STYLE_DEFAULT = 1",
            "STYLE_SILENT = 2",
            "VIBRATION_OFF = 0",
            "VIBRATION_SHORT = 1",
            "VIBRATION_DOUBLE = 2",
            "VIBRATION_LONG = 3",
            "LOCKSCREEN_FULL = 0",
            "LOCKSCREEN_TITLE_ONLY = 1",
            "LOCKSCREEN_HIDDEN = 2",
            "CHAT_SCOPE_DM_ONLY = 0",
            "CHAT_SCOPE_DM_AND_GROUPS = 1",
            "CHAT_SCOPE_ALL = 2",
            "public static void init(Context context)",
            "public static boolean isMasterEnabled()",
            "public static void setMasterEnabled(boolean enabled)",
            "public static boolean isCategoryEnabled(int category)",
            "public static void setCategoryEnabled(int category, boolean enabled)",
            "public static int getDisplayStyle()",
            "public static void setDisplayStyle(int style)",
            "public static boolean isSoundEnabled()",
            "public static void setSoundEnabled(boolean enabled)",
            "public static int getVibrationMode()",
            "public static void setVibrationMode(int mode)",
            "public static long[] getVibrationPattern(int mode)",
            "public static int getLockscreenMode()",
            "public static void setLockscreenMode(int mode)",
            "public static boolean isShowContentPreview()",
            "public static void setShowContentPreview(boolean enabled)",
            "public static int getChatScope()",
            "public static void setChatScope(int scope)",
            "public static boolean isIgnoreMutedChats()",
            "public static void setIgnoreMutedChats(boolean enabled)",
            "public static boolean isSuppressInActiveChat()",
            "public static void setSuppressInActiveChat(boolean enabled)",
            "public static boolean isIgnoreSelfActions()",
            "public static void setIgnoreSelfActions(boolean enabled)",
            "public static boolean isDefenderCriticalOnly()",
            "public static void setDefenderCriticalOnly(boolean enabled)",
            "public static boolean isGroupNotifications()",
            "public static void setGroupNotifications(boolean enabled)",
            "public static int getCooldownSeconds()",
            "public static void setCooldownSeconds(int seconds)",
            "public static boolean isQuietHoursEnabled()",
            "public static void setQuietHoursEnabled(boolean enabled)",
            "public static int getQuietStartHour()",
            "public static void setQuietStartHour(int hour)",
            "public static int getQuietEndHour()",
            "public static void setQuietEndHour(int hour)",
            "public static boolean isQuietSuppressCompletely()",
            "public static void setQuietSuppressCompletely(boolean suppress)",
            "public static boolean isInQuietHours(int hourOfDay, boolean enabled, int startHour, int endHour)",
            "public static final class Decision",
            "public static Decision evaluate(",
            "public static String formatSummary()",
            "public static void resetToDefaults()",
        ):
            self.assertIn(token, src, f"ColgramNotificationPrefs missing: {token}")

        init_body = _extract_method(src, "public static void init(Context context)")
        self.assertLess(init_body.index("loadAll(sp);"), init_body.index("prefs = sp;"))

    def test_02_notification_center_channels_privacy_and_pinned_dispatch(self):
        path = CORE / "ColgramNotificationCenter.java"
        self.assertTrue(path.is_file(), f"Missing {path}")
        raw = path.read_bytes()
        crlf = raw.count(b"\r\n")
        bare_lf = raw.count(b"\n") - crlf
        self.assertTrue(crlf == 0 or bare_lf == 0, "Mixed EOL in ColgramNotificationCenter.java")

        src = _read(path)
        for token in (
            '"colgram_smart_high"',
            '"colgram_smart_default"',
            '"colgram_smart_silent"',
            '"org.colgram.SMART_EVENTS"',
            "IMPORTANCE_HIGH",
            "IMPORTANCE_DEFAULT",
            "IMPORTANCE_LOW",
            "POST_NOTIFICATIONS",
            "VISIBILITY_PUBLIC",
            "VISIBILITY_PRIVATE",
            "VISIBILITY_SECRET",
            "setPublicVersion(",
            "org.telegram.ui.LaunchActivity",
            "public static void init(Context context)",
            "public static void setActiveDialogId(long dialogId)",
            "public static long getActiveDialogId()",
            "public static boolean areAndroidNotificationsEnabled(Context context)",
            "public static boolean hasPostNotificationsPermission(Context context)",
            "public static boolean openSystemNotificationSettings(Context context)",
            "public static void notifyDeletedMessage(",
            "public static void notifyEditedMessage(",
            "public static void notifyDefenderEvent(",
            "public static void notifyBypassEvent(",
            "public static void notifyColemailerEvent(",
            "public static void notifyStorageEvent(",
            "public static void notifyOtaEvent(",
            "public static boolean sendTestNotification(Context context)",
        ):
            self.assertIn(token, src, f"ColgramNotificationCenter missing: {token}")

    def test_03_bypass_notice_and_updater_preserve_locks_and_dispatch(self):
        bn = _read(CORE / "ColgramBypassNotice.java")
        self.assertIn("Локальный слой всегда включён", bn)
        self.assertIn("PendingIntent.getActivity", bn)
        self.assertIn("ColgramNotificationPrefs.isMasterEnabled()", bn)
        self.assertIn("ColgramNotificationPrefs.CAT_BYPASS", bn)
        self.assertIn('ColgramNotificationCenter.notifyBypassEvent("Обход сети Colgram", diagnosis, true)', bn)
        self.assertNotIn('"Включить обход"', bn)
        self.assertNotIn("Отключить —", bn)
        self.assertNotIn("b.addAction", bn)

        up = _read(CORE / "ColgramUpdater.java")
        for token in (
            "OTA_CHANNEL_ID",
            "NotificationChannel",
            "updateProgressNotification",
            "ColgramNotificationCenter.notifyOtaEvent(",
        ):
            self.assertIn(token, up, f"ColgramUpdater missing: {token}")
        self.assertNotIn("DownloadManager", up)

    def test_04_notifications_activity_template_contracts_and_crlf(self):
        path = TEMPLATES / "ColgramNotificationsActivity.java"
        self.assertTrue(path.is_file(), f"Missing {path}")
        raw = path.read_bytes()
        crlf = raw.count(b"\r\n")
        bare_lf = raw.count(b"\n") - crlf
        self.assertTrue(crlf == 0 or bare_lf == 0, "Mixed EOL in ColgramNotificationsActivity.java")
        if os.name == "nt":
            self.assertGreater(crlf, 0, "ColgramNotificationsActivity.java must use CRLF on Windows")
            self.assertEqual(0, bare_lf, "ColgramNotificationsActivity.java contains bare LF")

        src = _read(path)
        for token in (
            "package org.telegram.ui;",
            "public class ColgramNotificationsActivity extends BaseFragment",
            "public ColgramNotificationsActivity()",
            "POST_NOTIFICATIONS",
            "requestPermissions(",
            "onRequestPermissionsResultFragment(",
            "Уведомления от Colgram",
            "Категории событий",
            "Защитник: только критичные",
            "Стиль, звук и приватность",
            "Фильтры чатов и анти-спам",
            "Тихие часы",
            "Инструменты и Telegram",
            "Отправить тестовое уведомление",
            "Системные каналы Android",
            "new NotificationsSettingsActivity()",
            "new ColgramAntiSpamActivity()",
            "ColgramNotificationPrefs.resetToDefaults()",
            "ColgramUiKit.showChoiceSheet",
            "ColgramUiKit.showConfirmSheet",
            "BulletinFactory.of(this)",
            "ThemeDescription.ThemeDescriptionDelegate",
        ):
            self.assertIn(token, src, f"ColgramNotificationsActivity missing: {token}")

        for forbidden in ("Toast.makeText", "AlertDialog.Builder", "ColgramAi", "ColgramKoliti"):
            self.assertNotIn(forbidden, src, f"Forbidden token in ColgramNotificationsActivity: {forbidden}")

    def test_05_isolated_two_pass_idempotency_current_and_pristine_sources(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")

        rel_targets = [
            "TMessagesProj/src/main/java/org/telegram/ui/NotificationsSettingsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
        ]

        scenarios: list[tuple[str, dict[str, bytes]]] = []
        scenarios.append(
            ("current_tree", {rel: (TG_SRC / rel).read_bytes() for rel in rel_targets})
        )
        # Also test pristine HEAD directly so anchors work on fresh Telegram-Src checkouts
        try:
            pristine_map: dict[str, bytes] = {}
            for rel in rel_targets:
                pristine_map[rel] = subprocess.check_output(
                    ["git", "-C", str(TG_SRC), "show", f"HEAD:{rel}"]
                )
            scenarios.append(("pristine_head", pristine_map))
        except Exception:
            pass

        for label, file_map in scenarios:
            with self.subTest(scenario=label), tempfile.TemporaryDirectory() as tmp:
                repo = Path(tmp) / "Telegram-Src"
                copied: list[Path] = []
                for rel, data in file_map.items():
                    dst = repo / rel
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.write_bytes(data)
                    copied.append(dst)

                misses1: list[str] = []
                rewrites1: list[str] = []
                p1 = _make_eol_patcher(misses1, rewrites1)
                cg24_notifications_patches.apply(str(repo), p1, p1)
                self.assertEqual(misses1, [], f"{label} Pass 1 misses: {misses1}")

                nsa = _read(repo / rel_targets[0])
                self.assertIn("private int colgramNotificationsRow;", nsa)
                self.assertIn("colgramNotificationsRow = rowCount++;", nsa)
                self.assertIn("presentFragment(new ColgramNotificationsActivity());", nsa)
                self.assertIn('"Уведомления Colgram"', nsa)
                self.assertIn("org.colgram.core.ColgramNotificationPrefs.formatSummary()", nsa)

                al = _read(repo / rel_targets[1])
                self.assertIn("org.colgram.core.ColgramNotificationCenter.init(applicationContext);", al)

                ca = _read(repo / rel_targets[2])
                self.assertIn("org.colgram.core.ColgramNotificationCenter.setActiveDialogId(dialog_id);", ca)
                self.assertIn("org.colgram.core.ColgramNotificationCenter.getActiveDialogId() == dialog_id", ca)
                self.assertIn("org.colgram.core.ColgramNotificationCenter.setActiveDialogId(0L);", ca)

                la = _read(repo / rel_targets[3])
                self.assertIn('intent.getLongExtra("colgram_dialog_id", 0L)', la)
                self.assertIn('intent.removeExtra("colgram_dialog_id")', la)
                self.assertIn("org.telegram.messenger.DialogObject.isEncryptedDialog(colgramNotifDialogId)", la)
                self.assertIn("push_user_id = colgramNotifDialogId;", la)
                self.assertIn("push_chat_id = -colgramNotifDialogId;", la)

                hashes_p1 = {p: _sha256(p) for p in copied}
                mtimes_p1 = {p: p.stat().st_mtime_ns for p in copied}

                misses2: list[str] = []
                rewrites2: list[str] = []
                p2 = _make_eol_patcher(misses2, rewrites2)
                cg24_notifications_patches.apply(str(repo), p2, p2)
                self.assertEqual(misses2, [], f"{label} Pass 2 misses: {misses2}")
                self.assertEqual(rewrites2, [], f"{label} Pass 2 rewrites: {rewrites2}")
                for p in copied:
                    self.assertEqual(_sha256(p), hashes_p1[p], f"{label} Pass 2 mutated {p.name}")
                    self.assertEqual(p.stat().st_mtime_ns, mtimes_p1[p], f"{label} Pass 2 touched mtime on {p.name}")


if __name__ == "__main__":
    unittest.main()

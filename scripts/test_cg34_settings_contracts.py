#!/usr/bin/env python3
"""
CG34 Settings Deduplication, System-Wide VPN Zombie-Stop & Guides Hub Contract Tests.

Verifies:
1. ColgramSettingsActivity.java stays pure CRLF on Windows and passes fast Java syntax check.
2. Zero visual duplicates: `sandboxFilesRow = -1;`, distinct titles for `fakeChatListRow`
   ("Фейк-чаты (Песочница)") vs `fakeChatToggleRow` ("Показывать фейк-чат в меню чатов"),
   6 clean non-overlapping sections, and collapsible advanced drawers.
3. System-Wide VPN zombie-stop & honest status wiring (`isSystemDpiActiveOrStopping`,
   `forceStopSystemDpi`, `"stopping"` / zombie recovery inside `toggleSystemDpiFromSettings`).
4. ActionBar `?` Guides icon (`ID_ACTION_GUIDES`), top `guidesHubRow`, and spotlight tags
   matching `ColgramGuideSheet.GUIDE_PRIVACY`.
5. `cg34_settings_patches.apply(...)` 2-pass idempotency on isolated `SettingsActivity.java`.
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
SETTINGS_FILE = TEMPLATES_DIR / "ColgramSettingsActivity.java"
TG_SRC = REPO_ROOT / "Telegram-Src"

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import cg34_settings_patches


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class TestCg34SettingsContracts(unittest.TestCase):
    def test_01_crlf_purity_and_syntax(self):
        self.assertTrue(SETTINGS_FILE.is_file(), f"missing {SETTINGS_FILE}")
        raw = SETTINGS_FILE.read_bytes()
        crlf = raw.count(b"\r\n")
        lf_only = raw.count(b"\n") - crlf
        self.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL: crlf={crlf} lf_only={lf_only}")
        if os.name == "nt":
            self.assertGreater(crlf, 0, "ColgramSettingsActivity.java must remain pure CRLF on Windows")
            self.assertEqual(0, lf_only, "ColgramSettingsActivity.java must not contain bare LF")

        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS_DIR / "colgram-check.py"), "--syntax", str(SETTINGS_FILE)],
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, f"syntax failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_clean_6_sections_zero_duplicates_and_guides(self):
        src = SETTINGS_FILE.read_text(encoding="utf-8").replace("\r\n", "\n")
        for required in (
            "private static final int ID_ACTION_GUIDES = 101;",
            "private int guidesHubRow;",
            "private int chatUiHeaderRow;",
            "private int designStudioRow;",
            "private int privacyAdvancedToggleRow;",
            "private int networkAdvancedToggleRow;",
            "private int storageAdvancedToggleRow;",
            "private int toolsAdvancedToggleRow;",
            "sandboxFilesRow = -1;",
            "cloakingHeaderRow = -1;",
            "ghostHeaderRow = -1;",
            'headerCell.setText("Приватность, Невидимка и Анти-удаление");',
            'headerCell.setText("Чаты, Интерфейс и Уведомления");',
            'headerCell.setText("Сеть и обход блокировок");',
            'headerCell.setText("Память, Файлы и Батарея");',
            'headerCell.setText("Аккаунты и Резервные копии");',
            'headerCell.setText("Инструменты, Рассылки и Система");',
            '"Фейк-чаты (Песочница)"',
            '"Показывать фейк-чат в меню чатов"',
            '"Видео-гайды и пошаговое обучение"',
            "ColgramGuideSheet.showAllGuidesHub(getParentActivity(), this);",
            "ColgramGuideSheet.showAllGuidesHub(getParentActivity(), ColgramSettingsActivity.this);",
            'holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_ghost");',
            'holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_antidelete");',
            'holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_history");',
            'holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_reactions");',
        ):
            self.assertIn(required, src, f"missing CG34 Settings token: {required}")

        # Duplicate FakeChat title must be gone
        self.assertEqual(
            src.count('"Локальный фейк-чат (Песочница)"'),
            0,
            "duplicate title 'Локальный фейк-чат (Песочница)' must be replaced by distinct labels",
        )

    def test_03_system_dpi_zombie_stop_wiring(self):
        src = SETTINGS_FILE.read_text(encoding="utf-8").replace("\r\n", "\n")
        for required in (
            "ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx)",
            "ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)",
            "ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(heroCtx)",
            "ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(context)",
            "ColgramCallSocksTunnel.forceStopSystemDpi(app);",
            '"stopping".equals(st)',
        ):
            self.assertIn(required, src, f"missing CG34 SysVPN zombie-stop token: {required}")

    def test_04_root_settings_patch_2pass_idempotency(self):
        sa_src = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/SettingsActivity.java"
        with tempfile.TemporaryDirectory(prefix="cg34_settings_patch_") as tmp:
            ui_dir = pathlib.Path(tmp) / "TMessagesProj/src/main/java/org/telegram/ui"
            ui_dir.mkdir(parents=True, exist_ok=True)
            dst = ui_dir / "SettingsActivity.java"
            if sa_src.is_file():
                shutil.copy2(sa_src, dst)
            else:
                dst.write_text(
                    'package org.telegram.ui;\n'
                    'public class SettingsActivity {\n'
                    '    void fillItems() {\n'
                    '        items.add(SettingCell.Factory.of(101, 0xFFFF3344, 0xFFCC1122, R.drawable.msg_settings, "Настройки Colgram", "Анонимность, защита от удаления, обход блокировок"));\n'
                    '        items.add(SettingCell.Factory.of(107, 0xFF00C853, 0xFF1B5E20, R.drawable.msg_secret, "Бот-защитник Telegram", "Ищет и закрывает все дыры и утечки автоматом"));\n'
                    '        items.add(SettingCell.Factory.of(102, 0xFF9C27B0, 0xFF673AB7, R.drawable.msg_customize, "Плагины и Маркетплейс", "Каталог расширений exteraGram, Python скрипты"));\n'
                    '        items.add(SettingCell.Factory.of(103, 0xFF00BCD4, 0xFF009688, R.drawable.msg_send, "Временная почта (Temp Mail)", "Быстрая анонимная регистрация без спама"));\n'
                    '        items.add(SettingCell.Factory.of(104, 0xFF4CAF50, 0xFF2E7D32, R.drawable.msg_download, "Версии Telegram и обновления", "Переключение каналов и загрузка APK"));\n'
                    '        items.add(SettingCell.Factory.of(105, 0xFFFF5722, 0xFFD84315, R.drawable.msg_policy, "Антиспам и Colemailer", "Защита от спам-пингов, рассылки, фильтры"));\n'
                    '    }\n'
                    '    void onClick(int id) {\n'
                    '        switch (id) {\n'
                    '            case 110:\n'
                    '                presentSettingFragment(new ColgramPremiumActivity());\n'
                    '                break;\n'
                    '        }\n'
                    '    }\n'
                    '}\n',
                    encoding="utf-8",
                )

            # Pass 1
            cg34_settings_patches.apply(tmp)
            text1 = dst.read_text(encoding="utf-8")
            sha1 = _sha256(dst)
            self.assertIn("// cg34-settings-hub-dedup-v1", text1)
            self.assertIn("SettingCell.Factory.of(111,", text1)
            self.assertIn("ColgramGuideSheet.showAllGuidesHub(getParentActivity(), this);", text1)
            for dup_id in ("Factory.of(107,", "Factory.of(102,", "Factory.of(103,", "Factory.of(104,", "Factory.of(105,"):
                self.assertNotIn(dup_id, text1, f"duplicated root row {dup_id} should be removed")

            # Pass 2: strictly 0 rewrites
            changed2 = cg34_settings_patches.apply(tmp)
            self.assertFalse(changed2, "Pass 2 must not rewrite SettingsActivity.java")
            self.assertEqual(sha1, _sha256(dst), "Pass 2 SHA-256 mismatch")

            # EOL purity check
            raw = dst.read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            self.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL after patching: crlf={crlf} lf_only={lf_only}")


if __name__ == "__main__":
    unittest.main(verbosity=2)

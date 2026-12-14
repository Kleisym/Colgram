# -*- coding: utf-8 -*-
"""CG34 Root Settings Hub Deduplication & Guides Entry Patch Helper.

Exports `apply(repo_path, eol_patch_fn=None)`:
1. SettingsActivity.java (`fillItems`):
   - Deduplicates root Telegram Settings by removing the 5 sub-tool shortcuts
     (107 Defender, 102 Plugins, 103 Temp Mail, 104 Versions, 105 AntiSpam)
     that already live cleanly inside `ColgramSettingsActivity` Section 6.
   - Keeps the top-level Colgram hubs (108 Koliti AI when enabled, 109 Design Studio,
     110 Colgram Premium+, 101 Colgram Settings) and adds 111 "Видео-гайды и обучение"
     for 1-tap access to animated interactive walkthroughs.
2. SettingsActivity.java (`onClick`):
   - Wires `case 111:` to `ColgramGuideSheet.showAllGuidesHub(getParentActivity(), this);`.

Strictly 2-pass idempotent and EOL-preserving.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_anchor(
    path: str,
    anchor: str,
    replacement: str,
    label: str,
    marker: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    old_norm = anchor.replace("\r\n", "\n")
    new_norm = replacement.replace("\r\n", "\n")
    if marker in norm or new_norm in norm:
        return False
    if old_norm not in norm:
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, old_norm, new_norm, label))
        raise RuntimeError(f"cg34_settings_patches: missing anchor for {label} in {path}")
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, old_norm, new_norm, label))
    return _write_if_changed(path, norm, norm.replace(old_norm, new_norm, 1), eol)


def _patch_settings_activity(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "SettingsActivity.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    old_block = (
        '        items.add(SettingCell.Factory.of(101, 0xFFFF3344, 0xFFCC1122, R.drawable.msg_settings, "Настройки Colgram", "Анонимность, защита от удаления, обход блокировок"));\n'
        '        items.add(SettingCell.Factory.of(107, 0xFF00C853, 0xFF1B5E20, R.drawable.msg_secret, "Бот-защитник Telegram", "Ищет и закрывает все дыры и утечки автоматом"));\n'
        '        items.add(SettingCell.Factory.of(102, 0xFF9C27B0, 0xFF673AB7, R.drawable.msg_customize, "Плагины и Маркетплейс", "Каталог расширений exteraGram, Python скрипты"));\n'
        '        items.add(SettingCell.Factory.of(103, 0xFF00BCD4, 0xFF009688, R.drawable.msg_send, "Временная почта (Temp Mail)", "Быстрая анонимная регистрация без спама"));\n'
        '        items.add(SettingCell.Factory.of(104, 0xFF4CAF50, 0xFF2E7D32, R.drawable.msg_download, "Версии Telegram и обновления", "Переключение каналов и загрузка APK"));\n'
        '        items.add(SettingCell.Factory.of(105, 0xFFFF5722, 0xFFD84315, R.drawable.msg_policy, "Антиспам и Colemailer", "Защита от спам-пингов, рассылки, фильтры"));'
    )
    new_block = (
        '        // cg34-settings-hub-dedup-v1\n'
        '        items.add(SettingCell.Factory.of(101, 0xFFFF3344, 0xFFCC1122, R.drawable.msg_settings, "Настройки Colgram", "Приватность, анти-удаление, обход, рассылки, плагины и защита"));\n'
        '        items.add(SettingCell.Factory.of(111, 0xFF0284C7, 0xFF0369A1, R.drawable.msg_info, "Видео-гайды и обучение", "Интерактивные инструкции: рассылки, обход, фейк-чаты и приватность"));'
    )
    if _patch_anchor(
        path,
        old_block,
        new_block,
        "CG34 SettingsActivity deduplicate Colgram hub rows + add Guides",
        "// cg34-settings-hub-dedup-v1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed = True

    old_click = (
        "            case 110:\n"
        "                presentSettingFragment(new ColgramPremiumActivity());\n"
        "                break;"
    )
    new_click = (
        "            case 110:\n"
        "                presentSettingFragment(new ColgramPremiumActivity());\n"
        "                break;\n"
        "            case 111:\n"
        "                // cg34-settings-guides-click-v1\n"
        "                ColgramGuideSheet.showAllGuidesHub(getParentActivity(), this);\n"
        "                break;"
    )
    if _patch_anchor(
        path,
        old_click,
        new_click,
        "CG34 SettingsActivity click handler for Guides Hub (111)",
        "// cg34-settings-guides-click-v1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed = True

    return changed


def apply_cg34_settings_patches(repo_path: str, eol_patch_fn=None) -> bool:
    changed = _patch_settings_activity(repo_path, eol_patch_fn=eol_patch_fn)
    from cg36_warp_ui_patches import apply as apply_cg36_warp_ui_patches
    changed |= apply_cg36_warp_ui_patches(repo_path, eol_patch_fn=eol_patch_fn)
    from cg37_mailer_ux_patches import apply as apply_cg37_mailer_ux_patches
    changed |= apply_cg37_mailer_ux_patches(repo_path, eol_patch_fn=eol_patch_fn)
    return changed


apply = apply_cg34_settings_patches

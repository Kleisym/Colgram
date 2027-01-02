# -*- coding: utf-8 -*-
"""CG35 Green Message Selection Circle Fix & Theme Selection-Accent Patch Helper.

Eliminates Telegram's legacy green message-selection checkmark circle (`0xff5ec245`)
across ALL themes (Day, Night, Dark Blue, Arctic, Blue Bubbles, Cyber, Custom Accent,
Custom Surface, and per-chat ThemeDelegate themes):

1. ThemeColors.java:
   - Replaces `defaultColors[key_checkbox] = 0xff5ec245;` (legacy green, hue ~108 deg)
     with `TELEGRAM_COLOR` (`0xFF229AF0`, blue hue ~205 deg) matching every other
     modern Telegram checkbox key (`key_dialogRoundCheckBox`, `key_checkboxSquareBackground`,
     `key_chat_attachCheckBoxBackground`) so default themes render clean Telegram blue AND
     Telegram's `fillAccentColors` / `changeColorAccent` (which filters by `diffH <= 30 deg`)
     automatically recolors `key_checkbox` to match ANY user-chosen Telegram accent color.
2. Theme.java (`colgramCyberOverride`):
   - Moves `key_checkbox` (the circle fill) into the `COLGRAM_CYBER_ACCENT` block and
     moves `key_checkboxCheck` (the checkmark icon inside the circle) into the crisp
     `0xffffffff` block (fixing Cyber's broken red-checkmark-on-green-circle bug).
3. Theme.java (`colgramGuardImpl`):
   - Adds `colgramResolveSelectionCircle(...)` + guards `key_checkbox` and `key_checkboxCheck`
     BEFORE the Smart Color Contrast gate so legacy green values (including from imported
     third-party `.attheme` files) are ALWAYS mapped to the active theme accent (or the
     user's chosen `ColgramDesignConfig.getSelectionCircleMode()`) with >= 4.5:1 checkmark
     contrast on both light and dark themes.
4. Theme.java (`colgramEnforceSmartContrast`):
   - Resolves `key_checkbox` and `key_checkboxCheck` inside `SparseIntArray colors` BEFORE
     the early Smart Contrast return so per-chat `ThemeDelegate` providers (where
     `colgramReturnsGuardedColor()` is true) also render crisp theme-accent selection
     circles instead of legacy green.

Strictly 2-pass idempotent and EOL-preserving.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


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


def _patch_variants(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_replacement_present(norm, new_norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, label))
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(path, anchors[0].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg35_ui_theme_patches: missing anchor for {label} in {path}")


def _patch_theme_colors(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ActionBar",
        "ThemeColors.java",
    )
    if not os.path.isfile(path):
        return False
    return _patch_variants(
        path,
        [
            "        defaultColors[key_checkbox] = 0xff5ec245;",
        ],
        "        // COLGRAM_CG35_CHECKBOX_ACCENT = 1\n"
        "        defaultColors[key_checkbox] = TELEGRAM_COLOR;",
        "ThemeColors.java replace legacy green key_checkbox default with TELEGRAM_COLOR (CG35)",
        marker="COLGRAM_CG35_CHECKBOX_ACCENT = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_theme(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ActionBar",
        "Theme.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Cyber theme override: key_checkbox -> COLGRAM_CYBER_ACCENT, key_checkboxCheck -> 0xffffffff
    changed |= _patch_variants(
        path,
        [
            (
                "        // Accents\n"
                "        if (key == key_windowBackgroundWhiteInputFieldActivated\n"
                "                || key == key_dialogInputFieldActivated\n"
                "                || key == key_chats_actionBackground\n"
                "                || key == key_dialogFloatingButton\n"
                "                || key == key_chat_messagePanelSend\n"
                "                || key == key_switchTrackChecked\n"
                "                || key == key_checkboxCheck\n"
                "                || key == key_featuredStickers_addButton\n"
                "                || key == key_featuredStickers_addButton2) {\n"
                "            return COLGRAM_CYBER_ACCENT;\n"
                "        }\n"
                "        if (key == key_featuredStickers_addButtonPressed\n"
                "                || key == key_chats_actionPressedBackground) {\n"
                "            return COLGRAM_CYBER_ACCENT_DARK;\n"
                "        }\n"
                "        if (key == key_featuredStickers_buttonText\n"
                "                || key == key_chats_actionIcon\n"
                "                || key == key_dialogFloatingIcon\n"
                "                || key == key_chats_unreadCounterText) {\n"
                "            return 0xffffffff;\n"
                "        }"
            ),
            (
                "        // Accents\n"
                "        if (key == key_windowBackgroundWhiteInputFieldActivated\n"
                "                || key == key_dialogInputFieldActivated\n"
                "                || key == key_chats_actionBackground\n"
                "                || key == key_chats_actionPressedBackground\n"
                "                || key == key_dialogFloatingButton\n"
                "                || key == key_chat_messagePanelSend\n"
                "                || key == key_switchTrackChecked\n"
                "                || key == key_checkboxCheck\n"
                "                || key == key_featuredStickers_addButton\n"
                "                || key == key_featuredStickers_addButton2) {\n"
                "            return COLGRAM_CYBER_ACCENT;\n"
                "        }\n"
                "        if (key == key_featuredStickers_addButtonPressed) {\n"
                "            return COLGRAM_CYBER_ACCENT_DARK;\n"
                "        }\n"
                "        if (key == key_featuredStickers_buttonText\n"
                "                || key == key_chats_actionIcon\n"
                "                || key == key_dialogFloatingIcon\n"
                "                || key == key_chats_unreadCounterText) {\n"
                "            return 0xffffffff;\n"
                "        }"
            ),
        ],
        (
            "        // Accents (COLGRAM_CG35_CYBER_CHECKBOX = 1)\n"
            "        if (key == key_windowBackgroundWhiteInputFieldActivated\n"
            "                || key == key_dialogInputFieldActivated\n"
            "                || key == key_chats_actionBackground\n"
            "                || key == key_dialogFloatingButton\n"
            "                || key == key_chat_messagePanelSend\n"
            "                || key == key_switchTrackChecked\n"
            "                || key == key_checkbox\n"
            "                || key == key_featuredStickers_addButton\n"
            "                || key == key_featuredStickers_addButton2) {\n"
            "            return COLGRAM_CYBER_ACCENT;\n"
            "        }\n"
            "        if (key == key_featuredStickers_addButtonPressed\n"
            "                || key == key_chats_actionPressedBackground) {\n"
            "            return COLGRAM_CYBER_ACCENT_DARK;\n"
            "        }\n"
            "        if (key == key_featuredStickers_buttonText\n"
            "                || key == key_chats_actionIcon\n"
            "                || key == key_dialogFloatingIcon\n"
            "                || key == key_chats_unreadCounterText\n"
            "                || key == key_checkboxCheck) {\n"
            "            return 0xffffffff;\n"
            "        }"
        ),
        "Theme.colgramCyberOverride fix key_checkbox fill accent and key_checkboxCheck white ink (CG35)",
        marker="COLGRAM_CG35_CYBER_CHECKBOX = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. colgramGuardImpl: dedicated selection circle & checkmark resolver (runs regardless of SmartContrast)
    changed |= _patch_variants(
        path,
        [
            (
                "        if (customSurface != 0) {\n"
                "            int surfOv = colgramCustomSurfaceOverride(key, customSurface);\n"
                "            if (surfOv != 0) {\n"
                "                color = surfOv;\n"
                "            }\n"
                "        }\n"
                "        boolean colgramSmartContrast = org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() || colgramCyber;"
            ),
        ],
        (
            "        if (customSurface != 0) {\n"
            "            int surfOv = colgramCustomSurfaceOverride(key, customSurface);\n"
            "            if (surfOv != 0) {\n"
            "                color = surfOv;\n"
            "            }\n"
            "        }\n"
            "        // COLGRAM_CG35_CHECKBOX_GUARD = 1\n"
            "        if (key == key_checkbox) {\n"
            "            return colgramResolveSelectionCircle(color, colgramCyber, colgramDarkSurface, customAccent, provider);\n"
            "        }\n"
            "        if (key == key_checkboxCheck) {\n"
            "            int rawCircle = colgramEffectiveColor(key_checkbox, colgramCyber, provider);\n"
            "            int circleFill = colgramResolveSelectionCircle(rawCircle, colgramCyber, colgramDarkSurface, customAccent, provider);\n"
            "            return org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(color, circleFill);\n"
            "        }\n"
            "        boolean colgramSmartContrast = org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() || colgramCyber;"
        ),
        "Theme.colgramGuardImpl guard key_checkbox & key_checkboxCheck against legacy green (CG35)",
        marker="COLGRAM_CG35_CHECKBOX_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. Helper method colgramResolveSelectionCircle + colgramEnforceSmartContrast per-chat ThemeDelegate fix
    changed |= _patch_variants(
        path,
        [
            (
                "    public static void colgramEnforceSmartContrast(SparseIntArray colors, boolean isDark) {\n"
                "        if (colors == null) return;\n"
                "        int customSurface = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
                "        boolean cyber = org.colgram.core.ColgramConfig.isCyberThemeEnabled()\n"
                "                && (customSurface == 0 || org.colgram.core.ColgramThemePolicy.isDarkColor(customSurface));\n"
                "        if (!org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() && !cyber) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "    // COLGRAM_CG35_SELECTION_HELPER = 1\n"
            "    private static int colgramResolveSelectionCircle(\n"
            "            int rawColor, boolean colgramCyber, boolean colgramDarkSurface,\n"
            "            int customAccent, ResourcesProvider provider) {\n"
            "        int themeAcc = colgramEffectiveColor(key_featuredStickers_addButton, colgramCyber, provider);\n"
            "        if (themeAcc == 0 || org.colgram.core.ColgramThemePolicy.isLegacyGreenCheckbox(themeAcc)) {\n"
            "            themeAcc = colgramEffectiveColor(key_radioBackgroundChecked, colgramCyber, provider);\n"
            "        }\n"
            "        if (themeAcc == 0 || org.colgram.core.ColgramThemePolicy.isLegacyGreenCheckbox(themeAcc)) {\n"
            "            themeAcc = colgramEffectiveColor(key_dialogRoundCheckBox, colgramCyber, provider);\n"
            "        }\n"
            "        int resolved = org.colgram.core.ColgramThemePolicy.resolveSelectionCheckboxColor(\n"
            "                rawColor, themeAcc, customAccent,\n"
            "                org.colgram.core.ColgramDesignConfig.getSelectionCircleMode(),\n"
            "                colgramCyber, colgramDarkSurface);\n"
            "        int winBg = colgramEffectiveColor(key_windowBackgroundWhite, colgramCyber, provider);\n"
            "        return org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
            "                resolved, winBg, 0xff52a8ff, 0xff229af0, 2.6);\n"
            "    }\n"
            "\n"
            "    public static void colgramEnforceSmartContrast(SparseIntArray colors, boolean isDark) {\n"
            "        if (colors == null) return;\n"
            "        int customSurface = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
            "        boolean cyber = org.colgram.core.ColgramConfig.isCyberThemeEnabled()\n"
            "                && (customSurface == 0 || org.colgram.core.ColgramThemePolicy.isDarkColor(customSurface));\n"
            "        int selWinBg = colgramMapSurfaceColor(colors, key_windowBackgroundWhite, customSurface);\n"
            "        boolean selDark = customSurface != 0\n"
            "                ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurface)\n"
            "                : (isDark || cyber || org.colgram.core.ColgramThemePolicy.isDarkColor(selWinBg));\n"
            "        int selCustomAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();\n"
            "        int selThemeAcc = colgramMapColor(colors, key_featuredStickers_addButton);\n"
            "        if (selThemeAcc == 0 || org.colgram.core.ColgramThemePolicy.isLegacyGreenCheckbox(selThemeAcc)) {\n"
            "            selThemeAcc = colgramMapColor(colors, key_radioBackgroundChecked);\n"
            "        }\n"
            "        int selCircle = org.colgram.core.ColgramThemePolicy.resolveSelectionCheckboxColor(\n"
            "                colgramMapColor(colors, key_checkbox), selThemeAcc, selCustomAccent,\n"
            "                org.colgram.core.ColgramDesignConfig.getSelectionCircleMode(),\n"
            "                cyber, selDark);\n"
            "        selCircle = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
            "                selCircle, selWinBg, 0xff52a8ff, 0xff229af0, 2.6);\n"
            "        colors.put(key_checkbox, selCircle);\n"
            "        colors.put(key_checkboxCheck, org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(\n"
            "                colgramMapColor(colors, key_checkboxCheck), selCircle));\n"
            "        if (!org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() && !cyber) {\n"
            "            return;\n"
            "        }"
        ),
        "Theme.colgramEnforceSmartContrast resolve key_checkbox & key_checkboxCheck for chat ThemeDelegates (CG35)",
        marker="COLGRAM_CG35_SELECTION_HELPER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_chat_activity_clear_deleted(repo_path: str, eol_patch_fn=None) -> bool:
    """Add one-tap 'Очистить удалённые' bulk cleanup item in ChatActivity 3-dot overflow menu (CG35)."""
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ChatActivity.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Declare menu item id + field next to colgramAllowDeleteItem
    changed |= _patch_variants(
        path,
        [
            (
                "    private final static int colgram_toggle_allow_delete = 199;\n"
                "    private ActionBarMenuItem.Item colgramAllowDeleteItem;"
            ),
        ],
        (
            "    private final static int colgram_toggle_allow_delete = 199;\n"
            "    private ActionBarMenuItem.Item colgramAllowDeleteItem;\n"
            "    // COLGRAM_CG35_CLEAR_DELETED_FIELD = 1\n"
            "    private final static int colgram_clear_deleted_messages = 200;\n"
            "    private ActionBarMenuItem.Item colgramClearDeletedItem;"
        ),
        "ChatActivity declare colgram_clear_deleted_messages menu id & item field (CG35)",
        marker="COLGRAM_CG35_CLEAR_DELETED_FIELD = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Handle click in ActionBar menu item switch
    changed |= _patch_variants(
        path,
        [
            (
                "                } else if (id == colgram_toggle_allow_delete) {\n"
                "                    colgramToggleAllowDeleteForCurrentChat();"
            ),
        ],
        (
            "                } else if (id == colgram_toggle_allow_delete) {\n"
            "                    colgramToggleAllowDeleteForCurrentChat();\n"
            "                } else if (id == colgram_clear_deleted_messages) {\n"
            "                    // COLGRAM_CG35_CLEAR_DELETED_CLICK = 1\n"
            "                    colgramPromptClearSavedDeletedMessages();"
        ),
        "ChatActivity.onItemClick handle colgram_clear_deleted_messages (CG35)",
        marker="COLGRAM_CG35_CLEAR_DELETED_CLICK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. Refresh visibility on submenu open
    changed |= _patch_variants(
        path,
        [
            (
                "                    // colgram-cg34-allow-delete-submenu-refresh\n"
                "                    colgramUpdateAllowDeleteHeaderItem();"
            ),
        ],
        (
            "                    // colgram-cg34-allow-delete-submenu-refresh\n"
            "                    colgramUpdateAllowDeleteHeaderItem();\n"
            "                    // COLGRAM_CG35_CLEAR_DELETED_REFRESH = 1\n"
            "                    colgramUpdateClearDeletedHeaderItem();"
        ),
        "ChatActivity.onShowSubMenu refresh colgramClearDeletedItem (CG35)",
        marker="COLGRAM_CG35_CLEAR_DELETED_REFRESH = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. Lazily add item to 3-dot headerItem next to colgramAllowDeleteItem
    changed |= _patch_variants(
        path,
        [
            (
                "            colgramAllowDeleteItem = headerItem.lazilyAddSubItem(\n"
                "                    colgram_toggle_allow_delete,\n"
                "                    R.drawable.msg_delete,\n"
                "                    colgramGetAllowDeleteMenuTitle());\n"
                "            colgramUpdateAllowDeleteHeaderItem();"
            ),
        ],
        (
            "            colgramAllowDeleteItem = headerItem.lazilyAddSubItem(\n"
            "                    colgram_toggle_allow_delete,\n"
            "                    R.drawable.msg_delete,\n"
            "                    colgramGetAllowDeleteMenuTitle());\n"
            "            colgramUpdateAllowDeleteHeaderItem();\n"
            "            // COLGRAM_CG35_CLEAR_DELETED_ITEM = 1\n"
            "            colgramClearDeletedItem = headerItem.lazilyAddSubItem(\n"
            "                    colgram_clear_deleted_messages,\n"
            "                    R.drawable.msg_delete,\n"
            "                    \"Очистить удалённые\");\n"
            "            colgramUpdateClearDeletedHeaderItem();"
        ),
        "ChatActivity.createView add colgramClearDeletedItem to 3-dot headerItem (CG35)",
        marker="COLGRAM_CG35_CLEAR_DELETED_ITEM = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 5. Helper methods: visibility check, confirmation dialog, isolated bulk SQLite + anti-delete + live UI cleanup
    changed |= _patch_variants(
        path,
        [
            (
                "    private void colgramPurgeLiveSponsoredMessages() {"
            ),
        ],
        (
            "    // COLGRAM_CG35_CLEAR_DELETED_HELPERS = 1\n"
            "    private boolean colgramCanShowClearDeletedItem() {\n"
            "        return dialog_id != 0L\n"
            "                && currentEncryptedChat == null\n"
            "                && (chatMode == 0 || chatMode == MODE_SUGGESTIONS);\n"
            "    }\n"
            "\n"
            "    private void colgramUpdateClearDeletedHeaderItem() {\n"
            "        if (colgramClearDeletedItem == null) {\n"
            "            return;\n"
            "        }\n"
            "        boolean visible = colgramCanShowClearDeletedItem();\n"
            "        colgramClearDeletedItem.setVisibility(visible ? View.VISIBLE : View.GONE);\n"
            "        if (visible) {\n"
            "            colgramClearDeletedItem.setText(\"Очистить удалённые\");\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private void colgramPromptClearSavedDeletedMessages() {\n"
            "        if (!colgramCanShowClearDeletedItem() || getParentActivity() == null) {\n"
            "            return;\n"
            "        }\n"
            "        final long activeDialogId = dialog_id;\n"
            "        final long activeChannelId = (currentChat != null && ChatObject.isChannel(currentChat)) ? currentChat.id : 0L;\n"
            "        final java.util.ArrayList<Integer> savedIds =\n"
            "                org.colgram.core.ColgramHookHandler.collectSavedDeletedMessageIdsForCleanup(\n"
            "                        currentAccount, activeDialogId, activeChannelId);\n"
            "        if (savedIds == null || savedIds.isEmpty()) {\n"
            "            ColgramUiKit.showNotice(\n"
            "                    ChatActivity.this,\n"
            "                    R.drawable.msg_delete,\n"
            "                    \"В этом чате нет сохранённых удалённых сообщений\",\n"
            "                    false);\n"
            "            return;\n"
            "        }\n"
            "        final int count = savedIds.size();\n"
            "        final boolean isChannel = currentChat != null && ChatObject.isChannelAndNotMegaGroup(currentChat);\n"
            "        final String countLabel = org.colgram.core.ColgramHookHandler.formatDeletedCleanupCountRu(count);\n"
            "        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), themeDelegate);\n"
            "        builder.setTitle(\"Очистить удалённые?\");\n"
            "        builder.setMessage(\"Удалить \" + countLabel + \" в этом \" + (isChannel ? \"канале\" : \"чате\")\n"
            "                + \"? Реальные сообщения и другие чаты не будут затронуты.\");\n"
            "        builder.setNegativeButton(\"Отмена\", null);\n"
            "        builder.setPositiveButton(\"Очистить\", (dlg, which) -> {\n"
            "            colgramExecuteClearSavedDeletedMessages(activeDialogId, activeChannelId, savedIds);\n"
            "        });\n"
            "        AlertDialog alert = builder.create();\n"
            "        showDialog(alert);\n"
            "        TextView positiveBtn = (TextView) alert.getButton(DialogInterface.BUTTON_POSITIVE);\n"
            "        if (positiveBtn != null) {\n"
            "            positiveBtn.setTextColor(getThemedColor(Theme.key_text_RedBold));\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private void colgramExecuteClearSavedDeletedMessages(\n"
            "            final long targetDialogId,\n"
            "            final long targetChannelId,\n"
            "            final java.util.ArrayList<Integer> idsToPurge) {\n"
            "        if (idsToPurge == null || idsToPurge.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        // Mark matching in-memory MessageObjects deleted so processDeletedMessages removes every row live.\n"
            "        if (messagesDict != null && messagesDict.length > 0 && messagesDict[0] != null) {\n"
            "            for (int i = 0; i < idsToPurge.size(); i++) {\n"
            "                Integer mid = idsToPurge.get(i);\n"
            "                if (mid == null) continue;\n"
            "                MessageObject mo = messagesDict[0].get(mid);\n"
            "                if (mo != null) mo.deleted = true;\n"
            "                if (filteredMessagesDict != null) {\n"
            "                    MessageObject fmo = filteredMessagesDict.get(mid);\n"
            "                    if (fmo != null) fmo.deleted = true;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        int purgedCount = org.colgram.core.ColgramHookHandler.purgeSavedDeletedMessagesBatch(\n"
            "                currentAccount, targetDialogId, targetChannelId, idsToPurge);\n"
            "        if (purgedCount <= 0) {\n"
            "            return;\n"
            "        }\n"
            "        try {\n"
            "            Context unpinCtx = getParentActivity() != null ? getParentActivity().getApplicationContext() : getContext();\n"
            "            if (unpinCtx != null) {\n"
            "                org.colgram.core.ColgramInfiniteStorage.unpinAntiDeleteDialog(unpinCtx, targetDialogId);\n"
            "                if (targetChannelId > 0L && -targetChannelId != targetDialogId) {\n"
            "                    org.colgram.core.ColgramInfiniteStorage.unpinAntiDeleteDialog(unpinCtx, -targetChannelId);\n"
            "                }\n"
            "                if (targetChannelId > 0L && targetChannelId != targetDialogId) {\n"
            "                    org.colgram.core.ColgramInfiniteStorage.unpinAntiDeleteDialog(unpinCtx, targetChannelId);\n"
            "                }\n"
            "            }\n"
            "        } catch (Throwable ignored) {}\n"
            "        if (targetChannelId != 0L) {\n"
            "            getMessagesController().markDialogMessageAsDeleted(targetDialogId, idsToPurge);\n"
            "        }\n"
            "        int activeTopicId = isTopic ? (int) getTopicId() : 0;\n"
            "        getMessagesStorage().markMessagesAsDeletedLocal(targetDialogId, idsToPurge, true, true, 0, activeTopicId);\n"
            "        getMessagesStorage().updateDialogsWithDeletedMessages(targetDialogId, targetChannelId, idsToPurge, null);\n"
            "        getNotificationCenter().postNotificationName(\n"
            "                NotificationCenter.messagesDeleted, idsToPurge, targetChannelId, false, false, false, 0);\n"
            "        ColgramUiKit.showNotice(\n"
            "                ChatActivity.this,\n"
            "                R.drawable.msg_delete,\n"
            "                \"Очищено \" + org.colgram.core.ColgramHookHandler.formatDeletedCleanupCountRu(purgedCount),\n"
            "                false);\n"
            "    }\n"
            "\n"
            "    private void colgramPurgeLiveSponsoredMessages() {"
        ),
        "ChatActivity add bulk 'Очистить удалённые' confirmation & isolated purge helpers (CG35)",
        marker="COLGRAM_CG35_CLEAR_DELETED_HELPERS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_bot_button_and_keyboard_cg54(repo_path: str, eol_patch_fn=None) -> bool:
    import cg39_theme_bot_patches
    pv = cg39_theme_bot_patches._patch_variants
    changed = False
    bot_btn = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Cells",
        "BotButton.java",
    )
    if os.path.isfile(bot_btn):
        _bb_src, _ = _read_norm(bot_btn)
        _bb_has_135_fill = "serviceFill.getPaint(ServiceType.ACTION, 1f)" in _bb_src
        changed |= pv(
            bot_btn,
            [
                (
                    "        path.rewind();\n"
                    "        path.addRoundRect(rect, radii, Path.Direction.CW);\n"
                    "        canvas.drawPath(path, serviceFill.getPaint(ServiceType.ACTION, 1f));\n"
                    "\n"
                    "        final BotInlineKeyboard.BackgroundColor bgColor =\n"
                    "            buttonImpl != null ? buttonImpl.getColor() :\n"
                    "            BotInlineKeyboard.BackgroundColor.NONE;\n"
                    "\n"
                    "        final boolean colgramIsDark = resourcesProvider != null ? resourcesProvider.isDark() : Theme.isCurrentThemeDark();\n"
                    "        int colgramEffectiveBg = Theme.getColor(Theme.key_chat_serviceBackground, resourcesProvider);\n"
                    "        if ((colgramEffectiveBg >>> 24) < 0x40) {\n"
                    "            colgramEffectiveBg = colgramIsDark ? 0xFF1A1E26 : 0xFF334155;\n"
                    "        }\n"
                    "        if (bgColor != BotInlineKeyboard.BackgroundColor.NONE) {\n"
                    "            int styledFill = colgramEffectiveBg;\n"
                    "            switch (bgColor) {\n"
                    "                case DANGER:\n"
                    "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_danger, resourcesProvider);\n"
                    "                    paint.setColor(Theme.multAlpha(styledFill, 0.82f));\n"
                    "                    break;\n"
                    "                case SUCCESS:\n"
                    "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_success, resourcesProvider);\n"
                    "                    paint.setColor(Theme.multAlpha(styledFill, 0.82f));\n"
                    "                    break;\n"
                    "                case PRIMARY:\n"
                    "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_primary, resourcesProvider);\n"
                    "                    paint.setColor(Theme.multAlpha(styledFill, 0.82f));\n"
                    "                    break;\n"
                    "            }\n"
                    "            colgramEffectiveBg = styledFill;\n"
                    "            canvas.drawPath(path, paint);\n"
                    "        }"
                )
            ] if _bb_has_135_fill else [
                (
                    "        path.rewind();\n"
                    "        path.addRoundRect(rect, radii, Path.Direction.CW);\n"
                    "        canvas.drawPath(path, Theme.getThemePaint(Theme.key_paint_chatActionBackground, resourcesProvider));\n"
                    "\n"
                    "        final BotInlineKeyboard.BackgroundColor bgColor =\n"
                    "            buttonImpl != null ? buttonImpl.getColor() :\n"
                    "            BotInlineKeyboard.BackgroundColor.NONE;\n"
                    "\n"
                    "        final boolean colgramIsDark = resourcesProvider != null ? resourcesProvider.isDark() : Theme.isCurrentThemeDark();\n"
                    "        int colgramEffectiveBg = Theme.getColor(Theme.key_chat_serviceBackground, resourcesProvider);\n"
                    "        if ((colgramEffectiveBg >>> 24) < 0x40) {\n"
                    "            colgramEffectiveBg = colgramIsDark ? 0xFF1A1E26 : 0xFF334155;\n"
                    "        }\n"
                    "        if (bgColor != BotInlineKeyboard.BackgroundColor.NONE) {\n"
                    "            int styledFill = colgramEffectiveBg;\n"
                    "            switch (bgColor) {\n"
                    "                case DANGER:\n"
                    "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_danger, resourcesProvider);\n"
                    "                    paint.setColor(Theme.multAlpha(styledFill, 0.82f));\n"
                    "                    break;\n"
                    "                case SUCCESS:\n"
                    "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_success, resourcesProvider);\n"
                    "                    paint.setColor(Theme.multAlpha(styledFill, 0.82f));\n"
                    "                    break;\n"
                    "                case PRIMARY:\n"
                    "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_primary, resourcesProvider);\n"
                    "                    paint.setColor(Theme.multAlpha(styledFill, 0.82f));\n"
                    "                    break;\n"
                    "            }\n"
                    "            colgramEffectiveBg = styledFill;\n"
                    "            canvas.drawPath(path, paint);\n"
                    "        }\n"
                    "        final boolean hasGradientService = resourcesProvider != null ? resourcesProvider.hasGradientService() : Theme.hasGradientService();\n"
                    "        if (hasGradientService && (bgColor == BotInlineKeyboard.BackgroundColor.NONE || resourcesProvider != null && resourcesProvider.isDark())) {\n"
                    "            canvas.drawPath(path, Theme.chat_actionBackgroundGradientDarkenPaint);\n"
                    "        }"
                ),
            ],
            (
                "        path.rewind();\n"
                "        path.addRoundRect(rect, radii, Path.Direction.CW);\n"
                "\n"
                "        final BotInlineKeyboard.BackgroundColor bgColor =\n"
                "            buttonImpl != null ? buttonImpl.getColor() :\n"
                "            BotInlineKeyboard.BackgroundColor.NONE;\n"
                "\n"
                "        // colgram-cg54-botbutton-opaque\n"
                "        final boolean colgramIsDark = resourcesProvider != null ? resourcesProvider.isDark() : Theme.isCurrentThemeDark();\n"
                "        int colgramEffectiveBg = Theme.getColor(Theme.key_chat_serviceBackground, resourcesProvider);\n"
                "        if ((colgramEffectiveBg >>> 24) < 0x40) {\n"
                "            colgramEffectiveBg = colgramIsDark ? 0xFF1A1E26 : 0xFF334155;\n"
                "        }\n"
                "        if (bgColor == BotInlineKeyboard.BackgroundColor.NONE) {\n"
                "            canvas.drawPath(path, serviceFill.getPaint(ServiceType.ACTION, 1f));\n"
                "        } else {\n"
                "            int styledFill = colgramEffectiveBg;\n"
                "            switch (bgColor) {\n"
                "                case DANGER:\n"
                "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_danger, resourcesProvider);\n"
                "                    break;\n"
                "                case SUCCESS:\n"
                "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_success, resourcesProvider);\n"
                "                    break;\n"
                "                case PRIMARY:\n"
                "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_primary, resourcesProvider);\n"
                "                    break;\n"
                "            }\n"
                "            colgramEffectiveBg = 0xFF000000 | styledFill;\n"
                "            paint.setColor(colgramEffectiveBg);\n"
                "            canvas.drawPath(path, paint);\n"
                "        }"
            ) if _bb_has_135_fill else (
                "        path.rewind();\n"
                "        path.addRoundRect(rect, radii, Path.Direction.CW);\n"
                "\n"
                "        final BotInlineKeyboard.BackgroundColor bgColor =\n"
                "            buttonImpl != null ? buttonImpl.getColor() :\n"
                "            BotInlineKeyboard.BackgroundColor.NONE;\n"
                "\n"
                "        // colgram-cg54-botbutton-opaque\n"
                "        final boolean colgramIsDark = resourcesProvider != null ? resourcesProvider.isDark() : Theme.isCurrentThemeDark();\n"
                "        int colgramEffectiveBg = Theme.getColor(Theme.key_chat_serviceBackground, resourcesProvider);\n"
                "        if ((colgramEffectiveBg >>> 24) < 0x40) {\n"
                "            colgramEffectiveBg = colgramIsDark ? 0xFF1A1E26 : 0xFF334155;\n"
                "        }\n"
                "        if (bgColor == BotInlineKeyboard.BackgroundColor.NONE) {\n"
                "            canvas.drawPath(path, Theme.getThemePaint(Theme.key_paint_chatActionBackground, resourcesProvider));\n"
                "        } else {\n"
                "            int styledFill = colgramEffectiveBg;\n"
                "            switch (bgColor) {\n"
                "                case DANGER:\n"
                "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_danger, resourcesProvider);\n"
                "                    break;\n"
                "                case SUCCESS:\n"
                "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_success, resourcesProvider);\n"
                "                    break;\n"
                "                case PRIMARY:\n"
                "                    styledFill = Theme.getColor(Theme.key_botKeyboard_button_primary, resourcesProvider);\n"
                "                    break;\n"
                "            }\n"
                "            colgramEffectiveBg = 0xFF000000 | styledFill;\n"
                "            paint.setColor(colgramEffectiveBg);\n"
                "            canvas.drawPath(path, paint);\n"
                "        }\n"
                "        final boolean hasGradientService = resourcesProvider != null ? resourcesProvider.hasGradientService() : Theme.hasGradientService();\n"
                "        if (hasGradientService && bgColor == BotInlineKeyboard.BackgroundColor.NONE) {\n"
                "            canvas.drawPath(path, Theme.chat_actionBackgroundGradientDarkenPaint);\n"
                "        }"
            ),
            "BotButton.java draw styled inline button opaque without darken overlay (CG54)",
            marker="// colgram-cg54-botbutton-opaque",
            eol_patch_fn=eol_patch_fn,
        )
        _bb_has_corner_inset = "final int cornerInset =" in _bb_src
        changed |= pv(
            bot_btn,
            [
                (
                    "        final TL_keyboard.TL_inlineButtonTypeUrl buttonTypeUrl = TLKeyboardHelper.getType(button, TL_keyboard.TL_inlineButtonTypeUrl.class);\n"
                    "        // Plain's full corner radius: the corner glyph steps in so its outer corner stays inside the arc, ~1.5 dp clear\n"
                    "        final int cornerInset = compact ? Math.max(dp(3), Math.round(dp(SharedConfig.bubbleRadius) * (1f - (float) Math.sqrt(.5)) + AndroidUtilities.dpf2(1.5f))) : dp(3);\n"
                    "        if (buttonCustom != null) {\n"
                    "            if (isLocked) {\n"
                    "                final Drawable drawable = Theme.getThemeDrawable(Theme.key_drawable_botLock, resourcesProvider);\n"
                    "                final int x = (int) rect.right - cornerInset - drawable.getIntrinsicWidth();\n"
                    "                BaseCell.setDrawableBounds(drawable, x, rect.top + cornerInset);\n"
                    "                drawable.draw(canvas);\n"
                    "            }\n"
                    "\n"
                    "        } else if (TLKeyboardHelper.isButtonWebView(button)) {\n"
                    "            final Drawable drawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                    "            final int x = (int) rect.right - cornerInset - drawable.getIntrinsicWidth();\n"
                    "            BaseCell.setDrawableBounds(drawable, x, rect.top + cornerInset);\n"
                    "            drawable.draw(canvas);\n"
                    "        } else if (buttonTypeUrl != null) {\n"
                    "            final Drawable drawable;\n"
                    "            if (LinkManager.isWebAppLink(buttonTypeUrl.url)) {\n"
                    "                drawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                    "            } else if (isInviteButton) {\n"
                    "                drawable = Theme.getThemeDrawable(Theme.key_drawable_botInvite, resourcesProvider);\n"
                    "            } else {\n"
                    "                drawable = Theme.getThemeDrawable(Theme.key_drawable_botLink, resourcesProvider);\n"
                    "            }\n"
                    "            int x = (int) rect.right - cornerInset - drawable.getIntrinsicWidth();\n"
                    "            BaseCell.setDrawableBounds(drawable, x, rect.top + cornerInset);\n"
                    "            drawable.draw(canvas);\n"
                    "        } else if (TLKeyboardHelper.isType(button, TL_keyboard.TL_inlineButtonTypeSwitchInline.class) || TLKeyboardHelper.isType(button, TL_keyboard.TL_buttonTypeRequestPeer.class)) {\n"
                    "            final Drawable drawable = Theme.getThemeDrawable(Theme.key_drawable_botInline, resourcesProvider);\n"
                    "            final int x = (int) rect.right - cornerInset - drawable.getIntrinsicWidth();\n"
                    "            BaseCell.setDrawableBounds(drawable, x, rect.top + cornerInset);\n"
                    "            drawable.draw(canvas);\n"
                    "        }"
                ),
            ] if _bb_has_corner_inset else [
                (
                    "        final TL_keyboard.TL_inlineButtonTypeUrl buttonTypeUrl = TLKeyboardHelper.getType(button, TL_keyboard.TL_inlineButtonTypeUrl.class);\n"
                    "        if (buttonCustom != null) {\n"
                    "            if (isLocked) {\n"
                    "                final Drawable drawable = Theme.getThemeDrawable(Theme.key_drawable_botLock, resourcesProvider);\n"
                    "                final int x = (int) rect.right - dp(3) - drawable.getIntrinsicWidth();\n"
                    "                BaseCell.setDrawableBounds(drawable, x, rect.top + dp(3));\n"
                    "                drawable.draw(canvas);\n"
                    "            }\n"
                    "\n"
                    "        } else if (TLKeyboardHelper.isButtonWebView(button)) {\n"
                    "            final Drawable drawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                    "            final int x = (int) rect.right - dp(3) - drawable.getIntrinsicWidth();\n"
                    "            BaseCell.setDrawableBounds(drawable, x, rect.top + dp(3));\n"
                    "            drawable.draw(canvas);\n"
                    "        } else if (buttonTypeUrl != null) {\n"
                    "            final Drawable drawable;\n"
                    "            if (LinkManager.isWebAppLink(buttonTypeUrl.url)) {\n"
                    "                drawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                    "            } else if (isInviteButton) {\n"
                    "                drawable = Theme.getThemeDrawable(Theme.key_drawable_botInvite, resourcesProvider);\n"
                    "            } else {\n"
                    "                drawable = Theme.getThemeDrawable(Theme.key_drawable_botLink, resourcesProvider);\n"
                    "            }\n"
                    "            int x = (int) rect.right - dp(3) - drawable.getIntrinsicWidth();\n"
                    "            BaseCell.setDrawableBounds(drawable, x, rect.top + dp(3));\n"
                    "            drawable.draw(canvas);\n"
                    "        } else if (TLKeyboardHelper.isType(button, TL_keyboard.TL_inlineButtonTypeSwitchInline.class) || TLKeyboardHelper.isType(button, TL_keyboard.TL_buttonTypeRequestPeer.class)) {\n"
                    "            final Drawable drawable = Theme.getThemeDrawable(Theme.key_drawable_botInline, resourcesProvider);\n"
                    "            final int x = (int) rect.right - dp(3) - drawable.getIntrinsicWidth();\n"
                    "            BaseCell.setDrawableBounds(drawable, x, rect.top + dp(3));\n"
                    "            drawable.draw(canvas);\n"
                    "        }"
                ),
            ],
            (
                "        // colgram-cg54-botbutton-icon-tint\n"
                "        final TL_keyboard.TL_inlineButtonTypeUrl buttonTypeUrl = TLKeyboardHelper.getType(button, TL_keyboard.TL_inlineButtonTypeUrl.class);\n"
                "        // Plain's full corner radius: the corner glyph steps in so its outer corner stays inside the arc, ~1.5 dp clear\n"
                "        final int cornerInset = compact ? Math.max(dp(3), Math.round(dp(SharedConfig.bubbleRadius) * (1f - (float) Math.sqrt(.5)) + AndroidUtilities.dpf2(1.5f))) : dp(3);\n"
                "        Drawable colgramCornerDrawable = null;\n"
                "        if (buttonCustom != null) {\n"
                "            if (isLocked) {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botLock, resourcesProvider);\n"
                "            }\n"
                "        } else if (TLKeyboardHelper.isButtonWebView(button)) {\n"
                "            colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                "        } else if (buttonTypeUrl != null) {\n"
                "            if (LinkManager.isWebAppLink(buttonTypeUrl.url)) {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                "            } else if (isInviteButton) {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botInvite, resourcesProvider);\n"
                "            } else {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botLink, resourcesProvider);\n"
                "            }\n"
                "        } else if (TLKeyboardHelper.isType(button, TL_keyboard.TL_inlineButtonTypeSwitchInline.class) || TLKeyboardHelper.isType(button, TL_keyboard.TL_buttonTypeRequestPeer.class)) {\n"
                "            colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botInline, resourcesProvider);\n"
                "        }\n"
                "        if (colgramCornerDrawable != null) {\n"
                "            final int x = (int) rect.right - cornerInset - colgramCornerDrawable.getIntrinsicWidth();\n"
                "            BaseCell.setDrawableBounds(colgramCornerDrawable, x, rect.top + cornerInset);\n"
                "            final android.graphics.ColorFilter colgramPrevCf = colgramCornerDrawable.getColorFilter();\n"
                "            colgramCornerDrawable.setColorFilter(new android.graphics.PorterDuffColorFilter(colgramSmartInk, android.graphics.PorterDuff.Mode.SRC_IN));\n"
                "            colgramCornerDrawable.draw(canvas);\n"
                "            colgramCornerDrawable.setColorFilter(colgramPrevCf);\n"
                "        }"
            ) if _bb_has_corner_inset else (
                "        // colgram-cg54-botbutton-icon-tint\n"
                "        final TL_keyboard.TL_inlineButtonTypeUrl buttonTypeUrl = TLKeyboardHelper.getType(button, TL_keyboard.TL_inlineButtonTypeUrl.class);\n"
                "        Drawable colgramCornerDrawable = null;\n"
                "        if (buttonCustom != null) {\n"
                "            if (isLocked) {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botLock, resourcesProvider);\n"
                "            }\n"
                "        } else if (TLKeyboardHelper.isButtonWebView(button)) {\n"
                "            colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                "        } else if (buttonTypeUrl != null) {\n"
                "            if (LinkManager.isWebAppLink(buttonTypeUrl.url)) {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botWebView, resourcesProvider);\n"
                "            } else if (isInviteButton) {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botInvite, resourcesProvider);\n"
                "            } else {\n"
                "                colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botLink, resourcesProvider);\n"
                "            }\n"
                "        } else if (TLKeyboardHelper.isType(button, TL_keyboard.TL_inlineButtonTypeSwitchInline.class) || TLKeyboardHelper.isType(button, TL_keyboard.TL_buttonTypeRequestPeer.class)) {\n"
                "            colgramCornerDrawable = Theme.getThemeDrawable(Theme.key_drawable_botInline, resourcesProvider);\n"
                "        }\n"
                "        if (colgramCornerDrawable != null) {\n"
                "            final int x = (int) rect.right - dp(3) - colgramCornerDrawable.getIntrinsicWidth();\n"
                "            BaseCell.setDrawableBounds(colgramCornerDrawable, x, rect.top + dp(3));\n"
                "            final android.graphics.ColorFilter colgramPrevCf = colgramCornerDrawable.getColorFilter();\n"
                "            colgramCornerDrawable.setColorFilter(new android.graphics.PorterDuffColorFilter(colgramSmartInk, android.graphics.PorterDuff.Mode.SRC_IN));\n"
                "            colgramCornerDrawable.draw(canvas);\n"
                "            colgramCornerDrawable.setColorFilter(colgramPrevCf);\n"
                "        }"
            ),
            "BotButton.java tint corner icons to colgramSmartInk (CG54)",
            marker="// colgram-cg54-botbutton-icon-tint",
            eol_patch_fn=eol_patch_fn,
        )
    bot_kb = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "bots",
        "BotKeyboardView.java",
    )
    if os.path.isfile(bot_kb):
        changed |= pv(
            bot_kb,
            [
                (
                    "            if (button.style != null) {\n"
                    "                if (button.style.bg_primary) {\n"
                    "                    color = Theme.multAlpha(getThemedColor(Theme.key_botKeyboard_button_primary), 0.85f);\n"
                    "                    pressed = ColorUtils.compositeColors(getThemedColor(Theme.key_listSelector), color);\n"
                    "                    textColor = org.colgram.core.ColgramThemePolicy.contrastInkOn(color);\n"
                    "                } else if (button.style.bg_danger) {\n"
                    "                    color = Theme.multAlpha(getThemedColor(Theme.key_botKeyboard_button_danger), 0.85f);\n"
                    "                    pressed = ColorUtils.compositeColors(getThemedColor(Theme.key_listSelector), color);\n"
                    "                    textColor = org.colgram.core.ColgramThemePolicy.contrastInkOn(color);\n"
                    "                } else if (button.style.bg_success) {\n"
                    "                    color = Theme.multAlpha(getThemedColor(Theme.key_botKeyboard_button_success), 0.85f);\n"
                    "                    pressed = ColorUtils.compositeColors(getThemedColor(Theme.key_listSelector), color);\n"
                    "                    textColor = org.colgram.core.ColgramThemePolicy.contrastInkOn(color);\n"
                    "                }\n"
                    "            }\n"
                    "            // Colgram Smart Contrast: lift pitch-black dark buttons off dark panels and guarantee WCAG AA text\n"
                    "            final int panelBg = getThemedColor(Theme.key_chat_emojiPanelBackground);\n"
                    "            if (Theme.isCurrentThemeDark() && org.colgram.core.ColgramThemePolicy.contrast(color, panelBg) < 1.18) {\n"
                    "                color = 0xFF212632;\n"
                    "                pressed = 0xFF2D3444;\n"
                    "            }\n"
                    "            textColor = org.colgram.core.ColgramThemePolicy.ensureReadableOnSurface(\n"
                    "                    textColor, color, 0xFFF8FAFC, 0xFF101418, 4.5);"
                ),
            ],
            (
                "            // colgram-cg54-botkb-composite-dark\n"
                "            final int panelBg = getThemedColor(Theme.key_chat_emojiPanelBackground);\n"
                "            final boolean colgramIsDark = resourcesProvider != null ? resourcesProvider.isDark() : Theme.isCurrentThemeDark();\n"
                "            if (button.style != null) {\n"
                "                if (button.style.bg_primary) {\n"
                "                    color = Theme.multAlpha(getThemedColor(Theme.key_botKeyboard_button_primary), 0.85f);\n"
                "                    pressed = ColorUtils.compositeColors(getThemedColor(Theme.key_listSelector), color);\n"
                "                    textColor = org.colgram.core.ColgramThemePolicy.contrastInkOn(ColorUtils.compositeColors(color, panelBg));\n"
                "                } else if (button.style.bg_danger) {\n"
                "                    color = Theme.multAlpha(getThemedColor(Theme.key_botKeyboard_button_danger), 0.85f);\n"
                "                    pressed = ColorUtils.compositeColors(getThemedColor(Theme.key_listSelector), color);\n"
                "                    textColor = org.colgram.core.ColgramThemePolicy.contrastInkOn(ColorUtils.compositeColors(color, panelBg));\n"
                "                } else if (button.style.bg_success) {\n"
                "                    color = Theme.multAlpha(getThemedColor(Theme.key_botKeyboard_button_success), 0.85f);\n"
                "                    pressed = ColorUtils.compositeColors(getThemedColor(Theme.key_listSelector), color);\n"
                "                    textColor = org.colgram.core.ColgramThemePolicy.contrastInkOn(ColorUtils.compositeColors(color, panelBg));\n"
                "                }\n"
                "            }\n"
                "            // Colgram Smart Contrast: lift pitch-black dark buttons off dark panels and guarantee WCAG AA text\n"
                "            if (colgramIsDark && org.colgram.core.ColgramThemePolicy.contrast(ColorUtils.compositeColors(color, panelBg), panelBg) < 1.18) {\n"
                "                color = 0xFF212632;\n"
                "                pressed = 0xFF2D3444;\n"
                "            }\n"
                "            textColor = org.colgram.core.ColgramThemePolicy.ensureReadableOnSurface(\n"
                "                    textColor, ColorUtils.compositeColors(color, panelBg), 0xFFF8FAFC, 0xFF101418, 4.5);"
            ),
            "BotKeyboardView.java composite fill over panelBg before contrastInkOn and respect resourcesProvider.isDark() (CG54)",
            marker="// colgram-cg54-botkb-composite-dark",
            eol_patch_fn=eol_patch_fn,
        )
    return changed


def apply_cg35_ui_theme_patches(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False
    changed |= _patch_theme_colors(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_theme(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity_clear_deleted(repo_path, eol_patch_fn=eol_patch_fn)
    from cg36_tg_menus_patches import apply as apply_cg36_tg_menus_patches
    changed |= apply_cg36_tg_menus_patches(repo_path, eol_patch_fn=eol_patch_fn)
    from cg36_free_premium_stickers_patches import apply as apply_cg36_free_premium_stickers_patches
    changed |= apply_cg36_free_premium_stickers_patches(repo_path, eol_patch_fn=eol_patch_fn)
    import pathlib
    repo_p = pathlib.Path(repo_path)
    import cg39_theme_bot_patches
    changed |= cg39_theme_bot_patches.apply(repo_p, eol_patch_fn=eol_patch_fn)
    import cg39_premium_emoji_patches
    changed |= cg39_premium_emoji_patches.apply(repo_p, eol_patch_fn=eol_patch_fn)
    changed |= _patch_bot_button_and_keyboard_cg54(repo_path, eol_patch_fn=eol_patch_fn)
    return changed


apply = apply_cg35_ui_theme_patches

#!/usr/bin/env python3
"""
CG28 Track 5 upstream patch:
ChatActivity.java — 1-tap "Открыть в фейк-чате" item in the 3-dot `headerItem`
submenu for 1-on-1 DM chats, strictly gated on `ColgramConfig.isFakeChatEnabled()`
and opening `ColgramFakeChatActivity.openForUser(currentUser.id)`.

Mirrors `colgramBroadcastItem` (`cg24_def_mail_patches.py`) while keeping ALL
`post_buttons_patches.py` and `cg24_def_mail_patches.py` blocks untouched.

Called from scripts/apply-patches.py as:
    cg28_fake_chat_patches.apply(repo_path, patch_file, _patch_file_eol)

Strictly 2-pass idempotent (0 misses, 0 Pass-2 rewrites).
"""
from __future__ import annotations

import os
from typing import Sequence, Tuple


def _join(repo_path: str, rel: str) -> str:
    return os.path.join(repo_path, *rel.split("/"))


def _read_norm(path: str) -> str:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        return fh.read().replace("\r\n", "\n")


def _patch_first_matching(
    path: str,
    pairs: Sequence[Tuple[str, str]],
    label: str,
    eol_patch_fn,
    marker: str,
) -> None:
    if not os.path.isfile(path):
        return
    norm = _read_norm(path)
    if marker and marker in norm:
        return
    for anchor, replacement in pairs:
        if replacement in norm:
            return
        if anchor in norm:
            eol_patch_fn(path, anchor, replacement, label)
            return
    # Surface standard patch_file diagnostic if none of the anchors matched.
    if pairs:
        eol_patch_fn(path, pairs[0][0], pairs[0][1], label)


def _patch_chat_activity(repo_path: str, eol_patch_fn) -> None:
    chat = _join(
        repo_path,
        "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    )
    if not os.path.isfile(chat):
        return

    # 1. Menu ID 197 + ActionBarMenuItem.Item colgramFakeChatItem field
    _patch_first_matching(
        chat,
        [
            (
                "    private final static int colgram_broadcast_config = 196;\n"
                "    private ActionBarMenuItem.Item colgramBroadcastItem;",
                "    private final static int colgram_broadcast_config = 196;\n"
                "    private ActionBarMenuItem.Item colgramBroadcastItem;\n"
                "    private final static int colgram_open_fake_chat = 197;\n"
                "    private ActionBarMenuItem.Item colgramFakeChatItem;",
            ),
            (
                "    private final static int colgram_post_buttons = 195;\n"
                "    private ActionBarMenuItem.Item colgramPostButtonsItem;",
                "    private final static int colgram_post_buttons = 195;\n"
                "    private ActionBarMenuItem.Item colgramPostButtonsItem;\n"
                "    private final static int colgram_open_fake_chat = 197;\n"
                "    private ActionBarMenuItem.Item colgramFakeChatItem;",
            ),
        ],
        "ChatActivity.java colgram_open_fake_chat = 197 + header item field",
        eol_patch_fn,
        marker="colgram_open_fake_chat = 197;",
    )

    # 2. Click handler in ActionBarMenuOnItemClick
    _patch_first_matching(
        chat,
        [
            (
                "                } else if (id == colgram_broadcast_config) {\n"
                "                    colgramOpenBroadcastForCurrentChat();",
                "                } else if (id == colgram_broadcast_config) {\n"
                "                    colgramOpenBroadcastForCurrentChat();\n"
                "                } else if (id == colgram_open_fake_chat) {\n"
                "                    colgramOpenFakeChatForCurrentUser();",
            ),
            (
                "                } else if (id == colgram_post_buttons) {\n"
                "                    colgramOpenPostButtonsSheet(null);",
                "                } else if (id == colgram_post_buttons) {\n"
                "                    colgramOpenPostButtonsSheet(null);\n"
                "                } else if (id == colgram_open_fake_chat) {\n"
                "                    colgramOpenFakeChatForCurrentUser();",
            ),
        ],
        "ChatActivity.java header 3-dot click colgram_open_fake_chat",
        eol_patch_fn,
        marker="id == colgram_open_fake_chat",
    )

    # 3. Dynamic refresh when 3-dot submenu opens
    _patch_first_matching(
        chat,
        [
            (
                "                    // colgram-broadcast-submenu-refresh\n"
                "                    colgramUpdateBroadcastHeaderItem();",
                "                    // colgram-broadcast-submenu-refresh\n"
                "                    colgramUpdateBroadcastHeaderItem();\n"
                "                    // colgram-fake-chat-submenu-refresh\n"
                "                    colgramUpdateFakeChatHeaderItem();",
            ),
            (
                "                    // colgram-post-buttons-submenu-refresh\n"
                "                    colgramUpdatePostButtonsHeaderItem();",
                "                    // colgram-post-buttons-submenu-refresh\n"
                "                    colgramUpdatePostButtonsHeaderItem();\n"
                "                    // colgram-fake-chat-submenu-refresh\n"
                "                    colgramUpdateFakeChatHeaderItem();",
            ),
        ],
        "ChatActivity.java refresh colgramFakeChatItem onShowSubMenu",
        eol_patch_fn,
        marker="// colgram-fake-chat-submenu-refresh",
    )

    # 4. Header 3-dot item registration
    _patch_first_matching(
        chat,
        [
            (
                "            // colgram-broadcast-header-item\n"
                "            colgramBroadcastItem = headerItem.lazilyAddSubItem(colgram_broadcast_config, R.drawable.msg_send, \"Настроить рассылку\");\n"
                "            colgramUpdateBroadcastHeaderItem();",
                "            // colgram-broadcast-header-item\n"
                "            colgramBroadcastItem = headerItem.lazilyAddSubItem(colgram_broadcast_config, R.drawable.msg_send, \"Настроить рассылку\");\n"
                "            colgramUpdateBroadcastHeaderItem();\n"
                "            // colgram-fake-chat-header-item\n"
                "            colgramFakeChatItem = headerItem.lazilyAddSubItem(colgram_open_fake_chat, R.drawable.msg_secret, \"Открыть в фейк-чате\");\n"
                "            colgramUpdateFakeChatHeaderItem();",
            ),
            (
                "            // colgram-post-buttons-header-item\n"
                "            colgramPostButtonsItem = headerItem.lazilyAddSubItem(colgram_post_buttons, R.drawable.msg_mini_customize, \"Кнопки поста\");\n"
                "            colgramUpdatePostButtonsHeaderItem();",
                "            // colgram-post-buttons-header-item\n"
                "            colgramPostButtonsItem = headerItem.lazilyAddSubItem(colgram_post_buttons, R.drawable.msg_mini_customize, \"Кнопки поста\");\n"
                "            colgramUpdatePostButtonsHeaderItem();\n"
                "            // colgram-fake-chat-header-item\n"
                "            colgramFakeChatItem = headerItem.lazilyAddSubItem(colgram_open_fake_chat, R.drawable.msg_secret, \"Открыть в фейк-чате\");\n"
                "            colgramUpdateFakeChatHeaderItem();",
            ),
        ],
        "ChatActivity.java header 3-dot item colgram_open_fake_chat",
        eol_patch_fn,
        marker="// colgram-fake-chat-header-item",
    )

    # 5. Helper methods placed strictly BEFORE // colgram-broadcast-chat-helpers
    #    (so both cg24_def_mail_patches and post_buttons_patches stay untouched on Pass 2!)
    helpers_block = (
        "    // colgram-fake-chat-helpers\n"
        "    public boolean colgramCanShowFakeChatItem() {\n"
        "        return org.colgram.core.ColgramConfig.isFakeChatEnabled()\n"
        "                && currentUser != null\n"
        "                && currentChat == null\n"
        "                && currentEncryptedChat == null\n"
        "                && !UserObject.isUserSelf(currentUser)\n"
        "                && currentUser.id != UserObject.VERIFY\n"
        "                && currentUser.id != UserObject.REPLY_BOT;\n"
        "    }\n\n"
        "    public void colgramUpdateFakeChatHeaderItem() {\n"
        "        if (colgramFakeChatItem == null) {\n"
        "            return;\n"
        "        }\n"
        "        boolean visible = colgramCanShowFakeChatItem();\n"
        "        colgramFakeChatItem.setVisibility(visible ? View.VISIBLE : View.GONE);\n"
        "    }\n\n"
        "    public void colgramOpenFakeChatForCurrentUser() {\n"
        "        if (!colgramCanShowFakeChatItem() || currentUser == null) {\n"
        "            return;\n"
        "        }\n"
        "        presentFragment(ColgramFakeChatActivity.openForUser(currentUser.id));\n"
        "    }\n\n"
    )
    _patch_first_matching(
        chat,
        [
            (
                "    // colgram-broadcast-chat-helpers\n",
                helpers_block + "    // colgram-broadcast-chat-helpers\n",
            ),
            (
                "    // colgram-post-buttons-chat-helpers\n",
                helpers_block + "    // colgram-post-buttons-chat-helpers\n",
            ),
        ],
        "ChatActivity.java colgram fake chat helpers",
        eol_patch_fn,
        marker="// colgram-fake-chat-helpers",
    )


def apply(repo_path: str, patch_file, _patch_file_eol) -> None:
    _patch_chat_activity(repo_path, _patch_file_eol)

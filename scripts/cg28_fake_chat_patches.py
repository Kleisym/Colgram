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
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    for anchor, replacement in pairs:
        repl_n = replacement.replace("\r\n", "\n")
        if _tlm.is_replacement_present(norm, repl_n):
            return
        matched = _tlm.find_matching_anchor(norm, anchor.replace("\r\n", "\n"), repl_n)
        if matched is not None:
            eol_patch_fn(path, matched[0], matched[1], label)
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
    old_helpers_block = (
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
    helpers_block = (
        "    // colgram-fake-chat-helpers-v2\n"
        "    public boolean colgramCanShowFakeChatItem() {\n"
        "        if (!org.colgram.core.ColgramConfig.isFakeChatEnabled() || currentEncryptedChat != null) {\n"
        "            return false;\n"
        "        }\n"
        "        if (currentChat != null) {\n"
        "            return true;\n"
        "        }\n"
        "        return currentUser != null\n"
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
        "        if (!colgramCanShowFakeChatItem()) {\n"
        "            return;\n"
        "        }\n"
        "        long targetDid = currentChat != null ? -currentChat.id : (currentUser != null ? currentUser.id : dialog_id);\n"
        "        if (targetDid == 0L) {\n"
        "            return;\n"
        "        }\n"
        "        ArrayList<MessageObject> preselected = new ArrayList<>();\n"
        "        if (selectedMessagesIds != null) {\n"
        "            for (int a = 0; a < selectedMessagesIds.length; a++) {\n"
        "                if (selectedMessagesIds[a] == null) continue;\n"
        "                for (int b = 0; b < selectedMessagesIds[a].size(); b++) {\n"
        "                    MessageObject mo = selectedMessagesIds[a].valueAt(b);\n"
        "                    if (mo != null) preselected.add(mo);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        ColgramFakeChatActivity.showImportOrOpenSheet(this, currentAccount, targetDid, preselected);\n"
        "    }\n\n"
    )
    _patch_first_matching(
        chat,
        [
            (old_helpers_block, helpers_block),
            (
                "    // colgram-broadcast-chat-helpers\n",
                helpers_block + "    // colgram-broadcast-chat-helpers\n",
            ),
            (
                "    // colgram-post-buttons-chat-helpers\n",
                helpers_block + "    // colgram-post-buttons-chat-helpers\n",
            ),
        ],
        "ChatActivity.java colgram fake chat helpers (DM + group + channel + import)",
        eol_patch_fn,
        marker="// colgram-fake-chat-helpers-v2",
    )


def _patch_profile_activity(repo_path: str, eol_patch_fn) -> None:
    profile = _join(
        repo_path,
        "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
    )
    if not os.path.isfile(profile):
        return

    # 1. Menu ID 199 in ProfileActivity
    _patch_first_matching(
        profile,
        [
            (
                "    private final static int colgram_local_profile = 198;",
                "    private final static int colgram_local_profile = 198;\n"
                "    private final static int colgram_open_fake_chat = 199;",
            ),
            (
                "    private final static int disable_no_forwards = 47;",
                "    private final static int disable_no_forwards = 47;\n"
                "    private final static int colgram_open_fake_chat = 199;",
            ),
        ],
        "ProfileActivity.java colgram_open_fake_chat = 199 constant",
        eol_patch_fn,
        marker="colgram_open_fake_chat = 199;",
    )

    # 2. Click handler in ActionBarMenuOnItemClick
    _patch_first_matching(
        profile,
        [
            (
                "                } else if (id == colgram_open_fake_chat) {\n"
                "                    if (userId != 0 && org.colgram.core.ColgramConfig.isFakeChatEnabled()) {\n"
                "                        presentFragment(ColgramFakeChatActivity.openForUser(userId));\n"
                "                    }",
                "                } else if (id == colgram_open_fake_chat) {\n"
                "                    long colgramFakeDid = chatId != 0 ? -chatId : userId;\n"
                "                    if (colgramFakeDid != 0 && org.colgram.core.ColgramConfig.isFakeChatEnabled()) {\n"
                "                        ColgramFakeChatActivity.showImportOrOpenSheet(ProfileActivity.this, currentAccount, colgramFakeDid, null);\n"
                "                    }",
            ),
            (
                "                } else if (id == colgram_local_profile) {\n"
                "                    presentFragment(new ColgramLocalProfileActivity());",
                "                } else if (id == colgram_local_profile) {\n"
                "                    presentFragment(new ColgramLocalProfileActivity());\n"
                "                } else if (id == colgram_open_fake_chat) {\n"
                "                    long colgramFakeDid = chatId != 0 ? -chatId : userId;\n"
                "                    if (colgramFakeDid != 0 && org.colgram.core.ColgramConfig.isFakeChatEnabled()) {\n"
                "                        ColgramFakeChatActivity.showImportOrOpenSheet(ProfileActivity.this, currentAccount, colgramFakeDid, null);\n"
                "                    }",
            ),
            (
                "                    presentFragment(new PeerColorActivity(0).startOnProfile().setOnApplied(ProfileActivity.this));",
                "                    presentFragment(new PeerColorActivity(0).startOnProfile().setOnApplied(ProfileActivity.this));\n"
                "                } else if (id == colgram_open_fake_chat) {\n"
                "                    long colgramFakeDid = chatId != 0 ? -chatId : userId;\n"
                "                    if (colgramFakeDid != 0 && org.colgram.core.ColgramConfig.isFakeChatEnabled()) {\n"
                "                        ColgramFakeChatActivity.showImportOrOpenSheet(ProfileActivity.this, currentAccount, colgramFakeDid, null);\n"
                "                    }",
            ),
        ],
        "ProfileActivity.java actionBar click colgram_open_fake_chat",
        eol_patch_fn,
        marker="long colgramFakeDid = chatId != 0 ? -chatId : userId;",
    )

    # 3. 3-dot menu shortcut for non-self real users (strictly HIDDEN when opened from ColgramFakeChatActivity!)
    _patch_first_matching(
        profile,
        [
            (
                "                if (!isBot && getContactsController().contactsDict.get(userId) != null) {\n"
                "                    otherItem.addSubItem(add_shortcut, R.drawable.msg_home, LocaleController.getString(R.string.AddShortcut));\n"
                "                }",
                "                if (!isBot && getContactsController().contactsDict.get(userId) != null) {\n"
                "                    otherItem.addSubItem(add_shortcut, R.drawable.msg_home, LocaleController.getString(R.string.AddShortcut));\n"
                "                }\n"
                "                // colgram-fake-chat-profile-menu\n"
                "                boolean colgramFromFakeChat = parentLayout != null\n"
                "                        && parentLayout.getFragmentStack() != null\n"
                "                        && parentLayout.getFragmentStack().size() >= 2\n"
                "                        && parentLayout.getFragmentStack().get(parentLayout.getFragmentStack().size() - 2) instanceof ColgramFakeChatActivity;\n"
                "                if (!colgramFromFakeChat\n"
                "                        && org.colgram.core.ColgramConfig.isFakeChatEnabled()\n"
                "                        && !isBot\n"
                "                        && userId != 0\n"
                "                        && userId != getUserConfig().getClientUserId()\n"
                "                        && currentEncryptedChat == null\n"
                "                        && userId != UserObject.VERIFY\n"
                "                        && userId != UserObject.REPLY_BOT) {\n"
                "                    otherItem.addSubItem(colgram_open_fake_chat, R.drawable.msg_secret, \"Открыть в фейк-чате\");\n"
                "                }",
            ),
        ],
        "ProfileActivity.java 3-dot menu item colgram_open_fake_chat (stealth-hidden from fake chat)",
        eol_patch_fn,
        marker="// colgram-fake-chat-profile-menu",
    )
    # Upgrade already-patched ProfileActivity menu guard to exclude self/zero userId
    _patch_first_matching(
        profile,
        [
            (
                "                if (!colgramFromFakeChat\n"
                "                        && org.colgram.core.ColgramConfig.isFakeChatEnabled()\n"
                "                        && !isBot\n"
                "                        && currentEncryptedChat == null\n"
                "                        && userId != UserObject.VERIFY\n"
                "                        && userId != UserObject.REPLY_BOT) {",
                "                if (!colgramFromFakeChat\n"
                "                        && org.colgram.core.ColgramConfig.isFakeChatEnabled()\n"
                "                        && !isBot\n"
                "                        && userId != 0\n"
                "                        && userId != getUserConfig().getClientUserId()\n"
                "                        && currentEncryptedChat == null\n"
                "                        && userId != UserObject.VERIFY\n"
                "                        && userId != UserObject.REPLY_BOT) {",
            ),
        ],
        "ProfileActivity.java upgrade fakechat menu guard (self/zero check)",
        eol_patch_fn,
        marker="",
    )

    # 3b. 3-dot menu shortcut for groups & channels (chatId != 0), stealth-hidden from fake chat
    _patch_first_matching(
        profile,
        [
            (
                "                otherItem.addSubItem(leave_group, R.drawable.msg_leave, LocaleController.getString(R.string.DeleteAndExit));\n"
                "                leaveAction = true;\n"
                "            }\n"
                "        }",
                "                otherItem.addSubItem(leave_group, R.drawable.msg_leave, LocaleController.getString(R.string.DeleteAndExit));\n"
                "                leaveAction = true;\n"
                "            }\n"
                "            // colgram-fake-chat-profile-chat-menu\n"
                "            boolean colgramFromFakeChatChat = parentLayout != null\n"
                "                    && parentLayout.getFragmentStack() != null\n"
                "                    && parentLayout.getFragmentStack().size() >= 2\n"
                "                    && parentLayout.getFragmentStack().get(parentLayout.getFragmentStack().size() - 2) instanceof ColgramFakeChatActivity;\n"
                "            if (!colgramFromFakeChatChat\n"
                "                    && org.colgram.core.ColgramConfig.isFakeChatEnabled()\n"
                "                    && chat != null) {\n"
                "                otherItem.addSubItem(colgram_open_fake_chat, R.drawable.msg_secret, \"Открыть в фейк-чате\");\n"
                "            }\n"
                "        }",
            ),
        ],
        "ProfileActivity.java 3-dot menu item colgram_open_fake_chat for groups/channels",
        eol_patch_fn,
        marker="// colgram-fake-chat-profile-chat-menu",
    )

    # 4. Seamless return back to ColgramFakeChatActivity when pressing "Message" inside real ProfileActivity
    _patch_first_matching(
        profile,
        [
            (
                "    private boolean finishFragmentIfPreviousIsChatActivity() {\n"
                "        if (playProfileAnimation != 0 && parentLayout != null && parentLayout.getFragmentStack() != null && parentLayout.getFragmentStack().size() >= 2 && parentLayout.getFragmentStack().get(parentLayout.getFragmentStack().size() - 2) instanceof ChatActivity) {",
                "    private boolean finishFragmentIfPreviousIsChatActivity() {\n"
                "        // colgram-fake-chat-profile-return\n"
                "        if (parentLayout != null && parentLayout.getFragmentStack() != null && parentLayout.getFragmentStack().size() >= 2 && parentLayout.getFragmentStack().get(parentLayout.getFragmentStack().size() - 2) instanceof ColgramFakeChatActivity) {\n"
                "            finishFragment();\n"
                "            return true;\n"
                "        }\n"
                "        if (playProfileAnimation != 0 && parentLayout != null && parentLayout.getFragmentStack() != null && parentLayout.getFragmentStack().size() >= 2 && parentLayout.getFragmentStack().get(parentLayout.getFragmentStack().size() - 2) instanceof ChatActivity) {",
            ),
        ],
        "ProfileActivity.java return to ColgramFakeChatActivity on Message tap",
        eol_patch_fn,
        marker="// colgram-fake-chat-profile-return",
    )


def _patch_launch_activity_debug_preview(repo_path: str, eol_patch_fn) -> None:
    launch = _join(
        repo_path,
        "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
    )
    if not os.path.isfile(launch):
        return
    new_block = (
        "                case \"proxy\":\n"
        "                    presentFragment(new ProxyListActivity());\n"
        "                    return true;\n"
        "                case \"fakechat\":\n"
        "                    if (!org.colgram.core.ColgramConfig.isFakeChatEnabled()) {\n"
        "                        return false;\n"
        "                    }\n"
        "                    presentFragment(new ColgramFakeChatListActivity());\n"
        "                    return true;\n"
        "                case \"fakechat-demo\":\n"
        "                case \"fakechatdemo\":\n"
        "                    // colgram-fakechat-debug-preview-v3\n"
        "                    if (BuildVars.DEBUG_VERSION || BuildConfig.DEBUG) {\n"
        "                        if (\"1\".equals(data.getQueryParameter(\"dark\"))) {\n"
        "                            Theme.ThemeInfo nightInfo = Theme.getTheme(\"Night\");\n"
        "                            if (nightInfo != null) {\n"
        "                                Theme.applyTheme(nightInfo, false);\n"
        "                            }\n"
        "                        }\n"
        "                        presentFragment(ColgramFakeChatActivity.createDebugDemoPreview(this, currentAccount));\n"
        "                        return true;\n"
        "                    }\n"
        "                    return false;"
    )
    old_block_v2 = (
        "                case \"proxy\":\n"
        "                    presentFragment(new ProxyListActivity());\n"
        "                    return true;\n"
        "                case \"fakechat_demo\":\n"
        "                    // colgram-fakechat-debug-preview-v2\n"
        "                    if (BuildVars.DEBUG_VERSION) {\n"
        "                        if (\"1\".equals(data.getQueryParameter(\"dark\"))) {\n"
        "                            Theme.ThemeInfo nightInfo = Theme.getTheme(\"Night\");\n"
        "                            if (nightInfo != null) {\n"
        "                                Theme.applyTheme(nightInfo, false);\n"
        "                            }\n"
        "                        }\n"
        "                        presentFragment(ColgramFakeChatActivity.createDebugDemoPreview(this, currentAccount));\n"
        "                        return true;\n"
        "                    }\n"
        "                    return false;"
    )
    _patch_first_matching(
        launch,
        [
            (old_block_v2, new_block),
            (
                "                case \"proxy\":\n"
                "                    presentFragment(new ProxyListActivity());\n"
                "                    return true;",
                new_block,
            ),
        ],
        "LaunchActivity.java colgram://fakechat + debug-only fakechat-demo preview route",
        eol_patch_fn,
        marker="// colgram-fakechat-debug-preview-v3",
    )
    # Upgrade already-patched LaunchActivity colgram://fakechat route to gate on isFakeChatEnabled()
    _patch_first_matching(
        launch,
        [
            (
                "                case \"fakechat\":\n"
                "                    presentFragment(new ColgramFakeChatListActivity());\n"
                "                    return true;",
                "                case \"fakechat\":\n"
                "                    if (!org.colgram.core.ColgramConfig.isFakeChatEnabled()) {\n"
                "                        return false;\n"
                "                    }\n"
                "                    presentFragment(new ColgramFakeChatListActivity());\n"
                "                    return true;",
            ),
        ],
        "LaunchActivity.java gate colgram://fakechat on ColgramConfig.isFakeChatEnabled()",
        eol_patch_fn,
        marker="",
    )


def apply(repo_path: str, patch_file, _patch_file_eol) -> None:
    _patch_chat_activity(repo_path, _patch_file_eol)
    _patch_profile_activity(repo_path, _patch_file_eol)
    _patch_launch_activity_debug_preview(repo_path, _patch_file_eol)

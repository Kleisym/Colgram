"""CG24 Modular Colgram Notification Center Patches (WS-4).

Wires:
  1. NotificationsSettingsActivity.java — adds `colgramNotificationsRow` alongside `colgramAutoReplyRow`
  2. ApplicationLoader.java — initializes `ColgramNotificationCenter.init(applicationContext)` safely after native load
  3. ChatActivity.java — tracks active `dialog_id` in `onResume()` and clears it in `onPause()`
  4. LaunchActivity.java — handles `colgram_dialog_id` notification deep-link extras in `handleIntent()`
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> tuple[str, str]:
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


def _patch_pairs(
    filepath: str,
    pairs: Sequence[Tuple[str, str]],
    label: str,
    marker: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    """Apply the first matching (anchor, replacement) pair with EOL preservation and 2-pass idempotency."""
    if not os.path.isfile(filepath):
        return False
    norm, eol = _read_norm(filepath)
    if marker and marker in norm:
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    for anchor, replacement in pairs:
        anchor_norm = anchor.replace("\r\n", "\n")
        repl_norm = replacement.replace("\r\n", "\n")
        if _tlm.is_replacement_present(norm, repl_norm):
            return False
        matched = _tlm.find_matching_anchor(norm, anchor_norm, repl_norm)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(filepath, m_old, m_new, label))
            new_norm = norm.replace(m_old, m_new, 1)
            return _write_if_changed(filepath, norm, new_norm, eol)
    if eol_patch_fn is not None and pairs:
        return bool(eol_patch_fn(filepath, pairs[0][0], pairs[0][1], label))
    raise RuntimeError(f"cg24_notifications_patches: anchor missing for {label} in {filepath}")


def _patch_notifications_settings_activity(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "NotificationsSettingsActivity.java",
    )
    if not os.path.isfile(path):
        return

    # 1. Row field declaration
    _patch_pairs(
        path,
        [
            (
                "    private int colgramAutoReplyRow;\n",
                "    private int colgramNotificationsRow;\n"
                "    private int colgramAutoReplyRow;\n",
            ),
            (
                "    private int notificationsServiceRow;\n",
                "    private int notificationsServiceRow;\n"
                "    private int colgramNotificationsRow;\n",
            ),
        ],
        "NotificationsSettingsActivity declare colgramNotificationsRow",
        marker="private int colgramNotificationsRow;",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Row index assignment in onFragmentCreate
    _patch_pairs(
        path,
        [
            (
                "        otherSectionRow = rowCount++;\n"
                "        colgramAutoReplyRow = rowCount++;\n",
                "        otherSectionRow = rowCount++;\n"
                "        colgramNotificationsRow = rowCount++;\n"
                "        colgramAutoReplyRow = rowCount++;\n",
            ),
            (
                "        otherSectionRow = rowCount++;\n"
                "        notificationsServiceRow = rowCount++;\n",
                "        otherSectionRow = rowCount++;\n"
                "        colgramNotificationsRow = rowCount++;\n"
                "        notificationsServiceRow = rowCount++;\n",
            ),
        ],
        "NotificationsSettingsActivity allocate colgramNotificationsRow",
        marker="colgramNotificationsRow = rowCount++;",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. Click handler opening ColgramNotificationsActivity
    _patch_pairs(
        path,
        [
            (
                "            } else if (position == colgramAutoReplyRow) {\n",
                "            } else if (position == colgramNotificationsRow) {\n"
                "                presentFragment(new ColgramNotificationsActivity());\n"
                "            } else if (position == colgramAutoReplyRow) {\n",
            ),
            (
                "            } else if (position == notificationsServiceRow) {\n",
                "            } else if (position == colgramNotificationsRow) {\n"
                "                presentFragment(new ColgramNotificationsActivity());\n"
                "            } else if (position == notificationsServiceRow) {\n",
            ),
        ],
        "NotificationsSettingsActivity click opens ColgramNotificationsActivity",
        marker="presentFragment(new ColgramNotificationsActivity());",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. Bind row text & live summary in case 5 (TextSettingsCell)
    _patch_pairs(
        path,
        [
            (
                "                    if (position == colgramAutoReplyRow) {\n",
                "                    if (position == colgramNotificationsRow) {\n"
                "                        textCell.setTextAndValue(\"Уведомления Colgram\",\n"
                "                                org.colgram.core.ColgramNotificationPrefs.formatSummary(), true);\n"
                "                    } else if (position == colgramAutoReplyRow) {\n",
            ),
            (
                "                    if (position == callsRingtoneRow) {\n",
                "                    if (position == colgramNotificationsRow) {\n"
                "                        textCell.setTextAndValue(\"Уведомления Colgram\",\n"
                "                                org.colgram.core.ColgramNotificationPrefs.formatSummary(), true);\n"
                "                    } else if (position == callsRingtoneRow) {\n",
            ),
        ],
        "NotificationsSettingsActivity bind colgramNotificationsRow summary",
        marker="org.colgram.core.ColgramNotificationPrefs.formatSummary()",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_application_loader(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "ApplicationLoader.java",
    )
    if not os.path.isfile(path):
        return

    _patch_pairs(
        path,
        [
            (
                "        try {\n"
                "            org.colgram.core.ColgramHookHandler.init(applicationContext);\n"
                "        } catch (Throwable ignore) {\n"
                "\n"
                "        }\n",
                "        try {\n"
                "            org.colgram.core.ColgramHookHandler.init(applicationContext);\n"
                "        } catch (Throwable ignore) {\n"
                "\n"
                "        }\n"
                "        try {\n"
                "            org.colgram.core.ColgramNotificationCenter.init(applicationContext);\n"
                "        } catch (Throwable ignore) {\n"
                "\n"
                "        }\n",
            ),
            (
                "        LauncherIconController.tryFixLauncherIconIfNeeded();\n"
                "        ProxyRotationController.init();\n",
                "        LauncherIconController.tryFixLauncherIconIfNeeded();\n"
                "        ProxyRotationController.init();\n"
                "        try {\n"
                "            org.colgram.core.ColgramNotificationCenter.init(applicationContext);\n"
                "        } catch (Throwable ignore) {\n"
                "\n"
                "        }\n",
            ),
        ],
        "ApplicationLoader initialize ColgramNotificationCenter",
        marker="org.colgram.core.ColgramNotificationCenter.init(applicationContext);",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_chat_activity(repo_path: str, eol_patch_fn=None) -> None:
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
        return

    # 1. Track active dialog in onResume
    _patch_pairs(
        path,
        [
            (
                "    @Override\n"
                "    public void onResume() {\n"
                "        super.onResume();\n"
                "        checkShowBlur(false);\n"
                "        activityResumeTime = System.currentTimeMillis();\n",
                "    @Override\n"
                "    public void onResume() {\n"
                "        super.onResume();\n"
                "        org.colgram.core.ColgramNotificationCenter.setActiveDialogId(dialog_id);\n"
                "        checkShowBlur(false);\n"
                "        activityResumeTime = System.currentTimeMillis();\n",
            ),
        ],
        "ChatActivity.onResume track active dialog for ColgramNotificationCenter",
        marker="org.colgram.core.ColgramNotificationCenter.setActiveDialogId(dialog_id);",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Clear active dialog in onPause if still matching
    _patch_pairs(
        path,
        [
            (
                "        super.onPause();\n"
                "        // COLGRAM_CG37_MAILER_PAUSE_DETACH = 1\n"
                "        colgramDetachBroadcastObserver();\n"
                "        scrolling = false;\n",
                "        super.onPause();\n"
                "        if (org.colgram.core.ColgramNotificationCenter.getActiveDialogId() == dialog_id) {\n"
                "            org.colgram.core.ColgramNotificationCenter.setActiveDialogId(0L);\n"
                "        }\n"
                "        // COLGRAM_CG37_MAILER_PAUSE_DETACH = 1\n"
                "        colgramDetachBroadcastObserver();\n"
                "        scrolling = false;\n",
            ),
            (
                "    @Override\n"
                "    public void onPause() {\n"
                "        if (channelMembershipMenu != null) channelMembershipMenu.dismissImmediately();\n"
                "        org.telegram.messenger.FeedReports.pendingLink.left(); // a link cancelled here sends nothing later\n"
                "        super.onPause();\n"
                "        // COLGRAM_CG37_MAILER_PAUSE_DETACH = 1\n"
                "        colgramDetachBroadcastObserver();\n"
                "        scrolling = false;\n",
                "    @Override\n"
                "    public void onPause() {\n"
                "        if (channelMembershipMenu != null) channelMembershipMenu.dismissImmediately();\n"
                "        org.telegram.messenger.FeedReports.pendingLink.left(); // a link cancelled here sends nothing later\n"
                "        super.onPause();\n"
                "        if (org.colgram.core.ColgramNotificationCenter.getActiveDialogId() == dialog_id) {\n"
                "            org.colgram.core.ColgramNotificationCenter.setActiveDialogId(0L);\n"
                "        }\n"
                "        // COLGRAM_CG37_MAILER_PAUSE_DETACH = 1\n"
                "        colgramDetachBroadcastObserver();\n"
                "        scrolling = false;\n",
            ),
            (
                "    @Override\n"
                "    public void onPause() {\n"
                "        if (channelMembershipMenu != null) channelMembershipMenu.dismissImmediately();\n"
                "        org.telegram.messenger.FeedReports.pendingLink.left(); // a link cancelled here sends nothing later\n"
                "        super.onPause();\n"
                "        scrolling = false;\n",
                "    @Override\n"
                "    public void onPause() {\n"
                "        if (channelMembershipMenu != null) channelMembershipMenu.dismissImmediately();\n"
                "        org.telegram.messenger.FeedReports.pendingLink.left(); // a link cancelled here sends nothing later\n"
                "        super.onPause();\n"
                "        if (org.colgram.core.ColgramNotificationCenter.getActiveDialogId() == dialog_id) {\n"
                "            org.colgram.core.ColgramNotificationCenter.setActiveDialogId(0L);\n"
                "        }\n"
                "        scrolling = false;\n",
            ),
            (
                "    @Override\n"
                "    public void onPause() {\n"
                "        super.onPause();\n"
                "        scrolling = false;\n",
                "    @Override\n"
                "    public void onPause() {\n"
                "        super.onPause();\n"
                "        if (org.colgram.core.ColgramNotificationCenter.getActiveDialogId() == dialog_id) {\n"
                "            org.colgram.core.ColgramNotificationCenter.setActiveDialogId(0L);\n"
                "        }\n"
                "        scrolling = false;\n",
            ),
        ],
        "ChatActivity.onPause clear active dialog for ColgramNotificationCenter",
        marker="org.colgram.core.ColgramNotificationCenter.getActiveDialogId() == dialog_id",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_launch_activity(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "LaunchActivity.java",
    )
    if not os.path.isfile(path):
        return

    _patch_pairs(
        path,
        [
            (
                "        boolean pushOpened = false;\n"
                "        long push_user_id = 0;\n"
                "        long push_chat_id = 0;\n"
                "        long[] push_story_dids = null;\n"
                "        int push_story_id = -1;\n"
                "        long push_topic_id = 0;\n"
                "        int push_enc_id = 0;\n"
                "        int push_msg_id = 0;\n",
                "        boolean pushOpened = false;\n"
                "        long push_user_id = 0;\n"
                "        long push_chat_id = 0;\n"
                "        long[] push_story_dids = null;\n"
                "        int push_story_id = -1;\n"
                "        long push_topic_id = 0;\n"
                "        int push_enc_id = 0;\n"
                "        int push_msg_id = 0;\n"
                "        if (intent != null && !restore && (flags & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {\n"
                "            long colgramNotifDialogId = intent.getLongExtra(\"colgram_dialog_id\", 0L);\n"
                "            if (colgramNotifDialogId != 0L && colgramNotifDialogId != Long.MIN_VALUE) {\n"
                "                intent.removeExtra(\"colgram_dialog_id\");\n"
                "                if (org.telegram.messenger.DialogObject.isEncryptedDialog(colgramNotifDialogId)) {\n"
                "                    push_enc_id = org.telegram.messenger.DialogObject.getEncryptedChatId(colgramNotifDialogId);\n"
                "                } else if (colgramNotifDialogId > 0L) {\n"
                "                    push_user_id = colgramNotifDialogId;\n"
                "                } else {\n"
                "                    push_chat_id = -colgramNotifDialogId;\n"
                "                }\n"
                "            }\n"
                "        }\n",
            ),
        ],
        "LaunchActivity.handleIntent route colgram_dialog_id notification deep-link",
        marker='intent.getLongExtra("colgram_dialog_id", 0L)',
        eol_patch_fn=eol_patch_fn,
    )


def apply(repo_path: str, patch_file_fn=None, eol_patch_fn=None) -> None:
    """Apply CG24 Colgram Notification Center patches idempotently."""
    _patch_notifications_settings_activity(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_application_loader(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_chat_activity(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_launch_activity(repo_path, eol_patch_fn=eol_patch_fn)

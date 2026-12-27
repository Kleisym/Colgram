"""CG30 Modular Multi-Account Notifications Patches.

Eliminates all multi-account notification leaks and wires per-account mute controls
across Telegram's native notification, call, popup, account-switch, and cold-boot paths:

1. NotificationsController.java:
   - Single source of truth: isAccountNotificationAllowed(int) / isAccountNotificationAllowed()
     with cold-boot safe init of ColgramNotificationPrefs, UserConfig(0), UserConfig(account),
     and SharedConfig.showNotificationsForAllAccounts sync.
   - Non-destructive suppressAccountNotificationsNow() & syncAllAccountsNotificationsState()
     (cancels delay runnable/wakelock, account-scoped NotificationRepeat alarm, OS/wear/bubble
     notifications, popupMessages, ColgramNotificationCenter, and active VoIP pre/group notifs
     WITHOUT destroying pushMessages/storyPushMessages, then refreshes badge).
   - Gates processNewMessages (VoIPGroupNotification.request, playInChatSound, popupMessages),
     processDialogsUpdateRead & scheduleNotificationDelay (no 10s wakelock burn),
     showOrUpdateNotification (non-destructive hide when policy-blocked),
     scheduleNotificationRepeat (account-scoped PendingIntent requestCode),
     repeatNotificationMaybe, forceShowPopupForReply, getTotalAllUnreadCount (also fixing
     MessagesController.getInstance(a).getChat), and cleanup() (preserving "AllAccounts" on slot 0).
2. NotificationsSettingsActivity.java:
   - Dynamic updateAccountRows() called on onFragmentCreate(), onResume(), and global
     activeAccountChanged observer (removed in onFragmentDestroy()).
   - Privacy-strict per-account TextCheckCell rows sorted with selectedAccount first (never
     rendering raw phone numbers), dimming non-selected rows when AllAccounts is OFF while
     keeping them clickable, resetting alpha at top of case 1, early return in onItemClick,
     and preserving "AllAccounts" on resetNotificationsRow for account 0.
3. ApplicationLoader.java:
   - Early ColgramNotificationPrefs.init(...) in onCreate() and UserConfig(0).loadConfig()
     in startPushService().
4. SharedConfig.java:
   - One-time legacy "AllAccounts" migration & sync with ColgramNotificationPrefs in loadConfig().
5. LaunchActivity.java, ExternalActionActivity.java, MessagesController.java:
   - Invoke NotificationsController.syncAllAccountsNotificationsState() on every selectedAccount change.
   - Gate MessagesController TL_updatePhoneCall -> phoneCallRequested on isAccountNotificationAllowed
     (skip silently without sending BUSY so other devices can still answer).
6. PushListenerController.java:
   - Gate VoIPGroupNotification.request(...) on NotificationsController.isAccountNotificationAllowed.
7. PopupNotificationActivity.java:
   - Filter popupMessages / popupReplyMessages by NotificationsController.isAccountNotificationAllowed.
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
    marker: str = "",
    patch_file_eol: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    """Apply the first matching (anchor, replacement) pair with EOL preservation and 2-pass idempotency."""
    if not os.path.isfile(filepath):
        return False
    norm, eol = _read_norm(filepath)
    if marker and marker in norm:
        return False
    for anchor, replacement in pairs:
        anchor_norm = anchor.replace("\r\n", "\n")
        repl_norm = replacement.replace("\r\n", "\n")
        if repl_norm and repl_norm in norm:
            return False
        if anchor_norm in norm:
            if patch_file_eol is not None:
                return bool(patch_file_eol(filepath, anchor, replacement, label))
            new_norm = norm.replace(anchor_norm, repl_norm, 1)
            return _write_if_changed(filepath, norm, new_norm, eol)
    if patch_file_eol is not None and pairs:
        return bool(patch_file_eol(filepath, pairs[0][0], pairs[0][1], label))
    raise RuntimeError(f"cg30_account_notifications_patches: anchor missing for {label} in {filepath}")


def _patch_notifications_controller(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "NotificationsController.java",
    )
    if not os.path.isfile(path):
        return

    # 1. Preserve "AllAccounts" in cleanup() when currentAccount == 0
    _patch_pairs(
        path,
        [
            (
                "            SharedPreferences preferences = getAccountInstance().getNotificationsSettings();\n"
                "            SharedPreferences.Editor editor = preferences.edit();\n"
                "            editor.clear();\n"
                "            editor.commit();\n",
                "            SharedPreferences preferences = getAccountInstance().getNotificationsSettings();\n"
                "            SharedPreferences.Editor editor = preferences.edit();\n"
                "            editor.clear();\n"
                "            if (currentAccount == 0) {\n"
                "                if (ApplicationLoader.applicationContext != null) {\n"
                "                    org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                }\n"
                "                editor.putBoolean(\"AllAccounts\", org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled());\n"
                "            }\n"
                "            editor.commit();\n",
            ),
        ],
        "NotificationsController.cleanup preserve AllAccounts on slot 0 (CG30)",
        marker='editor.putBoolean("AllAccounts", org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled());',
        patch_file_eol=patch_file_eol,
    )

    # 2. Gate forceShowPopupForReply() on isAccountNotificationAllowed()
    _patch_pairs(
        path,
        [
            (
                "    protected void forceShowPopupForReply() {\n"
                "        notificationsQueue.postRunnable(() -> {\n"
                "            ArrayList<MessageObject> popupArray = new ArrayList<>();\n",
                "    protected void forceShowPopupForReply() {\n"
                "        notificationsQueue.postRunnable(() -> {\n"
                "            if (!isAccountNotificationAllowed()) {\n"
                "                return;\n"
                "            }\n"
                "            ArrayList<MessageObject> popupArray = new ArrayList<>();\n",
            ),
        ],
        "NotificationsController.forceShowPopupForReply gate on account policy (CG30)",
        marker="protected void forceShowPopupForReply() {\n        notificationsQueue.postRunnable(() -> {\n            if (!isAccountNotificationAllowed()) {",
        patch_file_eol=patch_file_eol,
    )

    # 3. Gate processNewMessages() -> VoIPGroupNotification.request(...)
    _patch_pairs(
        path,
        [
            (
                "                        VoIPGroupNotification.request(ApplicationLoader.applicationContext, currentAccount, messageObject.getDialogId(), names.toString(), action.call_id, messageObject.getId(), action.video);\n"
                "                        messageObjects.remove(i);\n",
                "                        if (isAccountNotificationAllowed()) {\n"
                "                            VoIPGroupNotification.request(ApplicationLoader.applicationContext, currentAccount, messageObject.getDialogId(), names.toString(), action.call_id, messageObject.getId(), action.video);\n"
                "                        }\n"
                "                        messageObjects.remove(i);\n",
            ),
        ],
        "NotificationsController.processNewMessages gate VoIPGroupNotification.request (CG30)",
        marker="if (isAccountNotificationAllowed()) {\n                            VoIPGroupNotification.request(",
        patch_file_eol=patch_file_eol,
    )

    # 4. Gate processNewMessages() -> FCM replace addToPopupMessages
    _patch_pairs(
        path,
        [
            (
                "                        if (idxOld >= 0) {\n"
                "                            pushMessages.set(idxOld, messageObject);\n"
                "                            popup = addToPopupMessages(popupArrayAdd, messageObject, dialogId, isChannel, preferences);\n"
                "                        }\n",
                "                        if (idxOld >= 0) {\n"
                "                            pushMessages.set(idxOld, messageObject);\n"
                "                            if (isAccountNotificationAllowed()) {\n"
                "                                popup = addToPopupMessages(popupArrayAdd, messageObject, dialogId, isChannel, preferences);\n"
                "                            }\n"
                "                        }\n",
            ),
        ],
        "NotificationsController.processNewMessages gate FCM addToPopupMessages (CG30)",
        marker="pushMessages.set(idxOld, messageObject);\n                            if (isAccountNotificationAllowed()) {",
        patch_file_eol=patch_file_eol,
    )

    # 5. Gate processNewMessages() -> playInChatSound()
    _patch_pairs(
        path,
        [
            (
                "                if (dialogId == openedDialogId && ApplicationLoader.isScreenOn && !messageObject.isStoryReactionPush && !messageObject.isOauthPush) {\n"
                "                    if (!isFcm) {\n"
                "                        playInChatSound();\n"
                "                    }\n",
                "                if (dialogId == openedDialogId && ApplicationLoader.isScreenOn && !messageObject.isStoryReactionPush && !messageObject.isOauthPush) {\n"
                "                    if (!isFcm && isAccountNotificationAllowed()) {\n"
                "                        playInChatSound();\n"
                "                    }\n",
            ),
        ],
        "NotificationsController.processNewMessages gate playInChatSound (CG30)",
        marker="if (!isFcm && isAccountNotificationAllowed()) {\n                        playInChatSound();",
        patch_file_eol=patch_file_eol,
    )

    # 6. Gate processNewMessages() -> addToPopupMessages
    _patch_pairs(
        path,
        [
            (
                "                if (value) {\n"
                "                    if (!isFcm) {\n"
                "                        popup = addToPopupMessages(popupArrayAdd, messageObject, dialogId, isChannel, preferences);\n"
                "                    }\n",
                "                if (value) {\n"
                "                    if (!isFcm && isAccountNotificationAllowed()) {\n"
                "                        popup = addToPopupMessages(popupArrayAdd, messageObject, dialogId, isChannel, preferences);\n"
                "                    }\n",
            ),
        ],
        "NotificationsController.processNewMessages gate addToPopupMessages (CG30)",
        marker="if (!isFcm && isAccountNotificationAllowed()) {\n                        popup = addToPopupMessages(",
        patch_file_eol=patch_file_eol,
    )

    # 7. Gate processNewMessages() -> PopupNotificationActivity launch
    _patch_pairs(
        path,
        [
            (
                "            if (!popupArrayAdd.isEmpty() && !AndroidUtilities.needShowPasscode() && !SharedConfig.isWaitingForPasscodeEnter) {\n"
                "                int popupFinal = popup;\n",
                "            if (!popupArrayAdd.isEmpty() && isAccountNotificationAllowed() && !AndroidUtilities.needShowPasscode() && !SharedConfig.isWaitingForPasscodeEnter) {\n"
                "                int popupFinal = popup;\n",
            ),
        ],
        "NotificationsController.processNewMessages gate PopupNotificationActivity launch (CG30)",
        marker="if (!popupArrayAdd.isEmpty() && isAccountNotificationAllowed() && !AndroidUtilities.needShowPasscode()",
        patch_file_eol=patch_file_eol,
    )

    # 8. Gate processDialogsUpdateRead() -> skip scheduleNotificationDelay when blocked
    _patch_pairs(
        path,
        [
            (
                "            if (old_unread_count != total_unread_count) {\n"
                "                if (!notifyCheck) {\n"
                "                    delayedPushMessages.clear();\n"
                "                    showOrUpdateNotification(notifyCheck);\n"
                "                } else {\n"
                "                    scheduleNotificationDelay(lastOnlineFromOtherDevice > getConnectionsManager().getCurrentTime());\n"
                "                }\n"
                "                int pushDialogsCount = pushDialogs.size();\n"
                "                AndroidUtilities.runOnUIThread(() -> {\n"
                "                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.notificationsCountUpdated, currentAccount);\n"
                "                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadCounterChanged, pushDialogsCount);\n"
                "                });\n"
                "            }\n"
                "            notifyCheck = false;\n"
                "            if (showBadgeNumber) {\n"
                "                setBadge(getTotalAllUnreadCount());\n"
                "            }\n"
                "        });\n"
                "    }\n"
                "\n"
                "    public void processLoadedUnreadMessages(",
                "            if (old_unread_count != total_unread_count) {\n"
                "                if (!isAccountNotificationAllowed()) {\n"
                "                    delayedPushMessages.clear();\n"
                "                    hideNotificationsInternal();\n"
                "                } else if (!notifyCheck) {\n"
                "                    delayedPushMessages.clear();\n"
                "                    showOrUpdateNotification(notifyCheck);\n"
                "                } else {\n"
                "                    scheduleNotificationDelay(lastOnlineFromOtherDevice > getConnectionsManager().getCurrentTime());\n"
                "                }\n"
                "                int pushDialogsCount = pushDialogs.size();\n"
                "                AndroidUtilities.runOnUIThread(() -> {\n"
                "                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.notificationsCountUpdated, currentAccount);\n"
                "                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadCounterChanged, pushDialogsCount);\n"
                "                });\n"
                "            }\n"
                "            notifyCheck = false;\n"
                "            if (showBadgeNumber) {\n"
                "                setBadge(getTotalAllUnreadCount());\n"
                "            }\n"
                "        });\n"
                "    }\n"
                "\n"
                "    public void processLoadedUnreadMessages(",
            ),
        ],
        "NotificationsController.processDialogsUpdateRead skip scheduleNotificationDelay when blocked (CG30)",
        marker="if (old_unread_count != total_unread_count) {\n                if (!isAccountNotificationAllowed()) {\n                    delayedPushMessages.clear();\n                    hideNotificationsInternal();",
        patch_file_eol=patch_file_eol,
    )

    # 9. Fix getTotalAllUnreadCount(): use isAccountNotificationAllowed(a) + MessagesController.getInstance(a).getChat(...)
    _patch_pairs(
        path,
        [
            (
                "    private int getTotalAllUnreadCount() {\n"
                "        int count = 0;\n"
                "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "            if (!UserConfig.getInstance(a).isClientActivated()) {\n"
                "                continue;\n"
                "            }\n"
                "            if (!SharedConfig.showNotificationsForAllAccounts && UserConfig.selectedAccount != a) {\n"
                "                continue;\n"
                "            }\n"
                "\n"
                "            final NotificationsController controller = getInstance(a);\n"
                "            if (!controller.showBadgeNumber) {\n"
                "                continue;\n"
                "            }\n"
                "\n"
                "            if (controller.showBadgeMessages) {\n"
                "                if (controller.showBadgeMuted) {\n"
                "                    try {\n"
                "                        final ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(MessagesController.getInstance(a).allDialogs);\n"
                "                        for (int i = 0, N = dialogs.size(); i < N; i++) {\n"
                "                            TLRPC.Dialog dialog = dialogs.get(i);\n"
                "                            if (dialog != null && DialogObject.isChatDialog(dialog.id)) {\n"
                "                                TLRPC.Chat chat = getMessagesController().getChat(-dialog.id);\n"
                "                                if (ChatObject.isNotInChat(chat) || ChatObject.isCommunity(chat)) {\n"
                "                                    continue;\n"
                "                                }\n"
                "                            }\n"
                "                            if (dialog != null) {\n"
                "                                count += MessagesController.getInstance(a).getDialogUnreadCount(dialog);\n"
                "                            }\n"
                "                        }\n"
                "                    } catch (Exception e) {\n"
                "                        FileLog.e(e);\n"
                "                    }\n"
                "                } else {\n"
                "                    count += controller.total_unread_count;\n"
                "                }\n"
                "            } else {\n"
                "                if (controller.showBadgeMuted) {\n"
                "                    try {\n"
                "                        for (int i = 0, N = MessagesController.getInstance(a).allDialogs.size(); i < N; i++) {\n"
                "                            TLRPC.Dialog dialog = MessagesController.getInstance(a).allDialogs.get(i);\n"
                "                            if (DialogObject.isChatDialog(dialog.id)) {\n"
                "                                TLRPC.Chat chat = getMessagesController().getChat(-dialog.id);\n"
                "                                if (ChatObject.isNotInChat(chat) || ChatObject.isCommunity(chat)) {\n"
                "                                    continue;\n"
                "                                }\n"
                "                            }\n",
                "    private int getTotalAllUnreadCount() {\n"
                "        int count = 0;\n"
                "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "            if (!UserConfig.getInstance(a).isClientActivated()) {\n"
                "                continue;\n"
                "            }\n"
                "            if (!isAccountNotificationAllowed(a)) {\n"
                "                continue;\n"
                "            }\n"
                "\n"
                "            final NotificationsController controller = getInstance(a);\n"
                "            if (!controller.showBadgeNumber) {\n"
                "                continue;\n"
                "            }\n"
                "\n"
                "            if (controller.showBadgeMessages) {\n"
                "                if (controller.showBadgeMuted) {\n"
                "                    try {\n"
                "                        final ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(MessagesController.getInstance(a).allDialogs);\n"
                "                        for (int i = 0, N = dialogs.size(); i < N; i++) {\n"
                "                            TLRPC.Dialog dialog = dialogs.get(i);\n"
                "                            if (dialog != null && DialogObject.isChatDialog(dialog.id)) {\n"
                "                                TLRPC.Chat chat = MessagesController.getInstance(a).getChat(-dialog.id);\n"
                "                                if (ChatObject.isNotInChat(chat) || ChatObject.isCommunity(chat)) {\n"
                "                                    continue;\n"
                "                                }\n"
                "                            }\n"
                "                            if (dialog != null) {\n"
                "                                count += MessagesController.getInstance(a).getDialogUnreadCount(dialog);\n"
                "                            }\n"
                "                        }\n"
                "                    } catch (Exception e) {\n"
                "                        FileLog.e(e);\n"
                "                    }\n"
                "                } else {\n"
                "                    count += controller.total_unread_count;\n"
                "                }\n"
                "            } else {\n"
                "                if (controller.showBadgeMuted) {\n"
                "                    try {\n"
                "                        for (int i = 0, N = MessagesController.getInstance(a).allDialogs.size(); i < N; i++) {\n"
                "                            TLRPC.Dialog dialog = MessagesController.getInstance(a).allDialogs.get(i);\n"
                "                            if (DialogObject.isChatDialog(dialog.id)) {\n"
                "                                TLRPC.Chat chat = MessagesController.getInstance(a).getChat(-dialog.id);\n"
                "                                if (ChatObject.isNotInChat(chat) || ChatObject.isCommunity(chat)) {\n"
                "                                    continue;\n"
                "                                }\n"
                "                            }\n",
            ),
        ],
        "NotificationsController.getTotalAllUnreadCount policy gate and per-account getChat fix (CG30)",
        marker="if (!isAccountNotificationAllowed(a)) {\n                continue;\n            }",
        patch_file_eol=patch_file_eol,
    )

    # 10. scheduleNotificationRepeat(): account-scoped PendingIntent requestCode + policy gate
    _patch_pairs(
        path,
        [
            (
                "    private void scheduleNotificationRepeat() {\n"
                "        try {\n"
                "            Intent intent = new Intent(ApplicationLoader.applicationContext, NotificationRepeat.class);\n"
                "            intent.putExtra(\"currentAccount\", currentAccount);\n"
                "            PendingIntent pintent = PendingIntent.getService(ApplicationLoader.applicationContext, 0, intent, PendingIntent.FLAG_MUTABLE);\n"
                "            SharedPreferences preferences = getAccountInstance().getNotificationsSettings();\n"
                "            int minutes = preferences.getInt(\"repeat_messages\", 60);\n"
                "            if (minutes > 0 && personalCount > 0) {\n"
                "                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + minutes * 60 * 1000, pintent);\n"
                "            } else {\n"
                "                alarmManager.cancel(pintent);\n"
                "            }\n"
                "        } catch (Exception e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "    }\n",
                "    private void scheduleNotificationRepeat() {\n"
                "        try {\n"
                "            Intent intent = new Intent(ApplicationLoader.applicationContext, NotificationRepeat.class);\n"
                "            intent.putExtra(\"currentAccount\", currentAccount);\n"
                "            PendingIntent pintent = PendingIntent.getService(ApplicationLoader.applicationContext, currentAccount, intent, PendingIntent.FLAG_MUTABLE);\n"
                "            if (!isAccountNotificationAllowed()) {\n"
                "                alarmManager.cancel(pintent);\n"
                "                return;\n"
                "            }\n"
                "            SharedPreferences preferences = getAccountInstance().getNotificationsSettings();\n"
                "            int minutes = preferences.getInt(\"repeat_messages\", 60);\n"
                "            if (minutes > 0 && personalCount > 0) {\n"
                "                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + minutes * 60 * 1000, pintent);\n"
                "            } else {\n"
                "                alarmManager.cancel(pintent);\n"
                "            }\n"
                "        } catch (Exception e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "    }\n",
            ),
        ],
        "NotificationsController.scheduleNotificationRepeat account-scoped requestCode and gate (CG30)",
        marker="PendingIntent.getService(ApplicationLoader.applicationContext, currentAccount, intent, PendingIntent.FLAG_MUTABLE);",
        patch_file_eol=patch_file_eol,
    )

    # 11. Inject isAccountNotificationAllowed, suppressAccountNotificationsNow, syncAllAccountsNotificationsState
    _patch_pairs(
        path,
        [
            (
                "    public void hideNotifications() {\n"
                "        notificationsQueue.postRunnable(() -> {\n"
                "            notificationManager.cancel(notificationId);\n"
                "            lastWearNotifiedMessageId.clear();\n"
                "            for (int a = 0; a < wearNotificationsIds.size(); a++) {\n"
                "                notificationManager.cancel(wearNotificationsIds.valueAt(a));\n"
                "            }\n"
                "            wearNotificationsIds.clear();\n"
                "        });\n"
                "    }\n",
                "    public static boolean isAccountNotificationAllowed(int account) {\n"
                "        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
                "            return false;\n"
                "        }\n"
                "        try {\n"
                "            if (ApplicationLoader.applicationContext != null) {\n"
                "                org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "            }\n"
                "            UserConfig uc0 = UserConfig.getInstance(0);\n"
                "            if (!uc0.isConfigLoaded()) {\n"
                "                uc0.loadConfig();\n"
                "            }\n"
                "            UserConfig uc = UserConfig.getInstance(account);\n"
                "            if (!uc.isConfigLoaded()) {\n"
                "                uc.loadConfig();\n"
                "            }\n"
                "            SharedConfig.loadConfig();\n"
                "            SharedConfig.showNotificationsForAllAccounts =\n"
                "                    org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled();\n"
                "            return org.colgram.core.ColgramNotificationPrefs.shouldAllowAccountNotifications(\n"
                "                    account, UserConfig.selectedAccount, uc.getClientUserId());\n"
                "        } catch (Throwable e) {\n"
                "            FileLog.e(e);\n"
                "            return SharedConfig.showNotificationsForAllAccounts || UserConfig.selectedAccount == account;\n"
                "        }\n"
                "    }\n"
                "\n"
                "    public boolean isAccountNotificationAllowed() {\n"
                "        return isAccountNotificationAllowed(currentAccount);\n"
                "    }\n"
                "\n"
                "    private void cancelNotificationRepeatAlarmInternal() {\n"
                "        try {\n"
                "            if (alarmManager != null && ApplicationLoader.applicationContext != null) {\n"
                "                Intent intent = new Intent(ApplicationLoader.applicationContext, NotificationRepeat.class);\n"
                "                intent.putExtra(\"currentAccount\", currentAccount);\n"
                "                PendingIntent pintent = PendingIntent.getService(\n"
                "                        ApplicationLoader.applicationContext,\n"
                "                        currentAccount,\n"
                "                        intent,\n"
                "                        PendingIntent.FLAG_MUTABLE);\n"
                "                alarmManager.cancel(pintent);\n"
                "            }\n"
                "        } catch (Throwable e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "    }\n"
                "\n"
                "    private void hideNotificationsInternal() {\n"
                "        try {\n"
                "            if (notificationDelayRunnable != null) {\n"
                "                notificationsQueue.cancelRunnable(notificationDelayRunnable);\n"
                "            }\n"
                "            if (notificationDelayWakelock != null && notificationDelayWakelock.isHeld()) {\n"
                "                notificationDelayWakelock.release();\n"
                "            }\n"
                "        } catch (Throwable e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "        cancelNotificationRepeatAlarmInternal();\n"
                "        try {\n"
                "            if (notificationManager != null) {\n"
                "                notificationManager.cancel(notificationId);\n"
                "                for (int a = 0; a < wearNotificationsIds.size(); a++) {\n"
                "                    notificationManager.cancel(wearNotificationsIds.valueAt(a));\n"
                "                }\n"
                "            }\n"
                "            lastWearNotifiedMessageId.clear();\n"
                "            wearNotificationsIds.clear();\n"
                "        } catch (Throwable e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "        try {\n"
                "            org.colgram.core.ColgramNotificationCenter.cancelNotificationsForAccount(\n"
                "                    ApplicationLoader.applicationContext, currentAccount);\n"
                "        } catch (Throwable e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "        AndroidUtilities.runOnUIThread(() -> {\n"
                "            boolean changed = false;\n"
                "            if (!popupMessages.isEmpty()) {\n"
                "                popupMessages.clear();\n"
                "                changed = true;\n"
                "            }\n"
                "            if (!popupReplyMessages.isEmpty()) {\n"
                "                popupReplyMessages.clear();\n"
                "                changed = true;\n"
                "            }\n"
                "            if (changed) {\n"
                "                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.pushMessagesUpdated);\n"
                "            }\n"
                "            try {\n"
                "                if (ApplicationLoader.applicationContext != null) {\n"
                "                    VoIPGroupNotification.State groupState = VoIPGroupNotification.currentState;\n"
                "                    if (groupState != null) {\n"
                "                        VoIPGroupNotification.hide(ApplicationLoader.applicationContext, currentAccount, groupState.msg_id);\n"
                "                    }\n"
                "                    Intent pendingVoip = org.telegram.messenger.voip.VoIPPreNotificationService.pendingVoIP;\n"
                "                    if (pendingVoip != null && pendingVoip.getIntExtra(\"account\", -1) == currentAccount) {\n"
                "                        org.telegram.messenger.voip.VoIPPreNotificationService.dismiss(ApplicationLoader.applicationContext, false);\n"
                "                    }\n"
                "                }\n"
                "            } catch (Throwable e) {\n"
                "                FileLog.e(e);\n"
                "            }\n"
                "        });\n"
                "    }\n"
                "\n"
                "    public void suppressAccountNotificationsNow() {\n"
                "        notificationsQueue.postRunnable(this::hideNotificationsInternal);\n"
                "    }\n"
                "\n"
                "    public static void syncAllAccountsNotificationsState() {\n"
                "        try {\n"
                "            if (ApplicationLoader.applicationContext != null) {\n"
                "                org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "            }\n"
                "            SharedConfig.loadConfig();\n"
                "            SharedConfig.showNotificationsForAllAccounts =\n"
                "                    org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled();\n"
                "            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                UserConfig uc = UserConfig.getInstance(a);\n"
                "                if (!uc.isConfigLoaded()) {\n"
                "                    uc.loadConfig();\n"
                "                }\n"
                "                if (!uc.isClientActivated()) {\n"
                "                    continue;\n"
                "                }\n"
                "                NotificationsController nc = getInstance(a);\n"
                "                if (isAccountNotificationAllowed(a)) {\n"
                "                    nc.showNotifications();\n"
                "                } else {\n"
                "                    nc.suppressAccountNotificationsNow();\n"
                "                }\n"
                "            }\n"
                "            int badgeAcc = UserConfig.selectedAccount;\n"
                "            if (badgeAcc < 0 || badgeAcc >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
                "                badgeAcc = 0;\n"
                "            }\n"
                "            if (UserConfig.getInstance(badgeAcc).isClientActivated()) {\n"
                "                getInstance(badgeAcc).updateBadge();\n"
                "            }\n"
                "        } catch (Throwable e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "    }\n"
                "\n"
                "    public void hideNotifications() {\n"
                "        notificationsQueue.postRunnable(() -> {\n"
                "            notificationManager.cancel(notificationId);\n"
                "            lastWearNotifiedMessageId.clear();\n"
                "            for (int a = 0; a < wearNotificationsIds.size(); a++) {\n"
                "                notificationManager.cancel(wearNotificationsIds.valueAt(a));\n"
                "            }\n"
                "            wearNotificationsIds.clear();\n"
                "        });\n"
                "    }\n",
            ),
        ],
        "NotificationsController add account notification policy and sync helpers (CG30)",
        marker="public static void syncAllAccountsNotificationsState()",
        patch_file_eol=patch_file_eol,
    )
    # 11b. Upgrade older syncAllAccountsNotificationsState() bodies in-place to skip unactivated slots (CG33)
    _patch_pairs(
        path,
        [
            (
                "            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                UserConfig uc = UserConfig.getInstance(a);\n"
                "                if (!uc.isConfigLoaded()) {\n"
                "                    uc.loadConfig();\n"
                "                }\n"
                "                NotificationsController nc = getInstance(a);\n"
                "                if (uc.isClientActivated() && isAccountNotificationAllowed(a)) {\n"
                "                    nc.showNotifications();\n"
                "                } else {\n"
                "                    nc.suppressAccountNotificationsNow();\n"
                "                }\n"
                "            }\n"
                "            int badgeAcc = UserConfig.selectedAccount;\n"
                "            if (badgeAcc < 0 || badgeAcc >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
                "                badgeAcc = 0;\n"
                "            }\n"
                "            getInstance(badgeAcc).updateBadge();\n",
                "            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                UserConfig uc = UserConfig.getInstance(a);\n"
                "                if (!uc.isConfigLoaded()) {\n"
                "                    uc.loadConfig();\n"
                "                }\n"
                "                if (!uc.isClientActivated()) {\n"
                "                    continue;\n"
                "                }\n"
                "                NotificationsController nc = getInstance(a);\n"
                "                if (isAccountNotificationAllowed(a)) {\n"
                "                    nc.showNotifications();\n"
                "                } else {\n"
                "                    nc.suppressAccountNotificationsNow();\n"
                "                }\n"
                "            }\n"
                "            int badgeAcc = UserConfig.selectedAccount;\n"
                "            if (badgeAcc < 0 || badgeAcc >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
                "                badgeAcc = 0;\n"
                "            }\n"
                "            if (UserConfig.getInstance(badgeAcc).isClientActivated()) {\n"
                "                getInstance(badgeAcc).updateBadge();\n"
                "            }\n",
            ),
        ],
        "NotificationsController.syncAllAccountsNotificationsState skip unactivated slots (CG33)",
        marker="if (!uc.isClientActivated()) {\n                    continue;\n                }\n                NotificationsController nc = getInstance(a);",
        patch_file_eol=patch_file_eol,
    )

    # 12. Guard scheduleNotificationDelay() itself so no caller acquires 10s wakelock for blocked accounts
    _patch_pairs(
        path,
        [
            (
                "    private void scheduleNotificationDelay(boolean onlineReason) {\n"
                "        try {\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                "                FileLog.d(\"delay notification start, onlineReason = \" + onlineReason);\n"
                "            }\n",
                "    private void scheduleNotificationDelay(boolean onlineReason) {\n"
                "        if (!isAccountNotificationAllowed()) {\n"
                "            delayedPushMessages.clear();\n"
                "            hideNotificationsInternal();\n"
                "            return;\n"
                "        }\n"
                "        try {\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                "                FileLog.d(\"delay notification start, onlineReason = \" + onlineReason);\n"
                "            }\n",
            ),
        ],
        "NotificationsController.scheduleNotificationDelay guard against blocked account wakelock (CG30)",
        marker="private void scheduleNotificationDelay(boolean onlineReason) {\n        if (!isAccountNotificationAllowed()) {",
        patch_file_eol=patch_file_eol,
    )

    # 13. Gate repeatNotificationMaybe() on isAccountNotificationAllowed()
    _patch_pairs(
        path,
        [
            (
                "    protected void repeatNotificationMaybe() {\n"
                "        notificationsQueue.postRunnable(() -> {\n"
                "            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);\n",
                "    protected void repeatNotificationMaybe() {\n"
                "        notificationsQueue.postRunnable(() -> {\n"
                "            if (!isAccountNotificationAllowed()) {\n"
                "                hideNotificationsInternal();\n"
                "                return;\n"
                "            }\n"
                "            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);\n",
            ),
        ],
        "NotificationsController.repeatNotificationMaybe gate on account policy (CG30)",
        marker="protected void repeatNotificationMaybe() {\n        notificationsQueue.postRunnable(() -> {\n            if (!isAccountNotificationAllowed()) {",
        patch_file_eol=patch_file_eol,
    )

    # 14. showOrUpdateNotification(): non-destructive hide when blocked by policy
    _patch_pairs(
        path,
        [
            (
                "    private void showOrUpdateNotification(boolean notifyAboutLast) {\n"
                "        if (!getUserConfig().isClientActivated() || pushMessages.isEmpty() && storyPushMessages.isEmpty() || !SharedConfig.showNotificationsForAllAccounts && currentAccount != UserConfig.selectedAccount) {\n"
                "            dismissNotification();\n"
                "            return;\n"
                "        }\n",
                "    private void showOrUpdateNotification(boolean notifyAboutLast) {\n"
                "        if (!getUserConfig().isClientActivated() || pushMessages.isEmpty() && storyPushMessages.isEmpty()) {\n"
                "            dismissNotification();\n"
                "            return;\n"
                "        }\n"
                "        if (!isAccountNotificationAllowed()) {\n"
                "            hideNotificationsInternal();\n"
                "            return;\n"
                "        }\n",
            ),
        ],
        "NotificationsController.showOrUpdateNotification non-destructive hide on account policy (CG30)",
        marker="if (!getUserConfig().isClientActivated() || pushMessages.isEmpty() && storyPushMessages.isEmpty()) {\n            dismissNotification();\n            return;\n        }\n        if (!isAccountNotificationAllowed()) {",
        patch_file_eol=patch_file_eol,
    )


def _patch_notifications_settings_activity(repo_path: str, patch_file_eol=None) -> None:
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

    # 1. Declare dynamic per-account row indices & slot cache
    _patch_pairs(
        path,
        [
            (
                "    private int accountsSectionRow;\n"
                "    @Keep\n"
                "    private int accountsAllRow;\n"
                "    private int accountsInfoRow;\n",
                "    private int accountsSectionRow;\n"
                "    @Keep\n"
                "    private int accountsAllRow;\n"
                "    private int accountsStartRow;\n"
                "    private int accountsEndRow;\n"
                "    private int accountsInfoRow;\n"
                "    private final ArrayList<Integer> colgramAccountSlots = new ArrayList<>();\n",
            ),
        ],
        "NotificationsSettingsActivity declare per-account notification rows (CG30)",
        marker="private final ArrayList<Integer> colgramAccountSlots = new ArrayList<>();",
        patch_file_eol=patch_file_eol,
    )

    # 2. Extract dynamic updateAccountRows() and add global activeAccountChanged observer
    update_rows_prefix = (
        "        updateAccountRows();\n"
        "\n"
        "        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.notificationsSettingsUpdated);\n"
        "        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.activeAccountChanged);\n"
        "\n"
        "        getMessagesController().reloadReactionsNotifySettings();\n"
        "\n"
        "        return super.onFragmentCreate();\n"
        "    }\n"
        "\n"
        "    private void updateAccountRows() {\n"
        "        rowCount = 0;\n"
        "        colgramAccountSlots.clear();\n"
        "        ArrayList<Integer> activeSlots = new ArrayList<>();\n"
        "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
        "            UserConfig uc = UserConfig.getInstance(a);\n"
        "            if (!uc.isConfigLoaded()) {\n"
        "                uc.loadConfig();\n"
        "            }\n"
        "            if (uc.isClientActivated()) {\n"
        "                activeSlots.add(a);\n"
        "            }\n"
        "        }\n"
        "        try {\n"
        "            Context sortCtx = getParentActivity() != null ? getParentActivity() : ApplicationLoader.applicationContext;\n"
        "            if (sortCtx != null && activeSlots.size() > 1) {\n"
        "                activeSlots = ColgramAccountSwitcherHelper.sortActiveSlots(sortCtx, activeSlots);\n"
        "            }\n"
        "        } catch (Throwable ignored) {\n"
        "        }\n"
        "        if (activeSlots.contains(UserConfig.selectedAccount)) {\n"
        "            colgramAccountSlots.add(UserConfig.selectedAccount);\n"
        "        }\n"
        "        for (int i = 0; i < activeSlots.size(); i++) {\n"
        "            int slot = activeSlots.get(i);\n"
        "            if (slot != UserConfig.selectedAccount) {\n"
        "                colgramAccountSlots.add(slot);\n"
        "            }\n"
        "        }\n"
        "        if (!colgramAccountSlots.isEmpty()) {\n"
        "            accountsSectionRow = rowCount++;\n"
        "            if (colgramAccountSlots.size() > 1) {\n"
        "                accountsAllRow = rowCount++;\n"
        "            } else {\n"
        "                accountsAllRow = -1;\n"
        "            }\n"
        "            accountsStartRow = rowCount;\n"
        "            rowCount += colgramAccountSlots.size();\n"
        "            accountsEndRow = rowCount;\n"
        "            accountsInfoRow = rowCount++;\n"
        "        } else {\n"
        "            accountsSectionRow = -1;\n"
        "            accountsAllRow = -1;\n"
        "            accountsStartRow = -1;\n"
        "            accountsEndRow = -1;\n"
        "            accountsInfoRow = -1;\n"
        "        }\n"
    )

    middle_rows_common = (
        "\n"
        "        notificationsSectionRow = rowCount++;\n"
        "        privateRow = rowCount++;\n"
        "        groupRow = rowCount++;\n"
        "        channelsRow = rowCount++;\n"
        "        storiesRow = rowCount++;\n"
        "        reactionsRow = rowCount++;\n"
        "        notificationsSection2Row = rowCount++;\n"
        "\n"
        "        callsSectionRow = rowCount++;\n"
        "        callsVibrateRow = rowCount++;\n"
        "        callsRingtoneRow = rowCount++;\n"
        "        eventsSection2Row = rowCount++;\n"
        "\n"
        "        badgeNumberSection = rowCount++;\n"
        "        badgeNumberShowRow = rowCount++;\n"
        "        badgeNumberMutedRow = rowCount++;\n"
        "        badgeNumberMessagesRow = rowCount++;\n"
        "        badgeNumberSection2Row = rowCount++;\n"
        "\n"
        "        inappSectionRow = rowCount++;\n"
        "        inappSoundRow = rowCount++;\n"
        "        inappVibrateRow = rowCount++;\n"
        "        inappPreviewRow = rowCount++;\n"
        "        inchatSoundRow = rowCount++;\n"
        "        if (Build.VERSION.SDK_INT >= 21) {\n"
        "            inappPriorityRow = rowCount++;\n"
        "        } else {\n"
        "            inappPriorityRow = -1;\n"
        "        }\n"
        "        callsSection2Row = rowCount++;\n"
        "\n"
        "        eventsSectionRow = rowCount++;\n"
        "        contactJoinedRow = rowCount++;\n"
        "        pinnedMessageRow = rowCount++;\n"
        "        otherSection2Row = rowCount++;\n"
        "\n"
        "        otherSectionRow = rowCount++;\n"
    )

    tail_rows_common = (
        "        notificationsServiceRow = rowCount++;\n"
        "        notificationsServiceConnectionRow = rowCount++;\n"
        "        androidAutoAlertRow = -1;\n"
        "        repeatRow = rowCount++;\n"
        "        resetSection2Row = rowCount++;\n"
        "        resetSectionRow = rowCount++;\n"
        "        resetNotificationsRow = rowCount++;\n"
        "        resetNotificationsSectionRow = rowCount++;\n"
    )

    stock_accounts_block = (
        "        if (UserConfig.getActivatedAccountsCount() > 1) {\n"
        "            accountsSectionRow = rowCount++;\n"
        "            accountsAllRow = rowCount++;\n"
        "            accountsInfoRow = rowCount++;\n"
        "        } else {\n"
        "            accountsSectionRow = -1;\n"
        "            accountsAllRow = -1;\n"
        "            accountsInfoRow = -1;\n"
        "        }\n"
    )

    on_fragment_create_tail_weak = (
        "\n"
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.notificationsSettingsUpdated);\n"
        "\n"
        "        getMessagesController().reloadReactionsNotifySettings();\n"
        "\n"
        "        return super.onFragmentCreate();\n"
        "    }\n"
    )

    on_fragment_create_tail = (
        "\n"
        "        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.notificationsSettingsUpdated);\n"
        "\n"
        "        getMessagesController().reloadReactionsNotifySettings();\n"
        "\n"
        "        return super.onFragmentCreate();\n"
        "    }\n"
    )

    colgram_extra_rows = (
        "        colgramNotificationsRow = rowCount++;\n"
        "        colgramAutoReplyRow = rowCount++;\n"
    )

    update_rows_prefix_weak = update_rows_prefix.replace(
        "NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.notificationsSettingsUpdated);",
        "NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.notificationsSettingsUpdated);",
    )

    _patch_pairs(
        path,
        [
            (
                stock_accounts_block + middle_rows_common + colgram_extra_rows + tail_rows_common + on_fragment_create_tail_weak,
                update_rows_prefix_weak + middle_rows_common + colgram_extra_rows + tail_rows_common + "    }\n",
            ),
            (
                stock_accounts_block + middle_rows_common + tail_rows_common + on_fragment_create_tail_weak,
                update_rows_prefix_weak + middle_rows_common + tail_rows_common + "    }\n",
            ),
            (
                stock_accounts_block + middle_rows_common + colgram_extra_rows + tail_rows_common + on_fragment_create_tail,
                update_rows_prefix + middle_rows_common + colgram_extra_rows + tail_rows_common + "    }\n",
            ),
            (
                stock_accounts_block + middle_rows_common + tail_rows_common + on_fragment_create_tail,
                update_rows_prefix + middle_rows_common + tail_rows_common + "    }\n",
            ),
        ],
        "NotificationsSettingsActivity dynamic updateAccountRows and global observer (CG30)",
        marker="private void updateAccountRows()",
        patch_file_eol=patch_file_eol,
    )

    # 3. Remove global activeAccountChanged observer in onFragmentDestroy()
    _patch_pairs(
        path,
        [
            (
                "    @Override\n"
                "    public void onFragmentDestroy() {\n"
                "        super.onFragmentDestroy();\n"
                "        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.notificationsSettingsUpdated);\n"
                "    }\n",
                "    @Override\n"
                "    public void onFragmentDestroy() {\n"
                "        super.onFragmentDestroy();\n"
                "        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.notificationsSettingsUpdated);\n"
                "        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.activeAccountChanged);\n"
                "    }\n",
            ),
        ],
        "NotificationsSettingsActivity remove global activeAccountChanged observer (CG30)",
        marker="NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.activeAccountChanged);",
        patch_file_eol=patch_file_eol,
    )

    # 4. Preserve "AllAccounts" on resetNotificationsRow for account 0
    _patch_pairs(
        path,
        [
            (
                "                        SharedPreferences preferences = MessagesController.getNotificationsSettings(currentAccount);\n"
                "                        SharedPreferences.Editor editor = preferences.edit();\n"
                "                        editor.clear();\n"
                "                        editor.commit();\n",
                "                        SharedPreferences preferences = MessagesController.getNotificationsSettings(currentAccount);\n"
                "                        SharedPreferences.Editor editor = preferences.edit();\n"
                "                        editor.clear();\n"
                "                        if (currentAccount == 0) {\n"
                "                            if (ApplicationLoader.applicationContext != null) {\n"
                "                                org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                            }\n"
                "                            editor.putBoolean(\"AllAccounts\", org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled());\n"
                "                        }\n"
                "                        editor.commit();\n",
            ),
        ],
        "NotificationsSettingsActivity resetNotificationsRow preserve AllAccounts on slot 0 (CG30)",
        marker='editor.putBoolean("AllAccounts", org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled());',
        patch_file_eol=patch_file_eol,
    )

    # 5. Click handlers for accountsAllRow and per-account rows (with early return before line ~819!)
    _patch_pairs(
        path,
        [
            (
                "            } else if (position == accountsAllRow) {\n"
                "                SharedPreferences preferences = MessagesController.getGlobalNotificationsSettings();\n"
                "                enabled = preferences.getBoolean(\"AllAccounts\", true);\n"
                "                SharedPreferences.Editor editor = preferences.edit();\n"
                "                editor.putBoolean(\"AllAccounts\", !enabled);\n"
                "                editor.commit();\n"
                "                SharedConfig.showNotificationsForAllAccounts = !enabled;\n"
                "                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                    if (SharedConfig.showNotificationsForAllAccounts) {\n"
                "                        NotificationsController.getInstance(a).showNotifications();\n"
                "                    } else {\n"
                "                        if (a == currentAccount) {\n"
                "                            NotificationsController.getInstance(a).showNotifications();\n"
                "                        } else {\n"
                "                            NotificationsController.getInstance(a).hideNotifications();\n"
                "                        }\n"
                "                    }\n"
                "                }\n",
                "            } else if (position == accountsAllRow) {\n"
                "                if (ApplicationLoader.applicationContext != null) {\n"
                "                    org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                }\n"
                "                boolean next = !org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled();\n"
                "                org.colgram.core.ColgramNotificationPrefs.setAllAccountsNotificationsEnabled(next);\n"
                "                SharedPreferences preferences = MessagesController.getGlobalNotificationsSettings();\n"
                "                preferences.edit().putBoolean(\"AllAccounts\", next).commit();\n"
                "                SharedConfig.showNotificationsForAllAccounts = next;\n"
                "                NotificationsController.syncAllAccountsNotificationsState();\n"
                "                if (adapter != null && accountsAllRow >= 0 && accountsInfoRow >= accountsAllRow) {\n"
                "                    adapter.notifyItemRangeChanged(accountsAllRow, accountsInfoRow - accountsAllRow + 1);\n"
                "                }\n"
                "                return;\n"
                "            } else if (accountsStartRow >= 0 && position >= accountsStartRow && position < accountsEndRow) {\n"
                "                int idx = position - accountsStartRow;\n"
                "                if (idx >= 0 && idx < colgramAccountSlots.size()) {\n"
                "                    if (ApplicationLoader.applicationContext != null) {\n"
                "                        org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                    }\n"
                "                    int slot = colgramAccountSlots.get(idx);\n"
                "                    UserConfig uc = UserConfig.getInstance(slot);\n"
                "                    long uid = uc.getClientUserId();\n"
                "                    boolean next = !org.colgram.core.ColgramNotificationPrefs.isAccountNotificationsEnabled(uid, slot);\n"
                "                    org.colgram.core.ColgramNotificationPrefs.setAccountNotificationsEnabled(uid, slot, next);\n"
                "                    NotificationsController.syncAllAccountsNotificationsState();\n"
                "                    if (adapter != null) {\n"
                "                        adapter.notifyItemChanged(position);\n"
                "                        if (accountsInfoRow >= 0) {\n"
                "                            adapter.notifyItemChanged(accountsInfoRow);\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "                return;\n",
            ),
        ],
        "NotificationsSettingsActivity accountsAllRow and per-account click handlers (CG30)",
        marker="org.colgram.core.ColgramNotificationPrefs.setAccountNotificationsEnabled(uid, slot, next);",
        patch_file_eol=patch_file_eol,
    )

    # 6. Refresh dynamic account rows in onResume() and didReceivedNotification()
    _patch_pairs(
        path,
        [
            (
                "    @Override\n"
                "    public void onResume() {\n"
                "        super.onResume();\n"
                "        if (adapter != null) {\n"
                "            adapter.notifyDataSetChanged();\n"
                "        }\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    public void didReceivedNotification(int id, int account, Object... args) {\n"
                "        if (id == NotificationCenter.notificationsSettingsUpdated) {\n"
                "            adapter.notifyDataSetChanged();\n"
                "        }\n"
                "    }\n",
                "    @Override\n"
                "    public void onResume() {\n"
                "        super.onResume();\n"
                "        updateAccountRows();\n"
                "        if (adapter != null) {\n"
                "            adapter.notifyDataSetChanged();\n"
                "        }\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    public void didReceivedNotification(int id, int account, Object... args) {\n"
                "        if (id == NotificationCenter.notificationsSettingsUpdated) {\n"
                "            if (adapter != null) {\n"
                "                adapter.notifyDataSetChanged();\n"
                "            }\n"
                "        } else if (id == NotificationCenter.activeAccountChanged) {\n"
                "            updateAccountRows();\n"
                "            if (adapter != null) {\n"
                "                adapter.notifyDataSetChanged();\n"
                "            }\n"
                "        }\n"
                "    }\n",
            ),
        ],
        "NotificationsSettingsActivity refresh account rows on onResume and activeAccountChanged (CG30)",
        marker="else if (id == NotificationCenter.activeAccountChanged)",
        patch_file_eol=patch_file_eol,
    )

    # 7. Reset alpha at top of case 1 in onBindViewHolder
    _patch_pairs(
        path,
        [
            (
                "                case 1: {\n"
                "                    TextCheckCell checkCell = (TextCheckCell) holder.itemView;\n"
                "                    SharedPreferences preferences = MessagesController.getNotificationsSettings(currentAccount);\n",
                "                case 1: {\n"
                "                    holder.itemView.setAlpha(1f);\n"
                "                    TextCheckCell checkCell = (TextCheckCell) holder.itemView;\n"
                "                    SharedPreferences preferences = MessagesController.getNotificationsSettings(currentAccount);\n",
            ),
        ],
        "NotificationsSettingsActivity reset recycled TextCheckCell alpha in case 1 (CG30)",
        marker="case 1: {\n                    holder.itemView.setAlpha(1f);",
        patch_file_eol=patch_file_eol,
    )

    # 8. Bind accountsAllRow & privacy-strict per-account rows in case 1
    _patch_pairs(
        path,
        [
            (
                "                    } else if (position == accountsAllRow) {\n"
                "                        checkCell.setTextAndCheck(getString(\"AllAccounts\", R.string.AllAccounts), MessagesController.getGlobalNotificationsSettings().getBoolean(\"AllAccounts\", true), false);\n"
                "                    }\n",
                "                    } else if (position == accountsAllRow) {\n"
                "                        if (ApplicationLoader.applicationContext != null) {\n"
                "                            org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                        }\n"
                "                        boolean allOn = org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled();\n"
                "                        checkCell.setTextAndValueAndCheck(\n"
                "                                getString(\"AllAccounts\", R.string.AllAccounts),\n"
                "                                allOn ? \"Со всех включённых аккаунтов\" : \"Только текущий выбранный аккаунт\",\n"
                "                                allOn,\n"
                "                                false,\n"
                "                                !colgramAccountSlots.isEmpty());\n"
                "                    } else if (accountsStartRow >= 0 && position >= accountsStartRow && position < accountsEndRow) {\n"
                "                        int idx = position - accountsStartRow;\n"
                "                        if (idx >= 0 && idx < colgramAccountSlots.size()) {\n"
                "                            if (ApplicationLoader.applicationContext != null) {\n"
                "                                org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                            }\n"
                "                            int slot = colgramAccountSlots.get(idx);\n"
                "                            UserConfig uc = UserConfig.getInstance(slot);\n"
                "                            TLRPC.User user = uc.getCurrentUser();\n"
                "                            long uid = user != null ? user.id : uc.getClientUserId();\n"
                "                            String displayName = user != null ? org.telegram.messenger.UserObject.getUserName(user) : \"\";\n"
                "                            if (TextUtils.isEmpty(displayName)) {\n"
                "                                displayName = \"Аккаунт \" + (slot + 1);\n"
                "                            }\n"
                "                            if (user != null && user.bot) {\n"
                "                                displayName = displayName + \" · Бот\";\n"
                "                            }\n"
                "                            String username = user != null ? org.telegram.messenger.UserObject.getPublicUsername(user) : null;\n"
                "                            boolean allOn = org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled();\n"
                "                            boolean indivOn = org.colgram.core.ColgramNotificationPrefs.isAccountNotificationsEnabled(uid, slot);\n"
                "                            boolean isSelected = slot == UserConfig.selectedAccount;\n"
                "                            String status;\n"
                "                            if (isSelected) {\n"
                "                                status = indivOn ? \"Текущий аккаунт\" : \"Текущий аккаунт · отключён вручную\";\n"
                "                            } else if (allOn) {\n"
                "                                status = indivOn ? \"Уведомления включены\" : \"Отключён вручную\";\n"
                "                            } else {\n"
                "                                status = indivOn ? \"Приостановлено («Все аккаунты» выкл)\" : \"Отключён вручную\";\n"
                "                                holder.itemView.setAlpha(0.58f);\n"
                "                            }\n"
                "                            String subtitle = !TextUtils.isEmpty(username) ? (status + \" · @\" + username) : status;\n"
                "                            boolean divider = position < accountsEndRow - 1;\n"
                "                            checkCell.setTextAndValueAndCheck(displayName, subtitle, indivOn, false, divider);\n"
                "                        }\n"
                "                    }\n",
            ),
        ],
        "NotificationsSettingsActivity bind accountsAllRow and privacy-strict per-account rows (CG30)",
        marker="Приостановлено («Все аккаунты» выкл)",
        patch_file_eol=patch_file_eol,
    )

    # 9. Dynamic Russian info text for accountsInfoRow in case 6
    _patch_pairs(
        path,
        [
            (
                "                case 6: {\n"
                "                    TextInfoPrivacyCell textCell = (TextInfoPrivacyCell) holder.itemView;\n"
                "                    if (position == accountsInfoRow) {\n"
                "                        textCell.setText(getString(\"ShowNotificationsForInfo\", R.string.ShowNotificationsForInfo));\n"
                "                    }\n"
                "                    break;\n"
                "                }\n",
                "                case 6: {\n"
                "                    TextInfoPrivacyCell textCell = (TextInfoPrivacyCell) holder.itemView;\n"
                "                    if (position == accountsInfoRow) {\n"
                "                        if (ApplicationLoader.applicationContext != null) {\n"
                "                            org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                        }\n"
                "                        boolean allOn = org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled();\n"
                "                        if (colgramAccountSlots.size() <= 1) {\n"
                "                            textCell.setText(\"Отключение переключателя полностью заглушает сообщения, звонки, всплывающие окна и события Colgram для этого аккаунта.\");\n"
                "                        } else if (allOn) {\n"
                "                            textCell.setText(\"Уведомления приходят со всех включённых аккаунтов. Вы можете вручную заглушить любой аккаунт (включая текущий) отдельным переключателем выше.\");\n"
                "                        } else {\n"
                "                            textCell.setText(\"Режим «Только текущий»: фоновые аккаунты полностью заглушены (сообщения, звонки, тосты и события Colgram). Индивидуальные переключатели сохраняются на будущее.\");\n"
                "                        }\n"
                "                    }\n"
                "                    break;\n"
                "                }\n",
            ),
        ],
        "NotificationsSettingsActivity dynamic accountsInfoRow explanation (CG30)",
        marker="Режим «Только текущий»: фоновые аккаунты полностью заглушены",
        patch_file_eol=patch_file_eol,
    )

    # 10. Map accountsStartRow..accountsEndRow to viewType 1 (TextCheckCell)
    _patch_pairs(
        path,
        [
            (
                "                    position == badgeNumberShowRow || position == inappPriorityRow || position == inchatSoundRow ||\n"
                "                    position == androidAutoAlertRow || position == accountsAllRow) {\n"
                "                return 1;\n",
                "                    position == badgeNumberShowRow || position == inappPriorityRow || position == inchatSoundRow ||\n"
                "                    position == androidAutoAlertRow || position == accountsAllRow ||\n"
                "                    (accountsStartRow >= 0 && position >= accountsStartRow && position < accountsEndRow)) {\n"
                "                return 1;\n",
            ),
        ],
        "NotificationsSettingsActivity map per-account rows to TextCheckCell viewType 1 (CG30)",
        marker="(accountsStartRow >= 0 && position >= accountsStartRow && position < accountsEndRow)) {",
        patch_file_eol=patch_file_eol,
    )


def _patch_application_loader(repo_path: str, patch_file_eol=None) -> None:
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

    # 1. Init ColgramNotificationPrefs early in onCreate()
    _patch_pairs(
        path,
        [
            (
                "        // AndroidUtilities must be initialized before FileLog\n",
                "        try {\n"
                "            org.colgram.core.ColgramNotificationPrefs.init(applicationContext != null ? applicationContext : this);\n"
                "        } catch (Throwable ignored) {}\n"
                "\n"
                "        // AndroidUtilities must be initialized before FileLog\n",
            ),
        ],
        "ApplicationLoader.onCreate init ColgramNotificationPrefs early (CG30)",
        marker="org.colgram.core.ColgramNotificationPrefs.init(applicationContext != null ? applicationContext : this);",
        patch_file_eol=patch_file_eol,
    )

    # 2. Ensure UserConfig(0).loadConfig() and ColgramNotificationPrefs.init in startPushService()
    _patch_pairs(
        path,
        [
            (
                "    public static void startPushService() {\n"
                "        SharedPreferences preferences = MessagesController.getGlobalNotificationsSettings();\n",
                "    public static void startPushService() {\n"
                "        try {\n"
                "            if (applicationContext != null) {\n"
                "                org.colgram.core.ColgramNotificationPrefs.init(applicationContext);\n"
                "            }\n"
                "            if (!UserConfig.getInstance(0).isConfigLoaded()) {\n"
                "                UserConfig.getInstance(0).loadConfig();\n"
                "            }\n"
                "        } catch (Throwable ignored) {}\n"
                "        SharedPreferences preferences = MessagesController.getGlobalNotificationsSettings();\n",
            ),
        ],
        "ApplicationLoader.startPushService load UserConfig(0) and ColgramNotificationPrefs (CG30)",
        marker="public static void startPushService() {\n        try {\n            if (applicationContext != null) {\n                org.colgram.core.ColgramNotificationPrefs.init(applicationContext);",
        patch_file_eol=patch_file_eol,
    )


def _patch_shared_config(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "SharedConfig.java",
    )
    if not os.path.isfile(path):
        return

    _patch_pairs(
        path,
        [
            (
                "            preferences = ApplicationLoader.applicationContext.getSharedPreferences(\"Notifications\", Activity.MODE_PRIVATE);\n"
                "            showNotificationsForAllAccounts = preferences.getBoolean(\"AllAccounts\", true);\n"
                "\n"
                "            configLoaded = true;\n",
                "            preferences = ApplicationLoader.applicationContext.getSharedPreferences(\"Notifications\", Activity.MODE_PRIVATE);\n"
                "            showNotificationsForAllAccounts = preferences.getBoolean(\"AllAccounts\", true);\n"
                "            try {\n"
                "                org.colgram.core.ColgramNotificationPrefs.init(ApplicationLoader.applicationContext);\n"
                "                org.colgram.core.ColgramNotificationPrefs.syncAllAccountsFromLegacy(showNotificationsForAllAccounts);\n"
                "                showNotificationsForAllAccounts = org.colgram.core.ColgramNotificationPrefs.isAllAccountsNotificationsEnabled();\n"
                "            } catch (Throwable ignored) {}\n"
                "\n"
                "            configLoaded = true;\n",
            ),
        ],
        "SharedConfig.loadConfig sync AllAccounts with ColgramNotificationPrefs (CG30)",
        marker="org.colgram.core.ColgramNotificationPrefs.syncAllAccountsFromLegacy(showNotificationsForAllAccounts);",
        patch_file_eol=patch_file_eol,
    )


def _patch_launch_activity(repo_path: str, patch_file_eol=None) -> None:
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

    # 1. switchToAccount -> syncAllAccountsNotificationsState()
    _patch_pairs(
        path,
        [
            (
                "        ConnectionsManager.getInstance(currentAccount).setAppPaused(true, false);\n"
                "        UserConfig.selectedAccount = account;\n"
                "        UserConfig.getInstance(0).saveConfig(false);\n"
                "\n"
                "        checkCurrentAccount();\n"
                "        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.activeAccountChanged, account);\n",
                "        ConnectionsManager.getInstance(currentAccount).setAppPaused(true, false);\n"
                "        UserConfig.selectedAccount = account;\n"
                "        UserConfig.getInstance(0).saveConfig(false);\n"
                "\n"
                "        checkCurrentAccount();\n"
                "        NotificationsController.syncAllAccountsNotificationsState();\n"
                "        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.activeAccountChanged, account);\n",
            ),
        ],
        "LaunchActivity.switchToAccount sync multi-account notifications (CG30)",
        marker="checkCurrentAccount();\n        NotificationsController.syncAllAccountsNotificationsState();",
        patch_file_eol=patch_file_eol,
    )

    # 2. colgramEnsureActivatedAccount (only present on patched tree, skipped cleanly on pristine HEAD)
    norm, _ = _read_norm(path)
    if "colgramEnsureActivatedAccount" in norm:
        _patch_pairs(
            path,
            [
                (
                    "        if (curCfg.isClientActivated()) {\n"
                    "            if (UserConfig.selectedAccount != currentAccount) {\n"
                    "                UserConfig.selectedAccount = currentAccount;\n"
                    "                UserConfig.getInstance(0).saveConfig(false);\n"
                    "            }\n"
                    "            return;\n"
                    "        }\n",
                    "        if (curCfg.isClientActivated()) {\n"
                    "            if (UserConfig.selectedAccount != currentAccount) {\n"
                    "                UserConfig.selectedAccount = currentAccount;\n"
                    "                UserConfig.getInstance(0).saveConfig(false);\n"
                    "                NotificationsController.syncAllAccountsNotificationsState();\n"
                    "            }\n"
                    "            return;\n"
                    "        }\n",
                ),
            ],
            "LaunchActivity.colgramEnsureActivatedAccount sync notifications on currentAccount match (CG30)",
            marker="UserConfig.selectedAccount = currentAccount;\n                UserConfig.getInstance(0).saveConfig(false);\n                NotificationsController.syncAllAccountsNotificationsState();",
            patch_file_eol=patch_file_eol,
        )

        _patch_pairs(
            path,
            [
                (
                    "            if (cfg.isClientActivated()) {\n"
                    "                currentAccount = UserConfig.selectedAccount = a;\n"
                    "                UserConfig.getInstance(0).saveConfig(false);\n"
                    "                return;\n"
                    "            }\n",
                    "            if (cfg.isClientActivated()) {\n"
                    "                currentAccount = UserConfig.selectedAccount = a;\n"
                    "                UserConfig.getInstance(0).saveConfig(false);\n"
                    "                NotificationsController.syncAllAccountsNotificationsState();\n"
                    "                return;\n"
                    "            }\n",
                ),
            ],
            "LaunchActivity.colgramEnsureActivatedAccount sync notifications on fallback slot (CG30)",
            marker="currentAccount = UserConfig.selectedAccount = a;\n                UserConfig.getInstance(0).saveConfig(false);\n                NotificationsController.syncAllAccountsNotificationsState();",
            patch_file_eol=patch_file_eol,
        )


def _patch_external_action_activity(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ExternalActionActivity.java",
    )
    if not os.path.isfile(path):
        return

    _patch_pairs(
        path,
        [
            (
                "        ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(true, false);\n"
                "        UserConfig.selectedAccount = account;\n"
                "        UserConfig.getInstance(0).saveConfig(false);\n"
                "        if (!ApplicationLoader.mainInterfacePaused) {\n",
                "        ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(true, false);\n"
                "        UserConfig.selectedAccount = account;\n"
                "        UserConfig.getInstance(0).saveConfig(false);\n"
                "        org.telegram.messenger.NotificationsController.syncAllAccountsNotificationsState();\n"
                "        if (!ApplicationLoader.mainInterfacePaused) {\n",
            ),
        ],
        "ExternalActionActivity.switchToAccount sync multi-account notifications (CG30)",
        marker="org.telegram.messenger.NotificationsController.syncAllAccountsNotificationsState();",
        patch_file_eol=patch_file_eol,
    )


def _patch_messages_controller(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "MessagesController.java",
    )
    if not os.path.isfile(path):
        return

    # 1. performLogout -> syncAllAccountsNotificationsState() after selectedAccount reassignment
    _patch_pairs(
        path,
        [
            (
                "                if (account != -1) {\n"
                "                    UserConfig.selectedAccount = account;\n"
                "                    UserConfig.getInstance(0).saveConfig(false);\n"
                "                    if (LaunchActivity.instance != null) {\n"
                "                        LaunchActivity.instance.clearFragments();\n"
                "                    }\n"
                "                }\n",
                "                if (account != -1) {\n"
                "                    UserConfig.selectedAccount = account;\n"
                "                    UserConfig.getInstance(0).saveConfig(false);\n"
                "                    NotificationsController.syncAllAccountsNotificationsState();\n"
                "                    if (LaunchActivity.instance != null) {\n"
                "                        LaunchActivity.instance.clearFragments();\n"
                "                    }\n"
                "                }\n",
            ),
        ],
        "MessagesController.performLogout sync multi-account notifications (CG30)",
        marker="UserConfig.selectedAccount = account;\n                    UserConfig.getInstance(0).saveConfig(false);\n                    NotificationsController.syncAllAccountsNotificationsState();",
        patch_file_eol=patch_file_eol,
    )

    # 2. TL_updatePhoneCall -> phoneCallRequested: skip silently when account notifications disabled
    _patch_pairs(
        path,
        [
            (
                "                            boolean notificationsDisabled = false;\n"
                "                            if (!NotificationManagerCompat.from(ApplicationLoader.applicationContext).areNotificationsEnabled()) {\n",
                "                            if (!NotificationsController.isAccountNotificationAllowed(currentAccount)) {\n"
                "                                if (BuildVars.LOGS_ENABLED) {\n"
                "                                    FileLog.d(\"Ignoring incoming call because account notifications are disabled for account \" + currentAccount);\n"
                "                                }\n"
                "                                continue;\n"
                "                            }\n"
                "                            boolean notificationsDisabled = false;\n"
                "                            if (!NotificationManagerCompat.from(ApplicationLoader.applicationContext).areNotificationsEnabled()) {\n",
            ),
        ],
        "MessagesController.TL_updatePhoneCall gate incoming call on account policy (CG30)",
        marker="if (!NotificationsController.isAccountNotificationAllowed(currentAccount)) {",
        patch_file_eol=patch_file_eol,
    )


def _patch_push_listener_controller(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "PushListenerController.java",
    )
    if not os.path.isfile(path):
        return

    _patch_pairs(
        path,
        [
            (
                "                            if ((System.currentTimeMillis() - time) < MessagesController.getInstance(account).callRingTimeout) {\n"
                "                                VoIPGroupNotification.request(ApplicationLoader.applicationContext, account, dialogId, args != null && args.length > 2 ? args[2] : null, call_id, msg_id, \"CONF_VIDEOCALL_REQUEST\".equals(loc_key));\n"
                "                            } else {\n",
                "                            if ((System.currentTimeMillis() - time) < MessagesController.getInstance(account).callRingTimeout) {\n"
                "                                if (NotificationsController.isAccountNotificationAllowed(account)) {\n"
                "                                    VoIPGroupNotification.request(ApplicationLoader.applicationContext, account, dialogId, args != null && args.length > 2 ? args[2] : null, call_id, msg_id, \"CONF_VIDEOCALL_REQUEST\".equals(loc_key));\n"
                "                                }\n"
                "                            } else {\n",
            ),
        ],
        "PushListenerController gate VoIPGroupNotification.request on account policy (CG30)",
        marker="if (NotificationsController.isAccountNotificationAllowed(account)) {\n                                    VoIPGroupNotification.request(",
        patch_file_eol=patch_file_eol,
    )


def _patch_popup_notification_activity(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "PopupNotificationActivity.java",
    )
    if not os.path.isfile(path):
        return

    # 1. handleIntent() — gate both isReply and multi-account loop
    _patch_pairs(
        path,
        [
            (
                "        if (isReply) {\n"
                "            int account = intent != null ? intent.getIntExtra(\"currentAccount\", UserConfig.selectedAccount) : UserConfig.selectedAccount;\n"
                "            if (!UserConfig.isValidAccount(account)) {\n"
                "                return;\n"
                "            }\n"
                "            popupMessages.addAll(NotificationsController.getInstance(account).popupReplyMessages);\n"
                "        } else {\n"
                "            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                if (UserConfig.getInstance(a).isClientActivated()) {\n"
                "                    popupMessages.addAll(NotificationsController.getInstance(a).popupMessages);\n"
                "                }\n"
                "            }\n"
                "        }\n",
                "        if (isReply) {\n"
                "            int account = intent != null ? intent.getIntExtra(\"currentAccount\", UserConfig.selectedAccount) : UserConfig.selectedAccount;\n"
                "            if (!UserConfig.isValidAccount(account) || !NotificationsController.isAccountNotificationAllowed(account)) {\n"
                "                return;\n"
                "            }\n"
                "            popupMessages.addAll(NotificationsController.getInstance(account).popupReplyMessages);\n"
                "        } else {\n"
                "            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                if (UserConfig.getInstance(a).isClientActivated() && NotificationsController.isAccountNotificationAllowed(a)) {\n"
                "                    popupMessages.addAll(NotificationsController.getInstance(a).popupMessages);\n"
                "                }\n"
                "            }\n"
                "        }\n",
            ),
        ],
        "PopupNotificationActivity.handleIntent filter by account notification policy (CG30)",
        marker="if (!UserConfig.isValidAccount(account) || !NotificationsController.isAccountNotificationAllowed(account)) {",
        patch_file_eol=patch_file_eol,
    )

    # 2. didReceivedNotification(pushMessagesUpdated) — gate multi-account loop
    _patch_pairs(
        path,
        [
            (
                "            if (!isReply) {\n"
                "                popupMessages.clear();\n"
                "                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                    if (UserConfig.getInstance(a).isClientActivated()) {\n"
                "                        popupMessages.addAll(NotificationsController.getInstance(a).popupMessages);\n"
                "                    }\n"
                "                }\n",
                "            if (!isReply) {\n"
                "                popupMessages.clear();\n"
                "                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
                "                    if (UserConfig.getInstance(a).isClientActivated() && NotificationsController.isAccountNotificationAllowed(a)) {\n"
                "                        popupMessages.addAll(NotificationsController.getInstance(a).popupMessages);\n"
                "                    }\n"
                "                }\n",
            ),
        ],
        "PopupNotificationActivity.didReceivedNotification filter by account notification policy (CG30)",
        marker="popupMessages.clear();\n                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n                    if (UserConfig.getInstance(a).isClientActivated() && NotificationsController.isAccountNotificationAllowed(a)) {",
        patch_file_eol=patch_file_eol,
    )


def apply_cg30_account_notifications_patches(repo_path: str, patch_file_eol=None) -> None:
    """Apply all CG30 multi-account notification enforcement & UI patches."""
    _patch_notifications_controller(repo_path, patch_file_eol)
    _patch_notifications_settings_activity(repo_path, patch_file_eol)
    _patch_application_loader(repo_path, patch_file_eol)
    _patch_shared_config(repo_path, patch_file_eol)
    _patch_launch_activity(repo_path, patch_file_eol)
    _patch_external_action_activity(repo_path, patch_file_eol)
    _patch_messages_controller(repo_path, patch_file_eol)
    _patch_push_listener_controller(repo_path, patch_file_eol)
    _patch_popup_notification_activity(repo_path, patch_file_eol)

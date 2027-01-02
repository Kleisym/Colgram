# -*- coding: utf-8 -*-
"""
CG24 Workstream 1 — Read-Sync / Always-Online / Zero Contact Auto-Sync /
AyuGram-Style Deleted-Message Reply / Per-User Muted DM Keep-Deleted Patches.

Exports:
    def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None

Strictly 2-pass idempotent across fresh and already-patched Telegram-Src trees.
"""

import os


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        norm = fh.read().replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if marker and _tlm.is_marker_present(norm, marker):
        return
    new_n = new.replace("\r\n", "\n")
    if _tlm.is_replacement_present(norm, new_n):
        return
    eol_patch_fn(path, old, new, label)


def _upgrade_or_patch(
    path: str,
    legacy_variants,
    raw_old: str,
    new: str,
    label: str,
    eol_patch_fn,
    marker: str = "",
    superseded_marker: str = "",
) -> None:
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        norm = fh.read().replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    new_n = new.replace("\r\n", "\n")
    if _tlm.is_marker_present(norm, marker) or _tlm.is_marker_present(norm, superseded_marker) or _tlm.is_replacement_present(norm, new_n):
        return
    for legacy in legacy_variants:
        if legacy:
            matched = _tlm.find_matching_anchor(norm, legacy.replace("\r\n", "\n"), new_n)
            if matched is not None:
                eol_patch_fn(path, matched[0], matched[1], label)
                return
    eol_patch_fn(path, raw_old, new, label)


def _patch_connections_and_presence(repo_path: str, eol_patch_fn) -> None:
    tgnet_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet")
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    cm_path = os.path.join(tgnet_dir, "ConnectionsManager.java")
    mc_path = os.path.join(msg_dir, "MessagesController.java")

    # 1. Include fast interactive read RPCs in colgramIsInstantSendRequest, keeping
    #    sync/history/dialog/emoji fetches serialized on Utilities.stageQueue (CG29 fix:
    #    bypassing stageQueue for getDifference/getDialogs/getHistory raced cancel/state
    #    transitions and spammed checkConnection(), causing infinite "Updating...").
    _upgrade_or_patch(
        cm_path,
        [
            (
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
                "                || object instanceof TLRPC.TL_messages_readHistory\n"
                "                || object instanceof TLRPC.TL_channels_readHistory\n"
                "                || object instanceof TLRPC.TL_messages_readDiscussion\n"
                "                || object instanceof TLRPC.TL_messages_readSavedHistory\n"
                "                || object instanceof TLRPC.TL_messages_readMessageContents\n"
                "                || object instanceof TLRPC.TL_channels_readMessageContents\n"
                "                || object instanceof TLRPC.TL_messages_readMentions\n"
                "                || object instanceof TLRPC.TL_messages_readReactions\n"
                "                || object instanceof TLRPC.TL_messages_readPollVotes\n"
                "                || object instanceof TLRPC.TL_messages_readEncryptedHistory\n"
                "                || object instanceof TLRPC.TL_messages_getCustomEmojiDocuments\n"
                "                || object instanceof TLRPC.TL_messages_getDialogs\n"
                "                || object instanceof TLRPC.TL_messages_getPinnedDialogs\n"
                "                || object instanceof TLRPC.TL_updates_getDifference\n"
                "                || object instanceof TLRPC.TL_messages_getHistory;\n"
                "    }"
            ),
        ],
        (
            "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
            "        return object instanceof TLRPC.TL_messages_sendMessage\n"
            "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
            "                || object instanceof TLRPC.TL_messages_editMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendReaction\n"
            "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
            "                || object instanceof TLRPC.TL_messages_sendVote\n"
            "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
            "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
            "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
            "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer;\n"
            "    }"
        ),
        (
            "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
            "        return object instanceof TLRPC.TL_messages_sendMessage\n"
            "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
            "                || object instanceof TLRPC.TL_messages_editMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendReaction\n"
            "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
            "                || object instanceof TLRPC.TL_messages_sendVote\n"
            "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
            "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
            "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
            "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
            "                || object instanceof TLRPC.TL_messages_readHistory\n"
            "                || object instanceof TLRPC.TL_channels_readHistory\n"
            "                || object instanceof TLRPC.TL_messages_readDiscussion\n"
            "                || object instanceof TLRPC.TL_messages_readSavedHistory\n"
            "                || object instanceof TLRPC.TL_messages_readMessageContents\n"
            "                || object instanceof TLRPC.TL_channels_readMessageContents\n"
            "                || object instanceof TLRPC.TL_messages_readMentions\n"
            "                || object instanceof TLRPC.TL_messages_readReactions\n"
            "                || object instanceof TLRPC.TL_messages_readPollVotes\n"
            "                || object instanceof TLRPC.TL_messages_readEncryptedHistory;\n"
            "    }"
        ),
        "ConnectionsManager.colgramIsInstantSendRequest keep interactive sends/reads only (CG29)",
        eol_patch_fn,
        marker="|| object instanceof TLRPC.TL_messages_readEncryptedHistory;\n    }",
        superseded_marker="// colgram-cg42-fifo-read-rpcs",
    )

    # 2. Complete Ghost Read firewall coverage (include TL_messages_readDiscussion & TL_messages_readEncryptedHistory)
    _eol_replace(
        cm_path,
        (
            "            if (object instanceof TLRPC.TL_messages_readHistory\n"
            "                    || object instanceof TLRPC.TL_channels_readHistory\n"
            "                    || object instanceof TLRPC.TL_messages_readSavedHistory\n"
            "                    || object instanceof TLRPC.TL_messages_readMessageContents\n"
            "                    || object instanceof TLRPC.TL_channels_readMessageContents\n"
            "                    || object instanceof TLRPC.TL_messages_readMentions\n"
            "                    || object instanceof TLRPC.TL_messages_readReactions\n"
            "                    || object instanceof TLRPC.TL_messages_readPollVotes) {\n"
            "                return true;\n"
            "            }"
        ),
        (
            "            if (object instanceof TLRPC.TL_messages_readHistory\n"
            "                    || object instanceof TLRPC.TL_channels_readHistory\n"
            "                    || object instanceof TLRPC.TL_messages_readDiscussion\n"
            "                    || object instanceof TLRPC.TL_messages_readSavedHistory\n"
            "                    || object instanceof TLRPC.TL_messages_readMessageContents\n"
            "                    || object instanceof TLRPC.TL_channels_readMessageContents\n"
            "                    || object instanceof TLRPC.TL_messages_readMentions\n"
            "                    || object instanceof TLRPC.TL_messages_readReactions\n"
            "                    || object instanceof TLRPC.TL_messages_readPollVotes\n"
            "                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {\n"
            "                return true;\n"
            "            }"
        ),
        "ConnectionsManager.colgramShouldDropFirewallRequest include readDiscussion & readEncryptedHistory",
        eol_patch_fn,
        marker="|| object instanceof TLRPC.TL_messages_readDiscussion\n                    || object instanceof TLRPC.TL_messages_readSavedHistory",
    )

    # 3. Suppress outgoing updateStatus(offline=true) when Always Online is enabled
    _eol_replace(
        cm_path,
        (
            "        if (object instanceof org.telegram.tgnet.tl.TL_account.updateStatus\n"
            "                && !((org.telegram.tgnet.tl.TL_account.updateStatus) object).offline\n"
            "                && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
            "            ((org.telegram.tgnet.tl.TL_account.updateStatus) object).offline = true;\n"
            "        }"
        ),
        (
            "        if (object instanceof org.telegram.tgnet.tl.TL_account.updateStatus) {\n"
            "            org.telegram.tgnet.tl.TL_account.updateStatus colgramStatusReq = (org.telegram.tgnet.tl.TL_account.updateStatus) object;\n"
            "            if (!colgramStatusReq.offline && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
            "                colgramStatusReq.offline = true;\n"
            "            } else if (colgramStatusReq.offline && org.colgram.core.ColgramHookHandler.shouldStayAlwaysOnline()) {\n"
            "                colgramStatusReq.offline = false;\n"
            "            }\n"
            "        }"
        ),
        "ConnectionsManager.sendRequestInternal enforce Always Online & Ghost Offline",
        eol_patch_fn,
        marker="else if (colgramStatusReq.offline && org.colgram.core.ColgramHookHandler.shouldStayAlwaysOnline())",
    )

    # 4. Trigger Always-Online tick & pending Ghost-Off read flush upon ConnectionStateConnected
    _upgrade_or_patch(
        cm_path,
        [
            (
                "    public static void onConnectionStateChanged(final int state, final int currentAccount) {\n"
                "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
                "        AndroidUtilities.runOnUIThread(() -> {\n"
                "            getInstance(currentAccount).connectionState = state;\n"
                "            FeedReports.connectionChanged(currentAccount, state); // reads in flight at a drop (O7)\n"
                "            AccountInstance.getInstance(currentAccount).getNotificationCenter().postNotificationName(NotificationCenter.didUpdateConnectionState);\n"
                "        });\n"
                "    }"
            ),
        ],
        (
            "    public static void onConnectionStateChanged(final int state, final int currentAccount) {\n"
            "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            getInstance(currentAccount).connectionState = state;\n"
            "            AccountInstance.getInstance(currentAccount).getNotificationCenter().postNotificationName(NotificationCenter.didUpdateConnectionState);\n"
            "        });\n"
            "    }"
        ),
        (
            "    public static void onConnectionStateChanged(final int state, final int currentAccount) {\n"
            "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
            "        if (state == ConnectionStateConnected) {\n"
            "            Utilities.stageQueue.postRunnable(() -> {\n"
            "                MessagesController colgramMc = AccountInstance.getInstance(currentAccount).getMessagesController();\n"
            "                colgramMc.colgramEnsureAlwaysOnlineTick();\n"
            "                colgramMc.colgramFlushPendingLocalReadsIfGhostOff();\n"
            "            });\n"
            "        }\n"
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            getInstance(currentAccount).connectionState = state;\n"
            "            FeedReports.connectionChanged(currentAccount, state); // reads in flight at a drop (O7)\n"
            "            AccountInstance.getInstance(currentAccount).getNotificationCenter().postNotificationName(NotificationCenter.didUpdateConnectionState);\n"
            "        });\n"
            "    }"
        ),
        "ConnectionsManager.onConnectionStateChanged trigger Always Online & Ghost-Off read flush",
        eol_patch_fn,
        marker="colgramMc.colgramEnsureAlwaysOnlineTick();",
    )

    # 5. MessagesController: battery-safe 240s Always Online periodic ping (preserving colgramLastGhostOfflineAtMs & 5000L!)
    _eol_replace(
        mc_path,
        (
            "        statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "            if (error == null) {\n"
            "                offlineSent = true;\n"
            "            }\n"
            "            statusSettingState = 0;\n"
            "            statusRequest = 0;\n"
            "        });\n"
            "    }\n"
            "    private String uploadingAvatar;"
        ),
        (
            "        statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "            if (error == null) {\n"
            "                offlineSent = true;\n"
            "            }\n"
            "            statusSettingState = 0;\n"
            "            statusRequest = 0;\n"
            "        });\n"
            "    }\n\n"
            "    private static final long COLGRAM_ALWAYS_ONLINE_INTERVAL_MS = 240_000L;\n"
            "    private final Runnable colgramAlwaysOnlineRunnable = this::colgramEnsureAlwaysOnlineTick;\n\n"
            "    public void colgramEnsureAlwaysOnlineTick() {\n"
            "        Utilities.stageQueue.cancelRunnable(colgramAlwaysOnlineRunnable);\n"
            "        if (!getUserConfig().isClientActivated()\n"
            "                || !org.colgram.core.ColgramHookHandler.shouldStayAlwaysOnline()\n"
            "                || org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
            "            return;\n"
            "        }\n"
            "        TLRPC.User cu = getUserConfig().getCurrentUser();\n"
            "        if (cu != null && cu.bot) {\n"
            "            return;\n"
            "        }\n"
            "        if (ApplicationLoader.isNetworkOnline()\n"
            "                && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected) {\n"
            "            long nowWall = System.currentTimeMillis();\n"
            "            if (statusSettingState != 1\n"
            "                    && (lastStatusUpdateTime == 0 || Math.abs(nowWall - lastStatusUpdateTime) >= 220_000L || offlineSent)) {\n"
            "                statusSettingState = 1;\n"
            "                if (statusRequest != 0) {\n"
            "                    getConnectionsManager().cancelRequest(statusRequest, true);\n"
            "                }\n"
            "                TL_account.updateStatus req = new TL_account.updateStatus();\n"
            "                req.offline = false;\n"
            "                statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    if (error == null) {\n"
            "                        lastStatusUpdateTime = System.currentTimeMillis();\n"
            "                        offlineSent = false;\n"
            "                    }\n"
            "                    statusSettingState = 0;\n"
            "                    statusRequest = 0;\n"
            "                });\n"
            "            }\n"
            "        }\n"
            "        Utilities.stageQueue.postRunnable(colgramAlwaysOnlineRunnable, COLGRAM_ALWAYS_ONLINE_INTERVAL_MS);\n"
            "    }\n"
            "    private String uploadingAvatar;"
        ),
        "MessagesController.colgramEnsureAlwaysOnlineTick 240s keepalive",
        eol_patch_fn,
        marker="public void colgramEnsureAlwaysOnlineTick()",
    )

    # 6. MessagesController.updateTimerProc: suppress offline=true under Always Online + fix statusSettingState stuck on error + flush Ghost-Off reads
    _eol_replace(
        mc_path,
        (
            "        if (getUserConfig().isClientActivated()) {\n"
            "            boolean colgramGhostOffline = org.colgram.core.ColgramHookHandler.shouldStayOffline();\n"
            "            if (colgramGhostOffline) {\n"
            "                if (statusSettingState != 2 && !offlineSent) {\n"
            "                    statusSettingState = 2;\n"
            "                    if (statusRequest != 0) {\n"
            "                        getConnectionsManager().cancelRequest(statusRequest, true);\n"
            "                    }\n"
            "                    TL_account.updateStatus req = new TL_account.updateStatus();\n"
            "                    req.offline = true;\n"
            "                    statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                        if (error == null) {\n"
            "                            offlineSent = true;\n"
            "                            statusSettingState = 0;\n"
            "                        } else {\n"
            "                            statusSettingState = 0;\n"
            "                        }\n"
            "                        statusRequest = 0;\n"
            "                    });\n"
            "                }\n"
            "            } else {\n"
            "                if (ignoreSetOnline) {\n"
            "                    ignoreSetOnline = false;\n"
            "                }\n"
            "                if (!ignoreSetOnline && getConnectionsManager().getPauseTime() == 0 && ApplicationLoader.isScreenOn && !ApplicationLoader.mainInterfacePausedStageQueue) {\n"
            "                    if (ApplicationLoader.mainInterfacePausedStageQueueTime != 0 && Math.abs(ApplicationLoader.mainInterfacePausedStageQueueTime - System.currentTimeMillis()) > 1000) {\n"
            "                        if (statusSettingState != 1 && (lastStatusUpdateTime == 0 || Math.abs(System.currentTimeMillis() - lastStatusUpdateTime) >= 55000 || offlineSent)) {\n"
            "                            statusSettingState = 1;\n\n"
            "                            if (statusRequest != 0) {\n"
            "                                getConnectionsManager().cancelRequest(statusRequest, true);\n"
            "                            }\n\n"
            "                            TL_account.updateStatus req = new TL_account.updateStatus();\n"
            "                            req.offline = false;\n"
            "                            statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                                if (error == null) {\n"
            "                                    lastStatusUpdateTime = System.currentTimeMillis();\n"
            "                                    offlineSent = false;\n"
            "                                    statusSettingState = 0;\n"
            "                                } else {\n"
            "                                    if (lastStatusUpdateTime != 0) {\n"
            "                                        lastStatusUpdateTime += 5000;\n"
            "                                    }\n"
            "                                }\n"
            "                                statusRequest = 0;\n"
            "                            });\n"
            "                        }\n"
            "                    }\n"
            "                } else if (statusSettingState != 2 && !offlineSent && Math.abs(System.currentTimeMillis() - getConnectionsManager().getPauseTime()) >= 2000) {\n"
            "                    statusSettingState = 2;\n"
            "                    if (statusRequest != 0) {\n"
            "                        getConnectionsManager().cancelRequest(statusRequest, true);\n"
            "                    }\n"
            "                    TL_account.updateStatus req = new TL_account.updateStatus();\n"
            "                    req.offline = true;\n"
            "                    statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                        if (error == null) {\n"
            "                            offlineSent = true;\n"
            "                        } else {\n"
            "                            if (lastStatusUpdateTime != 0) {\n"
            "                                lastStatusUpdateTime += 5000;\n"
            "                            }\n"
            "                        }\n"
            "                        statusRequest = 0;\n"
            "                    });\n"
            "                }\n"
            "            }"
        ),
        (
            "        if (getUserConfig().isClientActivated()) {\n"
            "            colgramFlushPendingLocalReadsIfGhostOff();\n"
            "            boolean colgramGhostOffline = org.colgram.core.ColgramHookHandler.shouldStayOffline();\n"
            "            boolean colgramAlwaysOnline = !colgramGhostOffline && org.colgram.core.ColgramHookHandler.shouldStayAlwaysOnline();\n"
            "            if (colgramGhostOffline) {\n"
            "                Utilities.stageQueue.cancelRunnable(colgramAlwaysOnlineRunnable);\n"
            "                if (statusSettingState != 2 && !offlineSent) {\n"
            "                    statusSettingState = 2;\n"
            "                    if (statusRequest != 0) {\n"
            "                        getConnectionsManager().cancelRequest(statusRequest, true);\n"
            "                    }\n"
            "                    TL_account.updateStatus req = new TL_account.updateStatus();\n"
            "                    req.offline = true;\n"
            "                    statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                        if (error == null) {\n"
            "                            offlineSent = true;\n"
            "                        }\n"
            "                        statusSettingState = 0;\n"
            "                        statusRequest = 0;\n"
            "                    });\n"
            "                }\n"
            "            } else {\n"
            "                if (colgramAlwaysOnline) {\n"
            "                    colgramEnsureAlwaysOnlineTick();\n"
            "                } else {\n"
            "                    Utilities.stageQueue.cancelRunnable(colgramAlwaysOnlineRunnable);\n"
            "                }\n"
            "                if (!ignoreSetOnline && getConnectionsManager().getPauseTime() == 0 && ApplicationLoader.isScreenOn && !ApplicationLoader.mainInterfacePausedStageQueue) {\n"
            "                    if (ApplicationLoader.mainInterfacePausedStageQueueTime != 0 && Math.abs(ApplicationLoader.mainInterfacePausedStageQueueTime - System.currentTimeMillis()) > 1000) {\n"
            "                        if (statusSettingState != 1 && (lastStatusUpdateTime == 0 || Math.abs(System.currentTimeMillis() - lastStatusUpdateTime) >= 55000 || offlineSent)) {\n"
            "                            statusSettingState = 1;\n\n"
            "                            if (statusRequest != 0) {\n"
            "                                getConnectionsManager().cancelRequest(statusRequest, true);\n"
            "                            }\n\n"
            "                            TL_account.updateStatus req = new TL_account.updateStatus();\n"
            "                            req.offline = false;\n"
            "                            statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                                if (error == null) {\n"
            "                                    lastStatusUpdateTime = System.currentTimeMillis();\n"
            "                                    offlineSent = false;\n"
            "                                } else {\n"
            "                                    if (lastStatusUpdateTime != 0) {\n"
            "                                        lastStatusUpdateTime += 5000;\n"
            "                                    }\n"
            "                                }\n"
            "                                statusSettingState = 0;\n"
            "                                statusRequest = 0;\n"
            "                            });\n"
            "                        }\n"
            "                    }\n"
            "                } else if (!colgramAlwaysOnline && statusSettingState != 2 && !offlineSent && Math.abs(System.currentTimeMillis() - getConnectionsManager().getPauseTime()) >= 2000) {\n"
            "                    statusSettingState = 2;\n"
            "                    if (statusRequest != 0) {\n"
            "                        getConnectionsManager().cancelRequest(statusRequest, true);\n"
            "                    }\n"
            "                    TL_account.updateStatus req = new TL_account.updateStatus();\n"
            "                    req.offline = true;\n"
            "                    statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                        if (error == null) {\n"
            "                            offlineSent = true;\n"
            "                        } else {\n"
            "                            if (lastStatusUpdateTime != 0) {\n"
            "                                lastStatusUpdateTime += 5000;\n"
            "                            }\n"
            "                        }\n"
            "                        statusSettingState = 0;\n"
            "                        statusRequest = 0;\n"
            "                    });\n"
            "                }\n"
            "            }"
        ),
        "MessagesController.updateTimerProc Always Online & statusSettingState reset",
        eol_patch_fn,
        marker="boolean colgramAlwaysOnline = !colgramGhostOffline && org.colgram.core.ColgramHookHandler.shouldStayAlwaysOnline();",
    )


def _patch_contact_sync_opt_in(repo_path: str, eol_patch_fn) -> None:
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    ui_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    login_path = os.path.join(ui_dir, "LoginActivity.java")
    uc_path = os.path.join(msg_dir, "UserConfig.java")
    cc_path = os.path.join(msg_dir, "ContactsController.java")

    # 1. LoginActivity: syncContacts false by default across login, signup, QR, restore, and add-account
    _eol_replace(
        login_path,
        "    private boolean newAccount;\n    private boolean syncContacts = true;",
        "    private boolean newAccount;\n    private boolean syncContacts = org.colgram.core.ColgramConfig.isContactSyncOptInEnabled();",
        "LoginActivity.java default syncContacts to ColgramConfig.isContactSyncOptInEnabled() (false)",
        eol_patch_fn,
        marker="private boolean syncContacts = org.colgram.core.ColgramConfig.isContactSyncOptInEnabled();",
    )
    _eol_replace(
        login_path,
        '            syncContacts = savedInstanceState.getInt("syncContacts", 1) == 1;',
        '            syncContacts = savedInstanceState.getInt("syncContacts", 0) == 1 && org.colgram.core.ColgramConfig.isContactSyncOptInEnabled();',
        "LoginActivity.java savedInstanceState default syncContacts=0",
        eol_patch_fn,
        marker='savedInstanceState.getInt("syncContacts", 0) == 1 && org.colgram.core.ColgramConfig.isContactSyncOptInEnabled()',
    )
    _eol_replace(
        login_path,
        "        UserConfig.getInstance(currentAccount).syncContacts = syncContacts;",
        "        UserConfig.getInstance(currentAccount).syncContacts = syncContacts && org.colgram.core.ColgramConfig.isContactSyncOptInEnabled();",
        "LoginActivity.onAuthSuccess enforce opt-in contact sync across phone/signup/2FA/QR",
        eol_patch_fn,
        marker="UserConfig.getInstance(currentAccount).syncContacts = syncContacts && org.colgram.core.ColgramConfig.isContactSyncOptInEnabled();",
    )
    _eol_replace(
        login_path,
        (
            "            int bottomMargin = 72;\n"
            "            if (newAccount && activityMode == MODE_LOGIN) {\n"
            "                syncContactsBox = new CheckBoxCell(context, 2);\n"
            '                syncContactsBox.setText(getString("SyncContacts", R.string.SyncContacts), "", syncContacts, false);\n'
            "                addView(syncContactsBox, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT | Gravity.TOP, 16, 0, 16 + (LocaleController.isRTL && AndroidUtilities.isSmallScreen() ? 56 : 0), 0));\n"
            "                bottomMargin -= 24;\n"
            "                syncContactsBox.setOnClickListener(v -> {\n"
            "                    if (getParentActivity() == null) {\n"
            "                        return;\n"
            "                    }\n"
            "                    CheckBoxCell cell = (CheckBoxCell) v;\n"
            "                    syncContacts = !syncContacts;\n"
            "                    cell.setChecked(syncContacts, true);"
        ),
        (
            "            int bottomMargin = 72;\n"
            "            if (activityMode == MODE_LOGIN) {\n"
            "                syncContacts = org.colgram.core.ColgramConfig.isContactSyncOptInEnabled();\n"
            "                syncContactsBox = new CheckBoxCell(context, 2);\n"
            '                syncContactsBox.setText(getString("SyncContacts", R.string.SyncContacts), "", syncContacts, false);\n'
            "                addView(syncContactsBox, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT | Gravity.TOP, 16, 0, 16 + (LocaleController.isRTL && AndroidUtilities.isSmallScreen() ? 56 : 0), 0));\n"
            "                bottomMargin -= 24;\n"
            "                syncContactsBox.setOnClickListener(v -> {\n"
            "                    if (getParentActivity() == null) {\n"
            "                        return;\n"
            "                    }\n"
            "                    CheckBoxCell cell = (CheckBoxCell) v;\n"
            "                    syncContacts = !syncContacts;\n"
            "                    org.colgram.core.ColgramConfig.setContactSyncOptInEnabled(syncContacts);\n"
            "                    cell.setChecked(syncContacts, true);"
        ),
        "LoginActivity.java show unchecked syncContactsBox on all MODE_LOGIN & bind to ColgramConfig",
        eol_patch_fn,
        marker="org.colgram.core.ColgramConfig.setContactSyncOptInEnabled(syncContacts);",
    )

    # 2. UserConfig.clearConfig(): never reset syncContacts back to true
    _eol_replace(
        uc_path,
        "        contactsReimported = true;\n        syncContacts = true;\n        showCallsTab = false;",
        "        contactsReimported = true;\n        syncContacts = false;\n        showCallsTab = false;",
        "UserConfig.clearConfig keep syncContacts = false",
        eol_patch_fn,
        marker="contactsReimported = true;\n        syncContacts = false;\n        showCallsTab = false;",
    )

    # 3. ContactsController: gate system account creation, checkContacts, performSyncPhoneBook, and TL_contacts_importContacts
    _eol_replace(
        cc_path,
        (
            "            if (getUserConfig().isClientActivated()) {\n"
            "                readContacts();\n"
            "                if (systemAccount == null) {"
        ),
        (
            "            if (getUserConfig().isClientActivated()) {\n"
            "                readContacts();\n"
            "                if (systemAccount == null && getUserConfig().syncContacts && org.colgram.core.ColgramConfig.isContactSyncOptInEnabled()) {"
        ),
        "ContactsController.checkAppAccount gate Android Account creation on contactSyncOptIn",
        eol_patch_fn,
        marker="if (systemAccount == null && getUserConfig().syncContacts && org.colgram.core.ColgramConfig.isContactSyncOptInEnabled())",
    )
    _eol_replace(
        cc_path,
        (
            "    public void checkContacts() {\n"
            "        Utilities.globalQueue.postRunnable(() -> {\n"
            "            if (checkContactsInternal()) {"
        ),
        (
            "    public void checkContacts() {\n"
            "        if (!org.colgram.core.ColgramConfig.isContactSyncOptInEnabled() || !getUserConfig().syncContacts) {\n"
            "            return;\n"
            "        }\n"
            "        Utilities.globalQueue.postRunnable(() -> {\n"
            "            if (checkContactsInternal()) {"
        ),
        "ContactsController.checkContacts gate on ColgramConfig.isContactSyncOptInEnabled()",
        eol_patch_fn,
        marker="if (!org.colgram.core.ColgramConfig.isContactSyncOptInEnabled() || !getUserConfig().syncContacts)",
    )
    _eol_replace(
        cc_path,
        (
            "    protected void performSyncPhoneBook(final HashMap<String, Contact> contactHashMap, final boolean request, final boolean first, final boolean schedule, final boolean force, final boolean checkCount, final boolean canceled) {\n"
            "        if (!first && !contactsBookLoaded) {\n"
            "            return;\n"
            "        }"
        ),
        (
            "    protected void performSyncPhoneBook(final HashMap<String, Contact> contactHashMap, final boolean request, final boolean first, final boolean schedule, final boolean force, final boolean checkCount, final boolean canceled) {\n"
            "        if (!org.colgram.core.ColgramConfig.isContactSyncOptInEnabled() || !getUserConfig().syncContacts) {\n"
            "            if (first) {\n"
            "                contactsBookLoaded = true;\n"
            "            }\n"
            "            return;\n"
            "        }\n"
            "        if (!first && !contactsBookLoaded) {\n"
            "            return;\n"
            "        }"
        ),
        "ContactsController.performSyncPhoneBook gate on ColgramConfig.isContactSyncOptInEnabled()",
        eol_patch_fn,
        marker="if (!org.colgram.core.ColgramConfig.isContactSyncOptInEnabled() || !getUserConfig().syncContacts) {\n            if (first) {",
    )
    _eol_replace(
        cc_path,
        (
            "                    completedRequestsCount = 0;\n"
            "                    final int count = (int) Math.ceil(toImport.size() / 500.0);\n"
            "                    for (int a = 0; a < count; a++) {\n"
            "                        final TLRPC.TL_contacts_importContacts req = new TLRPC.TL_contacts_importContacts();"
        ),
        (
            "                    if (!org.colgram.core.ColgramConfig.isContactSyncOptInEnabled() || !getUserConfig().syncContacts) {\n"
            "                        return;\n"
            "                    }\n"
            "                    completedRequestsCount = 0;\n"
            "                    final int count = (int) Math.ceil(toImport.size() / 500.0);\n"
            "                    for (int a = 0; a < count; a++) {\n"
            "                        final TLRPC.TL_contacts_importContacts req = new TLRPC.TL_contacts_importContacts();"
        ),
        "ContactsController TL_contacts_importContacts hard gate on ColgramConfig.isContactSyncOptInEnabled()",
        eol_patch_fn,
        marker="if (!org.colgram.core.ColgramConfig.isContactSyncOptInEnabled() || !getUserConfig().syncContacts) {\n                        return;\n                    }\n                    completedRequestsCount = 0;",
    )


def _patch_deleted_reply(repo_path: str, eol_patch_fn) -> None:
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    ui_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    chat_path = os.path.join(ui_dir, "ChatActivity.java")
    smh_path = os.path.join(msg_dir, "SendMessagesHelper.java")

    # 1A. ChatActivity: never abort showFieldPanelForReply when deleted author is missing from cache,
    #     resolve self-DM & channel-post deleted authors accurately, and never overwrite FALLBACK_DELETED_AUTHOR (BUG 4D)
    _chat_author_raw = (
        "                } else if (name == null && messageObjectToReply.isFromUser()) {\n"
        "                    if (messageObjectToReply.messageOwner.from_id.channel_id != 0) {\n"
        "                        TLRPC.Chat chat = getMessagesController().getChat(messageObjectToReply.messageOwner.from_id.channel_id);\n"
        "                        if (chat == null) {\n"
        "                            return;\n"
        "                        }\n"
        '                        name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
        "                    } else {\n"
        "                        TLRPC.User user = getMessagesController().getUser(messageObjectToReply.messageOwner.from_id.user_id);\n"
        "                        if (user == null) {\n"
        "                            return;\n"
        "                        }\n"
        "                        name = UserObject.getUserName(user);\n"
        "                    }\n"
        "                } else if (name == null) {\n"
        "                    TLRPC.Chat chat = null;\n"
        "                    TLRPC.User user = null;\n"
        "                    if (ChatObject.isChannel(currentChat) && currentChat.megagroup && messageObjectToReply.isForwardedChannelPost()) {\n"
        "                        chat = getMessagesController().getChat(messageObjectToReply.messageOwner.fwd_from.from_id.channel_id);\n"
        "                    } else {\n"
        "                        final long did = messageObjectToReply.getSenderId();\n"
        "                        if (did < 0) {\n"
        "                            chat = getMessagesController().getChat(-did);\n"
        "                        } else {\n"
        "                            user = getMessagesController().getUser(did);\n"
        "                        }\n"
        "                    }\n"
        "                    if (chat == null && user == null) {\n"
        "                        return;\n"
        "                    }\n"
        "                    if (chat != null) {\n"
        '                        name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
        "                    } else {\n"
        "                        name = UserObject.getUserName(user);\n"
        "                    }"
    )
    _chat_author_v1 = (
        "                } else if (name == null && messageObjectToReply.isFromUser()) {\n"
        "                    final boolean colgramReplyingDeleted = org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId());\n"
        "                    if (messageObjectToReply.messageOwner.from_id.channel_id != 0) {\n"
        "                        TLRPC.Chat chat = getMessagesController().getChat(messageObjectToReply.messageOwner.from_id.channel_id);\n"
        "                        if (chat == null) {\n"
        "                            if (!colgramReplyingDeleted) return;\n"
        "                            name = org.colgram.core.ColgramDeletedReplyPolicy.FALLBACK_DELETED_AUTHOR;\n"
        "                        } else {\n"
        '                            name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
        "                        }\n"
        "                    } else {\n"
        "                        TLRPC.User user = getMessagesController().getUser(messageObjectToReply.messageOwner.from_id.user_id);\n"
        "                        if (user == null) {\n"
        "                            if (!colgramReplyingDeleted) return;\n"
        "                            name = org.colgram.core.ColgramDeletedReplyPolicy.FALLBACK_DELETED_AUTHOR;\n"
        "                        } else {\n"
        "                            name = UserObject.getUserName(user);\n"
        "                        }\n"
        "                    }\n"
        "                } else if (name == null) {\n"
        "                    final boolean colgramReplyingDeleted = org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId());\n"
        "                    TLRPC.Chat chat = null;\n"
        "                    TLRPC.User user = null;\n"
        "                    if (ChatObject.isChannel(currentChat) && currentChat.megagroup && messageObjectToReply.isForwardedChannelPost()) {\n"
        "                        chat = getMessagesController().getChat(messageObjectToReply.messageOwner.fwd_from.from_id.channel_id);\n"
        "                    } else {\n"
        "                        final long did = messageObjectToReply.getSenderId();\n"
        "                        if (did < 0) {\n"
        "                            chat = getMessagesController().getChat(-did);\n"
        "                        } else {\n"
        "                            user = getMessagesController().getUser(did);\n"
        "                        }\n"
        "                    }\n"
        "                    if (chat == null && user == null) {\n"
        "                        if (!colgramReplyingDeleted) {\n"
        "                            return;\n"
        "                        }\n"
        "                        name = org.colgram.core.ColgramDeletedReplyPolicy.FALLBACK_DELETED_AUTHOR;\n"
        "                    }\n"
        "                    if (chat != null) {\n"
        '                        name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
        "                    } else {\n"
        "                        name = UserObject.getUserName(user);\n"
        "                    }"
    )
    _chat_author_new = (
        "                } else if (name == null && messageObjectToReply.isFromUser()) {\n"
        "                    final boolean colgramReplyingDeleted = org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId());\n"
        "                    if (messageObjectToReply.messageOwner.from_id.channel_id != 0) {\n"
        "                        TLRPC.Chat chat = getMessagesController().getChat(messageObjectToReply.messageOwner.from_id.channel_id);\n"
        "                        if (chat == null) {\n"
        "                            if (!colgramReplyingDeleted) return;\n"
        "                            name = org.colgram.core.ColgramDeletedReplyPolicy.FALLBACK_DELETED_AUTHOR;\n"
        "                        } else {\n"
        '                            name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
        "                        }\n"
        "                    } else {\n"
        "                        TLRPC.User user = getMessagesController().getUser(messageObjectToReply.messageOwner.from_id.user_id);\n"
        "                        if (user == null) {\n"
        "                            if (!colgramReplyingDeleted) return;\n"
        "                            name = org.colgram.core.ColgramDeletedReplyPolicy.FALLBACK_DELETED_AUTHOR;\n"
        "                        } else {\n"
        "                            name = UserObject.getUserName(user);\n"
        "                        }\n"
        "                    }\n"
        "                } else if (name == null) {\n"
        "                    final boolean colgramReplyingDeleted = org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId());\n"
        "                    TLRPC.Chat chat = null;\n"
        "                    TLRPC.User user = null;\n"
        "                    if (ChatObject.isChannel(currentChat) && currentChat.megagroup && messageObjectToReply.isForwardedChannelPost()) {\n"
        "                        chat = getMessagesController().getChat(messageObjectToReply.messageOwner.fwd_from.from_id.channel_id);\n"
        "                    } else if (colgramReplyingDeleted && messageObjectToReply.messageOwner != null && messageObjectToReply.messageOwner.post\n"
        "                            && messageObjectToReply.messageOwner.peer_id != null && messageObjectToReply.messageOwner.peer_id.channel_id != 0) {\n"
        "                        chat = getMessagesController().getChat(messageObjectToReply.messageOwner.peer_id.channel_id);\n"
        "                    } else {\n"
        "                        long did = messageObjectToReply.getSenderId();\n"
        "                        if (colgramReplyingDeleted && did == 0L && messageObjectToReply.getDialogId() > 0L) {\n"
        "                            did = messageObjectToReply.isOutOwner() ? getUserConfig().getClientUserId() : messageObjectToReply.getDialogId();\n"
        "                        }\n"
        "                        if (did < 0) {\n"
        "                            chat = getMessagesController().getChat(-did);\n"
        "                        } else {\n"
        "                            user = getMessagesController().getUser(did);\n"
        "                        }\n"
        "                    }\n"
        "                    if (chat == null && user == null) {\n"
        "                        if (!colgramReplyingDeleted) {\n"
        "                            return;\n"
        "                        }\n"
        "                        name = org.colgram.core.ColgramDeletedReplyPolicy.FALLBACK_DELETED_AUTHOR;\n"
        "                    } else if (chat != null) {\n"
        '                        name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
        "                    } else if (user != null) {\n"
        "                        name = UserObject.getUserName(user);\n"
        "                    }"
    )
    _upgrade_or_patch(
        chat_path,
        [_chat_author_v1],
        _chat_author_raw,
        _chat_author_new,
        "ChatActivity.showFieldPanelForReply fallback author & non-clobbering else-if for deleted messages",
        eol_patch_fn,
        marker="} else if (user != null) {\n                        name = UserObject.getUserName(user);",
    )

    # 1B. ChatActivity: show deleted reply-bar title for BOTH normal replies AND text quotes inside deleted messages (BUG 4D)
    _chat_title_raw = (
        "                } else if (quote != null && !quote.todo && !quote.poll) {\n"
        "                    replyIconImageView.setImageResource(R.drawable.filled_reply_quote);\n"
        '                    nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyToQuote), name == null ? "" : name);\n'
        "                } else {\n"
        "                    if (messagePreviewParams == null || messagePreviewParams.hasSecretMessages || isQuickRepliesOrWelcomeMessagesMode()) {\n"
        "                        replyIconImageView.setImageResource(R.drawable.ic_ab_reply);\n"
        "                    } else {\n"
        "                        replyIconImageView.setImageResource(R.drawable.filled_reply_settings);\n"
        "                    }\n\n"
        "                    if (messageObjectToReply != null && messageObjectToReply.isEphemeral()) {\n"
        "                        final ColoredImageSpan coloredImageSpan = new ColoredImageSpan(R.drawable.mini_ephemeral_hidden_14);\n"
        "                        coloredImageSpan.setColorKey(Theme.key_chat_replyPanelName);\n"
        "                        SpannableStringBuilder ssb = new SpannableStringBuilder();\n"
        '                        ssb.append("* ");\n'
        '                        ssb.append(name == null ? LocaleController.formatString(R.string.ReplyTo, "") : name);\n'
        "                        ssb.setSpan(coloredImageSpan, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);\n"
        "                        nameText = ssb;\n"
        "                    } else {\n"
        '                        nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyTo), name == null ? "" : name);\n'
        "                    }"
    )
    _chat_title_v1 = (
        "                } else if (quote != null && !quote.todo && !quote.poll) {\n"
        "                    replyIconImageView.setImageResource(R.drawable.filled_reply_quote);\n"
        '                    nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyToQuote), name == null ? "" : name);\n'
        "                } else {\n"
        "                    if (messagePreviewParams == null || messagePreviewParams.hasSecretMessages || isQuickRepliesOrWelcomeMessagesMode()) {\n"
        "                        replyIconImageView.setImageResource(R.drawable.ic_ab_reply);\n"
        "                    } else {\n"
        "                        replyIconImageView.setImageResource(R.drawable.filled_reply_settings);\n"
        "                    }\n\n"
        "                    if (messageObjectToReply != null && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId())) {\n"
        '                        nameText = org.colgram.core.ColgramDeletedReplyPolicy.formatReplyBarTitle(name != null ? name.toString() : "");\n'
        "                    } else if (messageObjectToReply != null && messageObjectToReply.isEphemeral()) {\n"
        "                        final ColoredImageSpan coloredImageSpan = new ColoredImageSpan(R.drawable.mini_ephemeral_hidden_14);\n"
        "                        coloredImageSpan.setColorKey(Theme.key_chat_replyPanelName);\n"
        "                        SpannableStringBuilder ssb = new SpannableStringBuilder();\n"
        '                        ssb.append("* ");\n'
        '                        ssb.append(name == null ? LocaleController.formatString(R.string.ReplyTo, "") : name);\n'
        "                        ssb.setSpan(coloredImageSpan, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);\n"
        "                        nameText = ssb;\n"
        "                    } else {\n"
        '                        nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyTo), name == null ? "" : name);\n'
        "                    }"
    )
    _chat_title_new = (
        "                } else if (quote != null && !quote.todo && !quote.poll) {\n"
        "                    replyIconImageView.setImageResource(R.drawable.filled_reply_quote);\n"
        "                    if (messageObjectToReply != null && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId())) {\n"
        '                        nameText = org.colgram.core.ColgramDeletedReplyPolicy.formatReplyBarTitle(name != null ? name.toString() : "");\n'
        "                    } else {\n"
        '                        nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyToQuote), name == null ? "" : name);\n'
        "                    }\n"
        "                } else {\n"
        "                    if (messagePreviewParams == null || messagePreviewParams.hasSecretMessages || isQuickRepliesOrWelcomeMessagesMode()) {\n"
        "                        replyIconImageView.setImageResource(R.drawable.ic_ab_reply);\n"
        "                    } else {\n"
        "                        replyIconImageView.setImageResource(R.drawable.filled_reply_settings);\n"
        "                    }\n\n"
        "                    if (messageObjectToReply != null && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId())) {\n"
        '                        nameText = org.colgram.core.ColgramDeletedReplyPolicy.formatReplyBarTitle(name != null ? name.toString() : "");\n'
        "                    } else if (messageObjectToReply != null && messageObjectToReply.isEphemeral()) {\n"
        "                        final ColoredImageSpan coloredImageSpan = new ColoredImageSpan(R.drawable.mini_ephemeral_hidden_14);\n"
        "                        coloredImageSpan.setColorKey(Theme.key_chat_replyPanelName);\n"
        "                        SpannableStringBuilder ssb = new SpannableStringBuilder();\n"
        '                        ssb.append("* ");\n'
        '                        ssb.append(name == null ? LocaleController.formatString(R.string.ReplyTo, "") : name);\n'
        "                        ssb.setSpan(coloredImageSpan, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);\n"
        "                        nameText = ssb;\n"
        "                    } else {\n"
        '                        nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyTo), name == null ? "" : name);\n'
        "                    }"
    )
    _upgrade_or_patch(
        chat_path,
        [_chat_title_v1],
        _chat_title_raw,
        _chat_title_new,
        "ChatActivity.showFieldPanelForReply deleted-message subtitle for normal & quote replies",
        eol_patch_fn,
        marker=(
            "                    replyIconImageView.setImageResource(R.drawable.filled_reply_quote);\n"
            "                    if (messageObjectToReply != null && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted("
        ),
    )

    # 1C. ChatActivity: strip leading blockquote prefix in reply-bar preview when replying to a deleted-reply (BUG 4C)
    _upgrade_or_patch(
        chat_path,
        [
            (
                "                } else if (messageObjectToReply.messageText != null || messageObjectToReply.caption != null) {\n"
                "                    CharSequence mess = new SpannableStringBuilder(messageObjectToReply.caption != null ? messageObjectToReply.caption : messageObjectToReply.messageText);\n"
                "                    mess = FormattedDateSpan.restoreFormatedDateEntities(mess);\n"
                "                    sourceText = mess;\n"
                "                    if (mess.length() > 150) {\n"
                "                        mess = mess.subSequence(0, 150);\n"
                "                    }\n"
                "                    mess = AndroidUtilities.replaceNewLines(mess);\n"
                "                    if (mess instanceof Spannable) {\n"
                "                        // big emoji-only messages carry large emoji spans and lottie-frame spans, re-create them at reply size\n"
                "                        final Spannable spannable = (Spannable) mess;\n"
                "                        for (Emoji.EmojiSpan span : spannable.getSpans(0, spannable.length(), Emoji.EmojiSpan.class)) {\n"
                "                            spannable.removeSpan(span);\n"
                "                        }\n"
                "                        for (AnimatedEmojiSpan span : spannable.getSpans(0, spannable.length(), AnimatedEmojiSpan.class)) {\n"
                "                            if (span.standard) {\n"
                "                                spannable.removeSpan(span);\n"
                "                            }\n"
                "                        }\n"
                "                    }\n"
                "                    mess = Emoji.replaceEmoji(mess, replyObjectTextView.getPaint().getFontMetricsInt(), false);\n"
                "                    if (messageObjectToReply.messageOwner != null && messageObjectToReply.messageOwner.entities != null) {\n"
                "                        mess = MessageObject.replaceAnimatedEmoji(mess, messageObjectToReply.messageOwner.entities, replyObjectTextView.getPaint().getFontMetricsInt());\n"
                "                    }\n"
                "                    replyObjectText = mess;\n"
                "                }"
            ),
        ],
        (
            "                } else if (messageObjectToReply.messageText != null || messageObjectToReply.caption != null) {\n"
            "                    CharSequence mess = new SpannableStringBuilder(messageObjectToReply.caption != null ? messageObjectToReply.caption : messageObjectToReply.messageText);\n"
            "                    mess = FormattedDateSpan.restoreFormatedDateEntities(mess);\n"
            "                    sourceText = mess;\n"
            "                    if (mess.length() > 150) {\n"
            "                        mess = mess.subSequence(0, 150);\n"
            "                    }\n"
            "                    mess = AndroidUtilities.replaceNewLines(mess);\n"
            "                    mess = Emoji.replaceEmoji(mess, replyObjectTextView.getPaint().getFontMetricsInt(), false);\n"
            "                    if (messageObjectToReply.messageOwner != null && messageObjectToReply.messageOwner.entities != null) {\n"
            "                        mess = MessageObject.replaceAnimatedEmoji(mess, messageObjectToReply.messageOwner.entities, replyObjectTextView.getPaint().getFontMetricsInt());\n"
            "                    }\n"
            "                    replyObjectText = mess;\n"
            "                }"
        ),
        (
            "                } else if (messageObjectToReply.messageText != null || messageObjectToReply.caption != null) {\n"
            "                    CharSequence colgramBasePreview = messageObjectToReply.caption != null ? messageObjectToReply.caption : messageObjectToReply.messageText;\n"
            "                    boolean colgramStrippedLeadingQuote = false;\n"
            "                    if (replyingQuote == null && messageObjectToReply.messageOwner != null\n"
            "                            && messageObjectToReply.messageOwner.entities != null\n"
            "                            && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObjectToReply.getDialogId(), messageObjectToReply.getId())) {\n"
            "                        int colgramLeadBqEnd = 0;\n"
            "                        for (int ci = 0; ci < messageObjectToReply.messageOwner.entities.size(); ci++) {\n"
            "                            TLRPC.MessageEntity ce = messageObjectToReply.messageOwner.entities.get(ci);\n"
            "                            if (ce instanceof TLRPC.TL_messageEntityBlockquote && ce.offset == 0 && ce.length > colgramLeadBqEnd) {\n"
            "                                colgramLeadBqEnd = ce.length;\n"
            "                            }\n"
            "                        }\n"
            "                        if (colgramLeadBqEnd > 0) {\n"
            "                            String colgramRawPreview = colgramBasePreview.toString();\n"
            "                            String colgramCleanPreview = org.colgram.core.ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(colgramRawPreview, colgramLeadBqEnd);\n"
            "                            if (!colgramCleanPreview.equals(colgramRawPreview)) {\n"
            "                                colgramBasePreview = colgramCleanPreview;\n"
            "                                colgramStrippedLeadingQuote = true;\n"
            "                                entities = null;\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                    CharSequence mess = new SpannableStringBuilder(colgramBasePreview);\n"
            "                    mess = FormattedDateSpan.restoreFormatedDateEntities(mess);\n"
            "                    sourceText = mess;\n"
            "                    if (mess.length() > 150) {\n"
            "                        mess = mess.subSequence(0, 150);\n"
            "                    }\n"
            "                    mess = AndroidUtilities.replaceNewLines(mess);\n"
            "                    if (mess instanceof Spannable) {\n"
            "                        // big emoji-only messages carry large emoji spans and lottie-frame spans, re-create them at reply size\n"
            "                        final Spannable spannable = (Spannable) mess;\n"
            "                        for (Emoji.EmojiSpan span : spannable.getSpans(0, spannable.length(), Emoji.EmojiSpan.class)) {\n"
            "                            spannable.removeSpan(span);\n"
            "                        }\n"
            "                        for (AnimatedEmojiSpan span : spannable.getSpans(0, spannable.length(), AnimatedEmojiSpan.class)) {\n"
            "                            if (span.standard) {\n"
            "                                spannable.removeSpan(span);\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                    mess = Emoji.replaceEmoji(mess, replyObjectTextView.getPaint().getFontMetricsInt(), false);\n"
            "                    if (!colgramStrippedLeadingQuote && messageObjectToReply.messageOwner != null && messageObjectToReply.messageOwner.entities != null) {\n"
            "                        mess = MessageObject.replaceAnimatedEmoji(mess, messageObjectToReply.messageOwner.entities, replyObjectTextView.getPaint().getFontMetricsInt());\n"
            "                    }\n"
            "                    replyObjectText = mess;\n"
            "                }"
        ),
        "ChatActivity.showFieldPanelForReply strip nested leading blockquote preview on deleted-reply",
        eol_patch_fn,
        marker="ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(colgramRawPreview, colgramLeadBqEnd)",
    )

    # 1D. ChatActivity: inside preserveIds, refresh active reply bar instead of wiping replyingMessageObject (BUG 4E)
    if os.path.isfile(chat_path):
        with open(chat_path, "r", encoding="utf-8", errors="ignore", newline="") as _cf:
            _chat_norm = _cf.read().replace("\r\n", "\n")
        if "for (Integer messageId : preserveIds)" in _chat_norm:
            _eol_replace(
                chat_path,
                (
                    "                    if (replyingMessageObject != null && replyingMessageObject.getId() == messageId) {\n"
                    "                        replyingMessageObject = null;\n"
                    "                        replyingQuote = null;\n"
                    "                        fallbackFieldPanel();\n"
                    "                    }\n"
                    "                    if (editingMessageObject != null && editingMessageObject.getId() == messageId) {\n"
                    "                        hideFieldPanel(true);\n"
                    "                    }\n"
                    "                    for (int sIdx = 0; sIdx <= 1; sIdx++) {\n"
                    "                        if (selectedMessagesIds[sIdx].indexOfKey(messageId) >= 0) {\n"
                    "                            selectedMessagesIds[sIdx].remove(messageId);\n"
                    "                            selectedMessagesCanCopyIds[sIdx].remove(messageId);\n"
                    "                            selectedMessagesCanStarIds[sIdx].remove(messageId);\n"
                    "                            selectionTouched = true;\n"
                    "                        }\n"
                    "                    }\n"
                    "                    // CRITICAL: Check if this message actually belongs to the open chat BEFORE marking dialog_id deleted!\n"
                    "                    // Otherwise remote private-chat deletes (channelId == 0) poison unrelated open chats!\n"
                    "                    if (retained == null || retained.deleted) {\n"
                    "                        continue;\n"
                    "                    }\n"
                    "                    org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(retained.getDialogId(), messageId);\n"
                    "                    if (retained.getDialogId() != dialog_id) {\n"
                    "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(dialog_id, messageId);\n"
                    "                    }"
                ),
                (
                    "                    boolean colgramKeepActiveReply = false;\n"
                    "                    if (replyingMessageObject != null && replyingMessageObject.getId() == messageId) {\n"
                    "                        if (retained != null && !retained.deleted) {\n"
                    "                            colgramKeepActiveReply = true;\n"
                    "                        } else {\n"
                    "                            replyingMessageObject = null;\n"
                    "                            replyingQuote = null;\n"
                    "                            fallbackFieldPanel();\n"
                    "                        }\n"
                    "                    }\n"
                    "                    if (editingMessageObject != null && editingMessageObject.getId() == messageId) {\n"
                    "                        hideFieldPanel(true);\n"
                    "                    }\n"
                    "                    for (int sIdx = 0; sIdx <= 1; sIdx++) {\n"
                    "                        if (selectedMessagesIds[sIdx].indexOfKey(messageId) >= 0) {\n"
                    "                            selectedMessagesIds[sIdx].remove(messageId);\n"
                    "                            selectedMessagesCanCopyIds[sIdx].remove(messageId);\n"
                    "                            selectedMessagesCanStarIds[sIdx].remove(messageId);\n"
                    "                            selectionTouched = true;\n"
                    "                        }\n"
                    "                    }\n"
                    "                    // CRITICAL: Check if this message actually belongs to the open chat BEFORE marking dialog_id deleted!\n"
                    "                    // Otherwise remote private-chat deletes (channelId == 0) poison unrelated open chats!\n"
                    "                    if (retained == null || retained.deleted) {\n"
                    "                        continue;\n"
                    "                    }\n"
                    "                    org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(retained.getDialogId(), messageId);\n"
                    "                    if (retained.getDialogId() != dialog_id) {\n"
                    "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(dialog_id, messageId);\n"
                    "                    }\n"
                    "                    if (colgramKeepActiveReply && replyingMessageObject != null && replyingMessageObject.getId() == messageId) {\n"
                    "                        if (replyingQuote != null) {\n"
                    "                            showFieldPanelForReplyQuote(replyingMessageObject, replyingQuote);\n"
                    "                        } else {\n"
                    "                            showFieldPanelForReply(replyingMessageObject);\n"
                    "                        }\n"
                    "                    }"
                ),
                "ChatActivity.processDeletedMessages preserveIds upgrade active reply bar to deleted indicator",
                eol_patch_fn,
                marker="boolean colgramKeepActiveReply = false;",
            )

    # 2A. SendMessagesHelper: AyuGram-style formatted Blockquote + accurate sender/InputUser/nested-quote builders (BUG 4A, 4B, 4C, 4F)
    _smh_helpers_v1 = (
        "    private static String colgramDescribeDeletedMedia(MessageObject msg) {\n"
        "        if (msg == null || msg.messageOwner == null) return \"\";\n"
        "        if (msg.isSticker() || msg.isAnimatedSticker()) return \"[Стикер]\";\n"
        "        if (msg.isGif()) return \"[GIF]\";\n"
        "        if (msg.isRoundVideo()) return \"[Кружок]\";\n"
        "        if (msg.isVoice()) return \"[Голосовое сообщение]\";\n"
        "        if (msg.isVideo()) return \"[Видео]\";\n"
        "        if (msg.isPhoto()) return \"[Фото]\";\n"
        "        if (msg.isMusic()) return \"[Аудио]\";\n"
        "        if (msg.messageOwner.media instanceof TLRPC.TL_messageMediaPoll) return \"[Опрос]\";\n"
        "        if (msg.messageOwner.media instanceof TLRPC.TL_messageMediaGeo || msg.messageOwner.media instanceof TLRPC.TL_messageMediaVenue) return \"[Геолокация]\";\n"
        "        if (msg.messageOwner.media instanceof TLRPC.TL_messageMediaContact) return \"[Контакт]\";\n"
        "        if (msg.isDocument()) return \"[Файл]\";\n"
        "        return \"\";\n"
        "    }\n\n"
        "    private org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply colgramBuildDeletedReplyPayload(\n"
        "            MessageObject deletedMsg,\n"
        "            ChatActivity.ReplyQuote quote,\n"
        "            String userText,\n"
        "            ArrayList<TLRPC.MessageEntity> inEntities,\n"
        "            int maxLen,\n"
        "            TLRPC.InputUser[] outInputUser) {\n"
        "        MessagesController mc = getMessagesController();\n"
        "        long senderPeerId = deletedMsg.getSenderId();\n"
        "        if (senderPeerId == 0L && deletedMsg.messageOwner != null && deletedMsg.messageOwner.from_id != null) {\n"
        "            senderPeerId = MessageObject.getPeerId(deletedMsg.messageOwner.from_id);\n"
        "        }\n"
        "        if (senderPeerId == 0L) {\n"
        "            senderPeerId = deletedMsg.getDialogId();\n"
        "        }\n"
        "        String authorName = \"\";\n"
        "        String username = \"\";\n"
        "        boolean hasInputUser = false;\n"
        "        if (senderPeerId > 0L) {\n"
        "            TLRPC.User u = mc.getUser(senderPeerId);\n"
        "            if (u != null) {\n"
        "                authorName = UserObject.getUserName(u);\n"
        "                username = UserObject.getPublicUsername(u);\n"
        "                TLRPC.InputUser inUser = mc.getInputUser(u);\n"
        "                if (inUser != null && !(inUser instanceof TLRPC.TL_inputUserEmpty)) {\n"
        "                    hasInputUser = true;\n"
        "                    if (outInputUser != null && outInputUser.length > 0) {\n"
        "                        outInputUser[0] = inUser;\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        } else if (senderPeerId < 0L) {\n"
        "            TLRPC.Chat c = mc.getChat(-senderPeerId);\n"
        "            if (c != null) {\n"
        "                authorName = c.title != null ? c.title : \"\";\n"
        "                username = ChatObject.getPublicUsername(c);\n"
        "            }\n"
        "        }\n"
        "        String quotedText = (quote != null && !quote.todo && !quote.poll && !TextUtils.isEmpty(quote.getText()))\n"
        "                ? quote.getText()\n"
        "                : (deletedMsg.messageOwner != null && deletedMsg.messageOwner.message != null ? deletedMsg.messageOwner.message : \"\");\n"
        "        String mediaLabel = (quote != null && !TextUtils.isEmpty(quote.getText())) ? \"\" : colgramDescribeDeletedMedia(deletedMsg);\n"
        "        java.util.List<org.colgram.core.ColgramDeletedReplyPolicy.InputEntitySpan> spans = new java.util.ArrayList<>();\n"
        "        if (inEntities != null) {\n"
        "            for (int i = 0; i < inEntities.size(); i++) {\n"
        "                TLRPC.MessageEntity e = inEntities.get(i);\n"
        "                if (e != null) {\n"
        "                    spans.add(new org.colgram.core.ColgramDeletedReplyPolicy.InputEntitySpan(i, e.offset, e.length));\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        return org.colgram.core.ColgramDeletedReplyPolicy.composeDeletedReply(\n"
        "                authorName, senderPeerId, hasInputUser, username, quotedText, mediaLabel, userText, spans, maxLen);\n"
        "    }\n\n"
        "    private ArrayList<TLRPC.MessageEntity> colgramMaterializeDeletedReplyEntities(\n"
        "            org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply composed,\n"
        "            TLRPC.InputUser authorInputUser,\n"
        "            ArrayList<TLRPC.MessageEntity> origEntities) {\n"
        "        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();\n"
        "        for (org.colgram.core.ColgramDeletedReplyPolicy.EntitySpec spec : composed.generatedEntities) {\n"
        "            if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_BLOCKQUOTE) {\n"
        "                TLRPC.TL_messageEntityBlockquote bq = new TLRPC.TL_messageEntityBlockquote();\n"
        "                bq.offset = spec.offset;\n"
        "                bq.length = spec.length;\n"
        "                bq.collapsed = spec.collapsed;\n"
        "                if (spec.collapsed) {\n"
        "                    bq.flags |= 1;\n"
        "                }\n"
        "                out.add(bq);\n"
        "            } else if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_BOLD) {\n"
        "                TLRPC.TL_messageEntityBold bold = new TLRPC.TL_messageEntityBold();\n"
        "                bold.offset = spec.offset;\n"
        "                bold.length = spec.length;\n"
        "                out.add(bold);\n"
        "            } else if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_MENTION_NAME && authorInputUser != null) {\n"
        "                TLRPC.TL_inputMessageEntityMentionName mn = new TLRPC.TL_inputMessageEntityMentionName();\n"
        "                mn.offset = spec.offset;\n"
        "                mn.length = spec.length;\n"
        "                mn.user_id = authorInputUser;\n"
        "                out.add(mn);\n"
        "            } else if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_TEXT_URL && spec.url != null) {\n"
        "                TLRPC.TL_messageEntityTextUrl tu = new TLRPC.TL_messageEntityTextUrl();\n"
        "                tu.offset = spec.offset;\n"
        "                tu.length = spec.length;\n"
        "                tu.url = spec.url;\n"
        "                out.add(tu);\n"
        "            }\n"
        "        }\n"
        "        if (origEntities != null) {\n"
        "            for (org.colgram.core.ColgramDeletedReplyPolicy.InputEntitySpan sh : composed.shiftedUserEntities) {\n"
        "                if (sh.index >= 0 && sh.index < origEntities.size()) {\n"
        "                    TLRPC.MessageEntity orig = origEntities.get(sh.index);\n"
        "                    if (orig != null) {\n"
        "                        orig.offset = sh.offset;\n"
        "                        orig.length = sh.length;\n"
        "                        out.add(orig);\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        return out;\n"
        "    }\n\n"
        "    public void sendMessage(SendMessageParams sendMessageParams) {"
    )
    _smh_helpers_new = (
        "    private final Object colgramDeletedReplyAlbumLock = new Object();\n"
        "    private long colgramLastDeletedReplyGroupPeer;\n"
        "    private long colgramLastDeletedReplyGroupId;\n\n"
        "    private static int colgramFindLeadingBlockquoteEnd(MessageObject msg) {\n"
        "        if (msg == null || msg.messageOwner == null || msg.messageOwner.entities == null) {\n"
        "            return 0;\n"
        "        }\n"
        "        int bestEnd = 0;\n"
        "        for (int i = 0; i < msg.messageOwner.entities.size(); i++) {\n"
        "            TLRPC.MessageEntity ent = msg.messageOwner.entities.get(i);\n"
        "            if (ent instanceof TLRPC.TL_messageEntityBlockquote && ent.offset == 0 && ent.length > bestEnd) {\n"
        "                bestEnd = ent.length;\n"
        "            }\n"
        "        }\n"
        "        return bestEnd;\n"
        "    }\n\n"
        "    private static String colgramDescribeDeletedMedia(MessageObject msg) {\n"
        "        if (msg == null || msg.messageOwner == null) return \"\";\n"
        "        if (msg.isSticker() || msg.isAnimatedSticker()) return \"[Стикер]\";\n"
        "        if (msg.isGif()) return \"[GIF]\";\n"
        "        if (msg.isRoundVideo()) return \"[Кружок]\";\n"
        "        if (msg.isVoice()) return \"[Голосовое сообщение]\";\n"
        "        if (msg.isVideo()) return \"[Видео]\";\n"
        "        if (msg.isPhoto()) return \"[Фото]\";\n"
        "        if (msg.isMusic()) return \"[Аудио]\";\n"
        "        if (msg.messageOwner.media instanceof TLRPC.TL_messageMediaPoll) return \"[Опрос]\";\n"
        "        if (msg.messageOwner.media instanceof TLRPC.TL_messageMediaGeo || msg.messageOwner.media instanceof TLRPC.TL_messageMediaVenue) return \"[Геолокация]\";\n"
        "        if (msg.messageOwner.media instanceof TLRPC.TL_messageMediaContact) return \"[Контакт]\";\n"
        "        if (msg.isDocument()) return \"[Файл]\";\n"
        "        return \"\";\n"
        "    }\n\n"
        "    private org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply colgramBuildDeletedReplyPayload(\n"
        "            MessageObject deletedMsg,\n"
        "            ChatActivity.ReplyQuote quote,\n"
        "            String userText,\n"
        "            ArrayList<TLRPC.MessageEntity> inEntities,\n"
        "            int maxLen,\n"
        "            TLRPC.InputUser[] outInputUser) {\n"
        "        MessagesController mc = getMessagesController();\n"
        "        long senderPeerId;\n"
        "        if (deletedMsg.messageOwner != null && deletedMsg.messageOwner.post\n"
        "                && deletedMsg.messageOwner.peer_id != null && deletedMsg.messageOwner.peer_id.channel_id != 0) {\n"
        "            senderPeerId = -deletedMsg.messageOwner.peer_id.channel_id;\n"
        "        } else if (deletedMsg.messageOwner != null && deletedMsg.messageOwner.from_id != null) {\n"
        "            senderPeerId = MessageObject.getPeerId(deletedMsg.messageOwner.from_id);\n"
        "        } else if (deletedMsg.getDialogId() > 0L) {\n"
        "            senderPeerId = deletedMsg.isOutOwner() ? getUserConfig().getClientUserId() : deletedMsg.getDialogId();\n"
        "        } else {\n"
        "            long rawSender = deletedMsg.getSenderId();\n"
        "            senderPeerId = rawSender != 0L ? rawSender : deletedMsg.getDialogId();\n"
        "        }\n"
        "        String authorName = \"\";\n"
        "        String username = \"\";\n"
        "        boolean hasInputUser = false;\n"
        "        if (senderPeerId > 0L) {\n"
        "            TLRPC.User u = mc.getUser(senderPeerId);\n"
        "            if (u != null) {\n"
        "                authorName = UserObject.getUserName(u);\n"
        "                username = UserObject.getPublicUsername(u);\n"
        "                if (senderPeerId == getUserConfig().getClientUserId()) {\n"
        "                    if (u.access_hash != 0L) {\n"
        "                        TLRPC.TL_inputUser selfInput = new TLRPC.TL_inputUser();\n"
        "                        selfInput.user_id = u.id;\n"
        "                        selfInput.access_hash = u.access_hash;\n"
        "                        hasInputUser = true;\n"
        "                        if (outInputUser != null && outInputUser.length > 0) {\n"
        "                            outInputUser[0] = selfInput;\n"
        "                        }\n"
        "                    }\n"
        "                } else {\n"
        "                    TLRPC.InputUser inUser = mc.getInputUser(u);\n"
        "                    boolean validInputUser = (inUser instanceof TLRPC.TL_inputUser && inUser.access_hash != 0L)\n"
        "                            || (inUser instanceof TLRPC.TL_inputUserFromMessage);\n"
        "                    if (validInputUser) {\n"
        "                        hasInputUser = true;\n"
        "                        if (outInputUser != null && outInputUser.length > 0) {\n"
        "                            outInputUser[0] = inUser;\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        } else if (senderPeerId < 0L) {\n"
        "            TLRPC.Chat c = mc.getChat(-senderPeerId);\n"
        "            if (c != null) {\n"
        "                authorName = c.title != null ? c.title : \"\";\n"
        "                username = ChatObject.getPublicUsername(c);\n"
        "            }\n"
        "        }\n"
        "        String quotedText;\n"
        "        if (quote != null && !quote.todo && !quote.poll && !TextUtils.isEmpty(quote.getText())) {\n"
        "            quotedText = quote.getText();\n"
        "        } else {\n"
        "            String rawText = deletedMsg.messageOwner != null && deletedMsg.messageOwner.message != null\n"
        "                    ? deletedMsg.messageOwner.message : \"\";\n"
        "            int leadingBqEnd = colgramFindLeadingBlockquoteEnd(deletedMsg);\n"
        "            quotedText = leadingBqEnd > 0\n"
        "                    ? org.colgram.core.ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(rawText, leadingBqEnd)\n"
        "                    : rawText;\n"
        "        }\n"
        "        String mediaLabel = (quote != null && !TextUtils.isEmpty(quote.getText())) ? \"\" : colgramDescribeDeletedMedia(deletedMsg);\n"
        "        java.util.List<org.colgram.core.ColgramDeletedReplyPolicy.InputEntitySpan> spans = new java.util.ArrayList<>();\n"
        "        if (inEntities != null) {\n"
        "            for (int i = 0; i < inEntities.size(); i++) {\n"
        "                TLRPC.MessageEntity e = inEntities.get(i);\n"
        "                if (e != null) {\n"
        "                    spans.add(new org.colgram.core.ColgramDeletedReplyPolicy.InputEntitySpan(i, e.offset, e.length));\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        return org.colgram.core.ColgramDeletedReplyPolicy.composeDeletedReply(\n"
        "                authorName, senderPeerId, hasInputUser, username, quotedText, mediaLabel, userText, spans, maxLen);\n"
        "    }\n\n"
        "    private ArrayList<TLRPC.MessageEntity> colgramMaterializeDeletedReplyEntities(\n"
        "            org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply composed,\n"
        "            TLRPC.InputUser authorInputUser,\n"
        "            ArrayList<TLRPC.MessageEntity> origEntities) {\n"
        "        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();\n"
        "        for (org.colgram.core.ColgramDeletedReplyPolicy.EntitySpec spec : composed.generatedEntities) {\n"
        "            if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_BLOCKQUOTE) {\n"
        "                TLRPC.TL_messageEntityBlockquote bq = new TLRPC.TL_messageEntityBlockquote();\n"
        "                bq.offset = spec.offset;\n"
        "                bq.length = spec.length;\n"
        "                bq.collapsed = spec.collapsed;\n"
        "                if (spec.collapsed) {\n"
        "                    bq.flags |= 1;\n"
        "                }\n"
        "                out.add(bq);\n"
        "            } else if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_BOLD) {\n"
        "                TLRPC.TL_messageEntityBold bold = new TLRPC.TL_messageEntityBold();\n"
        "                bold.offset = spec.offset;\n"
        "                bold.length = spec.length;\n"
        "                out.add(bold);\n"
        "            } else if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_MENTION_NAME && authorInputUser != null) {\n"
        "                TLRPC.TL_inputMessageEntityMentionName mn = new TLRPC.TL_inputMessageEntityMentionName();\n"
        "                mn.offset = spec.offset;\n"
        "                mn.length = spec.length;\n"
        "                mn.user_id = authorInputUser;\n"
        "                out.add(mn);\n"
        "            } else if (spec.kind == org.colgram.core.ColgramDeletedReplyPolicy.ENTITY_TEXT_URL && spec.url != null) {\n"
        "                TLRPC.TL_messageEntityTextUrl tu = new TLRPC.TL_messageEntityTextUrl();\n"
        "                tu.offset = spec.offset;\n"
        "                tu.length = spec.length;\n"
        "                tu.url = spec.url;\n"
        "                out.add(tu);\n"
        "            }\n"
        "        }\n"
        "        if (origEntities != null) {\n"
        "            for (org.colgram.core.ColgramDeletedReplyPolicy.InputEntitySpan sh : composed.shiftedUserEntities) {\n"
        "                if (sh.index >= 0 && sh.index < origEntities.size()) {\n"
        "                    TLRPC.MessageEntity orig = origEntities.get(sh.index);\n"
        "                    if (orig != null) {\n"
        "                        orig.offset = sh.offset;\n"
        "                        orig.length = sh.length;\n"
        "                        out.add(orig);\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        return out;\n"
        "    }\n\n"
        "    public void sendMessage(SendMessageParams sendMessageParams) {"
    )
    _upgrade_or_patch(
        smh_path,
        [_smh_helpers_v1],
        "    public void sendMessage(SendMessageParams sendMessageParams) {",
        _smh_helpers_new,
        "SendMessagesHelper.java add/upgrade deleted-message reply builders (4A/4B/4C)",
        eol_patch_fn,
        marker="private static int colgramFindLeadingBlockquoteEnd(MessageObject msg)",
    )

    # 2B. SendMessagesHelper.sendMessage: safeTop + forum topic preservation + album dedup (BUG 4F)
    _smh_send_raw = (
        "        if (replyQuote != null && replyQuote.message != null && replyToMsg != null) {\n"
        "            replyToMsg = replyQuote.message;\n"
        "        }"
    )
    _smh_send_v1_tmpl = (
        "        if (replyQuote != null && replyQuote.message != null && replyToMsg != null) {\n"
        "            replyToMsg = replyQuote.message;\n"
        "        }\n"
        "        if (retryMessageObject == null && replyToMsg != null && !DialogObject.isEncryptedDialog(peer)\n"
        "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(replyToMsg.getDialogId(), replyToMsg.getId())) {\n"
        "            TLRPC.InputUser[] colgramAuthorHolder = new TLRPC.InputUser[1];\n"
        "            boolean colgramCaptionableMedia = message == null && (photo != null || videoEditedInfo != null\n"
        "                    || (document != null && !MessageObject.isStickerDocument(document)\n"
        "                            && !MessageObject.isAnimatedStickerDocument(document)\n"
        "                            && !MessageObject.isRoundVideoDocument(document)\n"
        "                            && !MessageObject.isVoiceDocument(document)));\n"
        "            if (message != null) {\n"
        "                if (entities == null || entities.isEmpty()) {\n"
        "                    CharSequence[] seq = new CharSequence[]{message};\n"
        "                    ArrayList<TLRPC.MessageEntity> parsed = getMediaDataController().getEntities(seq, searchLinks);\n"
        "                    message = seq[0] != null ? seq[0].toString() : message;\n"
        "                    if (parsed != null && !parsed.isEmpty()) entities = parsed;\n"
        "                }\n"
        "                org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply comp = colgramBuildDeletedReplyPayload(\n"
        "                        replyToMsg, replyQuote, message, entities,\n"
        "                        org.colgram.core.ColgramDeletedReplyPolicy.MAX_TEXT_UTF16_LEN, colgramAuthorHolder);\n"
        "                message = comp.fullText;\n"
        "                entities = colgramMaterializeDeletedReplyEntities(comp, colgramAuthorHolder[0], entities);\n"
        "                sendMessageParams.message = message;\n"
        "                sendMessageParams.entities = entities;\n"
        "            } else if (colgramCaptionableMedia) {\n"
        "                String baseCap = caption != null ? caption : \"\";\n"
        "                if ((entities == null || entities.isEmpty()) && !baseCap.isEmpty()) {\n"
        "                    CharSequence[] seq = new CharSequence[]{baseCap};\n"
        "                    ArrayList<TLRPC.MessageEntity> parsed = getMediaDataController().getEntities(seq, searchLinks);\n"
        "                    baseCap = seq[0] != null ? seq[0].toString() : baseCap;\n"
        "                    if (parsed != null && !parsed.isEmpty()) entities = parsed;\n"
        "                }\n"
        "                org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply comp = colgramBuildDeletedReplyPayload(\n"
        "                        replyToMsg, replyQuote, baseCap, entities,\n"
        "                        org.colgram.core.ColgramDeletedReplyPolicy.MAX_CAPTION_UTF16_LEN, colgramAuthorHolder);\n"
        "                caption = comp.fullText;\n"
        "                entities = colgramMaterializeDeletedReplyEntities(comp, colgramAuthorHolder[0], entities);\n"
        "                sendMessageParams.caption = caption;\n"
        "                sendMessageParams.entities = entities;\n"
        "            } else {\n"
        "                org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply comp = colgramBuildDeletedReplyPayload(\n"
        "                        replyToMsg, replyQuote, \"\", null,\n"
        "                        org.colgram.core.ColgramDeletedReplyPolicy.MAX_TEXT_UTF16_LEN, colgramAuthorHolder);\n"
        "                ArrayList<TLRPC.MessageEntity> quoteEnts = colgramMaterializeDeletedReplyEntities(comp, colgramAuthorHolder[0], null);\n"
        "                sendMessage(SendMessageParams.of(comp.fullText, peer, %s, null, false, quoteEnts, null, null, notify, scheduleDate, 0, null, false));\n"
        "            }\n"
        "            replyToMsg = replyToTopMsg;\n"
        "            replyQuote = null;\n"
        "            sendMessageParams.replyToMsg = replyToTopMsg;\n"
        "            sendMessageParams.replyQuote = null;\n"
        "        }"
    )
    _smh_send_v1_null = _smh_send_v1_tmpl % "null, null"
    _smh_send_v1_top = _smh_send_v1_tmpl % "replyToTopMsg, replyToTopMsg"
    _smh_send_new = (
        "        if (replyQuote != null && replyQuote.message != null && replyToMsg != null) {\n"
        "            replyToMsg = replyQuote.message;\n"
        "        }\n"
        "        if (retryMessageObject == null && replyToMsg != null && !DialogObject.isEncryptedDialog(peer)\n"
        "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(replyToMsg.getDialogId(), replyToMsg.getId())) {\n"
        "            MessageObject colgramSafeTop = (replyToTopMsg != null\n"
        "                    && !org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(replyToTopMsg.getDialogId(), replyToTopMsg.getId()))\n"
        "                    ? replyToTopMsg : null;\n"
        "            long colgramAlbumGroupId = 0L;\n"
        "            if (params != null && params.containsKey(\"groupId\")) {\n"
        "                String colgramGroupIdStr = params.get(\"groupId\");\n"
        "                if (colgramGroupIdStr != null) {\n"
        "                    colgramAlbumGroupId = Utilities.parseLong(colgramGroupIdStr);\n"
        "                }\n"
        "            }\n"
        "            boolean colgramSkipDuplicateAlbumQuote = false;\n"
        "            if (colgramAlbumGroupId != 0L) {\n"
        "                synchronized (colgramDeletedReplyAlbumLock) {\n"
        "                    if (colgramLastDeletedReplyGroupPeer == peer && colgramLastDeletedReplyGroupId == colgramAlbumGroupId) {\n"
        "                        colgramSkipDuplicateAlbumQuote = true;\n"
        "                    } else {\n"
        "                        colgramLastDeletedReplyGroupPeer = peer;\n"
        "                        colgramLastDeletedReplyGroupId = colgramAlbumGroupId;\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            if (!colgramSkipDuplicateAlbumQuote) {\n"
        "                TLRPC.InputUser[] colgramAuthorHolder = new TLRPC.InputUser[1];\n"
        "                boolean colgramCaptionableMedia = message == null && (photo != null || videoEditedInfo != null\n"
        "                        || (document != null && !MessageObject.isStickerDocument(document)\n"
        "                                && !MessageObject.isAnimatedStickerDocument(document)\n"
        "                                && !MessageObject.isRoundVideoDocument(document)\n"
        "                                && !MessageObject.isVoiceDocument(document)));\n"
        "                if (message != null) {\n"
        "                    if (entities == null || entities.isEmpty()) {\n"
        "                        CharSequence[] seq = new CharSequence[]{message};\n"
        "                        ArrayList<TLRPC.MessageEntity> parsed = getMediaDataController().getEntities(seq, searchLinks);\n"
        "                        message = seq[0] != null ? seq[0].toString() : message;\n"
        "                        if (parsed != null && !parsed.isEmpty()) entities = parsed;\n"
        "                    }\n"
        "                    org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply comp = colgramBuildDeletedReplyPayload(\n"
        "                            replyToMsg, replyQuote, message, entities,\n"
        "                            org.colgram.core.ColgramDeletedReplyPolicy.MAX_TEXT_UTF16_LEN, colgramAuthorHolder);\n"
        "                    message = comp.fullText;\n"
        "                    entities = colgramMaterializeDeletedReplyEntities(comp, colgramAuthorHolder[0], entities);\n"
        "                    sendMessageParams.message = message;\n"
        "                    sendMessageParams.entities = entities;\n"
        "                } else if (colgramCaptionableMedia) {\n"
        "                    String baseCap = caption != null ? caption : \"\";\n"
        "                    if ((entities == null || entities.isEmpty()) && !baseCap.isEmpty()) {\n"
        "                        CharSequence[] seq = new CharSequence[]{baseCap};\n"
        "                        ArrayList<TLRPC.MessageEntity> parsed = getMediaDataController().getEntities(seq, searchLinks);\n"
        "                        baseCap = seq[0] != null ? seq[0].toString() : baseCap;\n"
        "                        if (parsed != null && !parsed.isEmpty()) entities = parsed;\n"
        "                    }\n"
        "                    org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply comp = colgramBuildDeletedReplyPayload(\n"
        "                            replyToMsg, replyQuote, baseCap, entities,\n"
        "                            org.colgram.core.ColgramDeletedReplyPolicy.MAX_CAPTION_UTF16_LEN, colgramAuthorHolder);\n"
        "                    caption = comp.fullText;\n"
        "                    entities = colgramMaterializeDeletedReplyEntities(comp, colgramAuthorHolder[0], entities);\n"
        "                    sendMessageParams.caption = caption;\n"
        "                    sendMessageParams.entities = entities;\n"
        "                } else {\n"
        "                    org.colgram.core.ColgramDeletedReplyPolicy.ComposedReply comp = colgramBuildDeletedReplyPayload(\n"
        "                            replyToMsg, replyQuote, \"\", null,\n"
        "                            org.colgram.core.ColgramDeletedReplyPolicy.MAX_TEXT_UTF16_LEN, colgramAuthorHolder);\n"
        "                    ArrayList<TLRPC.MessageEntity> quoteEnts = colgramMaterializeDeletedReplyEntities(comp, colgramAuthorHolder[0], null);\n"
        "                    sendMessage(SendMessageParams.of(comp.fullText, peer, colgramSafeTop, colgramSafeTop, null, false, quoteEnts, null, null, notify, scheduleDate, 0, null, false));\n"
        "                }\n"
        "            }\n"
        "            replyToMsg = colgramSafeTop;\n"
        "            replyQuote = null;\n"
        "            sendMessageParams.replyToMsg = colgramSafeTop;\n"
        "            sendMessageParams.replyQuote = null;\n"
        "        }"
    )
    _upgrade_or_patch(
        smh_path,
        [_smh_send_v1_null, _smh_send_v1_top],
        _smh_send_raw,
        _smh_send_new,
        "SendMessagesHelper.sendMessage intercept deleted-message reply with safeTop & album dedup (4F)",
        eol_patch_fn,
        marker="boolean colgramSkipDuplicateAlbumQuote = false;",
    )


def _patch_muted_dm_keep_deleted(repo_path: str, eol_patch_fn) -> None:
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    ui_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    comp_dir = os.path.join(ui_dir, "Components")

    ms_path = os.path.join(msg_dir, "MessagesStorage.java")
    mc_path = os.path.join(msg_dir, "MessagesController.java")
    chat_path = os.path.join(ui_dir, "ChatActivity.java")
    popup_path = os.path.join(comp_dir, "ChatNotificationsPopupWrapper.java")
    alerts_path = os.path.join(comp_dir, "AlertsCreator.java")
    prof_path = os.path.join(ui_dir, "ProfileActivity.java")

    # Delete site 1: MessagesStorage.filterAntiDeletedMessagesLocked (both direct & resolved branches; keeps hookShouldPreventDeleteBatch( lock!)
    _ms_txt_cg34 = open(ms_path, "r", encoding="utf-8", errors="ignore").read() if os.path.isfile(ms_path) else ""
    if ".hookShouldPreventDeleteBatch(currentAccount, dialogId, colgramPositive," not in _ms_txt_cg34:
        _eol_replace(
            ms_path,
            (
                "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
                "                    .hookShouldPreventDeleteBatch(dialogId, colgramPositive);"
            ),
            (
                "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
                "                    .hookShouldPreventDeleteBatch(dialogId, colgramPositive, MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, 0));"
            ),
            "MessagesStorage.filterAntiDeletedMessagesLocked pass isDialogMuted (direct)",
            eol_patch_fn,
            marker=".hookShouldPreventDeleteBatch(dialogId, colgramPositive, MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, 0));",
        )
    if ".hookShouldPreventDeleteBatch(currentAccount, resolvedDid, list," not in _ms_txt_cg34:
        _eol_replace(
            ms_path,
            (
                "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
                "                    .hookShouldPreventDeleteBatch(resolvedDid, list);"
            ),
            (
                "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
                "                    .hookShouldPreventDeleteBatch(resolvedDid, list, MessagesController.getInstance(currentAccount).isDialogMuted(resolvedDid, 0));"
            ),
            "MessagesStorage.filterAntiDeletedMessagesLocked pass isDialogMuted (resolved)",
            eol_patch_fn,
            marker=".hookShouldPreventDeleteBatch(resolvedDid, list, MessagesController.getInstance(currentAccount).isDialogMuted(resolvedDid, 0));",
        )

    # Delete site 2: MessagesStorage.deleteDialog
    if not os.path.isfile(ms_path) or "// colgram-cg28-allow-manual-clear" not in open(ms_path, "r", encoding="utf-8", errors="ignore").read():
        _eol_replace(
            ms_path,
            (
                "                if (messagesOnly == 1 && org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
                '                    org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "");'
            ),
            (
                "                boolean colgramDialogMuted = MessagesController.getInstance(currentAccount).isDialogMuted(did, 0);\n"
                "                if (messagesOnly == 1 && org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramDialogMuted)) {\n"
                '                    org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "", colgramDialogMuted);'
            ),
            "MessagesStorage.deleteDialog respect shouldPreserveDeletedForDialog(did, isDialogMuted)",
            eol_patch_fn,
            marker='org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "", colgramDialogMuted);',
        )

    # Delete site 3: MessagesController.deleteMessages
    _eol_replace(
        mc_path,
        (
            "                final boolean colgramKeep = org.colgram.core.ColgramConfig.isAntiDeleteEnabled()\n"
            "                        && org.colgram.core.ColgramConfig.isAntiDeleteSelfEnabled();\n"
            "                final boolean colgramWipe = org.colgram.core.ColgramConfig.isAntiDeleteWipeEnabled();\n"
            "                final long targetDid = channelId != 0 ? -channelId : dialogId;"
        ),
        (
            "                final long targetDid = channelId != 0 ? -channelId : dialogId;\n"
            "                final boolean colgramTargetMuted = isDialogMuted(targetDid, 0);\n"
            "                final boolean colgramKeep = org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(targetDid, colgramTargetMuted)\n"
            "                        && org.colgram.core.ColgramConfig.isAntiDeleteSelfEnabled();\n"
            "                final boolean colgramWipe = org.colgram.core.ColgramConfig.isAntiDeleteWipeEnabled();"
        ),
        "MessagesController.deleteMessages respect shouldPreserveDeletedForDialog(targetDid, isDialogMuted)",
        eol_patch_fn,
        marker="final boolean colgramKeep = org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(targetDid, colgramTargetMuted)",
    )
    _eol_replace(
        mc_path,
        (
            "                if (!freshKeep.isEmpty()) {\n"
            "                    org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(targetDid, freshKeep);"
        ),
        (
            "                if (!freshKeep.isEmpty()) {\n"
            "                    org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(targetDid, freshKeep, colgramTargetMuted);"
        ),
        "MessagesController.deleteMessages pass colgramTargetMuted to hookShouldPreventDeleteBatch",
        eol_patch_fn,
        marker=("org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(targetDid, freshKeep, colgramTargetMuted);", "hookShouldPreventDeleteBatch(currentAccount, targetDid, freshKeep, colgramTargetMuted);"),
    )

    # Delete site 4: ChatActivity historyCleared
    if not os.path.isfile(chat_path) or "// colgram-cg28-history-cleared-passthrough" not in open(chat_path, "r", encoding="utf-8", errors="ignore").read():
        _eol_replace(
            chat_path,
            (
                "            if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
                '                org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "");\n'
                "                updateVisibleRows();\n"
                "                return;\n"
                "            }"
            ),
            (
                "            boolean colgramClearMuted = getMessagesController().isDialogMuted(did, 0);\n"
                "            if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramClearMuted)) {\n"
                '                org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "", colgramClearMuted);\n'
                "                updateVisibleRows();\n"
                "                return;\n"
                "            }"
            ),
            "ChatActivity historyCleared respect shouldPreserveDeletedForDialog",
            eol_patch_fn,
            marker="if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramClearMuted))",
        )

    # Delete site 5: ChatActivity live messagesDeleted UI row removal
    _eol_replace(
        chat_path,
        (
            "        if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()\n"
            "                && currentEncryptedChat == null\n"
            "                && chatMode == MODE_DEFAULT\n"
            "                && markAsDeletedMessages != null\n"
            "                && !markAsDeletedMessages.isEmpty()) {"
        ),
        (
            "        if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(dialog_id, getMessagesController().isDialogMuted(dialog_id, 0))\n"
            "                && currentEncryptedChat == null\n"
            "                && chatMode == MODE_DEFAULT\n"
            "                && markAsDeletedMessages != null\n"
            "                && !markAsDeletedMessages.isEmpty()) {"
        ),
        "ChatActivity live messagesDeleted respect shouldPreserveDeletedForDialog",
        eol_patch_fn,
        marker="if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(dialog_id, getMessagesController().isDialogMuted(dialog_id, 0))",
    )

    # Mute UI Surface 1: ChatNotificationsPopupWrapper (shared by ChatActivity header menu & ProfileActivity notifications popup)
    _eol_replace(
        popup_path,
        "    private final View gap;\n    private final TextView topicsExceptionsTextView;",
        "    private final View gap;\n    private final TextView topicsExceptionsTextView;\n    private final ActionBarMenuSubItem colgramKeepDeletedItem;\n    private long colgramCurrentDialogId;",
        "ChatNotificationsPopupWrapper.java add colgramKeepDeletedItem field",
        eol_patch_fn,
        marker="private final ActionBarMenuSubItem colgramKeepDeletedItem;",
    )
    _eol_replace(
        popup_path,
        (
            '        muteUnmuteButton = ActionBarMenuItem.addItem(windowLayout, 0, "", false, resourcesProvider);\n'
            "        muteUnmuteButton.setOnClickListener(view -> {\n"
            "            dismiss();\n"
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                callback.toggleMute();\n"
            "            });\n"
            "        });"
        ),
        (
            '        muteUnmuteButton = ActionBarMenuItem.addItem(windowLayout, 0, "", false, resourcesProvider);\n'
            "        muteUnmuteButton.setOnClickListener(view -> {\n"
            "            dismiss();\n"
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                callback.toggleMute();\n"
            "            });\n"
            "        });\n\n"
            '        colgramKeepDeletedItem = ActionBarMenuItem.addItem(windowLayout, R.drawable.msg_delete, "Сохранять удалённые (в муте)", true, resourcesProvider);\n'
            "        colgramKeepDeletedItem.setOnClickListener(view -> {\n"
            "            if (colgramCurrentDialogId > 0) {\n"
            "                boolean next = !org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(colgramCurrentDialogId);\n"
            "                org.colgram.core.ColgramConfig.setKeepDeletedForMutedDm(colgramCurrentDialogId, next);\n"
            "                colgramKeepDeletedItem.setChecked(next);\n"
            "            }\n"
            "        });"
        ),
        "ChatNotificationsPopupWrapper.java add checkable Сохранять удалённые (в муте)",
        eol_patch_fn,
        marker='colgramKeepDeletedItem = ActionBarMenuItem.addItem(windowLayout, R.drawable.msg_delete, "Сохранять удалённые (в муте)"',
    )
    _eol_replace(
        popup_path,
        "        boolean muted = MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, topicId);",
        (
            "        colgramCurrentDialogId = dialogId;\n"
            "        long colgramSelfId = org.telegram.messenger.UserConfig.getInstance(currentAccount).getClientUserId();\n"
            "        if (dialogId > 0 && dialogId != colgramSelfId) {\n"
            "            colgramKeepDeletedItem.setVisibility(View.VISIBLE);\n"
            "            colgramKeepDeletedItem.setChecked(org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(dialogId));\n"
            "        } else {\n"
            "            colgramKeepDeletedItem.setVisibility(View.GONE);\n"
            "        }\n"
            "        boolean muted = MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, topicId);"
        ),
        "ChatNotificationsPopupWrapper.update bind Сохранять удалённые (в муте) for user DMs",
        eol_patch_fn,
        marker="colgramKeepDeletedItem.setChecked(org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(dialogId));",
    )

    # Mute UI Surface 2: AlertsCreator.createMuteAlert (used by DialogsActivity long-press mute & ChatActivity toggleMute)
    _upgrade_or_patch(
        alerts_path,
        [
            (
                "        long colgramSelfId = UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId();\n"
                "        if (dialog_id > 0 && dialog_id != colgramSelfId) {\n"
                "            LinearLayout colgramMuteBox = new LinearLayout(fragment.getParentActivity());\n"
                "            colgramMuteBox.setOrientation(LinearLayout.VERTICAL);\n"
                "            final BottomSheet[] sheetRef = new BottomSheet[1];\n"
                "            for (int idx = 0; idx < items.length; idx++) {\n"
                "                final int which = idx;\n"
                "                BottomSheet.BottomSheetCell itemCell = new BottomSheet.BottomSheetCell(fragment.getParentActivity(), 0, resourcesProvider);\n"
                "                itemCell.setTextAndIcon(items[idx], 0, null, true);\n"
                "                itemCell.setOnClickListener(v -> {\n"
                "                    int setting;\n"
                "                    if (which == 0) setting = NotificationsController.SETTING_MUTE_HOUR;\n"
                "                    else if (which == 1) setting = NotificationsController.SETTING_MUTE_8_HOURS;\n"
                "                    else if (which == 2) setting = NotificationsController.SETTING_MUTE_2_DAYS;\n"
                "                    else setting = NotificationsController.SETTING_MUTE_FOREVER;\n"
                "                    NotificationsController.getInstance(UserConfig.selectedAccount).setDialogNotificationsSettings(dialog_id, topicId, setting);\n"
                "                    if (sheetRef[0] != null) sheetRef[0].dismiss();\n"
                "                    if (BulletinFactory.canShowBulletin(fragment)) {\n"
                "                        BulletinFactory.createMuteBulletin(fragment, setting, 0, resourcesProvider).show();\n"
                "                    }\n"
                "                });\n"
                "                colgramMuteBox.addView(itemCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));\n"
                "            }\n"
                "            final CheckBoxCell keepDelCell = new CheckBoxCell(fragment.getParentActivity(), 1, resourcesProvider);\n"
                "            keepDelCell.setBackgroundDrawable(Theme.getSelectorDrawable(false));\n"
                '            keepDelCell.setText("Сохранять удалённые (в муте)", "", org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(dialog_id), false);\n'
                "            keepDelCell.setPadding(LocaleController.isRTL ? dp(16) : dp(12), 0, LocaleController.isRTL ? dp(12) : dp(16), 0);\n"
                "            keepDelCell.setOnClickListener(v -> {\n"
                "                boolean next = !org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(dialog_id);\n"
                "                org.colgram.core.ColgramConfig.setKeepDeletedForMutedDm(dialog_id, next);\n"
                "                keepDelCell.setChecked(next, true);\n"
                "            });\n"
                "            colgramMuteBox.addView(keepDelCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));\n"
                "            builder.setCustomView(colgramMuteBox);\n"
                "            sheetRef[0] = builder.create();\n"
                "            return sheetRef[0];\n"
                "        }\n"
                "        builder.setItems(items, (dialogInterface, i) -> {\n"
                "                    int setting;\n"
                "                    if (i == 0) {\n"
                "                        setting = NotificationsController.SETTING_MUTE_HOUR;\n"
                "                    } else if (i == 1) {\n"
                "                        setting = NotificationsController.SETTING_MUTE_8_HOURS;\n"
                "                    } else if (i == 2) {\n"
                "                        setting = NotificationsController.SETTING_MUTE_2_DAYS;\n"
                "                    } else {\n"
                "                        setting = NotificationsController.SETTING_MUTE_FOREVER;\n"
                "                    }\n"
                "                    NotificationsController.getInstance(UserConfig.selectedAccount).setDialogNotificationsSettings(dialog_id, topicId, setting);\n"
                "                    if (BulletinFactory.canShowBulletin(fragment)) {\n"
                "                        BulletinFactory.createMuteBulletin(fragment, setting, 0, resourcesProvider).show();\n"
                "                    }\n"
                "                }\n"
                "        );\n"
                "        return builder.create();"
            ),
        ],
        (
            "        builder.setItems(items, (dialogInterface, i) -> {\n"
            "                    int setting;\n"
            "                    if (i == 0) {\n"
            "                        setting = NotificationsController.SETTING_MUTE_HOUR;\n"
            "                    } else if (i == 1) {\n"
            "                        setting = NotificationsController.SETTING_MUTE_8_HOURS;\n"
            "                    } else if (i == 2) {\n"
            "                        setting = NotificationsController.SETTING_MUTE_2_DAYS;\n"
            "                    } else {\n"
            "                        setting = NotificationsController.SETTING_MUTE_FOREVER;\n"
            "                    }\n"
            "                    NotificationsController.getInstance(UserConfig.selectedAccount).setDialogNotificationsSettings(dialog_id, topicId, setting);\n"
            "                    if (BulletinFactory.canShowBulletin(fragment)) {\n"
            "                        BulletinFactory.createMuteBulletin(fragment, setting, 0, resourcesProvider).show();\n"
            "                    }\n"
            "                }\n"
            "        );\n"
            "        return builder.create();"
        ),
        (
            "        final int colgramAcc = fragment.getCurrentAccount();\n"
            "        long colgramSelfId = UserConfig.getInstance(colgramAcc).getClientUserId();\n"
            "        if (dialog_id > 0 && dialog_id != colgramSelfId) {\n"
            "            LinearLayout colgramMuteBox = new LinearLayout(fragment.getParentActivity());\n"
            "            colgramMuteBox.setOrientation(LinearLayout.VERTICAL);\n"
            "            final BottomSheet[] sheetRef = new BottomSheet[1];\n"
            "            for (int idx = 0; idx < items.length; idx++) {\n"
            "                final int which = idx;\n"
            "                BottomSheet.BottomSheetCell itemCell = new BottomSheet.BottomSheetCell(fragment.getParentActivity(), 0, resourcesProvider);\n"
            "                itemCell.setTextAndIcon(items[idx], 0, null, true);\n"
            "                itemCell.setOnClickListener(v -> {\n"
            "                    int setting;\n"
            "                    if (which == 0) setting = NotificationsController.SETTING_MUTE_HOUR;\n"
            "                    else if (which == 1) setting = NotificationsController.SETTING_MUTE_8_HOURS;\n"
            "                    else if (which == 2) setting = NotificationsController.SETTING_MUTE_2_DAYS;\n"
            "                    else setting = NotificationsController.SETTING_MUTE_FOREVER;\n"
            "                    NotificationsController.getInstance(colgramAcc).setDialogNotificationsSettings(dialog_id, topicId, setting);\n"
            "                    if (sheetRef[0] != null) sheetRef[0].dismiss();\n"
            "                    if (BulletinFactory.canShowBulletin(fragment)) {\n"
            "                        BulletinFactory.createMuteBulletin(fragment, setting, 0, resourcesProvider).show();\n"
            "                    }\n"
            "                });\n"
            "                colgramMuteBox.addView(itemCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));\n"
            "            }\n"
            "            final CheckBoxCell keepDelCell = new CheckBoxCell(fragment.getParentActivity(), 1, resourcesProvider);\n"
            "            keepDelCell.setBackgroundDrawable(Theme.getSelectorDrawable(false));\n"
            '            keepDelCell.setText("Сохранять удалённые (в муте)", "", org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(dialog_id), false);\n'
            "            keepDelCell.setPadding(LocaleController.isRTL ? dp(16) : dp(12), 0, LocaleController.isRTL ? dp(12) : dp(16), 0);\n"
            "            keepDelCell.setOnClickListener(v -> {\n"
            "                boolean next = !org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(dialog_id);\n"
            "                org.colgram.core.ColgramConfig.setKeepDeletedForMutedDm(dialog_id, next);\n"
            "                keepDelCell.setChecked(next, true);\n"
            "            });\n"
            "            colgramMuteBox.addView(keepDelCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));\n"
            "            builder.setCustomView(colgramMuteBox);\n"
            "            sheetRef[0] = builder.create();\n"
            "            return sheetRef[0];\n"
            "        }\n"
            "        builder.setItems(items, (dialogInterface, i) -> {\n"
            "                    int setting;\n"
            "                    if (i == 0) {\n"
            "                        setting = NotificationsController.SETTING_MUTE_HOUR;\n"
            "                    } else if (i == 1) {\n"
            "                        setting = NotificationsController.SETTING_MUTE_8_HOURS;\n"
            "                    } else if (i == 2) {\n"
            "                        setting = NotificationsController.SETTING_MUTE_2_DAYS;\n"
            "                    } else {\n"
            "                        setting = NotificationsController.SETTING_MUTE_FOREVER;\n"
            "                    }\n"
            "                    NotificationsController.getInstance(colgramAcc).setDialogNotificationsSettings(dialog_id, topicId, setting);\n"
            "                    if (BulletinFactory.canShowBulletin(fragment)) {\n"
            "                        BulletinFactory.createMuteBulletin(fragment, setting, 0, resourcesProvider).show();\n"
            "                    }\n"
            "                }\n"
            "        );\n"
            "        return builder.create();"
        ),
        "AlertsCreator.createMuteAlert add CheckBoxCell Сохранять удалённые (в муте) for user DMs (account-scoped)",
        eol_patch_fn,
        marker="final int colgramAcc = fragment.getCurrentAccount();",
    )

    # Mute UI Surface 3: ProfileActivity per-user DM row beside colgramMutePingsRow
    _eol_replace(
        prof_path,
        "    private int colgramMutePingsRow = -1;",
        "    private int colgramMutePingsRow = -1;\n    private int colgramKeepDeletedMutedRow = -1;",
        "ProfileActivity.java declare colgramKeepDeletedMutedRow",
        eol_patch_fn,
        marker="private int colgramKeepDeletedMutedRow = -1;",
    )
    _eol_replace(
        prof_path,
        "        unblockRow = -1;\n        colgramMutePingsRow = -1;",
        "        unblockRow = -1;\n        colgramMutePingsRow = -1;\n        colgramKeepDeletedMutedRow = -1;",
        "ProfileActivity.java reset colgramKeepDeletedMutedRow",
        eol_patch_fn,
        marker="colgramKeepDeletedMutedRow = -1;\n        joinRow = -1;",
    )
    _eol_replace(
        prof_path,
        "                    colgramMutePingsRow = rowCount++;\n                }",
        "                    colgramMutePingsRow = rowCount++;\n                    colgramKeepDeletedMutedRow = rowCount++;\n                }",
        "ProfileActivity.java assign colgramKeepDeletedMutedRow for real user DMs",
        eol_patch_fn,
        marker="colgramKeepDeletedMutedRow = rowCount++;",
    )
    _eol_replace(
        prof_path,
        (
            "            } else if (position == colgramMutePingsRow) {\n"
            "                final long colgramTarget = userId;\n"
            "                boolean colgramMuted = org.colgram.core.ColgramHookHandler.isNotificationsBlocked(colgramTarget);\n"
            "                org.colgram.core.ColgramHookHandler.setNotificationsBlocked(colgramTarget, !colgramMuted);\n"
            "                if (listAdapter != null) {\n"
            "                    listAdapter.notifyDataSetChanged();\n"
            "                }"
        ),
        (
            "            } else if (position == colgramKeepDeletedMutedRow) {\n"
            "                boolean nextKeep = !org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(userId);\n"
            "                org.colgram.core.ColgramConfig.setKeepDeletedForMutedDm(userId, nextKeep);\n"
            "                if (listAdapter != null) {\n"
            "                    listAdapter.notifyDataSetChanged();\n"
            "                }\n"
            "                org.telegram.ui.ColgramUiKit.showNotice(ProfileActivity.this,\n"
            '                        nextKeep ? "Удалённые сообщения в муте будут сохраняться"\n'
            '                                 : "Удалённые сообщения в муте не будут сохраняться",\n'
            "                        false);\n"
            "            } else if (position == colgramMutePingsRow) {\n"
            "                final long colgramTarget = userId;\n"
            "                boolean colgramMuted = org.colgram.core.ColgramHookHandler.isNotificationsBlocked(colgramTarget);\n"
            "                org.colgram.core.ColgramHookHandler.setNotificationsBlocked(colgramTarget, !colgramMuted);\n"
            "                if (listAdapter != null) {\n"
            "                    listAdapter.notifyDataSetChanged();\n"
            "                }"
        ),
        "ProfileActivity.java handle click on colgramKeepDeletedMutedRow",
        eol_patch_fn,
        marker="} else if (position == colgramKeepDeletedMutedRow) {",
    )
    _eol_replace(
        prof_path,
        (
            "                    } else if (position == colgramMutePingsRow) {\n"
            "                        boolean muted = org.colgram.core.ColgramHookHandler.isNotificationsBlocked(userId);\n"
            '                        textCell.setTextAndValue("Молчать о пингах в группах",\n'
            '                                muted ? "включено" : "выключено", true);'
        ),
        (
            "                    } else if (position == colgramKeepDeletedMutedRow) {\n"
            "                        boolean keepDel = org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(userId);\n"
            '                        textCell.setTextAndValue("Сохранять удалённые (в муте)",\n'
            '                                keepDel ? "включено" : "выключено", true);\n'
            "                    } else if (position == colgramMutePingsRow) {\n"
            "                        boolean muted = org.colgram.core.ColgramHookHandler.isNotificationsBlocked(userId);\n"
            '                        textCell.setTextAndValue("Молчать о пингах в группах",\n'
            '                                muted ? "включено" : "выключено", true);'
        ),
        "ProfileActivity.java bind colgramKeepDeletedMutedRow TextCell",
        eol_patch_fn,
        marker='textCell.setTextAndValue("Сохранять удалённые (в муте)"',
    )
    _eol_replace(
        prof_path,
        "                    position == botPermissionBiometry || position == botPermissionEmojiStatus || position == tonRow || position == colgramMutePingsRow",
        "                    position == botPermissionBiometry || position == botPermissionEmojiStatus || position == tonRow || position == colgramMutePingsRow || position == colgramKeepDeletedMutedRow",
        "ProfileActivity.java register colgramKeepDeletedMutedRow as VIEW_TYPE_TEXT",
        eol_patch_fn,
        marker="position == colgramMutePingsRow || position == colgramKeepDeletedMutedRow",
    )


def _patch_media_edit_history_and_symbiosis(repo_path: str, eol_patch_fn) -> None:
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    mc_path = os.path.join(msg_dir, "MessagesController.java")
    smh_path = os.path.join(msg_dir, "SendMessagesHelper.java")

    # M1: SendMessagesHelper.editMessage — snapshot OLD media BEFORE newMsg.media & SQLite are overwritten!
    _eol_replace(
        smh_path,
        (
            "                if (newMsg.id > 0) {\n"
            "                    long colgramEditDid = messageObject.getDialogId();\n"
            "                    if (!org.colgram.core.ColgramHookHandler.hasLiveMessageSnapshot(colgramEditDid, newMsg.id)) {\n"
            "                        org.colgram.core.ColgramHookHandler.recordLiveMessageSnapshot(\n"
            "                                colgramEditDid,\n"
            "                                newMsg.id,\n"
            "                                newMsg.message != null ? newMsg.message : \"\",\n"
            "                                org.colgram.core.ColgramBotSync.serializeTlEntitiesToJsonString(newMsg.entities));\n"
            "                    }\n"
            "                }"
        ),
        (
            "                if (newMsg.id > 0) {\n"
            "                    long colgramEditDid = messageObject.getDialogId();\n"
            "                    if (!org.colgram.core.ColgramHookHandler.hasLiveMessageSnapshot(colgramEditDid, newMsg.id)) {\n"
            "                        org.colgram.core.ColgramHookHandler.recordLiveMessageSnapshot(\n"
            "                                colgramEditDid,\n"
            "                                newMsg.id,\n"
            "                                newMsg.message != null ? newMsg.message : \"\",\n"
            "                                org.colgram.core.ColgramBotSync.serializeTlEntitiesToJsonString(newMsg.entities));\n"
            "                    }\n"
            "                    if (!org.colgram.core.ColgramHookHandler.hasLiveMediaSnapshot(colgramEditDid, newMsg.id)) {\n"
            "                        getMessagesController().colgramSnapshotLiveMessageMedia(colgramEditDid, newMsg);\n"
            "                    }\n"
            "                }"
        ),
        "SendMessagesHelper.editMessage M1 snapshot old media before SQLite overwrite",
        eol_patch_fn,
        marker="getMessagesController().colgramSnapshotLiveMessageMedia(colgramEditDid, newMsg);",
    )

    # Inject media-history helpers on MessagesController (M1/M2/M3/M4)
    _eol_replace(
        mc_path,
        "    private void colgramReapplyLocalPins() {",
        (
            "    private static String colgramSerializeMediaTl(TLRPC.MessageMedia media) {\n"
            "        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {\n"
            "            return null;\n"
            "        }\n"
            "        SerializedData calc = null;\n"
            "        SerializedData out = null;\n"
            "        try {\n"
            "            calc = new SerializedData(true);\n"
            "            media.serializeToStream(calc);\n"
            "            int len = calc.length();\n"
            "            if (len <= 0 || len > 512 * 1024) {\n"
            "                return null;\n"
            "            }\n"
            "            out = new SerializedData(len);\n"
            "            media.serializeToStream(out);\n"
            "            return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP);\n"
            "        } catch (Throwable ignored) {\n"
            "            return null;\n"
            "        } finally {\n"
            "            if (calc != null) { try { calc.cleanup(); } catch (Throwable ignored) {} }\n"
            "            if (out != null) { try { out.cleanup(); } catch (Throwable ignored) {} }\n"
            "        }\n"
            "    }\n\n"
            "    private java.io.File colgramFindExistingMediaFile(TLRPC.Message msg, TLRPC.MessageMedia media) {\n"
            "        try {\n"
            "            if (msg != null && msg.attachPath != null && !msg.attachPath.isEmpty()) {\n"
            "                java.io.File af = new java.io.File(msg.attachPath);\n"
            "                if (af.isFile() && af.length() > 0) return af;\n"
            "            }\n"
            "            if (msg != null) {\n"
            "                java.io.File mf = getFileLoader().getPathToMessage(msg);\n"
            "                if (mf != null && mf.isFile() && mf.length() > 0) return mf;\n"
            "            }\n"
            "            if (media != null && media.photo != null && media.photo.sizes != null) {\n"
            "                for (int sIdx = media.photo.sizes.size() - 1; sIdx >= 0; sIdx--) {\n"
            "                    TLRPC.PhotoSize ps = media.photo.sizes.get(sIdx);\n"
            "                    if (ps == null || ps instanceof TLRPC.TL_photoStrippedSize || ps instanceof TLRPC.TL_photoPathSize) continue;\n"
            "                    java.io.File f0 = getFileLoader().getPathToAttach(ps, false);\n"
            "                    if (f0 != null && f0.isFile() && f0.length() > 0) return f0;\n"
            "                    java.io.File f1 = getFileLoader().getPathToAttach(ps, true);\n"
            "                    if (f1 != null && f1.isFile() && f1.length() > 0) return f1;\n"
            "                }\n"
            "            }\n"
            "            if (media != null && media.document != null) {\n"
            "                java.io.File d0 = getFileLoader().getPathToAttach(media.document, false);\n"
            "                if (d0 != null && d0.isFile() && d0.length() > 0) return d0;\n"
            "                java.io.File d1 = getFileLoader().getPathToAttach(media.document, true);\n"
            "                if (d1 != null && d1.isFile() && d1.length() > 0) return d1;\n"
            "            }\n"
            "        } catch (Throwable ignored) {}\n"
            "        return null;\n"
            "    }\n\n"
            "    private static String colgramMaterializeStrippedThumb(TLRPC.MessageMedia media, long remoteId) {\n"
            "        if (media == null) return null;\n"
            "        try {\n"
            "            java.util.ArrayList<TLRPC.PhotoSize> thumbs = null;\n"
            "            if (media.photo != null && media.photo.sizes != null) {\n"
            "                thumbs = media.photo.sizes;\n"
            "            } else if (media.document != null && media.document.thumbs != null) {\n"
            "                thumbs = media.document.thumbs;\n"
            "            }\n"
            "            if (thumbs == null) return null;\n"
            "            for (int i = thumbs.size() - 1; i >= 0; i--) {\n"
            "                TLRPC.PhotoSize ps = thumbs.get(i);\n"
            "                if (ps instanceof TLRPC.TL_photoCachedSize && ps.bytes != null && ps.bytes.length > 0) {\n"
            "                    return org.colgram.core.ColgramHookHandler.colgramWriteRevisionBytes(ps.bytes, \"photo_\" + remoteId + \".jpg\");\n"
            "                }\n"
            "                if (ps instanceof TLRPC.TL_photoStrippedSize && ps.bytes != null && ps.bytes.length > 3) {\n"
            "                    android.graphics.Bitmap bmp = ImageLoader.getStrippedPhotoBitmap(ps.bytes, null);\n"
            "                    if (bmp != null) {\n"
            "                        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(2048);\n"
            "                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, baos);\n"
            "                        bmp.recycle();\n"
            "                        return org.colgram.core.ColgramHookHandler.colgramWriteRevisionBytes(baos.toByteArray(), \"photo_\" + remoteId + \".jpg\");\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        } catch (Throwable ignored) {}\n"
            "        return null;\n"
            "    }\n\n"
            "    public void colgramSnapshotLiveMessageMedia(long did, TLRPC.Message msg) {\n"
            "        if (did == 0L || msg == null || msg.id <= 0 || msg.media == null || !org.colgram.core.ColgramConfig.isEditHistoryEnabled()) {\n"
            "            return;\n"
            "        }\n"
            "        try {\n"
            "            long rid = 0L;\n"
            "            int mType = 3;\n"
            "            String mime = null;\n"
            "            String fName = null;\n"
            "            long fSize = 0L;\n"
            "            if (msg.media.photo != null && msg.media.photo.id != 0L) {\n"
            "                rid = msg.media.photo.id;\n"
            "                mType = 1;\n"
            "                mime = \"image/jpeg\";\n"
            "                fName = \"photo_\" + rid + \".jpg\";\n"
            "            } else if (msg.media.document != null && msg.media.document.id != 0L) {\n"
            "                rid = msg.media.document.id;\n"
            "                mime = msg.media.document.mime_type;\n"
            "                fName = FileLoader.getDocumentFileName(msg.media.document);\n"
            "                if (fName == null || fName.trim().isEmpty()) fName = \"document_\" + rid;\n"
            "                fSize = msg.media.document.size;\n"
            "                if (MessageObject.isVideoDocument(msg.media.document)) mType = 2;\n"
            "            }\n"
            "            if (rid == 0L) return;\n"
            "            String localPath = null;\n"
            "            java.io.File found = colgramFindExistingMediaFile(msg, msg.media);\n"
            "            if (found != null) {\n"
            "                String copied = found.length() <= 32L * 1024L * 1024L\n"
            "                        ? org.colgram.core.ColgramHookHandler.colgramCopyRevisionFile(found.getAbsolutePath(), fName)\n"
            "                        : found.getAbsolutePath();\n"
            "                localPath = copied != null ? copied : found.getAbsolutePath();\n"
            "                if (fSize <= 0L) fSize = found.length();\n"
            "            }\n"
            "            String tlB64 = colgramSerializeMediaTl(msg.media);\n"
            "            org.colgram.core.ColgramHookHandler.recordLiveMediaSnapshot(did, msg.id, mType, localPath, fName, fSize, mime, rid, tlB64);\n"
            "        } catch (Throwable ignored) {}\n"
            "    }\n\n"
            "    private void colgramTriggerHotMediaPrefetch(final long did, final int msgId, final long remoteId,\n"
            "                                                final String fileName, final String mediaTlB64) {\n"
            "        if (mediaTlB64 == null || mediaTlB64.isEmpty()) return;\n"
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            SerializedData sd = null;\n"
            "            TLRPC.MessageMedia parsed = null;\n"
            "            try {\n"
            "                byte[] raw = android.util.Base64.decode(mediaTlB64, android.util.Base64.DEFAULT);\n"
            "                sd = new SerializedData(raw);\n"
            "                parsed = TLRPC.MessageMedia.TLdeserialize(sd, sd.readInt32(false), false);\n"
            "            } catch (Throwable ignored) {\n"
            "            } finally {\n"
            "                if (sd != null) { try { sd.cleanup(); } catch (Throwable ignored) {} }\n"
            "            }\n"
            "            if (parsed == null) return;\n"
            "            final TLRPC.MessageMedia media = parsed;\n"
            "            TLRPC.PhotoSize bestPs = null;\n"
            "            String expectedAttach = null;\n"
            "            if (media.photo != null && media.photo.sizes != null) {\n"
            "                bestPs = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize(), false, null, true);\n"
            "                if (bestPs == null) {\n"
            "                    for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {\n"
            "                        TLRPC.PhotoSize ps = media.photo.sizes.get(i);\n"
            "                        if (ps != null && !(ps instanceof TLRPC.TL_photoStrippedSize) && !(ps instanceof TLRPC.TL_photoPathSize)) {\n"
            "                            bestPs = ps;\n"
            "                            break;\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                if (bestPs != null) expectedAttach = FileLoader.getAttachFileName(bestPs);\n"
            "            } else if (media.document != null && media.document.size <= 25L * 1024L * 1024L) {\n"
            "                expectedAttach = FileLoader.getAttachFileName(media.document);\n"
            "            }\n"
            "            if (expectedAttach == null || expectedAttach.isEmpty()) return;\n"
            "            final String targetAttach = expectedAttach;\n"
            "            final TLRPC.PhotoSize finalPs = bestPs;\n"
            "            final NotificationCenter nc = getNotificationCenter();\n"
            "            final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean(false);\n"
            "            final NotificationCenter.NotificationCenterDelegate[] obs = new NotificationCenter.NotificationCenterDelegate[1];\n"
            "            obs[0] = (id, acc, args) -> {\n"
            "                if (args == null || args.length == 0 || !targetAttach.equals(args[0])) return;\n"
            "                if (!finished.compareAndSet(false, true)) return;\n"
            "                nc.removeObserver(obs[0], NotificationCenter.fileLoaded);\n"
            "                nc.removeObserver(obs[0], NotificationCenter.fileLoadFailed);\n"
            "                if (id == NotificationCenter.fileLoaded) {\n"
            "                    java.io.File f = colgramFindExistingMediaFile(null, media);\n"
            "                    if (f != null && f.isFile() && f.length() > 0) {\n"
            "                        org.colgram.core.ColgramHookHandler.backfillMediaRevisionFileAsync(\n"
            "                                did, msgId, remoteId, f.getAbsolutePath(), fileName, f.length());\n"
            "                    }\n"
            "                }\n"
            "            };\n"
            "            nc.addObserver(obs[0], NotificationCenter.fileLoaded);\n"
            "            nc.addObserver(obs[0], NotificationCenter.fileLoadFailed);\n"
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                if (finished.compareAndSet(false, true)) {\n"
            "                    nc.removeObserver(obs[0], NotificationCenter.fileLoaded);\n"
            "                    nc.removeObserver(obs[0], NotificationCenter.fileLoadFailed);\n"
            "                }\n"
            "            }, 25000L);\n"
            "            if (finalPs != null && media.photo != null) {\n"
            "                getFileLoader().loadFile(ImageLocation.getForPhoto(finalPs, media.photo), \"colgram_hot_hist\", \"jpg\", FileLoader.PRIORITY_NORMAL, 1);\n"
            "            } else if (media.document != null) {\n"
            "                getFileLoader().loadFile(media.document, \"colgram_hot_hist\", FileLoader.PRIORITY_NORMAL, 0);\n"
            "            }\n"
            "        });\n"
            "    }\n\n"
            "    private void colgramReapplyLocalPins() {"
        ),
        "MessagesController.java add M1-M4 media revision helpers & hot FileLoader pre-fetch",
        eol_patch_fn,
        marker="private void colgramTriggerHotMediaPrefetch(",
    )

    # M2: Snapshot incoming TL_updateNewMessage / TL_updateNewChannelMessage media immediately on arrival
    _eol_replace(
        mc_path,
        (
            "                    if (messagesArr == null) {\n"
            "                        messagesArr = new ArrayList<>();\n"
            "                    }\n"
            "                    messagesArr.add(message);\n\n"
            "                    ConcurrentHashMap<Long, Integer> read_max ="
        ),
        (
            "                    if (messagesArr == null) {\n"
            "                        messagesArr = new ArrayList<>();\n"
            "                    }\n"
            "                    messagesArr.add(message);\n"
            "                    colgramSnapshotLiveMessageMedia(message.dialog_id, message);\n\n"
            "                    ConcurrentHashMap<Long, Integer> read_max ="
        ),
        "MessagesController.java M2 snapshot incoming new media message on arrival",
        eol_patch_fn,
        marker="colgramSnapshotLiveMessageMedia(message.dialog_id, message);",
    )

    # M2 + M3 + M4 + M5/S6: Upgrade TL_updateEditMessage / TL_updateEditChannelMessage media capture & DM did
    _eol_replace(
        mc_path,
        (
            "                            } else if (colgramEditMsg.from_id == null || colgramEditMsg.out || colgramEditMsg.guestchat_via_from != null) {\n"
            "                                did = colgramEditMsg.peer_id.user_id;\n"
            "                            } else {\n"
            "                                did = colgramEditMsg.from_id.user_id;\n"
            "                            }"
        ),
        (
            "                            } else if (colgramEditMsg.from_id == null || colgramEditMsg.out || colgramEditMsg.from_id.user_id == clientUserId || colgramEditMsg.guestchat_via_from != null) {\n"
            "                                did = colgramEditMsg.peer_id.user_id;\n"
            "                            } else {\n"
            "                                did = colgramEditMsg.from_id.user_id;\n"
            "                            }"
        ),
        "MessagesController.java M5/S6 fix cross-device own DM edit dialogId resolution",
        eol_patch_fn,
        marker="colgramEditMsg.from_id.user_id == clientUserId || colgramEditMsg.guestchat_via_from != null",
    )

    _eol_replace(
        mc_path,
        (
            "                            boolean colgramHadMedia = colgramStored != null && colgramStored.media != null;\n"
            "                            if (colgramHadMedia) {\n"
            "                                long colgramOldId = 0;\n"
            "                                long colgramNewId = 0;\n"
            "                                if (colgramStored.media.document != null) {\n"
            "                                    colgramOldId = colgramStored.media.document.id;\n"
            "                                } else if (colgramStored.media.photo != null) {\n"
            "                                    colgramOldId = colgramStored.media.photo.id;\n"
            "                                }\n"
            "                                if (colgramEditMsg.media != null) {\n"
            "                                    if (colgramEditMsg.media.document != null) {\n"
            "                                        colgramNewId = colgramEditMsg.media.document.id;\n"
            "                                    } else if (colgramEditMsg.media.photo != null) {\n"
            "                                        colgramNewId = colgramEditMsg.media.photo.id;\n"
            "                                    }\n"
            "                                }\n"
            "                                if (colgramOldId != 0 && colgramOldId != colgramNewId) {\n"
            "                                    String colgramPath = null;\n"
            "                                    String colgramName = null;\n"
            "                                    long colgramSize = 0;\n"
            "                                    String colgramMime = null;\n"
            "                                    int colgramType = 3;\n"
            "                                    try {\n"
            "                                        // 1) Check live in-memory snapshot path & attachPath first\n"
            "                                        String liveSnapPath = org.colgram.core.ColgramHookHandler.getLiveMediaPath(did, colgramEditMsg.id);\n"
            "                                        if (liveSnapPath != null) {\n"
            "                                            java.io.File lf = new java.io.File(liveSnapPath);\n"
            "                                            if (lf.isFile() && lf.length() > 0) {\n"
            "                                                colgramPath = lf.getAbsolutePath();\n"
            "                                                colgramSize = lf.length();\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (colgramPath == null && colgramStored.attachPath != null && !colgramStored.attachPath.isEmpty()) {\n"
            "                                            java.io.File af = new java.io.File(colgramStored.attachPath);\n"
            "                                            if (af.isFile() && af.length() > 0) {\n"
            "                                                colgramPath = af.getAbsolutePath();\n"
            "                                                colgramSize = af.length();\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (colgramPath == null) {\n"
            "                                            java.io.File colgramFile = getFileLoader().getPathToMessage(colgramStored);\n"
            "                                            if (colgramFile != null && colgramFile.exists() && colgramFile.length() > 0) {\n"
            "                                                colgramPath = colgramFile.getAbsolutePath();\n"
            "                                                colgramSize = colgramFile.length();\n"
            "                                            }\n"
            "                                        }\n"
            "                                        // 2) For photos, FileLoader.getPathToAttach requires TLRPC.PhotoSize (NOT TLRPC.Photo!)\n"
            "                                        if (colgramPath == null && colgramStored.media.photo != null && colgramStored.media.photo.sizes != null) {\n"
            "                                            for (int sIdx = colgramStored.media.photo.sizes.size() - 1; sIdx >= 0; sIdx--) {\n"
            "                                                TLRPC.PhotoSize ps = colgramStored.media.photo.sizes.get(sIdx);\n"
            "                                                if (ps == null || ps instanceof TLRPC.TL_photoStrippedSize || ps instanceof TLRPC.TL_photoPathSize) {\n"
            "                                                    continue;\n"
            "                                                }\n"
            "                                                java.io.File pf = getFileLoader().getPathToAttach(ps, true);\n"
            "                                                if (pf != null && pf.isFile() && pf.length() > 0) {\n"
            "                                                    colgramPath = pf.getAbsolutePath();\n"
            "                                                    colgramSize = pf.length();\n"
            "                                                    break;\n"
            "                                                }\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (colgramPath == null && colgramStored.media.document != null) {\n"
            "                                            java.io.File df = getFileLoader().getPathToAttach(colgramStored.media.document, true);\n"
            "                                            if (df != null && df.isFile() && df.length() > 0) {\n"
            "                                                colgramPath = df.getAbsolutePath();\n"
            "                                                colgramSize = df.length();\n"
            "                                            }\n"
            "                                        }\n"
            "                                    } catch (Throwable ignorePath) {}\n"
            "                                    if (colgramStored.media instanceof TLRPC.TL_messageMediaPhoto) {\n"
            "                                        colgramType = 1;\n"
            "                                        colgramMime = \"image/*\";\n"
            "                                        colgramName = \"photo_\" + colgramOldId + \".jpg\";\n"
            "                                    } else if (colgramStored.media instanceof TLRPC.TL_messageMediaDocument) {\n"
            "                                        TLRPC.Document colgramDoc = colgramStored.media.document;\n"
            "                                        if (colgramDoc != null) {\n"
            "                                            colgramMime = colgramDoc.mime_type;\n"
            "                                            colgramName = org.telegram.messenger.FileLoader.getDocumentFileName(colgramDoc);\n"
            "                                            if (colgramDoc.size > 0) colgramSize = colgramDoc.size;\n"
            "                                            if (org.telegram.messenger.MessageObject.isVideoDocument(colgramDoc)) {\n"
            "                                                colgramType = 2;\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (colgramName == null || colgramName.trim().isEmpty()) {\n"
            "                                            colgramName = \"document_\" + colgramOldId;\n"
            "                                        }\n"
            "                                    } else if (colgramStored.media instanceof TLRPC.TL_messageMediaGame) {\n"
            "                                        colgramType = 3;\n"
            "                                        colgramName = colgramStored.media.game != null\n"
            "                                                ? colgramStored.media.game.title : \"game\";\n"
            "                                    } else {\n"
            "                                        colgramType = 3;\n"
            "                                        colgramName = \"attachment_\" + colgramOldId;\n"
            "                                    }\n"
            "                                    // Capture lightweight metadata synchronously and offload SHA-256 copy,\n"
            "                                    // GZIP storage-index flush, and SQLite save onto background executor.\n"
            "                                    org.colgram.core.ColgramHookHandler.hookOnMediaReplacedAsync(\n"
            "                                            did, colgramEditMsg.id, colgramType,\n"
            "                                            colgramPath, colgramName, colgramSize,\n"
            "                                            colgramMime, colgramOldId, colgramEditTsMs);\n"
            "                                }\n"
            "                                // Also refresh live media snapshot with the NEW media so rapid (<1s) back-to-back swaps capture every version!\n"
            "                                if (colgramNewId != 0 && colgramEditMsg.media != null) {\n"
            "                                    String newPath = null;\n"
            "                                    long newSize = 0;\n"
            "                                    int newType = 3;\n"
            "                                    String newMime = null;\n"
            "                                    String newName = \"attachment_\" + colgramNewId;\n"
            "                                    try {\n"
            "                                        if (colgramEditMsg.attachPath != null && !colgramEditMsg.attachPath.isEmpty()) {\n"
            "                                            java.io.File af = new java.io.File(colgramEditMsg.attachPath);\n"
            "                                            if (af.isFile() && af.length() > 0) {\n"
            "                                                newPath = af.getAbsolutePath();\n"
            "                                                newSize = af.length();\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (newPath == null) {\n"
            "                                            java.io.File nf = getFileLoader().getPathToMessage(colgramEditMsg);\n"
            "                                            if (nf != null && nf.isFile() && nf.length() > 0) {\n"
            "                                                newPath = nf.getAbsolutePath();\n"
            "                                                newSize = nf.length();\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (newPath == null && colgramEditMsg.media.photo != null && colgramEditMsg.media.photo.sizes != null) {\n"
            "                                            for (int sIdx = colgramEditMsg.media.photo.sizes.size() - 1; sIdx >= 0; sIdx--) {\n"
            "                                                TLRPC.PhotoSize ps = colgramEditMsg.media.photo.sizes.get(sIdx);\n"
            "                                                if (ps == null || ps instanceof TLRPC.TL_photoStrippedSize || ps instanceof TLRPC.TL_photoPathSize) continue;\n"
            "                                                java.io.File pf = getFileLoader().getPathToAttach(ps, true);\n"
            "                                                if (pf != null && pf.isFile() && pf.length() > 0) {\n"
            "                                                    newPath = pf.getAbsolutePath();\n"
            "                                                    newSize = pf.length();\n"
            "                                                    break;\n"
            "                                                }\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (colgramEditMsg.media instanceof TLRPC.TL_messageMediaPhoto) {\n"
            "                                            newType = 1;\n"
            "                                            newMime = \"image/*\";\n"
            "                                            newName = \"photo_\" + colgramNewId + \".jpg\";\n"
            "                                        } else if (colgramEditMsg.media instanceof TLRPC.TL_messageMediaDocument && colgramEditMsg.media.document != null) {\n"
            "                                            newMime = colgramEditMsg.media.document.mime_type;\n"
            "                                            newName = org.telegram.messenger.FileLoader.getDocumentFileName(colgramEditMsg.media.document);\n"
            "                                            if (colgramEditMsg.media.document.size > 0) newSize = colgramEditMsg.media.document.size;\n"
            "                                            if (org.telegram.messenger.MessageObject.isVideoDocument(colgramEditMsg.media.document)) newType = 2;\n"
            "                                        }\n"
            "                                        org.colgram.core.ColgramHookHandler.recordLiveMediaSnapshot(\n"
            "                                                did, colgramEditMsg.id, newType, newPath, newName, newSize, newMime, colgramNewId);\n"
            "                                    } catch (Throwable ignored) {}\n"
            "                                }\n"
            "                            }"
        ),
        (
            "                            long colgramNewId = 0L;\n"
            "                            if (colgramEditMsg.media != null) {\n"
            "                                if (colgramEditMsg.media.document != null) {\n"
            "                                    colgramNewId = colgramEditMsg.media.document.id;\n"
            "                                } else if (colgramEditMsg.media.photo != null) {\n"
            "                                    colgramNewId = colgramEditMsg.media.photo.id;\n"
            "                                }\n"
            "                            }\n"
            "                            org.colgram.core.ColgramHookHandler.LiveMediaSnapshot colgramLiveSnap =\n"
            "                                    org.colgram.core.ColgramHookHandler.peekLiveMediaSnapshot(did, colgramEditMsg.id);\n"
            "                            boolean colgramUseLiveSnap = colgramLiveSnap != null && colgramLiveSnap.remoteId != 0L\n"
            "                                    && colgramLiveSnap.remoteId != colgramNewId;\n"
            "                            long colgramOldId = 0L;\n"
            "                            if (colgramUseLiveSnap) {\n"
            "                                colgramOldId = colgramLiveSnap.remoteId;\n"
            "                            } else if (colgramStored != null && colgramStored.media != null) {\n"
            "                                if (colgramStored.media.document != null) {\n"
            "                                    colgramOldId = colgramStored.media.document.id;\n"
            "                                } else if (colgramStored.media.photo != null) {\n"
            "                                    colgramOldId = colgramStored.media.photo.id;\n"
            "                                }\n"
            "                            }\n"
            "                            if (colgramOldId != 0L && colgramOldId != colgramNewId) {\n"
            "                                String colgramPath = colgramUseLiveSnap ? colgramLiveSnap.localPath : null;\n"
            "                                String colgramName = colgramUseLiveSnap ? colgramLiveSnap.fileName : null;\n"
            "                                long colgramSize = colgramUseLiveSnap ? colgramLiveSnap.fileSize : 0L;\n"
            "                                String colgramMime = colgramUseLiveSnap ? colgramLiveSnap.mimeType : null;\n"
            "                                int colgramType = colgramUseLiveSnap ? colgramLiveSnap.mediaType : 3;\n"
            "                                String colgramMediaTlB64 = colgramUseLiveSnap ? colgramLiveSnap.mediaTlB64 : null;\n"
            "                                if (colgramPath != null) {\n"
            "                                    java.io.File lf = new java.io.File(colgramPath);\n"
            "                                    if (!lf.isFile() || lf.length() == 0L) {\n"
            "                                        colgramPath = null;\n"
            "                                    }\n"
            "                                }\n"
            "                                if (colgramStored != null && colgramStored.media != null) {\n"
            "                                    long storedMediaId = colgramStored.media.document != null\n"
            "                                            ? colgramStored.media.document.id\n"
            "                                            : (colgramStored.media.photo != null ? colgramStored.media.photo.id : 0L);\n"
            "                                    if (storedMediaId == colgramOldId) {\n"
            "                                        if (colgramPath == null) {\n"
            "                                            java.io.File found = colgramFindExistingMediaFile(colgramStored, colgramStored.media);\n"
            "                                            if (found != null) {\n"
            "                                                colgramPath = found.getAbsolutePath();\n"
            "                                                if (colgramSize <= 0L) colgramSize = found.length();\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (colgramMediaTlB64 == null) {\n"
            "                                            colgramMediaTlB64 = colgramSerializeMediaTl(colgramStored.media);\n"
            "                                        }\n"
            "                                        if (colgramPath == null) {\n"
            "                                            colgramPath = colgramMaterializeStrippedThumb(colgramStored.media, colgramOldId);\n"
            "                                        }\n"
            "                                        if (!colgramUseLiveSnap) {\n"
            "                                            if (colgramStored.media instanceof TLRPC.TL_messageMediaPhoto) {\n"
            "                                                colgramType = 1;\n"
            "                                                colgramMime = \"image/jpeg\";\n"
            "                                                colgramName = \"photo_\" + colgramOldId + \".jpg\";\n"
            "                                            } else if (colgramStored.media instanceof TLRPC.TL_messageMediaDocument) {\n"
            "                                                TLRPC.Document colgramDoc = colgramStored.media.document;\n"
            "                                                if (colgramDoc != null) {\n"
            "                                                    colgramMime = colgramDoc.mime_type;\n"
            "                                                    colgramName = FileLoader.getDocumentFileName(colgramDoc);\n"
            "                                                    if (colgramDoc.size > 0L) colgramSize = colgramDoc.size;\n"
            "                                                    if (MessageObject.isVideoDocument(colgramDoc)) colgramType = 2;\n"
            "                                                }\n"
            "                                                if (colgramName == null || colgramName.trim().isEmpty()) {\n"
            "                                                    colgramName = \"document_\" + colgramOldId;\n"
            "                                                }\n"
            "                                            } else if (colgramStored.media instanceof TLRPC.TL_messageMediaGame) {\n"
            "                                                colgramType = 3;\n"
            "                                                colgramName = colgramStored.media.game != null ? colgramStored.media.game.title : \"game\";\n"
            "                                            } else {\n"
            "                                                colgramType = 3;\n"
            "                                                colgramName = \"attachment_\" + colgramOldId;\n"
            "                                            }\n"
            "                                        }\n"
            "                                    }\n"
            "                                }\n"
            "                                if (colgramPath == null && colgramMediaTlB64 != null) {\n"
            "                                    SerializedData thumbSd = null;\n"
            "                                    try {\n"
            "                                        byte[] rawTl = android.util.Base64.decode(colgramMediaTlB64, android.util.Base64.DEFAULT);\n"
            "                                        thumbSd = new SerializedData(rawTl);\n"
            "                                        TLRPC.MessageMedia tlMedia = TLRPC.MessageMedia.TLdeserialize(thumbSd, thumbSd.readInt32(false), false);\n"
            "                                        if (tlMedia != null) {\n"
            "                                            java.io.File foundTl = colgramFindExistingMediaFile(null, tlMedia);\n"
            "                                            if (foundTl != null) {\n"
            "                                                colgramPath = foundTl.getAbsolutePath();\n"
            "                                                if (colgramSize <= 0L) colgramSize = foundTl.length();\n"
            "                                            } else {\n"
            "                                                colgramPath = colgramMaterializeStrippedThumb(tlMedia, colgramOldId);\n"
            "                                            }\n"
            "                                        }\n"
            "                                    } catch (Throwable ignored) {\n"
            "                                    } finally {\n"
            "                                        if (thumbSd != null) { try { thumbSd.cleanup(); } catch (Throwable ignored) {} }\n"
            "                                    }\n"
            "                                }\n"
            "                                if (colgramName == null || colgramName.trim().isEmpty()) {\n"
            "                                    colgramName = (colgramType == 1 ? \"photo_\" : \"attachment_\") + colgramOldId + (colgramType == 1 ? \".jpg\" : \"\");\n"
            "                                }\n"
            "                                org.colgram.core.ColgramHookHandler.hookOnMediaReplacedAsync(\n"
            "                                        did, colgramEditMsg.id, colgramType,\n"
            "                                        colgramPath, colgramName, colgramSize,\n"
            "                                        colgramMime, colgramOldId, colgramEditTsMs, colgramMediaTlB64);\n"
            "                                if ((colgramPath == null || colgramPath.contains(\"_thumb_\")) && colgramMediaTlB64 != null) {\n"
            "                                    colgramTriggerHotMediaPrefetch(did, colgramEditMsg.id, colgramOldId, colgramName, colgramMediaTlB64);\n"
            "                                }\n"
            "                            }\n"
            "                            if (colgramNewId != 0L && colgramEditMsg.media != null) {\n"
            "                                colgramSnapshotLiveMessageMedia(did, colgramEditMsg);\n"
            "                            }"
        ),
        "MessagesController.java M2/M3/M4 prefer LIVE_MEDIA_SNAPSHOTS, check false/true attach dirs, persist mediaTlB64 & hot pre-fetch",
        eol_patch_fn,
        marker="colgramTriggerHotMediaPrefetch(did, colgramEditMsg.id, colgramOldId, colgramName, colgramMediaTlB64);",
    )

    # S2: Overflow-only colgramSaveLocalPinOrder, colgramReapplyLocalPins, colgramSetFolderPinned, colgramApplyFolderLocalPins, pinDialog, loadPinnedDialogs
    _eol_replace(
        mc_path,
        (
            "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
            "        if (mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        synchronized (colgramLocalPinsLock) {\n"
            "            java.util.LinkedHashSet<Long> existingSet = colgramLocalPinIds();\n"
            "            // Preserve pins belonging to other folders (e.g., Archive folderId=1 when saving main folderId=0)\n"
            "            java.util.LinkedHashSet<Long> merged = new java.util.LinkedHashSet<>();\n"
            "            if (orderedDids != null) {\n"
            "                for (int i = 0; i < orderedDids.size(); i++) {\n"
            "                    Long id = orderedDids.get(i);\n"
            "                    if (id != null) merged.add(id);\n"
            "                }\n"
            "            }"
        ),
        (
            "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
            "        // Colgram S2: overflow-only local pin order\n"
            "        if (mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        TLRPC.User mePinUser = getUserConfig().getCurrentUser();\n"
            "        boolean isBotPinUser = mePinUser != null && mePinUser.bot;\n"
            "        int serverPinCap = folderId == 1 ? (getUserConfig().isPremium() ? 200 : 100) : (getUserConfig().isPremium() ? 10 : 5);\n"
            "        synchronized (colgramLocalPinsLock) {\n"
            "            java.util.LinkedHashSet<Long> existingSet = colgramLocalPinIds();\n"
            "            java.util.LinkedHashSet<Long> merged = new java.util.LinkedHashSet<>();\n"
            "            int serverCount = 0;\n"
            "            if (orderedDids != null) {\n"
            "                for (int i = 0; i < orderedDids.size(); i++) {\n"
            "                    Long id = orderedDids.get(i);\n"
            "                    if (id == null) continue;\n"
            "                    if (isBotPinUser || DialogObject.isEncryptedDialog(id)) {\n"
            "                        merged.add(id);\n"
            "                    } else {\n"
            "                        serverCount++;\n"
            "                        if (serverCount > serverPinCap) {\n"
            "                            merged.add(id);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            }"
        ),
        "MessagesController.colgramSaveLocalPinOrder S2 store only overflow/local-only pins",
        eol_patch_fn,
        marker="// Colgram S2: overflow-only local pin order",
    )

    _eol_replace(
        mc_path,
        (
            "    private void colgramReapplyLocalPins() {\n"
            "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
            "        if (set.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        // Apply exact saved pinned ordering (first in set = highest pinnedNum -> top of list)\n"
            "        int total = set.size();\n"
            "        int idx = 0;\n"
            "        for (Long id : set) {\n"
            "            TLRPC.Dialog d = dialogs_dict.get(id);\n"
            "            int targetNum = total - idx;\n"
            "            if (d != null && !(d instanceof TLRPC.TL_dialogFolder)) {\n"
            "                if (!d.pinned || d.pinnedNum != targetNum) {\n"
            "                    d.pinned = true;\n"
            "                    d.pinnedNum = targetNum;\n"
            "                }\n"
            "            }\n"
            "            idx++;\n"
            "        }\n"
            "    }"
        ),
        (
            "    private void colgramReapplyLocalPins() {\n"
            "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
            "        if (set.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        java.util.ArrayList<TLRPC.Dialog> overflow = null;\n"
            "        for (Long id : set) {\n"
            "            TLRPC.Dialog d = dialogs_dict.get(id);\n"
            "            if (d != null && !(d instanceof TLRPC.TL_dialogFolder) && !d.pinned) {\n"
            "                if (overflow == null) overflow = new java.util.ArrayList<>();\n"
            "                overflow.add(d);\n"
            "            }\n"
            "        }\n"
            "        if (overflow == null || overflow.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        int k = overflow.size();\n"
            "        int minServerPinned = Integer.MAX_VALUE;\n"
            "        for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
            "            TLRPC.Dialog sd = allDialogs.get(i);\n"
            "            if (sd != null && sd.pinned && !(sd instanceof TLRPC.TL_dialogFolder) && sd.pinnedNum > 0) {\n"
            "                if (sd.pinnedNum < minServerPinned) minServerPinned = sd.pinnedNum;\n"
            "            }\n"
            "        }\n"
            "        if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {\n"
            "            int shift = (k + 1) - minServerPinned;\n"
            "            for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
            "                TLRPC.Dialog sd = allDialogs.get(i);\n"
            "                if (sd != null && sd.pinned && !(sd instanceof TLRPC.TL_dialogFolder)) {\n"
            "                    sd.pinnedNum += shift;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        for (int i = 0; i < k; i++) {\n"
            "            TLRPC.Dialog od = overflow.get(i);\n"
            "            od.pinned = true;\n"
            "            od.pinnedNum = k - i;\n"
            "        }\n"
            "    }"
        ),
        "MessagesController.colgramReapplyLocalPins S2 never overwrite server-pinned order",
        eol_patch_fn,
        marker="if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {",
    )

    _eol_replace(
        mc_path,
        (
            "    public void colgramSetFolderPinned(int filterId, LongSparseIntArray pinnedDialogs) {\n"
            "        if (mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        LongSparseIntArray existing = colgramGetFolderPins(filterId);\n"
            "        if (colgramFolderPinsEqual(existing, pinnedDialogs)) {\n"
            "            return;\n"
            "        }\n"
            "        String key = \"colgramFolderPins_\" + filterId;\n"
            "        if (pinnedDialogs == null || pinnedDialogs.size() == 0) {\n"
            "            colgramCachedFolderPins.put(filterId, COLGRAM_EMPTY_FOLDER_PINS);\n"
            "            mainPreferences.edit().remove(key).apply();\n"
            "            return;\n"
            "        }\n"
            "        int n = pinnedDialogs.size();\n"
            "        LongSparseIntArray copy = new LongSparseIntArray(n);\n"
            "        StringBuilder sb = new StringBuilder();\n"
            "        for (int i = 0; i < n; i++) {\n"
            "            long did = pinnedDialogs.keyAt(i);\n"
            "            int pinIdx = pinnedDialogs.valueAt(i);\n"
            "            copy.put(did, pinIdx);\n"
            "            if (sb.length() > 0) sb.append(';');\n"
            "            sb.append(did).append(':').append(pinIdx);\n"
            "        }\n"
            "        colgramCachedFolderPins.put(filterId, copy);\n"
            "        mainPreferences.edit().putString(key, sb.toString()).apply();\n"
            "    }\n\n"
            "    public void colgramApplyFolderLocalPins(DialogFilter filter) {\n"
            "        if (filter == null || mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        LongSparseIntArray cached = colgramGetFolderPins(filter.id);\n"
            "        int n = cached.size();\n"
            "        if (n == 0) {\n"
            "            return;\n"
            "        }\n"
            "        for (int i = 0; i < n; i++) {\n"
            "            long did = cached.keyAt(i);\n"
            "            int pinIdx = cached.valueAt(i);\n"
            "            if (filter.pinnedDialogs.indexOfKey(did) < 0) {\n"
            "                filter.pinnedDialogs.put(did, pinIdx);\n"
            "                if (!filter.alwaysShow.contains(did)) {\n"
            "                    filter.alwaysShow.add(did);\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        (
            "    public void colgramSetFolderPinned(int filterId, LongSparseIntArray pinnedDialogs) {\n"
            "        // Colgram S2: overflow-only folder pins\n"
            "        if (mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
            "        boolean isBotUser = meUser != null && meUser.bot;\n"
            "        int serverCap = getUserConfig().isPremium() ? 10 : 5;\n"
            "        LongSparseIntArray overflowOnly = new LongSparseIntArray();\n"
            "        if (pinnedDialogs != null && pinnedDialogs.size() > 0) {\n"
            "            int total = pinnedDialogs.size();\n"
            "            ArrayList<Long> nonEnc = new ArrayList<>(total);\n"
            "            for (int i = 0; i < total; i++) {\n"
            "                long did = pinnedDialogs.keyAt(i);\n"
            "                int pinIdx = pinnedDialogs.valueAt(i);\n"
            "                if (isBotUser || DialogObject.isEncryptedDialog(did)) {\n"
            "                    overflowOnly.put(did, pinIdx);\n"
            "                } else {\n"
            "                    nonEnc.add(did);\n"
            "                }\n"
            "            }\n"
            "            if (nonEnc.size() > serverCap) {\n"
            "                java.util.Collections.sort(nonEnc, (o1, o2) -> Integer.compare(pinnedDialogs.get(o1), pinnedDialogs.get(o2)));\n"
            "                for (int i = serverCap; i < nonEnc.size(); i++) {\n"
            "                    long overDid = nonEnc.get(i);\n"
            "                    overflowOnly.put(overDid, pinnedDialogs.get(overDid));\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        LongSparseIntArray existing = colgramGetFolderPins(filterId);\n"
            "        if (colgramFolderPinsEqual(existing, overflowOnly)) {\n"
            "            return;\n"
            "        }\n"
            "        String key = \"colgramFolderPins_\" + filterId;\n"
            "        if (overflowOnly.size() == 0) {\n"
            "            colgramCachedFolderPins.put(filterId, COLGRAM_EMPTY_FOLDER_PINS);\n"
            "            mainPreferences.edit().remove(key).apply();\n"
            "            return;\n"
            "        }\n"
            "        int n = overflowOnly.size();\n"
            "        LongSparseIntArray copy = new LongSparseIntArray(n);\n"
            "        StringBuilder sb = new StringBuilder();\n"
            "        for (int i = 0; i < n; i++) {\n"
            "            long did = overflowOnly.keyAt(i);\n"
            "            int pinIdx = overflowOnly.valueAt(i);\n"
            "            copy.put(did, pinIdx);\n"
            "            if (sb.length() > 0) sb.append(';');\n"
            "            sb.append(did).append(':').append(pinIdx);\n"
            "        }\n"
            "        colgramCachedFolderPins.put(filterId, copy);\n"
            "        mainPreferences.edit().putString(key, sb.toString()).apply();\n"
            "    }\n\n"
            "    public void colgramApplyFolderLocalPins(DialogFilter filter) {\n"
            "        // Colgram S2: overflow-only apply folder pins\n"
            "        if (filter == null || mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        LongSparseIntArray cached = colgramGetFolderPins(filter.id);\n"
            "        int n = cached.size();\n"
            "        if (n == 0) {\n"
            "            return;\n"
            "        }\n"
            "        int maxServerIdx = 0;\n"
            "        for (int i = 0, sz = filter.pinnedDialogs.size(); i < sz; i++) {\n"
            "            int v = filter.pinnedDialogs.valueAt(i);\n"
            "            if (v > maxServerIdx) maxServerIdx = v;\n"
            "        }\n"
            "        for (int i = 0; i < n; i++) {\n"
            "            long did = cached.keyAt(i);\n"
            "            if (filter.pinnedDialogs.indexOfKey(did) < 0) {\n"
            "                filter.pinnedDialogs.put(did, ++maxServerIdx);\n"
            "                if (!filter.alwaysShow.contains(did)) {\n"
            "                    filter.alwaysShow.add(did);\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "MessagesController.java S2 overflow-only folder pins",
        eol_patch_fn,
        marker="// Colgram S2: overflow-only folder pins",
    )

    _eol_replace(
        mc_path,
        (
            "        dialog.pinned = pin;\n"
            "        colgramSetLocalPin(dialogId, pin);"
        ),
        (
            "        dialog.pinned = pin;\n"
            "        TLRPC.User colgramPinMe = getUserConfig().getCurrentUser();\n"
            "        boolean colgramPinLocalOnly = (colgramPinMe != null && colgramPinMe.bot) || DialogObject.isEncryptedDialog(dialogId);\n"
            "        if (!pin || (taskId != -1 && colgramPinLocalOnly)) {\n"
            "            colgramSetLocalPin(dialogId, pin);\n"
            "        }"
        ),
        "MessagesController.pinDialog S2 do not write normal server pins into colgramLocalPins optimistically",
        eol_patch_fn,
        marker="boolean colgramPinLocalOnly = (colgramPinMe != null && colgramPinMe.bot) || DialogObject.isEncryptedDialog(dialogId);",
    )

    _eol_replace(
        mc_path,
        (
            "                getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    if ((error != null && pin) || (error == null && !pin)) {\n"
            "                        AndroidUtilities.runOnUIThread(() -> colgramSetLocalPin(dialogId, pin)); // Colgram: keep pin locally past server limit or on RPC error\n"
            "                    }"
        ),
        (
            "                getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    // Colgram S2: clear local pin on server success; keep local pin only on overflow/RPC error\n"
            "                    if (error != null && pin) {\n"
            "                        AndroidUtilities.runOnUIThread(() -> colgramSetLocalPin(dialogId, true));\n"
            "                    } else if (error == null) {\n"
            "                        AndroidUtilities.runOnUIThread(() -> colgramSetLocalPin(dialogId, false));\n"
            "                    }"
        ),
        "MessagesController.pinDialog S2 clear colgramLocalPin when server accepts pin",
        eol_patch_fn,
        marker="// Colgram S2: clear local pin on server success",
    )

    _eol_replace(
        mc_path,
        (
            "                    // Colgram: preserve unlimited local pins across server syncs so SQLite doesn't wipe them\n"
            "                    int localNumCursor = maxPinnedNum + newPinnedDialogs.size();\n"
            "                    for (Long localPinId : colgramLocalPinIds()) {\n"
            "                        TLRPC.Dialog ld = dialogs_dict.get(localPinId);\n"
            "                        if (ld != null && ld.folder_id == folderId && !(ld instanceof TLRPC.TL_dialogFolder)) {\n"
            "                            if (!pinnedDialogs.contains(localPinId)) {\n"
            "                                pinnedDialogs.add(localPinId);\n"
            "                                ld.pinned = true;\n"
            "                                ld.pinnedNum = ++localNumCursor;\n"
            "                                localDids.add(localPinId);\n"
            "                                localNums.add(ld.pinnedNum);\n"
            "                                changed = true;\n"
            "                            }\n"
            "                        }\n"
            "                    }"
        ),
        (
            "                    // Colgram S2: prune server-owned pins from colgramLocalPins and place true overflow pins strictly below server pins\n"
            "                    java.util.ArrayList<TLRPC.Dialog> overflowPinned = new java.util.ArrayList<>();\n"
            "                    for (Long localPinId : colgramLocalPinIds()) {\n"
            "                        if (pinnedDialogs.contains(localPinId)) {\n"
            "                            colgramSetLocalPin(localPinId, false);\n"
            "                            continue;\n"
            "                        }\n"
            "                        TLRPC.Dialog ld = dialogs_dict.get(localPinId);\n"
            "                        if (ld != null && ld.folder_id == folderId && !(ld instanceof TLRPC.TL_dialogFolder)) {\n"
            "                            overflowPinned.add(ld);\n"
            "                        }\n"
            "                    }\n"
            "                    if (!overflowPinned.isEmpty()) {\n"
            "                        int kOver = overflowPinned.size();\n"
            "                        for (int sIdx = 0; sIdx < pinnedDialogs.size(); sIdx++) {\n"
            "                            TLRPC.Dialog sd = dialogs_dict.get(pinnedDialogs.get(sIdx));\n"
            "                            if (sd != null && sd.pinned) {\n"
            "                                sd.pinnedNum += kOver;\n"
            "                                localDids.add(sd.id);\n"
            "                                localNums.add(sd.pinnedNum);\n"
            "                            }\n"
            "                        }\n"
            "                        for (int oIdx = 0; oIdx < kOver; oIdx++) {\n"
            "                            TLRPC.Dialog ld = overflowPinned.get(oIdx);\n"
            "                            pinnedDialogs.add(ld.id);\n"
            "                            ld.pinned = true;\n"
            "                            ld.pinnedNum = kOver - oIdx;\n"
            "                            localDids.add(ld.id);\n"
            "                            localNums.add(ld.pinnedNum);\n"
            "                            changed = true;\n"
            "                        }\n"
            "                    }"
        ),
        "MessagesController.loadPinnedDialogs S2 place overflow pins strictly below server pins",
        eol_patch_fn,
        marker="// Colgram S2: prune server-owned pins from colgramLocalPins",
    )

    # S5: Cross-device TL_updateDialogUnreadMark(unread=true) clears ColgramLocalReadStore
    _eol_replace(
        mc_path,
        "                        getMessagesStorage().setDialogUnread(did, update.unread);\n                        TLRPC.Dialog dialog = dialogs_dict.get(did);",
        (
            "                        // Colgram S5: clear local read store on cross-device Mark-as-Unread\n"
            "                        if (update.unread && did != 0L) {\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearDialog(ApplicationLoader.applicationContext, currentAccount, did);\n"
            "                        }\n"
            "                        getMessagesStorage().setDialogUnread(did, update.unread);\n"
            "                        TLRPC.Dialog dialog = dialogs_dict.get(did);"
        ),
        "MessagesController.java S5 clear ColgramLocalReadStore on cross-device Mark-as-Unread",
        eol_patch_fn,
        marker="// Colgram S5: clear local read store on cross-device Mark-as-Unread",
    )

    # S7b: Voluntary channel/group leave on another device (chat.left && !chat.kicked) syncs cleanly instead of ghost-retaining
    _upgrade_or_patch(
        mc_path,
        [
            (
                "                            } else if (ChatObject.isNotInChat(chat) && dialog != null && !isNewsOnlyDialog(dialog.id) && (promoDialog == null || promoDialog.id != dialog.id)) {\n"
                "                                if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
                "                                    org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(currentAccount, dialog.id, chat.title, isDialogMuted(dialog.id, 0));\n"
                "                                } else {\n"
                "                                    deleteDialog(dialog.id, 0);\n"
                "                                }\n"
                "                            }"
            ),
            (
                "                            } else if (ChatObject.isNotInChat(chat) && dialog != null && !isNewsOnlyDialog(dialog.id) && (promoDialog == null || promoDialog.id != dialog.id)) {\n"
                "                                if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
                "                                    org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(dialog.id, chat.title);\n"
                "                                } else {\n"
                "                                    deleteDialog(dialog.id, 0);\n"
                "                                }\n"
                "                            }"
            ),
        ],
        (
            "                            } else if (ChatObject.isNotInChat(chat) && dialog != null && (promoDialog == null || promoDialog.id != dialog.id)) {\n"
            "                                if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
            "                                    org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(dialog.id, chat.title);\n"
            "                                } else {\n"
            "                                    deleteDialog(dialog.id, 0);\n"
            "                                }\n"
            "                            }"
        ),
        (
            "                            } else if (ChatObject.isNotInChat(chat) && dialog != null && !isNewsOnlyDialog(dialog.id) && (promoDialog == null || promoDialog.id != dialog.id)) {\n"
            "                                if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled() && (chat.kicked || chat instanceof TLRPC.TL_channelForbidden)) {\n"
            "                                    org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(currentAccount, dialog.id, chat.title, isDialogMuted(dialog.id, 0));\n"
            "                                } else {\n"
            "                                    deleteDialog(dialog.id, 0);\n"
            "                                }\n"
            "                            }"
        ),
        "MessagesController.java S7b sync voluntary cross-device channel leave while preserving kicked/forbidden",
        eol_patch_fn,
        marker="org.colgram.core.ColgramConfig.isAntiDeleteEnabled() && (chat.kicked || chat instanceof TLRPC.TL_channelForbidden)",
    )


def _patch_observed_last_seen(repo_path: str, eol_patch_fn) -> None:
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    mc_path = os.path.join(msg_dir, "MessagesController.java")
    lc_path = os.path.join(msg_dir, "LocaleController.java")

    # 1. Record real exact status timestamps in putUser when user.status.expires > 0
    _eol_replace(
        mc_path,
        "        updateEmojiStatusUntilUpdate(user.id, user.emoji_status);",
        (
            "        updateEmojiStatusUntilUpdate(user.id, user.emoji_status);\n"
            "        if (!user.bot && !user.self && user.id > 0 && user.status != null && user.status.expires > 0) {\n"
            "            int colgramPutNow = getConnectionsManager().getCurrentTime();\n"
            "            int colgramPutObs = colgramPutNow > 0 ? Math.min(user.status.expires, colgramPutNow) : user.status.expires;\n"
            "            org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                    ApplicationLoader.applicationContext, user.id, colgramPutObs, colgramPutNow);\n"
            "        }"
        ),
        "MessagesController.putUser record observed exact status timestamp",
        eol_patch_fn,
        marker="int colgramPutObs = colgramPutNow > 0 ? Math.min(user.status.expires, colgramPutNow) : user.status.expires;",
    )

    # 2. Record incoming TL_updateShortMessage / TL_updateShortChatMessage sender activity
    _eol_replace(
        mc_path,
        (
            "                    getMessagesStorage().setLastPtsValue(updates.pts);\n"
            "                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);"
        ),
        (
            "                    if (!updates.out && userId > 0 && userId != clientUserId) {\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, userId, updates.date,\n"
            "                                getConnectionsManager().getCurrentTime());\n"
            "                    }\n"
            "                    getMessagesStorage().setLastPtsValue(updates.pts);\n"
            "                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);"
        ),
        "MessagesController processUpdates record observed activity on TL_updateShortMessage/ShortChatMessage",
        eol_patch_fn,
        marker=("ApplicationLoader.applicationContext, userId, updates.date,", "COLGRAM_CG81_SHORT_MSG_VIP_DISPATCH = 1"),
    )

    # 3. Record incoming TL_updateNewMessage / TL_updateNewChannelMessage sender activity
    _eol_replace(
        mc_path,
        (
            "                if (newMessageCallback != null && newMessageCallback.onMessageReceived(message)) {\n"
            "                    newMessageCallback = null;\n"
            "                }"
        ),
        (
            "                if (newMessageCallback != null && newMessageCallback.onMessageReceived(message)) {\n"
            "                    newMessageCallback = null;\n"
            "                }\n"
            "                if (!(baseUpdate instanceof TL_update.TL_updateNewScheduledMessage) && !message.out) {\n"
            "                    long colgramObsSenderId = 0L;\n"
            "                    if (message.from_id instanceof TLRPC.TL_peerUser) {\n"
            "                        colgramObsSenderId = message.from_id.user_id;\n"
            "                    } else if (message.from_id == null && message.peer_id instanceof TLRPC.TL_peerUser) {\n"
            "                        colgramObsSenderId = message.peer_id.user_id;\n"
            "                    }\n"
            "                    if (colgramObsSenderId > 0L && colgramObsSenderId != getUserConfig().getClientUserId()) {\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, colgramObsSenderId, message.date,\n"
            "                                getConnectionsManager().getCurrentTime());\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController processUpdateArray record observed activity on TL_updateNewMessage/NewChannelMessage",
        eol_patch_fn,
        marker="long colgramObsSenderId = 0L;",
    )

    # 4. Record outgoing DM read receipts (TL_updateReadHistoryOutbox for positive user_id)
    _eol_replace(
        mc_path,
        (
            "                    TLRPC.User user = getUser(update.peer.user_id);\n"
            "                    if (user != null && user.status != null && user.status.expires <= 0 && Math.abs(getConnectionsManager().getCurrentTime() - date) < 30) {\n"
            "                        onlinePrivacy.put(update.peer.user_id, date);\n"
            "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                    }"
        ),
        (
            "                    TLRPC.User user = getUser(update.peer.user_id);\n"
            "                    int colgramReadNow = getConnectionsManager().getCurrentTime();\n"
            "                    if (update.peer.user_id > 0 && update.peer.user_id != getUserConfig().getClientUserId()) {\n"
            "                        int colgramReadObsSec = date > 0 ? date : colgramReadNow;\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, update.peer.user_id, colgramReadObsSec, colgramReadNow);\n"
            "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                    }\n"
            "                    if (user != null && user.status != null && user.status.expires <= 0 && Math.abs(colgramReadNow - date) < 30) {\n"
            "                        onlinePrivacy.put(update.peer.user_id, date);\n"
            "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                    }"
        ),
        "MessagesController TL_updateReadHistoryOutbox record observed peer read activity",
        eol_patch_fn,
        marker="int colgramReadObsSec = date > 0 ? date : colgramReadNow;",
    )

    # 5. Record typing / recording updates (TL_updateUserTyping, TL_updateChatUserTyping, TL_updateChannelUserTyping, TL_updateEncryptedChatTyping)
    _eol_replace(
        mc_path,
        (
            "                } else if (userId != getUserConfig().getClientUserId()) {\n"
            "                    if (action instanceof TLRPC.TL_speakingInGroupCallAction) {"
        ),
        (
            "                } else if (userId != getUserConfig().getClientUserId()) {\n"
            "                    if (userId > 0 && !(action instanceof TLRPC.TL_sendMessageCancelAction)) {\n"
            "                        int colgramTypNow = getConnectionsManager().getCurrentTime();\n"
            "                        int colgramTypSec = date > 0 ? date : colgramTypNow;\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, userId, colgramTypSec, colgramTypNow);\n"
            "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                    }\n"
            "                    if (action instanceof TLRPC.TL_speakingInGroupCallAction) {"
        ),
        "MessagesController TL_updateUserTyping/ChatUserTyping/ChannelUserTyping record observed activity",
        eol_patch_fn,
        marker="int colgramTypSec = date > 0 ? date : colgramTypNow;",
    )
    _eol_replace(
        mc_path,
        (
            "                    if (Math.abs(getConnectionsManager().getCurrentTime() - date) < 30) {\n"
            "                        onlinePrivacy.put(encryptedChat.user_id, date);\n"
            "                    }"
        ),
        (
            "                    int colgramEncTypNow = getConnectionsManager().getCurrentTime();\n"
            "                    if (encryptedChat.user_id > 0) {\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, encryptedChat.user_id,\n"
            "                                date > 0 ? date : colgramEncTypNow, colgramEncTypNow);\n"
            "                    }\n"
            "                    if (Math.abs(colgramEncTypNow - date) < 30) {\n"
            "                        onlinePrivacy.put(encryptedChat.user_id, date);\n"
            "                    }"
        ),
        "MessagesController TL_updateEncryptedChatTyping record observed activity",
        eol_patch_fn,
        marker="int colgramEncTypNow = getConnectionsManager().getCurrentTime();",
    )

    # 6. Record message edits from other users (TL_updateEditMessage / TL_updateEditChannelMessage)
    _eol_replace(
        mc_path,
        (
            "                                if (peer != null && from_id == DialogObject.getPeerDialogId(peer.peer)) {\n"
            "                                    message.out = true;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                }"
        ),
        (
            "                                if (peer != null && from_id == DialogObject.getPeerDialogId(peer.peer)) {\n"
            "                                    message.out = true;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                    if (!message.out) {\n"
            "                        long colgramEditAuthorId = 0L;\n"
            "                        if (message.from_id instanceof TLRPC.TL_peerUser) {\n"
            "                            colgramEditAuthorId = message.from_id.user_id;\n"
            "                        } else if (message.from_id == null && message.peer_id instanceof TLRPC.TL_peerUser) {\n"
            "                            colgramEditAuthorId = message.peer_id.user_id;\n"
            "                        }\n"
            "                        int colgramEditObsSec = message.edit_date > 0 ? message.edit_date : message.date;\n"
            "                        if (colgramEditAuthorId > 0L && colgramEditObsSec > 0 && colgramEditAuthorId != clientUserId) {\n"
            "                            org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                    ApplicationLoader.applicationContext, colgramEditAuthorId, colgramEditObsSec,\n"
            "                                    getConnectionsManager().getCurrentTime());\n"
            "                        }\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController TL_updateEditMessage/EditChannelMessage record observed author activity",
        eol_patch_fn,
        marker="long colgramEditAuthorId = 0L;",
    )

    # 7. Record TL_updateUserStatus when status carries a real timestamp (expires > 0)
    _eol_replace(
        mc_path,
        (
            "                        if (currentUser != null) {\n"
            "                            currentUser.id = update.user_id;\n"
            "                            currentUser.status = update.status;\n"
            "                        }"
        ),
        (
            "                        if (update.user_id > 0 && update.user_id != getUserConfig().getClientUserId()\n"
            "                                && update.status != null && update.status.expires > 0) {\n"
            "                            int colgramStatusNow = getConnectionsManager().getCurrentTime();\n"
            "                            int colgramStatusObs = colgramStatusNow > 0 ? Math.min(update.status.expires, colgramStatusNow) : update.status.expires;\n"
            "                            org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                    ApplicationLoader.applicationContext, update.user_id, colgramStatusObs, colgramStatusNow);\n"
            "                        }\n"
            "                        if (currentUser != null) {\n"
            "                            currentUser.id = update.user_id;\n"
            "                            currentUser.status = update.status;\n"
            "                        }"
        ),
        "MessagesController TL_updateUserStatus record real status timestamp",
        eol_patch_fn,
        marker="int colgramStatusObs = colgramStatusNow > 0 ? Math.min(update.status.expires, colgramStatusNow) : update.status.expires;",
    )

    # 8. Format observed presence in LocaleController.formatUserStatus when user status is hidden
    _eol_replace(
        lc_path,
        (
            "        if (user == null || user.status == null || user.status.expires == 0 || UserObject.isDeleted(user) || user instanceof TLRPC.TL_userEmpty) {\n"
            '            return getString("ALongTimeAgo", R.string.ALongTimeAgo);\n'
            "        } else {"
        ),
        (
            "        if (org.colgram.core.ColgramConfig.isObservedLastSeenEnabled()\n"
            "                && user != null && !user.bot && !user.support && !user.self\n"
            "                && !(user instanceof TLRPC.TL_userEmpty) && !UserObject.isDeleted(user) && !UserObject.isService(user.id)\n"
            "                && (user.status == null || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(user.status.expires))) {\n"
            "            int colgramObsSec = org.colgram.core.ColgramObservedPresenceStore.getObservedLastSeenSec(\n"
            "                    ApplicationLoader.applicationContext, user.id);\n"
            "            if (colgramObsSec > 0) {\n"
            "                int colgramNowSec = ConnectionsManager.getInstance(currentAccount).getCurrentTime();\n"
            "                LocaleInfo colgramLocInfo = getInstance().currentLocaleInfo;\n"
            '                String colgramLang = colgramLocInfo != null && colgramLocInfo.pluralLangCode != null ? colgramLocInfo.pluralLangCode : (getInstance().currentLocale != null ? getInstance().currentLocale.getLanguage() : "ru");\n'
            '                boolean colgramIsRu = colgramLang == null || colgramLang.startsWith("ru") || colgramLang.startsWith("uk") || colgramLang.startsWith("be");\n'
            "                String colgramBaseOnline = (colgramNowSec > 0 && (colgramNowSec - colgramObsSec) < org.colgram.core.ColgramObservedPresenceStore.JUST_NOW_WINDOW_SEC)\n"
            "                        ? null : formatDateOnline(colgramObsSec, madeShorter);\n"
            "                String colgramFormattedObs = org.colgram.core.ColgramObservedPresenceStore.formatObservedSuffix(\n"
            "                        colgramObsSec, colgramNowSec, colgramBaseOnline, colgramIsRu);\n"
            "                if (colgramFormattedObs != null) {\n"
            "                    return colgramFormattedObs;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        if (user == null || user.status == null || user.status.expires == 0 || UserObject.isDeleted(user) || user instanceof TLRPC.TL_userEmpty) {\n"
            '            return getString("ALongTimeAgo", R.string.ALongTimeAgo);\n'
            "        } else {"
        ),
        "LocaleController.formatUserStatus show observed last seen when peer status is hidden",
        eol_patch_fn,
        marker="org.colgram.core.ColgramObservedPresenceStore.formatObservedSuffix(",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply all CG24 WS-1 Sync, Presence, Contact Opt-In, Deleted-Reply, Muted-DM Anti-Delete, Media Edit History & Multi-Device Symbiosis patches."""
    _ = patch_file_fn
    _patch_connections_and_presence(repo_path, eol_patch_fn)
    _patch_contact_sync_opt_in(repo_path, eol_patch_fn)
    _patch_deleted_reply(repo_path, eol_patch_fn)
    _patch_muted_dm_keep_deleted(repo_path, eol_patch_fn)
    _patch_media_edit_history_and_symbiosis(repo_path, eol_patch_fn)
    _patch_observed_last_seen(repo_path, eol_patch_fn)

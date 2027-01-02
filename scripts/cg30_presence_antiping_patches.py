"""CG30 Real-Device Presence (Observed Last-Seen) & Anti-Ping Phantom Mention Patches.

Modular patch script exporting `apply_cg30_presence_antiping_patches(repo_path, patch_file_eol=None)`:

1. LocaleController.java:
   - Harden hidden-status detection in `formatUserStatus()` across `TL_userStatusRecently`,
     `TL_userStatusLastWeek`, `TL_userStatusLastMonth`, `TL_userStatusEmpty`, `TL_userStatusHidden`,
     and `isHiddenStatus(user.status.expires)`.
   - Fall back to wall-clock seconds when `ConnectionsManager.getCurrentTime() <= 0`.
   - Format exact relative minutes (`"был(а) N мин назад (замечен)"` / `"last seen N min ago (observed)"`)
     via `ColgramObservedPresenceStore.formatRelativeMinutesOrDate(...)` + `formatObservedSuffix(...)`
     for <60m observations, and clock time (`"был(а) сегодня в HH:MM (замечен)"`) for >=60m.
   - Prefer fresher observed timestamp (>60s newer) when a cached `TL_userStatusOffline` is stale.
   - Never fabricate timestamps for unobserved users (honest fallback to `"был(а) недавно"`).

2. MessagesController.java:
   - Seed `ColgramObservedPresenceStore` from ALL real server-authenticated signals:
     loaded dialogs (`processLoadedDialogs`), loaded chat history (`processLoadedMessages` + UI
     `UPDATE_MASK_STATUS`), `getDifference` & `getChannelDifference` `res.new_messages`,
     `TL_updateMessageReactions` (`recent_reactions`), `TL_updateUserStatus` & `putUser`
     Online -> Hidden/Recently transitions, and `onlinePrivacy` expiry in `updateTimerProc()`.
   - Propagate `UPDATE_MASK_STATUS` on incoming messages, edits, and reactions so open headers
     update immediately instead of staying stuck on `"был(а) недавно"`.
   - Eliminate Anti-Ping race conditions & edit bypasses:
     pre-filter `res.new_messages` in `getChannelDifference` / `getDifference` BEFORE building
     `MessageObject`s / `updateInterfaceWithMessages`, pre-filter `TL_updateShortMessage`/
     `ShortChatMessage` BEFORE UI dispatch, and pre-filter `editingMessages` (`TL_updateEditMessage`
     / `TL_updateEditChannelMessage`) BEFORE `putMessages(..., -2, ...)` & `processEditedMessages`.

3. MessagesStorage.java:
   - Add deadlock-proof primary-key `colgramLookupReplyIsSelfState(dialogId, msgId)` (`SELECT out
     FROM messages_v2 WHERE uid = ? AND mid = ? LIMIT 1`) so Anti-Ping verifies live incoming
     replies even before `msg.replyMessage` is asynchronously loaded.
   - Enforce `ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message)` on
     edited messages (`load_type == -2`) BEFORE `oldMention != message.mentioned` increments
     `dialogs.unread_count_i`.

4. StoriesController.java:
   - Record observed activity from `TL_updateStory` (story publish timestamp) and
     `applyStoryViewsBlocked(StoryViewsList)` (exact story-viewer timestamps).

5. LaunchActivity.java:
   - Flush debounced `ColgramObservedPresenceStore` writes in `onPause()` so CG30's 30s background
     persist never loses recently observed timestamps when leaving or closing the app.

6. ProfileActivity.java:
   - Hide the non-Premium `"Show"` (`hiddenStatusButton`) upsell pill when Colgram already displays
     a real observed last-seen timestamp for that user.
"""
from __future__ import annotations

import os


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


def _patch_eol_variants(
    path: str,
    anchors: list[str],
    replacement: str,
    label: str,
    patch_file_eol=None,
    marker: str = "",
    superseded_marker: str | None = None,
) -> bool:
    """Apply an EOL-preserving, 2-pass idempotent replacement matching any known anchor variant."""
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_marker_present(norm, superseded_marker) or _tlm.is_marker_present(norm, marker) or _tlm.is_replacement_present(norm, new_norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if patch_file_eol is not None:
                return bool(patch_file_eol(path, m_old, m_new, label))
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    if patch_file_eol is not None:
        return bool(patch_file_eol(path, anchors[-1].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg30_presence_antiping_patches: anchor missing for {label} in {path}")


def _patch_connections_manager(repo_path: str, patch_file_eol=None) -> None:
    cm_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet", "ConnectionsManager.java"
    )
    if not os.path.isfile(cm_path):
        return

    # 0. Non-constructing current-time accessor so early boot / MessagesController.<init> /
    #    LocaleController.<init> never triggers the LocaleController -> MessagesController ->
    #    ConnectionsManager -> LocaleController singleton recursion StackOverflowError.
    _patch_eol_variants(
        cm_path,
        [
            "    public static ConnectionsManager getInstance(int num) {",
        ],
        (
            "    public static int colgramPeekCurrentTime(int account) {\n"
            "        if (account >= 0 && account < Instance.length) {\n"
            "            ConnectionsManager cm = Instance[account];\n"
            "            if (cm != null) {\n"
            "                int now = cm.getCurrentTime();\n"
            "                if (now > 0) {\n"
            "                    return now;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        return (int) (System.currentTimeMillis() / 1000L);\n"
            "    }\n\n"
            "    public static ConnectionsManager getInstance(int num) {"
        ),
        "ConnectionsManager add non-constructing colgramPeekCurrentTime helper (CG31)",
        patch_file_eol=patch_file_eol,
        marker="public static int colgramPeekCurrentTime(int account)",
    )


def _patch_locale_controller(repo_path: str, patch_file_eol=None) -> None:
    lc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "LocaleController.java"
    )
    if not os.path.isfile(lc_path):
        return

    # 1a. Upgrade formatUserStatus observed-presence block: relative minutes (<60m),
    #     clock time (>=60m), hidden status type guards, and non-constructing time lookup.
    _patch_eol_variants(
        lc_path,
        [
            # Prior CG30 live shape (upgrade getInstance().getCurrentTime() -> colgramPeekCurrentTime())
            (
                "        if (org.colgram.core.ColgramConfig.isObservedLastSeenEnabled()\n"
                "                && user != null && !user.bot && !user.support && !user.self\n"
                "                && !(user instanceof TLRPC.TL_userEmpty) && !UserObject.isDeleted(user) && !UserObject.isService(user.id)\n"
                "                && (user.status == null\n"
                "                        || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(user.status.expires)\n"
                "                        || user.status instanceof TLRPC.TL_userStatusRecently\n"
                "                        || user.status instanceof TLRPC.TL_userStatusLastWeek\n"
                "                        || user.status instanceof TLRPC.TL_userStatusLastMonth\n"
                "                        || user.status instanceof TLRPC.TL_userStatusEmpty\n"
                "                        || user.status instanceof TLRPC.TL_userStatusHidden)) {\n"
                "            int colgramObsSec = org.colgram.core.ColgramObservedPresenceStore.getObservedLastSeenSec(\n"
                "                    ApplicationLoader.applicationContext, user.id);\n"
                "            if (colgramObsSec > 0) {\n"
                "                int colgramNowSec = ConnectionsManager.getInstance(currentAccount).getCurrentTime();\n"
                "                if (colgramNowSec <= 0) {\n"
                "                    colgramNowSec = (int) (System.currentTimeMillis() / 1000L);\n"
                "                }\n"
                "                LocaleInfo colgramLocInfo = getInstance().currentLocaleInfo;\n"
                '                String colgramLang = colgramLocInfo != null && colgramLocInfo.pluralLangCode != null ? colgramLocInfo.pluralLangCode : (getInstance().currentLocale != null ? getInstance().currentLocale.getLanguage() : "ru");\n'
                '                boolean colgramIsRu = colgramLang == null || colgramLang.startsWith("ru") || colgramLang.startsWith("uk") || colgramLang.startsWith("be");\n'
                "                int colgramObsDiff = colgramNowSec - colgramObsSec;\n"
                "                String colgramRawDate = (colgramNowSec > 0 && colgramObsDiff < org.colgram.core.ColgramObservedPresenceStore.RELATIVE_MINUTES_WINDOW_SEC)\n"
                "                        ? null : formatDateOnline(colgramObsSec, madeShorter);\n"
                "                String colgramBaseOnline = org.colgram.core.ColgramObservedPresenceStore.formatRelativeMinutesOrDate(\n"
                "                        colgramObsSec, colgramNowSec, colgramRawDate, colgramIsRu);\n"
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
            # Post cg24_sync_auth_patches anchor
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
            # Pristine f2908b14 + 010 anchor
            (
                "        if (user == null || user.status == null || user.status.expires == 0 || UserObject.isDeleted(user) || user instanceof TLRPC.TL_userEmpty) {\n"
                '            return getString("ALongTimeAgo", R.string.ALongTimeAgo);\n'
                "        } else {"
            ),
        ],
        (
            "        if (org.colgram.core.ColgramConfig.isObservedLastSeenEnabled()\n"
            "                && user != null && !user.bot && !user.support && !user.self\n"
            "                && !(user instanceof TLRPC.TL_userEmpty) && !UserObject.isDeleted(user) && !UserObject.isService(user.id)\n"
            "                && (user.status == null\n"
            "                        || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(user.status.expires)\n"
            "                        || user.status instanceof TLRPC.TL_userStatusRecently\n"
            "                        || user.status instanceof TLRPC.TL_userStatusLastWeek\n"
            "                        || user.status instanceof TLRPC.TL_userStatusLastMonth\n"
            "                        || user.status instanceof TLRPC.TL_userStatusEmpty\n"
            "                        || user.status instanceof TLRPC.TL_userStatusHidden)) {\n"
            "            int colgramObsSec = org.colgram.core.ColgramObservedPresenceStore.getObservedLastSeenSec(\n"
            "                    ApplicationLoader.applicationContext, user.id);\n"
            "            if (colgramObsSec > 0) {\n"
            "                int colgramNowSec = ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
            "                LocaleInfo colgramLocInfo = getInstance().currentLocaleInfo;\n"
            '                String colgramLang = colgramLocInfo != null && colgramLocInfo.pluralLangCode != null ? colgramLocInfo.pluralLangCode : (getInstance().currentLocale != null ? getInstance().currentLocale.getLanguage() : "ru");\n'
            '                boolean colgramIsRu = colgramLang == null || colgramLang.startsWith("ru") || colgramLang.startsWith("uk") || colgramLang.startsWith("be");\n'
            "                int colgramObsDiff = colgramNowSec - colgramObsSec;\n"
            "                String colgramRawDate = (colgramNowSec > 0 && colgramObsDiff < org.colgram.core.ColgramObservedPresenceStore.RELATIVE_MINUTES_WINDOW_SEC)\n"
            "                        ? null : formatDateOnline(colgramObsSec, madeShorter);\n"
            "                String colgramBaseOnline = org.colgram.core.ColgramObservedPresenceStore.formatRelativeMinutesOrDate(\n"
            "                        colgramObsSec, colgramNowSec, colgramRawDate, colgramIsRu);\n"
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
        "LocaleController.formatUserStatus relative-minute observed formatting & full hidden-status coverage (CG30/CG31)",
        patch_file_eol=patch_file_eol,
        marker="int colgramNowSec = ConnectionsManager.colgramPeekCurrentTime(currentAccount);",
    )

    # 1b. When exact offline timestamp is cached stale, prefer strictly fresher real observation (>60s newer)
    _patch_eol_variants(
        lc_path,
        [
            (
                "                } else if (user.status.expires == -102 || user.status.expires == -1002) {\n"
                '                    return getString("WithinAMonth", R.string.WithinAMonth);\n'
                "                } else {\n"
                "                    return formatDateOnline(user.status.expires, madeShorter);\n"
                "                }"
            ),
        ],
        (
            "                } else if (user.status.expires == -102 || user.status.expires == -1002) {\n"
            '                    return getString("WithinAMonth", R.string.WithinAMonth);\n'
            "                } else {\n"
            "                    int colgramEffectiveOfflineSec = user.status.expires;\n"
            "                    if (org.colgram.core.ColgramConfig.isObservedLastSeenEnabled()\n"
            "                            && !user.bot && !user.support && !user.self) {\n"
            "                        int colgramFresherObs = org.colgram.core.ColgramObservedPresenceStore.getObservedLastSeenSec(\n"
            "                                ApplicationLoader.applicationContext, user.id);\n"
            "                        if (colgramFresherObs > colgramEffectiveOfflineSec + 60\n"
            "                                && (currentTime <= 0 || colgramFresherObs <= currentTime + org.colgram.core.ColgramObservedPresenceStore.MAX_FUTURE_SKEW_SEC)) {\n"
            "                            colgramEffectiveOfflineSec = colgramFresherObs;\n"
            "                        }\n"
            "                    }\n"
            "                    return formatDateOnline(colgramEffectiveOfflineSec, madeShorter);\n"
            "                }"
        ),
        "LocaleController.formatUserStatus prefer fresher real observed timestamp over stale cached offline expires (CG30)",
        patch_file_eol=patch_file_eol,
        marker="int colgramEffectiveOfflineSec = user.status.expires;",
    )


def _patch_messages_controller(repo_path: str, patch_file_eol=None) -> None:
    mc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    if not os.path.isfile(mc_path):
        return

    # 2a. Upgrade putUser to also capture Online -> Hidden/Recently transitions without ever
    #     invoking ConnectionsManager.getInstance() unconditionally during MessagesController.<init>()
    #     (addSupportUser() inserts service users 333000/777000 with status == null).
    _patch_eol_variants(
        mc_path,
        [
            # Prior CG30 live anchor (upgrade out of unconditional colgramSafeCurrentTimeSec call)
            (
                "        updateEmojiStatusUntilUpdate(user.id, user.emoji_status);\n"
                "        if (!user.bot && !user.support && !user.self && user.id > 0) {\n"
                "            int colgramPutNow = colgramSafeCurrentTimeSec();\n"
                "            if (user.status != null && user.status.expires > 0) {\n"
                "                int colgramPutObs = colgramPutNow > 0 ? Math.min(user.status.expires, colgramPutNow) : user.status.expires;\n"
                "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
                "                        ApplicationLoader.applicationContext, user.id, colgramPutObs, colgramPutNow);\n"
                "            } else if (oldUser != null && oldUser.status != null\n"
                "                    && (oldUser.status instanceof TLRPC.TL_userStatusOnline || (colgramPutNow > 0 && oldUser.status.expires > colgramPutNow - 300))\n"
                "                    && (user.status == null || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(user.status.expires))) {\n"
                "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
                "                        ApplicationLoader.applicationContext, user.id, colgramPutNow, colgramPutNow);\n"
                "            }\n"
                "        }"
            ),
            # Post cg24_sync_auth_patches anchor
            (
                "        updateEmojiStatusUntilUpdate(user.id, user.emoji_status);\n"
                "        if (!user.bot && !user.self && user.id > 0 && user.status != null && user.status.expires > 0) {\n"
                "            int colgramPutNow = getConnectionsManager().getCurrentTime();\n"
                "            int colgramPutObs = colgramPutNow > 0 ? Math.min(user.status.expires, colgramPutNow) : user.status.expires;\n"
                "            org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
                "                    ApplicationLoader.applicationContext, user.id, colgramPutObs, colgramPutNow);\n"
                "        }"
            ),
            # Pristine f2908b14 + 010 anchor
            "        updateEmojiStatusUntilUpdate(user.id, user.emoji_status);",
        ],
        (
            "        updateEmojiStatusUntilUpdate(user.id, user.emoji_status);\n"
            "        if (!user.bot && !user.support && !user.self && user.id > 0 && !UserObject.isService(user.id)) {\n"
            "            if (user.status != null && user.status.expires > 0) {\n"
            "                int colgramPutNow = colgramSafeCurrentTimeSec();\n"
            "                int colgramPutObs = colgramPutNow > 0 ? Math.min(user.status.expires, colgramPutNow) : user.status.expires;\n"
            "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                        ApplicationLoader.applicationContext, user.id, colgramPutObs, colgramPutNow);\n"
            "            } else if (oldUser != null && oldUser.status != null\n"
            "                    && (user.status == null || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(user.status.expires))) {\n"
            "                int colgramPutNow = colgramSafeCurrentTimeSec();\n"
            "                if (oldUser.status instanceof TLRPC.TL_userStatusOnline\n"
            "                        || (colgramPutNow > 0 && oldUser.status.expires > colgramPutNow - 300)) {\n"
            "                    org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                            ApplicationLoader.applicationContext, user.id, colgramPutNow, colgramPutNow);\n"
            "                }\n"
            "            }\n"
            "        }"
        ),
        "MessagesController.putUser record exact status & Online->Hidden transition safely without boot recursion (CG31)",
        patch_file_eol=patch_file_eol,
        marker="if (!user.bot && !user.support && !user.self && user.id > 0 && !UserObject.isService(user.id)) {",
    )

    _patch_eol_variants(
        mc_path,
        [
            "    public void putUsers(ArrayList<TLRPC.User> users, boolean fromCache) {",
        ],
        (
            "    private int colgramSafeCurrentTimeSec() {\n"
            "        return org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
            "    }\n\n"
            "    private boolean colgramRecordObservedFromReactions(TLRPC.MessageReactions reactions) {\n"
            "        if (!(reactions instanceof TLRPC.TL_messageReactions)) {\n"
            "            return false;\n"
            "        }\n"
            "        final TLRPC.TL_messageReactions mr = (TLRPC.TL_messageReactions) reactions;\n"
            "        if (mr.recent_reactions == null || mr.recent_reactions.isEmpty()) {\n"
            "            return false;\n"
            "        }\n"
            "        long selfId = getUserConfig().getClientUserId();\n"
            "        int nowSec = colgramSafeCurrentTimeSec();\n"
            "        boolean changed = false;\n"
            "        for (int i = 0, n = mr.recent_reactions.size(); i < n; i++) {\n"
            "            TLRPC.MessagePeerReaction pr = mr.recent_reactions.get(i);\n"
            "            if (pr == null || !(pr.peer_id instanceof TLRPC.TL_peerUser) || pr.date <= 0) {\n"
            "                continue;\n"
            "            }\n"
            "            long uid = pr.peer_id.user_id;\n"
            "            if (uid <= 0L || uid == selfId || UserObject.isService(uid)) {\n"
            "                continue;\n"
            "            }\n"
            "            TLRPC.User u = getUser(uid);\n"
            "            if (u != null && (u.bot || u.support || u.self)) {\n"
            "                continue;\n"
            "            }\n"
            "            if (org.colgram.core.ColgramObservedPresenceStore.recordObservedActivityIfNewer(\n"
            "                    ApplicationLoader.applicationContext, uid, pr.date, nowSec)) {\n"
            "                changed = true;\n"
            "            }\n"
            "        }\n"
            "        return changed;\n"
            "    }\n\n"
            "    private boolean colgramRecordObservedFromMessage(TLRPC.Message message) {\n"
            "        if (message == null || message instanceof TLRPC.TL_messageEmpty || message.from_scheduled || message.post) {\n"
            "            return false;\n"
            "        }\n"
            "        boolean changed = false;\n"
            "        long selfId = getUserConfig().getClientUserId();\n"
            "        int nowSec = colgramSafeCurrentTimeSec();\n"
            "        if (!message.out) {\n"
            "            long senderId = 0L;\n"
            "            if (message.from_id instanceof TLRPC.TL_peerUser) {\n"
            "                senderId = message.from_id.user_id;\n"
            "            } else if (message.from_id == null && message.peer_id instanceof TLRPC.TL_peerUser) {\n"
            "                senderId = message.peer_id.user_id;\n"
            "            }\n"
            "            if (senderId > 0L && senderId != selfId && !UserObject.isService(senderId)) {\n"
            "                TLRPC.User u = getUser(senderId);\n"
            "                if (u == null || (!u.bot && !u.support && !u.self)) {\n"
            "                    int ts = Math.max(message.date, message.edit_date);\n"
            "                    if (ts > 0 && org.colgram.core.ColgramObservedPresenceStore.recordObservedActivityIfNewer(\n"
            "                            ApplicationLoader.applicationContext, senderId, ts, nowSec)) {\n"
            "                        changed = true;\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        if (message.reactions != null && colgramRecordObservedFromReactions(message.reactions)) {\n"
            "            changed = true;\n"
            "        }\n"
            "        return changed;\n"
            "    }\n\n"
            "    private boolean colgramRecordObservedFromMessages(ArrayList<TLRPC.Message> msgs) {\n"
            "        if (msgs == null || msgs.isEmpty()) {\n"
            "            return false;\n"
            "        }\n"
            "        boolean changed = false;\n"
            "        for (int i = 0, n = msgs.size(); i < n; i++) {\n"
            "            if (colgramRecordObservedFromMessage(msgs.get(i))) {\n"
            "                changed = true;\n"
            "            }\n"
            "        }\n"
            "        return changed;\n"
            "    }\n\n"
            "    public void putUsers(ArrayList<TLRPC.User> users, boolean fromCache) {"
        ),
        "MessagesController add colgramRecordObservedFromMessage/Messages/Reactions helpers (CG30)",
        patch_file_eol=patch_file_eol,
        marker="private boolean colgramRecordObservedFromMessages(ArrayList<TLRPC.Message> msgs)",
    )

    # Upgrade legacy CG30 colgramSafeCurrentTimeSec() on already-patched live trees (zero-op on pristine)
    _patch_eol_variants(
        mc_path,
        [
            (
                "    private int colgramSafeCurrentTimeSec() {\n"
                "        int now = getConnectionsManager().getCurrentTime();\n"
                "        return now > 0 ? now : (int) (System.currentTimeMillis() / 1000L);\n"
                "    }"
            ),
        ],
        (
            "    private int colgramSafeCurrentTimeSec() {\n"
            "        return org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
            "    }"
        ),
        "MessagesController.colgramSafeCurrentTimeSec use non-constructing colgramPeekCurrentTime (CG31)",
        patch_file_eol=patch_file_eol,
        marker="return org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);",
    )

    # 2b. Persist onlinePrivacy timestamps when they expire in updateTimerProc
    _patch_eol_variants(
        mc_path,
        [
            (
                "            if (toRemove != null) {\n"
                "                for (Long uid : toRemove) {\n"
                "                    onlinePrivacy.remove(uid);\n"
                "                }\n"
                "                AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_STATUS));\n"
                "            }"
            ),
        ],
        (
            "            if (toRemove != null) {\n"
            "                for (Long uid : toRemove) {\n"
            "                    Integer colgramPrivSec = onlinePrivacy.remove(uid);\n"
            "                    if (uid != null && uid > 0L && colgramPrivSec != null && colgramPrivSec > 0) {\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, uid, colgramPrivSec, currentServerTime);\n"
            "                    }\n"
            "                }\n"
            "                AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_STATUS));\n"
            "            }"
        ),
        "MessagesController.updateTimerProc persist onlinePrivacy timestamp before expiry removal (CG30)",
        patch_file_eol=patch_file_eol,
        marker="Integer colgramPrivSec = onlinePrivacy.remove(uid);",
    )

    # 2c. Seed observed presence when loading chat history (processLoadedMessages) + trigger status refresh
    _patch_eol_variants(
        mc_path,
        [
            (
                "        final ArrayList<MessageObject> objects = new ArrayList<>();\n"
                "        final ArrayList<Integer> messagesToReload = new ArrayList<>();\n"
                "        final HashMap<String, ArrayList<MessageObject>> webpagesToReload = new HashMap<>();"
            ),
        ],
        (
            "        if (mode == ChatActivity.MODE_DEFAULT && colgramRecordObservedFromMessages(messagesRes.messages)) {\n"
            "            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_STATUS));\n"
            "        }\n"
            "        final ArrayList<MessageObject> objects = new ArrayList<>();\n"
            "        final ArrayList<Integer> messagesToReload = new ArrayList<>();\n"
            "        final HashMap<String, ArrayList<MessageObject>> webpagesToReload = new HashMap<>();"
        ),
        "MessagesController.processLoadedMessages seed observed presence from loaded history (CG30)",
        patch_file_eol=patch_file_eol,
        marker="if (mode == ChatActivity.MODE_DEFAULT && colgramRecordObservedFromMessages(messagesRes.messages)) {",
    )

    # 2d. Seed observed presence when loading dialogs (processLoadedDialogs)
    _patch_eol_variants(
        mc_path,
        [
            (
                "            TLRPC.Message lastMessage = null;\n"
                "            ArrayList<MessageObject> newMessages = new ArrayList<>();\n"
                "            for (int a = 0; a < dialogsRes.messages.size(); a++) {"
            ),
        ],
        (
            "            colgramRecordObservedFromMessages(dialogsRes.messages);\n"
            "            TLRPC.Message lastMessage = null;\n"
            "            ArrayList<MessageObject> newMessages = new ArrayList<>();\n"
            "            for (int a = 0; a < dialogsRes.messages.size(); a++) {"
        ),
        "MessagesController.processLoadedDialogs seed observed presence from dialog top messages (CG30)",
        patch_file_eol=patch_file_eol,
        marker="colgramRecordObservedFromMessages(dialogsRes.messages);",
    )

    # 2e. getChannelDifference: seed observed presence & pre-filter phantom/spam mentions BEFORE UI MessageObjects
    _patch_eol_variants(
        mc_path,
        [
            (
                "                                for (int a = 0; a < res.new_messages.size(); a++) {\n"
                "                                    TLRPC.Message message = res.new_messages.get(a);\n"
                "                                    if (message instanceof TLRPC.TL_messageEmpty) {\n"
                "                                        continue;\n"
                "                                    }\n"
                "                                    message.unread = !(channelFinal != null && channelFinal.left || (message.out ? outboxValue : inboxValue) >= message.id || message.action instanceof TLRPC.TL_messageActionChannelCreate);"
            ),
        ],
        (
            "                                colgramRecordObservedFromMessages(res.new_messages);\n"
            "                                ColgramNativeColemailerBridge.preFilterIncomingMessages(currentAccount, res.new_messages);\n"
            "                                for (int a = 0; a < res.new_messages.size(); a++) {\n"
            "                                    TLRPC.Message message = res.new_messages.get(a);\n"
            "                                    if (message instanceof TLRPC.TL_messageEmpty) {\n"
            "                                        continue;\n"
            "                                    }\n"
            "                                    message.unread = !(channelFinal != null && channelFinal.left || (message.out ? outboxValue : inboxValue) >= message.id || message.action instanceof TLRPC.TL_messageActionChannelCreate);"
        ),
        "MessagesController.getChannelDifference seed observed presence & pre-filter mentions before UI dispatch (CG30)",
        patch_file_eol=patch_file_eol,
        marker="colgramRecordObservedFromMessages(res.new_messages);\n                                ColgramNativeColemailerBridge.preFilterIncomingMessages(currentAccount, res.new_messages);",
        superseded_marker="COLGRAM_CG65_ANTIPING_CHDIFF_CHATS = 1",
    )

    # 2f. getDifference: seed observed presence & pre-filter phantom/spam mentions BEFORE UI MessageObjects
    _patch_eol_variants(
        mc_path,
        [
            (
                "                                    if (message.dialog_id == clientUserId) {\n"
                "                                        message.unread = false;\n"
                "                                        message.media_unread = false;\n"
                "                                        message.out = true;\n"
                "                                    }\n\n"
                "                                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
                "                                    MessageObject obj = new MessageObject(currentAccount, message, usersDict, chatsDict, isDialogCreated, isDialogCreated);"
            ),
        ],
        (
            "                                    if (message.dialog_id == clientUserId) {\n"
            "                                        message.unread = false;\n"
            "                                        message.media_unread = false;\n"
            "                                        message.out = true;\n"
            "                                    }\n"
            "                                    colgramRecordObservedFromMessage(message);\n"
            "                                    ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);\n\n"
            "                                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
            "                                    MessageObject obj = new MessageObject(currentAccount, message, usersDict, chatsDict, isDialogCreated, isDialogCreated);"
        ),
        "MessagesController.getDifference seed observed presence & pre-filter mentions before UI dispatch (CG30)",
        patch_file_eol=patch_file_eol,
        marker="colgramRecordObservedFromMessage(message);\n                                    ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);",
        superseded_marker="COLGRAM_CG65_ANTIPING_DIFF_CHATS_CALL = 1",
    )

    # 2g. TL_updateShortMessage / TL_updateShortChatMessage: pre-filter BEFORE UI runnable + updateStatus
    _patch_eol_variants(
        mc_path,
        [
            # Post cg24_sync_auth_patches + spam_storage_patches anchor
            (
                "                    if (!updates.out && userId > 0 && userId != clientUserId) {\n"
                "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
                "                                ApplicationLoader.applicationContext, userId, updates.date,\n"
                "                                getConnectionsManager().getCurrentTime());\n"
                "                    }\n"
                "                    getMessagesStorage().setLastPtsValue(updates.pts);\n"
                "                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
                "                    MessageObject obj = new MessageObject(currentAccount, message, isDialogCreated, isDialogCreated);"
            ),
            # Pristine f2908b14 + 010 anchor
            (
                "                    getMessagesStorage().setLastPtsValue(updates.pts);\n"
                "                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
                "                    MessageObject obj = new MessageObject(currentAccount, message, isDialogCreated, isDialogCreated);"
            ),
        ],
        (
            "                    if (!updates.out && userId > 0 && userId != clientUserId) {\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, userId, updates.date,\n"
            "                                colgramSafeCurrentTimeSec());\n"
            "                        updateStatus = true;\n"
            "                    }\n"
            "                    if (!message.out) {\n"
            "                        ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);\n"
            "                    }\n"
            "                    getMessagesStorage().setLastPtsValue(updates.pts);\n"
            "                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
            "                    MessageObject obj = new MessageObject(currentAccount, message, isDialogCreated, isDialogCreated);"
        ),
        "MessagesController short message pre-filter phantom mentions before UI dispatch & refresh status (CG30)",
        patch_file_eol=patch_file_eol,
        marker="if (!message.out) {\n                        ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);\n                    }\n                    getMessagesStorage().setLastPtsValue(updates.pts);",
        superseded_marker="COLGRAM_CG81_SHORT_MSG_VIP_DISPATCH = 1",
    )

    # 2h. TL_updateNewMessage / TL_updateNewChannelMessage: also set UPDATE_MASK_STATUS & record reactions
    _patch_eol_variants(
        mc_path,
        [
            # Post cg24_sync_auth_patches anchor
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
            # Pristine f2908b14 + 010 anchor
            (
                "                if (newMessageCallback != null && newMessageCallback.onMessageReceived(message)) {\n"
                "                    newMessageCallback = null;\n"
                "                }"
            ),
        ],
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
            "                                colgramSafeCurrentTimeSec());\n"
            "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                    }\n"
            "                    if (message.reactions != null && colgramRecordObservedFromReactions(message.reactions)) {\n"
            "                        // colgram-cg30-newmsg-obs-status\n"
            "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController TL_updateNewMessage refresh status & record message reactions (CG30)",
        patch_file_eol=patch_file_eol,
        marker="// colgram-cg30-newmsg-obs-status",
    )

    # 2i. TL_updateEditMessage / TL_updateEditChannelMessage: refresh status on observed edit
    _patch_eol_variants(
        mc_path,
        [
            # Post cg24_sync_auth_patches anchor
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
            # Pristine f2908b14 + 010 anchor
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
        ],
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
            "                                    colgramSafeCurrentTimeSec());\n"
            "                            interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                        }\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController TL_updateEditMessage refresh status on observed edit (CG30)",
        patch_file_eol=patch_file_eol,
        marker="ApplicationLoader.applicationContext, colgramEditAuthorId, colgramEditObsSec,\n                                    colgramSafeCurrentTimeSec());\n                            interfaceUpdateMask |= UPDATE_MASK_STATUS;",
        superseded_marker="// COLGRAM_CG71_EDITMSG_DISPATCH = 1",
    )

    # 2j. TL_updateMessageReactions: record real-time reacting user timestamps
    _patch_eol_variants(
        mc_path,
        [
            (
                "            } else if (baseUpdate instanceof TL_update.TL_updateMessageReactions) {\n"
                "                TL_update.TL_updateMessageReactions update = (TL_update.TL_updateMessageReactions) baseUpdate;\n"
                "                long dialogId = MessageObject.getPeerId(update.peer);\n\n"
                "                getMessagesStorage().updateMessageReactions(dialogId, update.msg_id, update.reactions);"
            ),
        ],
        (
            "            } else if (baseUpdate instanceof TL_update.TL_updateMessageReactions) {\n"
            "                TL_update.TL_updateMessageReactions update = (TL_update.TL_updateMessageReactions) baseUpdate;\n"
            "                long dialogId = MessageObject.getPeerId(update.peer);\n"
            "                if (colgramRecordObservedFromReactions(update.reactions)) {\n"
            "                    interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
            "                }\n\n"
            "                getMessagesStorage().updateMessageReactions(dialogId, update.msg_id, update.reactions);"
        ),
        "MessagesController TL_updateMessageReactions record reacting user timestamps (CG30)",
        patch_file_eol=patch_file_eol,
        marker="if (colgramRecordObservedFromReactions(update.reactions)) {",
    )

    # 2k. editingMessages: pre-filter edited messages for phantom/stealth/spam mentions BEFORE storage & notification
    _patch_eol_variants(
        mc_path,
        [
            (
                "        if (editingMessages != null) {\n"
                "            for (int b = 0, size = editingMessages.size(); b < size; b++) {\n"
                "                TLRPC.TL_messages_messages messagesRes = new TLRPC.TL_messages_messages();\n"
                "                ArrayList<MessageObject> messageObjects = editingMessages.valueAt(b);\n"
                "                for (int a = 0, size2 = messageObjects.size(); a < size2; a++) {\n"
                "                    messagesRes.messages.add(messageObjects.get(a).messageOwner);\n"
                "                }\n"
                "                getMessagesStorage().putMessages(messagesRes, editingMessages.keyAt(b), -2, 0, false, 0, 0);\n"
                "            }"
            ),
        ],
        (
            "        if (editingMessages != null) {\n"
            "            for (int b = 0, size = editingMessages.size(); b < size; b++) {\n"
            "                TLRPC.TL_messages_messages messagesRes = new TLRPC.TL_messages_messages();\n"
            "                ArrayList<MessageObject> messageObjects = editingMessages.valueAt(b);\n"
            "                ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, messageObjects);\n"
            "                for (int a = 0, size2 = messageObjects.size(); a < size2; a++) {\n"
            "                    messagesRes.messages.add(messageObjects.get(a).messageOwner);\n"
            "                }\n"
            "                getMessagesStorage().putMessages(messagesRes, editingMessages.keyAt(b), -2, 0, false, 0, 0);\n"
            "            }"
        ),
        "MessagesController.processUpdateArray pre-filter edited messages for phantom/stealth mentions (CG30)",
        patch_file_eol=patch_file_eol,
        marker="ArrayList<MessageObject> messageObjects = editingMessages.valueAt(b);\n                ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, messageObjects);",
        superseded_marker="COLGRAM_CG65_ANTIPING_EDITING_CHATS = 1",
    )

    # 2l. TL_updateUserStatus: record Online -> Hidden/Recently transitions so going offline captures exact time
    _patch_eol_variants(
        mc_path,
        [
            # Post cg24_sync_auth_patches anchor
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
            # Pristine f2908b14 + 010 anchor
            (
                "                        if (currentUser != null) {\n"
                "                            currentUser.id = update.user_id;\n"
                "                            currentUser.status = update.status;\n"
                "                        }"
            ),
        ],
        (
            "                        if (update.user_id > 0 && update.user_id != getUserConfig().getClientUserId()) {\n"
            "                            int colgramStatusNow = colgramSafeCurrentTimeSec();\n"
            "                            if (update.status != null && update.status.expires > 0) {\n"
            "                                int colgramStatusObs = colgramStatusNow > 0 ? Math.min(update.status.expires, colgramStatusNow) : update.status.expires;\n"
            "                                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                        ApplicationLoader.applicationContext, update.user_id, colgramStatusObs, colgramStatusNow);\n"
            "                            } else if ((update.status == null || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(update.status.expires))\n"
            "                                    && (onlinePrivacy.containsKey(update.user_id)\n"
            "                                            || (currentUser != null && currentUser.status != null\n"
            "                                                    && (currentUser.status instanceof TLRPC.TL_userStatusOnline\n"
            "                                                            || (colgramStatusNow > 0 && currentUser.status.expires > colgramStatusNow - 300))))) {\n"
            "                                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                        ApplicationLoader.applicationContext, update.user_id, colgramStatusNow, colgramStatusNow);\n"
            "                            }\n"
            "                        }\n"
            "                        if (currentUser != null) {\n"
            "                            currentUser.id = update.user_id;\n"
            "                            currentUser.status = update.status;\n"
            "                        }"
        ),
        "MessagesController TL_updateUserStatus capture Online->Hidden/Recently transition timestamp (CG30)",
        patch_file_eol=patch_file_eol,
        marker="onlinePrivacy.containsKey(update.user_id)\n                                            || (currentUser != null && currentUser.status != null",
    )


def _patch_messages_storage(repo_path: str, patch_file_eol=None) -> None:
    ms_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    if not os.path.isfile(ms_path):
        return

    # 3a. Add deadlock-proof primary-key reply-out lookup helper for Anti-Ping live reply verification
    helper_block = (
        "    public int colgramLookupReplyIsSelfState(long dialogId, int msgId) {\n"
        "        if (dialogId == 0L || msgId <= 0) {\n"
        "            return 0;\n"
        "        }\n"
        "        if (Thread.currentThread() == storageQueue) {\n"
        "            return colgramLookupReplyIsSelfStateSync(dialogId, msgId);\n"
        "        }\n"
        "        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() || database == null || storageQueue == null) {\n"
        "            return 0;\n"
        "        }\n"
        "        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);\n"
        "        final int[] result = new int[]{0};\n"
        "        storageQueue.postRunnable(() -> {\n"
        "            try {\n"
        "                result[0] = colgramLookupReplyIsSelfStateSync(dialogId, msgId);\n"
        "            } finally {\n"
        "                latch.countDown();\n"
        "            }\n"
        "        });\n"
        "        try {\n"
        "            latch.await(150L, java.util.concurrent.TimeUnit.MILLISECONDS);\n"
        "        } catch (Throwable ignored) {\n"
        "        }\n"
        "        return result[0];\n"
        "    }\n\n"
        "    private int colgramLookupReplyIsSelfStateSync(long dialogId, int msgId) {\n"
        "        if (database == null || dialogId == 0L || msgId <= 0) {\n"
        "            return 0;\n"
        "        }\n"
        "        SQLiteCursor cursor = null;\n"
        "        try {\n"
        "            cursor = database.queryFinalized(String.format(java.util.Locale.US,\n"
        '                    "SELECT out FROM messages_v2 WHERE uid = %d AND mid = %d LIMIT 1", dialogId, msgId));\n'
        "            if (cursor.next()) {\n"
        "                return cursor.intValue(0) != 0 ? 1 : -1;\n"
        "            }\n"
        "        } catch (Throwable ignored) {\n"
        "        } finally {\n"
        "            if (cursor != null) {\n"
        "                cursor.dispose();\n"
        "            }\n"
        "        }\n"
        "        return 0;\n"
        "    }\n\n"
    )
    norm_ms, _ = _read_norm(ms_path)
    anchor_ms = (
        "    private void colgramPreFilterSpamMentions(ArrayList<TLRPC.Message> messages) {"
        if "    private void colgramPreFilterSpamMentions(ArrayList<TLRPC.Message> messages) {" in norm_ms
        else "    public void putMessages(ArrayList<TLRPC.Message> messages, boolean withTransaction, boolean useQueue, boolean doNotUpdateDialogDate, int downloadMask, boolean ifNoLastMessage, int mode, long threadMessageId) {"
    )
    _patch_eol_variants(
        ms_path,
        [anchor_ms],
        helper_block + anchor_ms,
        "MessagesStorage add deadlock-proof colgramLookupReplyIsSelfState helper (CG30)",
        patch_file_eol=patch_file_eol,
        marker="public int colgramLookupReplyIsSelfState(long dialogId, int msgId)",
    )

    # 3b. Enforce Anti-Ping on edited messages (load_type == -2) BEFORE mentionCountUpdate++
    _patch_eol_variants(
        ms_path,
        [
            (
                "                                boolean oldMention = cursor.intValue(3) != 0;\n"
                "                                int readState = cursor.intValue(4);\n"
                "                                if (oldMention != message.mentioned) {"
            ),
        ],
        (
            "                                if (!message.out && message.mentioned) {\n"
            "                                    MessageObject.getDialogId(message);\n"
            "                                    ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);\n"
            "                                }\n"
            "                                boolean oldMention = cursor.intValue(3) != 0;\n"
            "                                int readState = cursor.intValue(4);\n"
            "                                if (oldMention != message.mentioned) {"
        ),
        "MessagesStorage strip edited phantom/stealth mentions before mentionCountUpdate (CG30)",
        patch_file_eol=patch_file_eol,
        marker="if (!message.out && message.mentioned) {\n                                    MessageObject.getDialogId(message);\n                                    ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);",
    )


def _patch_stories_controller(repo_path: str, patch_file_eol=None) -> None:
    sc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Stories", "StoriesController.java"
    )
    if not os.path.isfile(sc_path):
        return

    # 4a. Record story publish timestamps in processUpdate(TL_updateStory) (CG33: recursion-safe colgramPeekCurrentTime)
    _patch_eol_variants(
        sc_path,
        [
            (
                "        if (dialogId > 0) {\n"
                "            user = MessagesController.getInstance(currentAccount).getUser(dialogId);\n"
                "            if (dialogId != org.telegram.messenger.UserConfig.getInstance(currentAccount).getClientUserId()\n"
                "                    && updateStory.story instanceof TL_stories.TL_storyItem\n"
                "                    && !updateStory.story.out && updateStory.story.date > 0\n"
                "                    && (user == null || (!user.bot && !user.support && !user.self))) {\n"
                "                int colgramStoryNow = org.telegram.tgnet.ConnectionsManager.getInstance(currentAccount).getCurrentTime();\n"
                "                if (colgramStoryNow <= 0) colgramStoryNow = (int) (System.currentTimeMillis() / 1000L);\n"
                "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
                "                        org.telegram.messenger.ApplicationLoader.applicationContext,\n"
                "                        dialogId, updateStory.story.date, colgramStoryNow);\n"
                "            }\n"
                "            if (user != null && (isContactOrService(user) || user.self)) {\n"
                "                storiesStorage.processUpdate(updateStory);\n"
                "            }\n"
                "        } else {"
            ),
            (
                "        if (dialogId > 0) {\n"
                "            user = MessagesController.getInstance(currentAccount).getUser(dialogId);\n"
                "            if (user != null && (isContactOrService(user) || user.self)) {\n"
                "                storiesStorage.processUpdate(updateStory);\n"
                "            }\n"
                "        } else {"
            ),
        ],
        (
            "        if (dialogId > 0) {\n"
            "            user = MessagesController.getInstance(currentAccount).getUser(dialogId);\n"
            "            if (dialogId != org.telegram.messenger.UserConfig.getInstance(currentAccount).getClientUserId()\n"
            "                    && updateStory.story instanceof TL_stories.TL_storyItem\n"
            "                    && !updateStory.story.out && updateStory.story.date > 0\n"
            "                    && (user == null || (!user.bot && !user.support && !user.self))) {\n"
            "                int colgramStoryNow = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
            "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                        org.telegram.messenger.ApplicationLoader.applicationContext,\n"
            "                        dialogId, updateStory.story.date, colgramStoryNow);\n"
            "            }\n"
            "            if (user != null && (isContactOrService(user) || user.self)) {\n"
            "                storiesStorage.processUpdate(updateStory);\n"
            "            }\n"
            "        } else {"
        ),
        "StoriesController.processUpdate record observed story publish timestamp via colgramPeekCurrentTime (CG33)",
        patch_file_eol=patch_file_eol,
        marker="int colgramStoryNow = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);",
    )

    # 4b. Record story viewer timestamps in applyStoryViewsBlocked(StoryViewsList) (CG33: recursion-safe colgramPeekCurrentTime)
    _patch_eol_variants(
        sc_path,
        [
            (
                "        long colgramSelfId = org.telegram.messenger.UserConfig.getInstance(currentAccount).getClientUserId();\n"
                "        int colgramViewNow = org.telegram.tgnet.ConnectionsManager.getInstance(currentAccount).getCurrentTime();\n"
                "        if (colgramViewNow <= 0) colgramViewNow = (int) (System.currentTimeMillis() / 1000L);\n"
                "        for (int i = 0; i < res.views.size(); ++i) {\n"
                "            TL_stories.StoryView view = res.views.get(i);\n"
                "            if (view == null) continue;\n"
                "            if (view.user_id > 0L && view.user_id != colgramSelfId && view.date > 0) {\n"
                "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
                "                        org.telegram.messenger.ApplicationLoader.applicationContext,\n"
                "                        view.user_id, view.date, colgramViewNow);\n"
                "            }\n"
                "            if (blockedOverride.containsKey(view.user_id)) {\n"
                "                blockedOverride.put(view.user_id, view.blocked_my_stories_from);\n"
                "            }\n"
                "        }"
            ),
            (
                "        for (int i = 0; i < res.views.size(); ++i) {\n"
                "            TL_stories.StoryView view = res.views.get(i);\n"
                "            if (blockedOverride.containsKey(view.user_id)) {\n"
                "                blockedOverride.put(view.user_id, view.blocked_my_stories_from);\n"
                "            }\n"
                "        }"
            ),
        ],
        (
            "        long colgramSelfId = org.telegram.messenger.UserConfig.getInstance(currentAccount).getClientUserId();\n"
            "        int colgramViewNow = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
            "        for (int i = 0; i < res.views.size(); ++i) {\n"
            "            TL_stories.StoryView view = res.views.get(i);\n"
            "            if (view == null) continue;\n"
            "            if (view.user_id > 0L && view.user_id != colgramSelfId && view.date > 0) {\n"
            "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                        org.telegram.messenger.ApplicationLoader.applicationContext,\n"
            "                        view.user_id, view.date, colgramViewNow);\n"
            "            }\n"
            "            if (blockedOverride.containsKey(view.user_id)) {\n"
            "                blockedOverride.put(view.user_id, view.blocked_my_stories_from);\n"
            "            }\n"
            "        }"
        ),
        "StoriesController.applyStoryViewsBlocked record observed story viewer timestamps via colgramPeekCurrentTime (CG33)",
        patch_file_eol=patch_file_eol,
        marker="int colgramViewNow = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);",
    )


def _patch_launch_activity(repo_path: str, patch_file_eol=None) -> None:
    la_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LaunchActivity.java"
    )
    if not os.path.isfile(la_path):
        return

    # 5. Flush debounced ColgramObservedPresenceStore writes on onPause() so 30s CG30 debounce never loses writes on close
    _patch_eol_variants(
        la_path,
        [
            "        StoryRecorder.onPause();",
        ],
        (
            "        StoryRecorder.onPause();\n"
            "        org.colgram.core.ColgramObservedPresenceStore.flushNow(ApplicationLoader.applicationContext);"
        ),
        "LaunchActivity.onPause flush ColgramObservedPresenceStore pending snapshot (CG30)",
        patch_file_eol=patch_file_eol,
        marker="org.colgram.core.ColgramObservedPresenceStore.flushNow(ApplicationLoader.applicationContext);",
    )


def _patch_profile_activity(repo_path: str, patch_file_eol=None) -> None:
    pa_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ProfileActivity.java"
    )
    if not os.path.isfile(pa_path):
        return

    # 6. Hide non-Premium "Show" upsell pill when Colgram already shows exact observed last-seen time
    _patch_eol_variants(
        pa_path,
        [
            "                hiddenStatusButton = user != null && !isOnline[0] && !getUserConfig().isPremium() && user.status != null && (user.status instanceof TLRPC.TL_userStatusRecently || user.status instanceof TLRPC.TL_userStatusLastMonth || user.status instanceof TLRPC.TL_userStatusLastWeek) && user.status.by_me;",
        ],
        (
            "                boolean colgramHasObservedLastSeen = user != null\n"
            "                        && org.colgram.core.ColgramConfig.isObservedLastSeenEnabled()\n"
            "                        && org.colgram.core.ColgramObservedPresenceStore.getObservedLastSeenSec(\n"
            "                                ApplicationLoader.applicationContext, user.id) > 0;\n"
            "                hiddenStatusButton = !colgramHasObservedLastSeen && user != null && !isOnline[0] && !getUserConfig().isPremium() && user.status != null && (user.status instanceof TLRPC.TL_userStatusRecently || user.status instanceof TLRPC.TL_userStatusLastMonth || user.status instanceof TLRPC.TL_userStatusLastWeek) && user.status.by_me;"
        ),
        "ProfileActivity hide non-Premium Show pill when observed last-seen is displayed (CG30)",
        patch_file_eol=patch_file_eol,
        marker="boolean colgramHasObservedLastSeen = user != null",
    )


def apply_cg30_presence_antiping_patches(repo_path: str, patch_file_eol=None) -> None:
    """Apply all CG30 Observed Presence & Anti-Ping Phantom Mention patches cleanly and idempotently."""
    _patch_connections_manager(repo_path, patch_file_eol=patch_file_eol)
    _patch_locale_controller(repo_path, patch_file_eol=patch_file_eol)
    _patch_messages_controller(repo_path, patch_file_eol=patch_file_eol)
    _patch_messages_storage(repo_path, patch_file_eol=patch_file_eol)
    _patch_stories_controller(repo_path, patch_file_eol=patch_file_eol)
    _patch_launch_activity(repo_path, patch_file_eol=patch_file_eol)
    _patch_profile_activity(repo_path, patch_file_eol=patch_file_eol)

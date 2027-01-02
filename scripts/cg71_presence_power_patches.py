# -*- coding: utf-8 -*-
"""CG71 Presence Watchlist, 'Recently' Intelligence & Zero-Loss Power patch module.

Strictly 2-pass idempotent, pure LF, and EOL-preserving on every patched Java file.

Track 1 (Presence Watchlist & 'Recently' Intelligence):
1. MessagesController.java:
   - Route observed presence helpers (colgramRecordObservedFromReactions,
     colgramRecordObservedFromMessage), onlinePrivacy expiry, TL_updateNewMessage,
     TL_updateEditMessage, TL_updateReadHistoryOutbox (fixing fromGetDifference && date==0
     false-now bug), TL_updateUserTyping/Chat/Channel + TL_sendMessageEmojiInteraction,
     TL_updateMessageReactions (DM fallback), TL_updateUserStatus (exact Online/Offline
     duration pairing), live profile mutations (EmojiStatus/Name/Photo/Phone),
     TL_updateNewStoryReaction, TL_updateGroupCallParticipants, TL_updatePhoneCall,
     TL_updates_channelDifferenceTooLong, and loadFullUser stories through
     ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(...).
   - Wire ColgramPresenceMonitorEngine.onForegroundTimerTick(currentAccount) into
     updateTimerProc().
2. MessagesStorage.java:
   - markMessagesContentAsRead: SELECT uid, mid, ttl, out and dispatch SRC_READ_CONTENT
     for outgoing DM voice/video/round notes read/listened by the peer.
   - Add colgramBackfillObservedPresenceTopDialogs(Runnable) and
     colgramBackfillObservedPresenceForUser(long) using uid_date_mid_idx_messages_v2.
3. StoriesController.java:
   - processAllStoriesResponse: record !fromCache story dates via SRC_STORY.
4. ContactsController.java:
   - reloadContactsStatuses: dispatch exact expires > 0 timestamps.
5. ProfileActivity.java:
   - Add colgram_presence_monitor = 200 menu item in otherItem.
   - Add colgramPresenceMonitorRow right below colgramKeepDeletedMutedRow.
   - Hook onResume()/onPause()/onFragmentDestroy() for active VIP focus & on-demand backfill.
   - Make onlineTextView[1] clickable to open ColgramPresenceMonitorSheet.
6. LaunchActivity.java:
   - onResume(): scheduleStartupBackfillOnce(currentAccount).
   - onPause(): ColgramPresenceWatchlistStore.flushNow(ApplicationLoader.applicationContext).

Track 2 (Zero-Loss Battery & Radio Optimization):
7. MessagesController.java:
   - Fix upstream 60ms-instead-of-60s bug in updateTimerProc() (themeCheck & passwordCheck).
8. ConnectionsManager.java:
   - Cut screen-off unplugged grace hold from 50s to 5s (keep 50s when charging or screen-on).
9. ChatActivity.java & DialogsActivity.java:
   - Pace blur3 invalidations to >=33ms during active RecyclerView fling (0ms idle snap).
10. AnimatedFileDrawable.java:
    - Tighten PAUSE_AFTER_TICKS from 10 to 3 (stops offscreen Choreographer ticks ~3x faster
      while staying 100% occlusion-safe for visible chat, PhotoViewer, and StoryViewer frames).
11. WallpaperParallaxEffect.java:
    - Use SENSOR_DELAY_UI + 32ms batching latency (API >= 19) + 0.002f pitch/roll deadzone.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_norm(path: str, norm: str, eol: str) -> None:
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(norm.replace("\n", eol))


def _apply_hunk(
    filepath: str,
    eol_patch_fn: Optional[Callable],
    old_n: str,
    new_n: str,
    description: str,
    marker: str,
) -> bool:
    if not os.path.isfile(filepath):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(filepath, old_n, new_n, description))
        raise FileNotFoundError(f"Missing target for {description}: {filepath}")
    norm, eol = _read_norm(filepath)
    if marker in norm:
        return False
    if old_n not in norm:
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(filepath, old_n, new_n, description))
        raise RuntimeError(f"Anchor not found for {description} in {filepath}")
    updated = norm.replace(old_n, new_n, 1)
    _write_norm(filepath, updated, eol)
    return True


def _apply_variants(
    filepath: str,
    eol_patch_fn: Optional[Callable],
    variants: Tuple[str, ...],
    new_n: str,
    description: str,
    marker: str,
) -> bool:
    if not os.path.isfile(filepath):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(filepath, variants[0], new_n, description))
        raise FileNotFoundError(f"Missing target for {description}: {filepath}")
    norm, eol = _read_norm(filepath)
    if marker in norm:
        return False
    for old_n in variants:
        if old_n in norm:
            updated = norm.replace(old_n, new_n, 1)
            _write_norm(filepath, updated, eol)
            return True
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(filepath, variants[0], new_n, description))
    raise RuntimeError(f"No anchor variant matched for {description} in {filepath}")


def apply(repo_path: str, eol_patch_fn: Optional[Callable] = None) -> None:
    src = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram")
    lc_path = os.path.join(src, "messenger", "LocaleController.java")
    mc_path = os.path.join(src, "messenger", "MessagesController.java")
    ms_path = os.path.join(src, "messenger", "MessagesStorage.java")
    cc_path = os.path.join(src, "messenger", "ContactsController.java")
    cm_path = os.path.join(src, "tgnet", "ConnectionsManager.java")
    sc_path = os.path.join(src, "ui", "Stories", "StoriesController.java")
    pa_path = os.path.join(src, "ui", "ProfileActivity.java")
    la_path = os.path.join(src, "ui", "LaunchActivity.java")
    ca_path = os.path.join(src, "ui", "ChatActivity.java")
    da_path = os.path.join(src, "ui", "DialogsActivity.java")
    afd_path = os.path.join(src, "ui", "Components", "AnimatedFileDrawable.java")
    wpe_path = os.path.join(src, "ui", "Components", "WallpaperParallaxEffect.java")

    # 0. LocaleController.java — filter stale observed timestamps on TL_userStatusRecently
    _apply_hunk(
        lc_path,
        eol_patch_fn,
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
        "            }",
        "            if (colgramObsSec > 0) {\n"
        "                int colgramNowSec = ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
        "                // COLGRAM_CG71_RECENTLY_FRESHNESS = 1\n"
        "                int colgramStatusExp = user.status != null ? user.status.expires : 0;\n"
        "                if (org.colgram.core.ColgramObservedPresenceStore.isObservedFreshForStatus(colgramStatusExp, colgramObsSec, colgramNowSec)) {\n"
        "                    LocaleInfo colgramLocInfo = getInstance().currentLocaleInfo;\n"
        '                    String colgramLang = colgramLocInfo != null && colgramLocInfo.pluralLangCode != null ? colgramLocInfo.pluralLangCode : (getInstance().currentLocale != null ? getInstance().currentLocale.getLanguage() : "ru");\n'
        '                    boolean colgramIsRu = colgramLang == null || colgramLang.startsWith("ru") || colgramLang.startsWith("uk") || colgramLang.startsWith("be");\n'
        "                    int colgramObsDiff = colgramNowSec - colgramObsSec;\n"
        "                    String colgramRawDate = (colgramNowSec > 0 && colgramObsDiff < org.colgram.core.ColgramObservedPresenceStore.RELATIVE_MINUTES_WINDOW_SEC)\n"
        "                            ? null : formatDateOnline(colgramObsSec, madeShorter);\n"
        "                    String colgramBaseOnline = org.colgram.core.ColgramObservedPresenceStore.formatRelativeMinutesOrDate(\n"
        "                            colgramObsSec, colgramNowSec, colgramRawDate, colgramIsRu);\n"
        "                    String colgramFormattedObs = org.colgram.core.ColgramObservedPresenceStore.formatObservedSuffix(\n"
        "                            colgramObsSec, colgramNowSec, colgramBaseOnline, colgramIsRu);\n"
        "                    if (colgramFormattedObs != null) {\n"
        "                        return colgramFormattedObs;\n"
        "                    }\n"
        "                }\n"
        "            }",
        "LocaleController.formatUserStatus guard stale observed timestamps against TL_userStatusRecently (CG71)",
        "// COLGRAM_CG71_RECENTLY_FRESHNESS = 1",
    )

    # =========================================================================
    # 1. MessagesController.java — VIP Presence routing, missing signals,
    #    60ms->60s timer bugfix, and foreground-only VIP monitor tick
    # =========================================================================

    # 1a. Route colgramRecordObservedFromReactions through ColgramPresenceMonitorEngine
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "            if (org.colgram.core.ColgramObservedPresenceStore.recordObservedActivityIfNewer(\n"
        "                    ApplicationLoader.applicationContext, uid, pr.date, nowSec)) {\n"
        "                changed = true;\n"
        "            }",
        "            // COLGRAM_CG71_REACTIONS_DISPATCH = 1\n"
        "            if (org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                    currentAccount, uid, pr.date, nowSec,\n"
        "                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_REACTION, 0)) {\n"
        "                changed = true;\n"
        "            }",
        "MessagesController.colgramRecordObservedFromReactions route via VIP engine (CG71)",
        "// COLGRAM_CG71_REACTIONS_DISPATCH = 1",
    )

    # 1b. Route colgramRecordObservedFromMessage sender through ColgramPresenceMonitorEngine
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    int ts = Math.max(message.date, message.edit_date);\n"
        "                    if (ts > 0 && org.colgram.core.ColgramObservedPresenceStore.recordObservedActivityIfNewer(\n"
        "                            ApplicationLoader.applicationContext, senderId, ts, nowSec)) {\n"
        "                        changed = true;\n"
        "                    }",
        "                    // COLGRAM_CG71_MESSAGE_DISPATCH = 1\n"
        "                    int ts = Math.max(message.date, message.edit_date);\n"
        "                    byte colgramMsgSrc = message.edit_date > message.date\n"
        "                            ? org.colgram.core.ColgramPresenceWatchlistStore.SRC_EDIT\n"
        "                            : org.colgram.core.ColgramPresenceWatchlistStore.SRC_MESSAGE;\n"
        "                    if (ts > 0 && org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                            currentAccount, senderId, ts, nowSec, colgramMsgSrc, 0)) {\n"
        "                        changed = true;\n"
        "                    }",
        "MessagesController.colgramRecordObservedFromMessage route via VIP engine (CG71)",
        "// COLGRAM_CG71_MESSAGE_DISPATCH = 1",
    )

    # 1c. Route onlinePrivacy expiry through ColgramPresenceMonitorEngine
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    if (uid != null && uid > 0L && colgramPrivSec != null && colgramPrivSec > 0) {\n"
        "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
        "                                ApplicationLoader.applicationContext, uid, colgramPrivSec, currentServerTime);\n"
        "                    }",
        "                    // COLGRAM_CG71_PRIVACY_EXPIRE_DISPATCH = 1\n"
        "                    if (uid != null && uid > 0L && colgramPrivSec != null && colgramPrivSec > 0) {\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                currentAccount, uid, colgramPrivSec, currentServerTime,\n"
        "                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_ONLINE, 0);\n"
        "                    }",
        "MessagesController.updateTimerProc onlinePrivacy expiry route via VIP engine (CG71)",
        "// COLGRAM_CG71_PRIVACY_EXPIRE_DISPATCH = 1",
    )

    # 1d. Fix 60ms-instead-of-60s bug in updateTimerProc (upstream bug fires UI checks every 1s!)
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "        if (Theme.selectedAutoNightType == Theme.AUTO_NIGHT_TYPE_SCHEDULED && Math.abs(currentTime - lastThemeCheckTime) >= 60) {\n"
        "            AndroidUtilities.runOnUIThread(themeCheckRunnable);\n"
        "            lastThemeCheckTime = currentTime;\n"
        "        }\n"
        "        if (getUserConfig().savedPasswordHash != null && Math.abs(currentTime - lastPasswordCheckTime) >= 60) {\n"
        "            AndroidUtilities.runOnUIThread(passwordCheckRunnable);\n"
        "            lastPasswordCheckTime = currentTime;\n"
        "        }",
        "        // COLGRAM_CG71_TIMER_60S_FIX = 1\n"
        "        if (Theme.selectedAutoNightType == Theme.AUTO_NIGHT_TYPE_SCHEDULED && Math.abs(currentTime - lastThemeCheckTime) >= 60_000L) {\n"
        "            AndroidUtilities.runOnUIThread(themeCheckRunnable);\n"
        "            lastThemeCheckTime = currentTime;\n"
        "        }\n"
        "        if (getUserConfig().savedPasswordHash != null && Math.abs(currentTime - lastPasswordCheckTime) >= 60_000L) {\n"
        "            AndroidUtilities.runOnUIThread(passwordCheckRunnable);\n"
        "            lastPasswordCheckTime = currentTime;\n"
        "        }",
        "MessagesController.updateTimerProc fix 60ms->60s theme & password checks (CG71)",
        "// COLGRAM_CG71_TIMER_60S_FIX = 1",
    )

    # 1e. Hook foreground-only VIP presence monitor tick into updateTimerProc()
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "        getLocationController().update();\n"
        "        checkPromoInfoInternal(false);\n"
        "        checkTosUpdate();\n"
        "    }",
        "        getLocationController().update();\n"
        "        checkPromoInfoInternal(false);\n"
        "        checkTosUpdate();\n"
        "        // COLGRAM_CG71_VIP_TIMER_TICK = 1\n"
        "        org.telegram.ui.ColgramPresenceMonitorEngine.onForegroundTimerTick(currentAccount);\n"
        "    }",
        "MessagesController.updateTimerProc hook foreground VIP monitor tick (CG71)",
        "// COLGRAM_CG71_VIP_TIMER_TICK = 1",
    )

    # 1f. loadFullUser: record active story dates via SRC_STORY
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                getMessagesStorage().updateUserInfo(userFull, false);\n"
        "                getStoriesController().updateStoriesFromFullPeer(dialogId, userFull.stories);",
        "                getMessagesStorage().updateUserInfo(userFull, false);\n"
        "                getStoriesController().updateStoriesFromFullPeer(dialogId, userFull.stories);\n"
        "                // COLGRAM_CG71_FULLUSER_STORIES = 1\n"
        "                if (!user.bot && !user.support && !user.self && user.id > 0 && userFull.stories != null && userFull.stories.stories != null) {\n"
        "                    int colgramFullNow = colgramSafeCurrentTimeSec();\n"
        "                    int colgramLatestStory = 0;\n"
        "                    for (int si = 0, sn = userFull.stories.stories.size(); si < sn; si++) {\n"
        "                        org.telegram.tgnet.tl.TL_stories.StoryItem st = userFull.stories.stories.get(si);\n"
        "                        if (st instanceof org.telegram.tgnet.tl.TL_stories.TL_storyItem && !st.out && st.date > colgramLatestStory) {\n"
        "                            colgramLatestStory = st.date;\n"
        "                        }\n"
        "                    }\n"
        "                    if (colgramLatestStory > 0) {\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                currentAccount, user.id, colgramLatestStory, colgramFullNow,\n"
        "                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_STORY, 0);\n"
        "                    }\n"
        "                }",
        "MessagesController.loadFullUser record latest story date (CG71)",
        "// COLGRAM_CG71_FULLUSER_STORIES = 1",
    )

    # 1g. TL_updates_channelDifferenceTooLong: seed observed presence from returned messages
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                            for (int a = 0; a < res.messages.size(); a++) {\n"
        "                                TLRPC.Message message = res.messages.get(a);\n"
        "                                message.dialog_id = -channelId;\n"
        "                                message.unread = !(message.action instanceof TLRPC.TL_messageActionChannelCreate || channelFinal != null && channelFinal.left || (message.out ? outboxValue : inboxValue) >= message.id);\n"
        "                            }",
        "                            // COLGRAM_CG71_CHDIFF_TOOLONG_OBS = 1\n"
        "                            colgramRecordObservedFromMessages(res.messages);\n"
        "                            for (int a = 0; a < res.messages.size(); a++) {\n"
        "                                TLRPC.Message message = res.messages.get(a);\n"
        "                                message.dialog_id = -channelId;\n"
        "                                message.unread = !(message.action instanceof TLRPC.TL_messageActionChannelCreate || channelFinal != null && channelFinal.left || (message.out ? outboxValue : inboxValue) >= message.id);\n"
        "                            }",
        "MessagesController.getChannelDifference tooLong record observed presence (CG71)",
        "// COLGRAM_CG71_CHDIFF_TOOLONG_OBS = 1",
    )

    # 1h. TL_updateNewMessage: route sender via VIP engine
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    if (colgramObsSenderId > 0L && colgramObsSenderId != getUserConfig().getClientUserId()) {\n"
        "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
        "                                ApplicationLoader.applicationContext, colgramObsSenderId, message.date,\n"
        "                                colgramSafeCurrentTimeSec());\n"
        "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                    }",
        "                    // COLGRAM_CG71_NEWMSG_DISPATCH = 1\n"
        "                    if (colgramObsSenderId > 0L && colgramObsSenderId != getUserConfig().getClientUserId()) {\n"
        "                        int colgramNewNow = colgramSafeCurrentTimeSec();\n"
        "                        int colgramNewObs = message.date > 0 ? message.date : (date > 0 ? date : colgramNewNow);\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                currentAccount, colgramObsSenderId, colgramNewObs, colgramNewNow,\n"
        "                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_MESSAGE, 0);\n"
        "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                    }",
        "MessagesController TL_updateNewMessage route via VIP engine (CG71)",
        "// COLGRAM_CG71_NEWMSG_DISPATCH = 1",
    )

    # 1i. TL_updateEditMessage: route editor via VIP engine
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                        if (colgramEditAuthorId > 0L && colgramEditObsSec > 0 && colgramEditAuthorId != clientUserId) {\n"
        "                            org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
        "                                    ApplicationLoader.applicationContext, colgramEditAuthorId, colgramEditObsSec,\n"
        "                                    colgramSafeCurrentTimeSec());\n"
        "                            interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                        }",
        "                        // COLGRAM_CG71_EDITMSG_DISPATCH = 1\n"
        "                        if (colgramEditAuthorId > 0L && colgramEditObsSec > 0 && colgramEditAuthorId != clientUserId) {\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, colgramEditAuthorId, colgramEditObsSec, colgramSafeCurrentTimeSec(),\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_EDIT, 0);\n"
        "                            interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                        }",
        "MessagesController TL_updateEditMessage route via VIP engine (CG71)",
        "// COLGRAM_CG71_EDITMSG_DISPATCH = 1",
    )

    # 1j. TL_updateReadHistoryOutbox: fix fromGetDifference && date==0 false-now bug + VIP dispatch
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    int colgramReadNow = getConnectionsManager().getCurrentTime();\n"
        "                    if (update.peer.user_id > 0 && update.peer.user_id != getUserConfig().getClientUserId()) {\n"
        "                        int colgramReadObsSec = date > 0 ? date : colgramReadNow;\n"
        "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
        "                                ApplicationLoader.applicationContext, update.peer.user_id, colgramReadObsSec, colgramReadNow);\n"
        "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                    }",
        "                    // COLGRAM_CG71_READ_OUTBOX_GUARD = 1\n"
        "                    int colgramReadNow = colgramSafeCurrentTimeSec();\n"
        "                    if (update.peer.user_id > 0 && update.peer.user_id != getUserConfig().getClientUserId()) {\n"
        "                        if (date > 0 || !fromGetDifference) {\n"
        "                            int colgramReadObsSec = date > 0 ? date : colgramReadNow;\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, update.peer.user_id, colgramReadObsSec, colgramReadNow,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_READ_OUTBOX, 0);\n"
        "                            interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                        }\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.maybeFetchVipOutboxReadDate(\n"
        "                                currentAccount, update.peer.user_id, update.max_id);\n"
        "                    }",
        "MessagesController TL_updateReadHistoryOutbox fix false-now & route via VIP engine (CG71)",
        "// COLGRAM_CG71_READ_OUTBOX_GUARD = 1",
    )

    # 1k. TL_sendMessageEmojiInteraction in DM
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    if (update.action instanceof TLRPC.TL_sendMessageEmojiInteraction) {\n"
        "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.onEmojiInteractionsReceived, update.user_id, update.action));\n"
        "                        continue;\n"
        "                    }",
        "                    if (update.action instanceof TLRPC.TL_sendMessageEmojiInteraction) {\n"
        "                        // COLGRAM_CG71_EMOJI_INTERACTION_OBS = 1\n"
        "                        if (update.user_id > 0 && update.user_id != clientUserId && (date > 0 || !fromGetDifference)) {\n"
        "                            int colgramIntNow = colgramSafeCurrentTimeSec();\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, update.user_id, date > 0 ? date : colgramIntNow, colgramIntNow,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_TYPING, 0);\n"
        "                            interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                        }\n"
        "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.onEmojiInteractionsReceived, update.user_id, update.action));\n"
        "                        continue;\n"
        "                    }",
        "MessagesController TL_sendMessageEmojiInteraction record observed activity (CG71)",
        "// COLGRAM_CG71_EMOJI_INTERACTION_OBS = 1",
    )

    # 1l. TL_updateUserTyping / Chat / Channel: route via VIP engine
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    if (userId > 0 && !(action instanceof TLRPC.TL_sendMessageCancelAction)) {\n"
        "                        int colgramTypNow = getConnectionsManager().getCurrentTime();\n"
        "                        int colgramTypSec = date > 0 ? date : colgramTypNow;\n"
        "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
        "                                ApplicationLoader.applicationContext, userId, colgramTypSec, colgramTypNow);\n"
        "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                    }",
        "                    // COLGRAM_CG71_TYPING_DISPATCH = 1\n"
        "                    if (userId > 0 && !(action instanceof TLRPC.TL_sendMessageCancelAction) && (date > 0 || !fromGetDifference)) {\n"
        "                        int colgramTypNow = colgramSafeCurrentTimeSec();\n"
        "                        int colgramTypSec = date > 0 ? date : colgramTypNow;\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                currentAccount, userId, colgramTypSec, colgramTypNow,\n"
        "                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_TYPING, 0);\n"
        "                        interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                    }",
        "MessagesController typing updates route via VIP engine (CG71)",
        "// COLGRAM_CG71_TYPING_DISPATCH = 1",
    )

    # 1m. TL_updateMessageReactions: DM fallback when recent_reactions is empty
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                if (colgramRecordObservedFromReactions(update.reactions)) {\n"
        "                    interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                }\n\n"
        "                getMessagesStorage().updateMessageReactions(dialogId, update.msg_id, update.reactions);",
        "                // COLGRAM_CG71_DM_REACTION_FALLBACK = 1\n"
        "                if (colgramRecordObservedFromReactions(update.reactions)) {\n"
        "                    interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                } else if (dialogId > 0L && dialogId != clientUserId\n"
        "                        && (date > 0 || !fromGetDifference)\n"
        "                        && update.reactions != null && update.reactions.results != null) {\n"
        "                    for (int ri = 0, rn = update.reactions.results.size(); ri < rn; ri++) {\n"
        "                        TLRPC.ReactionCount rc = update.reactions.results.get(ri);\n"
        "                        if (rc != null && rc.count > 0 && !rc.chosen) {\n"
        "                            int colgramRNow = colgramSafeCurrentTimeSec();\n"
        "                            if (org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, dialogId, date > 0 ? date : colgramRNow, colgramRNow,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_REACTION, 0)) {\n"
        "                                interfaceUpdateMask |= UPDATE_MASK_STATUS;\n"
        "                            }\n"
        "                            break;\n"
        "                        }\n"
        "                    }\n"
        "                }\n\n"
        "                getMessagesStorage().updateMessageReactions(dialogId, update.msg_id, update.reactions);",
        "MessagesController TL_updateMessageReactions DM fallback via VIP engine (CG71)",
        "// COLGRAM_CG71_DM_REACTION_FALLBACK = 1",
    )

    # 1n. TL_updateUserStatus: route exact online/offline transitions for VIP duration pairing
    _apply_hunk(
        mc_path,
        eol_patch_fn,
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
        "                        }",
        "                        // COLGRAM_CG71_USER_STATUS_DISPATCH = 1\n"
        "                        if (update.user_id > 0 && update.user_id != getUserConfig().getClientUserId()) {\n"
        "                            int colgramStatusNow = colgramSafeCurrentTimeSec();\n"
        "                            if (update.status != null && update.status.expires > 0) {\n"
        "                                boolean colgramIsOnline = update.status instanceof TLRPC.TL_userStatusOnline\n"
        "                                        || (colgramStatusNow > 0 && update.status.expires > colgramStatusNow);\n"
        "                                int colgramStatusObs = colgramStatusNow > 0 ? Math.min(update.status.expires, colgramStatusNow) : update.status.expires;\n"
        "                                byte colgramStatusSrc = colgramIsOnline\n"
        "                                        ? org.colgram.core.ColgramPresenceWatchlistStore.SRC_ONLINE\n"
        "                                        : org.colgram.core.ColgramPresenceWatchlistStore.SRC_OFFLINE;\n"
        "                                org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                        currentAccount, update.user_id, colgramStatusObs, colgramStatusNow, colgramStatusSrc, 0);\n"
        "                            } else if ((update.status == null || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(update.status.expires))\n"
        "                                    && (onlinePrivacy.containsKey(update.user_id)\n"
        "                                            || (currentUser != null && currentUser.status != null\n"
        "                                                    && (currentUser.status instanceof TLRPC.TL_userStatusOnline\n"
        "                                                            || (colgramStatusNow > 0 && currentUser.status.expires > colgramStatusNow - 300))))) {\n"
        "                                org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                        currentAccount, update.user_id, colgramStatusNow, colgramStatusNow,\n"
        "                                        org.colgram.core.ColgramPresenceWatchlistStore.SRC_OFFLINE, 0);\n"
        "                            }\n"
        "                        }",
        "MessagesController TL_updateUserStatus route online/offline transitions (CG71)",
        "// COLGRAM_CG71_USER_STATUS_DISPATCH = 1",
    )

    # 1o. Live profile mutations: EmojiStatus, UserName, UserPhoto, UserPhone (all inside updatesOnMainThread)
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    } else if (baseUpdate instanceof TL_update.TL_updateUserEmojiStatus) {\n"
        "                        TL_update.TL_updateUserEmojiStatus update = (TL_update.TL_updateUserEmojiStatus) baseUpdate;",
        "                    } else if (baseUpdate instanceof TL_update.TL_updateUserEmojiStatus) {\n"
        "                        TL_update.TL_updateUserEmojiStatus update = (TL_update.TL_updateUserEmojiStatus) baseUpdate;\n"
        "                        // COLGRAM_CG71_PROFILE_EMOJI_OBS = 1\n"
        "                        if (update.user_id > 0 && update.user_id != getUserConfig().getClientUserId() && (date > 0 || !fromGetDifference)) {\n"
        "                            int colgramPNow = colgramSafeCurrentTimeSec();\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, update.user_id, date > 0 ? date : colgramPNow, colgramPNow,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_PROFILE, 0);\n"
        "                        }",
        "MessagesController TL_updateUserEmojiStatus record profile activity (CG71)",
        "// COLGRAM_CG71_PROFILE_EMOJI_OBS = 1",
    )
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    } else if (baseUpdate instanceof TL_update.TL_updateUserName) {\n"
        "                        TL_update.TL_updateUserName update = (TL_update.TL_updateUserName) baseUpdate;",
        "                    } else if (baseUpdate instanceof TL_update.TL_updateUserName) {\n"
        "                        TL_update.TL_updateUserName update = (TL_update.TL_updateUserName) baseUpdate;\n"
        "                        // COLGRAM_CG71_PROFILE_NAME_OBS = 1\n"
        "                        if (update.user_id > 0 && update.user_id != getUserConfig().getClientUserId() && (date > 0 || !fromGetDifference)) {\n"
        "                            int colgramPNow = colgramSafeCurrentTimeSec();\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, update.user_id, date > 0 ? date : colgramPNow, colgramPNow,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_PROFILE, 0);\n"
        "                        }",
        "MessagesController TL_updateUserName record profile activity (CG71)",
        "// COLGRAM_CG71_PROFILE_NAME_OBS = 1",
    )
    if "updateUserPhoto" in open(mc_path, "r", encoding="utf-8", errors="ignore").read():
        _apply_hunk(
            mc_path,
            eol_patch_fn,
            "                    } else if (baseUpdate instanceof TL_update.TL_updateUserPhoto) {\n"
            "                        TL_update.TL_updateUserPhoto update = (TL_update.TL_updateUserPhoto) baseUpdate;",
            "                    } else if (baseUpdate instanceof TL_update.TL_updateUserPhoto) {\n"
            "                        TL_update.TL_updateUserPhoto update = (TL_update.TL_updateUserPhoto) baseUpdate;\n"
            "                        // COLGRAM_CG71_PROFILE_PHOTO_OBS = 1\n"
            "                        if (update.user_id > 0 && update.user_id != getUserConfig().getClientUserId() && (date > 0 || !fromGetDifference)) {\n"
            "                            int colgramPNow = colgramSafeCurrentTimeSec();\n"
            "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
            "                                    currentAccount, update.user_id, date > 0 ? date : colgramPNow, colgramPNow,\n"
            "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_PROFILE, 0);\n"
            "                        }",
            "MessagesController TL_updateUserPhoto record profile activity (CG71)",
            "// COLGRAM_CG71_PROFILE_PHOTO_OBS = 1",
        )
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    } else if (baseUpdate instanceof TL_update.TL_updateUserPhone) {\n"
        "                        TL_update.TL_updateUserPhone update = (TL_update.TL_updateUserPhone) baseUpdate;",
        "                    } else if (baseUpdate instanceof TL_update.TL_updateUserPhone) {\n"
        "                        TL_update.TL_updateUserPhone update = (TL_update.TL_updateUserPhone) baseUpdate;\n"
        "                        // COLGRAM_CG71_PROFILE_PHONE_OBS = 1\n"
        "                        if (update.user_id > 0 && update.user_id != getUserConfig().getClientUserId() && (date > 0 || !fromGetDifference)) {\n"
        "                            int colgramPNow = colgramSafeCurrentTimeSec();\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, update.user_id, date > 0 ? date : colgramPNow, colgramPNow,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_PROFILE, 0);\n"
        "                        }",
        "MessagesController TL_updateUserPhone record profile activity (CG71)",
        "// COLGRAM_CG71_PROFILE_PHONE_OBS = 1",
    )

    # 1p. TL_updateNewStoryReaction
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    } else if (baseUpdate instanceof TL_update.TL_updateNewStoryReaction) {\n"
        "                        TL_update.TL_updateNewStoryReaction update = (TL_update.TL_updateNewStoryReaction) baseUpdate;\n"
        "                        long dialogId = DialogObject.getPeerDialogId(update.peer);",
        "                    } else if (baseUpdate instanceof TL_update.TL_updateNewStoryReaction) {\n"
        "                        TL_update.TL_updateNewStoryReaction update = (TL_update.TL_updateNewStoryReaction) baseUpdate;\n"
        "                        long dialogId = DialogObject.getPeerDialogId(update.peer);\n"
        "                        // COLGRAM_CG71_STORY_REACTION_OBS = 1\n"
        "                        if (dialogId > 0L && dialogId != getUserConfig().getClientUserId() && (date > 0 || !fromGetDifference)) {\n"
        "                            int colgramSrNow = colgramSafeCurrentTimeSec();\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, dialogId, date > 0 ? date : colgramSrNow, colgramSrNow,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_REACTION, 0);\n"
        "                        }",
        "MessagesController TL_updateNewStoryReaction record activity (CG71)",
        "// COLGRAM_CG71_STORY_REACTION_OBS = 1",
    )

    # 1q. TL_updateGroupCallParticipants
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    } else if (baseUpdate instanceof TL_update.TL_updateGroupCallParticipants) {\n"
        "                        TL_update.TL_updateGroupCallParticipants update = (TL_update.TL_updateGroupCallParticipants) baseUpdate;\n"
        "                        ChatObject.Call call = groupCalls.get(update.call.id);",
        "                    } else if (baseUpdate instanceof TL_update.TL_updateGroupCallParticipants) {\n"
        "                        TL_update.TL_updateGroupCallParticipants update = (TL_update.TL_updateGroupCallParticipants) baseUpdate;\n"
        "                        // COLGRAM_CG71_GROUP_CALL_OBS = 1\n"
        "                        if (update.participants != null && !update.participants.isEmpty()) {\n"
        "                            long colgramGcSelf = getUserConfig().getClientUserId();\n"
        "                            int colgramGcNow = colgramSafeCurrentTimeSec();\n"
        "                            for (int gi = 0, gn = update.participants.size(); gi < gn; gi++) {\n"
        "                                TLRPC.GroupCallParticipant gcp = update.participants.get(gi);\n"
        "                                if (gcp != null && !gcp.self && !gcp.left && gcp.peer instanceof TLRPC.TL_peerUser) {\n"
        "                                    long gUid = gcp.peer.user_id;\n"
        "                                    int gTs = gcp.active_date > 0 ? gcp.active_date : gcp.date;\n"
        "                                    if (gUid > 0L && gUid != colgramGcSelf && gTs > 0) {\n"
        "                                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                                currentAccount, gUid, gTs, colgramGcNow,\n"
        "                                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_GROUP_CALL, 0);\n"
        "                                    }\n"
        "                                }\n"
        "                            }\n"
        "                        }\n"
        "                        ChatObject.Call call = groupCalls.get(update.call.id);",
        "MessagesController TL_updateGroupCallParticipants record activity (CG71)",
        "// COLGRAM_CG71_GROUP_CALL_OBS = 1",
    )

    # 1r. TL_updatePhoneCall
    _apply_hunk(
        mc_path,
        eol_patch_fn,
        "                    } else if (baseUpdate instanceof TL_update.TL_updatePhoneCall) {\n"
        "                        TL_update.TL_updatePhoneCall upd = (TL_update.TL_updatePhoneCall) baseUpdate;\n"
        "                        TL_phone.PhoneCall call = upd.phone_call;",
        "                    } else if (baseUpdate instanceof TL_update.TL_updatePhoneCall) {\n"
        "                        TL_update.TL_updatePhoneCall upd = (TL_update.TL_updatePhoneCall) baseUpdate;\n"
        "                        TL_phone.PhoneCall call = upd.phone_call;\n"
        "                        // COLGRAM_CG71_PHONE_CALL_OBS = 1\n"
        "                        if (call != null) {\n"
        "                            long colgramCallSelf = getUserConfig().getClientUserId();\n"
        "                            long colgramCallPeer = 0L;\n"
        "                            if (call instanceof TL_phone.phoneCallRequested && call.admin_id != colgramCallSelf) {\n"
        "                                colgramCallPeer = call.admin_id;\n"
        "                            } else if (call instanceof TL_phone.TL_phoneCallAccepted && call.participant_id != colgramCallSelf) {\n"
        "                                colgramCallPeer = call.participant_id;\n"
        "                            } else if (call instanceof TL_phone.TL_phoneCall) {\n"
        "                                colgramCallPeer = call.admin_id == colgramCallSelf ? call.participant_id : call.admin_id;\n"
        "                            }\n"
        "                            if (colgramCallPeer > 0L && colgramCallPeer != colgramCallSelf && (call.date > 0 || date > 0 || !fromGetDifference)) {\n"
        "                                int colgramCNow = colgramSafeCurrentTimeSec();\n"
        "                                int colgramCTs = call.date > 0 ? call.date : (date > 0 ? date : colgramCNow);\n"
        "                                org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                        currentAccount, colgramCallPeer, colgramCTs, colgramCNow,\n"
        "                                        org.colgram.core.ColgramPresenceWatchlistStore.SRC_CALL, 0);\n"
        "                            }\n"
        "                        }",
        "MessagesController TL_updatePhoneCall record peer activity (CG71)",
        "// COLGRAM_CG71_PHONE_CALL_OBS = 1",
    )

    # =========================================================================
    # 2. MessagesStorage.java — SRC_READ_CONTENT + SQLite history backfill
    # =========================================================================
    _apply_hunk(
        ms_path,
        eol_patch_fn,
        '                    cursor = database.queryFinalized(String.format(Locale.US, "SELECT uid, mid, ttl FROM messages_v2 WHERE mid IN (%s) AND is_channel = 0", TextUtils.join(",", mids)));\n'
        "                    while (cursor.next()) {\n"
        "                        long did = cursor.longValue(0);\n"
        "                        int mid = cursor.intValue(1);\n"
        "                        int ttl = cursor.intValue(2);",
        '                    // COLGRAM_CG71_READ_CONTENT_OBS = 1\n'
        '                    cursor = database.queryFinalized(String.format(Locale.US, "SELECT uid, mid, ttl, out FROM messages_v2 WHERE mid IN (%s) AND is_channel = 0", TextUtils.join(",", mids)));\n'
        "                    while (cursor.next()) {\n"
        "                        long did = cursor.longValue(0);\n"
        "                        int mid = cursor.intValue(1);\n"
        "                        int ttl = cursor.intValue(2);\n"
        "                        int colgramOut = cursor.intValue(3);\n"
        "                        if (did > 0L && colgramOut != 0 && did != getUserConfig().getClientUserId()) {\n"
        "                            int colgramRcNow = currentDate > 0 ? currentDate : org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
        "                            int colgramRcTs = readDate > 0 ? readDate : colgramRcNow;\n"
        "                            if (colgramRcTs > 0) {\n"
        "                                org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                        currentAccount, did, colgramRcTs, colgramRcNow,\n"
        "                                        org.colgram.core.ColgramPresenceWatchlistStore.SRC_READ_CONTENT, 0);\n"
        "                            }\n"
        "                        }",
        "MessagesStorage.markMessagesContentAsRead dispatch SRC_READ_CONTENT (CG71)",
        "// COLGRAM_CG71_READ_CONTENT_OBS = 1",
    )

    _apply_hunk(
        ms_path,
        eol_patch_fn,
        "    public int colgramLookupReplyIsSelfState(long dialogId, int msgId) {",
        "    // COLGRAM_CG71_SQLITE_BACKFILL = 1\n"
        "    public void colgramBackfillObservedPresenceTopDialogs(final Runnable onDone) {\n"
        "        if (storageQueue == null) {\n"
        "            if (onDone != null) AndroidUtilities.runOnUIThread(onDone);\n"
        "            return;\n"
        "        }\n"
        "        storageQueue.postRunnable(() -> {\n"
        "            if (database == null) {\n"
        "                if (onDone != null) AndroidUtilities.runOnUIThread(onDone);\n"
        "                return;\n"
        "            }\n"
        "            long selfId = getUserConfig().getClientUserId();\n"
        "            int nowSec = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
        "            ArrayList<Long> userIds = new ArrayList<>();\n"
        "            SQLiteCursor dc = null;\n"
        "            try {\n"
        '                dc = database.queryFinalized("SELECT did FROM dialogs WHERE did > 0 ORDER BY date DESC LIMIT 200");\n'
        "                while (dc.next()) {\n"
        "                    long did = dc.longValue(0);\n"
        "                    if (did > 0L && did != selfId && !UserObject.isService(did)) {\n"
        "                        userIds.add(did);\n"
        "                    }\n"
        "                }\n"
        "            } catch (Throwable ignored) {\n"
        "            } finally {\n"
        "                if (dc != null) dc.dispose();\n"
        "            }\n"
        "            boolean anyChanged = false;\n"
        "            for (int i = 0, n = userIds.size(); i < n; i++) {\n"
        "                long uid = userIds.get(i);\n"
        "                if (colgramBackfillObservedPresenceForUserSync(uid, nowSec)) {\n"
        "                    anyChanged = true;\n"
        "                }\n"
        "            }\n"
        "            if (anyChanged) {\n"
        "                AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(\n"
        "                        NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_STATUS));\n"
        "            }\n"
        "            if (onDone != null) AndroidUtilities.runOnUIThread(onDone);\n"
        "        });\n"
        "    }\n\n"
        "    public void colgramBackfillObservedPresenceForUser(final long userId) {\n"
        "        if (userId <= 0L || storageQueue == null) {\n"
        "            return;\n"
        "        }\n"
        "        storageQueue.postRunnable(() -> {\n"
        "            int nowSec = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
        "            if (colgramBackfillObservedPresenceForUserSync(userId, nowSec)) {\n"
        "                AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(\n"
        "                        NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_STATUS));\n"
        "            }\n"
        "        });\n"
        "    }\n\n"
        "    private boolean colgramBackfillObservedPresenceForUserSync(long userId, int nowSec) {\n"
        "        if (database == null || userId <= 0L || userId == getUserConfig().getClientUserId()) {\n"
        "            return false;\n"
        "        }\n"
        "        SQLiteCursor mc = null;\n"
        "        try {\n"
        "            mc = database.queryFinalized(String.format(Locale.US,\n"
        '                    "SELECT date FROM messages_v2 WHERE uid = %d AND out = 0 AND date > 0 ORDER BY date DESC LIMIT 1", userId));\n'
        "            if (mc.next()) {\n"
        "                int msgDate = mc.intValue(0);\n"
        "                if (msgDate > 0) {\n"
        "                    return org.colgram.core.ColgramObservedPresenceStore.recordObservedActivityWithSource(\n"
        "                            ApplicationLoader.applicationContext, userId, msgDate, nowSec,\n"
        "                            org.colgram.core.ColgramPresenceWatchlistStore.SRC_MESSAGE);\n"
        "                }\n"
        "            }\n"
        "        } catch (Throwable ignored) {\n"
        "        } finally {\n"
        "            if (mc != null) mc.dispose();\n"
        "        }\n"
        "        return false;\n"
        "    }\n\n"
        "    public int colgramLookupReplyIsSelfState(long dialogId, int msgId) {",
        "MessagesStorage add SQLite top-200 and on-demand observed presence backfill (CG71)",
        "// COLGRAM_CG71_SQLITE_BACKFILL = 1",
    )

    # =========================================================================
    # 3. StoriesController.java — processAllStoriesResponse (!fromCache only)
    # =========================================================================
    _apply_hunk(
        sc_path,
        eol_patch_fn,
        "                if (dialogId > 0) {\n"
        "                    TLRPC.User user = MessagesController.getInstance(currentAccount).getUser(dialogId);\n"
        "                    if (user == null) {\n"
        "                        continue;\n"
        "                    }",
        "                if (dialogId > 0) {\n"
        "                    TLRPC.User user = MessagesController.getInstance(currentAccount).getUser(dialogId);\n"
        "                    if (user == null) {\n"
        "                        continue;\n"
        "                    }\n"
        "                    // COLGRAM_CG71_ALL_STORIES_OBS = 1\n"
        "                    if (!fromCache && !user.bot && !user.support && !user.self) {\n"
        "                        int colgramLatestSt = 0;\n"
        "                        for (int sj = 0, ssz = userStories.stories.size(); sj < ssz; sj++) {\n"
        "                            TL_stories.StoryItem sItem = userStories.stories.get(sj);\n"
        "                            if (sItem instanceof TL_stories.TL_storyItem && !sItem.out && sItem.date > colgramLatestSt) {\n"
        "                                colgramLatestSt = sItem.date;\n"
        "                            }\n"
        "                        }\n"
        "                        if (colgramLatestSt > 0) {\n"
        "                            org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                    currentAccount, dialogId, colgramLatestSt, now,\n"
        "                                    org.colgram.core.ColgramPresenceWatchlistStore.SRC_STORY, 0);\n"
        "                        }\n"
        "                    }",
        "StoriesController.processAllStoriesResponse record non-cached story timestamps (CG71)",
        "// COLGRAM_CG71_ALL_STORIES_OBS = 1",
    )

    # =========================================================================
    # 4. ContactsController.java — reloadContactsStatuses exact expires > 0
    # =========================================================================
    _apply_hunk(
        cc_path,
        eol_patch_fn,
        "                            TLRPC.User user = getMessagesController().getUser(status.user_id);\n"
        "                            if (user != null) {\n"
        "                                user.status = status.status;\n"
        "                            }",
        "                            // COLGRAM_CG71_CONTACTS_STATUS_OBS = 1\n"
        "                            if (status.user_id > 0L && status.user_id != getUserConfig().getClientUserId()\n"
        "                                    && status.status != null && status.status.expires > 0) {\n"
        "                                int colgramCcNow = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);\n"
        "                                int colgramCcTs = colgramCcNow > 0 ? Math.min(status.status.expires, colgramCcNow) : status.status.expires;\n"
        "                                byte colgramCcSrc = (status.status instanceof TLRPC.TL_userStatusOnline\n"
        "                                        || (colgramCcNow > 0 && status.status.expires > colgramCcNow))\n"
        "                                        ? org.colgram.core.ColgramPresenceWatchlistStore.SRC_ONLINE\n"
        "                                        : org.colgram.core.ColgramPresenceWatchlistStore.SRC_OFFLINE;\n"
        "                                org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                        currentAccount, status.user_id, colgramCcTs, colgramCcNow, colgramCcSrc, 0);\n"
        "                            }\n"
        "                            TLRPC.User user = getMessagesController().getUser(status.user_id);\n"
        "                            if (user != null) {\n"
        "                                user.status = status.status;\n"
        "                            }",
        "ContactsController.reloadContactsStatuses dispatch exact status timestamps (CG71)",
        "// COLGRAM_CG71_CONTACTS_STATUS_OBS = 1",
    )

    # =========================================================================
    # 5. ProfileActivity.java — VIP Presence Monitor menu, row, lifecycle, tap
    # =========================================================================
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "    private final static int colgram_open_fake_chat = 199;",
        "    private final static int colgram_open_fake_chat = 199;\n"
        "    private final static int colgram_presence_monitor = 200; // COLGRAM_CG71_PA_MENU_ID = 1",
        "ProfileActivity add colgram_presence_monitor menu id (CG71)",
        "COLGRAM_CG71_PA_MENU_ID = 1",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "    private int colgramKeepDeletedMutedRow = -1;",
        "    private int colgramKeepDeletedMutedRow = -1;\n"
        "    private int colgramPresenceMonitorRow = -1; // COLGRAM_CG71_PA_ROW_FIELD = 1",
        "ProfileActivity add colgramPresenceMonitorRow field (CG71)",
        "COLGRAM_CG71_PA_ROW_FIELD = 1",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "        colgramKeepDeletedMutedRow = -1;",
        "        colgramKeepDeletedMutedRow = -1;\n"
        "        colgramPresenceMonitorRow = -1;",
        "ProfileActivity reset colgramPresenceMonitorRow (CG71)",
        "colgramPresenceMonitorRow = -1;\n",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "                    colgramMutePingsRow = rowCount++;\n"
        "                    colgramKeepDeletedMutedRow = rowCount++;",
        "                    colgramMutePingsRow = rowCount++;\n"
        "                    colgramKeepDeletedMutedRow = rowCount++;\n"
        "                    colgramPresenceMonitorRow = rowCount++;",
        "ProfileActivity assign colgramPresenceMonitorRow index (CG71)",
        "colgramPresenceMonitorRow = rowCount++;",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "                } else if (id == colgram_local_profile) {\n"
        "                    presentFragment(new ColgramLocalProfileActivity());",
        "                } else if (id == colgram_local_profile) {\n"
        "                    presentFragment(new ColgramLocalProfileActivity());\n"
        "                } else if (id == colgram_presence_monitor) {\n"
        "                    if (userId > 0L) {\n"
        "                        org.telegram.ui.ColgramPresenceMonitorSheet.show(ProfileActivity.this, currentAccount, userId);\n"
        "                    }",
        "ProfileActivity handle colgram_presence_monitor menu click (CG71)",
        "} else if (id == colgram_presence_monitor) {",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "                        } else {\n"
        "                            otherItem.addSubItem(block_contact, !userBlocked ? R.drawable.msg_block : R.drawable.msg_block, !userBlocked ? LocaleController.getString(R.string.BlockContact) : LocaleController.getString(R.string.Unblock));\n"
        "                        }\n"
        "                    }\n"
        "                } else {\n"
        "                    if (currentEncryptedChat == null) {\n"
        "                        createAutoDeleteItem(context);\n"
        "                    }\n"
        "                    if (!TextUtils.isEmpty(user.phone)) {\n"
        "                        otherItem.addSubItem(share_contact, R.drawable.msg_share, LocaleController.getString(R.string.ShareContact));\n"
        "                    }\n"
        "                    otherItem.addSubItem(block_contact, !userBlocked ? R.drawable.msg_block : R.drawable.msg_block, !userBlocked ? LocaleController.getString(R.string.BlockContact) : LocaleController.getString(R.string.Unblock));",
        "                        } else {\n"
        "                            otherItem.addSubItem(block_contact, !userBlocked ? R.drawable.msg_block : R.drawable.msg_block, !userBlocked ? LocaleController.getString(R.string.BlockContact) : LocaleController.getString(R.string.Unblock));\n"
        "                            if (!user.bot && !user.self && !UserObject.isDeleted(user) && !UserObject.isService(user.id)) {\n"
        "                                otherItem.addSubItem(colgram_presence_monitor, R.drawable.msg_online, \"Мониторинг онлайна\");\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                } else {\n"
        "                    if (currentEncryptedChat == null) {\n"
        "                        createAutoDeleteItem(context);\n"
        "                    }\n"
        "                    if (!TextUtils.isEmpty(user.phone)) {\n"
        "                        otherItem.addSubItem(share_contact, R.drawable.msg_share, LocaleController.getString(R.string.ShareContact));\n"
        "                    }\n"
        "                    otherItem.addSubItem(block_contact, !userBlocked ? R.drawable.msg_block : R.drawable.msg_block, !userBlocked ? LocaleController.getString(R.string.BlockContact) : LocaleController.getString(R.string.Unblock));\n"
        "                    if (!user.bot && !user.self && !UserObject.isDeleted(user) && !UserObject.isService(user.id)) {\n"
        "                        otherItem.addSubItem(colgram_presence_monitor, R.drawable.msg_online, \"Мониторинг онлайна\");\n"
        "                    }",
        "ProfileActivity add Monitoring menu item for contacts and non-contacts (CG71)",
        "otherItem.addSubItem(colgram_presence_monitor,",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "            } else if (position == colgramKeepDeletedMutedRow) {\n"
        "                boolean nextKeep = !org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(userId);",
        "            } else if (position == colgramPresenceMonitorRow) {\n"
        "                if (userId > 0L) {\n"
        "                    org.telegram.ui.ColgramPresenceMonitorSheet.show(ProfileActivity.this, currentAccount, userId);\n"
        "                }\n"
        "            } else if (position == colgramKeepDeletedMutedRow) {\n"
        "                boolean nextKeep = !org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(userId);",
        "ProfileActivity handle colgramPresenceMonitorRow click (CG71)",
        "} else if (position == colgramPresenceMonitorRow) {\n                if (userId > 0L)",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "                    } else if (position == colgramKeepDeletedMutedRow) {\n"
        "                        boolean keepDel = org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(userId);\n"
        '                        textCell.setTextAndValue("Сохранять удалённые (в муте)",\n'
        '                                keepDel ? "включено" : "выключено", true);',
        "                    } else if (position == colgramPresenceMonitorRow) {\n"
        "                        boolean colgramVip = org.colgram.core.ColgramPresenceWatchlistStore.isVip(userId);\n"
        '                        textCell.setTextAndValue("Мониторинг онлайна",\n'
        '                                colgramVip ? "включено" : "выключено", true);\n'
        "                    } else if (position == colgramKeepDeletedMutedRow) {\n"
        "                        boolean keepDel = org.colgram.core.ColgramConfig.isKeepDeletedForMutedDm(userId);\n"
        '                        textCell.setTextAndValue("Сохранять удалённые (в муте)",\n'
        '                                keepDel ? "включено" : "выключено", true);',
        "ProfileActivity bind colgramPresenceMonitorRow (CG71)",
        "boolean colgramVip = org.colgram.core.ColgramPresenceWatchlistStore.isVip(userId);",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "position == colgramMutePingsRow || position == colgramKeepDeletedMutedRow",
        "position == colgramMutePingsRow || position == colgramKeepDeletedMutedRow || position == colgramPresenceMonitorRow",
        "ProfileActivity view type for colgramPresenceMonitorRow (CG71)",
        "|| position == colgramPresenceMonitorRow",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "                if (onlineTextView != null && !mediaHeaderVisible) {\n"
        "                    int key = isOnline[0] && peerColor == null ? Theme.key_profile_status : Theme.key_actionBarDefaultSubtitle;\n"
        "                    onlineTextView.setTag(key);\n"
        "                    if (!isPulledDown) {\n"
        "                        onlineTextView.setTextColor(applyPeerColor(getThemedColor(key), true, isOnline[0]));\n"
        "                    }\n"
        "                }",
        "                if (onlineTextView != null && !mediaHeaderVisible) {\n"
        "                    int key = isOnline[0] && peerColor == null ? Theme.key_profile_status : Theme.key_actionBarDefaultSubtitle;\n"
        "                    onlineTextView.setTag(key);\n"
        "                    if (!isPulledDown) {\n"
        "                        onlineTextView.setTextColor(applyPeerColor(getThemedColor(key), true, isOnline[0]));\n"
        "                    }\n"
        "                    // COLGRAM_CG71_STATUS_TAP_SHEET = 1\n"
        "                    if (user != null && !user.bot && !user.self && !UserObject.isDeleted(user) && !UserObject.isService(user.id)) {\n"
        "                        onlineTextView.setOnClickListener(v -> org.telegram.ui.ColgramPresenceMonitorSheet.show(ProfileActivity.this, currentAccount, user.id));\n"
        "                    }\n"
        "                }",
        "ProfileActivity make onlineTextView open VIP presence sheet (CG71)",
        "// COLGRAM_CG71_STATUS_TAP_SHEET = 1",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "        super.onResume();\n"
        "        if (sharedMediaLayout != null) {\n"
        "            sharedMediaLayout.onResume();\n"
        "        }",
        "        super.onResume();\n"
        "        // COLGRAM_CG71_PA_FOCUS_RESUME = 1\n"
        "        if (userId > 0L && !myProfile) {\n"
        "            org.telegram.ui.ColgramPresenceMonitorEngine.setActiveVipFocus(userId);\n"
        "            org.telegram.ui.ColgramPresenceMonitorEngine.requestOnDemandUserBackfill(currentAccount, userId);\n"
        "        }\n"
        "        if (sharedMediaLayout != null) {\n"
        "            sharedMediaLayout.onResume();\n"
        "        }",
        "ProfileActivity.onResume set active VIP focus & on-demand backfill (CG71)",
        "// COLGRAM_CG71_PA_FOCUS_RESUME = 1",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "        super.onPause();\n"
        "        if (undoView != null) {",
        "        super.onPause();\n"
        "        // COLGRAM_CG71_PA_FOCUS_PAUSE = 1\n"
        "        if (userId > 0L && org.telegram.ui.ColgramPresenceMonitorEngine.getActiveVipFocus() == userId) {\n"
        "            org.telegram.ui.ColgramPresenceMonitorEngine.setActiveVipFocus(0L);\n"
        "        }\n"
        "        if (undoView != null) {",
        "ProfileActivity.onPause clear active VIP focus (CG71)",
        "// COLGRAM_CG71_PA_FOCUS_PAUSE = 1",
    )
    _apply_hunk(
        pa_path,
        eol_patch_fn,
        "        super.onFragmentDestroy();\n"
        "        if (sharedMediaLayout != null) {",
        "        super.onFragmentDestroy();\n"
        "        // COLGRAM_CG71_PA_FOCUS_DESTROY = 1\n"
        "        if (userId > 0L && org.telegram.ui.ColgramPresenceMonitorEngine.getActiveVipFocus() == userId) {\n"
        "            org.telegram.ui.ColgramPresenceMonitorEngine.setActiveVipFocus(0L);\n"
        "        }\n"
        "        if (sharedMediaLayout != null) {",
        "ProfileActivity.onFragmentDestroy clear active VIP focus (CG71)",
        "// COLGRAM_CG71_PA_FOCUS_DESTROY = 1",
    )

    # =========================================================================
    # 6. LaunchActivity.java — flush watchlist on pause, startup backfill once
    # =========================================================================
    _apply_hunk(
        la_path,
        eol_patch_fn,
        "        org.colgram.core.ColgramObservedPresenceStore.flushNow(ApplicationLoader.applicationContext);",
        "        org.colgram.core.ColgramObservedPresenceStore.flushNow(ApplicationLoader.applicationContext);\n"
        "        // COLGRAM_CG71_FLUSH_WATCHLIST = 1\n"
        "        org.colgram.core.ColgramPresenceWatchlistStore.flushNow(ApplicationLoader.applicationContext);",
        "LaunchActivity.onPause flush VIP presence watchlist (CG71)",
        "// COLGRAM_CG71_FLUSH_WATCHLIST = 1",
    )
    _apply_hunk(
        la_path,
        eol_patch_fn,
        "        showLanguageAlert(false);",
        "        // COLGRAM_CG71_STARTUP_BACKFILL = 1\n"
        "        org.telegram.ui.ColgramPresenceMonitorEngine.scheduleStartupBackfillOnce(currentAccount);\n"
        "        showLanguageAlert(false);",
        "LaunchActivity.onResume schedule one-time SQLite presence backfill (CG71)",
        "// COLGRAM_CG71_STARTUP_BACKFILL = 1",
    )

    # =========================================================================
    # 7. ConnectionsManager.java — 5s unplugged screen-off grace hold
    # =========================================================================
    _apply_hunk(
        cm_path,
        eol_patch_fn,
        "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
        "                org.telegram.messenger.AndroidUtilities.runOnUIThread(colgramGracePauseRunnable, 50_000L);",
        "                // COLGRAM_CG71_UNPLUGGED_SCREENOFF_GRACE = 1\n"
        "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
        "                android.content.Context colgramCmCtx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
        "                long colgramGraceMs = (colgramCmCtx != null\n"
        "                        && !org.colgram.core.ColgramPowerGuard.isScreenInteractive(colgramCmCtx)\n"
        "                        && !org.colgram.core.ColgramPowerGuard.isCharging(colgramCmCtx)) ? 20_000L : 50_000L;\n"
        "                org.telegram.messenger.AndroidUtilities.runOnUIThread(colgramGracePauseRunnable, colgramGraceMs);",
        "ConnectionsManager cut unplugged screen-off grace hold 50s -> 5s (CG71)",
        "// COLGRAM_CG71_UNPLUGGED_SCREENOFF_GRACE = 1",
    )

    # =========================================================================
    # 8. ChatActivity.java & DialogsActivity.java — 33ms fling pace (0ms idle snap)
    # =========================================================================
    _ca_blur_src = _read_norm(ca_path)[0] if os.path.isfile(ca_path) else ""
    if "if (!immediate && nowMs - colgramLastChatBlurMs < 16L) {" in _ca_blur_src:
        _apply_hunk(
            ca_path,
            eol_patch_fn,
            "        final long nowMs = android.os.SystemClock.uptimeMillis();\n"
            "        if (!immediate && nowMs - colgramLastChatBlurMs < 16L) {\n"
            "            return;\n"
            "        }",
            "        final long nowMs = android.os.SystemClock.uptimeMillis();\n"
            "        // COLGRAM_CG71_CHAT_BLUR_FLING_PACE = 1\n"
            "        // COLGRAM_CG81_CHAT_BLUR_COOL_LOCK = 1\n"
            "        final android.content.Context colgramBlurCtx = getContext();\n"
            "        if (!immediate && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "            return;\n"
            "        }\n"
            "        final long colgramBlurIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);\n"
            "        final boolean colgramChatFlinging = chatListView != null\n"
            "                && chatListView.getScrollState() == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING;\n"
            "        final long colgramEffectiveChatBlurMs = colgramChatFlinging ? Math.max(33L, colgramBlurIntervalMs) : colgramBlurIntervalMs;\n"
            "        if (!immediate && colgramEffectiveChatBlurMs > 16L && nowMs - colgramLastChatBlurMs < colgramEffectiveChatBlurMs) {\n"
            "            return;\n"
            "        }",
            "ChatActivity pace blur3 invalidations to >=33ms during fast fling with Cool-Lock guard (CG71/CG81)",
            "// COLGRAM_CG81_CHAT_BLUR_COOL_LOCK = 1",
        )
    elif "// COLGRAM_CG81_CHAT_BLUR_COOL_LOCK = 1" not in _ca_blur_src and "// COLGRAM_CG71_CHAT_BLUR_FLING_PACE = 1" in _ca_blur_src:
        _apply_hunk(
            ca_path,
            eol_patch_fn,
            "        // COLGRAM_CG71_CHAT_BLUR_FLING_PACE = 1\n"
            "        final android.content.Context colgramBlurCtx = getContext();\n"
            "        final long colgramBlurIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);",
            "        // COLGRAM_CG71_CHAT_BLUR_FLING_PACE = 1\n"
            "        // COLGRAM_CG81_CHAT_BLUR_COOL_LOCK = 1\n"
            "        final android.content.Context colgramBlurCtx = getContext();\n"
            "        if (!immediate && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "            return;\n"
            "        }\n"
            "        final long colgramBlurIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);",
            "ChatActivity add Cool-Lock guard to blur3 pacing (CG81)",
            "// COLGRAM_CG81_CHAT_BLUR_COOL_LOCK = 1",
        )
    else:
        _apply_hunk(
            ca_path,
            eol_patch_fn,
            "        final long colgramBlurIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);\n"
            "        if (!immediate && colgramBlurIntervalMs > 16L && nowMs - colgramLastChatBlurMs < colgramBlurIntervalMs) {\n"
            "            return;\n"
            "        }",
            "        // COLGRAM_CG71_CHAT_BLUR_FLING_PACE = 1\n"
            "        // COLGRAM_CG81_CHAT_BLUR_COOL_LOCK = 1\n"
            "        if (!immediate && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "            return;\n"
            "        }\n"
            "        final long colgramBlurIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);\n"
            "        final boolean colgramChatFlinging = chatListView != null\n"
            "                && chatListView.getScrollState() == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING;\n"
            "        final long colgramEffectiveChatBlurMs = colgramChatFlinging ? Math.max(33L, colgramBlurIntervalMs) : colgramBlurIntervalMs;\n"
            "        if (!immediate && colgramEffectiveChatBlurMs > 16L && nowMs - colgramLastChatBlurMs < colgramEffectiveChatBlurMs) {\n"
            "            return;\n"
            "        }",
            "ChatActivity pace blur3 invalidations to >=33ms during fast fling with Cool-Lock guard (CG71/CG81)",
            "// COLGRAM_CG81_CHAT_BLUR_COOL_LOCK = 1",
        )
    _da_blur_src = _read_norm(da_path)[0] if os.path.isfile(da_path) else ""
    if "colgramLastBlur3InvalidateMs" not in _da_blur_src and "private void invalidateBlurCaptures(int flags) {" in _da_blur_src:
        _apply_hunk(
            da_path,
            eol_patch_fn,
            "    private void invalidateBlurCaptures(int flags) {\n"
            "        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scrollableViewNoiseSuppressor == null) {\n"
            "            return;\n"
            "        }",
            "    private long colgramLastBlur3InvalidateMs;\n\n"
            "    private void invalidateBlurCaptures(int flags) {\n"
            "        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scrollableViewNoiseSuppressor == null) {\n"
            "            return;\n"
            "        }\n"
            "        // COLGRAM_CG71_DIALOGS_BLUR_FLING_PACE = 1\n"
            "        // COLGRAM_CG81_DIALOGS_BLUR_COOL_LOCK = 1\n"
            "        final boolean colgramImmediate = BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_POSITIONS)\n"
            "                || BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_THEMED)\n"
            "                || BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_LITE_MODE);\n"
            "        if (!colgramImmediate) {\n"
            "            final long colgramNowMs = android.os.SystemClock.uptimeMillis();\n"
            "            final android.content.Context colgramBlurCtx = getContext();\n"
            "            if (org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "                return;\n"
            "            }\n"
            "            long colgramMinIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);\n"
            "            boolean colgramDlgFlinging = false;\n"
            "            if (viewPages != null) {\n"
            "                for (ViewPage colgramVp : viewPages) {\n"
            "                    if (colgramVp != null && colgramVp.getVisibility() == View.VISIBLE && colgramVp.listView != null\n"
            "                            && colgramVp.listView.getScrollState() == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING) {\n"
            "                        colgramDlgFlinging = true;\n"
            "                        break;\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            if (colgramDlgFlinging && colgramMinIntervalMs < 33L) {\n"
            "                colgramMinIntervalMs = 33L;\n"
            "            }\n"
            "            if (colgramLastBlur3InvalidateMs > 0L\n"
            "                    && colgramNowMs >= colgramLastBlur3InvalidateMs\n"
            "                    && (colgramNowMs - colgramLastBlur3InvalidateMs) < colgramMinIntervalMs) {\n"
            "                return;\n"
            "            }\n"
            "            colgramLastBlur3InvalidateMs = colgramNowMs;\n"
            "        }",
            "DialogsActivity pace blur3 invalidations to >=33ms during fast fling with Cool-Lock guard (CG71/CG81)",
            "// COLGRAM_CG81_DIALOGS_BLUR_COOL_LOCK = 1",
        )
    elif "// COLGRAM_CG81_DIALOGS_BLUR_COOL_LOCK = 1" not in _da_blur_src and "// COLGRAM_CG71_DIALOGS_BLUR_FLING_PACE = 1" in _da_blur_src:
        _apply_hunk(
            da_path,
            eol_patch_fn,
            "        final boolean colgramImmediate = BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_POSITIONS)\n"
            "                || BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_THEMED)\n"
            "                || BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_LITE_MODE)\n"
            "                || BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_OTHER);\n"
            "        if (!colgramImmediate) {\n"
            "            final long colgramNowMs = android.os.SystemClock.uptimeMillis();\n"
            "            final android.content.Context colgramBlurCtx = getContext();\n"
            "            long colgramMinIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);",
            "        // COLGRAM_CG81_DIALOGS_BLUR_COOL_LOCK = 1\n"
            "        final boolean colgramImmediate = BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_POSITIONS)\n"
            "                || BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_THEMED)\n"
            "                || BitwiseUtils.hasFlag(flags, GlassEngine.FLAG_INVALIDATED_LITE_MODE);\n"
            "        if (!colgramImmediate) {\n"
            "            final long colgramNowMs = android.os.SystemClock.uptimeMillis();\n"
            "            final android.content.Context colgramBlurCtx = getContext();\n"
            "            if (org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "                return;\n"
            "            }\n"
            "            long colgramMinIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);",
            "DialogsActivity drop FLAG_INVALIDATED_OTHER from immediate and add Cool-Lock guard (CG81)",
            "// COLGRAM_CG81_DIALOGS_BLUR_COOL_LOCK = 1",
        )
    else:
        _apply_hunk(
            da_path,
            eol_patch_fn,
            "            final long colgramMinIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);\n"
            "            if (colgramLastBlur3InvalidateMs > 0L\n"
            "                    && colgramNowMs >= colgramLastBlur3InvalidateMs\n"
            "                    && (colgramNowMs - colgramLastBlur3InvalidateMs) < colgramMinIntervalMs) {\n"
            "                return;\n"
            "            }",
            "            // COLGRAM_CG71_DIALOGS_BLUR_FLING_PACE = 1\n"
            "            // COLGRAM_CG81_DIALOGS_BLUR_COOL_LOCK = 1\n"
            "            if (org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "                return;\n"
            "            }\n"
            "            long colgramMinIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);\n"
            "            boolean colgramDlgFlinging = false;\n"
            "            if (viewPages != null) {\n"
            "                for (ViewPage colgramVp : viewPages) {\n"
            "                    if (colgramVp != null && colgramVp.getVisibility() == View.VISIBLE && colgramVp.listView != null\n"
            "                            && colgramVp.listView.getScrollState() == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING) {\n"
            "                        colgramDlgFlinging = true;\n"
            "                        break;\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            if (colgramDlgFlinging && colgramMinIntervalMs < 33L) {\n"
            "                colgramMinIntervalMs = 33L;\n"
            "            }\n"
            "            if (colgramLastBlur3InvalidateMs > 0L\n"
            "                    && colgramNowMs >= colgramLastBlur3InvalidateMs\n"
            "                    && (colgramNowMs - colgramLastBlur3InvalidateMs) < colgramMinIntervalMs) {\n"
            "                return;\n"
            "            }",
            "DialogsActivity pace blur3 invalidations to >=33ms during fast fling with Cool-Lock guard (CG71/CG81)",
            "// COLGRAM_CG81_DIALOGS_BLUR_COOL_LOCK = 1",
        )
    _apply_hunk(
        da_path,
        eol_patch_fn,
        "                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {\n"
        "                        wasManualScroll = false;\n"
        "                        disableActionBarScrolling = false;",
        "                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {\n"
        "                        colgramLastBlur3InvalidateMs = 0L; // COLGRAM_CG81_DIALOGS_BLUR_IDLE_RESET = 1\n"
        "                        wasManualScroll = false;\n"
        "                        disableActionBarScrolling = false;",
        "DialogsActivity reset colgramLastBlur3InvalidateMs on SCROLL_STATE_IDLE (CG81)",
        "// COLGRAM_CG81_DIALOGS_BLUR_IDLE_RESET = 1",
    )

    # =========================================================================
    # 9. AnimatedFileDrawable.java — PAUSE_AFTER_TICKS = 3 (occlusion-safe)
    # =========================================================================
    _apply_hunk(
        afd_path,
        eol_patch_fn,
        "    private static final int PAUSE_AFTER_TICKS = 10;",
        "    private static final int PAUSE_AFTER_TICKS = 3; // COLGRAM_CG71_AFD_PAUSE_TICKS = 1",
        "AnimatedFileDrawable tighten PAUSE_AFTER_TICKS 10 -> 3 (CG71)",
        "COLGRAM_CG71_AFD_PAUSE_TICKS = 1",
    )

    # =========================================================================
    # 10. WallpaperParallaxEffect.java — SENSOR_DELAY_UI + 32ms batch + deadzone
    # =========================================================================
    _apply_hunk(
        wpe_path,
        eol_patch_fn,
        "\t\t\t\tsensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME);",
        "\t\t\t\t// COLGRAM_CG71_PARALLAX_SENSOR_ECO = 1\n"
        "\t\t\t\tif (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.KITKAT) {\n"
        "\t\t\t\t\tsensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI, 32_000);\n"
        "\t\t\t\t} else {\n"
        "\t\t\t\t\tsensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI);\n"
        "\t\t\t\t}",
        "WallpaperParallaxEffect switch to SENSOR_DELAY_UI + 32ms batching (CG71)",
        "// COLGRAM_CG71_PARALLAX_SENSOR_ECO = 1",
    )
    _apply_hunk(
        wpe_path,
        eol_patch_fn,
        "\tprivate int bufferOffset;\n",
        "\tprivate int bufferOffset;\n"
        "\tprivate float colgramLastPitch = Float.NaN;\n"
        "\tprivate float colgramLastRoll = Float.NaN;\n",
        "WallpaperParallaxEffect add deadzone state fields (CG71)",
        "colgramLastPitch",
    )
    _apply_hunk(
        wpe_path,
        eol_patch_fn,
        "\t\tif (roll > 1f) {\n"
        "\t\t\troll = 2f - roll;\n"
        "\t\t} else if (roll < -1f) {\n"
        "\t\t\troll = -2f - roll;\n"
        "\t\t}\n"
        "\t\tint offsetX = Math.round(pitch * AndroidUtilities.dpf2(16));",
        "\t\tif (roll > 1f) {\n"
        "\t\t\troll = 2f - roll;\n"
        "\t\t} else if (roll < -1f) {\n"
        "\t\t\troll = -2f - roll;\n"
        "\t\t}\n"
        "\t\t// COLGRAM_CG71_PARALLAX_DEADZONE = 1\n"
        "\t\tif (!Float.isNaN(colgramLastPitch) && Math.abs(pitch - colgramLastPitch) < 0.002f && Math.abs(roll - colgramLastRoll) < 0.002f) {\n"
        "\t\t\treturn;\n"
        "\t\t}\n"
        "\t\tcolgramLastPitch = pitch;\n"
        "\t\tcolgramLastRoll = roll;\n"
        "\t\tint offsetX = Math.round(pitch * AndroidUtilities.dpf2(16));",
        "WallpaperParallaxEffect add 0.002f pitch/roll deadzone (CG71)",
        "// COLGRAM_CG71_PARALLAX_DEADZONE = 1",
    )

# -*- coding: utf-8 -*-
"""CG34 Messaging, Channel Anti-Delete, Ghost Read/Mentions & Ad-Blocker Patches.

Modular patch script exporting `apply(repo_path, eol_patch_fn=None)`:
1. Channel Anti-Delete & Per-Dialog Allow-Delete Toggle:
   - MessagesStorage.markMessagesAsDeleted(long channelId, int mid, ...): normalize
     sign (`did = channelId < 0 ? channelId : -channelId`), gate on
     `shouldPreserveDeletedForDialog(did, muted)`, and pass `currentAccount`.
   - MessagesStorage.overwriteChannel(): when anti-delete preserves `did`, diff cached
     `messages_v2` mids >= minReturnedMid missing from `difference.messages`, mark them
     deleted via `hookShouldPreventDeleteBatch(currentAccount, ...)`, and protect
     preserved rows in `DELETE FROM messages_v2/messages_topics/media_v4/media_topics`.
   - MessagesStorage.putMessages(TLRPC.messages_Messages, ...): reconcile cached channel
     messages strictly inside returned server `[minId..maxId]` (`load_type >= 0`, `mode == 0`,
     `threadMessageId == 0`) that vanished on the server so old deleted channel posts are
     marked & badged live.
   - Pass `currentAccount` to `hookShouldPreventDeleteBatch` / `isMessageMarkedDeleted` /
     `getPreservedDeletedMessageIds` across `MessagesStorage.java` & `ChatMessageCell.java`,
     and honor `shouldPreserveDeletedForDialog(...)` in `MessagesController.java` (`deletedMessagesFinal`
     & `clearHistoryMessagesFinal`) and `MessagesStorage.java`.
   - ChatActivity.java 3-dot `headerItem`: add per-dialog `"Не сохранять удалённые (этот чат)"`
     / `"Удаление постов в чате: Вкл/Выкл"` toggle working for DMs, groups, AND channels.
2. Ghost Mode Read / Unread / Mention Badge Persistence:
   - Guard negative temporary `local_id` (`last_mid` / `top_message`) in
     `MessagesStorage.processPendingRead`, `loadDialogsByIds`, `getDialogsInternal`,
     `updateDialogsWithDeletedMessagesInternal`, and `MessagesController.processDialogsUpdate`.
   - Clamp `stillUnread` in `MessagesStorage.markMessagesAsReadInternal` against
     `ColgramLocalReadStore` when Ghost Read is ON.
   - Persist `markMentionMessageAsRead` & `markMentionsAsRead` into `ColgramLocalReadStore`.
   - Clamp `unread_mentions_count` in `MessagesStorage.putDialogsInternal`,
     `MessagesController.colgramClampDialogLocalRead`, `MessagesController.processDialogsUpdate`,
     and `ChatActivity.clearHistory(true, differenceTooLong)`.
   - Skip locally-read mentions in `ChatActivity.loadLastUnreadMention` so server responses
     never re-mark read mentions as unread.
   - Flush pending `TL_messages_readMentions` / `TL_*_readMessageContents` inside
     `MessagesController.colgramFlushPendingLocalReadsIfGhostOff` when Ghost Read turns OFF.
3. Complete Ad-Blocker Fixes:
   - ApplicationLoader.java: initialize `ColgramPremiumConfig.init(...)` immediately next to
     `ColgramConfig.init(...)` to eliminate cold-start preference races.
   - VideoAds.java: guard `init()`, `schedule()`, `show()` on `isBlockSponsoredAdsEnabled()`
     and expose `colgramClearCache()`.
   - MessagesController.java: clear persisted `proxy_dialog`/`promoDialogId` on boot when
     ad-blocking is active, return `true` from `isSponsoredDisabled()` when ad-block is ON,
     and expose `colgramPurgeSponsoredAds()`.
   - ChatActivity.java: fix `hideAds()` / bot-ad hide ordering (remove cached ad BEFORE
     enabling flag + sync `ColgramPremiumConfig` for Premium users too) and strip live
     sponsored bubbles / `botSponsoredMessage` on `didLoadSponsoredMessages` when blocked.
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
    eol_patch_fn=None,
    marker: str = "",
) -> bool:
    """Apply an EOL-preserving, 2-pass idempotent replacement matching any known anchor variant."""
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
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, anchors[-1].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg34_msg_adblock_patches: anchor missing for {label} in {path}")


def _patch_application_loader(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "ApplicationLoader.java"
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            (
                "        try {\n"
                "            org.colgram.core.ColgramConfig.init(applicationContext != null ? applicationContext : this);\n"
                "        } catch (Throwable ignored) {}"
            ),
        ],
        (
            "        try {\n"
            "            final Context colgramInitCtx = applicationContext != null ? applicationContext : this;\n"
            "            org.colgram.core.ColgramConfig.init(colgramInitCtx);\n"
            "            // colgram-cg34-early-premium-init\n"
            "            org.colgram.core.ColgramPremiumConfig.init(colgramInitCtx);\n"
            "            org.colgram.core.ColgramLocalReadStore.init(colgramInitCtx);\n"
            "        } catch (Throwable ignored) {}"
        ),
        "ApplicationLoader init ColgramPremiumConfig & ColgramLocalReadStore alongside ColgramConfig (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-early-premium-init",
    )


def _patch_video_ads(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "video", "VideoAds.java"
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            (
                "    public static void dropCache() {\n"
                "        cached.evictAll();\n"
                "    }"
            ),
        ],
        (
            "    public static void dropCache() {\n"
            "        cached.evictAll();\n"
            "    }\n\n"
            "    // colgram-cg34-videoads-clear-cache\n"
            "    public static void colgramClearCache() {\n"
            "        dropCache();\n"
            "    }"
        ),
        "VideoAds expose colgramClearCache() (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-videoads-clear-cache",
    )

    _patch_eol_variants(
        path,
        [
            (
                "    private void init(BulletinFactory bulletinFactory) {\n"
                "        this.bulletinFactory = bulletinFactory;\n"
                "        this.lastTime = System.currentTimeMillis();\n"
                "        this.first = true;\n"
                "        if (cache.loaded) {"
            ),
        ],
        (
            "    private void init(BulletinFactory bulletinFactory) {\n"
            "        this.bulletinFactory = bulletinFactory;\n"
            "        this.lastTime = System.currentTimeMillis();\n"
            "        this.first = true;\n"
            "        // colgram-cg34-videoads-init-guard\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "            ads.clear();\n"
            "            loaded = true;\n"
            "            return;\n"
            "        }\n"
            "        if (cache.loaded) {"
        ),
        "VideoAds.init guard cached ads when ad blocker is enabled (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-videoads-init-guard",
    )

    _patch_eol_variants(
        path,
        [
            (
                "    private void schedule() {\n"
                "        AndroidUtilities.cancelRunOnUIThread(showRunnable);\n"
                "        if (!loaded || ads.isEmpty()) return;"
            ),
        ],
        (
            "    private void schedule() {\n"
            "        AndroidUtilities.cancelRunOnUIThread(showRunnable);\n"
            "        // colgram-cg34-videoads-schedule-guard\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "            ads.clear();\n"
            "            return;\n"
            "        }\n"
            "        if (!loaded || ads.isEmpty()) return;"
        ),
        "VideoAds.schedule guard when ad blocker is enabled (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-videoads-schedule-guard",
    )

    _patch_eol_variants(
        path,
        [
            (
                "    private void show() {\n"
                "        if (ads.isEmpty()) return;"
            ),
        ],
        (
            "    private void show() {\n"
            "        // colgram-cg34-videoads-show-guard\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "            ads.clear();\n"
            "            return;\n"
            "        }\n"
            "        if (ads.isEmpty()) return;"
        ),
        "VideoAds.show guard when ad blocker is enabled (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-videoads-show-guard",
    )


def _patch_messages_controller(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    if not os.path.isfile(path):
        return

    # 1. Flush pending mention reads alongside readHistory when Ghost Read turns OFF
    _patch_eol_variants(
        path,
        [
            (
                "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "        // colgram-cg34-flush-mentions-check\n"
            "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)\n"
            "                && !org.colgram.core.ColgramLocalReadStore.hasPendingMentionReads(ApplicationLoader.applicationContext, currentAccount)) {\n"
            "            return;\n"
            "        }"
        ),
        "MessagesController.colgramFlushPendingLocalReadsIfGhostOff check pending mention reads (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-flush-mentions-check",
    )

    _patch_eol_variants(
        path,
        [
            (
                "                });\n"
                "            }\n"
                "        });\n"
                "    }\n"
                "\n"
                "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {"
            ),
        ],
        (
            "                });\n"
            "            }\n"
            "            // colgram-cg34-flush-pending-mentions\n"
            "            java.util.Map<Long, Integer> pendingMentions = org.colgram.core.ColgramLocalReadStore.getPendingMentionFlushDialogs(ApplicationLoader.applicationContext, currentAccount);\n"
            "            for (java.util.Map.Entry<Long, Integer> me : pendingMentions.entrySet()) {\n"
            "                final long mdid = me.getKey();\n"
            "                final int mwm = me.getValue() != null ? me.getValue() : 0;\n"
            "                if (mdid == 0L || DialogObject.isEncryptedDialog(mdid)) {\n"
            "                    continue;\n"
            "                }\n"
            "                TLRPC.InputPeer mPeer = getInputPeer(mdid);\n"
            "                if (mPeer == null || mPeer instanceof TLRPC.TL_inputPeerEmpty) {\n"
            "                    continue;\n"
            "                }\n"
            "                if (mwm > 0) {\n"
            "                    TLRPC.TL_messages_readMentions mReq = new TLRPC.TL_messages_readMentions();\n"
            "                    mReq.peer = mPeer;\n"
            "                    getConnectionsManager().sendRequest(mReq, (mResp, mErr) -> {\n"
            "                        if (mErr == null) {\n"
            "                            if (mResp instanceof TLRPC.TL_messages_affectedHistory && ((TLRPC.TL_messages_affectedHistory) mResp).pts > 0) {\n"
            "                                final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) mResp;\n"
            "                                Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
            "                            }\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                        }\n"
            "                    });\n"
            "                } else {\n"
            "                    java.util.List<Integer> mids = org.colgram.core.ColgramLocalReadStore.getLocallyReadMentionIds(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                    if (mids.isEmpty()) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    TLObject mReq;\n"
            "                    if (mPeer instanceof TLRPC.TL_inputPeerChannel) {\n"
            "                        TLRPC.TL_channels_readMessageContents chReq = new TLRPC.TL_channels_readMessageContents();\n"
            "                        chReq.channel = getInputChannel(-mdid);\n"
            "                        if (chReq.channel == null) continue;\n"
            "                        chReq.id.addAll(mids);\n"
            "                        mReq = chReq;\n"
            "                    } else {\n"
            "                        TLRPC.TL_messages_readMessageContents msgReq = new TLRPC.TL_messages_readMessageContents();\n"
            "                        msgReq.id.addAll(mids);\n"
            "                        mReq = msgReq;\n"
            "                    }\n"
            "                    getConnectionsManager().sendRequest(mReq, (mResp, mErr) -> {\n"
            "                        if (mErr == null) {\n"
            "                            if (mResp instanceof TLRPC.TL_messages_affectedMessages && ((TLRPC.TL_messages_affectedMessages) mResp).pts > 0) {\n"
            "                                final TLRPC.TL_messages_affectedMessages am = (TLRPC.TL_messages_affectedMessages) mResp;\n"
            "                                Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, am.pts, -1, am.pts_count));\n"
            "                            }\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                        }\n"
            "                    });\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "    }\n"
            "\n"
            "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {"
        ),
        "MessagesController.colgramFlushPendingLocalReadsIfGhostOff flush pending mention reads (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-flush-pending-mentions",
    )

    # 2. Clamp unread_mentions_count inside colgramClampDialogLocalRead(TLRPC.Dialog d)
    _patch_eol_variants(
        path,
        [
            (
                "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
                "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
                "            return;\n"
                "        }\n"
                "        int localMax = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
                "        if (localMax <= 0) {\n"
                "            return;\n"
                "        }\n"
                "        if (d.read_inbox_max_id >= localMax) {\n"
                "            org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, d.read_inbox_max_id);\n"
                "            return;\n"
                "        }\n"
                "        if (!org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
                "            colgramFlushPendingLocalReadsIfGhostOff();\n"
                "            return;\n"
                "        }\n"
                "        d.read_inbox_max_id = localMax;\n"
                "        if (d.top_message <= localMax) {\n"
                "            d.unread_count = 0;\n"
                "        } else {\n"
                "            d.unread_count = Math.min(d.unread_count, Math.max(0, d.top_message - localMax));\n"
                "        }\n"
                "    }"
            ),
            (
                "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
                "        if (d == null || DialogObject.isEncryptedDialog(d.id)) {\n"
                "            return;\n"
                "        }\n"
                "        int localMax = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
                "        if (localMax <= 0) {\n"
                "            return;\n"
                "        }\n"
                "        if (d.read_inbox_max_id >= localMax) {\n"
                "            org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, d.read_inbox_max_id);\n"
                "            return;\n"
                "        }\n"
                "        if (!org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
                "            colgramFlushPendingLocalReadsIfGhostOff();\n"
                "            return;\n"
                "        }\n"
                "        d.read_inbox_max_id = localMax;\n"
                "        if (d.top_message <= localMax) {\n"
                "            d.unread_count = 0;\n"
                "        } else {\n"
                "            d.unread_count = Math.min(d.unread_count, Math.max(0, d.top_message - localMax));\n"
                "        }\n"
                "    }"
            ),
        ],
        (
            "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
            "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
            "            return;\n"
            "        }\n"
            "        // colgram-cg34-clamp-dialog-mentions\n"
            "        boolean colgramGhostOn = org.colgram.core.ColgramConfig.isGhostReadEnabled();\n"
            "        int localMax = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
            "        if (localMax > 0) {\n"
            "            if (d.read_inbox_max_id >= localMax) {\n"
            "                org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, d.read_inbox_max_id);\n"
            "            } else if (!colgramGhostOn) {\n"
            "                colgramFlushPendingLocalReadsIfGhostOff();\n"
            "            } else {\n"
            "                d.read_inbox_max_id = localMax;\n"
            "                if (d.top_message > 0 && d.top_message <= localMax) {\n"
            "                    d.unread_count = 0;\n"
            "                } else if (d.top_message > 0) {\n"
            "                    d.unread_count = Math.min(d.unread_count, Math.max(0, d.top_message - localMax));\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        if (d.unread_mentions_count <= 0) {\n"
            "            org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, 0);\n"
            "        } else if (org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, d.id)) {\n"
            "            if (!colgramGhostOn) {\n"
            "                colgramFlushPendingLocalReadsIfGhostOff();\n"
            "            } else {\n"
            "                d.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                        ApplicationLoader.applicationContext, currentAccount, d.id,\n"
            "                        d.unread_mentions_count, d.top_message, -1, true);\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "MessagesController.colgramClampDialogLocalRead clamp unread_mentions_count & guard negative top_message (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-clamp-dialog-mentions",
    )

    # CG68: Ensure already-patched trees also carry the archive-folder guard inside colgramClampDialogLocalRead.
    _patch_eol_variants(
        path,
        [
            (
                "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
                "        if (d == null || DialogObject.isEncryptedDialog(d.id)) {"
            ),
        ],
        (
            "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
            "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {"
        ),
        "MessagesController.colgramClampDialogLocalRead add folder-dialog guard (CG68)",
        eol_patch_fn=eol_patch_fn,
        marker=(
            "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
            "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {"
        ),
    )

    # 3. Clear persisted proxy_dialog / promoDialogId on startup when Ad Blocker is enabled
    _patch_eol_variants(
        path,
        [
            (
                "        promoDialogId = mainPreferences.getLong(\"proxy_dialog\", 0);\n"
                "        nextPromoInfoCheckTime = mainPreferences.getInt(\"nextPromoInfoCheckTime\", 0);\n"
                "        promoDialogType = mainPreferences.getInt(\"promo_dialog_type\", 0);\n"
                "        promoPsaMessage = mainPreferences.getString(\"promo_psa_message\", null);\n"
                "        promoPsaType = mainPreferences.getString(\"promo_psa_type\", null);\n"
                "        proxyDialogAddress = mainPreferences.getString(\"proxyDialogAddress\", null);"
            ),
        ],
        (
            "        // colgram-cg34-clear-promo-dialog-on-boot\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "            if (mainPreferences.getLong(\"proxy_dialog\", 0) != 0) {\n"
            "                mainPreferences.edit().remove(\"proxy_dialog\").remove(\"proxyDialogAddress\").remove(\"promo_dialog_type\").remove(\"promo_psa_message\").remove(\"promo_psa_type\").apply();\n"
            "            }\n"
            "            promoDialogId = 0;\n"
            "            nextPromoInfoCheckTime = 0;\n"
            "            promoDialogType = 0;\n"
            "            promoPsaMessage = null;\n"
            "            promoPsaType = null;\n"
            "            proxyDialogAddress = null;\n"
            "        } else {\n"
            "            promoDialogId = mainPreferences.getLong(\"proxy_dialog\", 0);\n"
            "            nextPromoInfoCheckTime = mainPreferences.getInt(\"nextPromoInfoCheckTime\", 0);\n"
            "            promoDialogType = mainPreferences.getInt(\"promo_dialog_type\", 0);\n"
            "            promoPsaMessage = mainPreferences.getString(\"promo_psa_message\", null);\n"
            "            promoPsaType = mainPreferences.getString(\"promo_psa_type\", null);\n"
            "            proxyDialogAddress = mainPreferences.getString(\"proxyDialogAddress\", null);\n"
            "        }"
        ),
        "MessagesController purge persisted proxy_dialog / promoDialogId when ad-block enabled (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-clear-promo-dialog-on-boot",
    )

    # 4. processDialogsUpdate: clamp local read & mentions, and never zero read_inbox_max_id on negative local_id
    _patch_eol_variants(
        path,
        [
            (
                "                new_dialogs_dict.put(d.id, d);\n"
                "                dialogsToUpdate.put(d.id, d.unread_count);\n"
                "\n"
                "                Integer value = dialogs_read_inbox_max.get(d.id);\n"
                "                if (value == null) {\n"
                "                    value = 0;\n"
                "                }\n"
                "                if (d.read_inbox_max_id > d.top_message) {\n"
                "                    d.read_inbox_max_id = d.top_message;\n"
                "                }\n"
                "                if (value > d.top_message) {\n"
                "                    value = d.top_message;\n"
                "                }"
            ),
        ],
        (
            "                // colgram-cg34-process-dialogs-update-clamp\n"
            "                colgramClampDialogLocalRead(d);\n"
            "                new_dialogs_dict.put(d.id, d);\n"
            "                dialogsToUpdate.put(d.id, d.unread_count);\n"
            "\n"
            "                Integer value = dialogs_read_inbox_max.get(d.id);\n"
            "                if (value == null) {\n"
            "                    value = 0;\n"
            "                }\n"
            "                if (d.top_message > 0 && d.read_inbox_max_id > d.top_message) {\n"
            "                    d.read_inbox_max_id = d.top_message;\n"
            "                }\n"
            "                if (d.top_message > 0 && value > d.top_message) {\n"
            "                    value = d.top_message;\n"
            "                }"
        ),
        "MessagesController.processDialogsUpdate clamp local read/mentions & guard negative top_message (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-process-dialogs-update-clamp",
    )

    # 5. Persist locally-read mentions in markMentionMessageAsRead & markMentionsAsRead under Ghost Read
    _patch_eol_variants(
        path,
        [
            (
                "    public void markMentionMessageAsRead(int mid, long channelId, long did) {\n"
                "        getMessagesStorage().markMentionMessageAsRead(-channelId, mid, did);\n"
                "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(did)) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "    public void markMentionMessageAsRead(int mid, long channelId, long did) {\n"
            "        getMessagesStorage().markMentionMessageAsRead(-channelId, mid, did);\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(did)) {\n"
            "            // colgram-cg34-persist-single-mention-read\n"
            "            org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(ApplicationLoader.applicationContext, currentAccount, did, mid);\n"
            "            return;\n"
            "        }"
        ),
        "MessagesController.markMentionMessageAsRead persist local mention read under Ghost Mode (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-persist-single-mention-read",
    )

    _patch_eol_variants(
        path,
        [
            (
                "    public void markMentionsAsRead(long dialogId, long topicId) {\n"
                "        if (DialogObject.isEncryptedDialog(dialogId) || dialogId == getUserConfig().getClientUserId()) {\n"
                "            return;\n"
                "        }\n"
                "        getMessagesStorage().resetMentionsCount(dialogId, topicId, 0);\n"
                "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "    public void markMentionsAsRead(long dialogId, long topicId) {\n"
            "        if (DialogObject.isEncryptedDialog(dialogId) || dialogId == getUserConfig().getClientUserId()) {\n"
            "            return;\n"
            "        }\n"
            "        getMessagesStorage().resetMentionsCount(dialogId, topicId, 0);\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
            "            // colgram-cg34-persist-all-mentions-read\n"
            "            if (topicId == 0) {\n"
            "                TLRPC.Dialog md = dialogs_dict.get(dialogId);\n"
            "                int upTo = (md != null && md.top_message > 0) ? md.top_message : Integer.MAX_VALUE;\n"
            "                org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, upTo);\n"
            "            }\n"
            "            return;\n"
            "        }"
        ),
        "MessagesController.markMentionsAsRead persist all-mentions watermark under Ghost Mode (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-persist-all-mentions-read",
    )

    # 6. Respect per-dialog allow-delete toggle in deletedMessagesFinal & clearHistoryMessagesFinal
    _patch_eol_variants(
        path,
        [
            (
                "                    getNotificationCenter().postNotificationName(NotificationCenter.messagesDeleted, arrayList, -dialogId, false);\n"
                "                    if (!org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {"
            ),
        ],
        (
            "                    getNotificationCenter().postNotificationName(NotificationCenter.messagesDeleted, arrayList, -dialogId, false);\n"
            "                    // colgram-cg34-per-dialog-delete-ui-gate\n"
            "                    if (dialogId == 0 ? !org.colgram.core.ColgramConfig.isAntiDeleteEnabled()\n"
            "                            : !org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(dialogId, isDialogMuted(dialogId, 0))) {"
        ),
        "MessagesController.processUpdateArray gate deletedMessagesFinal on per-dialog shouldPreserveDeletedForDialog (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-per-dialog-delete-ui-gate",
    )

    _patch_eol_variants(
        path,
        [
            (
                "            if (clearHistoryMessagesFinal != null) {\n"
                "                if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
                "                    // colgram-cg28-no-channel-deleted-marker: keep preserved messages without marking active channels as deleted dialogs\n"
                "                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
                "                } else {\n"
                "                    for (int a = 0, size = clearHistoryMessagesFinal.size(); a < size; a++) {\n"
                "                        long key = clearHistoryMessagesFinal.keyAt(a);\n"
                "                        int id = clearHistoryMessagesFinal.valueAt(a);\n"
                "                        long did = -key;\n"
                "                        getNotificationCenter().postNotificationName(NotificationCenter.historyCleared, did, id);\n"
                "                        ArrayList<MessageObject> objs = dialogMessage.get(did);\n"
                "                        if (objs != null) {\n"
                "                            for (int i = 0; i < objs.size(); ++i) {\n"
                "                                MessageObject obj = objs.get(i);\n"
                "                                if (obj != null && obj.getId() <= id) {\n"
                "                                    obj.deleted = true;\n"
                "                                    break;\n"
                "                                }\n"
                "                            }\n"
                "                        }\n"
                "                    }\n"
                "                    getNotificationsController().removeDeletedHisoryFromNotifications(clearHistoryMessagesFinal);\n"
                "                }\n"
                "            }"
            ),
        ],
        (
            "            if (clearHistoryMessagesFinal != null) {\n"
            "                // colgram-cg34-clear-history-per-dialog\n"
            "                boolean colgramAnyPreservedClear = false;\n"
            "                LongSparseIntArray colgramBypassedClears = null;\n"
            "                for (int a = 0, size = clearHistoryMessagesFinal.size(); a < size; a++) {\n"
            "                    long key = clearHistoryMessagesFinal.keyAt(a);\n"
            "                    int id = clearHistoryMessagesFinal.valueAt(a);\n"
            "                    long did = key < 0 ? key : -key;\n"
            "                    if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, isDialogMuted(did, 0))) {\n"
            "                        colgramAnyPreservedClear = true;\n"
            "                    } else {\n"
            "                        if (colgramBypassedClears == null) {\n"
            "                            colgramBypassedClears = new LongSparseIntArray();\n"
            "                        }\n"
            "                        colgramBypassedClears.put(key, id);\n"
            "                        getNotificationCenter().postNotificationName(NotificationCenter.historyCleared, did, id);\n"
            "                        ArrayList<MessageObject> objs = dialogMessage.get(did);\n"
            "                        if (objs != null) {\n"
            "                            for (int i = 0; i < objs.size(); ++i) {\n"
            "                                MessageObject obj = objs.get(i);\n"
            "                                if (obj != null && obj.getId() <= id) {\n"
            "                                    obj.deleted = true;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                if (colgramAnyPreservedClear) {\n"
            "                    // colgram-cg28-no-channel-deleted-marker: keep preserved messages without marking active channels as deleted dialogs\n"
            "                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
            "                }\n"
            "                if (colgramBypassedClears != null) {\n"
            "                    getNotificationsController().removeDeletedHisoryFromNotifications(colgramBypassedClears);\n"
            "                }\n"
            "            }"
        ),
        "MessagesController.processUpdateArray per-dialog clearHistoryMessagesFinal & sign normalization (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-clear-history-per-dialog",
    )

    # 7. Add colgramPurgeSponsoredAds() & wire isSponsoredDisabled()
    _patch_eol_variants(
        path,
        [
            (
                "    public SponsoredMessagesInfo getSponsoredMessages(long dialogId) {\n"
                "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
                "            return null;\n"
                "        }"
            ),
        ],
        (
            "    // colgram-cg34-purge-sponsored-ads\n"
            "    public void colgramPurgeSponsoredAds() {\n"
            "        sponsoredMessages.clear();\n"
            "        if (promoDialogId != 0 || promoDialog != null) {\n"
            "            promoDialogId = 0;\n"
            "            promoDialogType = 0;\n"
            "            promoPsaMessage = null;\n"
            "            promoPsaType = null;\n"
            "            proxyDialogAddress = null;\n"
            "            try {\n"
            "                mainPreferences.edit().remove(\"proxy_dialog\").remove(\"proxyDialogAddress\").remove(\"promo_dialog_type\").remove(\"promo_psa_message\").remove(\"promo_psa_type\").apply();\n"
            "            } catch (Throwable ignored) {}\n"
            "            AndroidUtilities.runOnUIThread(this::removePromoDialog);\n"
            "        }\n"
            "        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.didLoadSponsoredMessages, 0L, null));\n"
            "    }\n\n"
            "    public SponsoredMessagesInfo getSponsoredMessages(long dialogId) {\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "            return null;\n"
            "        }"
        ),
        "MessagesController add colgramPurgeSponsoredAds() (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-purge-sponsored-ads",
    )

    _patch_eol_variants(
        path,
        [
            (
                "    public boolean isSponsoredDisabled() {\n"
                "        TLRPC.UserFull userFull = getUserFull(getUserConfig().getClientUserId());\n"
                "        if (userFull == null) return false;\n"
                "        return !userFull.sponsored_enabled;\n"
                "    }"
            ),
        ],
        (
            "    public boolean isSponsoredDisabled() {\n"
            "        // colgram-cg34-is-sponsored-disabled\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "            return true;\n"
            "        }\n"
            "        TLRPC.UserFull userFull = getUserFull(getUserConfig().getClientUserId());\n"
            "        if (userFull == null) return false;\n"
            "        return !userFull.sponsored_enabled;\n"
            "    }"
        ),
        "MessagesController.isSponsoredDisabled honor ColgramPremiumConfig.isBlockSponsoredAdsEnabled() (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-is-sponsored-disabled",
    )


def _patch_messages_storage(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    if not os.path.isfile(path):
        return

    # 1. Guard negative temporary local_id in loadDialogsByIds / updateDialogsWithDeletedMessagesInternal / getDialogsInternal
    _patch_eol_variants(
        path,
        [
            (
                "                if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
                "                    if (dialog.read_inbox_max_id > dialog.top_message) {\n"
                "                        dialog.read_inbox_max_id = 0;\n"
                "                    }\n"
                "                }\n"
                "                if (DialogObject.isEncryptedDialog(dialogId)) {\n"
                "                    int encryptedChatId = DialogObject.getEncryptedChatId(dialogId);\n"
                "                    if (!encryptedToLoad.contains(encryptedChatId)) {\n"
                "                        encryptedToLoad.add(encryptedChatId);\n"
                "                    }\n"
                "                } else if (DialogObject.isUserDialog(dialogId)) {\n"
                "                    if (!usersToLoad.contains(dialogId)) {\n"
                "                        usersToLoad.add(dialogId);\n"
                "                    }\n"
                "                } else {\n"
                "                    if (!chatsToLoad.contains(-dialogId)) {\n"
                "                        chatsToLoad.add(-dialogId);\n"
                "                    }\n"
                "                }"
            ),
        ],
        (
            "                // colgram-cg34-guard-neg-top-msg-1\n"
            "                if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
            "                    if (dialog.top_message > 0 && dialog.read_inbox_max_id > dialog.top_message) {\n"
            "                        dialog.read_inbox_max_id = 0;\n"
            "                    }\n"
            "                }\n"
            "                if (DialogObject.isEncryptedDialog(dialogId)) {\n"
            "                    int encryptedChatId = DialogObject.getEncryptedChatId(dialogId);\n"
            "                    if (!encryptedToLoad.contains(encryptedChatId)) {\n"
            "                        encryptedToLoad.add(encryptedChatId);\n"
            "                    }\n"
            "                } else if (DialogObject.isUserDialog(dialogId)) {\n"
            "                    if (!usersToLoad.contains(dialogId)) {\n"
            "                        usersToLoad.add(dialogId);\n"
            "                    }\n"
            "                } else {\n"
            "                    if (!chatsToLoad.contains(-dialogId)) {\n"
            "                        chatsToLoad.add(-dialogId);\n"
            "                    }\n"
            "                }"
        ),
        "MessagesStorage.loadDialogsByIds guard negative top_message when validating read_inbox_max_id (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-guard-neg-top-msg-1",
    )

    _patch_eol_variants(
        path,
        [
            (
                "                    addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, null);\n"
                "                }\n"
                "                if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
                "                    if (dialog.read_inbox_max_id > dialog.top_message) {\n"
                "                        dialog.read_inbox_max_id = 0;\n"
                "                    }\n"
                "                }"
            ),
        ],
        (
            "                    addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, null);\n"
            "                }\n"
            "                // colgram-cg34-guard-neg-top-msg-2\n"
            "                if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
            "                    if (dialog.top_message > 0 && dialog.read_inbox_max_id > dialog.top_message) {\n"
            "                        dialog.read_inbox_max_id = 0;\n"
            "                    }\n"
            "                }"
        ),
        "MessagesStorage.updateDialogsWithDeletedMessagesInternal guard negative top_message (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-guard-neg-top-msg-2",
    )

    _patch_eol_variants(
        path,
        [
            (
                "                        if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
                "                            if (dialog.read_inbox_max_id > dialog.top_message) {\n"
                "                                dialog.read_inbox_max_id = 0;\n"
                "                            }\n"
                "                        }"
            ),
        ],
        (
            "                        // colgram-cg34-guard-neg-top-msg-3\n"
            "                        if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
            "                            if (dialog.top_message > 0 && dialog.read_inbox_max_id > dialog.top_message) {\n"
            "                                dialog.read_inbox_max_id = 0;\n"
            "                            }\n"
            "                        }"
        ),
        "MessagesStorage.getDialogsInternal guard negative top_message (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-guard-neg-top-msg-3",
    )

    # 2. Clamp server stillUnread in markMessagesAsReadInternal against ColgramLocalReadStore under Ghost Read
    _ms_has_lru = "// colgram-cg64-unread-clamp-lru" in _read_norm(path)[0]
    _patch_eol_variants(
        path,
        [
            (
                "                        int stillUnread = stillUnreadMessagesCount == null ? -2 : stillUnreadMessagesCount.get(key, -2);\n"
                "\n"
                "                        if (stillUnread >= 0) {\n"
                "                            dialogsToUpdate.put(key, stillUnread);\n"
                "                            if (BuildVars.DEBUG_VERSION) {\n"
                "                                FileLog.d(key + \" update unread messages count by still unread \" + stillUnread);\n"
                "                            }\n"
                "                        } else {"
            ),
        ],
        (
            "                        int stillUnread = stillUnreadMessagesCount == null ? -2 : stillUnreadMessagesCount.get(key, -2);\n"
            "                        // colgram-cg34-clamp-still-unread\n"
            "                        if (stillUnread > 0 && !DialogObject.isEncryptedDialog(key)\n"
            "                                && org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
            "                            int colgramLocalWm = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, key);\n"
            "                            if (colgramLocalWm > messageId) {\n"
            + (
                "                                // colgram-cg64-still-unread-lru\n"
                "                                stillUnread = Math.min(stillUnread, colgramQueryUnreadAfterLocalMaxCached(key, colgramLocalWm, messageId));\n"
                if _ms_has_lru else
                "                                SQLiteCursor colgramSuc = null;\n"
                "                                try {\n"
                "                                    colgramSuc = database.queryFinalized(\"SELECT COUNT(mid) FROM messages_v2 WHERE uid = ? AND mid > ? AND read_state IN(0,2) AND out = 0\", key, colgramLocalWm);\n"
                "                                    if (colgramSuc.next()) {\n"
                "                                        stillUnread = Math.min(stillUnread, colgramSuc.intValue(0));\n"
                "                                    }\n"
                "                                } finally {\n"
                "                                    if (colgramSuc != null) {\n"
                "                                        colgramSuc.dispose();\n"
                "                                    }\n"
                "                                }\n"
            ) +
            "                                messageId = colgramLocalWm;\n"
            "                            }\n"
            "                        }\n"
            "\n"
            "                        if (stillUnread >= 0) {\n"
            "                            dialogsToUpdate.put(key, stillUnread);\n"
            "                            if (BuildVars.DEBUG_VERSION) {\n"
            "                                FileLog.d(key + \" update unread messages count by still unread \" + stillUnread);\n"
            "                            }\n"
            "                        } else {"
        ),
        "MessagesStorage.markMessagesAsReadInternal clamp server stillUnread against ColgramLocalReadStore (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-clamp-still-unread",
    )
    if _ms_has_lru:
        _patch_eol_variants(
            path,
            [
                (
                    "                            if (colgramLocalWm > messageId) {\n"
                    "                                SQLiteCursor colgramSuc = null;\n"
                    "                                try {\n"
                    "                                    colgramSuc = database.queryFinalized(\"SELECT COUNT(mid) FROM messages_v2 WHERE uid = ? AND mid > ? AND read_state IN(0,2) AND out = 0\", key, colgramLocalWm);\n"
                    "                                    if (colgramSuc.next()) {\n"
                    "                                        stillUnread = Math.min(stillUnread, colgramSuc.intValue(0));\n"
                    "                                    }\n"
                    "                                } finally {\n"
                    "                                    if (colgramSuc != null) {\n"
                    "                                        colgramSuc.dispose();\n"
                    "                                    }\n"
                    "                                }\n"
                    "                                messageId = colgramLocalWm;\n"
                    "                            }"
                ),
            ],
            (
                "                            if (colgramLocalWm > messageId) {\n"
                "                                // colgram-cg64-still-unread-lru\n"
                "                                stillUnread = Math.min(stillUnread, colgramQueryUnreadAfterLocalMaxCached(key, colgramLocalWm, messageId));\n"
                "                                messageId = colgramLocalWm;\n"
                "                            }"
            ),
            "MessagesStorage.updateDialogsWithReadMessagesInternal use clampedUnread LRU cache (CG64)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg64-still-unread-lru",
        )

    # 3. Guard negative temporary local_id in processPendingRead (`last_mid > 0`)
    _patch_eol_variants(
        path,
        [
            (
                "                    if (currentMaxId >= last_mid) {\n"
                "                        unreadCount = 0;\n"
                "                    } else {"
            ),
        ],
        (
            "                    // colgram-cg34-pending-read-pos-last-mid\n"
            "                    if (last_mid > 0 && currentMaxId >= last_mid) {\n"
            "                        unreadCount = 0;\n"
            "                    } else {"
        ),
        "MessagesStorage.processPendingRead require last_mid > 0 before zeroing unreadCount (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-pending-read-pos-last-mid",
    )

    # 4. overwriteChannel: preserve anti-deleted messages & detect posts deleted while away
    _patch_eol_variants(
        path,
        [
            (
                "                database.executeFast(\"DELETE FROM chat_pinned_count WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM chat_pinned_v2 WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM messages_v2 WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM bot_keyboard WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM bot_keyboard_topics WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"UPDATE media_counts_v2 SET old = 1 WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM media_v4 WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM messages_holes WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM media_holes_v2 WHERE uid = \" + did).stepThis().dispose();\n"
                "\n"
                "                database.executeFast(\"DELETE FROM topics WHERE did = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM media_topics WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM media_holes_topics WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"UPDATE media_counts_topics SET old = 1 WHERE uid = \" + did).stepThis().dispose();\n"
                "                database.executeFast(\"DELETE FROM messages_topics WHERE uid = \" + did).stepThis().dispose();"
            ),
        ],
        (
            "                // colgram-cg34-overwrite-channel-antidelete\n"
            "                boolean colgramOvMuted = MessagesController.getInstance(currentAccount).isDialogMuted(did, 0);\n"
            "                boolean colgramOvKeep = org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramOvMuted);\n"
            "                if (colgramOvKeep && difference != null && difference.messages != null && !difference.messages.isEmpty()) {\n"
            "                    int colgramMinRet = Integer.MAX_VALUE;\n"
            "                    java.util.HashSet<Integer> colgramRetIds = new java.util.HashSet<>(difference.messages.size());\n"
            "                    for (int ci = 0, cn = difference.messages.size(); ci < cn; ci++) {\n"
            "                        TLRPC.Message cm = difference.messages.get(ci);\n"
            "                        if (cm != null && cm.id > 0) {\n"
            "                            colgramRetIds.add(cm.id);\n"
            "                            if (cm.id < colgramMinRet) colgramMinRet = cm.id;\n"
            "                        }\n"
            "                    }\n"
            "                    if (colgramMinRet > 0 && colgramMinRet < Integer.MAX_VALUE) {\n"
            "                        java.util.ArrayList<Integer> colgramMissing = new java.util.ArrayList<>();\n"
            "                        SQLiteCursor colgramDiffCur = null;\n"
            "                        try {\n"
            "                            colgramDiffCur = database.queryFinalized(String.format(Locale.US,\n"
            "                                    \"SELECT mid FROM messages_v2 WHERE uid = %d AND mid >= %d AND mid > 0 AND send_state = 0\", did, colgramMinRet));\n"
            "                            while (colgramDiffCur.next()) {\n"
            "                                int cmid = colgramDiffCur.intValue(0);\n"
            "                                if (!colgramRetIds.contains(cmid)\n"
            "                                        && !org.colgram.core.ColgramHookHandler.isForcePurged(currentAccount, did, cmid)) {\n"
            "                                    colgramMissing.add(cmid);\n"
            "                                }\n"
            "                            }\n"
            "                        } catch (Exception ignored) {\n"
            "                        } finally {\n"
            "                            if (colgramDiffCur != null) colgramDiffCur.dispose();\n"
            "                        }\n"
            "                        if (!colgramMissing.isEmpty()) {\n"
            "                            org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(currentAccount, did, colgramMissing, colgramOvMuted);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                String colgramOvKeepClause = colgramOvKeep ? colgramAntiDeleteNotInClause(did) : \"\";\n"
            "                database.executeFast(\"DELETE FROM chat_pinned_count WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM chat_pinned_v2 WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM messages_v2 WHERE uid = \" + did + colgramOvKeepClause).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM bot_keyboard WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM bot_keyboard_topics WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"UPDATE media_counts_v2 SET old = 1 WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM media_v4 WHERE uid = \" + did + colgramOvKeepClause).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM messages_holes WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM media_holes_v2 WHERE uid = \" + did).stepThis().dispose();\n"
            "\n"
            "                database.executeFast(\"DELETE FROM topics WHERE did = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM media_topics WHERE uid = \" + did + colgramOvKeepClause).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM media_holes_topics WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"UPDATE media_counts_topics SET old = 1 WHERE uid = \" + did).stepThis().dispose();\n"
            "                database.executeFast(\"DELETE FROM messages_topics WHERE uid = \" + did + colgramOvKeepClause).stepThis().dispose();"
        ),
        "MessagesStorage.overwriteChannel diff missing posts & protect anti-deleted rows (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-overwrite-channel-antidelete",
    )

    # 5. markMessagesAsDeletedInternal file-deletion guard: honor per-dialog allow-delete & pass currentAccount
    _patch_eol_variants(
        path,
        [
            (
                "                            if ((DialogObject.isEncryptedDialog(did) || deleteFiles)\n"
                "                                    && !org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(did, mid)) {"
            ),
        ],
        (
            "                            if ((DialogObject.isEncryptedDialog(did) || deleteFiles)\n"
            "                                    && (org.colgram.core.ColgramConfig.isAllowDeleteForDialog(did)\n"
            "                                            || !org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, did, mid))) {"
        ),
        "MessagesStorage.markMessagesAsDeletedInternal messages_v2 file delete honor allow-delete & account (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="org.colgram.core.ColgramConfig.isAllowDeleteForDialog(did)\n                                            || !org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, did, mid)",
    )

    _patch_eol_variants(
        path,
        [
            (
                "                            if (!org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(did, mid)) {\n"
                "                                addFilesToDelete(message, filesToDelete, idsToDelete, namesToDelete, false);\n"
                "                            }"
            ),
        ],
        (
            "                            if (org.colgram.core.ColgramConfig.isAllowDeleteForDialog(did)\n"
            "                                    || !org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, did, mid)) {\n"
            "                                addFilesToDelete(message, filesToDelete, idsToDelete, namesToDelete, false);\n"
            "                            }"
        ),
        "MessagesStorage.markMessagesAsDeletedInternal messages_topics file delete honor allow-delete & account (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="if (org.colgram.core.ColgramConfig.isAllowDeleteForDialog(did)\n                                    || !org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, did, mid))",
    )

    # 6. colgramAntiDeleteNotInClause: pass currentAccount & honor per-dialog allow-delete
    _patch_eol_variants(
        path,
        [
            (
                "    private String colgramAntiDeleteNotInClause(long did) {\n"
                "        if (!org.colgram.core.ColgramConfig.isAntiDeleteEnabled() || did == 0) {\n"
                "            return \"\";\n"
                "        }\n"
                "        java.util.List<Integer> kept = org.colgram.core.ColgramHookHandler.getPreservedDeletedMessageIds(did);\n"
                "        return colgramFormatNotInClause(kept);\n"
                "    }\n"
                "\n"
                "    private String colgramAntiDeleteNotInClause(long did, java.util.Collection<Integer> candidateMids) {\n"
                "        if (!org.colgram.core.ColgramConfig.isAntiDeleteEnabled() || did == 0\n"
                "                || candidateMids == null || candidateMids.isEmpty()) {\n"
                "            return \"\";\n"
                "        }\n"
                "        java.util.List<Integer> kept = org.colgram.core.ColgramHookHandler.getPreservedDeletedMessageIds(did);"
            ),
        ],
        (
            "    // colgram-cg34-not-in-clause-account\n"
            "    private String colgramAntiDeleteNotInClause(long did) {\n"
            "        if (!org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, MessagesController.getInstance(currentAccount).isDialogMuted(did, 0))) {\n"
            "            return \"\";\n"
            "        }\n"
            "        java.util.List<Integer> kept = org.colgram.core.ColgramHookHandler.getPreservedDeletedMessageIds(currentAccount, did);\n"
            "        return colgramFormatNotInClause(kept);\n"
            "    }\n"
            "\n"
            "    private String colgramAntiDeleteNotInClause(long did, java.util.Collection<Integer> candidateMids) {\n"
            "        if (!org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, MessagesController.getInstance(currentAccount).isDialogMuted(did, 0))\n"
            "                || candidateMids == null || candidateMids.isEmpty()) {\n"
            "            return \"\";\n"
            "        }\n"
            "        java.util.List<Integer> kept = org.colgram.core.ColgramHookHandler.getPreservedDeletedMessageIds(currentAccount, did);"
        ),
        "MessagesStorage.colgramAntiDeleteNotInClause pass currentAccount & check shouldPreserveDeletedForDialog (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-not-in-clause-account",
    )

    # 7. filterAntiDeletedMessagesLocked: pass currentAccount to hookShouldPreventDeleteBatch
    _patch_eol_variants(
        path,
        [
            (
                "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
                "                    .hookShouldPreventDeleteBatch(dialogId, colgramPositive, MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, 0));"
            ),
        ],
        (
            "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
            "                    .hookShouldPreventDeleteBatch(currentAccount, dialogId, colgramPositive, MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, 0));"
        ),
        "MessagesStorage.filterAntiDeletedMessagesLocked pass currentAccount (dialogId != 0) (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker=".hookShouldPreventDeleteBatch(currentAccount, dialogId, colgramPositive,",
    )

    _patch_eol_variants(
        path,
        [
            (
                "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
                "                    .hookShouldPreventDeleteBatch(resolvedDid, list, MessagesController.getInstance(currentAccount).isDialogMuted(resolvedDid, 0));"
            ),
        ],
        (
            "            java.util.Set<Integer> prevented = org.colgram.core.ColgramHookHandler\n"
            "                    .hookShouldPreventDeleteBatch(currentAccount, resolvedDid, list, MessagesController.getInstance(currentAccount).isDialogMuted(resolvedDid, 0));"
        ),
        "MessagesStorage.filterAntiDeletedMessagesLocked pass currentAccount (dialogId == 0) (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker=".hookShouldPreventDeleteBatch(currentAccount, resolvedDid, list,",
    )

    # 8. markMessagesAsDeleted(long channelId, int mid, ...): fix double-negation sign bug, pass currentAccount, honor per-dialog allow-delete
    _patch_eol_variants(
        path,
        [
            (
                "    public ArrayList<Long> markMessagesAsDeleted(long channelId, int mid, boolean useQueue, boolean deleteFiles) {\n"
                "        if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
                "            Runnable preserveTask = () -> {\n"
                "                long did = -channelId;\n"
                "                // colgram-cg28-no-active-channel-tombstone: do not stamp active channels into deleted_dialogs on available_min_id bump\n"
                "                SQLiteCursor cur = null;\n"
                "                try {\n"
                "                    cur = database.queryFinalized(String.format(Locale.US,\n"
                "                            \"SELECT mid FROM messages_v2 WHERE uid = %d AND mid <= %d\", did, mid));\n"
                "                    ArrayList<Integer> batch = new ArrayList<>(256);\n"
                "                    while (cur.next()) {\n"
                "                        batch.add(cur.intValue(0));\n"
                "                        if (batch.size() >= 2000) {\n"
                "                            org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(did, batch);\n"
                "                            batch.clear();\n"
                "                        }\n"
                "                    }\n"
                "                    if (!batch.isEmpty()) {\n"
                "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(did, batch);\n"
                "                    }\n"
                "                } catch (Exception ignored) {\n"
                "                } finally {\n"
                "                    if (cur != null) cur.dispose();\n"
                "                }\n"
                "            };"
            ),
        ],
        (
            "    public ArrayList<Long> markMessagesAsDeleted(long channelId, int mid, boolean useQueue, boolean deleteFiles) {\n"
            "        // colgram-cg34-channel-sign-and-bypass\n"
            "        final long colgramChDid = channelId < 0 ? channelId : -channelId;\n"
            "        final boolean colgramChMuted = MessagesController.getInstance(currentAccount).isDialogMuted(colgramChDid, 0);\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(colgramChDid, colgramChMuted)) {\n"
            "            Runnable preserveTask = () -> {\n"
            "                long did = colgramChDid;\n"
            "                // colgram-cg28-no-active-channel-tombstone: do not stamp active channels into deleted_dialogs on available_min_id bump\n"
            "                SQLiteCursor cur = null;\n"
            "                try {\n"
            "                    cur = database.queryFinalized(String.format(Locale.US,\n"
            "                            \"SELECT mid FROM messages_v2 WHERE uid = %d AND mid <= %d AND mid > 0 AND send_state = 0\", did, mid));\n"
            "                    ArrayList<Integer> batch = new ArrayList<>(256);\n"
            "                    while (cur.next()) {\n"
            "                        batch.add(cur.intValue(0));\n"
            "                        if (batch.size() >= 2000) {\n"
            "                            org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(currentAccount, did, batch, colgramChMuted);\n"
            "                            batch.clear();\n"
            "                        }\n"
            "                    }\n"
            "                    if (!batch.isEmpty()) {\n"
            "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(currentAccount, did, batch, colgramChMuted);\n"
            "                    }\n"
            "                } catch (Exception ignored) {\n"
            "                } finally {\n"
            "                    if (cur != null) cur.dispose();\n"
            "                }\n"
            "            };"
        ),
        "MessagesStorage.markMessagesAsDeleted(channelId, mid) normalize sign, pass currentAccount, honor allow-delete (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-channel-sign-and-bypass",
    )

    # 9. putMessages(TLRPC.messages_Messages, ...): reconcile missing cached channel posts inside [minId..maxId]
    _patch_eol_variants(
        path,
        [
            (
                "                    database.beginTransaction();\n"
                "\n"
                "                    if (load_type == LOAD_BACKWARD) {\n"
                "                        int minId = messages.messages.get(messages.messages.size() - 1).id;\n"
                "                        closeHolesInTable(holesTableName, dialogId, minId, max_id, threadMessageId);\n"
                "                        closeHolesInMedia(dialogId, minId, max_id, -1, threadMessageId);\n"
                "                    } else if (load_type == LOAD_FORWARD) {\n"
                "                        int maxId = messages.messages.get(0).id;\n"
                "                        closeHolesInTable(holesTableName, dialogId, max_id, maxId, threadMessageId);\n"
                "                        closeHolesInMedia(dialogId, max_id, maxId, -1, threadMessageId);\n"
                "                    } else if (load_type == LOAD_AROUND_MESSAGE || load_type == LOAD_FROM_UNREAD || load_type == LOAD_AROUND_DATE) {\n"
                "                        int maxId = max_id == 0 && load_type != LOAD_AROUND_DATE ? Integer.MAX_VALUE : messages.messages.get(0).id;\n"
                "                        int minId = messages.messages.get(messages.messages.size() - 1).id;\n"
                "                        closeHolesInTable(holesTableName, dialogId, minId, maxId, threadMessageId);\n"
                "                        closeHolesInMedia(dialogId, minId, maxId, -1, threadMessageId);\n"
                "                    }"
            ),
        ],
        (
            "                    database.beginTransaction();\n"
            "\n"
            "                    // colgram-cg34-reconcile-deleted-channel-history\n"
            "                    if (dialogId < 0L && mode == 0 && threadMessageId == 0L && load_type >= 0\n"
            "                            && messages.messages.size() >= 2) {\n"
            "                        boolean colgramHistMuted = MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, 0);\n"
            "                        if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(dialogId, colgramHistMuted)) {\n"
            "                            int colgramLo = Integer.MAX_VALUE;\n"
            "                            int colgramHi = 0;\n"
            "                            java.util.HashSet<Integer> colgramLiveMids = new java.util.HashSet<>(messages.messages.size());\n"
            "                            for (int ci = 0, cn = messages.messages.size(); ci < cn; ci++) {\n"
            "                                TLRPC.Message cm = messages.messages.get(ci);\n"
            "                                if (cm != null && cm.id > 0) {\n"
            "                                    colgramLiveMids.add(cm.id);\n"
            "                                    if (cm.id < colgramLo) colgramLo = cm.id;\n"
            "                                    if (cm.id > colgramHi) colgramHi = cm.id;\n"
            "                                }\n"
            "                            }\n"
            "                            if (load_type == LOAD_BACKWARD && max_id > colgramHi && max_id < Integer.MAX_VALUE) {\n"
            "                                colgramHi = max_id - 1;\n"
            "                            }\n"
            "                            if (colgramLo > 0 && colgramHi > colgramLo) {\n"
            "                                java.util.ArrayList<Integer> colgramMissingOld = new java.util.ArrayList<>();\n"
            "                                SQLiteCursor colgramHistCur = null;\n"
            "                                try {\n"
            "                                    colgramHistCur = database.queryFinalized(String.format(Locale.US,\n"
            "                                            \"SELECT mid FROM messages_v2 WHERE uid = %d AND mid >= %d AND mid <= %d AND mid > 0 AND send_state = 0\",\n"
            "                                            dialogId, colgramLo, colgramHi));\n"
            "                                    while (colgramHistCur.next()) {\n"
            "                                        int cmid = colgramHistCur.intValue(0);\n"
            "                                        if (!colgramLiveMids.contains(cmid)\n"
            "                                                && !org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, dialogId, cmid)\n"
            "                                                && !org.colgram.core.ColgramHookHandler.isForcePurged(currentAccount, dialogId, cmid)) {\n"
            "                                            colgramMissingOld.add(cmid);\n"
            "                                        }\n"
            "                                    }\n"
            "                                } catch (Exception ignored) {\n"
            "                                } finally {\n"
            "                                    if (colgramHistCur != null) colgramHistCur.dispose();\n"
            "                                }\n"
            "                                if (!colgramMissingOld.isEmpty()) {\n"
            "                                    org.colgram.core.ColgramHookHandler.hookShouldPreventDeleteBatch(currentAccount, dialogId, colgramMissingOld, colgramHistMuted);\n"
            "                                    final ArrayList<Integer> colgramNotifyMissing = new ArrayList<>(colgramMissingOld);\n"
            "                                    AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.messagesDeleted, colgramNotifyMissing, -dialogId, false));\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "\n"
            "                    if (load_type == LOAD_BACKWARD) {\n"
            "                        int minId = messages.messages.get(messages.messages.size() - 1).id;\n"
            "                        closeHolesInTable(holesTableName, dialogId, minId, max_id, threadMessageId);\n"
            "                        closeHolesInMedia(dialogId, minId, max_id, -1, threadMessageId);\n"
            "                    } else if (load_type == LOAD_FORWARD) {\n"
            "                        int maxId = messages.messages.get(0).id;\n"
            "                        closeHolesInTable(holesTableName, dialogId, max_id, maxId, threadMessageId);\n"
            "                        closeHolesInMedia(dialogId, max_id, maxId, -1, threadMessageId);\n"
            "                    } else if (load_type == LOAD_AROUND_MESSAGE || load_type == LOAD_FROM_UNREAD || load_type == LOAD_AROUND_DATE) {\n"
            "                        int maxId = max_id == 0 && load_type != LOAD_AROUND_DATE ? Integer.MAX_VALUE : messages.messages.get(0).id;\n"
            "                        int minId = messages.messages.get(messages.messages.size() - 1).id;\n"
            "                        closeHolesInTable(holesTableName, dialogId, minId, maxId, threadMessageId);\n"
            "                        closeHolesInMedia(dialogId, minId, maxId, -1, threadMessageId);\n"
            "                    }"
        ),
        "MessagesStorage.putMessages reconcile missing cached channel history posts as deleted (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-reconcile-deleted-channel-history",
    )

    # 10. putDialogsInternal: clamp dialog.unread_mentions_count against ColgramLocalReadStore before SQLite bind
    _patch_eol_variants(
        path,
        [
            (
                "                    state_dialogs.requery();\n"
                "                    state_dialogs.bindLong(1, dialog.id);\n"
                "                    state_dialogs.bindInteger(2, dialog instanceof TLRPC.TL_dialogCommunity ? dialog.last_message_date : messageDate);\n"
                "                    state_dialogs.bindInteger(3, dialog.unread_count);\n"
                "                    state_dialogs.bindInteger(4, dialog.top_message);\n"
                "                    state_dialogs.bindInteger(5, dialog.read_inbox_max_id);\n"
                "                    state_dialogs.bindInteger(6, dialog.read_outbox_max_id);\n"
                "                    state_dialogs.bindLong(7, 0);\n"
                "                    state_dialogs.bindInteger(8, dialog.unread_mentions_count);"
            ),
        ],
        (
            "                    // colgram-cg34-put-dialogs-clamp-mentions\n"
            "                    if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
            "                        if (dialog.unread_mentions_count <= 0) {\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, dialog.id, 0);\n"
            "                        } else if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
            "                                && org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialog.id)) {\n"
            "                            int colgramMentionWm = org.colgram.core.ColgramLocalReadStore.getLocalMentionReadMax(ApplicationLoader.applicationContext, currentAccount, dialog.id);\n"
            "                            boolean colgramMentionHole = false;\n"
            "                            SQLiteCursor colgramMhc = null;\n"
            "                            try {\n"
            "                                if (dialog.top_message > 0 && colgramMentionWm > 0 && colgramMentionWm < Integer.MAX_VALUE) {\n"
            "                                    colgramMhc = database.queryFinalized(\"SELECT 1 FROM messages_holes WHERE uid = ? AND start <= ? AND end > ? LIMIT 1\", dialog.id, dialog.top_message, colgramMentionWm);\n"
            "                                    colgramMentionHole = colgramMhc.next();\n"
            "                                } else {\n"
            "                                    colgramMhc = database.queryFinalized(\"SELECT 1 FROM messages_holes WHERE uid = ? LIMIT 1\", dialog.id);\n"
            "                                    colgramMentionHole = colgramMhc.next();\n"
            "                                }\n"
            "                            } finally {\n"
            "                                if (colgramMhc != null) colgramMhc.dispose();\n"
            "                            }\n"
            "                            int colgramDbUnreadMentions = 0;\n"
            "                            SQLiteCursor colgramMuc = null;\n"
            "                            try {\n"
            "                                colgramMuc = database.queryFinalized(\"SELECT mid FROM messages_v2 WHERE uid = ? AND mention = 1 AND read_state IN(0,1) AND mid > ?\", dialog.id, colgramMentionWm);\n"
            "                                while (colgramMuc.next()) {\n"
            "                                    int mmid = colgramMuc.intValue(0);\n"
            "                                    if (!org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(ApplicationLoader.applicationContext, currentAccount, dialog.id, mmid)) {\n"
            "                                        colgramDbUnreadMentions++;\n"
            "                                    }\n"
            "                                }\n"
            "                            } finally {\n"
            "                                if (colgramMuc != null) colgramMuc.dispose();\n"
            "                            }\n"
            "                            dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
            "                                    dialog.unread_mentions_count, dialog.top_message, colgramDbUnreadMentions, colgramMentionHole);\n"
            "                        }\n"
            "                    }\n"
            "                    state_dialogs.requery();\n"
            "                    state_dialogs.bindLong(1, dialog.id);\n"
            "                    state_dialogs.bindInteger(2, dialog instanceof TLRPC.TL_dialogCommunity ? dialog.last_message_date : messageDate);\n"
            "                    state_dialogs.bindInteger(3, dialog.unread_count);\n"
            "                    state_dialogs.bindInteger(4, dialog.top_message);\n"
            "                    state_dialogs.bindInteger(5, dialog.read_inbox_max_id);\n"
            "                    state_dialogs.bindInteger(6, dialog.read_outbox_max_id);\n"
            "                    state_dialogs.bindLong(7, 0);\n"
            "                    state_dialogs.bindInteger(8, dialog.unread_mentions_count);"
        ),
        "MessagesStorage.putDialogsInternal clamp unread_mentions_count against ColgramLocalReadStore (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-put-dialogs-clamp-mentions",
    )


def _patch_chat_message_cell(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Cells", "ChatMessageCell.java"
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            (
                "        boolean colgramNowDeletedCheck = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(messageObject.getDialogId(), messageObject.getId());"
            ),
        ],
        (
            "        boolean colgramNowDeletedCheck = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
            "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, messageObject.getDialogId(), messageObject.getId());"
        ),
        "ChatMessageCell pass currentAccount to isMessageMarkedDeleted (check #1) (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="isMessageMarkedDeleted(currentAccount, messageObject.getDialogId(), messageObject.getId())",
    )

    _cmc_norm, _ = _read_norm(path)
    if "// colgram-cg50-reuse-deleted-check" not in _cmc_norm:
        _patch_eol_variants(
            path,
            [
                (
                    "        boolean antiDeleteMarked = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(deleteDialogId, deleteMessageId);"
                ),
            ],
            (
                "        boolean antiDeleteMarked = org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, deleteDialogId, deleteMessageId);"
            ),
            "ChatMessageCell pass currentAccount to isMessageMarkedDeleted (check #2) (CG34)",
            eol_patch_fn=eol_patch_fn,
            marker="isMessageMarkedDeleted(currentAccount, deleteDialogId, deleteMessageId)",
        )

    if "// colgram-cg64-reuse-marked-delete-time" not in _cmc_norm:
        _patch_eol_variants(
            path,
            [
                (
                    "        if (currentMessageObject != null\n"
                    "                && org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                    "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentMessageObject.getDialogId(), currentMessageObject.getId())) {"
                ),
            ],
            (
                "        if (currentMessageObject != null\n"
                "                && org.colgram.core.ColgramConfig.isAntiDeleteHighlightEnabled()\n"
                "                && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, currentMessageObject.getDialogId(), currentMessageObject.getId())) {"
            ),
            "ChatMessageCell pass currentAccount to isMessageMarkedDeleted (time badge) (CG34)",
            eol_patch_fn=eol_patch_fn,
            marker="isMessageMarkedDeleted(currentAccount, currentMessageObject.getDialogId(), currentMessageObject.getId())",
        )


def _patch_chat_activity(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ChatActivity.java"
    )
    if not os.path.isfile(path):
        return

    # 1. Per-dialog Allow-Delete / Bypass Anti-Delete 3-dot headerItem toggle (DM, group, channel)
    _patch_eol_variants(
        path,
        [
            "    private long colgramLastAntiReactionsRev = -1L;\n    private final static int tag_message = 28;",
            "    private final static int tag_message = 28;",
        ],
        (
            "    private long colgramLastAntiReactionsRev = -1L;\n"
            "    // colgram-cg34-allow-delete-field\n"
            "    private final static int colgram_toggle_allow_delete = 199;\n"
            "    private ActionBarMenuItem.Item colgramAllowDeleteItem;\n"
            "    private final static int tag_message = 28;"
        ),
        "ChatActivity declare colgram_toggle_allow_delete menu id & item field (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-allow-delete-field",
    )

    _patch_eol_variants(
        path,
        [
            (
                "                } else if (id == colgram_toggle_anti_reactions) {\n"
                "                    colgramToggleAntiReactionsForCurrentChat();\n"
                "                } else if (id == topic_close) {"
            ),
            "                } else if (id == topic_close) {",
        ],
        (
            "                } else if (id == colgram_toggle_anti_reactions) {\n"
            "                    colgramToggleAntiReactionsForCurrentChat();\n"
            "                } else if (id == colgram_toggle_allow_delete) {\n"
            "                    colgramToggleAllowDeleteForCurrentChat();\n"
            "                } else if (id == topic_close) {"
        ),
        "ChatActivity.onItemClick handle colgram_toggle_allow_delete (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="} else if (id == colgram_toggle_allow_delete) {",
    )

    _patch_eol_variants(
        path,
        [
            (
                "                    // colgram-anti-reactions-submenu-refresh\n"
                "                    colgramUpdateAntiReactionsHeaderItem();\n"
                "                }"
            ),
        ],
        (
            "                    // colgram-anti-reactions-submenu-refresh\n"
            "                    colgramUpdateAntiReactionsHeaderItem();\n"
            "                    // colgram-cg34-allow-delete-submenu-refresh\n"
            "                    colgramUpdateAllowDeleteHeaderItem();\n"
            "                }"
        ),
        "ChatActivity.onShowSubMenu refresh colgramAllowDeleteItem (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-allow-delete-submenu-refresh",
    )

    _patch_eol_variants(
        path,
        [
            (
                "            // colgram-anti-reactions-header-item\n"
                "            colgramAntiReactionsItem = headerItem.lazilyAddSubItem(\n"
                "                    colgram_toggle_anti_reactions,\n"
                "                    R.drawable.msg_reactions,\n"
                "                    ColgramAntiReactionsHelper.getChatMenuTitle(currentAccount, dialog_id));\n"
                "            colgramUpdateAntiReactionsHeaderItem();"
            ),
        ],
        (
            "            // colgram-anti-reactions-header-item\n"
            "            colgramAntiReactionsItem = headerItem.lazilyAddSubItem(\n"
            "                    colgram_toggle_anti_reactions,\n"
            "                    R.drawable.msg_reactions,\n"
            "                    ColgramAntiReactionsHelper.getChatMenuTitle(currentAccount, dialog_id));\n"
            "            colgramUpdateAntiReactionsHeaderItem();\n"
            "            // colgram-cg34-allow-delete-header-item\n"
            "            colgramAllowDeleteItem = headerItem.lazilyAddSubItem(\n"
            "                    colgram_toggle_allow_delete,\n"
            "                    R.drawable.msg_delete,\n"
            "                    colgramGetAllowDeleteMenuTitle());\n"
            "            colgramUpdateAllowDeleteHeaderItem();"
        ),
        "ChatActivity.createView add colgramAllowDeleteItem to 3-dot headerItem (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-allow-delete-header-item",
    )

    _patch_eol_variants(
        path,
        [
            (
                "    private void updatePollVotesMentionButton(boolean animated) {"
            ),
        ],
        (
            "    // colgram-cg34-allow-delete-helpers\n"
            "    private boolean colgramCanShowAllowDeleteItem() {\n"
            "        return dialog_id != 0L\n"
            "                && currentEncryptedChat == null\n"
            "                && (chatMode == 0 || chatMode == MODE_SUGGESTIONS)\n"
            "                && dialog_id != getUserConfig().getClientUserId()\n"
            "                && org.colgram.core.ColgramConfig.isAntiDeleteEnabled();\n"
            "    }\n"
            "\n"
            "    private String colgramGetAllowDeleteMenuTitle() {\n"
            "        boolean allowDelete = org.colgram.core.ColgramConfig.isAllowDeleteForDialog(dialog_id);\n"
            "        return allowDelete\n"
            "                ? \"Анти-удаление: Выкл (удалять посты)\"\n"
            "                : \"Удалять посты здесь (без анти-удаления)\";\n"
            "    }\n"
            "\n"
            "    private void colgramUpdateAllowDeleteHeaderItem() {\n"
            "        if (colgramAllowDeleteItem == null) {\n"
            "            return;\n"
            "        }\n"
            "        boolean visible = colgramCanShowAllowDeleteItem();\n"
            "        colgramAllowDeleteItem.setVisibility(visible ? View.VISIBLE : View.GONE);\n"
            "        if (visible) {\n"
            "            colgramAllowDeleteItem.setText(colgramGetAllowDeleteMenuTitle());\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private void colgramToggleAllowDeleteForCurrentChat() {\n"
            "        if (!colgramCanShowAllowDeleteItem()) {\n"
            "            return;\n"
            "        }\n"
            "        boolean nextAllow = !org.colgram.core.ColgramConfig.isAllowDeleteForDialog(dialog_id);\n"
            "        org.colgram.core.ColgramConfig.setAllowDeleteForDialog(dialog_id, nextAllow);\n"
            "        colgramUpdateAllowDeleteHeaderItem();\n"
            "        ColgramUiKit.showNotice(\n"
            "                ChatActivity.this,\n"
            "                R.drawable.msg_delete,\n"
            "                nextAllow\n"
            "                        ? \"В этом чате удалённые сообщения будут пропадать полностью\"\n"
            "                        : \"Анти-удаление снова активно для этого чата\",\n"
            "                false);\n"
            "    }\n"
            "\n"
            "    private void colgramPurgeLiveSponsoredMessages() {\n"
            "        boolean changed = false;\n"
            "        if (botSponsoredMessage != null) {\n"
            "            botSponsoredMessage = null;\n"
            "            updateTopPanel(true);\n"
            "            changed = true;\n"
            "        }\n"
            "        if (notPushedSponsoredMessages != null && !notPushedSponsoredMessages.isEmpty()) {\n"
            "            notPushedSponsoredMessages.clear();\n"
            "        }\n"
            "        if (messages != null && !messages.isEmpty()) {\n"
            "            for (int i = messages.size() - 1; i >= 0; i--) {\n"
            "                MessageObject m = messages.get(i);\n"
            "                if (m != null && m.isSponsored()) {\n"
            "                    messages.remove(i);\n"
            "                    if (messagesDict != null && messagesDict[0] != null) {\n"
            "                        messagesDict[0].remove(m.getId());\n"
            "                    }\n"
            "                    changed = true;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        sponsoredMessagesAdded = false;\n"
            "        if (changed && chatAdapter != null) {\n"
            "            chatAdapter.notifyDataSetChanged();\n"
            "            updateVisibleRows();\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private void updatePollVotesMentionButton(boolean animated) {"
        ),
        "ChatActivity add per-dialog allow-delete & live sponsored purge helpers (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-allow-delete-helpers",
    )

    # 2. didLoadSponsoredMessages: purge live sponsored bubbles when Ad Blocker is enabled
    _patch_eol_variants(
        path,
        [
            (
                "        } else if (id == NotificationCenter.didLoadSponsoredMessages) {\n"
                "            addSponsoredMessages(true);"
            ),
        ],
        (
            "        } else if (id == NotificationCenter.didLoadSponsoredMessages) {\n"
            "            // colgram-cg34-did-load-sponsored-purge\n"
            "            if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "                colgramPurgeLiveSponsoredMessages();\n"
            "            } else {\n"
            "                addSponsoredMessages(true);\n"
            "            }"
        ),
        "ChatActivity.didLoadSponsoredMessages purge live sponsored bubbles when blocked (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-did-load-sponsored-purge",
    )

    # 3. clearHistory(true, differenceTooLong): clamp newMentionsCount against ColgramLocalReadStore
    _patch_eol_variants(
        path,
        [
            (
                "            newUnreadMessageCount = differenceTooLong.dialog.unread_count;\n"
                "            newMentionsCount = differenceTooLong.dialog.unread_mentions_count;"
            ),
        ],
        (
            "            // colgram-cg34-clear-history-clamp-mentions\n"
            "            newUnreadMessageCount = differenceTooLong.dialog.unread_count;\n"
            "            int colgramTooLongMentions = differenceTooLong.dialog.unread_mentions_count;\n"
            "            if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
            "                    && org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialog_id)) {\n"
            "                colgramTooLongMentions = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                        ApplicationLoader.applicationContext, currentAccount, dialog_id,\n"
            "                        colgramTooLongMentions, differenceTooLong.dialog.top_message, -1, true);\n"
            "            }\n"
            "            newMentionsCount = colgramTooLongMentions;"
        ),
        "ChatActivity.clearHistory clamp differenceTooLong unread_mentions_count under Ghost Mode (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-clear-history-clamp-mentions",
    )

    # 4. hideAds() & bot-ad hide: remove cached ad BEFORE enabling flag, and sync ColgramPremiumConfig for Premium too
    _patch_eol_variants(
        path,
        [
            (
                "                            if (getUserConfig().isPremium()) {\n"
                "                                botSponsoredMessage = null;\n"
                "                                updateTopPanel(true);\n"
                "                                BulletinFactory.of(this)\n"
                "                                        .createAdReportedBulletin(LocaleController.getString(R.string.AdHidden))\n"
                "                                        .show();\n"
                "                                getMessagesController().disableAds(true);\n"
                "                            } else {\n"
                "                                org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
                "                                botSponsoredMessage = null;\n"
                "                                updateTopPanel(true);\n"
                "                                ColgramUiKit.showNotice(this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
                "                            }"
            ),
        ],
        (
            "                            // colgram-cg34-bot-ad-hide-sync-1\n"
            "                            org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                            org.telegram.messenger.video.VideoAds.colgramClearCache();\n"
            "                            botSponsoredMessage = null;\n"
            "                            updateTopPanel(true);\n"
            "                            getMessagesController().colgramPurgeSponsoredAds();\n"
            "                            if (getUserConfig().isPremium()) {\n"
            "                                BulletinFactory.of(this)\n"
            "                                        .createAdReportedBulletin(LocaleController.getString(R.string.AdHidden))\n"
            "                                        .show();\n"
            "                                getMessagesController().disableAds(true);\n"
            "                            } else {\n"
            "                                ColgramUiKit.showNotice(this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                            }"
        ),
        "ChatActivity bot sponsored HideAd menu sync ColgramPremiumConfig & purge cache (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-bot-ad-hide-sync-1",
    )

    _patch_eol_variants(
        path,
        [
            (
                "                    if (getUserConfig().isPremium()) {\n"
                "                        botSponsoredMessage = null;\n"
                "                        updateTopPanel(true);\n"
                "                        BulletinFactory.of(this)\n"
                "                                .createAdReportedBulletin(LocaleController.getString(R.string.AdHidden))\n"
                "                                .show();\n"
                "                        getMessagesController().disableAds(true);\n"
                "                    } else {\n"
                "                        org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
                "                        botSponsoredMessage = null;\n"
                "                        updateTopPanel(true);\n"
                "                        ColgramUiKit.showNotice(this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
                "                    }"
            ),
        ],
        (
            "                    // colgram-cg34-bot-ad-hide-sync-2\n"
            "                    org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                    org.telegram.messenger.video.VideoAds.colgramClearCache();\n"
            "                    botSponsoredMessage = null;\n"
            "                    updateTopPanel(true);\n"
            "                    getMessagesController().colgramPurgeSponsoredAds();\n"
            "                    if (getUserConfig().isPremium()) {\n"
            "                        BulletinFactory.of(this)\n"
            "                                .createAdReportedBulletin(LocaleController.getString(R.string.AdHidden))\n"
            "                                .show();\n"
            "                        getMessagesController().disableAds(true);\n"
            "                    } else {\n"
            "                        ColgramUiKit.showNotice(this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                    }"
        ),
        "ChatActivity bot sponsored quick-close sync ColgramPremiumConfig & purge cache (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-bot-ad-hide-sync-2",
    )

    _patch_eol_variants(
        path,
        [
            (
                "    private void hideAds() {\n"
                "        if (getUserConfig().isPremium()) {\n"
                "            BulletinFactory.of(ChatActivity.this)\n"
                "                    .createAdReportedBulletin(LocaleController.getString(R.string.AdHidden))\n"
                "                    .show();\n"
                "            getMessagesController().disableAds(true);\n"
                "            removeFromSponsored(selectedObject);\n"
                "            removeMessageWithThanos(selectedObject);\n"
                "        } else {\n"
                "            org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
                "            removeFromSponsored(selectedObject);\n"
                "            removeMessageWithThanos(selectedObject);\n"
                "            ColgramUiKit.showNotice(ChatActivity.this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
                "        }\n"
                "    }"
            ),
        ],
        (
            "    private void hideAds() {\n"
            "        // colgram-cg34-hide-ads-order-and-sync\n"
            "        removeFromSponsored(selectedObject);\n"
            "        org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "        org.telegram.messenger.video.VideoAds.colgramClearCache();\n"
            "        getMessagesController().colgramPurgeSponsoredAds();\n"
            "        removeMessageWithThanos(selectedObject);\n"
            "        if (getUserConfig().isPremium()) {\n"
            "            BulletinFactory.of(ChatActivity.this)\n"
            "                    .createAdReportedBulletin(LocaleController.getString(R.string.AdHidden))\n"
            "                    .show();\n"
            "            getMessagesController().disableAds(true);\n"
            "        } else {\n"
            "            ColgramUiKit.showNotice(ChatActivity.this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "        }\n"
            "    }"
        ),
        "ChatActivity.hideAds remove before toggling flag, sync Premium, & purge all ad caches (CG34)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg34-hide-ads-order-and-sync",
    )

    # 5. loadLastUnreadMention: under Ghost Read, probe older unread mention pages (batch/offset walk)
    #    instead of wiping newMentionsCount to 0 and hiding older unread @mentions.
    _patch_eol_variants(
        path,
        [
            (
                "        } else {\n"
                "            final MessagesStorage messagesStorage = getMessagesStorage();\n"
                "            TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();\n"
                "            req.peer = getMessagesController().getInputPeer(dialog_id);\n"
                "            req.limit = 1;\n"
                "            if (isTopic) {\n"
                "                req.top_msg_id = (int) threadMessageId;\n"
                "                req.flags |= 1;\n"
                "            }\n"
                "            req.add_offset = newMentionsCount - 1;\n"
                "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                "                if (error != null || res.messages.isEmpty()) {\n"
                "                    if (res != null) {\n"
                "                        newMentionsCount = res.count;\n"
                "                    } else {\n"
                "                        newMentionsCount = 0;\n"
                "                    }\n"
                "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
                "                    if (newMentionsCount == 0) {\n"
                "                        hasAllMentionsLocal = true;\n"
                "                        showMentionDownButton(false, true);\n"
                "                    } else {\n"
                "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                "                        loadLastUnreadMention();\n"
                "                    }\n"
                "                } else {\n"
                "                    int id = res.messages.get(0).id;\n"
                "                    // colgram-cg34-skip-locally-read-mention\n"
                "                    if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
                "                            && org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
                "                                    ApplicationLoader.applicationContext, currentAccount, dialog_id, id)) {\n"
                "                        newMentionsCount = Math.max(0, newMentionsCount - 1);\n"
                "                        messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
                "                        if (newMentionsCount <= 0) {\n"
                "                            newMentionsCount = 0;\n"
                "                            hasAllMentionsLocal = true;\n"
                "                            showMentionDownButton(false, true);\n"
                "                        } else {\n"
                "                            if (sideControlsButtonsLayout != null) {\n"
                "                                sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                "                            }\n"
                "                            loadLastUnreadMention();\n"
                "                        }\n"
                "                        return;\n"
                "                    }\n"
                "                    MessageObject object = messagesDict[0].get(id);\n"
                "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
                "                    if (object != null) {\n"
                "                        object.messageOwner.media_unread = true;\n"
                "                        object.messageOwner.mentioned = true;\n"
                "                    }\n"
                "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
                "                }\n"
                "            }));\n"
                "        }\n"
                "    }"
            ),
            (
                "        } else {\n"
                "            final MessagesStorage messagesStorage = getMessagesStorage();\n"
                "            TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();\n"
                "            req.peer = getMessagesController().getInputPeer(dialog_id);\n"
                "            req.limit = 1;\n"
                "            if (isTopic) {\n"
                "                req.top_msg_id = (int) threadMessageId;\n"
                "                req.flags |= 1;\n"
                "            }\n"
                "            req.add_offset = newMentionsCount - 1;\n"
                "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                "                if (error != null || res.messages.isEmpty()) {\n"
                "                    if (res != null) {\n"
                "                        newMentionsCount = res.count;\n"
                "                    } else {\n"
                "                        newMentionsCount = 0;\n"
                "                    }\n"
                "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
                "                    if (newMentionsCount == 0) {\n"
                "                        hasAllMentionsLocal = true;\n"
                "                        showMentionDownButton(false, true);\n"
                "                    } else {\n"
                "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
                "                        loadLastUnreadMention();\n"
                "                    }\n"
                "                } else {\n"
                "                    int id = res.messages.get(0).id;\n"
                "                    MessageObject object = messagesDict[0].get(id);\n"
                "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
                "                    if (object != null) {\n"
                "                        object.messageOwner.media_unread = true;\n"
                "                        object.messageOwner.mentioned = true;\n"
                "                    }\n"
                "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
                "                }\n"
                "            }));\n"
                "        }\n"
                "    }"
            ),
        ],
        (
            "        } else {\n"
            "            final MessagesStorage messagesStorage = getMessagesStorage();\n"
            "            // colgram-cg34-skip-locally-read-mention\n"
            "            // colgram-cg41-ghost-mention-probe\n"
            "            if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
            "                colgramProbeGhostUnreadMention(messagesStorage, 0, 0);\n"
            "                return;\n"
            "            }\n"
            "            TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();\n"
            "            req.peer = getMessagesController().getInputPeer(dialog_id);\n"
            "            req.limit = 1;\n"
            "            if (isTopic) {\n"
            "                req.top_msg_id = (int) threadMessageId;\n"
            "                req.flags |= 1;\n"
            "            }\n"
            "            req.add_offset = newMentionsCount - 1;\n"
            "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
            "                if (error != null || res.messages.isEmpty()) {\n"
            "                    if (res != null) {\n"
            "                        newMentionsCount = res.count;\n"
            "                    } else {\n"
            "                        newMentionsCount = 0;\n"
            "                    }\n"
            "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
            "                    if (newMentionsCount == 0) {\n"
            "                        hasAllMentionsLocal = true;\n"
            "                        showMentionDownButton(false, true);\n"
            "                    } else {\n"
            "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
            "                        loadLastUnreadMention();\n"
            "                    }\n"
            "                } else {\n"
            "                    int id = res.messages.get(0).id;\n"
            "                    MessageObject object = messagesDict[0].get(id);\n"
            "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
            "                    if (object != null) {\n"
            "                        object.messageOwner.media_unread = true;\n"
            "                        object.messageOwner.mentioned = true;\n"
            "                    }\n"
            "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
            "                }\n"
            "            }));\n"
            "        }\n"
            "    }\n\n"
            "    private void colgramProbeGhostUnreadMention(final MessagesStorage messagesStorage, final int probeOffsetId, final int pagesWalked) {\n"
            "        if (finishing || getParentActivity() == null) {\n"
            "            return;\n"
            "        }\n"
            "        final int batchLimit = 20;\n"
            "        TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();\n"
            "        req.peer = getMessagesController().getInputPeer(dialog_id);\n"
            "        req.offset_id = probeOffsetId;\n"
            "        req.add_offset = 0;\n"
            "        req.limit = batchLimit;\n"
            "        if (isTopic) {\n"
            "            req.top_msg_id = (int) threadMessageId;\n"
            "            req.flags |= 1;\n"
            "        }\n"
            "        getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "            if (finishing || getParentActivity() == null) {\n"
            "                return;\n"
            "            }\n"
            "            if (error != null || !(response instanceof TLRPC.messages_Messages)) {\n"
            "                return;\n"
            "            }\n"
            "            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
            "            if (res.messages == null || res.messages.isEmpty()) {\n"
            "                newMentionsCount = 0;\n"
            "                hasAllMentionsLocal = true;\n"
            "                messagesStorage.resetMentionsCount(dialog_id, getTopicId(), 0);\n"
            "                showMentionDownButton(false, true);\n"
            "                return;\n"
            "            }\n"
            "            int targetId = 0;\n"
            "            int oldestId = Integer.MAX_VALUE;\n"
            "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
            "                TLRPC.Message m = res.messages.get(i);\n"
            "                if (m == null || m.id <= 0) continue;\n"
            "                if (m.id < oldestId) oldestId = m.id;\n"
            "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
            "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
            "                    targetId = m.id;\n"
            "                }\n"
            "            }\n"
            "            if (targetId > 0) {\n"
            "                MessageObject object = messagesDict[0].get(targetId);\n"
            "                messagesStorage.markMessageAsMention(dialog_id, targetId);\n"
            "                if (object != null) {\n"
            "                    object.messageOwner.media_unread = true;\n"
            "                    object.messageOwner.mentioned = true;\n"
            "                }\n"
            "                scrollToMessageId(targetId, 0, false, 0, true, 0);\n"
            "                return;\n"
            "            }\n"
            "            if (res.messages.size() >= batchLimit && oldestId < Integer.MAX_VALUE && oldestId > 0 && pagesWalked < 10) {\n"
            "                colgramProbeGhostUnreadMention(messagesStorage, oldestId, pagesWalked + 1);\n"
            "                return;\n"
            "            }\n"
            "            newMentionsCount = 0;\n"
            "            hasAllMentionsLocal = true;\n"
            "            messagesStorage.resetMentionsCount(dialog_id, getTopicId(), 0);\n"
            "            showMentionDownButton(false, true);\n"
            "        }));\n"
            "    }"
        ),
        "ChatActivity.loadLastUnreadMention probe older unread mentions under Ghost Mode instead of wiping count (CG34+CG41)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg41-ghost-mention-probe",
    )


def apply(repo_path: str, eol_patch_fn=None) -> None:
    """Apply all CG34 Messaging, Anti-Delete, Ghost Read/Mentions, and Ad-Blocker patches idempotently."""
    _patch_application_loader(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_video_ads(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_messages_controller(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_messages_storage(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_chat_message_cell(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_chat_activity(repo_path, eol_patch_fn=eol_patch_fn)


def apply_cg34_msg_adblock_patches(repo_path: str, patch_file_eol=None) -> None:
    """Alias matching cg30_* naming convention."""
    apply(repo_path, eol_patch_fn=patch_file_eol)

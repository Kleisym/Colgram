# -*- coding: utf-8 -*-
"""CG83 patch module: chat-open deadlocks, avatar infinite-load, and weak-internet resilience.

Applies 2-pass idempotent, EOL-preserving patches to Telegram-Src while keeping every
existing CG36/CG43/CG46/CG69/CG70/CG74/CG82 marker and locked constant intact:
  Track 1 (Chat-Open & Navigation):
    - ChatActivity.colgramStartSafeChannelAccessResolve(): getChatSync -> getChat (storageQueue self-deadlock).
    - MessagesStorage.java: re-entrancy guards in getChatSync, getUserSync, getChannelPtsSync, getDialogReadMax.
    - ChatActivity.didReceivedNotification(): keep colgram-cg46-chat-notif-detached-guard, do not drop
      data-load notifications when !finishing; only gate updateInterfaces on fragmentView == null.
    - ChatActivity.colgramResolveChannelAccessHashFromNetwork(): allow local SQLite firstLoadMessages()
      fallback when access_hash resolution fails instead of leaving the chat permanently empty.
  Track 2 (Avatar Infinite-Load & Never-Load):
    - ImageReceiver.java: reset canceledLoading = false in setImage() and setImageBitmapByKey().
    - ImageLoader.java: include isPeerAvatar || img.size <= 0 in retryCacheType; set
      colgramMarkFailedOnClear = true on both live-peer-change early clear paths.
    - FileLoader.java: promote cacheType 0 -> 1 for photoPeer / TL_inputPeerPhotoFileLocation.
    - FileLoaderPriorityQueue.java: extend anti-LIFO FIFO protection to PRIORITY_VALUE_AVATAR.
    - FileLoadOperation.java: Java-side stall watchdog (20s / 35s slow) for small/avatar/thumb downloads
      to recover from prebuilt libtmessages.49.so cross-DC ConnectionTypeDownload hangs; recover zero
      datacenterId from live peer photo; suppress Wi-Fi parallel burst & byte-budget when slow.
    - FileRefController.java: direct TL_channels_getChannels / TL_messages_getChats refresh for
      "avatar_-chatId"; peer-photo replacement support in TL_messages_chats and messages_Messages.
    - ProfileActivity.java: fix null videoLocation on Wi-Fi non-video chat/channel avatars.
    - ProfileGalleryView.java & AvatarPreviewer.java: observe fileLoadFailed and stop spinning forever.
    - MessagesController.java: snapshot old chat on fromCache=true in putChats() so min->full upgrades
      fire UPDATE_MASK_CHAT_AVATAR.
  Track 3 (Weak / High-RTT App Layer):
    - MessagesController.java: extend getDifference watchdog up to 120s while Main-DC RX is alive.
    - ApplicationLoader.java: augment isConnectionSlow() with NetworkCapabilities bandwidth and measured RTT.
    - ConnectionsManager.java: widen ResolveHostByNameTask HTTP fallback connect/read timeouts.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_norm(path: str, norm: str, eol: str) -> bool:
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(norm.replace("\n", eol))
    return True


def _patch_once(
    path: str,
    targets: Sequence[str],
    replacement: str,
    description: str,
    marker: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, targets[0], replacement, description))
        raise FileNotFoundError(f"Missing target for {description}: {path}")
    norm, eol = _read_norm(path)
    if marker in norm:
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    _repl_n = replacement.replace("\r\n", "\n")
    for tgt in targets:
        tgt_n = tgt.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, tgt_n, _repl_n)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, description))
            updated = norm.replace(m_old, m_new, 1)
            return _write_norm(path, updated, eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, targets[0], replacement, description))
    raise RuntimeError(f"CG83 patch anchor missed: {description} in {path}")


def _java(repo_path: str, *parts: str) -> str:
    return os.path.join(repo_path, "TMessagesProj", "src", "main", "java", *parts)


def _patch_chat_activity(repo_path: str, eol_patch_fn=None) -> int:
    path = _java(repo_path, "org", "telegram", "ui", "ChatActivity.java")
    changed = 0

    if _patch_once(
        path,
        [
            "        getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
            "            final TLRPC.Chat dbChat = getMessagesStorage().getChatSync(chatId);",
        ],
        "        getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
        "            // colgram-cg83-no-storagequeue-self-deadlock\n"
        "            final TLRPC.Chat dbChat = getMessagesStorage().getChat(chatId);",
        "ChatActivity.colgramStartSafeChannelAccessResolve avoid storageQueue self-deadlock (CG83)",
        marker="colgram-cg83-no-storagequeue-self-deadlock",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        // colgram-cg46-chat-notif-detached-guard\n"
            "        if ((finishing || fragmentView == null) && (id == NotificationCenter.didReceiveNewMessages\n"
            "                || id == NotificationCenter.messagesDidLoad\n"
            "                || id == NotificationCenter.updateInterfaces\n"
            "                || id == NotificationCenter.chatInfoDidLoad\n"
            "                || id == NotificationCenter.userInfoDidLoad\n"
            "                || id == NotificationCenter.pinnedInfoDidLoad)) {\n"
            "            return;\n"
            "        }",
        ],
        "        // colgram-cg46-chat-notif-detached-guard\n"
        "        // colgram-cg83-allow-detached-data-notifs\n"
        "        if (finishing && (id == NotificationCenter.didReceiveNewMessages\n"
        "                || id == NotificationCenter.messagesDidLoad\n"
        "                || id == NotificationCenter.updateInterfaces\n"
        "                || id == NotificationCenter.chatInfoDidLoad\n"
        "                || id == NotificationCenter.userInfoDidLoad\n"
        "                || id == NotificationCenter.pinnedInfoDidLoad)) {\n"
        "            return;\n"
        "        }\n"
        "        if (fragmentView == null && id == NotificationCenter.updateInterfaces) {\n"
        "            return;\n"
        "        }",
        "ChatActivity.didReceivedNotification allow detached data-load notifications (CG83)",
        marker="colgram-cg83-allow-detached-data-notifs",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                } else if (error != null && (\"USERNAME_NOT_OCCUPIED\".equals(error.text) || \"USERNAME_INVALID\".equals(error.text) || \"CHANNEL_PRIVATE\".equals(error.text))) {\n"
            "                    colgramAwaitingChannelAccessHash = false;\n"
            "                    colgramRetryChannelResolveOnConnect = false;\n"
            "                    colgramExitShimmerCap();\n"
            "                } else {",
        ],
        "                } else if (error != null && (\"USERNAME_NOT_OCCUPIED\".equals(error.text) || \"USERNAME_INVALID\".equals(error.text) || \"CHANNEL_PRIVATE\".equals(error.text))) {\n"
        "                    colgramAwaitingChannelAccessHash = false;\n"
        "                    colgramRetryChannelResolveOnConnect = false;\n"
        "                    // colgram-cg83-channel-resolve-local-fallback\n"
        "                    if (messages.isEmpty() && !forceHistoryEmpty) {\n"
        "                        firstMessagesLoaded = false;\n"
        "                        firstLoadMessages();\n"
        "                    }\n"
        "                    colgramExitShimmerCap();\n"
        "                } else {",
        "ChatActivity.colgramResolveChannelAccessHashFromNetwork local fallback on username error (CG83)",
        marker="colgram-cg83-channel-resolve-local-fallback",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                } else if (error != null && (\"CHANNEL_INVALID\".equals(error.text) || \"CHANNEL_PRIVATE\".equals(error.text))) {\n"
            "                    colgramAwaitingChannelAccessHash = false;\n"
            "                    colgramRetryChannelResolveOnConnect = false;\n"
            "                    colgramExitShimmerCap();\n"
            "                } else {",
        ],
        "                } else if (error != null && (\"CHANNEL_INVALID\".equals(error.text) || \"CHANNEL_PRIVATE\".equals(error.text))) {\n"
        "                    colgramAwaitingChannelAccessHash = false;\n"
        "                    colgramRetryChannelResolveOnConnect = false;\n"
        "                    // colgram-cg83-channel-resolve-local-fallback-ch\n"
        "                    if (messages.isEmpty() && !forceHistoryEmpty) {\n"
        "                        firstMessagesLoaded = false;\n"
        "                        firstLoadMessages();\n"
        "                    }\n"
        "                    colgramExitShimmerCap();\n"
        "                } else {",
        "ChatActivity.colgramResolveChannelAccessHashFromNetwork local fallback on channel error (CG83)",
        marker="colgram-cg83-channel-resolve-local-fallback-ch",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        colgramAwaitingChannelAccessHash = false;\n"
            "        colgramRetryChannelResolveOnConnect = false;\n"
            "        // colgram-cg54-hash-missing-exit\n"
            "        colgramExitShimmerCap();",
        ],
        "        colgramAwaitingChannelAccessHash = false;\n"
        "        colgramRetryChannelResolveOnConnect = false;\n"
        "        // colgram-cg54-hash-missing-exit\n"
        "        // colgram-cg83-channel-resolve-local-fallback-missing\n"
        "        if (messages.isEmpty() && !forceHistoryEmpty) {\n"
        "            firstMessagesLoaded = false;\n"
        "            firstLoadMessages();\n"
        "        }\n"
        "        colgramExitShimmerCap();",
        "ChatActivity.colgramResolveChannelAccessHashFromNetwork local fallback when hash missing (CG83)",
        marker="colgram-cg83-channel-resolve-local-fallback-missing",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (resolved != null) {\n"
            "                    colgramChannelResolveRetryCount = 0;\n"
            "                    colgramFinishSafeChannelAccessResolve(resolved);\n"
            "                } else {\n"
            "                    colgramAwaitingChannelAccessHash = false;\n"
            "                    colgramRetryChannelResolveOnConnect = false;\n"
            "                    colgramExitShimmerCap();\n"
            "                }",
        ],
        "                if (resolved != null) {\n"
        "                    colgramChannelResolveRetryCount = 0;\n"
        "                    colgramFinishSafeChannelAccessResolve(resolved);\n"
        "                } else {\n"
        "                    colgramAwaitingChannelAccessHash = false;\n"
        "                    colgramRetryChannelResolveOnConnect = false;\n"
        "                    // colgram-cg83-channel-resolve-local-fallback-pd\n"
        "                    if (messages.isEmpty() && !forceHistoryEmpty) {\n"
        "                        firstMessagesLoaded = false;\n"
        "                        firstLoadMessages();\n"
        "                    }\n"
        "                    colgramExitShimmerCap();\n"
        "                }",
        "ChatActivity.colgramResolveChannelAccessHashFromNetwork local fallback on peerDialogs miss (CG83)",
        marker="colgram-cg83-channel-resolve-local-fallback-pd",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_messages_storage(repo_path: str, eol_patch_fn=None) -> int:
    path = _java(repo_path, "org", "telegram", "messenger", "MessagesStorage.java")
    changed = 0

    if _patch_once(
        path,
        [
            "    public int getDialogReadMax(boolean outbox, long dialog_id) {\n"
            "        CountDownLatch countDownLatch = new CountDownLatch(1);",
        ],
        "    public int getDialogReadMax(boolean outbox, long dialog_id) {\n"
        "        // colgram-cg83-storage-sync-reentrant-readmax\n"
        "        if (Thread.currentThread() == storageQueue) {\n"
        "            return getDialogReadMaxSync(outbox, dialog_id);\n"
        "        }\n"
        "        CountDownLatch countDownLatch = new CountDownLatch(1);",
        "MessagesStorage.getDialogReadMax storageQueue re-entrancy guard (CG83)",
        marker="colgram-cg83-storage-sync-reentrant-readmax",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    public int getChannelPtsSync(long channelId) {\n"
            "        CountDownLatch countDownLatch = new CountDownLatch(1);\n"
            "        Integer[] pts = new Integer[]{0};\n"
            "        storageQueue.postRunnable(() -> {\n"
            "            SQLiteCursor cursor = null;\n"
            "            try {\n"
            "                cursor = database.queryFinalized(\"SELECT pts FROM dialogs WHERE did = \" + (-channelId));\n"
            "                if (cursor.next()) {\n"
            "                    pts[0] = cursor.intValue(0);\n"
            "                }\n"
            "            } catch (Exception e) {\n"
            "                checkSQLException(e);\n"
            "            } finally {\n"
            "                if (cursor != null) {\n"
            "                    cursor.dispose();\n"
            "                }\n"
            "            }\n"
            "            try {\n"
            "                countDownLatch.countDown();\n"
            "            } catch (Exception e) {\n"
            "                checkSQLException(e);\n"
            "            }\n"
            "        });\n"
            "        try {\n"
            "            countDownLatch.await();\n"
            "        } catch (Exception e) {\n"
            "            checkSQLException(e);\n"
            "        }\n"
            "        return pts[0];\n"
            "    }",
        ],
        "    private int colgramGetChannelPtsInternal(long channelId) {\n"
        "        int pts = 0;\n"
        "        SQLiteCursor cursor = null;\n"
        "        try {\n"
        "            cursor = database.queryFinalized(\"SELECT pts FROM dialogs WHERE did = \" + (-channelId));\n"
        "            if (cursor.next()) {\n"
        "                pts = cursor.intValue(0);\n"
        "            }\n"
        "        } catch (Exception e) {\n"
        "            checkSQLException(e);\n"
        "        } finally {\n"
        "            if (cursor != null) {\n"
        "                cursor.dispose();\n"
        "            }\n"
        "        }\n"
        "        return pts;\n"
        "    }\n\n"
        "    public int getChannelPtsSync(long channelId) {\n"
        "        // colgram-cg83-storage-sync-reentrant-pts\n"
        "        if (Thread.currentThread() == storageQueue) {\n"
        "            return colgramGetChannelPtsInternal(channelId);\n"
        "        }\n"
        "        CountDownLatch countDownLatch = new CountDownLatch(1);\n"
        "        Integer[] pts = new Integer[]{0};\n"
        "        storageQueue.postRunnable(() -> {\n"
        "            pts[0] = colgramGetChannelPtsInternal(channelId);\n"
        "            try {\n"
        "                countDownLatch.countDown();\n"
        "            } catch (Exception e) {\n"
        "                checkSQLException(e);\n"
        "            }\n"
        "        });\n"
        "        try {\n"
        "            countDownLatch.await();\n"
        "        } catch (Exception e) {\n"
        "            checkSQLException(e);\n"
        "        }\n"
        "        return pts[0];\n"
        "    }",
        "MessagesStorage.getChannelPtsSync storageQueue re-entrancy guard (CG83)",
        marker="colgram-cg83-storage-sync-reentrant-pts",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    public TLRPC.User getUserSync(long userId) {\n"
            "        CountDownLatch countDownLatch = new CountDownLatch(1);",
        ],
        "    public TLRPC.User getUserSync(long userId) {\n"
        "        // colgram-cg83-storage-sync-reentrant-user\n"
        "        if (Thread.currentThread() == storageQueue) {\n"
        "            return getUser(userId);\n"
        "        }\n"
        "        CountDownLatch countDownLatch = new CountDownLatch(1);",
        "MessagesStorage.getUserSync storageQueue re-entrancy guard (CG83)",
        marker="colgram-cg83-storage-sync-reentrant-user",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    public TLRPC.Chat getChatSync(long chatId) {\n"
            "        CountDownLatch countDownLatch = new CountDownLatch(1);",
        ],
        "    public TLRPC.Chat getChatSync(long chatId) {\n"
        "        // colgram-cg83-storage-sync-reentrant-chat\n"
        "        if (Thread.currentThread() == storageQueue) {\n"
        "            return getChat(chatId);\n"
        "        }\n"
        "        CountDownLatch countDownLatch = new CountDownLatch(1);",
        "MessagesStorage.getChatSync storageQueue re-entrancy guard (CG83)",
        marker="colgram-cg83-storage-sync-reentrant-chat",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_avatar_pipeline(repo_path: str, eol_patch_fn=None) -> int:
    changed = 0

    # ImageReceiver.java: reset canceledLoading = false on retry/setImage & setImageBitmapByKey
    ir_path = _java(repo_path, "org", "telegram", "messenger", "ImageReceiver.java")
    if _patch_once(
        ir_path,
        [
            "            if (!canceledLoading) {\n"
            "                return;\n"
            "            }\n"
            "        }\n\n"
            "        ImageLocation strippedLoc;",
        ],
        "            if (!canceledLoading) {\n"
        "                return;\n"
        "            }\n"
        "            canceledLoading = false; // colgram-cg83-reset-canceled-loading\n"
        "        }\n\n"
        "        ImageLocation strippedLoc;",
        "ImageReceiver.setImage reset canceledLoading when restarting load (CG83)",
        marker="colgram-cg83-reset-canceled-loading",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        ir_path,
        [
            "            currentImageDrawable = drawable;\n\n"
            "            if (drawable instanceof ExtendedBitmapDrawable) {",
        ],
        "            currentImageDrawable = drawable;\n"
        "            canceledLoading = false; // colgram-cg83-reset-canceled-loading-bmp\n\n"
        "            if (drawable instanceof ExtendedBitmapDrawable) {",
        "ImageReceiver.setImageBitmapByKey reset canceledLoading on image bitmap (CG83)",
        marker="colgram-cg83-reset-canceled-loading-bmp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        ir_path,
        [
            "        } else if (type == TYPE_MEDIA) {\n"
            "            if (!key.equals(currentMediaKey)) {\n"
            "                return false;\n"
            "            }\n"
            "            if (delegate != null) {",
        ],
        "        } else if (type == TYPE_MEDIA) {\n"
        "            if (!key.equals(currentMediaKey)) {\n"
        "                return false;\n"
        "            }\n"
        "            canceledLoading = false; // colgram-cg83-reset-canceled-loading-media\n"
        "            if (delegate != null) {",
        "ImageReceiver.setImageBitmapByKey reset canceledLoading on media bitmap (CG83)",
        marker="colgram-cg83-reset-canceled-loading-media",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # ImageLoader.java: fix retryCacheType + mark failed on both live-peer-change early clears
    il_path = _java(repo_path, "org", "telegram", "messenger", "ImageLoader.java")
    if _patch_once(
        il_path,
        [
            "                final int retryCacheType = (img.cacheType == 0 && img.imageLocation.key != null) ? 1 : img.cacheType;",
        ],
        "                final int retryCacheType = (img.cacheType == 0 && (isPeerAvatar || img.size <= 0 || img.imageLocation.key != null)) ? 1 : img.cacheType; // colgram-cg83-avatar-retry-cache-dir",
        "ImageLoader.fileDidFailedLoad route peer avatar retries to Cache dir (CG83)",
        marker="colgram-cg83-avatar-retry-cache-dir",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        il_path,
        [
            "                                    img.setImageAndClear(null, null);\n"
            "                                    AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR));",
        ],
        "                                    img.colgramMarkFailedOnClear = true; // colgram-cg83-mark-failed-user-change\n"
        "                                    img.setImageAndClear(null, null);\n"
        "                                    AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR));",
        "ImageLoader.fileDidFailedLoad mark failed on live user photo change (CG83)",
        marker="colgram-cg83-mark-failed-user-change",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        il_path,
        [
            "                                        img.setImageAndClear(null, null);\n"
            "                                        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT_AVATAR));",
        ],
        "                                        img.colgramMarkFailedOnClear = true; // colgram-cg83-mark-failed-chat-change\n"
        "                                        img.setImageAndClear(null, null);\n"
        "                                        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT_AVATAR));",
        "ImageLoader.fileDidFailedLoad mark failed on live chat photo change (CG83)",
        marker="colgram-cg83-mark-failed-chat-change",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # FileLoader.java: always place peer avatars in Cache/ (cacheType = 1)
    fl_path = _java(repo_path, "org", "telegram", "messenger", "FileLoader.java")
    if _patch_once(
        fl_path,
        [
            "        // colgram-cg83-peer-avatar-cache-dir\n"
            "        if (cacheType == 0 && (imageLocation.isEncrypted() || imageLocation.photoSize != null && imageLocation.getSize() == 0 || imageLocation.photoPeer != null || imageLocation.location instanceof TLRPC.TL_inputPeerPhotoFileLocation)) {\n"
            "            cacheType = 1;\n"
            "        }",
            "        if (cacheType == 0 && (imageLocation.isEncrypted() || imageLocation.photoSize != null && imageLocation.getSize() == 0)) {\n"
            "            cacheType = 1;\n"
            "        }",
        ],
        "        // colgram-cg83-peer-avatar-cache-dir-v2\n"
        "        if (cacheType == 0 && (imageLocation.isEncrypted() || imageLocation.photoSize != null && imageLocation.getSize() == 0 || imageLocation.photoPeer != null)) {\n"
        "            cacheType = 1;\n"
        "        }",
        "FileLoader.loadFile promote peer avatars to cacheType=1 (CG83)",
        marker="colgram-cg83-peer-avatar-cache-dir-v2",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # FileLoaderPriorityQueue.java: extend anti-LIFO FIFO protection to PRIORITY_VALUE_AVATAR
    pq_path = _java(repo_path, "org", "telegram", "messenger", "FileLoaderPriorityQueue.java")
    if _patch_once(
        pq_path,
        [
            "        final boolean opInMaxBand = !operation.wasStarted() && opPriority >= PRIORITY_VALUE_MAX && opPriority < PRIORITY_VALUE_AVATAR; // colgram-cg74-no-lifo-max-thrash\n"
            "        for (int i = 0; i < allOperations.size(); i++) {\n"
            "            final FileLoadOperation existing = allOperations.get(i);\n"
            "            final int existingPriority = existing.getPriority();\n"
            "            if (opInMaxBand && existingPriority >= PRIORITY_VALUE_MAX && existingPriority < PRIORITY_VALUE_AVATAR && existing.wasStarted()) {",
        ],
        "        final boolean opInMaxBand = !operation.wasStarted() && opPriority >= PRIORITY_VALUE_MAX; // colgram-cg74-no-lifo-max-thrash colgram-cg83-avatar-fifo-no-preempt\n"
        "        for (int i = 0; i < allOperations.size(); i++) {\n"
        "            final FileLoadOperation existing = allOperations.get(i);\n"
        "            final int existingPriority = existing.getPriority();\n"
        "            if (opInMaxBand && existingPriority >= PRIORITY_VALUE_MAX && existing.wasStarted()) {",
        "FileLoaderPriorityQueue protect PRIORITY_VALUE_AVATAR from LIFO preemption (CG83)",
        marker="colgram-cg83-avatar-fifo-no-preempt",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # FileLoadOperation.java: slow-net cap, zero-DC avatar recovery, Java-side stall watchdog
    flo_path = _java(repo_path, "org", "telegram", "messenger", "FileLoadOperation.java")
    _flo_has_max_cdn = os.path.isfile(flo_path) and "maxCdnParts =" in open(flo_path, "r", encoding="utf-8", errors="ignore").read()
    if _patch_once(
        flo_path,
        [
            "        } else if (!colgramWifi && colgramSmartOrUltraCell && !forceSmallChunk && !isSmallOrThumbOrAvatar) { // colgram-cg69-avatar-small-chunk\n"
            "            downloadChunkSize = 1024 * 64;\n"
            "            downloadChunkSizeBig = 1024 * 128;\n"
            "            maxDownloadRequests = 2;\n"
            "            maxDownloadRequestsBig = 2;\n"
            "            maxDownloadRequestsAnimation = 2;\n"
            "        }\n"
            "        maxCdnParts = (int) (FileLoader.DEFAULT_MAX_FILE_SIZE / downloadChunkSizeBig);",
            "        if (isStory && !isSmallOrThumbOrAvatar && colgramWifi) {",
        ],
        (
            "        } else if (!colgramWifi && colgramSmartOrUltraCell && !forceSmallChunk && !isSmallOrThumbOrAvatar) { // colgram-cg69-avatar-small-chunk\n"
            "            downloadChunkSize = 1024 * 64;\n"
            "            downloadChunkSizeBig = 1024 * 128;\n"
            "            maxDownloadRequests = 2;\n"
            "            maxDownloadRequestsBig = 2;\n"
            "            maxDownloadRequestsAnimation = 2;\n"
            "        }\n"
            "        // colgram-cg83-slow-net-params-cap\n"
            "        if (ApplicationLoader.isConnectionSlow() && !forceSmallChunk && !isSmallOrThumbOrAvatar) {\n"
            "            downloadChunkSize = Math.min(downloadChunkSize, 1024 * 64);\n"
            "            downloadChunkSizeBig = Math.min(downloadChunkSizeBig, 1024 * 128);\n"
            "            maxDownloadRequests = Math.min(maxDownloadRequests, 2);\n"
            "            maxDownloadRequestsBig = Math.min(maxDownloadRequestsBig, 2);\n"
            "            maxDownloadRequestsAnimation = Math.min(maxDownloadRequestsAnimation, 2);\n"
            "        }\n"
            "        maxCdnParts = (int) (FileLoader.DEFAULT_MAX_FILE_SIZE / downloadChunkSizeBig);"
            if _flo_has_max_cdn
            else "        // colgram-cg83-slow-net-params-cap\n"
            "        if (ApplicationLoader.isConnectionSlow() && !forceSmallChunk && !isSmallOrThumbOrAvatar) {\n"
            "            downloadChunkSize = Math.min(downloadChunkSize, 1024 * 64);\n"
            "            downloadChunkSizeBig = Math.min(downloadChunkSizeBig, 1024 * 128);\n"
            "            maxDownloadRequests = Math.min(maxDownloadRequests, 2);\n"
            "            maxDownloadRequestsBig = Math.min(maxDownloadRequestsBig, 2);\n"
            "            maxDownloadRequestsAnimation = Math.min(maxDownloadRequestsAnimation, 2);\n"
            "        }\n"
            "        if (isStory && !isSmallOrThumbOrAvatar && colgramWifi) {"
        ),

        "FileLoadOperation.updateParams cap parallel burst on slow Wi-Fi/cellular (CG83)",
        marker="colgram-cg83-slow-net-params-cap",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "        if (colgramSmallOrThumbOrAvatar) {\n"
            "            useDownloadByteBudget = false;\n"
            "            downloadConnectionsCount = 2;\n"
            "            if (currentMaxDownloadRequests > 2) {\n"
            "                currentMaxDownloadRequests = 2;\n"
            "            }\n"
            "            return;\n"
            "        }",
        ],
        "        // colgram-cg83-slow-net-byte-budget\n"
        "        if (colgramSmallOrThumbOrAvatar || ApplicationLoader.isConnectionSlow()) {\n"
        "            useDownloadByteBudget = false;\n"
        "            downloadConnectionsCount = ApplicationLoader.isConnectionSlow() ? 1 : 2;\n"
        "            if (currentMaxDownloadRequests > 2) {\n"
        "                currentMaxDownloadRequests = 2;\n"
        "            }\n"
        "            return;\n"
        "        }",
        "FileLoadOperation.updateDownloadByteBudget disable parallel byte budget on slow net (CG83)",
        marker="colgram-cg83-slow-net-byte-budget",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "        // colgram-cg83-recover-zero-dc-avatar\n"
            "        if (datacenterId == 0 && imageLocation.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && imageLocation.photoPeer != null) {",
            "        initialDatacenterId = datacenterId = imageLocation.dc_id;\n"
            "        currentType = ConnectionsManager.FileTypePhoto;",
        ],
        "        // colgram-cg83-recover-zero-dc-avatar-v2\n"
        "        if (datacenterId == 0 && location instanceof TLRPC.TL_inputPeerPhotoFileLocation && imageLocation.photoPeer != null) {"
        if "colgram-cg83-recover-zero-dc-avatar\n" in _read_norm(flo_path)[0]
        else (
            "        initialDatacenterId = datacenterId = imageLocation.dc_id;\n"
            "        // colgram-cg83-recover-zero-dc-avatar-v2\n"
            "        if (datacenterId == 0 && location instanceof TLRPC.TL_inputPeerPhotoFileLocation && imageLocation.photoPeer != null) {\n"
            "            try {\n"
            "                TLRPC.InputPeer colgramPeer = imageLocation.photoPeer;\n"
            "                boolean colgramBig = imageLocation.photoPeerType == ImageLocation.TYPE_BIG;\n"
            "                MessagesController colgramMc = MessagesController.getInstance(currentAccount);\n"
            "                long colgramUid = colgramPeer instanceof TLRPC.TL_inputPeerSelf ? UserConfig.getInstance(currentAccount).getClientUserId() : colgramPeer.user_id;\n"
            "                int colgramLiveDc = 0;\n"
            "                if (colgramUid != 0) {\n"
            "                    TLRPC.User colgramU = colgramMc.getUser(colgramUid);\n"
            "                    if (colgramU != null && colgramU.photo != null && !(colgramU.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) {\n"
            "                        colgramLiveDc = colgramU.photo.dc_id != 0 ? colgramU.photo.dc_id : ((colgramBig ? colgramU.photo.photo_big : colgramU.photo.photo_small) != null ? (colgramBig ? colgramU.photo.photo_big : colgramU.photo.photo_small).dc_id : 0);\n"
            "                    }\n"
            "                } else {\n"
            "                    long colgramCid = colgramPeer.channel_id != 0 ? colgramPeer.channel_id : colgramPeer.chat_id;\n"
            "                    if (colgramCid != 0) {\n"
            "                        TLRPC.Chat colgramC = colgramMc.getChat(colgramCid);\n"
            "                        if (colgramC != null && colgramC.photo != null && !(colgramC.photo instanceof TLRPC.TL_chatPhotoEmpty)) {\n"
            "                            colgramLiveDc = colgramC.photo.dc_id != 0 ? colgramC.photo.dc_id : ((colgramBig ? colgramC.photo.photo_big : colgramC.photo.photo_small) != null ? (colgramBig ? colgramC.photo.photo_big : colgramC.photo.photo_small).dc_id : 0);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                if (colgramLiveDc > 0) {\n"
            "                    initialDatacenterId = datacenterId = colgramLiveDc;\n"
            "                }\n"
            "            } catch (Throwable ignored) {}\n"
            "        }\n"
            "        currentType = ConnectionsManager.FileTypePhoto;"
        ),
        "FileLoadOperation recover zero datacenterId from live peer photo (CG83)",
        marker="colgram-cg83-recover-zero-dc-avatar-v2",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "        paused = true;\n"
            "        speedStartTime = 0;\n"
            "        Utilities.stageQueue.postRunnable(() -> {",
        ],
        "        paused = true;\n"
        "        speedStartTime = 0;\n"
        "        Utilities.stageQueue.postRunnable(() -> {\n"
        "            colgramCancelStallWatchdog();",
        "FileLoadOperation.pause cancel stall watchdog (CG83)",
        marker="colgramCancelStallWatchdog();",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "    private void cancelOnStage(boolean deleteFiles) {\n"
            "        if (state != stateFinished && state != stateFailed) {",
        ],
        "    private void cancelOnStage(boolean deleteFiles) {\n"
        "        colgramCancelStallWatchdog(); // colgram-cg83-watchdog-cancel\n"
        "        if (state != stateFinished && state != stateFailed) {",
        "FileLoadOperation.cancelOnStage cancel stall watchdog (CG83)",
        marker="colgram-cg83-watchdog-cancel",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "    private void cleanup() {\n"
            "        try {",
        ],
        "    private void cleanup() {\n"
        "        colgramCancelStallWatchdog(); // colgram-cg83-watchdog-cleanup\n"
        "        try {",
        "FileLoadOperation.cleanup cancel stall watchdog (CG83)",
        marker="colgram-cg83-watchdog-cleanup",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "            final int requestToken = requestInfo.requestToken = ConnectionsManager.getInstance(currentAccount).sendRequestSync(request, (response, error) -> {\n"
            "                if (requestInfo.cancelled) {",
        ],
        "            final int requestToken = requestInfo.requestToken = ConnectionsManager.getInstance(currentAccount).sendRequestSync(request, (response, error) -> {\n"
        "                colgramCancelStallWatchdog(); // colgram-cg83-watchdog-on-reply\n"
        "                if (requestInfo.cancelled) {",
        "FileLoadOperation.startDownloadRequest cancel stall watchdog on reply (CG83)",
        marker="colgram-cg83-watchdog-on-reply",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "            AndroidUtilities.runOnUIThread(() -> uiRequestTokens.add(requestToken));\n"
            "            requestsCount++;\n"
            "            if (downloadRequestPacer != null) {",
        ],
        "            AndroidUtilities.runOnUIThread(() -> uiRequestTokens.add(requestToken));\n"
        "            requestsCount++;\n"
        "            if (colgramIsSmallAvatarOrThumb()) {\n"
        "                colgramArmStallWatchdog();\n"
        "            }\n"
        "            if (downloadRequestPacer != null) {",
        "FileLoadOperation.startDownloadRequest arm stall watchdog for small/avatar downloads (CG83)",
        marker="colgramArmStallWatchdog();",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        flo_path,
        [
            "    public void setDelegate(FileLoadOperationDelegate delegate) {\n"
            "        this.delegate = delegate;\n"
            "    }",
        ],
        "    // colgram-cg83-small-download-stall-watchdog\n"
        "    private Runnable colgramStallWatchdog;\n"
        "    private static final java.util.concurrent.ConcurrentHashMap<Integer, Long> colgramLastDcDiscardAtMs = new java.util.concurrent.ConcurrentHashMap<>();\n\n"
        "    private boolean colgramIsSmallAvatarOrThumb() {\n"
        "        return location instanceof TLRPC.TL_inputPeerPhotoFileLocation\n"
        "                || location instanceof TLRPC.TL_inputStickerSetThumb\n"
        "                || (totalBytesCount > 0L && totalBytesCount <= 256L * 1024L);\n"
        "    }\n\n"
        "    private void colgramCancelStallWatchdog() {\n"
        "        if (colgramStallWatchdog != null) {\n"
        "            Utilities.stageQueue.cancelRunnable(colgramStallWatchdog);\n"
        "            colgramStallWatchdog = null;\n"
        "        }\n"
        "    }\n\n"
        "    private void colgramArmStallWatchdog() {\n"
        "        colgramCancelStallWatchdog();\n"
        "        if (state != stateDownloading || !colgramIsSmallAvatarOrThumb()) {\n"
        "            return;\n"
        "        }\n"
        "        final long timeoutMs = ApplicationLoader.isConnectionSlow() ? 35_000L : 20_000L;\n"
        "        final Runnable watchdog = () -> {\n"
        "            colgramStallWatchdog = null;\n"
        "            if (state != stateDownloading || paused || requestingReference || requestInfos == null || requestInfos.isEmpty()) {\n"
        "                return;\n"
        "            }\n"
        "            final int dc = isCdn ? cdnDatacenterId : this.datacenterId;\n"
        "            for (int i = 0; i < requestInfos.size(); i++) {\n"
        "                RequestInfo info = requestInfos.get(i);\n"
        "                if (info != null && info.requestToken != 0) {\n"
        "                    info.cancelled = true;\n"
        "                    ConnectionsManager.getInstance(currentAccount).cancelRequest(info.requestToken, true);\n"
        "                }\n"
        "            }\n"
        "            requestInfos.clear();\n"
        "            if (dc > 0) {\n"
        "                final int key = (currentAccount << 8) | (dc & 0xFF);\n"
        "                final long nowMs = SystemClock.elapsedRealtime();\n"
        "                Long prevMs = colgramLastDcDiscardAtMs.get(key);\n"
        "                if (prevMs == null || nowMs < prevMs || (nowMs - prevMs) >= 15_000L) {\n"
        "                    colgramLastDcDiscardAtMs.put(key, nowMs);\n"
        "                    try {\n"
        "                        ConnectionsManager.getInstance(currentAccount).checkConnection();\n"
        "                    } catch (Throwable ignored) {}\n"
        "                    try {\n"
        "                        org.colgram.core.ColgramProxyManager.onV2MediaDownloadStalled(dc);\n"
        "                    } catch (Throwable ignored) {}\n"
        "                }\n"
        "            }\n"
        "            FileLog.w(\"colgram: small/avatar download stalled >\" + timeoutMs + \"ms dc=\" + dc + \" file=\" + getFileName());\n"
        "            onFail(false, 0);\n"
        "        };\n"
        "        colgramStallWatchdog = watchdog;\n"
        "        Utilities.stageQueue.postRunnable(watchdog, timeoutMs);\n"
        "    }\n\n"
        "    public void setDelegate(FileLoadOperationDelegate delegate) {\n"
        "        this.delegate = delegate;\n"
        "    }",
        "FileLoadOperation add Java-side stall watchdog helpers (CG83)",
        marker="colgram-cg83-small-download-stall-watchdog",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # FileRefController.java: direct chat/channel refresh for "avatar_-chatId" + peer-photo replacement
    frc_path = _java(repo_path, "org", "telegram", "messenger", "FileRefController.java")
    if _patch_once(
        frc_path,
        [
            "                } else {\n"
            "                    TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();\n"
            "                    req.filter = new TLRPC.TL_inputMessagesFilterChatPhotos();\n"
            "                    req.limit = 80;\n"
            "                    req.offset_id = 0;\n"
            "                    req.q = \"\";\n"
            "                    req.peer = getMessagesController().getInputPeer(id);\n"
            "                    getConnectionsManager().sendRequest(req, (response, error) -> onRequestComplete(locationKey, parentKey, response, error, true, false));\n"
            "                }",
        ],
        "                } else {\n"
        "                    // colgram-cg83-chat-avatar-direct-refresh\n"
        "                    TLRPC.Chat colgramChat = getMessagesController().getChat(-id);\n"
        "                    if (colgramChat != null && ChatObject.isChannel(colgramChat) && colgramChat.access_hash != 0L) {\n"
        "                        TLRPC.TL_channels_getChannels req = new TLRPC.TL_channels_getChannels();\n"
        "                        req.id.add(getMessagesController().getInputChannel(colgramChat));\n"
        "                        getConnectionsManager().sendRequest(req, (response, error) -> onRequestComplete(locationKey, parentKey, response, error, true, false));\n"
        "                    } else if (colgramChat != null && !ChatObject.isChannel(colgramChat)) {\n"
        "                        TLRPC.TL_messages_getChats req = new TLRPC.TL_messages_getChats();\n"
        "                        req.id.add(colgramChat.id);\n"
        "                        getConnectionsManager().sendRequest(req, (response, error) -> onRequestComplete(locationKey, parentKey, response, error, true, false));\n"
        "                    } else {\n"
        "                        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();\n"
        "                        req.filter = new TLRPC.TL_inputMessagesFilterChatPhotos();\n"
        "                        req.limit = 80;\n"
        "                        req.offset_id = 0;\n"
        "                        req.q = \"\";\n"
        "                        req.peer = getMessagesController().getInputPeer(id);\n"
        "                        getConnectionsManager().sendRequest(req, (response, error) -> onRequestComplete(locationKey, parentKey, response, error, true, false));\n"
        "                    }\n"
        "                }",
        "FileRefController.requestReferenceFromServer direct chat/channel avatar refresh (CG83)",
        marker="colgram-cg83-chat-avatar-direct-refresh",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        frc_path,
        [
            "                        if (result != null) {\n"
            "                            if (requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
            "                                boolean colgramBig = requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && ((TLRPC.TL_inputPeerPhotoFileLocation) requester.location).big;\n"
            "                                ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(colgramExtractPeerPhotoDcId(null, chat, colgramBig));\n"
            "                            }\n"
            "                            break;\n"
            "                        }",
        ],
        "                        // colgram-cg83-chats-avatar-replacement\n"
        "                        if (result == null && requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && chat != null && chat.photo != null && !(chat.photo instanceof TLRPC.TL_chatPhotoEmpty) && chat.photo.photo_id != 0L) {\n"
        "                            TLRPC.TL_inputPeerPhotoFileLocation peerLoc = (TLRPC.TL_inputPeerPhotoFileLocation) requester.location;\n"
        "                            if (peerLoc.peer != null) {\n"
        "                                TLRPC.TL_inputPeerPhotoFileLocation rep = new TLRPC.TL_inputPeerPhotoFileLocation();\n"
        "                                rep.peer = peerLoc.peer;\n"
        "                                rep.big = peerLoc.big;\n"
        "                                rep.photo_id = chat.photo.photo_id;\n"
        "                                rep.id = peerLoc.id;\n"
        "                                rep.volume_id = peerLoc.volume_id;\n"
        "                                rep.local_id = peerLoc.local_id;\n"
        "                                if (locationReplacement != null) {\n"
        "                                    locationReplacement[0] = rep;\n"
        "                                }\n"
        "                                result = new byte[0];\n"
        "                            }\n"
        "                        }\n"
        "                        if (result != null) {\n"
        "                            if (requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
        "                                boolean colgramBig = requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && ((TLRPC.TL_inputPeerPhotoFileLocation) requester.location).big;\n"
        "                                ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(colgramExtractPeerPhotoDcId(null, chat, colgramBig));\n"
        "                            }\n"
        "                            break;\n"
        "                        }",
        "FileRefController.onRequestComplete replace stale chat avatar photo_id in TL_messages_chats (CG83)",
        marker="colgram-cg83-chats-avatar-replacement",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        frc_path,
        [
            "                if (!res.messages.isEmpty()) {\n"
            "                    for (int i = 0, size3 = res.messages.size(); i < size3; i++) {\n"
            "                        TLRPC.Message message = res.messages.get(i);\n"
            "                        if (message.media instanceof TLRPC.TL_messageMediaPaidMedia) {",
        ],
        "                // colgram-cg83-messages-chats-avatar-ref\n"
        "                if (requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && res.chats != null && !res.chats.isEmpty()) {\n"
        "                    TLRPC.TL_inputPeerPhotoFileLocation peerLoc = (TLRPC.TL_inputPeerPhotoFileLocation) requester.location;\n"
        "                    for (int cIdx = 0, cSize = res.chats.size(); cIdx < cSize; cIdx++) {\n"
        "                        TLRPC.Chat chat = res.chats.get(cIdx);\n"
        "                        result = getFileReference(chat, requester.location, needReplacement, locationReplacement);\n"
        "                        if (result == null && chat != null && chat.photo != null && !(chat.photo instanceof TLRPC.TL_chatPhotoEmpty) && chat.photo.photo_id != 0L && peerLoc.peer != null) {\n"
        "                            TLRPC.TL_inputPeerPhotoFileLocation rep = new TLRPC.TL_inputPeerPhotoFileLocation();\n"
        "                            rep.peer = peerLoc.peer;\n"
        "                            rep.big = peerLoc.big;\n"
        "                            rep.photo_id = chat.photo.photo_id;\n"
        "                            rep.id = peerLoc.id;\n"
        "                            rep.volume_id = peerLoc.volume_id;\n"
        "                            rep.local_id = peerLoc.local_id;\n"
        "                            if (locationReplacement != null) {\n"
        "                                locationReplacement[0] = rep;\n"
        "                            }\n"
        "                            result = new byte[0];\n"
        "                        }\n"
        "                        if (result != null) {\n"
        "                            if (requester.args != null && requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
        "                                ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(colgramExtractPeerPhotoDcId(null, chat, peerLoc.big));\n"
        "                            }\n"
        "                            break;\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "                if (result == null && !res.messages.isEmpty()) {\n"
        "                    for (int i = 0, size3 = res.messages.size(); i < size3; i++) {\n"
        "                        TLRPC.Message message = res.messages.get(i);\n"
        "                        if (message.media instanceof TLRPC.TL_messageMediaPaidMedia) {",
        "FileRefController.onRequestComplete inspect res.chats for avatar refresh in messages_Messages (CG83)",
        marker="colgram-cg83-messages-chats-avatar-ref",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # ProfileActivity.java: fix null videoLocation overwriting imageLocation on Wi-Fi
    pa_path = _java(repo_path, "org", "telegram", "ui", "ProfileActivity.java")
    if _patch_once(
        pa_path,
        [
            "            ImageLocation colgramEffectiveVideo = colgramAllowChatProfileVideo ? videoLocation : imageLocation;",
        ],
        "            ImageLocation colgramEffectiveVideo = (colgramAllowChatProfileVideo && videoLocation != null) ? videoLocation : imageLocation; // colgram-cg83-profile-null-video-fix",
        "ProfileActivity avoid passing null videoLocation on Wi-Fi (CG83)",
        marker="colgram-cg83-profile-null-video-fix",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # ProfileGalleryView.java: observe fileLoadFailed and stop radialProgress infinite spin
    pgv_path = _java(repo_path, "org", "telegram", "ui", "Components", "ProfileGalleryView.java")
    if _patch_once(
        pgv_path,
        [
            "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
            "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.reloadDialogPhotos);\n"
            "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.dialogPhotosUpdate);\n\n"
            "        dialogPhotos = null;",
        ],
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.fileLoadFailed); // colgram-cg83-gallery-obs-fail-1\n"
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.reloadDialogPhotos);\n"
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.dialogPhotosUpdate);\n\n"
        "        dialogPhotos = null;",
        "ProfileGalleryView ctor1 observe fileLoadFailed (CG83)",
        marker="colgram-cg83-gallery-obs-fail-1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        pgv_path,
        [
            "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
            "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.reloadDialogPhotos);\n"
            "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.dialogPhotosUpdate);\n\n"
            "        dialogPhotos = MessagesController.getInstance(currentAccount).getDialogPhotos(dialogId);",
        ],
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.fileLoadFailed); // colgram-cg83-gallery-obs-fail-2\n"
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.reloadDialogPhotos);\n"
        "        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.dialogPhotosUpdate);\n\n"
        "        dialogPhotos = MessagesController.getInstance(currentAccount).getDialogPhotos(dialogId);",
        "ProfileGalleryView ctor2 observe fileLoadFailed (CG83)",
        marker="colgram-cg83-gallery-obs-fail-2",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        pgv_path,
        [
            "        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.reloadDialogPhotos);\n"
            "        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.dialogPhotosUpdate);",
        ],
        "        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.fileLoadFailed); // colgram-cg83-gallery-unobs-fail\n"
        "        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.reloadDialogPhotos);\n"
        "        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.dialogPhotosUpdate);",
        "ProfileGalleryView.onDestroy remove fileLoadFailed observer (CG83)",
        marker="colgram-cg83-gallery-unobs-fail",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        pgv_path,
        [
            "        } else if (id == NotificationCenter.reloadDialogPhotos) {",
        ],
        "        } else if (id == NotificationCenter.fileLoadFailed) { // colgram-cg83-gallery-stop-failed-spinner\n"
        "            final String fileName = args != null && args.length > 0 && args[0] instanceof String ? (String) args[0] : null;\n"
        "            if (fileName != null) {\n"
        "                for (int i = 0; i < thumbsFileNames.size(); i++) {\n"
        "                    String fileName2 = videoFileNames.get(i);\n"
        "                    if (fileName2 == null) {\n"
        "                        fileName2 = thumbsFileNames.get(i);\n"
        "                    }\n"
        "                    if (fileName2 != null && TextUtils.equals(fileName, fileName2)) {\n"
        "                        final RadialProgress2 radialProgress = radialProgresses.get(i);\n"
        "                        if (radialProgress != null) {\n"
        "                            radialProgress.setOverrideAlpha(0f);\n"
        "                            radialProgresses.delete(i);\n"
        "                        }\n"
        "                        invalidate();\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        } else if (id == NotificationCenter.reloadDialogPhotos) {",
        "ProfileGalleryView.didReceivedNotification hide spinner on fileLoadFailed (CG83)",
        marker="colgram-cg83-gallery-stop-failed-spinner",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # AvatarPreviewer.java: observe fileLoadFailed and hide infinite spinner
    ap_path = _java(repo_path, "org", "telegram", "ui", "AvatarPreviewer.java")
    if _patch_once(
        ap_path,
        [
            "        protected void onAttachedToWindow() {\n"
            "            super.onAttachedToWindow();\n"
            "            NotificationCenter.getInstance(UserConfig.selectedAccount).addWeakObserver(this, NotificationCenter.fileLoaded);\n"
            "            NotificationCenter.getInstance(UserConfig.selectedAccount).addWeakObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
            "        }",
        ],
        "        protected void onAttachedToWindow() {\n"
        "            super.onAttachedToWindow();\n"
        "            NotificationCenter.getInstance(UserConfig.selectedAccount).addWeakObserver(this, NotificationCenter.fileLoaded);\n"
        "            NotificationCenter.getInstance(UserConfig.selectedAccount).addWeakObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
        "            NotificationCenter.getInstance(UserConfig.selectedAccount).addWeakObserver(this, NotificationCenter.fileLoadFailed); // colgram-cg83-previewer-obs-fail\n"
        "        }",
        "AvatarPreviewer.onAttachedToWindow observe fileLoadFailed (CG83)",
        marker="colgram-cg83-previewer-obs-fail",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        ap_path,
        [
            "        protected void onDetachedFromWindow() {\n"
            "            super.onDetachedFromWindow();\n"
            "            NotificationCenter.getInstance(UserConfig.selectedAccount).removeObserver(this, NotificationCenter.fileLoaded);\n"
            "            NotificationCenter.getInstance(UserConfig.selectedAccount).removeObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
            "        }",
        ],
        "        protected void onDetachedFromWindow() {\n"
        "            super.onDetachedFromWindow();\n"
        "            NotificationCenter.getInstance(UserConfig.selectedAccount).removeObserver(this, NotificationCenter.fileLoaded);\n"
        "            NotificationCenter.getInstance(UserConfig.selectedAccount).removeObserver(this, NotificationCenter.fileLoadProgressChanged);\n"
        "            NotificationCenter.getInstance(UserConfig.selectedAccount).removeObserver(this, NotificationCenter.fileLoadFailed); // colgram-cg83-previewer-unobs-fail\n"
        "        }",
        "AvatarPreviewer.onDetachedFromWindow remove fileLoadFailed observer (CG83)",
        marker="colgram-cg83-previewer-unobs-fail",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        ap_path,
        [
            "            } else if (id == NotificationCenter.fileLoadProgressChanged) {\n"
            "                String fileName = (String) args[0];\n"
            "                if (TextUtils.equals(fileName, videoFileName)) {\n"
            "                        Long loadedSize = (Long) args[1];\n"
            "                        Long totalSize = (Long) args[2];\n"
            "                        float progress = Math.min(1f, loadedSize / (float) totalSize);\n"
            "                    avatarView.setProgress(progress);\n"
            "                }\n"
            "            }",
        ],
        "            } else if (id == NotificationCenter.fileLoadProgressChanged) {\n"
        "                String fileName = (String) args[0];\n"
        "                if (TextUtils.equals(fileName, videoFileName)) {\n"
        "                        Long loadedSize = (Long) args[1];\n"
        "                        Long totalSize = (Long) args[2];\n"
        "                        float progress = Math.min(1f, loadedSize / (float) totalSize);\n"
        "                    avatarView.setProgress(progress);\n"
        "                }\n"
        "            } else if (id == NotificationCenter.fileLoadFailed) { // colgram-cg83-previewer-stop-failed-spinner\n"
        "                String fileName = args != null && args.length > 0 && args[0] instanceof String ? (String) args[0] : null;\n"
        "                if (fileName != null && TextUtils.equals(fileName, videoFileName)) {\n"
        "                    avatarView.setShowProgress(false);\n"
        "                }\n"
        "            }",
        "AvatarPreviewer.didReceivedNotification hide spinner on fileLoadFailed (CG83)",
        marker="colgram-cg83-previewer-stop-failed-spinner",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_weak_internet_app_layer(repo_path: str, eol_patch_fn=None) -> int:
    changed = 0

    # MessagesController.java: putChats cache-upgrade avatar notify + getDifference active-RX extend
    mc_path = _java(repo_path, "org", "telegram", "messenger", "MessagesController.java")
    if _patch_once(
        mc_path,
        [
            "            TLRPC.Chat colgramPrevChat = (!fromCache && chat != null) ? this.chats.get(chat.id) : null;",
        ],
        "            TLRPC.Chat colgramPrevChat = (chat != null) ? this.chats.get(chat.id) : null; // colgram-cg83-putchats-cache-upgrade-avatar",
        "MessagesController.putChats notify avatar upgrade even when fromCache=true (CG83)",
        marker="colgram-cg83-putchats-cache-upgrade-avatar",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        mc_path,
        [
            "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
            "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
            "                    && (colgramDiffElapsedMs >= 35_000L || colgramDiffFastSilentStall)) {\n"
            "                int staleReqId = colgramGetDifferenceReqId;",
        ],
        "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
        "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
        "                    && (colgramDiffElapsedMs >= 35_000L || colgramDiffFastSilentStall)) {\n"
        "                boolean colgramDiffActiveRxExtend = !colgramDiffFastSilentStall\n"
        "                        && colgramDiffElapsedMs < 120_000L\n"
        "                        && (org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(10_000L)\n"
        "                            || org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(10_000L)); // colgram-cg83-diff-alive-rx-extend\n"
        "                if (!colgramDiffActiveRxExtend) {\n"
        "                int staleReqId = colgramGetDifferenceReqId;",
        "MessagesController.getDifference watchdog extend while Main-DC RX active (CG83 part 1)",
        marker="colgram-cg83-diff-alive-rx-extend",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        mc_path,
        [
            "                    Utilities.stageQueue.postRunnable(this::getDifference, colgramStallBackoffMs);\n"
            "                }\n"
            "            }\n"
            "            if (resetingDialogs && colgramResetDialogsSinceMs > 0L",
        ],
        "                    Utilities.stageQueue.postRunnable(this::getDifference, colgramStallBackoffMs);\n"
        "                }\n"
        "                } // colgram-cg83-diff-alive-rx-extend-end\n"
        "            }\n"
        "            if (resetingDialogs && colgramResetDialogsSinceMs > 0L",
        "MessagesController.getDifference watchdog extend while Main-DC RX active (CG83 part 2)",
        marker="colgram-cg83-diff-alive-rx-extend-end",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # ApplicationLoader.java: augment isConnectionSlow() with NetworkCapabilities bandwidth & measured RTT
    al_path = _java(repo_path, "org", "telegram", "messenger", "ApplicationLoader.java")
    if _patch_once(
        al_path,
        [
            "        } catch (Throwable ignore) {\n\n"
            "        }\n"
            "        return false;\n"
            "    }\n\n"
            "    public static int getAutodownloadNetworkType()",
        ],
        "            // colgram-cg83-real-slow-net-detect\n"
        "            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && connectivityManager != null) {\n"
        "                android.net.Network colgramActiveNet = connectivityManager.getActiveNetwork();\n"
        "                android.net.NetworkCapabilities colgramCaps = colgramActiveNet != null ? connectivityManager.getNetworkCapabilities(colgramActiveNet) : null;\n"
        "                if (colgramCaps != null) {\n"
        "                    int colgramDownKbps = colgramCaps.getLinkDownstreamBandwidthKbps();\n"
        "                    if (colgramDownKbps > 0 && colgramDownKbps < 1500) {\n"
        "                        return true;\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            if (org.colgram.core.net.MasqueH2Engine.getObservedPingRttMs() > 500L\n"
        "                    || org.colgram.core.ColgramTelegramWsBridge.getLastHandshakeRttMs() > 600) {\n"
        "                return true;\n"
        "            }\n"
        "        } catch (Throwable ignore) {\n\n"
        "        }\n"
        "        return false;\n"
        "    }\n\n"
        "    public static int getAutodownloadNetworkType()",
        "ApplicationLoader.isConnectionSlow detect slow bandwidth and high RTT (CG83)",
        marker="colgram-cg83-real-slow-net-detect",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # ConnectionsManager.java: widen ResolveHostByNameTask HTTP fallback connect/read timeouts
    # (removed in Telegram 13.5.0+ Rust-only MTProto engine)
    cm_path = _java(repo_path, "org", "telegram", "tgnet", "ConnectionsManager.java")
    cm_has_resolver = False
    if os.path.isfile(cm_path):
        with open(cm_path, "r", encoding="utf-8", errors="ignore") as _cmf:
            cm_has_resolver = "class ResolveHostByNameTask" in _cmf.read()
    if cm_has_resolver and _patch_once(
        cm_path,
        [
            "                httpConnection.setConnectTimeout(1000);\n"
            "                httpConnection.setReadTimeout(2000);",
        ],
        "                httpConnection.setConnectTimeout(3500); // colgram-cg83-doh-fallback-timeout\n"
        "                httpConnection.setReadTimeout(4500);",
        "ConnectionsManager.ResolveHostByNameTask widen HTTP fallback timeouts (CG83)",
        marker="colgram-cg83-doh-fallback-timeout",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def apply(repo_path: str, eol_patch_fn=None) -> int:
    total = 0
    total += _patch_chat_activity(repo_path, eol_patch_fn=eol_patch_fn)
    total += _patch_messages_storage(repo_path, eol_patch_fn=eol_patch_fn)
    total += _patch_avatar_pipeline(repo_path, eol_patch_fn=eol_patch_fn)
    total += _patch_weak_internet_app_layer(repo_path, eol_patch_fn=eol_patch_fn)
    print(f" [+] CG83 chat-open/avatar/weak-net patches applied ({total} change(s))")
    return total

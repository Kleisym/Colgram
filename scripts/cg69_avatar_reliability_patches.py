# -*- coding: utf-8 -*-
"""CG69 Avatar Reliability patch module.

Strictly 2-pass idempotent and EOL-preserving. Fixes missing/stalled chat, group,
and DM avatars end-to-end across queue priority, cellular chunking, peer ref
recovery, bounded automatic retries, reconnect recovery, and peer upgrade events.

Patches:
1. FileLoaderPriorityQueue.java: add PRIORITY_VALUE_AVATAR = (1 << 24) strictly
   above PRIORITY_VALUE_MAX (1 << 20) while keeping PRIORITY_VALUE_MAX unchanged.
2. FileLoader.java: add public static final int PRIORITY_AVATAR = 5 and map it
   above PRIORITY_HIGH (and below PRIORITY_STREAM) in getPriorityValue().
3. FileLoadOperation.java:
   - Keep 32 KB chunks for small/thumb/avatar downloads on Smart/Ultra cellular
     saver (guard && !isSmallOrThumbOrAvatar).
   - Refresh stale TL_inputPeerPhotoFileLocation peer/photo_id ONCE via
     FileRefController on LOCATION_INVALID / PHOTO_ID_INVALID / PEER_ID_INVALID /
     FILE_ID_INVALID / CHANNEL_INVALID.
   - Delete orphan 0-byte .temp files on non-cancel failure (reason != 1).
4. ImageLoader.java:
   - Route peer avatar requests at FileLoader.PRIORITY_AVATAR so bursts of
     custom emojis/thumbs on DC4 cannot preempt & pause chat/DM avatars.
   - Bounded automatic retry (1.5s, 4s, 9s; max 3 attempts) on transient failed
     peer avatar loads while online, cancelling cleanly when receivers detach.
   - WeakReference reconnect recovery queue (capped at 48) that reloads still-
     attached blurred peer avatars on ConnectionStateConnected.
5. MessagesController.java: emit UPDATE_MASK_AVATAR / UPDATE_MASK_CHAT_AVATAR
   from putUsers()/putChats() when a min / access_hash==0 / photo-less peer is
   upgraded to a full peer with photo or when photo_id changes.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple

MARKER_PREFIX = "COLGRAM_CG69_AVATAR"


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


def _patch_once(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        raise RuntimeError(f"cg69_avatar_reliability_patches: missing file {path} for {label}")
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        if old_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, old_norm, new_norm, label))
            return _write_if_changed(path, norm, norm.replace(old_norm, new_norm, 1), eol)
    raise RuntimeError(f"cg69_avatar_reliability_patches: missing anchor for {label} in {path}")


def _patch_file_loader_priority_queue(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "FileLoaderPriorityQueue.java")
    changed = 0
    if _patch_once(
        path,
        [
            "    public final static int PRIORITY_VALUE_MAX = (1 << 20);",
        ],
        "    public final static int PRIORITY_VALUE_MAX = (1 << 20);\n"
        "    public final static int PRIORITY_VALUE_AVATAR = (1 << 24); // colgram-cg69-priority-avatar",
        "FileLoaderPriorityQueue.java PRIORITY_VALUE_AVATAR (CG69)",
        marker="PRIORITY_VALUE_AVATAR",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_file_loader(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "FileLoader.java")
    changed = 0
    if _patch_once(
        path,
        [
            "    private static final int PRIORITY_STREAM = 4;",
        ],
        "    private static final int PRIORITY_STREAM = 4;\n"
        "    public static final int PRIORITY_AVATAR = 5; // colgram-cg69-priority-avatar",
        "FileLoader.java PRIORITY_AVATAR constant (CG69)",
        marker="public static final int PRIORITY_AVATAR = 5;",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "        if (priorityType == PRIORITY_STREAM) {\n"
            "            return Integer.MAX_VALUE;\n"
            "        } else if (priorityType == PRIORITY_HIGH) {",
        ],
        "        if (priorityType == PRIORITY_STREAM) {\n"
        "            return Integer.MAX_VALUE;\n"
        "        } else if (priorityType == PRIORITY_AVATAR) { // colgram-cg69-priority-avatar\n"
        "            priorityIncreasePointer++;\n"
        "            return FileLoaderPriorityQueue.PRIORITY_VALUE_AVATAR + priorityIncreasePointer;\n"
        "        } else if (priorityType == PRIORITY_HIGH) {",
        "FileLoader.java getPriorityValue(PRIORITY_AVATAR) (CG69)",
        marker="else if (priorityType == PRIORITY_AVATAR)",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_file_load_operation(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "FileLoadOperation.java")
    changed = 0
    if _patch_once(
        path,
        [
            "        } else if (!colgramWifi && colgramSmartOrUltraCell && !forceSmallChunk) {",
        ],
        "        } else if (!colgramWifi && colgramSmartOrUltraCell && !forceSmallChunk && !isSmallOrThumbOrAvatar) { // colgram-cg69-avatar-small-chunk",
        "FileLoadOperation.java keep 32KB chunks for avatars on cellular saver (CG69)",
        marker="// colgram-cg69-avatar-small-chunk",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "                    } else if (FileRefController.isFileRefError(error.text)) {\n"
            "                        requestReference(requestInfo);\n"
            "                        return;",
        ],
        "                    } else if (FileRefController.isFileRefError(error.text)) {\n"
        "                        requestReference(requestInfo);\n"
        "                        return;\n"
        "                    } else if (!requestedReference && parentObject != null\n"
        "                            && location instanceof TLRPC.TL_inputPeerPhotoFileLocation\n"
        "                            && error.text != null\n"
        "                            && (\"LOCATION_INVALID\".equals(error.text)\n"
        "                                    || \"PHOTO_ID_INVALID\".equals(error.text)\n"
        "                                    || \"PEER_ID_INVALID\".equals(error.text)\n"
        "                                    || \"FILE_ID_INVALID\".equals(error.text)\n"
        "                                    || \"CHANNEL_INVALID\".equals(error.text))) { // colgram-cg69-avatar-peer-ref-refresh\n"
        "                        requestReference(requestInfo);\n"
        "                        return;",
        "FileLoadOperation.java refresh stale peer avatar ref on invalid location/peer/photo errors (CG69)",
        marker="// colgram-cg69-avatar-peer-ref-refresh",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "    protected void onFail(boolean thread, final int reason) {\n"
            "        cleanup();\n"
            "        state = reason == 1 ? stateCanceled : stateFailed;",
        ],
        "    protected void onFail(boolean thread, final int reason) {\n"
        "        cleanup();\n"
        "        // colgram-cg69-cleanup-zero-temp\n"
        "        if (reason != 1 && downloadedBytes == 0 && cacheFileTemp != null) {\n"
        "            final File colgramZeroTemp = cacheFileTemp;\n"
        "            filesQueue.postRunnable(() -> {\n"
        "                try {\n"
        "                    if (colgramZeroTemp.isFile() && colgramZeroTemp.length() == 0L) {\n"
        "                        colgramZeroTemp.delete();\n"
        "                    }\n"
        "                } catch (Throwable ignored) {}\n"
        "            });\n"
        "        }\n"
        "        state = reason == 1 ? stateCanceled : stateFailed;",
        "FileLoadOperation.java clean up orphan 0-byte temp file on non-cancel failure (CG69)",
        marker="// colgram-cg69-cleanup-zero-temp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_image_loader(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "ImageLoader.java")
    changed = 0
    if _patch_once(
        path,
        [
            "    private boolean canForce8888;",
        ],
        "    private boolean canForce8888;\n"
        "    // colgram-cg69-avatar-auto-retry\n"
        "    private static final int COLGRAM_MAX_AVATAR_RETRIES = 3;\n"
        "    private static final long[] COLGRAM_AVATAR_RETRY_DELAYS_MS = new long[]{1500L, 4000L, 9000L};\n"
        "    private static final int COLGRAM_MAX_RECONNECT_AVATARS = 48;\n"
        "    private final ArrayList<java.lang.ref.WeakReference<ImageReceiver>> colgramReconnectAvatarReceivers = new ArrayList<>();\n"
        "    private final boolean[] colgramReconnectPending = new boolean[UserConfig.MAX_ACCOUNT_COUNT];\n"
        "    private boolean colgramReconnectObserversRegistered;",
        "ImageLoader.java avatar retry & reconnect recovery fields (CG69)",
        marker="COLGRAM_MAX_AVATAR_RETRIES",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "        protected ArtworkLoadTask artworkTask;\n"
            "        protected HttpImageTask httpTask;\n"
            "        protected CacheOutTask cacheTask;",
        ],
        "        protected ArtworkLoadTask artworkTask;\n"
        "        protected HttpImageTask httpTask;\n"
        "        protected CacheOutTask cacheTask;\n"
        "        protected int colgramAvatarRetryCount; // colgram-cg69-avatar-auto-retry\n"
        "        protected Runnable colgramAvatarRetryRunnable;",
        "ImageLoader.java CacheImage avatar retry fields (CG69)",
        marker="protected int colgramAvatarRetryCount;",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "            if (imageReceiverArray.isEmpty()) {\n"
            "                if (imageLocation != null) {",
        ],
        "            if (imageReceiverArray.isEmpty()) {\n"
        "                if (colgramAvatarRetryRunnable != null) {\n"
        "                    imageLoadQueue.cancelRunnable(colgramAvatarRetryRunnable);\n"
        "                    colgramAvatarRetryRunnable = null;\n"
        "                }\n"
        "                if (imageLocation != null) {",
        "ImageLoader.java cancel pending avatar retry on removeImageReceiver (CG69)",
        marker="if (colgramAvatarRetryRunnable != null) {\n                    imageLoadQueue.cancelRunnable(colgramAvatarRetryRunnable);\n                    colgramAvatarRetryRunnable = null;\n                }\n                if (imageLocation != null) {",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "            imageReceiverArray.clear();\n"
            "            imageReceiverGuidsArray.clear();\n"
            "            if (url != null) {",
        ],
        "            if (colgramAvatarRetryRunnable != null) {\n"
        "                imageLoadQueue.cancelRunnable(colgramAvatarRetryRunnable);\n"
        "                colgramAvatarRetryRunnable = null;\n"
        "            }\n"
        "            imageReceiverArray.clear();\n"
        "            imageReceiverGuidsArray.clear();\n"
        "            if (url != null) {",
        "ImageLoader.java cancel pending avatar retry on setImageAndClear (CG69)",
        marker="if (colgramAvatarRetryRunnable != null) {\n                imageLoadQueue.cancelRunnable(colgramAvatarRetryRunnable);\n                colgramAvatarRetryRunnable = null;\n            }\n            imageReceiverArray.clear();",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "        checkMediaPaths();\n"
            "    }\n"
            "\n"
            "    private int sizeOfBitmapDrawable(BitmapDrawable value) {",
        ],
        "        checkMediaPaths();\n"
        "        AndroidUtilities.runOnUIThread(this::colgramEnsureReconnectObservers);\n"
        "    }\n"
        "\n"
        "    private void colgramEnsureReconnectObservers() {\n"
        "        if (colgramReconnectObserversRegistered) {\n"
        "            return;\n"
        "        }\n"
        "        colgramReconnectObserversRegistered = true;\n"
        "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
        "            final int acc = a;\n"
        "            NotificationCenter.getInstance(acc).addObserver((id, account, args) -> {\n"
        "                if (id == NotificationCenter.didUpdateConnectionState) {\n"
        "                    if (ConnectionsManager.getInstance(acc).getConnectionState() == ConnectionsManager.ConnectionStateConnected) {\n"
        "                        colgramScheduleReconnectAvatarReload(acc);\n"
        "                    }\n"
        "                }\n"
        "            }, NotificationCenter.didUpdateConnectionState);\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramRegisterReconnectAvatarReceivers(final ArrayList<ImageReceiver> receivers) {\n"
        "        if (receivers == null || receivers.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        AndroidUtilities.runOnUIThread(() -> {\n"
        "            for (int i = colgramReconnectAvatarReceivers.size() - 1; i >= 0; i--) {\n"
        "                ImageReceiver existing = colgramReconnectAvatarReceivers.get(i).get();\n"
        "                if (existing == null || !existing.isAttachedToWindow() || existing.hasNotThumb()) {\n"
        "                    colgramReconnectAvatarReceivers.remove(i);\n"
        "                }\n"
        "            }\n"
        "            for (int rIdx = 0; rIdx < receivers.size(); rIdx++) {\n"
        "                ImageReceiver recv = receivers.get(rIdx);\n"
        "                if (recv == null || !recv.isAttachedToWindow() || recv.hasNotThumb()) {\n"
        "                    continue;\n"
        "                }\n"
        "                boolean dup = false;\n"
        "                for (int i = 0; i < colgramReconnectAvatarReceivers.size(); i++) {\n"
        "                    if (colgramReconnectAvatarReceivers.get(i).get() == recv) {\n"
        "                        dup = true;\n"
        "                        break;\n"
        "                    }\n"
        "                }\n"
        "                if (!dup) {\n"
        "                    if (colgramReconnectAvatarReceivers.size() >= COLGRAM_MAX_RECONNECT_AVATARS) {\n"
        "                        colgramReconnectAvatarReceivers.remove(0);\n"
        "                    }\n"
        "                    colgramReconnectAvatarReceivers.add(new java.lang.ref.WeakReference<>(recv));\n"
        "                }\n"
        "            }\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private void colgramScheduleReconnectAvatarReload(final int account) {\n"
        "        if (account < 0 || account >= colgramReconnectPending.length || colgramReconnectPending[account]) {\n"
        "            return;\n"
        "        }\n"
        "        if (colgramReconnectAvatarReceivers.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        colgramReconnectPending[account] = true;\n"
        "        AndroidUtilities.runOnUIThread(() -> {\n"
        "            colgramReconnectPending[account] = false;\n"
        "            if (colgramReconnectAvatarReceivers.isEmpty()) {\n"
        "                return;\n"
        "            }\n"
        "            if (ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {\n"
        "                return;\n"
        "            }\n"
        "            ArrayList<ImageReceiver> toReload = null;\n"
        "            for (int i = colgramReconnectAvatarReceivers.size() - 1; i >= 0; i--) {\n"
        "                ImageReceiver recv = colgramReconnectAvatarReceivers.get(i).get();\n"
        "                if (recv == null || !recv.isAttachedToWindow() || recv.hasNotThumb()) {\n"
        "                    colgramReconnectAvatarReceivers.remove(i);\n"
        "                    continue;\n"
        "                }\n"
        "                if (recv.getCurrentAccount() == account) {\n"
        "                    colgramReconnectAvatarReceivers.remove(i);\n"
        "                    ImageLocation loc = recv.getImageLocation();\n"
        "                    if (loc != null && loc.photoPeer != null) {\n"
        "                        if (toReload == null) {\n"
        "                            toReload = new ArrayList<>();\n"
        "                        }\n"
        "                        toReload.add(recv);\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            if (toReload != null) {\n"
        "                for (int i = 0; i < toReload.size(); i++) {\n"
        "                    loadImageForImageReceiver(toReload.get(i));\n"
        "                }\n"
        "            }\n"
        "        }, 700);\n"
        "    }\n"
        "\n"
        "    private int sizeOfBitmapDrawable(BitmapDrawable value) {",
        "ImageLoader.java reconnect avatar observer & reload helpers (CG69)",
        marker="colgramScheduleReconnectAvatarReload",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "                            boolean isCustomEmojiLoad = imageLocation.document != null\n"
            "                                    && MessageObject.isAnimatedEmoji(imageLocation.document);\n"
            "                            int loadingPriority = (thumb != 0 || isAvatarRequest || isCustomEmojiLoad)\n"
            "                                    ? Math.max(FileLoader.PRIORITY_HIGH, imageReceiver.getFileLoadingPriority())\n"
            "                                    : ((cacheType != 10 && size <= 256 * 1024)\n"
            "                                            ? Math.max(FileLoader.PRIORITY_NORMAL_UP, imageReceiver.getFileLoadingPriority())\n"
            "                                            : imageReceiver.getFileLoadingPriority());",
        ],
        "                            // colgram-cg69-peer-avatar-priority\n"
        "                            boolean isPeerAvatarRequest = imageLocation.photoPeer != null\n"
        "                                    || ((parentObject instanceof TLRPC.User || parentObject instanceof TLRPC.UserFull\n"
        "                                            || parentObject instanceof TLRPC.Chat || parentObject instanceof TLRPC.ChatFull\n"
        "                                            || parentObject instanceof TLRPC.Dialog)\n"
        "                                        && imageLocation.document == null && imageLocation.stickerSet == null);\n"
        "                            boolean isCustomEmojiLoad = imageLocation.document != null\n"
        "                                    && MessageObject.isAnimatedEmoji(imageLocation.document);\n"
        "                            int loadingPriority = (isPeerAvatarRequest && imageReceiver.getFileLoadingPriority() != FileLoader.PRIORITY_LOW)\n"
        "                                    ? FileLoader.PRIORITY_AVATAR\n"
        "                                    : ((thumb != 0 || isAvatarRequest || isCustomEmojiLoad)\n"
        "                                            ? Math.max(FileLoader.PRIORITY_HIGH, imageReceiver.getFileLoadingPriority())\n"
        "                                            : ((cacheType != 10 && size <= 256 * 1024)\n"
        "                                                    ? Math.max(FileLoader.PRIORITY_NORMAL_UP, imageReceiver.getFileLoadingPriority())\n"
        "                                                    : imageReceiver.getFileLoadingPriority()));",
        "ImageLoader.java promote peer avatars to PRIORITY_AVATAR above custom emojis (CG69)",
        marker="// colgram-cg69-peer-avatar-priority",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "    private void fileDidFailedLoad(final String location, int canceled) {\n"
            "        if (canceled == 1) {\n"
            "            return;\n"
            "        }\n"
            "        imageLoadQueue.postRunnable(() -> {\n"
            "            CacheImage img = imageLoadingByUrl.get(location);\n"
            "            if (img != null) {\n"
            "                img.setImageAndClear(null, null);\n"
            "            }\n"
            "        });\n"
            "    }",
        ],
        "    private void fileDidFailedLoad(final String location, int canceled) {\n"
        "        if (canceled == 1) {\n"
        "            return;\n"
        "        }\n"
        "        imageLoadQueue.postRunnable(() -> {\n"
        "            CacheImage img = imageLoadingByUrl.get(location);\n"
        "            if (img == null) {\n"
        "                return;\n"
        "            }\n"
        "            boolean isPeerAvatar = img.imageLocation != null\n"
        "                    && img.imageLocation.photoPeer != null\n"
        "                    && img.imageLocation.location != null\n"
        "                    && !img.imageReceiverArray.isEmpty();\n"
        "            if (isPeerAvatar && img.colgramAvatarRetryCount < COLGRAM_MAX_AVATAR_RETRIES && ApplicationLoader.isNetworkOnline()) {\n"
        "                int attempt = img.colgramAvatarRetryCount++;\n"
        "                long delayMs = COLGRAM_AVATAR_RETRY_DELAYS_MS[Math.min(attempt, COLGRAM_AVATAR_RETRY_DELAYS_MS.length - 1)];\n"
        "                if (img.colgramAvatarRetryRunnable != null) {\n"
        "                    imageLoadQueue.cancelRunnable(img.colgramAvatarRetryRunnable);\n"
        "                }\n"
        "                final int retryCacheType = (img.cacheType == 0 && (img.size <= 0 || img.imageLocation.key != null)) ? 1 : img.cacheType;\n"
        "                Runnable retryTask = () -> {\n"
        "                    if (imageLoadingByUrl.get(location) != img || img.imageReceiverArray.isEmpty()\n"
        "                            || img.imageLocation == null || img.imageLocation.location == null) {\n"
        "                        return;\n"
        "                    }\n"
        "                    img.colgramAvatarRetryRunnable = null;\n"
        "                    FileLoader.getInstance(img.currentAccount).loadFile(\n"
        "                            img.imageLocation, img.parentObject, img.ext, FileLoader.PRIORITY_AVATAR, retryCacheType);\n"
        "                };\n"
        "                img.colgramAvatarRetryRunnable = retryTask;\n"
        "                imageLoadQueue.postRunnable(retryTask, delayMs);\n"
        "                return;\n"
        "            }\n"
        "            if (isPeerAvatar) {\n"
        "                colgramRegisterReconnectAvatarReceivers(new ArrayList<>(img.imageReceiverArray));\n"
        "            }\n"
        "            img.setImageAndClear(null, null);\n"
        "        });\n"
        "    }",
        "ImageLoader.java bounded retry & reconnect recovery for failed peer avatars (CG69)",
        marker="boolean isPeerAvatar = img.imageLocation != null",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_messages_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "MessagesController.java")
    changed = 0
    if _patch_once(
        path,
        [
            "        boolean updateStatus = false;\n"
            "        int count = users.size();\n"
            "        for (int a = 0; a < count; a++) {\n"
            "            TLRPC.User user = users.get(a);\n"
            "            if (putUser(user, fromCache)) {\n"
            "                updateStatus = true;\n"
            "            }",
        ],
        "        boolean updateStatus = false;\n"
        "        boolean colgramUpdateAvatar = false; // colgram-cg69-put-peer-avatar-notify\n"
        "        int count = users.size();\n"
        "        for (int a = 0; a < count; a++) {\n"
        "            TLRPC.User user = users.get(a);\n"
        "            TLRPC.User colgramPrev = (!fromCache && user != null) ? this.users.get(user.id) : null;\n"
        "            if (putUser(user, fromCache)) {\n"
        "                updateStatus = true;\n"
        "            }\n"
        "            if (colgramPrev != null && colgramPrev != user && user.photo != null && (!user.min || user.apply_min_photo)) {\n"
        "                if ((colgramPrev.access_hash == 0 && user.access_hash != 0)\n"
        "                        || (colgramPrev.min && !user.min && user.access_hash != 0)\n"
        "                        || colgramPrev.photo == null\n"
        "                        || colgramPrev.photo.photo_id != user.photo.photo_id) {\n"
        "                    colgramUpdateAvatar = true;\n"
        "                }\n"
        "            }",
        "MessagesController.java putUsers detect upgraded user avatar/access_hash (CG69)",
        marker="boolean colgramUpdateAvatar = false; // colgram-cg69-put-peer-avatar-notify",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "        if (updateStatus) {\n"
            "            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_STATUS));\n"
            "        }\n"
            "    }\n"
            "\n"
            "    public void putChat(",
        ],
        "        final int colgramMask = (updateStatus ? UPDATE_MASK_STATUS : 0) | (colgramUpdateAvatar ? UPDATE_MASK_AVATAR : 0);\n"
        "        if (colgramMask != 0) {\n"
        "            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, colgramMask));\n"
        "        }\n"
        "    }\n"
        "\n"
        "    public void putChat(",
        "MessagesController.java putUsers emit UPDATE_MASK_AVATAR on peer upgrade (CG69)",
        marker="final int colgramMask = (updateStatus ? UPDATE_MASK_STATUS : 0) | (colgramUpdateAvatar ? UPDATE_MASK_AVATAR : 0);",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "    public void putChats(ArrayList<TLRPC.Chat> chats, boolean fromCache) {\n"
            "        if (chats == null || chats.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        int count = chats.size();\n"
            "        for (int a = 0; a < count; a++) {\n"
            "            TLRPC.Chat chat = chats.get(a);\n"
            "            putChat(chat, fromCache);",
        ],
        "    public void putChats(ArrayList<TLRPC.Chat> chats, boolean fromCache) {\n"
        "        if (chats == null || chats.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        boolean colgramUpdateChatAvatar = false; // colgram-cg69-put-peer-avatar-notify\n"
        "        int count = chats.size();\n"
        "        for (int a = 0; a < count; a++) {\n"
        "            TLRPC.Chat chat = chats.get(a);\n"
        "            TLRPC.Chat colgramPrevChat = (!fromCache && chat != null) ? this.chats.get(chat.id) : null;\n"
        "            putChat(chat, fromCache);\n"
        "            if (colgramPrevChat != null && colgramPrevChat != chat && chat.photo != null\n"
        "                    && ((colgramPrevChat.access_hash == 0 && chat.access_hash != 0)\n"
        "                            || (colgramPrevChat.min && !chat.min)\n"
        "                            || colgramPrevChat.photo == null\n"
        "                            || colgramPrevChat.photo.photo_id != chat.photo.photo_id)) {\n"
        "                colgramUpdateChatAvatar = true;\n"
        "            }",
        "MessagesController.java putChats detect upgraded chat avatar/access_hash (CG69)",
        marker="boolean colgramUpdateChatAvatar = false; // colgram-cg69-put-peer-avatar-notify",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "                org.colgram.core.ColgramHookHandler.recordPeerProfileSnapshot(currentAccount, -chat.id, colgramTitle, colgramUn != null ? colgramUn : \"\", null, chat.photo != null ? chat.photo.photo_id : 0L);\n"
            "            }\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private void addOrRemoveActiveVoiceChat(",
        ],
        "                org.colgram.core.ColgramHookHandler.recordPeerProfileSnapshot(currentAccount, -chat.id, colgramTitle, colgramUn != null ? colgramUn : \"\", null, chat.photo != null ? chat.photo.photo_id : 0L);\n"
        "            }\n"
        "        }\n"
        "        if (colgramUpdateChatAvatar) {\n"
        "            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_CHAT_AVATAR));\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void addOrRemoveActiveVoiceChat(",
        "MessagesController.java putChats emit UPDATE_MASK_CHAT_AVATAR on peer upgrade (CG69)",
        marker="if (colgramUpdateChatAvatar) {",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def apply(target_repo: str, eol_patch_fn=None) -> int:
    msg_dir = os.path.join(
        target_repo, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger"
    )
    total = 0
    total += _patch_file_loader_priority_queue(msg_dir, eol_patch_fn)
    total += _patch_file_loader(msg_dir, eol_patch_fn)
    total += _patch_file_load_operation(msg_dir, eol_patch_fn)
    total += _patch_image_loader(msg_dir, eol_patch_fn)
    total += _patch_messages_controller(msg_dir, eol_patch_fn)
    if total:
        print(f" [+] {MARKER_PREFIX}: applied {total} patch(es)")
    else:
        print(f" [=] {MARKER_PREFIX}: already applied")
    return total

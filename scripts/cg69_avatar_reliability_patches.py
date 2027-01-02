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
            "    private int datacenterId;\n",
        ],
        "    private int datacenterId;\n"
        "    int colgramGetDatacenterId() { return datacenterId; } // colgram-cg70-dc-accessor\n"
        "    void colgramSetDatacenterId(int dcId) { if (dcId > 0) { datacenterId = dcId; } }\n",
        "FileLoadOperation.java package-private datacenterId accessor/mutator (CG70)",
        marker="// colgram-cg70-dc-accessor",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    norm_flo_pre, _ = _read_norm(path)
    _flo_already_small_avatar = (
        "if (isSmallOrThumbOrAvatar) {\n                downloadChunkSize = 1024 * 32;" in norm_flo_pre
        or "COLGRAM_CG84_MEDIUM_STICKER_CHUNKS_V2 = 1" in norm_flo_pre
        or "COLGRAM_CG84_MEDIUM_STICKER_CHUNKS = 1" in norm_flo_pre
    )
    if not _flo_already_small_avatar and _patch_once(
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
            "        if (finalFileExist && (parentObject instanceof TLRPC.TL_theme || (totalBytesCount != 0 && !ungzip && totalBytesCount != cacheFileFinal.length())) && !delegate.isLocallyCreatedFile(cacheFileFinal.toString()) && !org.colgram.core.ColgramUnlimitedMemory.isColgramManagedFile(cacheFileFinal)) {",
        ],
        "        if (finalFileExist && (parentObject instanceof TLRPC.TL_theme || (totalBytesCount != 0 && !ungzip && totalBytesCount != cacheFileFinal.length()) || (totalBytesCount == 0 && !ungzip && cacheFileFinal.length() == 0L)) && !delegate.isLocallyCreatedFile(cacheFileFinal.toString()) && !org.colgram.core.ColgramUnlimitedMemory.isColgramManagedFile(cacheFileFinal)) { // colgram-cg70-delete-zero-final",
        "FileLoadOperation.java delete 0-byte cacheFileFinal when totalBytesCount == 0 (CG70)",
        marker="// colgram-cg70-delete-zero-final",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    norm_flo, _ = _read_norm(path)
    if "colgram-cg70-peer-ref-errors" not in norm_flo:
        cg69_peer_block = (
            "                    } else if (!requestedReference && parentObject != null\n"
            "                            && location instanceof TLRPC.TL_inputPeerPhotoFileLocation\n"
            "                            && error.text != null\n"
            "                            && (\"LOCATION_INVALID\".equals(error.text)\n"
            "                                    || \"PHOTO_ID_INVALID\".equals(error.text)\n"
            "                                    || \"PEER_ID_INVALID\".equals(error.text)\n"
            "                                    || \"FILE_ID_INVALID\".equals(error.text)\n"
            "                                    || \"CHANNEL_INVALID\".equals(error.text))) { // colgram-cg69-avatar-peer-ref-refresh\n"
            "                        requestReference(requestInfo);\n"
            "                        return;"
        )
        cg70_peer_block = (
            "                    } else if (!requestedReference && parentObject != null\n"
            "                            && location instanceof TLRPC.TL_inputPeerPhotoFileLocation\n"
            "                            && error.text != null\n"
            "                            && (\"LOCATION_INVALID\".equals(error.text)\n"
            "                                    || \"PHOTO_ID_INVALID\".equals(error.text)\n"
            "                                    || \"PEER_ID_INVALID\".equals(error.text)\n"
            "                                    || \"FILE_ID_INVALID\".equals(error.text)\n"
            "                                    || \"CHANNEL_INVALID\".equals(error.text)\n"
            "                                    || \"VOLUME_LOC_NOT_FOUND\".equals(error.text)\n"
            "                                    || \"PHOTO_EXT_INVALID\".equals(error.text)\n"
            "                                    || \"USER_ID_INVALID\".equals(error.text)\n"
            "                                    || \"CHAT_ID_INVALID\".equals(error.text)\n"
            "                                    || \"CHANNEL_PRIVATE\".equals(error.text)\n"
            "                                    || \"AUTH_BYTES_INVALID\".equals(error.text))) { // colgram-cg69-avatar-peer-ref-refresh colgram-cg70-peer-ref-errors\n"
            "                        requestReference(requestInfo);\n"
            "                        return;"
        )
        upstream_ref_block = (
            "                    } else if (FileRefController.isFileRefError(error.text)) {\n"
            "                        requestReference(requestInfo);\n"
            "                        return;"
        )
        upstream_ref_block_135 = (
            "                    } else if (!requestInfo.isCdn && FileRefController.isFileRefError(error.text)) {\n"
            "                        requestReference(requestInfo);\n"
            "                        return;"
        )
        if cg69_peer_block in norm_flo:
            if _patch_once(
                path,
                [cg69_peer_block],
                cg70_peer_block,
                "FileLoadOperation.java expand peer avatar ref errors (CG70)",
                marker="colgram-cg70-peer-ref-errors",
                eol_patch_fn=eol_patch_fn,
            ):
                changed += 1
        elif upstream_ref_block_135 in norm_flo:
            if _patch_once(
                path,
                [upstream_ref_block_135],
                upstream_ref_block_135 + "\n" + cg70_peer_block,
                "FileLoadOperation.java refresh stale peer avatar ref on expanded invalid/missing errors (CG69/CG70)",
                marker="colgram-cg70-peer-ref-errors",
                eol_patch_fn=eol_patch_fn,
            ):
                changed += 1
        else:
            if _patch_once(
                path,
                [upstream_ref_block],
                upstream_ref_block + "\n" + cg70_peer_block,
                "FileLoadOperation.java refresh stale peer avatar ref on expanded invalid/missing errors (CG69/CG70)",
                marker="colgram-cg70-peer-ref-errors",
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


def _patch_file_ref_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "FileRefController.java")
    changed = 0
    if _patch_once(
        path,
        [
            "            } else if (chat instanceof TLRPC.TL_channel || chat instanceof TLRPC.TL_community) {\n"
            "                TLRPC.TL_channels_getChannels req = new TLRPC.TL_channels_getChannels();\n"
            "                req.id.add(MessagesController.getInputChannel(chat));\n"
            "                getConnectionsManager().sendRequest(req, (response, error) -> onRequestComplete(locationKey, parentKey, response, error, true, false));\n"
            "            }\n"
            "        } else if (parentObject instanceof String) {",
        ],
        "            } else if (chat instanceof TLRPC.TL_channel || chat instanceof TLRPC.TL_community) {\n"
        "                TLRPC.TL_channels_getChannels req = new TLRPC.TL_channels_getChannels();\n"
        "                req.id.add(MessagesController.getInputChannel(chat));\n"
        "                getConnectionsManager().sendRequest(req, (response, error) -> onRequestComplete(locationKey, parentKey, response, error, true, false));\n"
        "            } else {\n"
        "                onRequestComplete(locationKey, parentKey, null, null, false, false); // colgram-cg70-chat-forbidden-cleanup\n"
        "            }\n"
        "        } else if (parentObject instanceof String) {",
        "FileRefController.java clean up requester maps for forbidden chats (CG70)",
        marker="// colgram-cg70-chat-forbidden-cleanup",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "                } else {\n"
            "                    sendErrorToObject(args, 0);\n"
            "                }\n"
            "            } else {\n"
            "                sendErrorToObject(args, 0);\n"
            "            }\n"
            "        } else if (parentObject instanceof TLRPC.TL_messages_stickerSet) {",
        ],
        "                } else {\n"
        "                    onRequestComplete(locationKey, parentKey, null, null, false, false); // colgram-cg70-req-cleanup\n"
        "                }\n"
        "            } else {\n"
        "                onRequestComplete(locationKey, parentKey, null, null, false, false);\n"
        "            }\n"
        "        } else if (parentObject instanceof TLRPC.TL_messages_stickerSet) {",
        "FileRefController.java clean up requester maps on unknown String parentObject (CG70)",
        marker="// colgram-cg70-req-cleanup",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "        } else {\n"
            "            sendErrorToObject(args, 0);\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private boolean isSameReference(byte[] oldRef, byte[] newRef) {",
        ],
        "        } else {\n"
        "            onRequestComplete(locationKey, parentKey, null, null, false, false); // colgram-cg70-req-end-cleanup\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private boolean colgramIsSameInputPeer(TLRPC.InputPeer a, TLRPC.InputPeer b) { // colgram-cg70-peer-loc-helpers\n"
        "        if (a == b) {\n"
        "            return true;\n"
        "        }\n"
        "        if (a == null || b == null || a.getClass() != b.getClass()) {\n"
        "            return false;\n"
        "        }\n"
        "        if (a instanceof TLRPC.TL_inputPeerUserFromMessage) {\n"
        "            TLRPC.TL_inputPeerUserFromMessage pa = (TLRPC.TL_inputPeerUserFromMessage) a;\n"
        "            TLRPC.TL_inputPeerUserFromMessage pb = (TLRPC.TL_inputPeerUserFromMessage) b;\n"
        "            return pa.user_id == pb.user_id && pa.msg_id == pb.msg_id && colgramIsSameInputPeer(pa.peer, pb.peer);\n"
        "        }\n"
        "        if (a instanceof TLRPC.TL_inputPeerChannelFromMessage) {\n"
        "            TLRPC.TL_inputPeerChannelFromMessage pa = (TLRPC.TL_inputPeerChannelFromMessage) a;\n"
        "            TLRPC.TL_inputPeerChannelFromMessage pb = (TLRPC.TL_inputPeerChannelFromMessage) b;\n"
        "            return pa.channel_id == pb.channel_id && pa.msg_id == pb.msg_id && colgramIsSameInputPeer(pa.peer, pb.peer);\n"
        "        }\n"
        "        return a.user_id == b.user_id && a.channel_id == b.channel_id && a.chat_id == b.chat_id && a.access_hash == b.access_hash;\n"
        "    }\n"
        "\n"
        "    private boolean colgramIsSameLocation(TLRPC.InputFileLocation oldLoc, TLRPC.InputFileLocation newLoc) {\n"
        "        if (oldLoc instanceof TLRPC.TL_inputPeerPhotoFileLocation && newLoc instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "            TLRPC.TL_inputPeerPhotoFileLocation op = (TLRPC.TL_inputPeerPhotoFileLocation) oldLoc;\n"
        "            TLRPC.TL_inputPeerPhotoFileLocation np = (TLRPC.TL_inputPeerPhotoFileLocation) newLoc;\n"
        "            return op.photo_id == np.photo_id && op.big == np.big && colgramIsSameInputPeer(op.peer, np.peer);\n"
        "        }\n"
        "        return isSameReference(oldLoc != null ? oldLoc.file_reference : null, newLoc != null ? newLoc.file_reference : null);\n"
        "    }\n"
        "\n"
        "    private int colgramExtractPeerPhotoDcId(TLRPC.User user, TLRPC.Chat chat, boolean big) {\n"
        "        if (user != null && user.photo != null && !(user.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) {\n"
        "            if (user.photo.dc_id != 0) {\n"
        "                return user.photo.dc_id;\n"
        "            }\n"
        "            TLRPC.FileLocation fl = big ? user.photo.photo_big : user.photo.photo_small;\n"
        "            return fl != null ? fl.dc_id : 0;\n"
        "        }\n"
        "        if (chat != null && chat.photo != null && !(chat.photo instanceof TLRPC.TL_chatPhotoEmpty)) {\n"
        "            if (chat.photo.dc_id != 0) {\n"
        "                return chat.photo.dc_id;\n"
        "            }\n"
        "            TLRPC.FileLocation fl = big ? chat.photo.photo_big : chat.photo.photo_small;\n"
        "            return fl != null ? fl.dc_id : 0;\n"
        "        }\n"
        "        return 0;\n"
        "    }\n"
        "\n"
        "    private int colgramLookupPeerPhotoDcId(TLRPC.InputFileLocation loc) {\n"
        "        if (!(loc instanceof TLRPC.TL_inputPeerPhotoFileLocation)) {\n"
        "            return 0;\n"
        "        }\n"
        "        TLRPC.TL_inputPeerPhotoFileLocation pl = (TLRPC.TL_inputPeerPhotoFileLocation) loc;\n"
        "        if (pl.peer == null) {\n"
        "            return 0;\n"
        "        }\n"
        "        if (pl.peer.user_id != 0) {\n"
        "            return colgramExtractPeerPhotoDcId(getMessagesController().getUser(pl.peer.user_id), null, pl.big);\n"
        "        }\n"
        "        long cid = pl.peer.channel_id != 0 ? pl.peer.channel_id : pl.peer.chat_id;\n"
        "        if (cid != 0) {\n"
        "            return colgramExtractPeerPhotoDcId(null, getMessagesController().getChat(cid), pl.big);\n"
        "        }\n"
        "        return 0;\n"
        "    }\n"
        "\n"
        "    private boolean isSameReference(byte[] oldRef, byte[] newRef) {",
        "FileRefController.java peer location compare/DC helpers & fallback cleanup (CG70)",
        marker="// colgram-cg70-peer-loc-helpers",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "            if (locationReplacement != null) {\n"
            "                if (fromCache && isSameReference(fileLoadOperation.location.file_reference, locationReplacement.file_reference)) {\n"
            "                    return false;\n"
            "                }",
        ],
        "            if (locationReplacement != null) {\n"
        "                if (fromCache && colgramIsSameLocation(fileLoadOperation.location, locationReplacement)) { // colgram-cg70-update-ref-peer-cmp\n"
        "                    if (locationReplacement instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "                        int colgramCachedDc = colgramLookupPeerPhotoDcId(locationReplacement);\n"
        "                        if (colgramCachedDc <= 0 || colgramCachedDc == fileLoadOperation.colgramGetDatacenterId()) {\n"
        "                            return false;\n"
        "                        }\n"
        "                        fileLoadOperation.colgramSetDatacenterId(colgramCachedDc);\n"
        "                    } else {\n"
        "                        return false;\n"
        "                    }\n"
        "                } else if (fromCache && locationReplacement instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "                    int colgramCachedDc = colgramLookupPeerPhotoDcId(locationReplacement);\n"
        "                    if (colgramCachedDc > 0) {\n"
        "                        fileLoadOperation.colgramSetDatacenterId(colgramCachedDc);\n"
        "                    }\n"
        "                }",
        "FileRefController.java onUpdateObjectReference compare peer photo location & sync cached DC (CG70)",
        marker="// colgram-cg70-update-ref-peer-cmp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "                        if (object instanceof TLRPC.User) {\n"
            "                            TLRPC.User user = (TLRPC.User) object;\n"
            "                            result = getFileReference(user, requester.location, needReplacement, locationReplacement);\n"
            "                            if (cache && result != null) {\n"
            "                                ArrayList<TLRPC.User> arrayList1 = new ArrayList<>();\n"
            "                                arrayList1.add(user);\n"
            "                                getMessagesStorage().putUsersAndChats(arrayList1, null, true, true);\n"
            "                                AndroidUtilities.runOnUIThread(() -> getMessagesController().putUser(user, false));\n"
            "                            }\n"
            "                        } else if (object instanceof TLRPC.Chat) {\n"
            "                            TLRPC.Chat chat = (TLRPC.Chat) object;\n"
            "                            result = getFileReference(chat, requester.location, needReplacement, locationReplacement);\n"
            "                            if (cache && result != null) {\n"
            "                                ArrayList<TLRPC.Chat> arrayList1 = new ArrayList<>();\n"
            "                                arrayList1.add(chat);\n"
            "                                getMessagesStorage().putUsersAndChats(null, arrayList1, true, true);\n"
            "                                AndroidUtilities.runOnUIThread(() -> getMessagesController().putChat(chat, false));\n"
            "                            }\n"
            "                        }",
            "                        } else if (object instanceof TLRPC.User) {\n"
            "                            TLRPC.User user = (TLRPC.User) object;\n"
            "                            result = getFileReference(user, requester.location, needReplacement, locationReplacement);\n"
            "                            if (cache && result != null) {\n"
            "                                ArrayList<TLRPC.User> arrayList1 = new ArrayList<>();\n"
            "                                arrayList1.add(user);\n"
            "                                getMessagesStorage().putUsersAndChats(arrayList1, null, true, true);\n"
            "                                AndroidUtilities.runOnUIThread(() -> getMessagesController().putUser(user, false));\n"
            "                            }\n"
            "                        } else if (object instanceof TLRPC.Chat) {\n"
            "                            TLRPC.Chat chat = (TLRPC.Chat) object;\n"
            "                            result = getFileReference(chat, requester.location, needReplacement, locationReplacement);\n"
            "                            if (cache && result != null) {\n"
            "                                ArrayList<TLRPC.Chat> arrayList1 = new ArrayList<>();\n"
            "                                arrayList1.add(chat);\n"
            "                                getMessagesStorage().putUsersAndChats(null, arrayList1, true, true);\n"
            "                                AndroidUtilities.runOnUIThread(() -> getMessagesController().putChat(chat, false));\n"
            "                            }\n"
            "                        }",
        ],
        "                        } else if (object instanceof TLRPC.User) { // colgram-cg70-onreq-vector-peers\n"
        "                            TLRPC.User user = (TLRPC.User) object;\n"
        "                            result = getFileReference(user, requester.location, needReplacement, locationReplacement);\n"
        "                            if (cache) {\n"
        "                                ArrayList<TLRPC.User> arrayList1 = new ArrayList<>();\n"
        "                                arrayList1.add(user);\n"
        "                                getMessagesStorage().putUsersAndChats(arrayList1, null, true, true);\n"
        "                                AndroidUtilities.runOnUIThread(() -> getMessagesController().putUsers(arrayList1, false));\n"
        "                            }\n"
        "                            if (result != null && requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
        "                                boolean colgramBig = requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && ((TLRPC.TL_inputPeerPhotoFileLocation) requester.location).big;\n"
        "                                ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(colgramExtractPeerPhotoDcId(user, null, colgramBig));\n"
        "                            }\n"
        "                        } else if (object instanceof TLRPC.Chat) {\n"
        "                            TLRPC.Chat chat = (TLRPC.Chat) object;\n"
        "                            result = getFileReference(chat, requester.location, needReplacement, locationReplacement);\n"
        "                            if (cache) {\n"
        "                                ArrayList<TLRPC.Chat> arrayList1 = new ArrayList<>();\n"
        "                                arrayList1.add(chat);\n"
        "                                getMessagesStorage().putUsersAndChats(null, arrayList1, true, true);\n"
        "                                AndroidUtilities.runOnUIThread(() -> getMessagesController().putChats(arrayList1, false));\n"
        "                            }\n"
        "                            if (result != null && requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
        "                                boolean colgramBig = requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && ((TLRPC.TL_inputPeerPhotoFileLocation) requester.location).big;\n"
        "                                ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(colgramExtractPeerPhotoDcId(null, chat, colgramBig));\n"
        "                            }\n"
        "                        }",
        "FileRefController.java persist/notify Vector peers & update FileLoadOperation DC (CG70)",
        marker="// colgram-cg70-onreq-vector-peers",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "            } else if (response instanceof TLRPC.TL_messages_chats) {\n"
            "                TLRPC.TL_messages_chats res = (TLRPC.TL_messages_chats) response;\n"
            "                if (!res.chats.isEmpty()) {\n"
            "                    for (int i = 0, size10 = res.chats.size(); i < size10; i++) {\n"
            "                        TLRPC.Chat chat = res.chats.get(i);\n"
            "                        result = getFileReference(chat, requester.location, needReplacement, locationReplacement);\n"
            "                        if (result != null) {\n"
            "                            if (cache) {\n"
            "                                ArrayList<TLRPC.Chat> arrayList1 = new ArrayList<>();\n"
            "                                arrayList1.add(chat);\n"
            "                                getMessagesStorage().putUsersAndChats(null, arrayList1, true, true);\n"
            "                                AndroidUtilities.runOnUIThread(() -> getMessagesController().putChat(chat, false));\n"
            "                            }\n"
            "                            break;\n"
            "                        }\n"
            "                    }\n"
            "                }",
        ],
        "            } else if (response instanceof TLRPC.TL_messages_chats) { // colgram-cg70-onreq-chats\n"
        "                TLRPC.TL_messages_chats res = (TLRPC.TL_messages_chats) response;\n"
        "                if (!res.chats.isEmpty()) {\n"
        "                    for (int i = 0, size10 = res.chats.size(); i < size10; i++) {\n"
        "                        TLRPC.Chat chat = res.chats.get(i);\n"
        "                        result = getFileReference(chat, requester.location, needReplacement, locationReplacement);\n"
        "                        if (cache) {\n"
        "                            ArrayList<TLRPC.Chat> arrayList1 = new ArrayList<>();\n"
        "                            arrayList1.add(chat);\n"
        "                            getMessagesStorage().putUsersAndChats(null, arrayList1, true, true);\n"
        "                            AndroidUtilities.runOnUIThread(() -> getMessagesController().putChats(arrayList1, false));\n"
        "                        }\n"
        "                        if (result != null) {\n"
        "                            if (requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
        "                                boolean colgramBig = requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation && ((TLRPC.TL_inputPeerPhotoFileLocation) requester.location).big;\n"
        "                                ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(colgramExtractPeerPhotoDcId(null, chat, colgramBig));\n"
        "                            }\n"
        "                            break;\n"
        "                        }\n"
        "                    }\n"
        "                }",
        "FileRefController.java persist/notify TL_messages_chats & update FileLoadOperation DC (CG70)",
        marker="// colgram-cg70-onreq-chats",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "            if (locationReplacement != null) {\n"
            "                if (isSameReference(fileLoadOperation.location.file_reference, locationReplacement.file_reference)) {\n"
            "                    return false;\n"
            "                }",
        ],
        "            if (locationReplacement != null) {\n"
        "                if (colgramIsSameLocation(fileLoadOperation.location, locationReplacement)) { // colgram-cg70-cache-ref-peer-cmp\n"
        "                    if (locationReplacement instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "                        int colgramCachedDc = colgramLookupPeerPhotoDcId(locationReplacement);\n"
        "                        if (colgramCachedDc <= 0 || colgramCachedDc == fileLoadOperation.colgramGetDatacenterId()) {\n"
        "                            return false;\n"
        "                        }\n"
        "                        fileLoadOperation.colgramSetDatacenterId(colgramCachedDc);\n"
        "                    } else {\n"
        "                        return false;\n"
        "                    }\n"
        "                } else if (locationReplacement instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "                    int colgramCachedDc = colgramLookupPeerPhotoDcId(locationReplacement);\n"
        "                    if (colgramCachedDc > 0) {\n"
        "                        fileLoadOperation.colgramSetDatacenterId(colgramCachedDc);\n"
        "                    }\n"
        "                }",
        "FileRefController.java applyCachedFileReference compare peer photo location & sync DC (CG70)",
        marker="// colgram-cg70-cache-ref-peer-cmp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    if _patch_once(
        path,
        [
            "    private byte[] getFileReference(TLRPC.User user, TLRPC.InputFileLocation location, boolean[] needReplacement, TLRPC.InputFileLocation[] replacement) {\n"
            "        if (user == null || user.photo == null || !(location instanceof TLRPC.TL_inputFileLocation)) {\n"
            "            return null;\n"
            "        }\n"
            "        byte[] result = getFileReference(user.photo.photo_small, location, needReplacement);\n"
            "        if (getPeerReferenceReplacement(user, null, false, location, replacement, needReplacement)) {\n"
            "            return new byte[0];\n"
            "        }\n"
            "        if (result == null) {\n"
            "            result = getFileReference(user.photo.photo_big, location, needReplacement);\n"
            "            if (getPeerReferenceReplacement(user, null, true, location, replacement, needReplacement)) {\n"
            "                return new byte[0];\n"
            "            }\n"
            "        }\n"
            "        return result;\n"
            "    }\n"
            "\n"
            "    private byte[] getFileReference(TLRPC.Chat chat, TLRPC.InputFileLocation location, boolean[] needReplacement, TLRPC.InputFileLocation[] replacement) {\n"
            "        if (chat == null || chat.photo == null || !(location instanceof TLRPC.TL_inputFileLocation) && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation)) {\n"
            "            return null;\n"
            "        }\n"
            "        if (location instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
            "            needReplacement[0] = true;\n"
            "            if (getPeerReferenceReplacement(null, chat, false, location, replacement, needReplacement)) {\n"
            "                return new byte[0];\n"
            "            }\n"
            "            return null;\n"
            "        } else {",
        ],
        "    private byte[] getFileReference(TLRPC.User user, TLRPC.InputFileLocation location, boolean[] needReplacement, TLRPC.InputFileLocation[] replacement) { // colgram-cg70-peer-photo-user-chat\n"
        "        if (user == null || user.photo == null || user.photo instanceof TLRPC.TL_userProfilePhotoEmpty || user.photo.photo_id == 0 || (!(location instanceof TLRPC.TL_inputFileLocation) && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation))) {\n"
        "            return null;\n"
        "        }\n"
        "        if (location instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "            boolean colgramBig = ((TLRPC.TL_inputPeerPhotoFileLocation) location).big;\n"
        "            needReplacement[0] = true;\n"
        "            if (getPeerReferenceReplacement(user, null, colgramBig, location, replacement, needReplacement)) {\n"
        "                return new byte[0];\n"
        "            }\n"
        "            return null;\n"
        "        }\n"
        "        byte[] result = getFileReference(user.photo.photo_small, location, needReplacement);\n"
        "        if (getPeerReferenceReplacement(user, null, false, location, replacement, needReplacement)) {\n"
        "            return new byte[0];\n"
        "        }\n"
        "        if (result == null) {\n"
        "            result = getFileReference(user.photo.photo_big, location, needReplacement);\n"
        "            if (getPeerReferenceReplacement(user, null, true, location, replacement, needReplacement)) {\n"
        "                return new byte[0];\n"
        "            }\n"
        "        }\n"
        "        return result;\n"
        "    }\n"
        "\n"
        "    private byte[] getFileReference(TLRPC.Chat chat, TLRPC.InputFileLocation location, boolean[] needReplacement, TLRPC.InputFileLocation[] replacement) {\n"
        "        if (chat == null || chat.photo == null || chat.photo instanceof TLRPC.TL_chatPhotoEmpty || chat.photo.photo_id == 0 || (!(location instanceof TLRPC.TL_inputFileLocation) && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation))) {\n"
        "            return null;\n"
        "        }\n"
        "        if (location instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "            boolean colgramBig = ((TLRPC.TL_inputPeerPhotoFileLocation) location).big;\n"
        "            needReplacement[0] = true;\n"
        "            if (getPeerReferenceReplacement(null, chat, colgramBig, location, replacement, needReplacement)) {\n"
        "                return new byte[0];\n"
        "            }\n"
        "            return null;\n"
        "        } else {",
        "FileRefController.java support TL_inputPeerPhotoFileLocation for User, preserve big, reject Empty photos (CG70)",
        marker="// colgram-cg70-peer-photo-user-chat",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_image_location(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "ImageLocation.java")
    changed = 0
    if _patch_once(
        path,
        [
            "        if (ChatObject.isChannel(chat)) {\n"
            "            if (chat.access_hash == 0) {\n"
            "                return null;\n"
            "            }\n"
            "            inputPeer = new TLRPC.TL_inputPeerChannel();\n"
            "            inputPeer.channel_id = chat.id;\n"
            "            inputPeer.access_hash = chat.access_hash;\n"
            "        } else {",
        ],
        "        if (ChatObject.isChannel(chat)) {\n"
        "            if (chat.access_hash == 0) {\n"
        "                if (chat.fromMessageDialogId != 0 && chat.fromMessageId != 0) { // colgram-cg70-chat-from-message-peer\n"
        "                    final TLRPC.TL_inputPeerChannelFromMessage inputPeerChannelFromMessage = new TLRPC.TL_inputPeerChannelFromMessage();\n"
        "                    inputPeerChannelFromMessage.channel_id = chat.id;\n"
        "                    inputPeerChannelFromMessage.peer = MessagesController.getInstance(currentAccount).getInputPeer(chat.fromMessageDialogId);\n"
        "                    inputPeerChannelFromMessage.msg_id = chat.fromMessageId;\n"
        "                    inputPeer = inputPeerChannelFromMessage;\n"
        "                } else {\n"
        "                    return null;\n"
        "                }\n"
        "            } else {\n"
        "                inputPeer = new TLRPC.TL_inputPeerChannel();\n"
        "                inputPeer.channel_id = chat.id;\n"
        "                inputPeer.access_hash = chat.access_hash;\n"
        "            }\n"
        "        } else {",
        "ImageLocation.java support TL_inputPeerChannelFromMessage in getForChat (CG70)",
        marker="// colgram-cg70-chat-from-message-peer",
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
            "                    if (onlyCache || cacheFileExists || cacheFile.exists()) {",
        ],
        "                    // colgram-cg70-reject-zero-cache-file\n"
        "                    if (!onlyCache && cacheFile != null && cacheFile.isFile() && cacheFile.length() == 0L) {\n"
        "                        try { cacheFile.delete(); } catch (Throwable ignored) {}\n"
        "                        cacheFileExists = false;\n"
        "                    }\n"
        "                    if (onlyCache || cacheFileExists || cacheFile.exists()) {",
        "ImageLoader.java reject/delete 0-byte non-onlyCache image cache file (CG70)",
        marker="// colgram-cg70-reject-zero-cache-file",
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
        "            boolean colgramValidAccount = img.currentAccount >= 0 && img.currentAccount < UserConfig.MAX_ACCOUNT_COUNT; // colgram-cg70-retry-fresh-peer\n"
        "            if (isPeerAvatar && colgramValidAccount && img.colgramAvatarRetryCount < COLGRAM_MAX_AVATAR_RETRIES && ApplicationLoader.isNetworkOnline()) {\n"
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
        "                    int acc = img.currentAccount;\n"
        "                    if (acc < 0 || acc >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
        "                        img.setImageAndClear(null, null);\n"
        "                        return;\n"
        "                    }\n"
        "                    TLRPC.InputPeer peer = img.imageLocation.photoPeer;\n"
        "                    if (peer != null) {\n"
        "                        MessagesController mc = MessagesController.getInstance(acc);\n"
        "                        boolean big = img.imageLocation.photoPeerType == ImageLocation.TYPE_BIG;\n"
        "                        if (peer.user_id != 0) {\n"
        "                            TLRPC.User liveUser = mc.getUser(peer.user_id);\n"
        "                            if (liveUser != null) {\n"
        "                                long livePhotoId = (liveUser.photo != null && !(liveUser.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) ? liveUser.photo.photo_id : 0L;\n"
        "                                int liveDcId = (liveUser.photo != null && !(liveUser.photo instanceof TLRPC.TL_userProfilePhotoEmpty))\n"
        "                                        ? (liveUser.photo.dc_id != 0 ? liveUser.photo.dc_id : ((big ? liveUser.photo.photo_big : liveUser.photo.photo_small) != null ? (big ? liveUser.photo.photo_big : liveUser.photo.photo_small).dc_id : 0))\n"
        "                                        : 0;\n"
        "                                if (livePhotoId != img.imageLocation.photoId\n"
        "                                        || (img.imageLocation.dc_id != 0 && liveDcId != 0 && liveDcId != img.imageLocation.dc_id)\n"
        "                                        || (liveUser.access_hash != 0L && peer.access_hash != liveUser.access_hash)) {\n"
        "                                    img.setImageAndClear(null, null);\n"
        "                                    AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR));\n"
        "                                    return;\n"
        "                                }\n"
        "                            }\n"
        "                        } else {\n"
        "                            long cid = peer.channel_id != 0 ? peer.channel_id : peer.chat_id;\n"
        "                            if (cid != 0) {\n"
        "                                TLRPC.Chat liveChat = mc.getChat(cid);\n"
        "                                if (liveChat != null) {\n"
        "                                    long livePhotoId = (liveChat.photo != null && !(liveChat.photo instanceof TLRPC.TL_chatPhotoEmpty)) ? liveChat.photo.photo_id : 0L;\n"
        "                                    int liveDcId = (liveChat.photo != null && !(liveChat.photo instanceof TLRPC.TL_chatPhotoEmpty))\n"
        "                                            ? (liveChat.photo.dc_id != 0 ? liveChat.photo.dc_id : ((big ? liveChat.photo.photo_big : liveChat.photo.photo_small) != null ? (big ? liveChat.photo.photo_big : liveChat.photo.photo_small).dc_id : 0))\n"
        "                                            : 0;\n"
        "                                    if (livePhotoId != img.imageLocation.photoId\n"
        "                                            || (img.imageLocation.dc_id != 0 && liveDcId != 0 && liveDcId != img.imageLocation.dc_id)\n"
        "                                            || (peer.channel_id != 0 && liveChat.access_hash != 0L && peer.access_hash != liveChat.access_hash)) {\n"
        "                                        img.setImageAndClear(null, null);\n"
        "                                        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT_AVATAR));\n"
        "                                        return;\n"
        "                                    }\n"
        "                                }\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                    FileLoader.getInstance(acc).loadFile(\n"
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
        "ImageLoader.java bounded retry with account bounds check & fresh peer metadata check (CG69/CG70)",
        marker="// colgram-cg70-retry-fresh-peer",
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
        "            final boolean colgramHadPrev = colgramPrev != null && colgramPrev != user; // colgram-cg70-snapshot-peer-photo\n"
        "            final long colgramPrevAccessHash = colgramHadPrev ? colgramPrev.access_hash : 0L;\n"
        "            final boolean colgramPrevMin = colgramHadPrev && colgramPrev.min;\n"
        "            final long colgramPrevPhotoId = (colgramHadPrev && colgramPrev.photo != null && !(colgramPrev.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) ? colgramPrev.photo.photo_id : 0L;\n"
        "            if (putUser(user, fromCache)) {\n"
        "                updateStatus = true;\n"
        "            }\n"
        "            if (colgramHadPrev && user != null && (!user.min || user.apply_min_photo)) {\n"
        "                long colgramNewPhotoId = (user.photo != null && !(user.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) ? user.photo.photo_id : 0L;\n"
        "                if (colgramPrevPhotoId != colgramNewPhotoId\n"
        "                        || (colgramNewPhotoId != 0L && ((colgramPrevAccessHash == 0L && user.access_hash != 0L)\n"
        "                                || (colgramPrevMin && !user.min && user.access_hash != 0L)))) {\n"
        "                    colgramUpdateAvatar = true;\n"
        "                }\n"
        "            }",
        "MessagesController.java putUsers snapshot before putUser & notify on photo change/removal (CG69/CG70)",
        marker="// colgram-cg70-snapshot-peer-photo",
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
        "            final boolean colgramHadPrevChat = colgramPrevChat != null && colgramPrevChat != chat; // colgram-cg70-snapshot-chat-photo\n"
        "            final long colgramPrevChatAccessHash = colgramHadPrevChat ? colgramPrevChat.access_hash : 0L;\n"
        "            final boolean colgramPrevChatMin = colgramHadPrevChat && colgramPrevChat.min;\n"
        "            final long colgramPrevChatPhotoId = (colgramHadPrevChat && colgramPrevChat.photo != null && !(colgramPrevChat.photo instanceof TLRPC.TL_chatPhotoEmpty)) ? colgramPrevChat.photo.photo_id : 0L;\n"
        "            putChat(chat, fromCache);\n"
        "            if (colgramHadPrevChat && chat != null) {\n"
        "                long colgramNewChatPhotoId = (chat.photo != null && !(chat.photo instanceof TLRPC.TL_chatPhotoEmpty)) ? chat.photo.photo_id : 0L;\n"
        "                if (colgramPrevChatPhotoId != colgramNewChatPhotoId\n"
        "                        || (colgramNewChatPhotoId != 0L && ((colgramPrevChatAccessHash == 0L && chat.access_hash != 0L)\n"
        "                                || (colgramPrevChatMin && !chat.min)))) {\n"
        "                    colgramUpdateChatAvatar = true;\n"
        "                }\n"
        "            }",
        "MessagesController.java putChats snapshot before putChat & notify on photo change/removal (CG69/CG70)",
        marker="// colgram-cg70-snapshot-chat-photo",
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
            "                    colgramUpdateChatAvatar = true;\n"
            "                }\n"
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
        "    private void addOrRemoveActiveVoiceChat("
        if "recordPeerProfileSnapshot(currentAccount, -chat.id" in _read_norm(path)[0]
        else "                    colgramUpdateChatAvatar = true;\n"
        "                }\n"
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


def _patch_connections_manager(tgnet_dir: str, eol_patch_fn) -> int:
    path = os.path.join(tgnet_dir, "ConnectionsManager.java")
    changed = 0
    if _patch_once(
        path,
        [
            "                        int count = message.dc_options.size();\n"
            "                        int[] ids = new int[count];\n"
            "                        String[] ips = new String[count];\n"
            "                        boolean[] mediaOnly = new boolean[count];\n"
            "                        boolean[] cdn = new boolean[count];\n"
            "                        boolean[] ipv6 = new boolean[count];\n"
            "                        for (int i = 0; i < count; i++) {\n"
            "                            TLRPC.TL_dcOption opt = message.dc_options.get(i);\n"
            "                            if (opt != null) {\n"
            "                                ids[i] = opt.id;\n"
            "                                ips[i] = opt.ip_address;\n"
            "                                mediaOnly[i] = opt.media_only;\n"
            "                                cdn[i] = opt.cdn;\n"
            "                                ipv6[i] = opt.ipv6;\n"
            "                            }\n"
            "                        }\n"
            "                        org.colgram.core.ColgramTelegramDcAddresses.updateFromDcOptions(\n"
            "                                ApplicationLoader.applicationContext, ids, ips, mediaOnly, cdn, ipv6);",
        ],
        "                        int count = message.dc_options.size(); // colgram-cg70-dc-options-filter\n"
        "                        int[] ids = new int[count];\n"
        "                        String[] ips = new String[count];\n"
        "                        boolean[] mediaOnly = new boolean[count];\n"
        "                        boolean[] cdn = new boolean[count];\n"
        "                        boolean[] ipv6 = new boolean[count];\n"
        "                        boolean[] tcpoOnly = new boolean[count];\n"
        "                        int[] ports = new int[count];\n"
        "                        for (int i = 0; i < count; i++) {\n"
        "                            TLRPC.TL_dcOption opt = message.dc_options.get(i);\n"
        "                            if (opt != null) {\n"
        "                                ids[i] = opt.id;\n"
        "                                ips[i] = opt.ip_address;\n"
        "                                mediaOnly[i] = opt.media_only;\n"
        "                                cdn[i] = opt.cdn;\n"
        "                                ipv6[i] = opt.ipv6;\n"
        "                                tcpoOnly[i] = opt.tcpo_only;\n"
        "                                ports[i] = opt.port;\n"
        "                            }\n"
        "                        }\n"
        "                        org.colgram.core.ColgramTelegramDcAddresses.updateFromDcOptions(\n"
        "                                ApplicationLoader.applicationContext, ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports);",
        "ConnectionsManager.java pass tcpo_only & port to ColgramTelegramDcAddresses.updateFromDcOptions (CG70)",
        marker="// colgram-cg70-dc-options-filter",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def apply(target_repo: str, eol_patch_fn=None) -> int:
    msg_dir = os.path.join(
        target_repo, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger"
    )
    tgnet_dir = os.path.join(
        target_repo, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet"
    )
    total = 0
    total += _patch_file_loader_priority_queue(msg_dir, eol_patch_fn)
    total += _patch_file_loader(msg_dir, eol_patch_fn)
    total += _patch_file_load_operation(msg_dir, eol_patch_fn)
    total += _patch_file_ref_controller(msg_dir, eol_patch_fn)
    total += _patch_image_location(msg_dir, eol_patch_fn)
    total += _patch_image_loader(msg_dir, eol_patch_fn)
    total += _patch_messages_controller(msg_dir, eol_patch_fn)
    total += _patch_connections_manager(tgnet_dir, eol_patch_fn)
    if total:
        print(f" [+] {MARKER_PREFIX}: applied {total} patch(es)")
    else:
        print(f" [=] {MARKER_PREFIX}: already applied")
    return total

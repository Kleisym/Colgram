# -*- coding: utf-8 -*-
"""CG74 Media, Avatar, Sticker & Cache Reliability patch module.

Strictly 2-pass idempotent, pure LF, EOL-preserving when writing target Java
files, and raises RuntimeError on any missing target file or anchor (zero
silent skips).

Patches:
1. FileLoadOperation.java:
   - updateDownloadByteBudget(): disable byte-budget explosion for small files,
     stickers, thumbs, and avatars (<= 512 KB), keeping HOL-safe 2 requests /
     2 connections; cap larger files at <= 4 connections and
     <= max(maxDownloadRequestsBig * 4, 16) in-flight requests.
   - cancelRequests(): invoke fullyCancelled when waitingForCancelledCount == 0
     or when requestInfos == null.
   - processRequestResult() zero-byte guard: refuse to finish loading on a
     0-byte offset-0 response when content is expected; refresh ref once or
     fail cleanly.
   - Expanded ref-refresh (without altering colgram-cg70-peer-ref-errors):
     extend LOCATION_INVALID / FILE_ID_INVALID / VOLUME_LOC_NOT_FOUND /
     AUTH_BYTES_INVALID one-shot ref-refresh to TL_inputDocumentFileLocation
     and TL_inputStickerSetThumb.
2. FileLoader.java:
   - loadFileInternal(): never downgrade an existing operation's priority
     (priority > operation.getPriority()).
   - deleteFiles(): invalidate FilePathDatabase dir cache using the deleted
     file's absolute path (invalidateDirCache calls getParentFile() internally).
3. FileLoaderPriorityQueue.java:
   - Preserve PRIORITY_VALUE_MAX = (1 << 20) and PRIORITY_VALUE_AVATAR = (1 << 24).
   - Deduplicate nested isDownloadSpeedBoostEnabled() check.
   - Prevent LIFO preemption thrash inside the PRIORITY_VALUE_MAX band during
     sticker-pack bursts while keeping PRIORITY_VALUE_AVATAR strictly preemptive.
4. ProfileActivity.java & ProfileGalleryView.java:
   - Upgrade profile full-avatar prefetch from PRIORITY_LOW to PRIORITY_AVATAR.
   - Pass isAvatarOrThumb = false to shouldBlockBackgroundPreload() for profile
     videos and gallery neighboring thumbs; allow profile video on Wi-Fi when
     explicitly viewing a profile.
   - Use user.photo.strippedBitmap placeholder when available instead of plain
     initials avatarDrawable.
5. FileRefController.java:
   - getLocationAndKey(): disambiguate TL_inputPeerPhotoFileLocation by big/small
     and handle TL_inputStickerSetThumb.
   - Allocate needReplacement/locationReplacement for TL_inputStickerSetThumb.
   - colgramIsSameLocation(): compare TL_inputStickerSetThumb by set id &
     thumb_version; colgramLookupPeerPhotoDcId(): handle TL_inputPeerSelf.
   - Fix premature continue in TL_users_userFull.bot_info handling.
   - Resolve TL_inputStickerSetThumb in TL_messages_stickerSet responses.
   - Resolve TL_inputPeerPhotoFileLocation in photos_Photos responses.
6. ImageLoader.java & ImageReceiver.java:
   - Store runningTask on all 3 decode queues and cancel both cacheTask and
     runningTask on the matching queue in CacheImage.removeImageReceiver().
   - Fix retryCacheType (never promote 0 -> 1 just because size <= 0).
   - Handle TL_inputPeerSelf in fresh-peer metadata validation.
   - Extend bounded auto-retry (1.5s, 4s, 9s; max 3) and reconnect recovery
     (cap 160) to stickers & custom emojis (PRIORITY_HIGH on retry).
   - Register ColgramProxyManager.registerMediaRecoveryListener() and a bounded
     15s foreground retry timer for stalled Media-DC reconnects; inspect both
     getImageLocation() and getThumbLocation() and post avatar update masks on
     live photo/access_hash change.
   - Add package-private ImageReceiver.colgramMarkLoadFailed() and invoke it
     when retries exhaust or CacheOutTask deletes a corrupt/0-byte file.
   - HttpImageTask: verify downloaded file is non-empty before fileDidLoaded(),
     and skip silent Proxy.NO_PROXY fallback when built-in/strict/external proxy
     mode is active.
7. MessagesController.java:
   - DialogPhotos.load(): reset loading, lastLoadOffset, lastLoadCount on error.
8. AutoDeleteMediaTask.java & FilePathDatabase.java:
   - AutoDeleteMediaTask: merge sandbox dirs before keep-media sweep too,
     protect UI-essential cache assets, and invalidate dir cache on delete
     (passing the deleted file's absolute path).
   - FilePathDatabase: verify RAM cache hits exist on disk in getPath() and
     clean up paths / cache / dir cache in removeFiles().
9. AnimatedEmojiDrawable.java:
   - Hoist svgThumb and guard colgramPreviewLoc clearing on svgThumb != null
     instead of thumbDrawable != null.
10. AnimatedFileDrawable.java:
    - Auto-resume visible paused .webm sticker drawables when
      ApplicationLoader.mainInterfacePaused returns to false / screen turns on.
11. ConnectionsManager.java:
    - Pass hasSecret and isStatic to the 10-arg
      ColgramTelegramDcAddresses.updateFromDcOptions() overload.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple

MARKER_PREFIX = "COLGRAM_CG74_MEDIA"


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
        raise RuntimeError(f"cg74_media_reliability_patches: missing file {path} for {label}")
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
    raise RuntimeError(f"cg74_media_reliability_patches: missing anchor for {label} in {path}")


def _patch_file_load_operation(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "FileLoadOperation.java")
    changed = 0
    if _patch_once(
        path,
        [
            "    private void updateDownloadByteBudget() {\n"
            "        useDownloadByteBudget = !MessagesController.getInstance(currentAccount).config.downloadImprovementKillswitch.get() &&\n"
            "                totalBytesCount > 0 && key == null && !encryptFile && !isPreloadVideoOperation && preloadPrefixSize == 0;\n"
            "        if (useDownloadByteBudget) {\n"
            "            boolean premium = UserConfig.getInstance(currentAccount).isPremium();\n"
            "            downloadConnectionsCount = premium ? ConnectionsManager.DownloadConnectionsCount : 2;\n"
            "            int byteBudget = (premium ? 16 : 2) * 1024 * 1024;\n"
            "            currentMaxDownloadRequests = byteBudget / currentDownloadChunkSize;\n"
            "        }\n"
            "    }",
        ],
        "    private void updateDownloadByteBudget() { // colgram-cg74-byte-budget-cap\n"
        "        boolean colgramSmallOrThumbOrAvatar = !allowDisordererFileSave\n"
        "                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation\n"
        "                || location instanceof TLRPC.TL_inputStickerSetThumb\n"
        "                || location instanceof TLRPC.TL_inputPhotoFileLocation\n"
        "                || totalBytesCount <= 512L * 1024L;\n"
        "        if (colgramSmallOrThumbOrAvatar) {\n"
        "            useDownloadByteBudget = false;\n"
        "            downloadConnectionsCount = 2;\n"
        "            if (currentMaxDownloadRequests > 2) {\n"
        "                currentMaxDownloadRequests = 2;\n"
        "            }\n"
        "            return;\n"
        "        }\n"
        "        useDownloadByteBudget = !MessagesController.getInstance(currentAccount).config.downloadImprovementKillswitch.get() &&\n"
        "                totalBytesCount > 0 && key == null && !encryptFile && !isPreloadVideoOperation && preloadPrefixSize == 0;\n"
        "        if (useDownloadByteBudget) {\n"
        "            boolean premium = UserConfig.getInstance(currentAccount).isPremium();\n"
        "            downloadConnectionsCount = Math.min(premium ? ConnectionsManager.DownloadConnectionsCount : 2, 4);\n"
        "            int byteBudget = (premium ? 16 : 2) * 1024 * 1024;\n"
        "            int safeChunkSize = Math.max(1, currentDownloadChunkSize);\n"
        "            currentMaxDownloadRequests = Math.min(byteBudget / safeChunkSize, Math.max(maxDownloadRequestsBig * 4, 16));\n"
        "        }\n"
        "    }",
        "FileLoadOperation.java disable byte-budget explosion for small files & cap large files (CG74)",
        marker="// colgram-cg74-byte-budget-cap",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            for (int i = 0; i < waitingDownloadSize.length; i++) {\n"
            "                int connectionType = ConnectionsManager.ConnectionTypeDownload | (i << 16);\n"
            "                if (waitingDownloadSize[i] > getMaxCancelledBytesPerConnection())  {\n"
            "                    int datacenterId = isCdn ? cdnDatacenterId : this.datacenterId;\n"
            "                    ConnectionsManager.getInstance(currentAccount).discardConnection(datacenterId, connectionType);\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private void cleanup() {",
            "                        ConnectionsManager.getInstance(currentAccount).cancelRequest(requestInfo.requestToken, true, () -> {\n"
            "                            if (requestInfo.whenCancelled != null) {\n"
            "                                requestInfo.whenCancelled.run();\n"
            "                            }\n"
            "                        });\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private void cleanup() {",
        ],
        "            for (int i = 0; i < waitingDownloadSize.length; i++) {\n"
        "                int connectionType = ConnectionsManager.ConnectionTypeDownload | (i << 16);\n"
        "                if (waitingDownloadSize[i] > getMaxCancelledBytesPerConnection())  {\n"
        "                    int datacenterId = isCdn ? cdnDatacenterId : this.datacenterId;\n"
        "                    ConnectionsManager.getInstance(currentAccount).discardConnection(datacenterId, connectionType);\n"
        "                }\n"
        "            }\n"
        "            if (fullyCancelled != null && waitingForCancelledCount[0] == 0) { // colgram-cg74-cancel-callback-guard\n"
        "                fullyCancelled.run();\n"
        "            }\n"
        "        } else if (fullyCancelled != null) {\n"
        "            fullyCancelled.run();\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void cleanup() {"
        if "waitingDownloadSize" in _read_norm(path)[0]
        else "                        ConnectionsManager.getInstance(currentAccount).cancelRequest(requestInfo.requestToken, true, () -> {\n"
        "                            if (requestInfo.whenCancelled != null) {\n"
        "                                requestInfo.whenCancelled.run();\n"
        "                            }\n"
        "                        });\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            if (fullyCancelled != null && waitingForCancelledCount[0] == 0) { // colgram-cg74-cancel-callback-guard\n"
        "                fullyCancelled.run();\n"
        "            }\n"
        "        } else if (fullyCancelled != null) {\n"
        "            fullyCancelled.run();\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void cleanup() {",
        "FileLoadOperation.java ensure cancelRequests invokes fullyCancelled when nothing is pending (CG74)",
        marker="// colgram-cg74-cancel-callback-guard",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (bytes == null || bytes.limit() == 0) {\n"
            "                    onFinishLoadingFile(true, FINISH_CODE_DEFAULT, false);\n"
            "                    return false;\n"
            "                }",
            "                if (bytes == null || bytes.limit() == 0) {\n"
            "                    if (!canFinishAt(requestInfo)) {\n"
            "                        onInvalidCdnResponse(requestInfo);\n"
            "                        return false;\n"
            "                    }\n"
            "                    onFinishLoadingFile(true, FINISH_CODE_DEFAULT, false);\n"
            "                    return false;\n"
            "                }",
        ],
        "                if (bytes == null || bytes.limit() == 0) {\n"
        "                    if (downloadedBytes == 0 && requestInfo.offset == 0 // colgram-cg74-zero-byte-guard\n"
        "                            && (totalBytesCount != 0\n"
        "                                    || location instanceof TLRPC.TL_inputPeerPhotoFileLocation\n"
        "                                    || location instanceof TLRPC.TL_inputDocumentFileLocation\n"
        "                                    || location instanceof TLRPC.TL_inputStickerSetThumb)) {\n"
        "                        if (!requestedReference && parentObject != null) {\n"
        "                            requestReference(requestInfo);\n"
        "                        } else {\n"
        "                            onFail(false, 0);\n"
        "                        }\n"
        "                        return false;\n"
        "                    }\n"
        "                    onFinishLoadingFile(true, FINISH_CODE_DEFAULT, false);\n"
        "                    return false;\n"
        "                }"
        if "onInvalidCdnResponse(requestInfo)" not in _read_norm(path)[0]
        else "                if (bytes == null || bytes.limit() == 0) {\n"
        "                    if (!canFinishAt(requestInfo)) {\n"
        "                        onInvalidCdnResponse(requestInfo);\n"
        "                        return false;\n"
        "                    }\n"
        "                    if (downloadedBytes == 0 && requestInfo.offset == 0 // colgram-cg74-zero-byte-guard\n"
        "                            && (totalBytesCount != 0\n"
        "                                    || location instanceof TLRPC.TL_inputPeerPhotoFileLocation\n"
        "                                    || location instanceof TLRPC.TL_inputDocumentFileLocation\n"
        "                                    || location instanceof TLRPC.TL_inputStickerSetThumb)) {\n"
        "                        if (!requestedReference && parentObject != null) {\n"
        "                            requestReference(requestInfo);\n"
        "                        } else {\n"
        "                            onFail(false, 0);\n"
        "                        }\n"
        "                        return false;\n"
        "                    }\n"
        "                    onFinishLoadingFile(true, FINISH_CODE_DEFAULT, false);\n"
        "                    return false;\n"
        "                }",
        "FileLoadOperation.java guard zero-byte offset-0 response in processRequestResult (CG74)",
        marker="// colgram-cg74-zero-byte-guard",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                                    || \"AUTH_BYTES_INVALID\".equals(error.text))) { // colgram-cg69-avatar-peer-ref-refresh colgram-cg70-peer-ref-errors\n"
            "                        requestReference(requestInfo);\n"
            "                        return;",
        ],
        "                                    || \"AUTH_BYTES_INVALID\".equals(error.text))) { // colgram-cg69-avatar-peer-ref-refresh colgram-cg70-peer-ref-errors\n"
        "                        requestReference(requestInfo);\n"
        "                        return;\n"
        "                    } else if (!requestedReference && parentObject != null\n"
        "                            && (location instanceof TLRPC.TL_inputDocumentFileLocation\n"
        "                                    || location instanceof TLRPC.TL_inputStickerSetThumb)\n"
        "                            && error.text != null\n"
        "                            && (\"LOCATION_INVALID\".equals(error.text)\n"
        "                                    || \"FILE_ID_INVALID\".equals(error.text)\n"
        "                                    || \"VOLUME_LOC_NOT_FOUND\".equals(error.text)\n"
        "                                    || \"AUTH_BYTES_INVALID\".equals(error.text))) { // colgram-cg74-doc-sticker-ref-refresh\n"
        "                        requestReference(requestInfo);\n"
        "                        return;",
        "FileLoadOperation.java extend ref-refresh to documents and sticker set thumbs (CG74)",
        marker="// colgram-cg74-doc-sticker-ref-refresh",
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
            "            if (operation.getPriority() != priority) {\n"
            "                priorityChanged = true;\n"
            "                operation.setPriority(priority);\n"
            "            }",
        ],
        "            if (priority > operation.getPriority()) { // colgram-cg74-no-priority-downgrade\n"
        "                priorityChanged = true;\n"
        "                operation.setPriority(priority);\n"
        "            }",
        "FileLoader.java never downgrade existing operation priority in loadFileInternal (CG74)",
        marker="// colgram-cg74-no-priority-downgrade",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (!encrypted.delete()) {\n"
            "                            encrypted.deleteOnExit();\n"
            "                        }\n"
            "                    } catch (Exception e) {\n"
            "                        FileLog.e(e);\n"
            "                    }\n"
            "                    try {\n"
            "                        File key = new File(FileLoader.getInternalCacheDir(), file.getName() + \".enc.key\");\n"
            "                        if (key.exists() && !org.colgram.core.ColgramHookHandler.shouldPreventMediaDeletion(key) && !key.delete()) {\n"
            "                            key.deleteOnExit();\n"
            "                        }\n"
            "                    } catch (Exception e) {\n"
            "                        FileLog.e(e);\n"
            "                    }\n"
            "                } else if (file.exists()) {\n"
            "                    if (org.colgram.core.ColgramHookHandler.shouldPreventMediaDeletion(file)) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    try {\n"
            "                        if (!file.delete()) {\n"
            "                            file.deleteOnExit();\n"
            "                        }\n"
            "                    } catch (Exception e) {\n"
            "                        FileLog.e(e);\n"
            "                    }\n"
            "                }\n"
            "                try {\n"
            "                    File qFile = new File(file.getParentFile(), \"q_\" + file.getName());\n"
            "                    if (qFile.exists() && !org.colgram.core.ColgramHookHandler.shouldPreventMediaDeletion(qFile)) {\n"
            "                        if (!qFile.delete()) {\n"
            "                            qFile.deleteOnExit();\n"
            "                        }\n"
            "                    }\n"
            "                } catch (Exception e) {\n"
            "                    FileLog.e(e);\n"
            "                }",
        ],
        "                        if (!encrypted.delete()) {\n"
        "                            encrypted.deleteOnExit();\n"
        "                        } else {\n"
        "                            FilePathDatabase.invalidateDirCache(encrypted.getAbsolutePath()); // colgram-cg74-delete-invalidate-dircache\n"
        "                        }\n"
        "                    } catch (Exception e) {\n"
        "                        FileLog.e(e);\n"
        "                    }\n"
        "                    try {\n"
        "                        File key = new File(FileLoader.getInternalCacheDir(), file.getName() + \".enc.key\");\n"
        "                        if (key.exists() && !org.colgram.core.ColgramHookHandler.shouldPreventMediaDeletion(key)) {\n"
        "                            if (!key.delete()) {\n"
        "                                key.deleteOnExit();\n"
        "                            } else {\n"
        "                                FilePathDatabase.invalidateDirCache(key.getAbsolutePath());\n"
        "                            }\n"
        "                        }\n"
        "                    } catch (Exception e) {\n"
        "                        FileLog.e(e);\n"
        "                    }\n"
        "                } else if (file.exists()) {\n"
        "                    if (org.colgram.core.ColgramHookHandler.shouldPreventMediaDeletion(file)) {\n"
        "                        continue;\n"
        "                    }\n"
        "                    try {\n"
        "                        if (!file.delete()) {\n"
        "                            file.deleteOnExit();\n"
        "                        } else {\n"
        "                            FilePathDatabase.invalidateDirCache(file.getAbsolutePath());\n"
        "                        }\n"
        "                    } catch (Exception e) {\n"
        "                        FileLog.e(e);\n"
        "                    }\n"
        "                }\n"
        "                try {\n"
        "                    File qFile = new File(file.getParentFile(), \"q_\" + file.getName());\n"
        "                    if (qFile.exists() && !org.colgram.core.ColgramHookHandler.shouldPreventMediaDeletion(qFile)) {\n"
        "                        if (!qFile.delete()) {\n"
        "                            qFile.deleteOnExit();\n"
        "                        } else {\n"
        "                            FilePathDatabase.invalidateDirCache(qFile.getAbsolutePath());\n"
        "                        }\n"
        "                    }\n"
        "                } catch (Exception e) {\n"
        "                    FileLog.e(e);\n"
        "                }",
        "FileLoader.java invalidate FilePathDatabase dir cache on deleteFiles (CG74)",
        marker="// colgram-cg74-delete-invalidate-dircache",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_file_loader_priority_queue(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "FileLoaderPriorityQueue.java")
    changed = 0
    if _patch_once(
        path,
        [
            "        for (int i = 0; i < allOperations.size(); i++) {\n"
            "            if (operation.getPriority() > allOperations.get(i).getPriority()) {\n"
            "                index = i;\n"
            "                break;\n"
            "            }\n"
            "        }",
        ],
        "        final int opPriority = operation.getPriority();\n"
        "        final boolean opInMaxBand = !operation.wasStarted() && opPriority >= PRIORITY_VALUE_MAX && opPriority < PRIORITY_VALUE_AVATAR; // colgram-cg74-no-lifo-max-thrash\n"
        "        for (int i = 0; i < allOperations.size(); i++) {\n"
        "            final FileLoadOperation existing = allOperations.get(i);\n"
        "            final int existingPriority = existing.getPriority();\n"
        "            if (opInMaxBand && existingPriority >= PRIORITY_VALUE_MAX && existingPriority < PRIORITY_VALUE_AVATAR && existing.wasStarted()) {\n"
        "                continue;\n"
        "            }\n"
        "            if (opPriority > existingPriority) {\n"
        "                index = i;\n"
        "                break;\n"
        "            }\n"
        "        }",
        "FileLoaderPriorityQueue.java avoid LIFO preemption thrash inside PRIORITY_VALUE_MAX band (CG74)",
        marker="// colgram-cg74-no-lifo-max-thrash",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        if (!colgramBgMetered && org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) {\n"
            "        if (org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) {\n"
            "            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()\n"
            "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);\n"
            "            max = Math.max(max, colgramWifiQueue\n"
            "                    ? (type == TYPE_LARGE ? 4 : 8)\n"
            "                    : (type == TYPE_LARGE ? 2 : 4));\n"
            "        }\n"
            "        }",
        ],
        "        if (!colgramBgMetered && org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) { // colgram-cg74-dedupe-boost-if\n"
        "            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()\n"
        "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);\n"
        "            max = Math.max(max, colgramWifiQueue\n"
        "                    ? (type == TYPE_LARGE ? 4 : 8)\n"
        "                    : (type == TYPE_LARGE ? 2 : 4));\n"
        "        }",
        "FileLoaderPriorityQueue.java deduplicate nested isDownloadSpeedBoostEnabled check (CG74)",
        marker="// colgram-cg74-dedupe-boost-if",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_profile_ui(ui_dir: str, eol_patch_fn) -> int:
    profile_path = os.path.join(ui_dir, "ProfileActivity.java")
    gallery_path = os.path.join(ui_dir, "Components", "ProfileGalleryView.java")
    changed = 0

    if _patch_once(
        profile_path,
        [
            "                // colgram-cg44-profile-video-saver\n"
            "                boolean colgramAllowProfileVideo = !org.colgram.core.ColgramTrafficSaver.isBlockProfileVideosEnabled(ApplicationLoader.applicationContext)\n"
            "                        && !org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(\n"
            "                                true, true, true, false, 0L, ApplicationLoader.isConnectedToWiFi());\n"
            "                if (vectorAvatar != null) {\n"
            "                    avatarImage.setImageDrawable(vectorAvatarThumbDrawable);\n"
            "                } else if (colgramAllowProfileVideo && videoThumbLocation != null && !user.photo.personal) {\n"
            "                    avatarImage.getImageReceiver().setVideoThumbIsSame(true);\n"
            "                    avatarImage.setImage(videoThumbLocation, \"avatar\", imageLocation, \"50_50\", thumbLocation, \"50_50\", avatarDrawable, user);\n"
            "                } else if (colgramAllowProfileVideo && videoLocation != null) {\n"
            "                    avatarImage.setImage(videoLocation, ImageLoader.AUTOPLAY_FILTER, imageLocation, \"100_100\", thumbLocation, \"50_50\", avatarDrawable, user);\n"
            "                } else {\n"
            "                    avatarImage.setImage(imageLocation, \"100_100\", thumbLocation, \"50_50\", avatarDrawable, user);\n"
            "                }",
        ],
        "                // colgram-cg44-profile-video-saver\n"
        "                boolean colgramWifiProfileVideo = ApplicationLoader.isConnectedToWiFi(); // colgram-cg74-profile-video-policy\n"
        "                boolean colgramAllowProfileVideo = colgramWifiProfileVideo\n"
        "                        || (!org.colgram.core.ColgramTrafficSaver.isBlockProfileVideosEnabled(ApplicationLoader.applicationContext)\n"
        "                                && !org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(\n"
        "                                        true, true, false, false, 0L, false));\n"
        "                Drawable colgramUserThumb = (user.photo != null && user.photo.strippedBitmap != null) ? user.photo.strippedBitmap : avatarDrawable; // colgram-cg74-profile-stripped-thumb\n"
        "                if (vectorAvatar != null) {\n"
        "                    avatarImage.setImageDrawable(vectorAvatarThumbDrawable);\n"
        "                } else if (colgramAllowProfileVideo && videoThumbLocation != null && !user.photo.personal) {\n"
        "                    avatarImage.getImageReceiver().setVideoThumbIsSame(true);\n"
        "                    avatarImage.setImage(videoThumbLocation, \"avatar\", imageLocation, \"50_50\", thumbLocation, \"50_50\", colgramUserThumb, user);\n"
        "                } else if (colgramAllowProfileVideo && videoLocation != null) {\n"
        "                    avatarImage.setImage(videoLocation, ImageLoader.AUTOPLAY_FILTER, imageLocation, \"100_100\", thumbLocation, \"50_50\", colgramUserThumb, user);\n"
        "                } else {\n"
        "                    avatarImage.setImage(imageLocation, \"100_100\", thumbLocation, \"50_50\", colgramUserThumb, user);\n"
        "                }",
        "ProfileActivity.java user profile video Wi-Fi policy & strippedBitmap placeholder (CG74)",
        marker="// colgram-cg74-profile-stripped-thumb",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        profile_path,
        [
            "                getFileLoader().loadFile(imageLocation, user, null, FileLoader.PRIORITY_LOW, 1);",
        ],
        "                getFileLoader().loadFile(imageLocation, user, null, FileLoader.PRIORITY_AVATAR, 1); // colgram-cg74-profile-user-avatar-prio",
        "ProfileActivity.java upgrade user avatar prefetch to PRIORITY_AVATAR (CG74)",
        marker="// colgram-cg74-profile-user-avatar-prio",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        profile_path,
        [
            "            // colgram-cg44-profile-chat-video-saver\n"
            "            boolean colgramAllowChatProfileVideo = !org.colgram.core.ColgramTrafficSaver.isBlockProfileVideosEnabled(ApplicationLoader.applicationContext)\n"
            "                    && !org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(\n"
            "                            true, true, true, false, 0L, ApplicationLoader.isConnectedToWiFi());",
        ],
        "            // colgram-cg44-profile-chat-video-saver\n"
        "            boolean colgramWifiChatVideo = ApplicationLoader.isConnectedToWiFi(); // colgram-cg74-profile-chat-video-policy\n"
        "            boolean colgramAllowChatProfileVideo = colgramWifiChatVideo\n"
        "                    || (!org.colgram.core.ColgramTrafficSaver.isBlockProfileVideosEnabled(ApplicationLoader.applicationContext)\n"
        "                            && !org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(\n"
        "                                    true, true, false, false, 0L, false));",
        "ProfileActivity.java chat profile video Wi-Fi policy (CG74)",
        marker="// colgram-cg74-profile-chat-video-policy",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        profile_path,
        [
            "                getFileLoader().loadFile(imageLocation, chat, null, FileLoader.PRIORITY_LOW, 1);",
        ],
        "                getFileLoader().loadFile(imageLocation, chat, null, FileLoader.PRIORITY_AVATAR, 1); // colgram-cg74-profile-chat-avatar-prio",
        "ProfileActivity.java upgrade chat avatar prefetch to PRIORITY_AVATAR (CG74)",
        marker="// colgram-cg74-profile-chat-avatar-prio",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        gallery_path,
        [
            "        // colgram-cg44-profile-gallery-saver\n"
            "        if (org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(\n"
            "                false, true, true, false, 0L, org.telegram.messenger.ApplicationLoader.isConnectedToWiFi())) {",
        ],
        "        // colgram-cg44-profile-gallery-saver\n"
        "        if (org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(\n"
        "                false, true, false, false, 0L, org.telegram.messenger.ApplicationLoader.isConnectedToWiFi())) { // colgram-cg74-gallery-preload-saver",
        "ProfileGalleryView.java pass isAvatarOrThumb=false to shouldBlockBackgroundPreload (CG74)",
        marker="// colgram-cg74-gallery-preload-saver",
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
            "        } else if (args[0] instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
            "            final TLRPC.InputFileLocation location = (TLRPC.TL_inputPeerPhotoFileLocation) args[0];\n"
            "            return new Pair<>(location, \"avatar_\" + location.id);\n"
            "        }",
        ],
        "        } else if (args[0] instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "            final TLRPC.TL_inputPeerPhotoFileLocation location = (TLRPC.TL_inputPeerPhotoFileLocation) args[0]; // colgram-cg74-avatar-stickerset-key\n"
        "            return new Pair<>(location, \"avatar_\" + (location.photo_id != 0 ? location.photo_id : location.id) + \"_\" + (location.big ? \"b\" : \"s\"));\n"
        "        } else if (args[0] instanceof TLRPC.TL_inputStickerSetThumb) {\n"
        "            final TLRPC.TL_inputStickerSetThumb location = (TLRPC.TL_inputStickerSetThumb) args[0];\n"
        "            return new Pair<>(location, \"stickerset_thumb_\" + (location.stickerset != null ? location.stickerset.id : 0L) + \"_\" + location.thumb_version);\n"
        "        }",
        "FileRefController.java disambiguate avatar key & support TL_inputStickerSetThumb (CG74)",
        marker="// colgram-cg74-avatar-stickerset-key",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        if (oldLoc instanceof TLRPC.TL_inputPeerPhotoFileLocation && newLoc instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
            "            TLRPC.TL_inputPeerPhotoFileLocation op = (TLRPC.TL_inputPeerPhotoFileLocation) oldLoc;\n"
            "            TLRPC.TL_inputPeerPhotoFileLocation np = (TLRPC.TL_inputPeerPhotoFileLocation) newLoc;\n"
            "            return op.photo_id == np.photo_id && op.big == np.big && colgramIsSameInputPeer(op.peer, np.peer);\n"
            "        }\n"
            "        return isSameReference(oldLoc != null ? oldLoc.file_reference : null, newLoc != null ? newLoc.file_reference : null);",
        ],
        "        if (oldLoc instanceof TLRPC.TL_inputPeerPhotoFileLocation && newLoc instanceof TLRPC.TL_inputPeerPhotoFileLocation) {\n"
        "            TLRPC.TL_inputPeerPhotoFileLocation op = (TLRPC.TL_inputPeerPhotoFileLocation) oldLoc;\n"
        "            TLRPC.TL_inputPeerPhotoFileLocation np = (TLRPC.TL_inputPeerPhotoFileLocation) newLoc;\n"
        "            return op.photo_id == np.photo_id && op.big == np.big && colgramIsSameInputPeer(op.peer, np.peer);\n"
        "        }\n"
        "        if (oldLoc instanceof TLRPC.TL_inputStickerSetThumb && newLoc instanceof TLRPC.TL_inputStickerSetThumb) { // colgram-cg74-same-loc-stickerset-thumb\n"
        "            TLRPC.TL_inputStickerSetThumb ot = (TLRPC.TL_inputStickerSetThumb) oldLoc;\n"
        "            TLRPC.TL_inputStickerSetThumb nt = (TLRPC.TL_inputStickerSetThumb) newLoc;\n"
        "            long oid = ot.stickerset != null ? ot.stickerset.id : 0L;\n"
        "            long nid = nt.stickerset != null ? nt.stickerset.id : 0L;\n"
        "            return ot.thumb_version == nt.thumb_version && oid == nid;\n"
        "        }\n"
        "        return isSameReference(oldLoc != null ? oldLoc.file_reference : null, newLoc != null ? newLoc.file_reference : null);",
        "FileRefController.java compare TL_inputStickerSetThumb in colgramIsSameLocation (CG74)",
        marker="// colgram-cg74-same-loc-stickerset-thumb",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        if (pl.peer.user_id != 0) {\n"
            "            return colgramExtractPeerPhotoDcId(getMessagesController().getUser(pl.peer.user_id), null, pl.big);\n"
            "        }",
        ],
        "        long colgramUid = pl.peer instanceof TLRPC.TL_inputPeerSelf ? getUserConfig().getClientUserId() : pl.peer.user_id; // colgram-cg74-lookup-dc-self\n"
        "        if (colgramUid != 0) {\n"
        "            return colgramExtractPeerPhotoDcId(getMessagesController().getUser(colgramUid), null, pl.big);\n"
        "        }",
        "FileRefController.java handle TL_inputPeerSelf in colgramLookupPeerPhotoDcId (CG74)",
        marker="// colgram-cg74-lookup-dc-self",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            if (requester.location instanceof TLRPC.TL_inputFileLocation || requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation || requester.location instanceof TLRPC.TL_inputDocumentFileLocation) {\n"
            "                locationReplacement = new TLRPC.InputFileLocation[1];\n"
            "                needReplacement = new boolean[1];\n"
            "            }",
        ],
        "            if (requester.location instanceof TLRPC.TL_inputFileLocation || requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation || requester.location instanceof TLRPC.TL_inputDocumentFileLocation || requester.location instanceof TLRPC.TL_inputStickerSetThumb) { // colgram-cg74-alloc-thumb-replacement\n"
        "                locationReplacement = new TLRPC.InputFileLocation[1];\n"
        "                needReplacement = new boolean[1];\n"
        "            }",
        "FileRefController.java allocate locationReplacement for TL_inputStickerSetThumb in onRequestComplete (CG74)",
        marker="// colgram-cg74-alloc-thumb-replacement",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (botInfo != null) {\n"
            "                    getMessagesStorage().updateUserInfo(userFull, true);\n"
            "\n"
            "                    result = getFileReference(botInfo.description_document, null, requester.location, needReplacement, locationReplacement);\n"
            "\n"
            "                    if (result != null) {\n"
            "                        continue;\n"
            "                    }\n"
            "\n"
            "                    result = getFileReference(botInfo.description_photo, requester.location, needReplacement, locationReplacement);\n"
            "                }",
        ],
        "                if (botInfo != null) { // colgram-cg74-botinfo-no-continue\n"
        "                    getMessagesStorage().updateUserInfo(userFull, true);\n"
        "\n"
        "                    result = getFileReference(botInfo.description_document, null, requester.location, needReplacement, locationReplacement);\n"
        "\n"
        "                    if (result == null) {\n"
        "                        result = getFileReference(botInfo.description_photo, requester.location, needReplacement, locationReplacement);\n"
        "                    }\n"
        "                }",
        "FileRefController.java stop premature continue from skipping onUpdateObjectReference for bot_info (CG74)",
        marker="// colgram-cg74-botinfo-no-continue",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            } else if (response instanceof TLRPC.TL_messages_stickerSet) {\n"
            "                TLRPC.TL_messages_stickerSet stickerSet = (TLRPC.TL_messages_stickerSet) response;\n"
            "                if (result == null) {\n"
            "                    for (int b = 0, size2 = stickerSet.documents.size(); b < size2; b++) {",
        ],
        "            } else if (response instanceof TLRPC.TL_messages_stickerSet) {\n"
        "                TLRPC.TL_messages_stickerSet stickerSet = (TLRPC.TL_messages_stickerSet) response;\n"
        "                if (result == null && requester.location instanceof TLRPC.TL_inputStickerSetThumb && stickerSet.set != null) { // colgram-cg74-stickerset-thumb-ref\n"
        "                    TLRPC.TL_inputStickerSetThumb oldThumb = (TLRPC.TL_inputStickerSetThumb) requester.location;\n"
        "                    TLRPC.TL_inputStickerSetThumb newThumb = new TLRPC.TL_inputStickerSetThumb();\n"
        "                    if (stickerSet.set.id != 0) {\n"
        "                        TLRPC.TL_inputStickerSetID setId = new TLRPC.TL_inputStickerSetID();\n"
        "                        setId.id = stickerSet.set.id;\n"
        "                        setId.access_hash = stickerSet.set.access_hash;\n"
        "                        newThumb.stickerset = setId;\n"
        "                    } else {\n"
        "                        newThumb.stickerset = oldThumb.stickerset;\n"
        "                    }\n"
        "                    newThumb.thumb_version = stickerSet.set.thumb_version;\n"
        "                    if (locationReplacement != null) {\n"
        "                        locationReplacement[0] = newThumb;\n"
        "                    }\n"
        "                    if (requester.args != null && requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation && stickerSet.set.thumb_dc_id > 0) {\n"
        "                        ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(stickerSet.set.thumb_dc_id);\n"
        "                    }\n"
        "                    result = new byte[0];\n"
        "                }\n"
        "                if (result == null) {\n"
        "                    for (int b = 0, size2 = stickerSet.documents.size(); b < size2; b++) {",
        "FileRefController.java resolve TL_inputStickerSetThumb in TL_messages_stickerSet response (CG74)",
        marker="// colgram-cg74-stickerset-thumb-ref",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            } else if (response instanceof TLRPC.photos_Photos) {\n"
            "                TLRPC.photos_Photos res = (TLRPC.photos_Photos) response;\n"
            "                for (int b = 0, size = res.photos.size(); b < size; b++) {\n"
            "                    result = getFileReference(res.photos.get(b), requester.location, needReplacement, locationReplacement);\n"
            "                    if (result != null) {\n"
            "                        break;\n"
            "                    }\n"
            "                }",
        ],
        "            } else if (response instanceof TLRPC.photos_Photos) {\n"
        "                TLRPC.photos_Photos res = (TLRPC.photos_Photos) response;\n"
        "                if (requester.location instanceof TLRPC.TL_inputPeerPhotoFileLocation) { // colgram-cg74-photos-peer-ref\n"
        "                    TLRPC.TL_inputPeerPhotoFileLocation peerLoc = (TLRPC.TL_inputPeerPhotoFileLocation) requester.location;\n"
        "                    if (res.users != null) {\n"
        "                        for (int u = 0, uSize = res.users.size(); u < uSize; u++) {\n"
        "                            TLRPC.User user = res.users.get(u);\n"
        "                            result = getFileReference(user, requester.location, needReplacement, locationReplacement);\n"
        "                            if (result != null) {\n"
        "                                if (requester.args != null && requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
        "                                    ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(colgramExtractPeerPhotoDcId(user, null, peerLoc.big));\n"
        "                                }\n"
        "                                break;\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                    if (result == null && res.photos != null && !res.photos.isEmpty()) {\n"
        "                        TLRPC.Photo photo = res.photos.get(0);\n"
        "                        if (photo != null && !(photo instanceof TLRPC.TL_photoEmpty) && peerLoc.peer != null) {\n"
        "                            TLRPC.TL_inputPeerPhotoFileLocation rep = new TLRPC.TL_inputPeerPhotoFileLocation();\n"
        "                            rep.peer = peerLoc.peer;\n"
        "                            rep.big = peerLoc.big;\n"
        "                            rep.photo_id = photo.id;\n"
        "                            rep.id = peerLoc.id;\n"
        "                            rep.volume_id = peerLoc.volume_id;\n"
        "                            rep.local_id = peerLoc.local_id;\n"
        "                            if (locationReplacement != null) {\n"
        "                                locationReplacement[0] = rep;\n"
        "                            }\n"
        "                            if (photo.dc_id > 0 && requester.args != null && requester.args.length > 1 && requester.args[1] instanceof FileLoadOperation) {\n"
        "                                ((FileLoadOperation) requester.args[1]).colgramSetDatacenterId(photo.dc_id);\n"
        "                            }\n"
        "                            result = new byte[0];\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "                if (result == null) {\n"
        "                    for (int b = 0, size = res.photos.size(); b < size; b++) {\n"
        "                        result = getFileReference(res.photos.get(b), requester.location, needReplacement, locationReplacement);\n"
        "                        if (result != null) {\n"
        "                            break;\n"
        "                        }\n"
        "                    }\n"
        "                }",
        "FileRefController.java support TL_inputPeerPhotoFileLocation in photos_Photos response (CG74)",
        marker="// colgram-cg74-photos-peer-ref",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        if (location instanceof TLRPC.TL_inputFileLocation || location instanceof TLRPC.TL_inputPeerPhotoFileLocation || location instanceof TLRPC.TL_inputDocumentFileLocation) {\n"
            "            locationReplacement = new TLRPC.InputFileLocation[1];\n"
            "            needReplacement = new boolean[1];\n"
            "        }",
        ],
        "        if (location instanceof TLRPC.TL_inputFileLocation || location instanceof TLRPC.TL_inputPeerPhotoFileLocation || location instanceof TLRPC.TL_inputDocumentFileLocation || location instanceof TLRPC.TL_inputStickerSetThumb) { // colgram-cg74-alloc-thumb-replacement-resp\n"
        "            locationReplacement = new TLRPC.InputFileLocation[1];\n"
        "            needReplacement = new boolean[1];\n"
        "        }",
        "FileRefController.java allocate locationReplacement for TL_inputStickerSetThumb in getFileReferenceFromResponse (CG74)",
        marker="// colgram-cg74-alloc-thumb-replacement-resp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_image_receiver(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "ImageReceiver.java")
    changed = 0
    if _patch_once(
        path,
        [
            "    public boolean hasNotThumb() {\n"
            "        return currentImageDrawable != null || currentMediaDrawable != null || staticThumbDrawable instanceof VectorAvatarThumbDrawable;\n"
            "    }",
        ],
        "    public boolean hasNotThumb() {\n"
        "        return currentImageDrawable != null || currentMediaDrawable != null || staticThumbDrawable instanceof VectorAvatarThumbDrawable;\n"
        "    }\n"
        "\n"
        "    void colgramMarkLoadFailed() { // colgram-cg74-mark-load-failed\n"
        "        if (!hasNotThumb()) {\n"
        "            canceledLoading = true;\n"
        "        }\n"
        "    }",
        "ImageReceiver.java add package-private colgramMarkLoadFailed() (CG74)",
        marker="// colgram-cg74-mark-load-failed",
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
            "    private static final int COLGRAM_MAX_RECONNECT_AVATARS = 48;\n"
            "    private final ArrayList<java.lang.ref.WeakReference<ImageReceiver>> colgramReconnectAvatarReceivers = new ArrayList<>();\n"
            "    private final boolean[] colgramReconnectPending = new boolean[UserConfig.MAX_ACCOUNT_COUNT];\n"
            "    private boolean colgramReconnectObserversRegistered;",
        ],
        "    private static final int COLGRAM_MAX_RECONNECT_AVATARS = 160; // colgram-cg74-reconnect-cap-160\n"
        "    private static final long COLGRAM_RECONNECT_TIMER_MS = 15_000L;\n"
        "    private static final int COLGRAM_MAX_RECONNECT_TIMER_WAVES = 4;\n"
        "    private final ArrayList<java.lang.ref.WeakReference<ImageReceiver>> colgramReconnectAvatarReceivers = new ArrayList<>();\n"
        "    private final boolean[] colgramReconnectPending = new boolean[UserConfig.MAX_ACCOUNT_COUNT];\n"
        "    private boolean colgramReconnectObserversRegistered;\n"
        "    private Runnable colgramReconnectTimerRunnable;\n"
        "    private int colgramReconnectTimerWaves;",
        "ImageLoader.java raise reconnect recovery cap to 160 & add bounded timer fields (CG74)",
        marker="// colgram-cg74-reconnect-cap-160",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (!isCancelled()) {\n"
            "                            try { if (httpConnection != null) httpConnection.disconnect(); } catch (Throwable ignored) {}\n"
            "                            httpConnection = (HttpURLConnection) downloadUrl.openConnection(java.net.Proxy.NO_PROXY);",
        ],
        "                        if (!isCancelled() // colgram-cg74-http-no-proxy-guard\n"
        "                                && !org.colgram.core.ColgramConfig.isBuiltinProxyEnabled()\n"
        "                                && !org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()\n"
        "                                && !org.colgram.core.ColgramProxyManager.isExternalRemoteProxyActive()) {\n"
        "                            try { if (httpConnection != null) httpConnection.disconnect(); } catch (Throwable ignored) {}\n"
        "                            httpConnection = (HttpURLConnection) downloadUrl.openConnection(java.net.Proxy.NO_PROXY);",
        "ImageLoader.java skip silent Proxy.NO_PROXY fallback in proxy/strict mode (CG74)",
        marker="// colgram-cg74-http-no-proxy-guard",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        protected void onPostExecute(final Boolean result) {\n"
            "            if (result || !canRetry) {\n"
            "                fileDidLoaded(cacheImage.url, cacheImage.finalFilePath, FileLoader.MEDIA_DIR_IMAGE);\n"
            "            } else {\n"
            "                httpFileLoadError(cacheImage.url);\n"
            "            }\n"
            "            Utilities.stageQueue.postRunnable(() -> {\n"
            "                fileProgresses.remove(cacheImage.url);\n"
            "                AndroidUtilities.runOnUIThread(() -> {\n"
            "                    if (result) {\n"
            "                        NotificationCenter.getInstance(cacheImage.currentAccount).postNotificationName(NotificationCenter.fileLoaded, cacheImage.url, cacheImage.finalFilePath);\n"
            "                    } else {\n"
            "                        NotificationCenter.getInstance(cacheImage.currentAccount).postNotificationName(NotificationCenter.fileLoadFailed, cacheImage.url, 2);\n"
            "                    }\n"
            "                });\n"
            "            });",
        ],
        "        protected void onPostExecute(final Boolean result) {\n"
        "            final boolean colgramHttpOk = Boolean.TRUE.equals(result) // colgram-cg74-http-verify-nonempty\n"
        "                    && cacheImage.finalFilePath != null\n"
        "                    && cacheImage.finalFilePath.isFile()\n"
        "                    && cacheImage.finalFilePath.length() > 0L;\n"
        "            if (colgramHttpOk) {\n"
        "                fileDidLoaded(cacheImage.url, cacheImage.finalFilePath, FileLoader.MEDIA_DIR_IMAGE);\n"
        "            } else if (!Boolean.TRUE.equals(result) && canRetry) {\n"
        "                httpFileLoadError(cacheImage.url);\n"
        "            } else {\n"
        "                fileDidFailedLoad(cacheImage.url, 0);\n"
        "            }\n"
        "            Utilities.stageQueue.postRunnable(() -> {\n"
        "                fileProgresses.remove(cacheImage.url);\n"
        "                AndroidUtilities.runOnUIThread(() -> {\n"
        "                    if (colgramHttpOk) {\n"
        "                        NotificationCenter.getInstance(cacheImage.currentAccount).postNotificationName(NotificationCenter.fileLoaded, cacheImage.url, cacheImage.finalFilePath);\n"
        "                    } else {\n"
        "                        NotificationCenter.getInstance(cacheImage.currentAccount).postNotificationName(NotificationCenter.fileLoadFailed, cacheImage.url, 2);\n"
        "                    }\n"
        "                });\n"
        "            });",
        "ImageLoader.java HttpImageTask verify downloaded file non-empty before fileDidLoaded (CG74)",
        marker="// colgram-cg74-http-verify-nonempty",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (image == null) {\n"
            "                            if (cacheFileFinal.length() == 0 || cacheImage.filter == null) {\n"
            "                                cacheFileFinal.delete();\n"
            "                            }\n"
            "                        }",
        ],
        "                        if (image == null) {\n"
        "                            if (cacheFileFinal.length() == 0 || cacheImage.filter == null) {\n"
        "                                cacheFileFinal.delete();\n"
        "                                cacheImage.colgramMarkFailedOnClear = true; // colgram-cg74-cacheout-mark-failed-1\n"
        "                            }\n"
        "                        }",
        "ImageLoader.java mark failed on clear after deleting corrupt/0-byte file in CacheOutTask stream path (CG74)",
        marker="// colgram-cg74-cacheout-mark-failed-1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (image == null) {\n"
            "                            if (canDeleteFile && (cacheFileFinal.length() == 0 || cacheImage.filter == null)) {\n"
            "                                cacheFileFinal.delete();\n"
            "                            }\n"
            "                        }",
        ],
        "                        if (image == null) {\n"
        "                            if (canDeleteFile && (cacheFileFinal.length() == 0 || cacheImage.filter == null)) {\n"
        "                                cacheFileFinal.delete();\n"
        "                                cacheImage.colgramMarkFailedOnClear = true; // colgram-cg74-cacheout-mark-failed-2\n"
        "                            }\n"
        "                        }",
        "ImageLoader.java mark failed on clear after deleting corrupt/0-byte file in CacheOutTask byte path (CG74)",
        marker="// colgram-cg74-cacheout-mark-failed-2",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        protected int colgramAvatarRetryCount; // colgram-cg69-avatar-auto-retry\n"
            "        protected Runnable colgramAvatarRetryRunnable;",
        ],
        "        protected int colgramAvatarRetryCount; // colgram-cg69-avatar-auto-retry\n"
        "        protected Runnable colgramAvatarRetryRunnable;\n"
        "        protected boolean colgramMarkFailedOnClear; // colgram-cg74-cache-image-failed-flag",
        "ImageLoader.java add colgramMarkFailedOnClear field on CacheImage (CG74)",
        marker="// colgram-cg74-cache-image-failed-flag",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (cacheTask != null) {\n"
            "                    if (currentMediaType == ImageReceiver.TYPE_THUMB) {\n"
            "                        cacheThumbOutQueue.cancelRunnable(cacheTask);\n"
            "                    } else {\n"
            "                        cacheOutQueue.cancelRunnable(cacheTask);\n"
            "                        cacheOutQueue.cancelRunnable(runningTask);\n"
            "                    }\n"
            "                    cacheTask.cancel();\n"
            "                    cacheTask = null;\n"
            "                }",
        ],
        "                if (cacheTask != null) { // colgram-cg74-cancel-all-decode-queues\n"
        "                    if (currentMediaType == ImageReceiver.TYPE_THUMB) {\n"
        "                        cacheThumbOutQueue.cancelRunnable(cacheTask);\n"
        "                        cacheThumbOutQueue.cancelRunnable(runningTask);\n"
        "                    } else if (imageType == FileLoader.IMAGE_TYPE_LOTTIE) {\n"
        "                        colgramLottieOutQueue.cancelRunnable(cacheTask);\n"
        "                        colgramLottieOutQueue.cancelRunnable(runningTask);\n"
        "                    } else {\n"
        "                        cacheOutQueue.cancelRunnable(cacheTask);\n"
        "                        cacheOutQueue.cancelRunnable(runningTask);\n"
        "                    }\n"
        "                    cacheTask.cancel();\n"
        "                    cacheTask = null;\n"
        "                    runningTask = null;\n"
        "                }",
        "ImageLoader.java cancel both cacheTask and runningTask on all 3 decode queues (CG74)",
        marker="// colgram-cg74-cancel-all-decode-queues",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            for (int a = 0; a < imageReceiverArray.size(); a++) {\n"
            "                ImageReceiver imageReceiver = imageReceiverArray.get(a);\n"
            "                imageLoadingByTag.remove(imageReceiver.getTag(type));\n"
            "            }\n"
            "            if (colgramAvatarRetryRunnable != null) {\n"
            "                imageLoadQueue.cancelRunnable(colgramAvatarRetryRunnable);\n"
            "                colgramAvatarRetryRunnable = null;\n"
            "            }\n"
            "            imageReceiverArray.clear();",
        ],
        "            if (image == null && colgramMarkFailedOnClear) { // colgram-cg74-mark-failed-on-clear\n"
        "                colgramMarkFailedOnClear = false;\n"
        "                final ArrayList<ImageReceiver> failedReceivers = new ArrayList<>(imageReceiverArray);\n"
        "                AndroidUtilities.runOnUIThread(() -> {\n"
        "                    for (int a = 0; a < failedReceivers.size(); a++) {\n"
        "                        ImageReceiver imgView = failedReceivers.get(a);\n"
        "                        if (imgView != null) {\n"
        "                            imgView.colgramMarkLoadFailed();\n"
        "                        }\n"
        "                    }\n"
        "                });\n"
        "            }\n"
        "            for (int a = 0; a < imageReceiverArray.size(); a++) {\n"
        "                ImageReceiver imageReceiver = imageReceiverArray.get(a);\n"
        "                imageLoadingByTag.remove(imageReceiver.getTag(type));\n"
        "            }\n"
        "            if (colgramAvatarRetryRunnable != null) {\n"
        "                imageLoadQueue.cancelRunnable(colgramAvatarRetryRunnable);\n"
        "                colgramAvatarRetryRunnable = null;\n"
        "            }\n"
        "            imageReceiverArray.clear();",
        "ImageLoader.java invoke colgramMarkLoadFailed on permanently failed/corrupt clears (CG74)",
        marker="// colgram-cg74-mark-failed-on-clear",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                            for (int a = 0; a < tasks.size(); a++) {\n"
            "                                CacheOutTask task = tasks.get(a);\n"
            "                                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {\n"
            "                                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);\n"
            "                                } else if (task.cacheImage.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {\n"
            "                                    colgramLottieOutQueue.postRunnable(task, task.cacheImage.priority);\n"
            "                                } else {\n"
            "                                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);\n"
            "                                }\n"
            "                            }",
        ],
        "                            for (int a = 0; a < tasks.size(); a++) { // colgram-cg74-store-running-task-progress\n"
        "                                CacheOutTask task = tasks.get(a);\n"
        "                                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {\n"
        "                                    task.cacheImage.runningTask = cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);\n"
        "                                } else if (task.cacheImage.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {\n"
        "                                    task.cacheImage.runningTask = colgramLottieOutQueue.postRunnable(task, task.cacheImage.priority);\n"
        "                                } else {\n"
        "                                    task.cacheImage.runningTask = cacheOutQueue.postRunnable(task, task.cacheImage.priority);\n"
        "                                }\n"
        "                            }",
        "ImageLoader.java store runningTask on all 3 queues in fileLoadProgressChanged (CG74)",
        marker="// colgram-cg74-store-running-task-progress",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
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
            "    }",
        ],
        "    private boolean colgramIsStickerOrEmojiLocation(ImageLocation loc, Object parentObj) { // colgram-cg74-reconnect-recovery-v2\n"
        "        return loc != null && (loc.stickerSet != null\n"
        "                || parentObj instanceof TLRPC.TL_messages_stickerSet\n"
        "                || (loc.document != null && (MessageObject.isStickerDocument(loc.document) || MessageObject.isAnimatedEmoji(loc.document))));\n"
        "    }\n"
        "\n"
        "    private void colgramTriggerAllAccountsReconnectReload() {\n"
        "        colgramReconnectTimerWaves = 0;\n"
        "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
        "            colgramScheduleReconnectAvatarReload(a);\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramScheduleReconnectTimerIfNeeded() {\n"
        "        if (colgramReconnectTimerRunnable != null || colgramReconnectAvatarReceivers.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        if (colgramReconnectTimerWaves >= COLGRAM_MAX_RECONNECT_TIMER_WAVES) {\n"
        "            return;\n"
        "        }\n"
        "        if (!ApplicationLoader.isNetworkOnline() || ApplicationLoader.mainInterfacePaused) {\n"
        "            return;\n"
        "        }\n"
        "        colgramReconnectTimerRunnable = () -> {\n"
        "            colgramReconnectTimerRunnable = null;\n"
        "            if (colgramReconnectAvatarReceivers.isEmpty() || !ApplicationLoader.isNetworkOnline() || ApplicationLoader.mainInterfacePaused) {\n"
        "                return;\n"
        "            }\n"
        "            colgramReconnectTimerWaves++;\n"
        "            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
        "                colgramScheduleReconnectAvatarReload(a);\n"
        "            }\n"
        "        };\n"
        "        AndroidUtilities.runOnUIThread(colgramReconnectTimerRunnable, COLGRAM_RECONNECT_TIMER_MS);\n"
        "    }\n"
        "\n"
        "    private void colgramEnsureReconnectObservers() {\n"
        "        if (colgramReconnectObserversRegistered) {\n"
        "            return;\n"
        "        }\n"
        "        colgramReconnectObserversRegistered = true;\n"
        "        org.colgram.core.ColgramProxyManager.registerMediaRecoveryListener(() -> AndroidUtilities.runOnUIThread(this::colgramTriggerAllAccountsReconnectReload));\n"
        "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
        "            final int acc = a;\n"
        "            NotificationCenter.getInstance(acc).addObserver((id, account, args) -> {\n"
        "                if (id == NotificationCenter.didUpdateConnectionState) {\n"
        "                    if (ConnectionsManager.getInstance(acc).getConnectionState() == ConnectionsManager.ConnectionStateConnected) {\n"
        "                        colgramReconnectTimerWaves = 0;\n"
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
        "            boolean addedAny = false;\n"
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
        "                    addedAny = true;\n"
        "                }\n"
        "            }\n"
        "            if (addedAny) {\n"
        "                colgramReconnectTimerWaves = 0;\n"
        "            }\n"
        "            colgramScheduleReconnectTimerIfNeeded();\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private boolean colgramCheckAndNotifyPeerAvatarChanged(int account, ImageLocation loc) {\n"
        "        if (loc == null || loc.photoPeer == null || account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
        "            return false;\n"
        "        }\n"
        "        TLRPC.InputPeer peer = loc.photoPeer;\n"
        "        MessagesController mc = MessagesController.getInstance(account);\n"
        "        boolean big = loc.photoPeerType == ImageLocation.TYPE_BIG;\n"
        "        long userId = peer instanceof TLRPC.TL_inputPeerSelf ? UserConfig.getInstance(account).getClientUserId() : peer.user_id;\n"
        "        if (userId != 0) {\n"
        "            TLRPC.User liveUser = mc.getUser(userId);\n"
        "            if (liveUser != null) {\n"
        "                long livePhotoId = (liveUser.photo != null && !(liveUser.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) ? liveUser.photo.photo_id : 0L;\n"
        "                int liveDcId = (liveUser.photo != null && !(liveUser.photo instanceof TLRPC.TL_userProfilePhotoEmpty))\n"
        "                        ? (liveUser.photo.dc_id != 0 ? liveUser.photo.dc_id : ((big ? liveUser.photo.photo_big : liveUser.photo.photo_small) != null ? (big ? liveUser.photo.photo_big : liveUser.photo.photo_small).dc_id : 0))\n"
        "                        : 0;\n"
        "                if (livePhotoId != loc.photoId\n"
        "                        || (loc.dc_id != 0 && liveDcId != 0 && liveDcId != loc.dc_id)\n"
        "                        || (liveUser.access_hash != 0L && peer.access_hash != liveUser.access_hash && !(peer instanceof TLRPC.TL_inputPeerSelf))) {\n"
        "                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR);\n"
        "                    return true;\n"
        "                }\n"
        "            }\n"
        "        } else {\n"
        "            long cid = peer.channel_id != 0 ? peer.channel_id : peer.chat_id;\n"
        "            if (cid != 0) {\n"
        "                TLRPC.Chat liveChat = mc.getChat(cid);\n"
        "                if (liveChat != null) {\n"
        "                    long livePhotoId = (liveChat.photo != null && !(liveChat.photo instanceof TLRPC.TL_chatPhotoEmpty)) ? liveChat.photo.photo_id : 0L;\n"
        "                    int liveDcId = (liveChat.photo != null && !(liveChat.photo instanceof TLRPC.TL_chatPhotoEmpty))\n"
        "                            ? (liveChat.photo.dc_id != 0 ? liveChat.photo.dc_id : ((big ? liveChat.photo.photo_big : liveChat.photo.photo_small) != null ? (big ? liveChat.photo.photo_big : liveChat.photo.photo_small).dc_id : 0))\n"
        "                            : 0;\n"
        "                    if (livePhotoId != loc.photoId\n"
        "                            || (loc.dc_id != 0 && liveDcId != 0 && liveDcId != loc.dc_id)\n"
        "                            || (peer.channel_id != 0 && liveChat.access_hash != 0L && peer.access_hash != liveChat.access_hash)) {\n"
        "                        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT_AVATAR);\n"
        "                        return true;\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        return false;\n"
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
        "            int connState = ConnectionsManager.getInstance(account).getConnectionState();\n"
        "            if (connState != ConnectionsManager.ConnectionStateConnected && !ApplicationLoader.isNetworkOnline()) {\n"
        "                colgramScheduleReconnectTimerIfNeeded();\n"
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
        "                    ImageLocation thumbLoc = recv.getThumbLocation();\n"
        "                    boolean isPeer = (loc != null && loc.photoPeer != null) || (thumbLoc != null && thumbLoc.photoPeer != null);\n"
        "                    boolean isSticker = colgramIsStickerOrEmojiLocation(loc, null) || colgramIsStickerOrEmojiLocation(thumbLoc, null);\n"
        "                    if (isPeer) {\n"
        "                        boolean changed = colgramCheckAndNotifyPeerAvatarChanged(account, loc != null && loc.photoPeer != null ? loc : thumbLoc);\n"
        "                        if (changed) {\n"
        "                            continue;\n"
        "                        }\n"
        "                    }\n"
        "                    if (isPeer || isSticker) {\n"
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
        "            colgramScheduleReconnectTimerIfNeeded();\n"
        "        }, 700);\n"
        "    }",
        "ImageLoader.java wire media recovery listener, bounded 15s timer, thumb/sticker reconnect reload (CG74)",
        marker="// colgram-cg74-reconnect-recovery-v2",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (thumb != 0) {\n"
            "                            cacheThumbOutQueue.postRunnable(img.cacheTask, img.priority);\n"
            "                        } else if (img.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {\n"
            "                            img.runningTask = colgramLottieOutQueue.postRunnable(img.cacheTask, img.priority);\n"
            "                        } else {\n"
            "                            img.runningTask = cacheOutQueue.postRunnable(img.cacheTask, img.priority);\n"
            "                        }",
        ],
        "                        if (thumb != 0) { // colgram-cg74-store-running-task-load\n"
        "                            img.runningTask = cacheThumbOutQueue.postRunnable(img.cacheTask, img.priority);\n"
        "                        } else if (img.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {\n"
        "                            img.runningTask = colgramLottieOutQueue.postRunnable(img.cacheTask, img.priority);\n"
        "                        } else {\n"
        "                            img.runningTask = cacheOutQueue.postRunnable(img.cacheTask, img.priority);\n"
        "                        }",
        "ImageLoader.java store runningTask on cacheThumbOutQueue in loadImageForImageReceiver (CG74)",
        marker="// colgram-cg74-store-running-task-load",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            for (int a = 0; a < tasks.size(); a++) {\n"
            "                CacheOutTask task = tasks.get(a);\n"
            "                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {\n"
            "                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);\n"
            "                } else if (task.cacheImage.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {\n"
            "                    colgramLottieOutQueue.postRunnable(task, task.cacheImage.priority);\n"
            "                } else {\n"
            "                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);\n"
            "                }\n"
            "            }",
        ],
        "            for (int a = 0; a < tasks.size(); a++) { // colgram-cg74-store-running-task-loaded\n"
        "                CacheOutTask task = tasks.get(a);\n"
        "                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {\n"
        "                    task.cacheImage.runningTask = cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);\n"
        "                } else if (task.cacheImage.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {\n"
        "                    task.cacheImage.runningTask = colgramLottieOutQueue.postRunnable(task, task.cacheImage.priority);\n"
        "                } else {\n"
        "                    task.cacheImage.runningTask = cacheOutQueue.postRunnable(task, task.cacheImage.priority);\n"
        "                }\n"
        "            }",
        "ImageLoader.java store runningTask on all 3 queues in fileDidLoaded (CG74)",
        marker="// colgram-cg74-store-running-task-loaded",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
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
            "            img.setImageAndClear(null, null);",
        ],
        "            boolean isPeerAvatar = img.imageLocation != null\n"
        "                    && img.imageLocation.photoPeer != null\n"
        "                    && img.imageLocation.location != null\n"
        "                    && !img.imageReceiverArray.isEmpty();\n"
        "            boolean isStickerOrEmoji = img.imageLocation != null // colgram-cg74-sticker-retry-and-cachetype\n"
        "                    && !img.imageReceiverArray.isEmpty()\n"
        "                    && colgramIsStickerOrEmojiLocation(img.imageLocation, img.parentObject);\n"
        "            boolean colgramValidAccount = img.currentAccount >= 0 && img.currentAccount < UserConfig.MAX_ACCOUNT_COUNT; // colgram-cg70-retry-fresh-peer\n"
        "            if ((isPeerAvatar || isStickerOrEmoji) && colgramValidAccount && img.colgramAvatarRetryCount < COLGRAM_MAX_AVATAR_RETRIES && ApplicationLoader.isNetworkOnline()) {\n"
        "                int attempt = img.colgramAvatarRetryCount++;\n"
        "                long delayMs = COLGRAM_AVATAR_RETRY_DELAYS_MS[Math.min(attempt, COLGRAM_AVATAR_RETRY_DELAYS_MS.length - 1)];\n"
        "                if (img.colgramAvatarRetryRunnable != null) {\n"
        "                    imageLoadQueue.cancelRunnable(img.colgramAvatarRetryRunnable);\n"
        "                }\n"
        "                final int retryCacheType = (img.cacheType == 0 && img.imageLocation.key != null) ? 1 : img.cacheType;\n"
        "                final int retryPriority = isPeerAvatar ? FileLoader.PRIORITY_AVATAR : FileLoader.PRIORITY_HIGH;\n"
        "                Runnable retryTask = () -> {\n"
        "                    if (imageLoadingByUrl.get(location) != img || img.imageReceiverArray.isEmpty()\n"
        "                            || img.imageLocation == null) {\n"
        "                        return;\n"
        "                    }\n"
        "                    if (isPeerAvatar && img.imageLocation.location == null) {\n"
        "                        return;\n"
        "                    }\n"
        "                    img.colgramAvatarRetryRunnable = null;\n"
        "                    int acc = img.currentAccount;\n"
        "                    if (acc < 0 || acc >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
        "                        img.colgramMarkFailedOnClear = true;\n"
        "                        img.setImageAndClear(null, null);\n"
        "                        return;\n"
        "                    }\n"
        "                    TLRPC.InputPeer peer = img.imageLocation.photoPeer;\n"
        "                    if (peer != null) {\n"
        "                        MessagesController mc = MessagesController.getInstance(acc);\n"
        "                        boolean big = img.imageLocation.photoPeerType == ImageLocation.TYPE_BIG;\n"
        "                        long colgramPeerUserId = peer instanceof TLRPC.TL_inputPeerSelf ? UserConfig.getInstance(acc).getClientUserId() : peer.user_id;\n"
        "                        if (colgramPeerUserId != 0) {\n"
        "                            TLRPC.User liveUser = mc.getUser(colgramPeerUserId);\n"
        "                            if (liveUser != null) {\n"
        "                                long livePhotoId = (liveUser.photo != null && !(liveUser.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) ? liveUser.photo.photo_id : 0L;\n"
        "                                int liveDcId = (liveUser.photo != null && !(liveUser.photo instanceof TLRPC.TL_userProfilePhotoEmpty))\n"
        "                                        ? (liveUser.photo.dc_id != 0 ? liveUser.photo.dc_id : ((big ? liveUser.photo.photo_big : liveUser.photo.photo_small) != null ? (big ? liveUser.photo.photo_big : liveUser.photo.photo_small).dc_id : 0))\n"
        "                                        : 0;\n"
        "                                if (livePhotoId != img.imageLocation.photoId\n"
        "                                        || (img.imageLocation.dc_id != 0 && liveDcId != 0 && liveDcId != img.imageLocation.dc_id)\n"
        "                                        || (liveUser.access_hash != 0L && peer.access_hash != liveUser.access_hash && !(peer instanceof TLRPC.TL_inputPeerSelf))) {\n"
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
        "                            img.imageLocation, img.parentObject, img.ext, retryPriority, retryCacheType);\n"
        "                };\n"
        "                img.colgramAvatarRetryRunnable = retryTask;\n"
        "                imageLoadQueue.postRunnable(retryTask, delayMs);\n"
        "                return;\n"
        "            }\n"
        "            if (isPeerAvatar || isStickerOrEmoji) {\n"
        "                colgramRegisterReconnectAvatarReceivers(new ArrayList<>(img.imageReceiverArray));\n"
        "            }\n"
        "            img.colgramMarkFailedOnClear = true;\n"
        "            img.setImageAndClear(null, null);",
        "ImageLoader.java fix retryCacheType, TL_inputPeerSelf, sticker/emoji retry & mark failed (CG74)",
        marker="// colgram-cg74-sticker-retry-and-cachetype",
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
            "                reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    if (error == null) {\n"
            "                        final TLRPC.photos_Photos res = (TLRPC.photos_Photos) response;\n"
            "                        getMessagesStorage().putUsersAndChats(res.users, null, true, true);\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            putUsers(res.users, false);\n"
            "                            onLoaded(offset, count, res);\n"
            "                        });\n"
            "                    }\n"
            "                });",
        ],
        "                reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
        "                    if (error == null) {\n"
        "                        final TLRPC.photos_Photos res = (TLRPC.photos_Photos) response;\n"
        "                        getMessagesStorage().putUsersAndChats(res.users, null, true, true);\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            putUsers(res.users, false);\n"
        "                            onLoaded(offset, count, res);\n"
        "                        });\n"
        "                    } else { // colgram-cg74-dialog-photos-user-err\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            loading = false;\n"
        "                            lastLoadOffset = -1;\n"
        "                            lastLoadCount = -1;\n"
        "                        });\n"
        "                    }\n"
        "                });",
        "MessagesController.java DialogPhotos.load() reset loading on user error (CG74)",
        marker="// colgram-cg74-dialog-photos-user-err",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                            onLoaded(offset, count, res);\n"
            "                        });\n"
            "                    }\n"
            "                });\n"
            "            }\n"
            "        }\n"
            "\n"
            "        private void onLoaded(int offset, int count, TLRPC.photos_Photos res) {",
        ],
        "                            onLoaded(offset, count, res);\n"
        "                        });\n"
        "                    } else { // colgram-cg74-dialog-photos-chat-err\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            loading = false;\n"
        "                            lastLoadOffset = -1;\n"
        "                            lastLoadCount = -1;\n"
        "                        });\n"
        "                    }\n"
        "                });\n"
        "            }\n"
        "        }\n"
        "\n"
        "        private void onLoaded(int offset, int count, TLRPC.photos_Photos res) {",
        "MessagesController.java DialogPhotos.load() reset loading on chat error (CG74)",
        marker="// colgram-cg74-dialog-photos-chat-err",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_auto_delete_and_file_path_db(msg_dir: str, eol_patch_fn) -> int:
    ad_path = os.path.join(msg_dir, "AutoDeleteMediaTask.java")
    fp_path = os.path.join(msg_dir, "FilePathDatabase.java")
    changed = 0

    if _patch_once(
        ad_path,
        [
            "                final SparseArray<File> paths = ImageLoader.getInstance().createMediaPaths();\n"
            "                for (int a = 0; a < paths.size(); a++) {",
        ],
        "                final SparseArray<File> paths = ImageLoader.getInstance().createMediaPaths();\n"
        "                colgramMergeSandboxDirsDedup(paths, org.colgram.core.ColgramStorageSandbox.getAllSandboxDirectories(ApplicationLoader.applicationContext)); // colgram-cg74-merge-sandbox-keepmedia\n"
        "                for (int a = 0; a < paths.size(); a++) {",
        "AutoDeleteMediaTask.java merge sandbox dirs before keep-media sweep (CG74)",
        marker="// colgram-cg74-merge-sandbox-keepmedia",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        ad_path,
        [
            "                            boolean needDelete = lastUsageTime > 316000000 && lastUsageTime < timeLocal\n"
            "                                    && !usingFilePaths.contains(file.file.getPath())\n"
            "                                    && !org.colgram.core.ColgramStorageCapEnforcer.isProtectedFile(file.file, usingFilePaths, System.currentTimeMillis(), false);\n"
            "                            if (needDelete) {\n"
            "                                try {\n"
            "                                    if (BuildVars.LOGS_ENABLED) {\n"
            "                                        autoDeletedFiles++;\n"
            "                                        autoDeletedFilesSize += file.file.length();\n"
            "                                    }\n"
            "                                    if (BuildVars.DEBUG_PRIVATE_VERSION) {\n"
            "                                        FileLog.d(\"delete file \" + file.file.getPath() + \" last_usage_time=\" + lastUsageTime + \" time_local=\" + timeLocal + \" story=\" + file.isStory);\n"
            "                                    }\n"
            "                                    long colgramDelLen = file.file.length();\n"
            "                                    if (file.file.delete()) {\n"
            "                                        org.colgram.core.ColgramHookHandler.notifyMediaFileDeleted(file.file, colgramDelLen);\n"
            "                                    }",
        ],
        "                            boolean needDelete = lastUsageTime > 316000000 && lastUsageTime < timeLocal\n"
        "                                    && !usingFilePaths.contains(file.file.getPath())\n"
        "                                    && !org.colgram.core.ColgramStorageCapEnforcer.isProtectedFile(file.file, usingFilePaths, System.currentTimeMillis(), false)\n"
        "                                    && !org.colgram.core.ColgramStorageCapEnforcer.isUiEssentialCacheAsset(file.file); // colgram-cg74-keepmedia-ui-essential\n"
        "                            if (needDelete) {\n"
        "                                try {\n"
        "                                    if (BuildVars.LOGS_ENABLED) {\n"
        "                                        autoDeletedFiles++;\n"
        "                                        autoDeletedFilesSize += file.file.length();\n"
        "                                    }\n"
        "                                    if (BuildVars.DEBUG_PRIVATE_VERSION) {\n"
        "                                        FileLog.d(\"delete file \" + file.file.getPath() + \" last_usage_time=\" + lastUsageTime + \" time_local=\" + timeLocal + \" story=\" + file.isStory);\n"
        "                                    }\n"
        "                                    long colgramDelLen = file.file.length();\n"
        "                                    if (file.file.delete()) {\n"
        "                                        FilePathDatabase.invalidateDirCache(file.file.getAbsolutePath());\n"
        "                                        org.colgram.core.ColgramHookHandler.notifyMediaFileDeleted(file.file, colgramDelLen);\n"
        "                                    }",
        "AutoDeleteMediaTask.java protect UI-essential assets & invalidate dir cache in keep-media sweep (CG74)",
        marker="// colgram-cg74-keepmedia-ui-essential",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        ad_path,
        [
            "                        if (effectiveLastUsage <= 0L || org.colgram.core.ColgramStorageCapEnforcer.isProtectedFile(allFiles.get(i).file, usingFilePaths, System.currentTimeMillis(), true)) {\n"
            "                            skippedFiles++;\n"
            "                            continue;\n"
            "                        }\n"
            "                        long size = allFiles.get(i).file.length();\n"
            "\n"
            "                        try {\n"
            "                            if (allFiles.get(i).file.delete()) {\n"
            "                                totalSize -= size;\n"
            "                                deletedFilesBySize++;\n"
            "                                deletedFilesBySizeSize += size;\n"
            "                                org.colgram.core.ColgramHookHandler.notifyMediaFileDeleted(allFiles.get(i).file, size);\n"
            "                            }",
        ],
        "                        if (effectiveLastUsage <= 0L || org.colgram.core.ColgramStorageCapEnforcer.isProtectedFile(allFiles.get(i).file, usingFilePaths, System.currentTimeMillis(), true) || org.colgram.core.ColgramStorageCapEnforcer.isUiEssentialCacheAsset(allFiles.get(i).file)) { // colgram-cg74-sizelimit-ui-essential\n"
        "                            skippedFiles++;\n"
        "                            continue;\n"
        "                        }\n"
        "                        long size = allFiles.get(i).file.length();\n"
        "\n"
        "                        try {\n"
        "                            if (allFiles.get(i).file.delete()) {\n"
        "                                FilePathDatabase.invalidateDirCache(allFiles.get(i).file.getAbsolutePath());\n"
        "                                totalSize -= size;\n"
        "                                deletedFilesBySize++;\n"
        "                                deletedFilesBySizeSize += size;\n"
        "                                org.colgram.core.ColgramHookHandler.notifyMediaFileDeleted(allFiles.get(i).file, size);\n"
        "                            }",
        "AutoDeleteMediaTask.java protect UI-essential assets & invalidate dir cache in size sweep (CG74)",
        marker="// colgram-cg74-sizelimit-ui-essential",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        fp_path,
        [
            "        } else if (path != null) {\n"
            "            if (BuildVars.DEBUG_VERSION) {\n"
            "                FileLog.d(\"get file path cached id=\" + documentId + \" dc=\" + dc + \" type=\" + type + \" path=\" + path + \" in \" + (System.currentTimeMillis() - start) + \"ms\");\n"
            "            }\n"
            "            return path;\n"
            "        }",
        ],
        "        } else if (path != null) {\n"
        "            if (!new File(path).exists()) { // colgram-cg74-verify-cached-path\n"
        "                final String stalePath = path;\n"
        "                cache.put(key, NULL_PATH);\n"
        "                invalidateDirCache(stalePath);\n"
        "                postRunnable(() -> {\n"
        "                    if (new File(stalePath).exists()) {\n"
        "                        return;\n"
        "                    }\n"
        "                    ensureDatabaseCreated();\n"
        "                    if (database == null) {\n"
        "                        return;\n"
        "                    }\n"
        "                    SQLitePreparedStatement delState = null;\n"
        "                    try {\n"
        "                        delState = database.executeFast(\"DELETE FROM paths WHERE document_id = ? AND dc_id = ? AND type = ? AND path = ?\");\n"
        "                        delState.bindLong(1, documentId);\n"
        "                        delState.bindInteger(2, dc);\n"
        "                        delState.bindInteger(3, type);\n"
        "                        delState.bindString(4, stalePath);\n"
        "                        delState.step();\n"
        "                    } catch (Throwable e) {\n"
        "                        FileLog.e(e);\n"
        "                    } finally {\n"
        "                        if (delState != null) {\n"
        "                            delState.dispose();\n"
        "                        }\n"
        "                    }\n"
        "                });\n"
        "                return null;\n"
        "            }\n"
        "            if (BuildVars.DEBUG_VERSION) {\n"
        "                FileLog.d(\"get file path cached id=\" + documentId + \" dc=\" + dc + \" type=\" + type + \" path=\" + path + \" in \" + (System.currentTimeMillis() - start) + \"ms\");\n"
        "            }\n"
        "            return path;\n"
        "        }",
        "FilePathDatabase.java verify RAM cache hits exist on disk in getPath() (CG74)",
        marker="// colgram-cg74-verify-cached-path",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        fp_path,
        [
            "    public void removeFiles(List<CacheModel.FileInfo> filesToRemove) {\n"
            "        postRunnable(() -> {\n"
            "            SQLitePreparedStatement state = null;\n"
            "            try {\n"
            "                ensureDatabaseCreated();\n"
            "                database.beginTransaction();\n"
            "                state = database.executeFast(\"DELETE FROM paths_by_dialog_id WHERE path = ?\");\n"
            "                for (int i = 0; i < filesToRemove.size(); i++) {\n"
            "                    state.requery();\n"
            "                    state.bindString(1, shield(filesToRemove.get(i).file.getPath()));\n"
            "                    state.step();\n"
            "                }\n"
            "            } catch (Throwable e) {\n"
            "                FileLog.e(e);\n"
            "            } finally {\n"
            "                if (state != null) {\n"
            "                    state.dispose();\n"
            "                }\n"
            "                database.commitTransaction();\n"
            "            }\n"
            "        });\n"
            "    }",
        ],
        "    public void removeFiles(List<CacheModel.FileInfo> filesToRemove) { // colgram-cg74-remove-files-paths\n"
        "        if (filesToRemove == null || filesToRemove.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        postRunnable(() -> {\n"
        "            SQLitePreparedStatement state = null;\n"
        "            SQLitePreparedStatement pathsState = null;\n"
        "            HashSet<String> removedPaths = new HashSet<>();\n"
        "            try {\n"
        "                ensureDatabaseCreated();\n"
        "                if (database == null) {\n"
        "                    return;\n"
        "                }\n"
        "                database.beginTransaction();\n"
        "                state = database.executeFast(\"DELETE FROM paths_by_dialog_id WHERE path = ?\");\n"
        "                pathsState = database.executeFast(\"DELETE FROM paths WHERE path = ?\");\n"
        "                for (int i = 0; i < filesToRemove.size(); i++) {\n"
        "                    CacheModel.FileInfo info = filesToRemove.get(i);\n"
        "                    if (info == null || info.file == null) {\n"
        "                        continue;\n"
        "                    }\n"
        "                    String rawPath = info.file.getPath();\n"
        "                    removedPaths.add(rawPath);\n"
        "                    state.requery();\n"
        "                    state.bindString(1, shield(rawPath));\n"
        "                    state.step();\n"
        "                    pathsState.requery();\n"
        "                    pathsState.bindString(1, rawPath);\n"
        "                    pathsState.step();\n"
        "                    invalidateDirCache(rawPath);\n"
        "                }\n"
        "                if (!removedPaths.isEmpty()) {\n"
        "                    for (java.util.Map.Entry<String, String> entry : cache.entrySet()) {\n"
        "                        if (removedPaths.contains(entry.getValue())) {\n"
        "                            cache.remove(entry.getKey(), entry.getValue());\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            } catch (Throwable e) {\n"
        "                FileLog.e(e);\n"
        "            } finally {\n"
        "                if (state != null) {\n"
        "                    state.dispose();\n"
        "                }\n"
        "                if (pathsState != null) {\n"
        "                    pathsState.dispose();\n"
        "                }\n"
        "                if (database != null) {\n"
        "                    database.commitTransaction();\n"
        "                }\n"
        "            }\n"
        "        });\n"
        "    }",
        "FilePathDatabase.java also clean paths table, RAM cache, and dir cache in removeFiles() (CG74)",
        marker="// colgram-cg74-remove-files-paths",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_animated_emoji_drawable(comp_dir: str, eol_patch_fn) -> int:
    path = os.path.join(comp_dir, "AnimatedEmojiDrawable.java")
    changed = 0
    if _patch_once(
        path,
        [
            "        Drawable thumbDrawable = null;\n"
            "        TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(document.thumbs, 90);\n"
            "        if (\"video/webm\".equals(document.mime_type)) {\n"
            "            mediaLocation = ImageLocation.getForDocument(document);\n"
            "            mediaFilter = filter + \"_\" + ImageLoader.AUTOPLAY_FILTER;\n"
            "            SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(document.thumbs, Theme.key_windowBackgroundWhiteGrayIcon, 0.2f, true);\n"
            "            thumbDrawable = svgThumb;\n"
            "        } else if (\"application/x-tgsticker\".equals(document.mime_type)) {\n"
            "            String probableCacheKey = (cacheType != 0 ? cacheType + \"_\" : \"\") + documentId + \"@\" + filter;\n"
            "            if (SharedConfig.getDevicePerformanceClass() != SharedConfig.PERFORMANCE_CLASS_LOW || ((cacheType == CACHE_TYPE_KEYBOARD || cacheType == CACHE_TYPE_TOGGLEABLE_EDIT) || cacheType == CACHE_TYPE_FORUM_TOPIC_PULL_DOWN || !ImageLoader.getInstance().hasLottieMemCache(probableCacheKey))) {\n"
            "                float thumbAlpha = cacheType == CACHE_TYPE_FORUM_TOPIC_PULL_DOWN ? 0.8f : 0.2f;\n"
            "                SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(document.thumbs, Theme.key_windowBackgroundWhiteGrayIcon, thumbAlpha);\n"
            "                if (svgThumb != null && MessageObject.isAnimatedStickerDocument(document, true)) {\n"
            "                    svgThumb.overrideWidthAndHeight(512, 512);\n"
            "                }\n"
            "                thumbDrawable = svgThumb;\n"
            "            }\n"
            "            mediaLocation = ImageLocation.getForDocument(document);\n"
            "            mediaFilter = filter;\n"
            "        } else {\n"
            "            SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(document.thumbs, Theme.key_windowBackgroundWhiteGrayIcon, 0.2f, true);",
        ],
        "        Drawable thumbDrawable = null;\n"
        "        SvgHelper.SvgDrawable svgThumb = null; // colgram-cg74-emoji-hoist-svgthumb\n"
        "        TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(document.thumbs, 90);\n"
        "        if (\"video/webm\".equals(document.mime_type)) {\n"
        "            mediaLocation = ImageLocation.getForDocument(document);\n"
        "            mediaFilter = filter + \"_\" + ImageLoader.AUTOPLAY_FILTER;\n"
        "            svgThumb = DocumentObject.getSvgThumb(document.thumbs, Theme.key_windowBackgroundWhiteGrayIcon, 0.2f, true);\n"
        "            thumbDrawable = svgThumb;\n"
        "        } else if (\"application/x-tgsticker\".equals(document.mime_type)) {\n"
        "            String probableCacheKey = (cacheType != 0 ? cacheType + \"_\" : \"\") + documentId + \"@\" + filter;\n"
        "            if (SharedConfig.getDevicePerformanceClass() != SharedConfig.PERFORMANCE_CLASS_LOW || ((cacheType == CACHE_TYPE_KEYBOARD || cacheType == CACHE_TYPE_TOGGLEABLE_EDIT) || cacheType == CACHE_TYPE_FORUM_TOPIC_PULL_DOWN || !ImageLoader.getInstance().hasLottieMemCache(probableCacheKey))) {\n"
        "                float thumbAlpha = cacheType == CACHE_TYPE_FORUM_TOPIC_PULL_DOWN ? 0.8f : 0.2f;\n"
        "                svgThumb = DocumentObject.getSvgThumb(document.thumbs, Theme.key_windowBackgroundWhiteGrayIcon, thumbAlpha);\n"
        "                if (svgThumb != null && MessageObject.isAnimatedStickerDocument(document, true)) {\n"
        "                    svgThumb.overrideWidthAndHeight(512, 512);\n"
        "                }\n"
        "                thumbDrawable = svgThumb;\n"
        "            }\n"
        "            mediaLocation = ImageLocation.getForDocument(document);\n"
        "            mediaFilter = filter;\n"
        "        } else {\n"
        "            svgThumb = DocumentObject.getSvgThumb(document.thumbs, Theme.key_windowBackgroundWhiteGrayIcon, 0.2f, true);",
        "AnimatedEmojiDrawable.java hoist svgThumb for preview selection (CG74)",
        marker="// colgram-cg74-emoji-hoist-svgthumb",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                ImageLocation colgramPreviewLoc = ImageLocation.getForDocument(thumb, document);\n"
            "                if (mediaLocation != null && thumbDrawable != null && thumb != null",
        ],
        "                ImageLocation colgramPreviewLoc = ImageLocation.getForDocument(thumb, document);\n"
        "                if (mediaLocation != null && svgThumb != null && thumb != null // colgram-cg74-emoji-svgthumb-check",
        "AnimatedEmojiDrawable.java keep .webp preview when only Unicode fallback drawable exists (CG74)",
        marker="// colgram-cg74-emoji-svgthumb-check",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_animated_file_drawable(comp_dir: str, eol_patch_fn) -> int:
    path = os.path.join(comp_dir, "AnimatedFileDrawable.java")
    changed = 0

    if _patch_once(
        path,
        [
            "    // colgram-cg64-afd-schedule-gate\n"
            "    private long colgramLastAfdSwapMs;",
        ],
        "    // colgram-cg64-afd-schedule-gate\n"
        "    private long colgramLastAfdSwapMs;\n"
        "    // colgram-cg74-webm-auto-resume\n"
        "    private static final int COLGRAM_MAX_PAUSED_WEBM = 128;\n"
        "    private static final java.util.ArrayList<java.lang.ref.WeakReference<AnimatedFileDrawable>> colgramPausedWebmDrawables = new java.util.ArrayList<>();\n"
        "    private static boolean colgramWebmResumeObserverRegistered;\n"
        "    private volatile boolean colgramPausedByHardPause;\n"
        "\n"
        "    private static void colgramEnsureWebmResumeObserver() {\n"
        "        if (colgramWebmResumeObserverRegistered) {\n"
        "            return;\n"
        "        }\n"
        "        colgramWebmResumeObserverRegistered = true;\n"
        "        org.telegram.messenger.NotificationCenter.NotificationCenterDelegate delegate = (id, account, args) -> {\n"
        "            if (id == org.telegram.messenger.NotificationCenter.startAllHeavyOperations || id == org.telegram.messenger.NotificationCenter.screenStateChanged) {\n"
        "                AndroidUtilities.runOnUIThread(AnimatedFileDrawable::colgramResumePausedWebmStickers);\n"
        "            }\n"
        "        };\n"
        "        org.telegram.messenger.NotificationCenter.getGlobalInstance().addObserver(delegate, org.telegram.messenger.NotificationCenter.startAllHeavyOperations);\n"
        "        org.telegram.messenger.NotificationCenter.getGlobalInstance().addObserver(delegate, org.telegram.messenger.NotificationCenter.screenStateChanged);\n"
        "    }\n"
        "\n"
        "    private static void colgramRegisterPausedWebm(final AnimatedFileDrawable drawable) {\n"
        "        if (drawable == null || !drawable.isWebmSticker || drawable.destroyWhenDone || drawable.isRecycled || drawable.parents.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        drawable.colgramPausedByHardPause = true;\n"
        "        AndroidUtilities.runOnUIThread(() -> {\n"
        "            colgramEnsureWebmResumeObserver();\n"
        "            if (drawable.destroyWhenDone || drawable.isRecycled || drawable.parents.isEmpty()) {\n"
        "                drawable.colgramPausedByHardPause = false;\n"
        "                return;\n"
        "            }\n"
        "            if (!org.telegram.messenger.ApplicationLoader.mainInterfacePaused && org.telegram.messenger.ApplicationLoader.isScreenOn) {\n"
        "                drawable.colgramResumeFromHardPause();\n"
        "                return;\n"
        "            }\n"
        "            for (int i = colgramPausedWebmDrawables.size() - 1; i >= 0; i--) {\n"
        "                AnimatedFileDrawable existing = colgramPausedWebmDrawables.get(i).get();\n"
        "                if (existing == null || existing.destroyWhenDone || existing.isRecycled || existing.parents.isEmpty()) {\n"
        "                    colgramPausedWebmDrawables.remove(i);\n"
        "                } else if (existing == drawable) {\n"
        "                    return;\n"
        "                }\n"
        "            }\n"
        "            if (colgramPausedWebmDrawables.size() >= COLGRAM_MAX_PAUSED_WEBM) {\n"
        "                colgramPausedWebmDrawables.remove(0);\n"
        "            }\n"
        "            colgramPausedWebmDrawables.add(new java.lang.ref.WeakReference<>(drawable));\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private static void colgramResumePausedWebmStickers() {\n"
        "        if (org.telegram.messenger.ApplicationLoader.mainInterfacePaused || !org.telegram.messenger.ApplicationLoader.isScreenOn) {\n"
        "            return;\n"
        "        }\n"
        "        for (int i = colgramPausedWebmDrawables.size() - 1; i >= 0; i--) {\n"
        "            AnimatedFileDrawable d = colgramPausedWebmDrawables.remove(i).get();\n"
        "            if (d != null) {\n"
        "                d.colgramResumeFromHardPause();\n"
        "            }\n"
        "        }\n"
        "    }\n"
        "\n"
        "    @UiThread\n"
        "    private void colgramResumeFromHardPause() {\n"
        "        if (!colgramPausedByHardPause) {\n"
        "            return;\n"
        "        }\n"
        "        colgramPausedByHardPause = false;\n"
        "        if (destroyWhenDone || isRecycled || !isRunning || parents.isEmpty() || colgramIsHardPausedNow()) {\n"
        "            return;\n"
        "        }\n"
        "        ticksWithoutDraw = 0;\n"
        "        isPaused = false;\n"
        "        checkChoreographerInternal();\n"
        "        scheduleNextGetFrame();\n"
        "        invalidateInternal();\n"
        "    }",
        "AnimatedFileDrawable.java add weak paused .webm sticker auto-resume registry (CG74)",
        marker="// colgram-cg74-webm-auto-resume",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        if (renderingBuffer != null && colgramIsHardPausedNow()) {\n"
            "            return;\n"
            "        }",
        ],
        "        if (renderingBuffer != null && colgramIsHardPausedNow()) {\n"
        "            colgramRegisterPausedWebm(this); // colgram-cg74-webm-reg-sched\n"
        "            return;\n"
        "        }",
        "AnimatedFileDrawable.java register paused .webm sticker in scheduleNextGetFrame (CG74)",
        marker="// colgram-cg74-webm-reg-sched",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    private void checkChoreographerAfterDrawCall() {\n"
            "        ticksWithoutDraw = 0;\n"
            "        if (isPaused) {\n"
            "            isPaused = false;\n"
            "            checkChoreographer();\n"
            "        }\n"
            "    }\n"
            "\n"
            "    private final Choreographer60FpsContent.FrameCallback mUiThreadChoreographerCallback = this::onChoreographerFrame;\n"
            "    private boolean swapBuffersAllowedByChoreographer;\n"
            "\n"
            "    @UiThread\n"
            "    private void onChoreographerFrame(long frameTimeNanos) {\n"
            "        // colgram-cg64-afd-choreographer-gate\n"
            "        if (colgramIsHardPausedNow()) {\n"
            "            isPaused = true;\n"
            "            checkChoreographerInternal();\n"
            "            return;\n"
            "        }",
        ],
        "    private void checkChoreographerAfterDrawCall() {\n"
        "        ticksWithoutDraw = 0;\n"
        "        if (isPaused) {\n"
        "            isPaused = false;\n"
        "            colgramPausedByHardPause = false; // colgram-cg74-webm-reg-choreo\n"
        "            checkChoreographer();\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private final Choreographer60FpsContent.FrameCallback mUiThreadChoreographerCallback = this::onChoreographerFrame;\n"
        "    private boolean swapBuffersAllowedByChoreographer;\n"
        "\n"
        "    @UiThread\n"
        "    private void onChoreographerFrame(long frameTimeNanos) {\n"
        "        // colgram-cg64-afd-choreographer-gate\n"
        "        if (colgramIsHardPausedNow()) {\n"
        "            isPaused = true;\n"
        "            colgramRegisterPausedWebm(this);\n"
        "            checkChoreographerInternal();\n"
        "            return;\n"
        "        }",
        "AnimatedFileDrawable.java register paused .webm sticker on choreographer gate & clear flag on draw (CG74)",
        marker="// colgram-cg74-webm-reg-choreo",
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
        ],
        "                        int[] ports = new int[count];\n"
        "                        boolean[] hasSecret = new boolean[count]; // colgram-cg74-dc-options-10arg\n"
        "                        boolean[] isStatic = new boolean[count];\n"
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
        "                                hasSecret[i] = opt.secret != null && opt.secret.length > 0;\n"
        "                                isStatic[i] = opt.isStatic;\n"
        "                            }\n"
        "                        }\n"
        "                        org.colgram.core.ColgramTelegramDcAddresses.updateFromDcOptions(\n"
        "                                ApplicationLoader.applicationContext, ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports, hasSecret, isStatic);",
        "ConnectionsManager.java pass hasSecret and isStatic to ColgramTelegramDcAddresses.updateFromDcOptions (CG74)",
        marker="// colgram-cg74-dc-options-10arg",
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
    ui_dir = os.path.join(
        target_repo, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui"
    )
    comp_dir = os.path.join(ui_dir, "Components")

    total = 0
    total += _patch_file_load_operation(msg_dir, eol_patch_fn)
    total += _patch_file_loader(msg_dir, eol_patch_fn)
    total += _patch_file_loader_priority_queue(msg_dir, eol_patch_fn)
    total += _patch_profile_ui(ui_dir, eol_patch_fn)
    total += _patch_file_ref_controller(msg_dir, eol_patch_fn)
    total += _patch_image_receiver(msg_dir, eol_patch_fn)
    total += _patch_image_loader(msg_dir, eol_patch_fn)
    total += _patch_messages_controller(msg_dir, eol_patch_fn)
    total += _patch_auto_delete_and_file_path_db(msg_dir, eol_patch_fn)
    total += _patch_animated_emoji_drawable(comp_dir, eol_patch_fn)
    total += _patch_animated_file_drawable(comp_dir, eol_patch_fn)
    total += _patch_connections_manager(tgnet_dir, eol_patch_fn)
    if total:
        print(f" [+] {MARKER_PREFIX}: applied {total} patch(es)")
    else:
        print(f" [=] {MARKER_PREFIX}: already applied")
    return total

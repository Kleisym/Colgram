# -*- coding: utf-8 -*-
"""CG84 New Year Full-Stack Release Patcher (Telegram 13.4.6).

Covers:
- Track A: Fast animated stickers & sticker pack opening (WebM/TGS thumb skip,
  allowDrawWhileCacheGenerating, live mDecoder fallback, BitmapsCache all perf classes,
  sticker PRIORITY_HIGH, anti-LIFO [NORMAL, MAX), TYPE_SMALL cap 12/6 & immediate wakeup,
  single-chunk globalRequestPointer++ striping, medium sticker 64/128KB 4-req chunks,
  RLottieDrawable pool scaling + DEFAULT+2 + StringReader parseLottieMetadata,
  DispatchQueuePriority DEFAULT+2, remove AnimatedEmojiDrawable doOnIdle,
  ApplicationLoader getEffectiveLiveRttMs, eager bulk/media prewarm on pack open).
- Track B: Animated Free Telegram Premium stickers (WebmEncoder VP9+alpha helpers
  colgramEncodeLottieToWebm & colgramReencodeWebmToStickerBudget) + 4 Free Premium fixes
  (TranslateAlert2:424 + TranslateController, TranscribeButton local-first before
  useLocal/isSecret + fallback, ChatActivity 4386/14078/21721 + SendMessagesHelper:1922
  noforwards bypasses, AppGlobalConfig.range(10000, Integer.MAX_VALUE) pin lock).
- Track C: FileLoadOperation stall watchdog re-arm + stalled-slot discard +
  AutoDeleteMediaTask lock/unlock, FileLoader dedup size check, DownloadController
  custom emoji classification, MessagesController loadMessagesInternal no UI getChatSync
  + colgramFlushPendingLocalReadsIfGhostOff 100-ID chunking & removeLocalMentionReadIds.
- Track D: DialogsActivity communityId==0 guard + Liquid Glass scroll-idle blur fix,
  ChatActivity Liquid Glass scroll-idle blur fix, NotificationsController
  processEditedMessages removeNotificationsForDialog(getDialogId()),
  MainTabsActivity projected positionChats() + openNewsSettings.

Strictly 2-pass idempotent and EOL-preserving. Pure LF.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(new_norm.replace("\n", eol))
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
        return False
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
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(path, anchors[0].replace("\r\n", "\n"), new_norm, label))
    return False


def _tg(repo_path: str, *parts: str) -> str:
    return os.path.join(repo_path, "TMessagesProj", "src", "main", "java", *parts)


_WEBM_ENCODER_HELPERS = """\
    // COLGRAM_CG84_WEBM_STICKER_ENCODER = 1
    // COLGRAM_CG84_WEBM_STICKER_ENCODER_V2 = 1
    private static boolean colgramCommitTempWebm(File tmpOut, File outFile) {
        if (tmpOut == null || outFile == null) {
            return false;
        }
        if (!org.colgram.core.ColgramFreePremiumStickers.hasValidWebmHeader(tmpOut)) {
            try { tmpOut.delete(); } catch (Throwable ignored) {}
            return false;
        }
        try {
            if (outFile.exists()) {
                outFile.delete();
            }
            if (tmpOut.renameTo(outFile)) {
                return org.colgram.core.ColgramFreePremiumStickers.hasValidWebmHeader(outFile);
            }
            boolean copied = org.colgram.core.ColgramFreePremiumStickers.copyFileClean(tmpOut, outFile);
            try { tmpOut.delete(); } catch (Throwable ignored) {}
            return copied && org.colgram.core.ColgramFreePremiumStickers.hasValidWebmHeader(outFile);
        } catch (Throwable e) {
            FileLog.e(e);
            try { tmpOut.delete(); } catch (Throwable ignored) {}
            return false;
        }
    }

    public static boolean colgramEncodeLottieToWebm(
            File tgsFile, File outFile, int side, int maxFps, long maxDurationMs) {
        if (tgsFile == null || outFile == null || !tgsFile.isFile() || tgsFile.length() <= 0L) {
            return false;
        }
        RLottieNative lottie = null;
        try {
            lottie = RLottieNative.createFromFile(tgsFile.getAbsolutePath());
            if (lottie == null) {
                String json = org.telegram.messenger.ImageLoader.decompressGzip(tgsFile);
                if (!TextUtils.isEmpty(json)) {
                    lottie = RLottieNative.createFromRawJson(json);
                }
            }
            if (lottie == null) {
                return false;
            }
            final int frameCount = lottie.getFrameCount();
            final int srcFps = lottie.getFps() > 0 ? lottie.getFps() : 30;
            if (frameCount <= 0) {
                return false;
            }
            final int clampedSide = Math.max(128, Math.min(512, side > 0 ? side : 512));
            final long maxDurCap = Math.min(
                    org.colgram.core.ColgramFreePremiumStickers.MAX_VIDEO_DURATION_MS,
                    maxDurationMs > 0L ? maxDurationMs : org.colgram.core.ColgramFreePremiumStickers.MAX_VIDEO_DURATION_MS);
            final long durMs = Math.max(100L, Math.min(maxDurCap, Math.round(frameCount * 1000.0d / srcFps)));
            final long maxBytes = org.colgram.core.ColgramFreePremiumStickers.MAX_WEBM_BYTES;
            final int cappedSrcFps = Math.min(srcFps, maxFps > 0 ? maxFps : 30);

            File parent = outFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }

            long lastBitrate = 0L;
            long lastSz = 0L;
            for (int attempt = 0; attempt < 6; attempt++) {
                int[] plan = org.colgram.core.ColgramFreePremiumStickers.selectWebmEncodePass(attempt, cappedSrcFps);
                int targetFps = Math.max(10, plan[0]);
                long bitrate = attempt == 0
                        ? plan[1]
                        : org.colgram.core.ColgramFreePremiumStickers.computeAdaptiveNextBitrate(lastBitrate, lastSz, maxBytes, attempt);
                long passDurMs = attempt >= 5 ? Math.min(durMs, 1_900L) : (attempt >= 4 ? Math.min(durMs, 2_400L) : durMs);
                int outFrames = Math.max(1, (int) Math.ceil(targetFps * (passDurMs / 1000.0d)));
                File tmpOut = new File(parent, outFile.getName() + ".tmp." + System.nanoTime());
                long ptr = createEncoder(tmpOut.getAbsolutePath(), clampedSide, clampedSide, targetFps, bitrate);
                if (ptr == 0L) {
                    try { tmpOut.delete(); } catch (Throwable ignored) {}
                    return false;
                }
                Bitmap bitmap = null;
                boolean ok = true;
                boolean committed = false;
                try {
                    bitmap = Bitmap.createBitmap(clampedSide, clampedSide, Bitmap.Config.ARGB_8888);
                    ByteBuffer buffer = ByteBuffer.allocateDirect(bitmap.getByteCount());
                    for (int i = 0; i < outFrames; i++) {
                        int srcFrame = Math.min(frameCount - 1, (int) Math.floor((double) i * srcFps / targetFps));
                        int rc = -1;
                        for (int retry = 0; retry < 4; retry++) {
                            rc = lottie.getFrame(srcFrame, bitmap, true);
                            if (rc != -5) {
                                break;
                            }
                            android.os.SystemClock.sleep(5);
                        }
                        if (rc < 0) {
                            continue;
                        }
                        buffer.clear();
                        bitmap.copyPixelsToBuffer(buffer);
                        buffer.flip();
                        if (!writeFrame(ptr, buffer, clampedSide, clampedSide)) {
                            ok = false;
                            break;
                        }
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                    ok = false;
                } finally {
                    stop(ptr);
                    if (bitmap != null && !bitmap.isRecycled()) {
                        bitmap.recycle();
                    }
                }
                long sz = tmpOut.length();
                lastBitrate = bitrate;
                lastSz = sz;
                if (ok && sz > 0L && sz <= maxBytes) {
                    committed = colgramCommitTempWebm(tmpOut, outFile);
                }
                if (!committed) {
                    try { tmpOut.delete(); } catch (Throwable ignored) {}
                }
                android.util.Log.i("ColgramFreeSticker", "webm encode ok=" + committed
                        + " pass=" + attempt + " fps=" + targetFps + " br=" + bitrate
                        + " bytes=" + sz + " durMs=" + passDurMs);
                if (committed) {
                    return true;
                }
            }
            return false;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        } finally {
            if (lottie != null) {
                try { lottie.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    public static boolean colgramReencodeWebmToStickerBudget(
            File srcWebm, File outFile, int targetW, int targetH, double durationSec) {
        if (srcWebm == null || outFile == null || !srcWebm.isFile() || srcWebm.length() <= 0L) {
            return false;
        }
        int[] dims = org.colgram.core.ColgramFreePremiumStickers.computeStickerDimensions(targetW, targetH);
        int W = Math.max(2, (dims[0] + 1) & ~1);
        int H = Math.max(2, (dims[1] + 1) & ~1);
        long durMs = Math.max(100L, Math.min(
                org.colgram.core.ColgramFreePremiumStickers.MAX_VIDEO_DURATION_MS,
                Math.round(org.colgram.core.ColgramFreePremiumStickers.clampVideoDuration(durationSec) * 1000.0d)));
        final long maxBytes = org.colgram.core.ColgramFreePremiumStickers.MAX_WEBM_BYTES;

        File parent = outFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        long lastBitrate = 0L;
        long lastSz = 0L;
        for (int attempt = 0; attempt < 6; attempt++) {
            AnimatedFileDrawable decoder = null;
            Bitmap bitmap = null;
            long ptr = 0L;
            boolean ok = true;
            boolean committed = false;
            File tmpOut = new File(parent, outFile.getName() + ".tmp." + System.nanoTime());
            int targetFps = 30;
            long bitrate = 0L;
            long passDurMs = attempt >= 5 ? Math.min(durMs, 1_900L) : (attempt >= 4 ? Math.min(durMs, 2_400L) : durMs);
            try {
                decoder = new AnimatedFileDrawable(
                        srcWebm, true, 0, 0, null, null, null, 0,
                        UserConfig.selectedAccount, true, W, H, null);
                int srcFps = decoder.getFps() > 0 ? decoder.getFps() : 30;
                int[] plan = org.colgram.core.ColgramFreePremiumStickers.selectWebmEncodePass(attempt, srcFps);
                targetFps = Math.max(10, plan[0]);
                bitrate = attempt == 0
                        ? plan[1]
                        : org.colgram.core.ColgramFreePremiumStickers.computeAdaptiveNextBitrate(lastBitrate, lastSz, maxBytes, attempt);
                int outFrames = Math.max(1, (int) Math.ceil(targetFps * (passDurMs / 1000.0d)));
                float framesPerDraw = Math.max(0.25f, (float) srcFps / targetFps);
                ptr = createEncoder(tmpOut.getAbsolutePath(), W, H, targetFps, bitrate);
                if (ptr == 0L) {
                    try { tmpOut.delete(); } catch (Throwable ignored) {}
                    return false;
                }
                bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                Paint clearPaint = new Paint();
                clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
                Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                ByteBuffer buffer = ByteBuffer.allocateDirect(bitmap.getByteCount());
                float curFrame = 0f;
                int lastIdx = -1;
                RectF dstRect = new RectF(0, 0, W, H);
                for (int i = 0; i < outFrames; i++) {
                    int targetIdx = (int) curFrame;
                    while (lastIdx < targetIdx) {
                        decoder.getNextFrame(true);
                        lastIdx++;
                    }
                    Bitmap frameBmp = decoder.getBackgroundBitmap();
                    if (frameBmp == null || frameBmp.isRecycled()) {
                        curFrame += framesPerDraw;
                        continue;
                    }
                    canvas.drawPaint(clearPaint);
                    canvas.drawBitmap(frameBmp, null, dstRect, bmpPaint);
                    buffer.clear();
                    bitmap.copyPixelsToBuffer(buffer);
                    buffer.flip();
                    if (!writeFrame(ptr, buffer, W, H)) {
                        ok = false;
                        break;
                    }
                    curFrame += framesPerDraw;
                }
            } catch (Throwable e) {
                FileLog.e(e);
                ok = false;
            } finally {
                if (ptr != 0L) {
                    stop(ptr);
                }
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
                if (decoder != null) {
                    try { decoder.recycle(); } catch (Throwable ignored) {}
                }
            }
            long sz = tmpOut.length();
            lastBitrate = bitrate;
            lastSz = sz;
            if (ok && sz > 0L && sz <= maxBytes) {
                committed = colgramCommitTempWebm(tmpOut, outFile);
            }
            if (!committed) {
                try { tmpOut.delete(); } catch (Throwable ignored) {}
            }
            android.util.Log.i("ColgramFreeSticker", "webm reencode ok=" + committed
                    + " pass=" + attempt + " fps=" + targetFps + " br=" + bitrate
                    + " bytes=" + sz + " durMs=" + passDurMs);
            if (committed) {
                return true;
            }
        }
        return false;
    }

"""

def apply(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False

    # 1. WebmEncoder.java — native VP9+alpha sticker encoder helpers (V2: atomic temp, 6-pass closed-loop, -5 retry)
    wm_path = _tg(repo_path, "org", "telegram", "messenger", "video", "WebmEncoder.java")
    if os.path.isfile(wm_path):
        wm_norm, wm_eol = _read_norm(wm_path)
        if "COLGRAM_CG84_WEBM_STICKER_ENCODER_V2 = 1" not in wm_norm:
            wm_anchor = "    public static boolean convert(MediaCodecVideoConvertor.ConvertVideoParams params, int triesLeft) {"
            if "COLGRAM_CG84_WEBM_STICKER_ENCODER = 1" in wm_norm:
                ws = wm_norm.find("    // COLGRAM_CG84_WEBM_STICKER_ENCODER = 1\n")
                we = wm_norm.find(wm_anchor, ws if ws >= 0 else 0)
                if ws >= 0 and we > ws:
                    if eol_patch_fn is not None:
                        changed |= bool(eol_patch_fn(
                            wm_path, wm_norm[ws:we], _WEBM_ENCODER_HELPERS,
                            "WebmEncoder upgrade VP9+alpha sticker encoder to V2 (CG84.1)",
                        ))
                    else:
                        changed |= _write_if_changed(wm_path, wm_norm, wm_norm[:ws] + _WEBM_ENCODER_HELPERS + wm_norm[we:], wm_eol)
            else:
                changed |= _patch_once(
                    wm_path,
                    [wm_anchor],
                    _WEBM_ENCODER_HELPERS + wm_anchor,
                    "WebmEncoder add colgramEncodeLottieToWebm & colgramReencodeWebmToStickerBudget V2 (CG84.1)",
                    marker="COLGRAM_CG84_WEBM_STICKER_ENCODER_V2 = 1",
                    eol_patch_fn=eol_patch_fn,
                )

    # 2. ApplicationLoader.java — use effective 1-RTT live estimate instead of raw TLS+WS handshake RTT
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "messenger", "ApplicationLoader.java"),
        [
            "            if (org.colgram.core.net.MasqueH2Engine.getObservedPingRttMs() > 500L\n"
            "                    || org.colgram.core.ColgramTelegramWsBridge.getLastHandshakeRttMs() > 600) {"
        ],
        "            // COLGRAM_CG84_EFFECTIVE_LIVE_RTT = 1\n"
        "            if (org.colgram.core.net.MasqueH2Engine.getObservedPingRttMs() > 500L\n"
        "                    || org.colgram.core.ColgramTelegramWsBridge.getEffectiveLiveRttMs() > 600L) {",
        "ApplicationLoader isConnectionSlow use getEffectiveLiveRttMs (CG84)",
        marker="COLGRAM_CG84_EFFECTIVE_LIVE_RTT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. StickerEmojiCell.java — allow draw while cache generating + skip remote thumb when svgThumb present
    sec_path = _tg(repo_path, "org", "telegram", "ui", "Cells", "StickerEmojiCell.java")
    changed |= _patch_once(
        sec_path,
        ["        imageView.setAllowLoadingOnAttachedOnly(true);"],
        "        imageView.setAllowLoadingOnAttachedOnly(true);\n"
        "        imageView.setAllowDrawWhileCacheGenerating(true); // COLGRAM_CG84_STICKER_DRAW_LIVE = 1",
        "StickerEmojiCell setAllowDrawWhileCacheGenerating(true) (CG84)",
        marker="COLGRAM_CG84_STICKER_DRAW_LIVE = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        sec_path,
        [
            "                if (svgThumb != null) {\n"
            "                    imageView.setImage(ImageLocation.getForDocument(document), imageFilter, ImageLocation.getForDocument(thumb, document), null, null, null, svgThumb, 0, null, parentObject, 1);"
        ],
        "                if (svgThumb != null) {\n"
        "                    // COLGRAM_CG84_STICKER_SKIP_REMOTE_THUMB = 1\n"
        "                    imageView.setImage(ImageLocation.getForDocument(document), imageFilter, null, null, null, null, svgThumb, 0, null, parentObject, 1);",
        "StickerEmojiCell skip remote webp thumb when svgThumb present (CG84)",
        marker="COLGRAM_CG84_STICKER_SKIP_REMOTE_THUMB = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. EmojiPacksAlert.java — skip remote thumb + allow live draw + warm transport on show()
    epa_path = _tg(repo_path, "org", "telegram", "ui", "Components", "EmojiPacksAlert.java")
    changed |= _patch_once(
        epa_path,
        [
            "            previewImageReceiver.setImage(\n"
            "                ImageLocation.getForDocument(document), \"140_140\",\n"
            "                ImageLocation.getForDocument(thumb, document), \"140_140\",\n"
            "                svgThumb,\n"
            "                0, null, null, 0\n"
            "            );"
        ],
        "            // COLGRAM_CG84_EMOJIPACKS_SKIP_THUMB = 1\n"
        "            final boolean colgramSkipThumb = svgThumb != null && MessageObject.canAutoplayAnimatedSticker(document);\n"
        "            previewImageReceiver.setAllowDrawWhileCacheGenerating(true);\n"
        "            previewImageReceiver.setImage(\n"
        "                ImageLocation.getForDocument(document), \"140_140\",\n"
        "                colgramSkipThumb ? null : ImageLocation.getForDocument(thumb, document), colgramSkipThumb ? null : \"140_140\",\n"
        "                svgThumb,\n"
        "                0, null, null, 0\n"
        "            );",
        "EmojiPacksAlert skip remote thumb & allow live draw (CG84)",
        marker="COLGRAM_CG84_EMOJIPACKS_SKIP_THUMB = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        epa_path,
        [
            "    @Override\n"
            "    public void show() {\n"
            "        super.show();\n"
            "        listView.setAdapter(adapter = new Adapter());"
        ],
        "    @Override\n"
        "    public void show() {\n"
        "        super.show();\n"
        "        // COLGRAM_CG84_EMOJIPACKS_PREWARM = 1\n"
        "        try {\n"
        "            org.colgram.core.net.MasqueH2Engine.warmBulkCarrierIfForeground();\n"
        "            org.colgram.core.ColgramTelegramWsBridge.prewarmMediaDcForStickerPack(\n"
        "                    ConnectionsManager.getInstance(currentAccount).getCurrentDatacenterId());\n"
        "        } catch (Throwable ignored) {}\n"
        "        listView.setAdapter(adapter = new Adapter());",
        "EmojiPacksAlert warm bulk carrier & media DC on show() (CG84)",
        marker="COLGRAM_CG84_EMOJIPACKS_PREWARM = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 5. ChatMessageCell.java — skip redundant remote thumb for video stickers when pathThumb exists
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "ui", "Cells", "ChatMessageCell.java"),
        [
            "                        if (messageObject.isVideoSticker()) {\n"
            "                            photoImage.setImage(ImageLocation.getForDocument(messageObject.getDocument()), ImageLoader.AUTOPLAY_FILTER,\n"
            "                                    ImageLocation.getForObject(currentPhotoObjectThumb, photoParentObject), \"b1\",\n"
            "                                    messageObject.pathThumb,"
        ],
        "                        if (messageObject.isVideoSticker()) {\n"
        "                            // COLGRAM_CG84_CHAT_VIDEO_STICKER_SKIP_THUMB = 1\n"
        "                            ImageLocation colgramVidThumbLoc = messageObject.pathThumb != null ? null : ImageLocation.getForObject(currentPhotoObjectThumb, photoParentObject);\n"
        "                            photoImage.setImage(ImageLocation.getForDocument(messageObject.getDocument()), ImageLoader.AUTOPLAY_FILTER,\n"
        "                                    colgramVidThumbLoc, colgramVidThumbLoc != null ? \"b1\" : null,\n"
        "                                    messageObject.pathThumb,",
        "ChatMessageCell skip remote thumb on video sticker when pathThumb present (CG84)",
        marker="COLGRAM_CG84_CHAT_VIDEO_STICKER_SKIP_THUMB = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 6. AnimatedEmojiDrawable.java — allow live draw while cache generating + remove doOnIdle delay
    aed_path = _tg(repo_path, "org", "telegram", "ui", "Components", "AnimatedEmojiDrawable.java")
    changed |= _patch_once(
        aed_path,
        ["            imageReceiver.setAllowLoadingOnAttachedOnly(true);"],
        "            imageReceiver.setAllowLoadingOnAttachedOnly(true);\n"
        "            imageReceiver.setAllowDrawWhileCacheGenerating(true); // COLGRAM_CG84_ANIM_EMOJI_DRAW_LIVE = 1",
        "AnimatedEmojiDrawable setAllowDrawWhileCacheGenerating(true) (CG84)",
        marker="COLGRAM_CG84_ANIM_EMOJI_DRAW_LIVE = 1",
        eol_patch_fn=eol_patch_fn,
    )
    aed_norm, aed_eol = _read_norm(aed_path)
    if "COLGRAM_CG84_EMOJI_FETCH_NO_IDLE = 1" not in aed_norm:
        aed_new = aed_norm
        repls = [
            (
                "NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds)));",
                "AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds)); // COLGRAM_CG84_EMOJI_FETCH_NO_IDLE = 1",
            ),
            (
                "objects -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {",
                "objects -> AndroidUtilities.runOnUIThread(() -> {",
            ),
            (
                "ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {",
                "ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {",
            ),
        ]
        # Only remove matching extra trailing ')' for the 2nd & 3rd doOnIdle replacements
        if repls[0][0] in aed_new:
            aed_new = aed_new.replace(repls[0][0], repls[0][1], 1)
        if repls[1][0] in aed_new:
            s_i = aed_new.index(repls[1][0])
            end_i = aed_new.find("})));", s_i)
            if end_i > s_i:
                aed_new = aed_new[:s_i] + repls[1][1] + aed_new[s_i + len(repls[1][0]):end_i] + "}));" + aed_new[end_i + 5:]
        if repls[2][0] in aed_new:
            s_i = aed_new.index(repls[2][0])
            end_i = aed_new.find("})));", s_i)
            if end_i > s_i:
                aed_new = aed_new[:s_i] + repls[2][1] + aed_new[s_i + len(repls[2][0]):end_i] + "}));" + aed_new[end_i + 5:]
        if aed_new != aed_norm:
            if eol_patch_fn is not None:
                # Re-write via raw preserve when multi-hunk
                changed |= _write_if_changed(aed_path, aed_norm, aed_new, aed_eol)
            else:
                changed |= _write_if_changed(aed_path, aed_norm, aed_new, aed_eol)

    # 7. ImageLoader.java — sticker PRIORITY_HIGH (below avatar) + WEBM chat sticker stream PRIORITY_HIGH
    il_path = _tg(repo_path, "org", "telegram", "messenger", "ImageLoader.java")
    changed |= _patch_once(
        il_path,
        [
            "                            boolean isCustomEmojiLoad = imageLocation.document != null\n"
            "                                    && MessageObject.isAnimatedEmoji(imageLocation.document);"
        ],
        "                            // COLGRAM_CG84_STICKER_PRIORITY_HIGH = 1\n"
        "                            boolean isCustomEmojiLoad = imageLocation.document != null\n"
        "                                    && (MessageObject.isAnimatedEmoji(imageLocation.document)\n"
        "                                            || MessageObject.isStickerDocument(imageLocation.document)\n"
        "                                            || MessageObject.isAnimatedStickerDocument(imageLocation.document, true)\n"
        "                                            || MessageObject.isVideoSticker(imageLocation.document));",
        "ImageLoader promote visible sticker docs to PRIORITY_HIGH (CG84)",
        marker="COLGRAM_CG84_STICKER_PRIORITY_HIGH = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        il_path,
        [
            "                    fileDrawable = new AnimatedFileDrawable(cacheImage.finalFilePath, fistFrame, notCreateStream ? 0 : size, cacheImage.priority, notCreateStream ? null : document, document == null && !notCreateStream ? cacheImage.imageLocation : null, cacheImage.parentObject, seekTo, cacheImage.currentAccount, false, 0, 0, cacheOptions, cacheType, !AUTOPLAY_FILTER_NONLOOP.equals(cacheImage.filter));"
        ],
        "                    // COLGRAM_CG84_WEBM_STICKER_STREAM_HIGH = 1\n"
        "                    int colgramStreamPrio = (MessageObject.isVideoSticker(document) || MessageObject.isWebM(document)) ? FileLoader.PRIORITY_HIGH : cacheImage.priority;\n"
        "                    fileDrawable = new AnimatedFileDrawable(cacheImage.finalFilePath, fistFrame, notCreateStream ? 0 : size, colgramStreamPrio, notCreateStream ? null : document, document == null && !notCreateStream ? cacheImage.imageLocation : null, cacheImage.parentObject, seekTo, cacheImage.currentAccount, false, 0, 0, cacheOptions, cacheType, !AUTOPLAY_FILTER_NONLOOP.equals(cacheImage.filter));",
        "ImageLoader pass PRIORITY_HIGH to video/WEBM sticker stream (CG84)",
        marker="COLGRAM_CG84_WEBM_STICKER_STREAM_HIGH = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8. FileLoaderPriorityQueue.java — anti-LIFO [NORMAL, MAX) + TYPE_SMALL cap 12 Wi-Fi / 6 cell
    fpq_path = _tg(repo_path, "org", "telegram", "messenger", "FileLoaderPriorityQueue.java")
    changed |= _patch_once(
        fpq_path,
        [
            "        final boolean opInMaxBand = !operation.wasStarted() && opPriority >= PRIORITY_VALUE_MAX; // colgram-cg74-no-lifo-max-thrash colgram-cg83-avatar-fifo-no-preempt\n"
            "        for (int i = 0; i < allOperations.size(); i++) {\n"
            "            final FileLoadOperation existing = allOperations.get(i);\n"
            "            final int existingPriority = existing.getPriority();\n"
            "            if (opInMaxBand && existingPriority >= PRIORITY_VALUE_MAX && existing.wasStarted()) {\n"
            "                continue;\n"
            "            }"
        ],
        "        final boolean opInMaxBand = !operation.wasStarted() && opPriority >= PRIORITY_VALUE_MAX; // colgram-cg74-no-lifo-max-thrash colgram-cg83-avatar-fifo-no-preempt\n"
        "        // COLGRAM_CG84_ANTI_LIFO_NORMAL_BAND = 1\n"
        "        final boolean opInNormalBand = !operation.wasStarted() && opPriority >= PRIORITY_VALUE_NORMAL && opPriority < PRIORITY_VALUE_MAX;\n"
        "        for (int i = 0; i < allOperations.size(); i++) {\n"
        "            final FileLoadOperation existing = allOperations.get(i);\n"
        "            final int existingPriority = existing.getPriority();\n"
        "            if (opInMaxBand && existingPriority >= PRIORITY_VALUE_MAX && existing.wasStarted()) {\n"
        "                continue;\n"
        "            }\n"
        "            if (opInNormalBand && existingPriority >= PRIORITY_VALUE_NORMAL && existingPriority < PRIORITY_VALUE_MAX && existing.wasStarted()) {\n"
        "                continue;\n"
        "            }",
        "FileLoaderPriorityQueue extend anti-LIFO guard to [NORMAL, MAX) (CG84)",
        marker="COLGRAM_CG84_ANTI_LIFO_NORMAL_BAND = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        fpq_path,
        [
            "            max = Math.max(max, colgramWifiQueue\n"
            "                    ? (type == TYPE_LARGE ? 4 : 8)\n"
            "                    : (type == TYPE_LARGE ? 2 : 4));"
        ],
        "            // COLGRAM_CG84_SMALL_QUEUE_CAP = 1\n"
        "            int colgramCellSmall = ApplicationLoader.isConnectionSlow() ? 4 : 6;\n"
        "            max = Math.max(max, colgramWifiQueue\n"
        "                    ? (type == TYPE_LARGE ? 4 : 12)\n"
        "                    : (type == TYPE_LARGE ? 2 : colgramCellSmall));",
        "FileLoaderPriorityQueue raise FG TYPE_SMALL cap to 12 Wi-Fi / 6 cell (CG84)",
        marker="COLGRAM_CG84_SMALL_QUEUE_CAP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 9. FileLoader.java — immediate wakeup for TYPE_SMALL + size validation on dedup
    fl_path = _tg(repo_path, "org", "telegram", "messenger", "FileLoader.java")
    changed |= _patch_once(
        fl_path,
        ["                queue.checkLoadingOperations(operation.isStory);"],
        "                queue.checkLoadingOperations(operation.isStory || (queue.type == FileLoaderPriorityQueue.TYPE_SMALL && queue.getCount() > 0)); // COLGRAM_CG84_IMMEDIATE_SMALL_QUEUE = 1",
        "FileLoader immediate checkLoadingOperations for TYPE_SMALL (CG84)",
        marker="COLGRAM_CG84_IMMEDIATE_SMALL_QUEUE = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        fl_path,
        [
            "            // COLGRAM_CG84_DEDUP_SIZE_GUARD = 1\n"
            "            // COLGRAM_CG84_DEDUP_SIZE_GUARD_V2 = 1\n"
            "            boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;\n"
            "            if (colgramOnDisk && colgramExpectedBytes > 0L && colgramExisting.length() < colgramExpectedBytes\n"
            "                    && !org.colgram.core.ColgramStorageIndex.isManagedModifiedFile(colgramExisting)) {\n"
            "                colgramOnDisk = false;\n"
            "            }\n"
            "            // colgram-cg44-dup-if-on-disk\n"
            "            if (org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(\n"
            "                    fileName, colgramExpectedBytes, System.currentTimeMillis(), colgramOnDisk)) {\n"
            "                if (delegate != null && colgramExisting != null) {\n"
            "                    delegate.fileDidLoaded(fileName, colgramExisting, cacheType);\n"
            "                }\n"
            "                return;\n"
            "            }",
            "            // COLGRAM_CG84_DEDUP_SIZE_GUARD = 1\n"
            "            boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L\n"
            "                    && (colgramExpectedBytes <= 0L || colgramExisting.length() >= colgramExpectedBytes\n"
            "                            || org.colgram.core.ColgramStorageIndex.isManagedModifiedFile(colgramExisting));\n"
            "            // colgram-cg44-dup-if-on-disk\n"
            "            if (org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(\n"
            "                    fileName, colgramExpectedBytes, System.currentTimeMillis(), colgramOnDisk)) {\n"
            "                if (delegate != null && colgramExisting != null) {\n"
            "                    delegate.fileDidLoaded(fileName, colgramExisting, cacheType);\n"
            "                }\n"
            "                return;\n"
            "            }",
            "            boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;\n"
            "            // colgram-cg44-dup-if-on-disk\n"
            "            if (org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(\n"
            "                    fileName, colgramExpectedBytes, System.currentTimeMillis(), colgramOnDisk)) {\n"
            "                return;\n"
            "            }"
        ],
        "            // COLGRAM_CG84_DEDUP_SIZE_GUARD = 1\n"
        "            // COLGRAM_CG84_DEDUP_SIZE_GUARD_V2 = 1\n"
        "            // COLGRAM_CG84_DEDUP_SIZE_GUARD_V3 = 1\n"
        "            boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;\n"
        "            if (colgramOnDisk && colgramExpectedBytes > 0L && colgramExisting.length() < colgramExpectedBytes\n"
        "                    && !org.colgram.core.ColgramStorageIndex.isManagedModifiedFile(colgramExisting)) {\n"
        "                colgramOnDisk = false;\n"
        "            }\n"
        "            // colgram-cg44-dup-if-on-disk\n"
        "            if (org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(\n"
        "                    fileName, colgramExpectedBytes, System.currentTimeMillis(), colgramOnDisk)) {\n"
        "                if (delegate != null && colgramExisting != null) {\n"
        "                    delegate.fileDidLoaded(fileName, colgramExisting, parentObject, cacheType);\n"
        "                }\n"
        "                return;\n"
        "            }",
        "FileLoader verify file size & notify delegate on dedup (CG84)",
        marker="COLGRAM_CG84_DEDUP_SIZE_GUARD_V3 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 10. FileLoadOperation.java — sticker chunks, single-chunk striping, watchdog re-arm + slot discard, AutoDeleteMediaTask lock/unlock
    flo_path = _tg(repo_path, "org", "telegram", "messenger", "FileLoadOperation.java")
    changed |= _patch_once(
        flo_path,
        [
            "            if (isSmallOrThumbOrAvatar) {\n"
            "                // COLGRAM_CG84_MEDIUM_STICKER_CHUNKS = 1\n"
            "                boolean colgramMedSticker = allowDisordererFileSave\n"
            "                        && totalBytesCount > 32L * 1024L && totalBytesCount <= 512L * 1024L\n"
            "                        && !ApplicationLoader.isConnectionSlow()\n"
            "                        && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation)\n"
            "                        && !(location instanceof TLRPC.TL_inputStickerSetThumb);\n"
            "                downloadChunkSize = colgramMedSticker ? (colgramWifi ? 1024 * 128 : 1024 * 64) : 1024 * 32;\n"
            "                downloadChunkSizeBig = 1024 * 128;\n"
            "                int colgramMedReqs = colgramMedSticker ? 4 : 2;\n"
            "                maxDownloadRequests = colgramMedReqs;\n"
            "                maxDownloadRequestsBig = colgramMedReqs;\n"
            "                maxDownloadRequestsAnimation = colgramMedReqs;\n"
            "            } else if (colgramWifi) {",
            "            if (isSmallOrThumbOrAvatar) {\n"
            "                downloadChunkSize = 1024 * 32;\n"
            "                downloadChunkSizeBig = 1024 * 128;\n"
            "                maxDownloadRequests = 2;\n"
            "                maxDownloadRequestsBig = 2;\n"
            "                maxDownloadRequestsAnimation = 2;\n"
            "            } else if (colgramWifi) {"
        ],
        "            if (isSmallOrThumbOrAvatar) {\n"
        "                // COLGRAM_CG84_MEDIUM_STICKER_CHUNKS = 1\n"
        "                // COLGRAM_CG84_MEDIUM_STICKER_CHUNKS_V2 = 1\n"
        "                boolean colgramMedSticker = allowDisordererFileSave\n"
        "                        && totalBytesCount > 32L * 1024L && totalBytesCount <= 512L * 1024L\n"
        "                        && !ApplicationLoader.isConnectionSlow()\n"
        "                        && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation)\n"
        "                        && !(location instanceof TLRPC.TL_inputStickerSetThumb);\n"
        "                if (colgramMedSticker) {\n"
        "                    downloadChunkSize = colgramWifi ? 1024 * 128 : 1024 * 64;\n"
        "                    downloadChunkSizeBig = 1024 * 128;\n"
        "                    maxDownloadRequests = 4;\n"
        "                    maxDownloadRequestsBig = 4;\n"
        "                    maxDownloadRequestsAnimation = 4;\n"
        "                } else {\n"
        "                    downloadChunkSize = 1024 * 32;\n"
        "                    downloadChunkSizeBig = 1024 * 128;\n"
        "                    maxDownloadRequests = 2;\n"
        "                    maxDownloadRequestsBig = 2;\n"
        "                    maxDownloadRequestsAnimation = 2;\n"
        "                }\n"
        "            } else if (colgramWifi) {",
        "FileLoadOperation medium sticker 64/128KB chunks & 4 reqs (CG84)",
        marker="COLGRAM_CG84_MEDIUM_STICKER_CHUNKS_V2 = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        flo_path,
        [
            "        if (colgramSmallOrThumbOrAvatar || ApplicationLoader.isConnectionSlow()) {\n"
            "            useDownloadByteBudget = false;\n"
            "            downloadConnectionsCount = ApplicationLoader.isConnectionSlow() ? 1 : 2;\n"
            "            if (currentMaxDownloadRequests > 2) {\n"
            "                currentMaxDownloadRequests = 2;\n"
            "            }\n"
            "            return;\n"
            "        }"
        ],
        "        if (colgramSmallOrThumbOrAvatar || ApplicationLoader.isConnectionSlow()) {\n"
        "            // COLGRAM_CG84_MEDIUM_STICKER_BUDGET = 1\n"
        "            boolean colgramMedStickerCap = allowDisordererFileSave\n"
        "                    && totalBytesCount > 32L * 1024L && totalBytesCount <= 512L * 1024L\n"
        "                    && !ApplicationLoader.isConnectionSlow()\n"
        "                    && !(location instanceof TLRPC.TL_inputPeerPhotoFileLocation)\n"
        "                    && !(location instanceof TLRPC.TL_inputStickerSetThumb);\n"
        "            useDownloadByteBudget = false;\n"
        "            downloadConnectionsCount = ApplicationLoader.isConnectionSlow() ? 1 : 2;\n"
        "            int colgramCapReqs = colgramMedStickerCap ? 4 : 2;\n"
        "            if (currentMaxDownloadRequests > colgramCapReqs) {\n"
        "                currentMaxDownloadRequests = colgramCapReqs;\n"
        "            }\n"
        "            return;\n"
        "        }",
        "FileLoadOperation allow 4 reqs for medium stickers (CG84)",
        marker="COLGRAM_CG84_MEDIUM_STICKER_BUDGET = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        flo_path,
        [
            "                // Both pool sizes are powers of two; keep the index valid if the counter wraps.\n"
            "                connectionType = ConnectionsManager.ConnectionTypeDownload | ((requestsCount & (downloadConnectionsCount - 1)) << 16);\n"
            "                //globalRequestPointer++;"
        ],
        "                // COLGRAM_CG84_STRIPE_SINGLE_CHUNK = 1\n"
        "                int colgramConnSlot = ((totalBytesCount > 0 && totalBytesCount <= currentDownloadChunkSize) || (requestsCount == 0 && allowDisordererFileSave))\n"
        "                        ? ((globalRequestPointer++) & (downloadConnectionsCount - 1))\n"
        "                        : (requestsCount & (downloadConnectionsCount - 1));\n"
        "                connectionType = ConnectionsManager.ConnectionTypeDownload | (colgramConnSlot << 16);",
        "FileLoadOperation stripe single-chunk downloads across sockets (CG84)",
        marker="COLGRAM_CG84_STRIPE_SINGLE_CHUNK = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        flo_path,
        [
            "                colgramCancelStallWatchdog(); // colgram-cg83-watchdog-on-reply\n"
            "                if (requestInfo.cancelled) {"
        ],
        "                colgramCancelStallWatchdog(); // colgram-cg83-watchdog-on-reply\n"
        "                // COLGRAM_CG84_WATCHDOG_REARM_PIPELINED = 1\n"
        "                if (requestInfos != null && requestInfos.size() > 1) {\n"
        "                    colgramArmStallWatchdog();\n"
        "                }\n"
        "                if (requestInfo.cancelled) {",
        "FileLoadOperation re-arm watchdog if pipelined chunk still active (CG84)",
        marker="COLGRAM_CG84_WATCHDOG_REARM_PIPELINED = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        flo_path,
        [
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
            "                    } catch (Throwable ignored) {}"
        ],
        "            // COLGRAM_CG84_WATCHDOG_DISCARD_EXACT_SLOT = 1\n"
        "            int colgramStalledSlotsMask = 0;\n"
        "            for (int i = 0; i < requestInfos.size(); i++) {\n"
        "                RequestInfo info = requestInfos.get(i);\n"
        "                if (info != null && info.requestToken != 0) {\n"
        "                    colgramStalledSlotsMask |= (1 << Math.min(7, info.connectionType >>> 16));\n"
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
        "                        if (colgramStalledSlotsMask == 0) {\n"
        "                            ConnectionsManager.getInstance(currentAccount).checkConnection();\n"
        "                        } else {\n"
        "                            for (int slotBit = 0; slotBit < 8; slotBit++) {\n"
        "                                if ((colgramStalledSlotsMask & (1 << slotBit)) != 0) {\n"
        "                                    ConnectionsManager.getInstance(currentAccount).checkConnection();\n"
        "                                    break;\n"
        "                                }\n"
        "                            }\n"
        "                        }\n"
        "                    } catch (Throwable ignored) {}",
        "FileLoadOperation watchdog discard only stalled connection slot(s) (CG84)",
        marker="COLGRAM_CG84_WATCHDOG_DISCARD_EXACT_SLOT = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        flo_path,
        [
            "    public boolean start(final FileLoadOperationStream stream, final long streamOffset, final boolean streamPriority) {\n"
            "        startTime = System.currentTimeMillis();"
        ],
        "    public boolean start(final FileLoadOperationStream stream, final long streamOffset, final boolean streamPriority) {\n"
        "        startTime = System.currentTimeMillis();\n"
        "        // COLGRAM_CG84_LOCK_ACTIVE_TEMP = 1\n"
        "        try {\n"
        "            if (cacheFileTemp != null) AutoDeleteMediaTask.lockFile(cacheFileTemp);\n"
        "            if (cacheFilePreload != null) AutoDeleteMediaTask.lockFile(cacheFilePreload);\n"
        "        } catch (Throwable ignored) {}",
        "FileLoadOperation lock temp/preload files in AutoDeleteMediaTask (CG84)",
        marker="COLGRAM_CG84_LOCK_ACTIVE_TEMP = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        flo_path,
        [
            "    private void cleanup() {\n"
            "        colgramCancelStallWatchdog(); // colgram-cg83-watchdog-cleanup"
        ],
        "    private void cleanup() {\n"
        "        colgramCancelStallWatchdog(); // colgram-cg83-watchdog-cleanup\n"
        "        // COLGRAM_CG84_UNLOCK_ACTIVE_TEMP = 1\n"
        "        try {\n"
        "            if (cacheFileTemp != null) AutoDeleteMediaTask.unlockFile(cacheFileTemp);\n"
        "            if (cacheFilePreload != null) AutoDeleteMediaTask.unlockFile(cacheFilePreload);\n"
        "        } catch (Throwable ignored) {}",
        "FileLoadOperation unlock temp/preload files in cleanup (CG84)",
        marker="COLGRAM_CG84_UNLOCK_ACTIVE_TEMP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 11. AnimatedFileDrawable.java — live mDecoder fallback while pcache2 generates
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "ui", "Components", "AnimatedFileDrawable.java"),
        [
            "                if (bitmapsCache.needGenCache()) {\n"
            "                    AndroidUtilities.runOnUIThread(uiRunnableGenerateCache);\n"
            "                }\n"
            "                if (result == -1) {\n"
            "                    AndroidUtilities.runOnUIThread(uiRunnableNoFrame);\n"
            "                } else {\n"
            "                    AndroidUtilities.runOnUIThread(uiRunnable);\n"
            "                }\n"
            "                return;"
        ],
        "                if (bitmapsCache.needGenCache()) {\n"
        "                    AndroidUtilities.runOnUIThread(uiRunnableGenerateCache);\n"
        "                }\n"
        "                // COLGRAM_CG84_AFD_LIVE_FALLBACK = 1\n"
        "                if (result != -1) {\n"
        "                    AndroidUtilities.runOnUIThread(uiRunnable);\n"
        "                    return;\n"
        "                }\n"
        "                if (mDecoder == null) {\n"
        "                    AndroidUtilities.runOnUIThread(uiRunnableNoFrame);\n"
        "                    return;\n"
        "                }",
        "AnimatedFileDrawable decode live mDecoder frame while pcache2 builds (CG84)",
        marker="COLGRAM_CG84_AFD_LIVE_FALLBACK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 12. BitmapsCache.java — open existing .pcache2 headers on ALL performance classes
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "messenger", "utils", "BitmapsCache.java"),
        ["        if (SharedConfig.getDevicePerformanceClass() >= SharedConfig.PERFORMANCE_CLASS_HIGH) {"],
        "        // COLGRAM_CG84_BITMAPSCACHE_ALL_PERF = 1\n"
        "        if (true || SharedConfig.getDevicePerformanceClass() >= SharedConfig.PERFORMANCE_CLASS_HIGH) {",
        "BitmapsCache check existing .pcache2 headers on all perf classes (CG84)",
        marker="COLGRAM_CG84_BITMAPSCACHE_ALL_PERF = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 13. RLottieDrawable.java — scale limitFps pool + DEFAULT+2 + StringReader for gzipped .tgs JSON
    rl_path = _tg(repo_path, "org", "telegram", "ui", "Components", "RLottieDrawable.java")
    changed |= _patch_once(
        rl_path,
        [
            "    private static final Executor loadFrameRunnableQueue = colgramCreateLottiePool(4, r -> new Thread(() -> {\n"
            "        try {\n"
            "            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);\n"
            "        } catch (Throwable ignored) {}\n"
            "        r.run();\n"
            "    }, \"Lottie-\" + threadId.getAndIncrement()));\n"
            "    private static final Executor loadFrameRunnableQueueLimitFps = colgramCreateLottiePool(2, r -> new Thread(() -> {\n"
            "        try {\n"
            "            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);\n"
            "        } catch (Throwable ignored) {}\n"
            "        r.run();\n"
            "    }, \"LottieLow-\" + threadId2.getAndIncrement()));"
        ],
        "    // COLGRAM_CG84_RLOTTIE_POOLS_FAST = 1\n"
        "    private static final Executor loadFrameRunnableQueue = colgramCreateLottiePool(4, r -> new Thread(() -> {\n"
        "        try {\n"
        "            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2);\n"
        "        } catch (Throwable ignored) {}\n"
        "        r.run();\n"
        "    }, \"Lottie-\" + threadId.getAndIncrement()));\n"
        "    private static final Executor loadFrameRunnableQueueLimitFps = colgramCreateLottiePool(\n"
        "            Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2)), r -> new Thread(() -> {\n"
        "        try {\n"
        "            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2);\n"
        "        } catch (Throwable ignored) {}\n"
        "        r.run();\n"
        "    }, \"LottieLow-\" + threadId2.getAndIncrement()));",
        "RLottieDrawable scale limitFps pool & lift off BACKGROUND priority (CG84)",
        marker="COLGRAM_CG84_RLOTTIE_POOLS_FAST = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        rl_path,
        ["            try (JsonReader reader = new JsonReader(new FileReader(file.getAbsoluteFile()))) {"],
        "            // COLGRAM_CG84_RLOTTIE_META_STRINGREADER = 1\n"
        "            try (JsonReader reader = new JsonReader(json != null ? new java.io.StringReader(json) : new FileReader(file.getAbsoluteFile()))) {",
        "RLottieDrawable parseLottieMetadata use StringReader when json != null (CG84)",
        marker="COLGRAM_CG84_RLOTTIE_META_STRINGREADER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 14. DispatchQueuePriority.java — lift off THREAD_PRIORITY_BACKGROUND
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "DispatchQueuePriority.java"),
        ["                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);"],
        "                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2); // COLGRAM_CG84_DQP_PRIO = 1",
        "DispatchQueuePriority lift off THREAD_PRIORITY_BACKGROUND (CG84)",
        marker="COLGRAM_CG84_DQP_PRIO = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 15. StickersAlert.java & EmojiView.java — eager transport warm on pack/panel open
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "ui", "Components", "StickersAlert.java"),
        [
            "    @Override\n"
            "    public void show() {\n"
            "        super.show();\n"
            "        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.stopAllHeavyOperations, 4);"
        ],
        "    @Override\n"
        "    public void show() {\n"
        "        super.show();\n"
        "        // COLGRAM_CG84_STICKERS_ALERT_PREWARM = 1\n"
        "        try {\n"
        "            org.colgram.core.net.MasqueH2Engine.warmBulkCarrierIfForeground();\n"
        "            org.colgram.core.ColgramTelegramWsBridge.prewarmMediaDcForStickerPack(\n"
        "                    ConnectionsManager.getInstance(currentAccount).getCurrentDatacenterId());\n"
        "        } catch (Throwable ignored) {}\n"
        "        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.stopAllHeavyOperations, 4);",
        "StickersAlert warm bulk carrier & media DC on show() (CG84)",
        marker="COLGRAM_CG84_STICKERS_ALERT_PREWARM = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "ui", "Components", "EmojiView.java"),
        [
            "    public void onOpen(boolean forceEmoji, boolean groupEmojiHintWasVisible) {\n"
            "        if (currentPage != 0 && stickersBanned) {"
        ],
        "    public void onOpen(boolean forceEmoji, boolean groupEmojiHintWasVisible) {\n"
        "        // COLGRAM_CG84_EMOJIVIEW_PREWARM = 1\n"
        "        try {\n"
        "            org.colgram.core.net.MasqueH2Engine.warmBulkCarrierIfForeground();\n"
        "            org.colgram.core.ColgramTelegramWsBridge.prewarmMediaDcForStickerPack(\n"
        "                    ConnectionsManager.getInstance(currentAccount).getCurrentDatacenterId());\n"
        "        } catch (Throwable ignored) {}\n"
        "        if (currentPage != 0 && stickersBanned) {",
        "EmojiView warm bulk carrier & media DC on open (CG84)",
        marker="COLGRAM_CG84_EMOJIVIEW_PREWARM = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 16. TranslateAlert2.java:424 & TranslateController.java:114
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "ui", "Components", "TranslateAlert2.java"),
        [
            "        // COLGRAM_CG84_TRANSLATE_ALT_FALLBACK = 1\n"
            "        if (!UserConfig.getInstance(currentAccount).isPremium() && org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n"
            "            translateAlt();\n"
            "            return;\n"
            "        }\n"
            "        req.to_lang = normalizeLanguage(lang);\n"
            "        reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {\n"
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                reqId = null;\n"
            "                if (err != null && (\"TRANSLATIONS_DISABLED_ALT\".equalsIgnoreCase(err.text) || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled())) {",
            "        req.to_lang = normalizeLanguage(lang);\n"
            "        reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {\n"
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                reqId = null;\n"
            "                if (err != null && \"TRANSLATIONS_DISABLED_ALT\".equalsIgnoreCase(err.text)) {"
        ],
        "        // COLGRAM_CG84_TRANSLATE_ALT_FALLBACK = 1\n"
        "        // COLGRAM_CG84_TRANSLATE_ALT_FALLBACK_V2 = 1\n"
        "        if (!org.telegram.messenger.UserConfig.getInstance(currentAccount).isPremium() && org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n"
        "            translateAlt();\n"
        "            return;\n"
        "        }\n"
        "        req.to_lang = normalizeLanguage(lang);\n"
        "        reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {\n"
        "            AndroidUtilities.runOnUIThread(() -> {\n"
        "                reqId = null;\n"
        "                if (err != null && (\"TRANSLATIONS_DISABLED_ALT\".equalsIgnoreCase(err.text) || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled())) {",
        "TranslateAlert2 short-circuit & fallback TL_messages_translateText to translateAlt (CG84)",
        marker="COLGRAM_CG84_TRANSLATE_ALT_FALLBACK_V2 = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "messenger", "TranslateController.java"),
        [
            "    public boolean isChatTranslateEnabled() {\n"
            "        if (!getMessagesController().isTranslationsAutoEnabled()) {\n"
            "            return false;\n"
            "        }"
        ],
        "    public boolean isChatTranslateEnabled() {\n"
        "        // COLGRAM_CG84_TRANSLATE_CTRL_LOCAL = 1\n"
        "        if (!getMessagesController().isTranslationsAutoEnabled() && !org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n"
        "            return false;\n"
        "        }",
        "TranslateController allow local translator when server disables auto-translate (CG84)",
        marker="COLGRAM_CG84_TRANSLATE_CTRL_LOCAL = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 17. TranscribeButton.java — prioritize Colgram local STT before 13.4.6 DictationAsr/isSecret
    tb_path = _tg(repo_path, "org", "telegram", "ui", "Components", "TranscribeButton.java")
    changed |= _patch_once(
        tb_path,
        [
            "            } else if (useLocal(messageObject)) {\n"
            "                // [DICTATION] the model isn't here and won't download by itself (auto-download off for this network):\n"
            "                // nothing would transcribe — the speech settings instead, where it's downloaded by hand\n"
            "                final org.telegram.ui.Dictation.DictationAsr.Route route = org.telegram.ui.Dictation.DictationAsr.route(\n"
            "                    org.telegram.ui.Dictation.DictationLanguages.collectForFile(messageObject.getDialogId()));\n"
            "                if (route == null || org.telegram.ui.Dictation.DictationAsr.needsManualDownload(route.model)) {\n"
            "                    localNeedsModel(messageObject, route != null ? route.first() : null);\n"
            "                } else {\n"
            "                    transcribeLocally(messageObject, delegate);\n"
            "                }\n"
            "            } else if (isSecret(messageObject)) {\n"
            "                localFailed(messageObject); // nothing to ask the server about: it has no such message\n"
            "            } else if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled() && org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeLocalFirst()) {\n"
            "                // colgram-local-stt-v1\n"
            "                colgramRunLocalStt(messageObject);"
        ],
        "            } else if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled() && org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeLocalFirst()) {\n"
        "                // colgram-local-stt-v1 COLGRAM_CG84_LOCAL_STT_FIRST = 1\n"
        "                colgramRunLocalStt(messageObject);\n"
        "            } else if (useLocal(messageObject)) {\n"
        "                final org.telegram.ui.Dictation.DictationAsr.Route route = org.telegram.ui.Dictation.DictationAsr.route(\n"
        "                    org.telegram.ui.Dictation.DictationLanguages.collectForFile(messageObject.getDialogId()));\n"
        "                if (route == null || org.telegram.ui.Dictation.DictationAsr.needsManualDownload(route.model)) {\n"
        "                    if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()) {\n"
        "                        colgramRunLocalStt(messageObject);\n"
        "                    } else {\n"
        "                        localNeedsModel(messageObject, route != null ? route.first() : null);\n"
        "                    }\n"
        "                } else {\n"
        "                    transcribeLocally(messageObject, delegate);\n"
        "                }\n"
        "            } else if (isSecret(messageObject)) {\n"
        "                if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()) {\n"
        "                    colgramRunLocalStt(messageObject);\n"
        "                } else {\n"
        "                    localFailed(messageObject);\n"
        "                }",
        "TranscribeButton prioritize Colgram local STT before DictationAsr/isSecret (CG84)",
        marker="COLGRAM_CG84_LOCAL_STT_FIRST = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 18. ChatActivity.java (4386, 14078, 21721) & SendMessagesHelper.java (1922) noforwards bypasses
    ca_path = _tg(repo_path, "org", "telegram", "ui", "ChatActivity.java")
    changed |= _patch_once(
        ca_path,
        [
            "            return chatActivity == null || !(\n"
            "                !DialogObject.isEncryptedDialog(chatActivity.getDialogId()) && chatActivity.isPeerNoForwards() ||"
        ],
        "            // COLGRAM_CG84_NOFW_CAN_COPY = 1\n"
        "            if (org.colgram.core.ColgramHookHandler.shouldBypassNoForwards()) {\n"
        "                return true;\n"
        "            }\n"
        "            return chatActivity == null || !(\n"
        "                !DialogObject.isEncryptedDialog(chatActivity.getDialogId()) && chatActivity.isPeerNoForwards() ||",
        "ChatActivity TextSelectionHelper.canCopy bypass noforwards (CG84)",
        marker="COLGRAM_CG84_NOFW_CAN_COPY = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        ca_path,
        [
            "    private boolean canSaveSelectedMessage(MessageObject messageObject) {\n"
            "        return !isPeerNoForwards() && !(messageObject.messageOwner != null && messageObject.messageOwner.noforwards) && !messageObject.isRoundOnce() && !messageObject.isVoiceOnce();\n"
            "    }"
        ],
        "    private boolean canSaveSelectedMessage(MessageObject messageObject) {\n"
        "        // COLGRAM_CG84_NOFW_CAN_SAVE = 1\n"
        "        boolean colgramBypassNofw = org.colgram.core.ColgramHookHandler.shouldBypassNoForwards();\n"
        "        boolean colgramUnlockOnce = org.colgram.core.ColgramHookHandler.shouldUnlockOneTimeMedia();\n"
        "        return (colgramBypassNofw || (!isPeerNoForwards() && !(messageObject.messageOwner != null && messageObject.messageOwner.noforwards)))\n"
        "                && (colgramUnlockOnce || (!messageObject.isRoundOnce() && !messageObject.isVoiceOnce()));\n"
        "    }",
        "ChatActivity canSaveSelectedMessage bypass noforwards (CG84)",
        marker="COLGRAM_CG84_NOFW_CAN_SAVE = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        ca_path,
        [
            "                    if ((messageObject.type == MessageObject.TYPE_TEXT || messageObject.isAnimatedEmoji() || messageObject.caption != null) && (org.colgram.core.ColgramHookHandler.shouldUnlockOneTimeMedia() && !messageObject.hasExtendedMediaPreview() || !(messageObject.messageOwner != null && messageObject.messageOwner.noforwards))) {"
        ],
        "                    // COLGRAM_CG84_NOFW_SELECT_COPY = 1\n"
        "                    if ((messageObject.type == MessageObject.TYPE_TEXT || messageObject.isAnimatedEmoji() || messageObject.caption != null) && (org.colgram.core.ColgramHookHandler.shouldBypassNoForwards() || org.colgram.core.ColgramHookHandler.shouldUnlockOneTimeMedia() && !messageObject.hasExtendedMediaPreview() || !(messageObject.messageOwner != null && messageObject.messageOwner.noforwards))) {",
        "ChatActivity addToSelectedMessages copy bypass noforwards (CG84)",
        marker="COLGRAM_CG84_NOFW_SELECT_COPY = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "messenger", "SendMessagesHelper.java"),
        [
            "    private boolean colgramNeedsLocalForwardCopy(MessageObject msgObj) {\n"
            "        if (msgObj == null || msgObj.messageOwner == null || msgObj.hasExtendedMediaPreview()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (!org.colgram.core.ColgramHookHandler.shouldUnlockOneTimeMedia()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (msgObj.messageOwner instanceof TLRPC.TL_message_secret) {\n"
            "            return true;\n"
            "        }\n"
            "        if (msgObj.needDrawBluredPreview() || msgObj.isVoiceOnce() || msgObj.isRoundOnce()) {\n"
            "            return true;\n"
            "        }\n"
            "        return msgObj.messageOwner.noforwards || getMessagesController().isPeerNoForwards(msgObj.getDialogId());\n"
            "    }"
        ],
        "    private boolean colgramNeedsLocalForwardCopy(MessageObject msgObj) {\n"
        "        // COLGRAM_CG84_NOFW_LOCAL_FWD_COPY = 1\n"
        "        if (msgObj == null || msgObj.messageOwner == null || msgObj.hasExtendedMediaPreview()) {\n"
        "            return false;\n"
        "        }\n"
        "        boolean unlockOnce = org.colgram.core.ColgramHookHandler.shouldUnlockOneTimeMedia();\n"
        "        boolean bypassNofw = org.colgram.core.ColgramHookHandler.shouldBypassNoForwards();\n"
        "        if (!unlockOnce && !bypassNofw) {\n"
        "            return false;\n"
        "        }\n"
        "        if (unlockOnce && (msgObj.messageOwner instanceof TLRPC.TL_message_secret\n"
        "                || msgObj.needDrawBluredPreview() || msgObj.isVoiceOnce() || msgObj.isRoundOnce())) {\n"
        "            return true;\n"
        "        }\n"
        "        return (unlockOnce || bypassNofw) && (msgObj.messageOwner.noforwards || getMessagesController().isPeerNoForwards(msgObj.getDialogId()));\n"
        "    }",
        "SendMessagesHelper colgramNeedsLocalForwardCopy support plain noforwards (CG84)",
        marker="COLGRAM_CG84_NOFW_LOCAL_FWD_COPY = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 19. AppGlobalConfig.java — enforce range(10000, Integer.MAX_VALUE) so server sync never shrinks pin limits
    ag_path = _tg(repo_path, "org", "telegram", "messenger", "AppGlobalConfig.java")
    for name_var, key_name, storage_key in (
        ("maxPinnedDialogsCountDefault", "pinned_dialogs_count_max_default", "maxPinnedDialogsCountDefault"),
        ("maxPinnedDialogsCountPremium", "pinned_dialogs_count_max_premium", "maxPinnedDialogsCountPremium"),
        ("dialogFiltersPinnedLimitDefault", "dialog_filters_pinned_limit_default", "dialogFiltersPinnedLimitDefault"),
        ("dialogFiltersPinnedLimitPremium", "dialog_filters_pinned_limit_premium", "dialogFiltersPinnedLimitPremium"),
    ):
        changed |= _patch_once(
            ag_path,
            [
                f'    public final ConfigInt {name_var} = ConfigInt.builder().name("{key_name}").storageKey("{storage_key}").defaultValue(10000).build(registry);'
            ],
            f'    public final ConfigInt {name_var} = ConfigInt.builder().name("{key_name}").storageKey("{storage_key}").defaultValue(10000).range(10000, Integer.MAX_VALUE).build(registry); // COLGRAM_CG84_PIN_RANGE_{name_var} = 1',
            f"AppGlobalConfig clamp {name_var} >= 10000 (CG84)",
            marker=f"COLGRAM_CG84_PIN_RANGE_{name_var} = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 20. MessagesController.java — remove UI-thread getChatSync calls in loadMessagesInternal
    mc_path = _tg(repo_path, "org", "telegram", "messenger", "MessagesController.java")
    changed |= _patch_once(
        mc_path,
        [
            "                    if (inputPeer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) inputPeer).access_hash == 0 && dialogId < 0) {\n"
            "                        TLRPC.Chat colgramDbPeerCh = getMessagesStorage().getChatSync(-dialogId);"
        ],
        "                    // COLGRAM_CG84_NO_UI_GETCHATSYNC_1 = 1\n"
        "                    if (inputPeer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) inputPeer).access_hash == 0 && dialogId < 0\n"
        "                            && Thread.currentThread() != android.os.Looper.getMainLooper().getThread()) {\n"
        "                        TLRPC.Chat colgramDbPeerCh = getMessagesStorage().getChatSync(-dialogId);",
        "MessagesController avoid UI-thread getChatSync in parallel peerDialogs (CG84)",
        marker="COLGRAM_CG84_NO_UI_GETCHATSYNC_1 = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        mc_path,
        [
            "                if (req.peer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) req.peer).access_hash == 0 && dialogId < 0) {\n"
            "                    TLRPC.Chat colgramDbHistCh = getMessagesStorage().getChatSync(-dialogId);"
        ],
        "                // COLGRAM_CG84_NO_UI_GETCHATSYNC_2 = 1\n"
        "                if (req.peer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) req.peer).access_hash == 0 && dialogId < 0\n"
        "                        && Thread.currentThread() != android.os.Looper.getMainLooper().getThread()) {\n"
        "                    TLRPC.Chat colgramDbHistCh = getMessagesStorage().getChatSync(-dialogId);",
        "MessagesController avoid UI-thread getChatSync in getHistory (CG84)",
        marker="COLGRAM_CG84_NO_UI_GETCHATSYNC_2 = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        mc_path,
        [
            "                TLObject mReq;\n"
            "                if (mwm > 0) {\n"
            "                    TLRPC.TL_messages_readMentions rmReq = new TLRPC.TL_messages_readMentions();\n"
            "                    rmReq.peer = mPeer;\n"
            "                    mReq = rmReq;\n"
            "                } else {\n"
            "                    java.util.List<Integer> mids = org.colgram.core.ColgramLocalReadStore.getLocallyReadMentionIds(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                    if (mids.isEmpty()) {\n"
            "                        colgramFlushingMentions.remove(mdid);\n"
            "                        continue;\n"
            "                    }\n"
            "                    if (mPeer instanceof TLRPC.TL_inputPeerChannel) {\n"
            "                        TLRPC.TL_channels_readMessageContents chReq = new TLRPC.TL_channels_readMessageContents();\n"
            "                        chReq.channel = getInputChannel(-mdid);\n"
            "                        if (chReq.channel == null) {\n"
            "                            colgramFlushingMentions.remove(mdid);\n"
            "                            continue;\n"
            "                        }\n"
            "                        chReq.id.addAll(mids);\n"
            "                        mReq = chReq;\n"
            "                    } else {\n"
            "                        TLRPC.TL_messages_readMessageContents msgReq = new TLRPC.TL_messages_readMessageContents();\n"
            "                        msgReq.id.addAll(mids);\n"
            "                        mReq = msgReq;\n"
            "                    }\n"
            "                }\n"
            "                getConnectionsManager().sendRequest(mReq, (mResp, mErr) -> {\n"
            "                    colgramFlushingMentions.remove(mdid);\n"
            "                    if (mErr == null) {\n"
            "                        colgramMentionFlushFailStreak.remove(mdid);\n"
            "                        colgramMentionFlushRetryAfterMs.remove(mdid);\n"
            "                        if (mResp instanceof TLRPC.TL_messages_affectedHistory && ((TLRPC.TL_messages_affectedHistory) mResp).pts > 0) {\n"
            "                            final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) mResp;\n"
            "                            Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
            "                        } else if (mResp instanceof TLRPC.TL_messages_affectedMessages && ((TLRPC.TL_messages_affectedMessages) mResp).pts > 0) {\n"
            "                            final TLRPC.TL_messages_affectedMessages am = (TLRPC.TL_messages_affectedMessages) mResp;\n"
            "                            Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, am.pts, -1, am.pts_count));\n"
            "                        }\n"
            "                        org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                    } else {\n"
            "                        String mErrText = mErr.text != null ? mErr.text.toUpperCase(java.util.Locale.US) : \"\";\n"
            "                        boolean mPermErr = (mErr.code == 400 || mErr.code == 403)\n"
            "                                && (mErrText.contains(\"CHANNEL_PRIVATE\")\n"
            "                                        || mErrText.contains(\"PEER_ID_INVALID\")\n"
            "                                        || mErrText.contains(\"MSG_ID_INVALID\")\n"
            "                                        || mErrText.contains(\"USER_DEACTIVATED\")\n"
            "                                        || mErrText.contains(\"CHANNEL_INVALID\")\n"
            "                                        || mErrText.contains(\"CHAT_ID_INVALID\")\n"
            "                                        || mErrText.contains(\"USER_ID_INVALID\")\n"
            "                                        || mErrText.contains(\"CHANNEL_PUBLIC_GROUP_NA\"));\n"
            "                        if (mPermErr) {\n"
            "                            colgramMentionFlushFailStreak.remove(mdid);\n"
            "                            colgramMentionFlushRetryAfterMs.remove(mdid);\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);"
        ],
        "                TLObject mReq;\n"
        "                final java.util.ArrayList<Integer> mChunk;\n"
        "                if (mwm > 0) {\n"
        "                    mChunk = null;\n"
        "                    TLRPC.TL_messages_readMentions rmReq = new TLRPC.TL_messages_readMentions();\n"
        "                    rmReq.peer = mPeer;\n"
        "                    mReq = rmReq;\n"
        "                } else {\n"
        "                    java.util.List<Integer> mids = org.colgram.core.ColgramLocalReadStore.getLocallyReadMentionIds(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
        "                    if (mids.isEmpty()) {\n"
        "                        colgramFlushingMentions.remove(mdid);\n"
        "                        continue;\n"
        "                    }\n"
        "                    // COLGRAM_CG84_MENTION_FLUSH_CHUNK_100 = 1\n"
        "                    int mChunkEnd = Math.min(mids.size(), 100);\n"
        "                    mChunk = new java.util.ArrayList<>(mids.subList(0, mChunkEnd));\n"
        "                    if (mPeer instanceof TLRPC.TL_inputPeerChannel) {\n"
        "                        TLRPC.TL_channels_readMessageContents chReq = new TLRPC.TL_channels_readMessageContents();\n"
        "                        chReq.channel = getInputChannel(-mdid);\n"
        "                        if (chReq.channel == null) {\n"
        "                            colgramFlushingMentions.remove(mdid);\n"
        "                            continue;\n"
        "                        }\n"
        "                        chReq.id.addAll(mChunk);\n"
        "                        mReq = chReq;\n"
        "                    } else {\n"
        "                        TLRPC.TL_messages_readMessageContents msgReq = new TLRPC.TL_messages_readMessageContents();\n"
        "                        msgReq.id.addAll(mChunk);\n"
        "                        mReq = msgReq;\n"
        "                    }\n"
        "                }\n"
        "                getConnectionsManager().sendRequest(mReq, (mResp, mErr) -> {\n"
        "                    colgramFlushingMentions.remove(mdid);\n"
        "                    if (mErr == null) {\n"
        "                        colgramMentionFlushFailStreak.remove(mdid);\n"
        "                        colgramMentionFlushRetryAfterMs.remove(mdid);\n"
        "                        if (mResp instanceof TLRPC.TL_messages_affectedHistory && ((TLRPC.TL_messages_affectedHistory) mResp).pts > 0) {\n"
        "                            final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) mResp;\n"
        "                            Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
        "                        } else if (mResp instanceof TLRPC.TL_messages_affectedMessages && ((TLRPC.TL_messages_affectedMessages) mResp).pts > 0) {\n"
        "                            final TLRPC.TL_messages_affectedMessages am = (TLRPC.TL_messages_affectedMessages) mResp;\n"
        "                            Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, am.pts, -1, am.pts_count));\n"
        "                        }\n"
        "                        if (mChunk != null) {\n"
        "                            org.colgram.core.ColgramLocalReadStore.removeLocalMentionReadIds(ApplicationLoader.applicationContext, currentAccount, mdid, mChunk);\n"
        "                        } else {\n"
        "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
        "                        }\n"
        "                    } else {\n"
        "                        String mErrText = mErr.text != null ? mErr.text.toUpperCase(java.util.Locale.US) : \"\";\n"
        "                        boolean mMsgInvalid = (mErr.code == 400 || mErr.code == 403) && mErrText.contains(\"MSG_ID_INVALID\");\n"
        "                        boolean mPermErr = (mErr.code == 400 || mErr.code == 403)\n"
        "                                && (mErrText.contains(\"CHANNEL_PRIVATE\")\n"
        "                                        || mErrText.contains(\"PEER_ID_INVALID\")\n"
        "                                        || mErrText.contains(\"USER_DEACTIVATED\")\n"
        "                                        || mErrText.contains(\"CHANNEL_INVALID\")\n"
        "                                        || mErrText.contains(\"CHAT_ID_INVALID\")\n"
        "                                        || mErrText.contains(\"USER_ID_INVALID\")\n"
        "                                        || mErrText.contains(\"CHANNEL_PUBLIC_GROUP_NA\"));\n"
        "                        if (mMsgInvalid && mChunk != null) {\n"
        "                            colgramMentionFlushFailStreak.remove(mdid);\n"
        "                            colgramMentionFlushRetryAfterMs.remove(mdid);\n"
        "                            org.colgram.core.ColgramLocalReadStore.removeLocalMentionReadIds(ApplicationLoader.applicationContext, currentAccount, mdid, mChunk);\n"
        "                        } else if (mPermErr) {\n"
        "                            colgramMentionFlushFailStreak.remove(mdid);\n"
        "                            colgramMentionFlushRetryAfterMs.remove(mdid);\n"
        "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);",
        "MessagesController chunk mention flush <= 100 IDs & prune cleared IDs (CG84)",
        marker="COLGRAM_CG84_MENTION_FLUSH_CHUNK_100 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 21. DownloadController.java — classify custom emojis as MEDIA_STICKER
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "messenger", "DownloadController.java"),
        [
            "                } else if (MessageObject.isAnimatedStickerDocument(document, true)\n"
            "                        || MessageObject.isVideoStickerDocument(document)\n"
            "                        || MessageObject.isStickerDocument(document)) {"
        ],
        "                } else if (MessageObject.isAnimatedStickerDocument(document, true)\n"
        "                        || MessageObject.isVideoStickerDocument(document)\n"
        "                        || MessageObject.isStickerDocument(document)\n"
        "                        || MessageObject.isAnimatedEmoji(document)) { // COLGRAM_CG84_CUSTOM_EMOJI_STICKER_KIND = 1",
        "DownloadController classify custom emojis as MEDIA_STICKER (CG84)",
        marker="COLGRAM_CG84_CUSTOM_EMOJI_STICKER_KIND = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 22. DialogsActivity.java (communityId==0 + Liquid Glass IDLE blur) & ChatActivity.java (Liquid Glass IDLE blur)
    da_path = _tg(repo_path, "org", "telegram", "ui", "DialogsActivity.java")
    changed |= _patch_once(
        da_path,
        ["        if (folderId == 0 && initialDialogsType == DIALOGS_TYPE_DEFAULT && !onlySelect && actionBar != null && !searching) {"],
        "        // COLGRAM_CG84_COMMUNITY_TITLE_GUARD = 1\n"
        "        if (folderId == 0 && communityId == 0 && initialDialogsType == DIALOGS_TYPE_DEFAULT && !onlySelect && actionBar != null && !searching) {",
        "DialogsActivity guard header title overwrite on Community screens (CG84)",
        marker="COLGRAM_CG84_COMMUNITY_TITLE_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        da_path,
        ["                        colgramLastBlur3InvalidateMs = 0L; // COLGRAM_CG81_DIALOGS_BLUR_IDLE_RESET = 1"],
        "                        colgramLastBlur3InvalidateMs = 0L; // COLGRAM_CG81_DIALOGS_BLUR_IDLE_RESET = 1\n"
        "                        // COLGRAM_CG84_DIALOGS_BLUR_IDLE_CAPTURE = 1\n"
        "                        if (glassEngine != null) glassEngine.invalidate();",
        "DialogsActivity invalidate glassEngine on SCROLL_STATE_IDLE (CG84)",
        marker="COLGRAM_CG84_DIALOGS_BLUR_IDLE_CAPTURE = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        da_path,
        [
            "            if (org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "                return;\n"
            "            }"
        ],
        "            // COLGRAM_CG84_DIALOGS_BLUR_ALLOW_IDLE_SNAP = 1\n"
        "            if (colgramLastBlur3InvalidateMs != 0L && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
        "                return;\n"
        "            }",
        "DialogsActivity allow idle blur snapshot even in ECO_ULTRA (CG84)",
        marker="COLGRAM_CG84_DIALOGS_BLUR_ALLOW_IDLE_SNAP = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        ca_path,
        [
            "                    colgramLastChatBlurMs = 0L;\n"
            "                    scrollByTouch = false;"
        ],
        "                    colgramLastChatBlurMs = 0L;\n"
        "                    // COLGRAM_CG84_CHAT_BLUR_IDLE_CAPTURE = 1\n"
        "                    if (glassEngine != null) glassEngine.invalidate();\n"
        "                    scrollByTouch = false;",
        "ChatActivity invalidate glassEngine on SCROLL_STATE_IDLE (CG84)",
        marker="COLGRAM_CG84_CHAT_BLUR_IDLE_CAPTURE = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        ca_path,
        [
            "        if (!immediate && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
            "            return;\n"
            "        }"
        ],
        "        // COLGRAM_CG84_CHAT_BLUR_ALLOW_IDLE_SNAP = 1\n"
        "        if (!immediate && colgramLastChatBlurMs != 0L && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {\n"
        "            return;\n"
        "        }",
        "ChatActivity allow idle blur snapshot even in ECO_ULTRA (CG84)",
        marker="COLGRAM_CG84_CHAT_BLUR_ALLOW_IDLE_SNAP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 23. NotificationsController.java — pass real dialogId for DM/group edited Anti-Ping clear
    changed |= _patch_once(
        _tg(repo_path, "org", "telegram", "messenger", "NotificationsController.java"),
        [
            "                            if (sparseArray.size() == 0) {\n"
            "                                removeNotificationsForDialog(did);\n"
            "                            }"
        ],
        "                            if (sparseArray.size() == 0) {\n"
        "                                // COLGRAM_CG84_EDITED_REMOVE_REAL_DID = 1\n"
        "                                removeNotificationsForDialog(messageObject.getDialogId() != 0L ? messageObject.getDialogId() : did);\n"
        "                            }",
        "NotificationsController pass real dialogId when removing edited DM/group notification (CG84)",
        marker="COLGRAM_CG84_EDITED_REMOVE_REAL_DID = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 24. MainTabsActivity.java — projected positionChats() & openNewsSettings Colgram news support
    mta_path = _tg(repo_path, "org", "telegram", "ui", "MainTabsActivity.java")
    changed |= _patch_once(
        mta_path,
        ["                viewPager != null ? viewPager.getPositionVisibility(positionChats()) : 1);"],
        "                // COLGRAM_CG84_PROJECTED_CHATS_POS = 1\n"
        "                viewPager != null ? viewPager.getPositionVisibility(colgramBarController != null ? colgramBarController.toActivePosition(positionChats()) : positionChats()) : 1);",
        "MainTabsActivity project positionChats() in getEstBackgroundColor (CG84)",
        marker="COLGRAM_CG84_PROJECTED_CHATS_POS = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        mta_path,
        [
            "    private boolean openNewsSettings(View anchor) {\n"
            "        if (getContext() == null || getParentActivity() == null || !newsTabShown) return false;\n"
            "        anchor.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS, android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);\n"
            "        for (int a = 0, N = fragmentsArr.size(); a < N; a++) {\n"
            "            final BaseFragment fragment = fragmentsArr.valueAt(a).fragment;\n"
            "            if (fragment instanceof NewsActivity) {\n"
            "                ((NewsActivity) fragment).openNewsSettings();\n"
            "                return true;\n"
            "            }\n"
            "        }",
            "    private boolean openNewsSettings(View anchor) {\n"
            "        if (getContext() == null || getParentActivity() == null || !newsTabShown) return false;\n"
            "        for (int a = 0, N = fragmentsArr.size(); a < N; a++) {\n"
            "            final BaseFragment fragment = fragmentsArr.valueAt(a).fragment;\n"
            "            if (fragment instanceof NewsActivity) {\n"
            "                ((NewsActivity) fragment).openNewsSettings();\n"
            "                return true;\n"
            "            }\n"
            "        }"
        ],
        "    private boolean openNewsSettings(View anchor) {\n"
        "        // COLGRAM_CG84_NEWS_SETTINGS_LONGPRESS = 1\n"
        "        boolean colgramNewsShown = newsTabShown || ColgramBottomBarConfig.isNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_NEWS);\n"
        "        if (getContext() == null || getParentActivity() == null || !colgramNewsShown) return false;\n"
        "        anchor.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS, android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);\n"
        "        for (int a = 0, N = fragmentsArr.size(); a < N; a++) {\n"
        "            final BaseFragment fragment = fragmentsArr.valueAt(a).fragment;\n"
        "            if (fragment instanceof NewsActivity) {\n"
        "                ((NewsActivity) fragment).openNewsSettings();\n"
        "                return true;\n"
        "            }\n"
        "            if (fragment instanceof ColgramNewsFeedActivity) {\n"
        "                presentFragment(new NewsSettingsActivity(null));\n"
        "                return true;\n"
        "            }\n"
        "        }",
        "MainTabsActivity wire News long-press for ColgramNewsFeedActivity (CG84)",
        marker="COLGRAM_CG84_NEWS_SETTINGS_LONGPRESS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed

# -*- coding: utf-8 -*-
"""CG36 Polish B: Free Telegram Premium Stickers End-to-End Patcher.

Allows non-Premium Telegram accounts in Colgram to tap, preview, suggest, and send
Telegram Premium stickers (static WebP, video WEBM, and animated TGS) in real chats
(PMs, groups, channels, Saved Messages, and Secret Chats) without hitting Telegram's
paywall UI or MTProto `400 PREMIUM_ACCOUNT_REQUIRED` server error.

Stock Telegram behavior for accounts with active Telegram Premium (`isPremium() == true`)
remains 100% untouched (including full-screen premium overlay animations).

Patched targets (strictly 2-pass idempotent, EOL-preserving):
1. EmojiView.java:
   - Unlocks direct tap-to-send for Premium stickers when `ColgramFreePremiumStickers.isEnabled(getContext())`.
   - Populates `premiumStickers` recents when enabled.
2. ContentPreviewViewer.java (Telegram's sticker preview & action menu viewer):
   - Replaces `showUnlockPremiumView()` paywall with the real Send / Send Without Sound /
     Schedule / Add to Favorites action menu when `ColgramFreePremiumStickers.isEnabled(...)`.
3. StickersAlert.java:
   - Ensures `previewDelegate` is attached before `ContentPreviewViewer.showMenuFor(view)` so
     tapping any Premium sticker inside a pack sheet reliably shows Send actions.
4. StickerEmojiCell.java & StickerCell.java:
   - Displays the unlocked star badge instead of the lock padlock on Premium stickers
     when `ColgramFreePremiumStickers.isEnabled(getContext())`.
5. MentionsAdapter.java:
   - Stops filtering Premium stickers out of emoji-triggered sticker suggestions when enabled.
6. SendMessagesHelper.java:
   - Intercepts `sendSticker(...)` (and guards `sendMessage(SendMessageParams)`) when
     `ColgramFreePremiumStickers.shouldInterceptSend(...)` is true:
     - Resolves the cached sticker file (or triggers non-blocking `FileLoader.loadFile` with
       event-driven `NotificationCenter` one-shot completion + timeout cleanup on UI thread).
     - Sanitizes WebP / WEBM stickers by byte-copying to a bounded temp file in `MEDIA_DIR_CACHE`
       with fresh `TL_document` (`id = 0`, `access_hash = 0`, `TL_inputStickerSetEmpty()`),
       preserving `alt` emoji, dimensions, video duration, and preview thumbnail.
     - Rasterizes animated TGS (`.tgs` gzipped Lottie) on `Utilities.globalQueue` via
       `RLottieNative` (with multi-frame visibility probe to avoid blank fade-in frames and
       gzip/thumb fallbacks) into a crisp <= 512 KB 512x512 transparent WebP sticker upload.
     - Preserves `replyToMsg`, `replyToTopMsg`, `replyToStoryItem`, `replyQuote`, `notify`,
       `scheduleDate`, `scheduleRepeatPeriod`, `sendMessageChatArguments`, `payStars`,
       `monoForumPeer`, `suggestionParams`, `invertMedia`, and `effect_id`.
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
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_variants(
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
    raise RuntimeError(f"cg36_free_premium_stickers_patches: missing anchor for {label} in {path}")


def _patch_emoji_view(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "EmojiView.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # 1. Unlock direct tap-to-send for Premium stickers in EmojiView grid
    changed |= _patch_variants(
        path,
        [
            (
                "                StickerEmojiCell cell = (StickerEmojiCell) view;\n"
                "                if (cell.getSticker() != null && MessageObject.isPremiumSticker(cell.getSticker()) && !AccountInstance.getInstance(currentAccount).getUserConfig().isPremium()) {\n"
                "                    ContentPreviewViewer.getInstance().showMenuFor(cell);\n"
                "                    return;\n"
                "                }"
            ),
        ],
        (
            "                StickerEmojiCell cell = (StickerEmojiCell) view;\n"
            "                // COLGRAM_CG36_FREE_PREM_STICKER_TAP = 1\n"
            "                if (cell.getSticker() != null && MessageObject.isPremiumSticker(cell.getSticker())\n"
            "                        && !AccountInstance.getInstance(currentAccount).getUserConfig().isPremium()\n"
            "                        && !org.colgram.core.ColgramFreePremiumStickers.isEnabled(getContext())) {\n"
            "                    ContentPreviewViewer.getInstance().showMenuFor(cell);\n"
            "                    return;\n"
            "                }"
        ),
        "EmojiView.java unlock direct tap-to-send on Premium stickers (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_STICKER_TAP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Populate premiumStickers recents when free Premium stickers are enabled
    changed |= _patch_variants(
        path,
        [
            (
                "            if (UserConfig.getInstance(currentAccount).isPremium()) {\n"
                "                premiumStickers = MediaDataController.getInstance(currentAccount).getRecentStickers(MediaDataController.TYPE_PREMIUM_STICKERS);\n"
                "            } else {\n"
                "                premiumStickers = new ArrayList<>();\n"
                "            }"
            ),
        ],
        (
            "            // COLGRAM_CG36_FREE_PREM_STICKER_RECENTS = 1\n"
            "            if (UserConfig.getInstance(currentAccount).isPremium()\n"
            "                    || org.colgram.core.ColgramFreePremiumStickers.isEnabled(getContext())) {\n"
            "                premiumStickers = MediaDataController.getInstance(currentAccount).getRecentStickers(MediaDataController.TYPE_PREMIUM_STICKERS);\n"
            "            } else {\n"
            "                premiumStickers = new ArrayList<>();\n"
            "            }"
        ),
        "EmojiView.java populate premiumStickers recents when free Premium stickers enabled (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_STICKER_RECENTS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_content_preview_viewer(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ContentPreviewViewer.java",
    )
    if not os.path.isfile(path):
        return False

    return _patch_variants(
        path,
        [
            (
                "            } else if (currentContentType == CONTENT_TYPE_STICKER) {\n"
                "                if (MessageObject.isPremiumSticker(currentDocument) && !AccountInstance.getInstance(currentAccount).getUserConfig().isPremium()) {\n"
                "                    showUnlockPremiumView();"
            ),
        ],
        (
            "            } else if (currentContentType == CONTENT_TYPE_STICKER) {\n"
            "                // COLGRAM_CG36_FREE_PREM_PREVIEW_UNLOCK = 1\n"
            "                if (MessageObject.isPremiumSticker(currentDocument)\n"
            "                        && !AccountInstance.getInstance(currentAccount).getUserConfig().isPremium()\n"
            "                        && !org.colgram.core.ColgramFreePremiumStickers.isEnabled(containerView != null ? containerView.getContext() : parentActivity)) {\n"
            "                    showUnlockPremiumView();"
        ),
        "ContentPreviewViewer.java unlock Premium sticker send/schedule/favorite menu (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_PREVIEW_UNLOCK = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_stickers_alert(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "StickersAlert.java",
    )
    if not os.path.isfile(path):
        return False

    return _patch_variants(
        path,
        [
            (
                "                if ((stickerSet == null || stickerSet.set == null || !stickerSet.set.emojis) && !ContentPreviewViewer.getInstance().showMenuFor(view)) {"
            ),
        ],
        (
            "                // COLGRAM_CG36_FREE_PREM_STICKERS_ALERT_DELEGATE = 1\n"
            "                if (stickerSet == null || stickerSet.set == null || !stickerSet.set.emojis) {\n"
            "                    ContentPreviewViewer.getInstance().setDelegate(previewDelegate);\n"
            "                }\n"
            "                if ((stickerSet == null || stickerSet.set == null || !stickerSet.set.emojis) && !ContentPreviewViewer.getInstance().showMenuFor(view)) {"
        ),
        "StickersAlert.java bind previewDelegate before showMenuFor so Premium stickers send cleanly (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_STICKERS_ALERT_DELEGATE = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_sticker_cells(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False
    emoji_cell_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Cells", "StickerEmojiCell.java",
    )
    if os.path.isfile(emoji_cell_path):
        changed |= _patch_variants(
            emoji_cell_path,
            [
                (
                    "        FrameLayout.LayoutParams layoutParams = (LayoutParams) premiumIconView.getLayoutParams();\n"
                    "        if (!UserConfig.getInstance(currentAccount).isPremium()) {\n"
                    "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(24);\n"
                    "            layoutParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;\n"
                    "            layoutParams.rightMargin = 0;\n"
                    "            layoutParams.bottomMargin = AndroidUtilities.dp(8);\n"
                    "            premiumIconView.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));\n"
                    "        } else {\n"
                    "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(16);\n"
                    "            layoutParams.gravity = Gravity.BOTTOM | Gravity.RIGHT;\n"
                    "            layoutParams.bottomMargin = AndroidUtilities.dp(8);\n"
                    "            layoutParams.rightMargin = AndroidUtilities.dp(8);\n"
                    "            premiumIconView.setPadding(AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1));\n"
                    "        }\n"
                    "        premiumIconView.setLocked(!UserConfig.getInstance(currentAccount).isPremium());"
                ),
            ],
            (
                "        // COLGRAM_CG36_FREE_PREM_CELL_UNLOCK = 1\n"
                "        final boolean colgramPremUnlocked = UserConfig.getInstance(currentAccount).isPremium()\n"
                "                || org.colgram.core.ColgramFreePremiumStickers.isEnabled(getContext());\n"
                "        FrameLayout.LayoutParams layoutParams = (LayoutParams) premiumIconView.getLayoutParams();\n"
                "        if (!colgramPremUnlocked) {\n"
                "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(24);\n"
                "            layoutParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;\n"
                "            layoutParams.rightMargin = 0;\n"
                "            layoutParams.bottomMargin = AndroidUtilities.dp(8);\n"
                "            premiumIconView.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));\n"
                "        } else {\n"
                "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(16);\n"
                "            layoutParams.gravity = Gravity.BOTTOM | Gravity.RIGHT;\n"
                "            layoutParams.bottomMargin = AndroidUtilities.dp(8);\n"
                "            layoutParams.rightMargin = AndroidUtilities.dp(8);\n"
                "            premiumIconView.setPadding(AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1));\n"
                "        }\n"
                "        premiumIconView.setLocked(!colgramPremUnlocked);"
            ),
            "StickerEmojiCell.java unlock star badge instead of lock icon on Premium stickers (CG36)",
            marker="COLGRAM_CG36_FREE_PREM_CELL_UNLOCK = 1",
            eol_patch_fn=eol_patch_fn,
        )

    sticker_cell_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Cells", "StickerCell.java",
    )
    if os.path.isfile(sticker_cell_path):
        changed |= _patch_variants(
            sticker_cell_path,
            [
                (
                    "        FrameLayout.LayoutParams layoutParams = (LayoutParams) premiumIconView.getLayoutParams();\n"
                    "        if (!UserConfig.getInstance(UserConfig.selectedAccount).isPremium()) {\n"
                    "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(24);\n"
                    "            layoutParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;\n"
                    "            layoutParams.bottomMargin = layoutParams.rightMargin = 0;\n"
                    "            premiumIconView.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));\n"
                    "        } else {\n"
                    "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(16);\n"
                    "            layoutParams.gravity = Gravity.BOTTOM | Gravity.RIGHT;\n"
                    "            layoutParams.bottomMargin = AndroidUtilities.dp(8);\n"
                    "            layoutParams.rightMargin = AndroidUtilities.dp(8);\n"
                    "            premiumIconView.setPadding(AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1));\n"
                    "        }\n"
                    "        premiumIconView.setLocked(!UserConfig.getInstance(UserConfig.selectedAccount).isPremium());"
                ),
            ],
            (
                "        // COLGRAM_CG36_FREE_PREM_SUGGEST_CELL = 1\n"
                "        final boolean colgramPremUnlocked = UserConfig.getInstance(UserConfig.selectedAccount).isPremium()\n"
                "                || org.colgram.core.ColgramFreePremiumStickers.isEnabled(getContext());\n"
                "        FrameLayout.LayoutParams layoutParams = (LayoutParams) premiumIconView.getLayoutParams();\n"
                "        if (!colgramPremUnlocked) {\n"
                "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(24);\n"
                "            layoutParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;\n"
                "            layoutParams.bottomMargin = layoutParams.rightMargin = 0;\n"
                "            premiumIconView.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));\n"
                "        } else {\n"
                "            layoutParams.height = layoutParams.width = AndroidUtilities.dp(16);\n"
                "            layoutParams.gravity = Gravity.BOTTOM | Gravity.RIGHT;\n"
                "            layoutParams.bottomMargin = AndroidUtilities.dp(8);\n"
                "            layoutParams.rightMargin = AndroidUtilities.dp(8);\n"
                "            premiumIconView.setPadding(AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1));\n"
                "        }\n"
                "        premiumIconView.setLocked(!colgramPremUnlocked);"
            ),
            "StickerCell.java unlock star badge instead of lock icon in suggestion bar (CG36)",
            marker="COLGRAM_CG36_FREE_PREM_SUGGEST_CELL = 1",
            eol_patch_fn=eol_patch_fn,
        )

    return changed


def _patch_mentions_adapter(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Adapters", "MentionsAdapter.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False
    changed |= _patch_variants(
        path,
        [
            (
                "        if (!UserConfig.getInstance(currentAccount).isPremium() && MessageObject.isPremiumSticker(document)) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "        // COLGRAM_CG36_FREE_PREM_MENTIONS_SINGLE = 1\n"
            "        if (!UserConfig.getInstance(currentAccount).isPremium()\n"
            "                && !org.colgram.core.ColgramFreePremiumStickers.isEnabled(mContext)\n"
            "                && MessageObject.isPremiumSticker(document)) {\n"
            "            return;\n"
            "        }"
        ),
        "MentionsAdapter.java allow single Premium sticker in emoji suggestions (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_MENTIONS_SINGLE = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "            if (!UserConfig.getInstance(currentAccount).isPremium() && MessageObject.isPremiumSticker(document)) {\n"
                "                continue;\n"
                "            }"
            ),
        ],
        (
            "            // COLGRAM_CG36_FREE_PREM_MENTIONS_BATCH = 1\n"
            "            if (!UserConfig.getInstance(currentAccount).isPremium()\n"
            "                    && !org.colgram.core.ColgramFreePremiumStickers.isEnabled(mContext)\n"
            "                    && MessageObject.isPremiumSticker(document)) {\n"
            "                continue;\n"
            "            }"
        ),
        "MentionsAdapter.java allow batch Premium stickers in emoji suggestions (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_MENTIONS_BATCH = 1",
        eol_patch_fn=eol_patch_fn,
    )
    return changed


_SEND_MESSAGES_HELPER_PIPELINE = """\
    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE = 1
    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V2 = 1
    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V3 = 1
    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V4 = 1
    private static final class ColgramCachedFreeSticker {
        final TLRPC.Document document;
        final long storedAtMs;
        ColgramCachedFreeSticker(TLRPC.Document doc, long ts) {
            this.document = doc;
            this.storedAtMs = ts;
        }
    }

    private static final class ColgramPendingFreeStickerSend {
        final long peer;
        final MessageObject replyToMsg;
        final MessageObject replyToTopMsg;
        final TL_stories.StoryItem storyItem;
        final ChatActivity.ReplyQuote quote;
        final MessageObject.SendAnimationData sendAnimationData;
        final boolean notify;
        final int scheduleDate;
        final int scheduleRepeatPeriod;
        final SendMessageChatArguments sendMessageChatArguments;
        final long stars;
        final long monoForumPeerId;
        final MessageSuggestionParams suggestionParams;
        final boolean invertMedia;
        final long effectId;

        ColgramPendingFreeStickerSend(
                long peer, MessageObject replyToMsg, MessageObject replyToTopMsg,
                TL_stories.StoryItem storyItem, ChatActivity.ReplyQuote quote,
                MessageObject.SendAnimationData sendAnimationData, boolean notify,
                int scheduleDate, int scheduleRepeatPeriod,
                SendMessageChatArguments sendMessageChatArguments, long stars,
                long monoForumPeerId, MessageSuggestionParams suggestionParams,
                boolean invertMedia, long effectId) {
            this.peer = peer;
            this.replyToMsg = replyToMsg;
            this.replyToTopMsg = replyToTopMsg;
            this.storyItem = storyItem;
            this.quote = quote;
            this.sendAnimationData = sendAnimationData;
            this.notify = notify;
            this.scheduleDate = scheduleDate;
            this.scheduleRepeatPeriod = scheduleRepeatPeriod;
            this.sendMessageChatArguments = sendMessageChatArguments;
            this.stars = stars;
            this.monoForumPeerId = monoForumPeerId;
            this.suggestionParams = suggestionParams;
            this.invertMedia = invertMedia;
            this.effectId = effectId;
        }
    }

    private static final java.util.LinkedHashMap<String, ColgramCachedFreeSticker> colgramUploadedFreeStickers =
            new java.util.LinkedHashMap<String, ColgramCachedFreeSticker>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, ColgramCachedFreeSticker> eldest) {
                    return size() > org.colgram.core.ColgramFreePremiumStickers.UPLOADED_DOC_CACHE_MAX_ENTRIES;
                }
            };

    private static final java.util.HashMap<String, java.util.ArrayList<ColgramPendingFreeStickerSend>> colgramInFlightFreeStickers =
            new java.util.HashMap<>();

    private static TLRPC.Document colgramGetCachedFreeSticker(int account, long origDocId, int sourceFormat) {
        if (origDocId == 0L) return null;
        final String key = account + ":" + origDocId;
        final long now = System.currentTimeMillis();
        synchronized (colgramUploadedFreeStickers) {
            ColgramCachedFreeSticker entry = colgramUploadedFreeStickers.get(key);
            if (entry == null || entry.document == null) {
                return null;
            }
            if ((now - entry.storedAtMs) > org.colgram.core.ColgramFreePremiumStickers.UPLOADED_DOC_CACHE_TTL_MS) {
                colgramUploadedFreeStickers.remove(key);
                return null;
            }
            if ((sourceFormat == org.colgram.core.ColgramFreePremiumStickers.FORMAT_TGS
                    || sourceFormat == org.colgram.core.ColgramFreePremiumStickers.FORMAT_WEBM)
                    && !MessageObject.isVideoStickerDocument(entry.document)) {
                return null;
            }
            return entry.document;
        }
    }

    private static void colgramPutCachedFreeSticker(int account, long origDocId, int sourceFormat, TLRPC.Document doc) {
        if (origDocId == 0L || doc == null || doc.id == 0L || doc.access_hash == 0L) return;
        if (!org.colgram.core.ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(sourceFormat, doc.mime_type)) {
            return;
        }
        final String key = account + ":" + origDocId;
        synchronized (colgramUploadedFreeStickers) {
            ColgramCachedFreeSticker existing = colgramUploadedFreeStickers.get(key);
            if (existing != null && existing.document != null
                    && MessageObject.isVideoStickerDocument(existing.document)
                    && !MessageObject.isVideoStickerDocument(doc)) {
                return;
            }
            colgramUploadedFreeStickers.put(key, new ColgramCachedFreeSticker(doc, System.currentTimeMillis()));
        }
    }

    private void colgramDispatchUploadedFreeSticker(
            final TLRPC.Document uploadedDoc,
            final long peer,
            final MessageObject replyToMsg,
            final MessageObject replyToTopMsg,
            final TL_stories.StoryItem storyItem,
            final ChatActivity.ReplyQuote quote,
            final MessageObject.SendAnimationData sendAnimationData,
            final boolean notify,
            final int scheduleDate,
            final int scheduleRepeatPeriod,
            final SendMessageChatArguments sendMessageChatArguments,
            final long stars,
            final long monoForumPeerId,
            final MessageSuggestionParams suggestionParams,
            final boolean invertMedia,
            final long effectId) {
        if (uploadedDoc == null) {
            colgramNotifyFreePremiumStickerError();
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (effectId != 0L && uploadedDoc instanceof TLRPC.TL_document) {
                SendMessageParams params = SendMessageParams.of(
                        (TLRPC.TL_document) uploadedDoc, null, null, peer, replyToMsg, replyToTopMsg,
                        null, null, null, null, notify, scheduleDate, scheduleRepeatPeriod,
                        0, null, sendAnimationData, false);
                params.replyToStoryItem = storyItem;
                params.replyQuote = quote;
                params.sendMessageChatArguments = sendMessageChatArguments;
                params.payStars = stars;
                params.monoForumPeer = monoForumPeerId;
                params.suggestionParams = suggestionParams;
                params.invert_media = invertMedia;
                params.effect_id = effectId;
                sendMessage(params);
            } else {
                sendSticker(uploadedDoc, null, peer, null, null, replyToMsg, replyToTopMsg, storyItem,
                        quote, sendAnimationData, notify, scheduleDate, scheduleRepeatPeriod, false,
                        null, sendMessageChatArguments, stars, monoForumPeerId, suggestionParams, invertMedia);
            }
        });
    }

    private void colgramCompleteInFlightFreeSticker(
            final String flightKey, final long origDocId, final int sourceFormat, final TLRPC.Document serverDoc) {
        final java.util.ArrayList<ColgramPendingFreeStickerSend> waiters;
        if (flightKey != null) {
            synchronized (colgramInFlightFreeStickers) {
                waiters = colgramInFlightFreeStickers.remove(flightKey);
            }
        } else {
            waiters = null;
        }
        if (serverDoc != null) {
            colgramPutCachedFreeSticker(currentAccount, origDocId, sourceFormat, serverDoc);
        }
        if (waiters == null || waiters.isEmpty()) {
            return;
        }
        if (serverDoc == null) {
            colgramNotifyFreePremiumStickerError();
            return;
        }
        for (int i = 0; i < waiters.size(); i++) {
            ColgramPendingFreeStickerSend w = waiters.get(i);
            if (w == null) continue;
            colgramDispatchUploadedFreeSticker(
                    serverDoc, w.peer, w.replyToMsg, w.replyToTopMsg, w.storyItem, w.quote,
                    w.sendAnimationData, w.notify, w.scheduleDate, w.scheduleRepeatPeriod,
                    w.sendMessageChatArguments, w.stars, w.monoForumPeerId, w.suggestionParams,
                    w.invertMedia, w.effectId);
        }
    }

    private boolean colgramTrySendFreePremiumSticker(
            final TLRPC.Document document,
            final String query,
            final long peer,
            final CharSequence caption,
            final VideoEditedInfo videoEditedInfo,
            final MessageObject replyToMsg,
            final MessageObject replyToTopMsg,
            final TL_stories.StoryItem storyItem,
            final ChatActivity.ReplyQuote quote,
            final MessageObject.SendAnimationData sendAnimationData,
            final boolean notify,
            final int scheduleDate,
            final int scheduleRepeatPeriod,
            final boolean updateStickersOrder,
            final Object parentObject,
            final SendMessageChatArguments sendMessageChatArguments,
            final long stars,
            final long monoForumPeerId,
            final MessageSuggestionParams suggestionParams,
            final boolean invertMedia,
            final long effectId) {
        if (document == null) {
            return false;
        }
        final boolean accountIsPremium = getUserConfig().isPremium();
        final boolean featureEnabled = org.colgram.core.ColgramFreePremiumStickers.isEnabled(ApplicationLoader.applicationContext);
        final boolean isPremiumSticker = MessageObject.isPremiumSticker(document);
        final boolean isGif = MessageObject.isGifDocument(document);
        if (!org.colgram.core.ColgramFreePremiumStickers.shouldInterceptSend(accountIsPremium, featureEnabled, isPremiumSticker, isGif)) {
            return false;
        }
        final int sourceFormat = org.colgram.core.ColgramFreePremiumStickers.classifyStickerFormat(document.mime_type, document.localPath);
        final boolean isEncrypted = DialogObject.isEncryptedDialog(peer);
        final String flightKey = (!isEncrypted && document.id != 0L) ? (currentAccount + ":" + document.id) : null;
        if (!isEncrypted) {
            TLRPC.Document cachedDoc = colgramGetCachedFreeSticker(currentAccount, document.id, sourceFormat);
            if (cachedDoc != null && !MessageObject.isPremiumSticker(cachedDoc)) {
                colgramDispatchUploadedFreeSticker(
                        cachedDoc, peer, replyToMsg, replyToTopMsg, storyItem, quote,
                        sendAnimationData, notify, scheduleDate, scheduleRepeatPeriod,
                        sendMessageChatArguments, stars, monoForumPeerId, suggestionParams,
                        invertMedia, effectId);
                return true;
            }
            if (flightKey != null) {
                ColgramPendingFreeStickerSend pending = new ColgramPendingFreeStickerSend(
                        peer, replyToMsg, replyToTopMsg, storyItem, quote,
                        sendAnimationData, notify, scheduleDate, scheduleRepeatPeriod,
                        sendMessageChatArguments, stars, monoForumPeerId, suggestionParams,
                        invertMedia, effectId);
                synchronized (colgramInFlightFreeStickers) {
                    java.util.ArrayList<ColgramPendingFreeStickerSend> existingWaiters = colgramInFlightFreeStickers.get(flightKey);
                    if (existingWaiters != null) {
                        if (existingWaiters.size() < 16) {
                            existingWaiters.add(pending);
                        }
                        return true;
                    }
                    java.util.ArrayList<ColgramPendingFreeStickerSend> list = new java.util.ArrayList<>(4);
                    list.add(pending);
                    colgramInFlightFreeStickers.put(flightKey, list);
                }
            }
        }
        final FileLoader fileLoader = FileLoader.getInstance(currentAccount);
        Utilities.globalQueue.postRunnable(() -> {
            try {
                File existing = colgramResolveExistingStickerFile(fileLoader, document);
                if (existing != null) {
                    colgramConvertAndSendFreePremiumSticker(
                            document, existing, flightKey, sourceFormat, peer, replyToMsg, replyToTopMsg, storyItem, quote,
                            sendAnimationData, notify, scheduleDate, scheduleRepeatPeriod,
                            sendMessageChatArguments, stars, monoForumPeerId, suggestionParams,
                            invertMedia, effectId);
                    return;
                }
                final String attachName = FileLoader.getAttachFileName(document);
                final java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean(false);
                final NotificationCenter.NotificationCenterDelegate[] observerHolder = new NotificationCenter.NotificationCenterDelegate[1];
                final Runnable[] timeoutHolder = new Runnable[1];
                final File[] loadedFileRef = new File[1];
                final Runnable finishAsync = () -> {
                    if (!completed.compareAndSet(false, true)) {
                        return;
                    }
                    if (timeoutHolder[0] != null) {
                        AndroidUtilities.cancelRunOnUIThread(timeoutHolder[0]);
                    }
                    if (observerHolder[0] != null) {
                        getNotificationCenter().removeObserver(observerHolder[0], NotificationCenter.fileLoaded);
                        getNotificationCenter().removeObserver(observerHolder[0], NotificationCenter.fileLoadFailed);
                    }
                    Utilities.globalQueue.postRunnable(() -> {
                        try {
                            File direct = loadedFileRef[0];
                            File downloaded = (direct != null && direct.isFile() && direct.length() > 0L)
                                    ? direct
                                    : colgramResolveExistingStickerFile(fileLoader, document);
                            colgramConvertAndSendFreePremiumSticker(
                                    document, downloaded, flightKey, sourceFormat, peer, replyToMsg, replyToTopMsg, storyItem, quote,
                                    sendAnimationData, notify, scheduleDate, scheduleRepeatPeriod,
                                    sendMessageChatArguments, stars, monoForumPeerId, suggestionParams,
                                    invertMedia, effectId);
                        } catch (Throwable err) {
                            FileLog.e(err);
                            if (flightKey != null) {
                                colgramCompleteInFlightFreeSticker(flightKey, document.id, sourceFormat, null);
                            } else {
                                colgramNotifyFreePremiumStickerError();
                            }
                        }
                    });
                };
                observerHolder[0] = (id, account, args) -> {
                    if (args != null && args.length > 0 && args[0] instanceof String && TextUtils.equals(attachName, (String) args[0])) {
                        if (id == NotificationCenter.fileLoaded && args.length >= 2 && args[1] instanceof File) {
                            loadedFileRef[0] = (File) args[1];
                        }
                        finishAsync.run();
                    }
                };
                timeoutHolder[0] = finishAsync;
                AndroidUtilities.runOnUIThread(() -> {
                    ImageLocation stickerLoc = ImageLocation.getForDocument(document);
                    if (stickerLoc == null) {
                        finishAsync.run();
                        return;
                    }
                    getNotificationCenter().addObserver(observerHolder[0], NotificationCenter.fileLoaded);
                    getNotificationCenter().addObserver(observerHolder[0], NotificationCenter.fileLoadFailed);
                    AndroidUtilities.runOnUIThread(timeoutHolder[0], org.colgram.core.ColgramFreePremiumStickers.DOWNLOAD_WAIT_TIMEOUT_MS);
                    try {
                        fileLoader.loadFile(stickerLoc, parentObject, null, FileLoader.PRIORITY_HIGH, 1);
                    } catch (Throwable e) {
                        FileLog.e(e);
                        finishAsync.run();
                        return;
                    }
                    Utilities.globalQueue.postRunnable(() -> {
                        File readyNow = colgramResolveExistingStickerFile(fileLoader, document);
                        if (readyNow != null) {
                            loadedFileRef[0] = readyNow;
                            AndroidUtilities.runOnUIThread(finishAsync);
                        }
                    });
                });
            } catch (Throwable err) {
                FileLog.e(err);
                if (flightKey != null) {
                    colgramCompleteInFlightFreeSticker(flightKey, document.id, sourceFormat, null);
                } else {
                    colgramNotifyFreePremiumStickerError();
                }
            }
        });
        return true;
    }

    private void colgramUploadFreeStickerViaServer(
            final TLRPC.Document origDoc,
            final File outFile,
            final String outMime,
            final String altEmoji,
            final boolean isVideoOutput,
            final int uploadAttempt,
            final String flightKey,
            final int sourceFormat,
            final long peer,
            final MessageObject replyToMsg,
            final MessageObject replyToTopMsg,
            final TL_stories.StoryItem storyItem,
            final ChatActivity.ReplyQuote quote,
            final MessageObject.SendAnimationData sendAnimationData,
            final boolean notify,
            final int scheduleDate,
            final int scheduleRepeatPeriod,
            final SendMessageChatArguments sendMessageChatArguments,
            final long stars,
            final long monoForumPeerId,
            final MessageSuggestionParams suggestionParams,
            final boolean invertMedia,
            final long effectId,
            final Runnable onVideoFallback) {
        final Runnable failTerminal = () -> {
            if (flightKey != null) {
                colgramCompleteInFlightFreeSticker(flightKey, origDoc.id, sourceFormat, null);
            } else {
                colgramNotifyFreePremiumStickerError();
            }
        };
        if (outFile == null || !outFile.isFile() || outFile.length() <= 0L) {
            if (isVideoOutput && onVideoFallback != null) {
                Utilities.globalQueue.postRunnable(onVideoFallback);
            } else {
                failTerminal.run();
            }
            return;
        }
        final File parentDir = outFile.getParentFile();
        final String stagingName = org.colgram.core.ColgramFreePremiumStickers.buildUploadStagingFileName(
                origDoc.id, System.nanoTime(), isVideoOutput ? "webm" : "webp");
        final File stagingFile = parentDir != null ? new File(parentDir, stagingName) : outFile;
        final boolean usingStaging = stagingFile != outFile;
        if (usingStaging && !org.colgram.core.ColgramFreePremiumStickers.copyFileClean(outFile, stagingFile)) {
            if (isVideoOutput && onVideoFallback != null) {
                Utilities.globalQueue.postRunnable(onVideoFallback);
            } else {
                failTerminal.run();
            }
            return;
        }
        final String uploadPath = stagingFile.getAbsolutePath();
        final FileLoader fileLoader = FileLoader.getInstance(currentAccount);
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final NotificationCenter.NotificationCenterDelegate[] obs = new NotificationCenter.NotificationCenterDelegate[1];
        final Runnable[] timer = new Runnable[1];
        final Runnable cleanup = () -> {
            if (timer[0] != null) {
                AndroidUtilities.cancelRunOnUIThread(timer[0]);
            }
            if (obs[0] != null) {
                getNotificationCenter().removeObserver(obs[0], NotificationCenter.fileUploaded);
                getNotificationCenter().removeObserver(obs[0], NotificationCenter.fileUploadFailed);
            }
            if (usingStaging) {
                try { stagingFile.delete(); } catch (Throwable ignored) {}
            }
        };
        final Runnable handleVideoFailure = () -> {
            if (!isVideoOutput) {
                failTerminal.run();
                return;
            }
            if (uploadAttempt == 0) {
                AndroidUtilities.runOnUIThread(() -> Utilities.globalQueue.postRunnable(() ->
                        colgramUploadFreeStickerViaServer(
                                origDoc, outFile, outMime, altEmoji, true, 1, flightKey, sourceFormat,
                                peer, replyToMsg, replyToTopMsg, storyItem, quote, sendAnimationData,
                                notify, scheduleDate, scheduleRepeatPeriod, sendMessageChatArguments,
                                stars, monoForumPeerId, suggestionParams, invertMedia, effectId,
                                onVideoFallback)), 400L);
            } else if (onVideoFallback != null) {
                Utilities.globalQueue.postRunnable(onVideoFallback);
            } else {
                failTerminal.run();
            }
        };
        obs[0] = (id, account, args) -> {
            if (args == null || args.length == 0 || !(args[0] instanceof String)) {
                return;
            }
            if (!TextUtils.equals(uploadPath, (String) args[0])) {
                return;
            }
            if (!done.compareAndSet(false, true)) {
                return;
            }
            cleanup.run();
            if (id == NotificationCenter.fileUploadFailed || args.length < 2 || !(args[1] instanceof TLRPC.InputFile)) {
                android.util.Log.w("ColgramFreeSticker", "upload failed attempt=" + uploadAttempt
                        + " video=" + isVideoOutput + " bytes=" + outFile.length());
                handleVideoFailure.run();
                return;
            }
            final TLRPC.InputFile inputFile = (TLRPC.InputFile) args[1];
            TLRPC.TL_messages_uploadMedia req = new TLRPC.TL_messages_uploadMedia();
            req.peer = new TLRPC.TL_inputPeerSelf();
            TLRPC.TL_inputMediaUploadedDocument media = new TLRPC.TL_inputMediaUploadedDocument();
            media.file = inputFile;
            media.mime_type = outMime;
            TLRPC.TL_documentAttributeSticker stickerAttr = new TLRPC.TL_documentAttributeSticker();
            stickerAttr.alt = altEmoji;
            stickerAttr.stickerset = new TLRPC.TL_inputStickerSetEmpty();
            media.attributes.add(stickerAttr);
            req.media = media;
            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (response instanceof TLRPC.TL_messageMediaDocument
                        && ((TLRPC.TL_messageMediaDocument) response).document != null) {
                    TLRPC.Document serverDoc = ((TLRPC.TL_messageMediaDocument) response).document;
                    if (flightKey != null) {
                        colgramCompleteInFlightFreeSticker(flightKey, origDoc.id, sourceFormat, serverDoc);
                    } else {
                        colgramPutCachedFreeSticker(currentAccount, origDoc.id, sourceFormat, serverDoc);
                        colgramDispatchUploadedFreeSticker(
                                serverDoc, peer, replyToMsg, replyToTopMsg, storyItem, quote,
                                sendAnimationData, notify, scheduleDate, scheduleRepeatPeriod,
                                sendMessageChatArguments, stars, monoForumPeerId, suggestionParams,
                                invertMedia, effectId);
                    }
                } else {
                    String errText = (error != null && error.text != null) ? error.text : "null";
                    android.util.Log.w("ColgramFreeSticker", "uploadMedia failed attempt=" + uploadAttempt
                            + " video=" + isVideoOutput + " err=" + errText + " bytes=" + outFile.length());
                    if (isVideoOutput && uploadAttempt >= 1) {
                        String upper = errText.toUpperCase(java.util.Locale.US);
                        if (upper.contains("VIDEO") || upper.contains("STICKER")
                                || upper.contains("DOCUMENT") || upper.contains("MEDIA")) {
                            try { outFile.delete(); } catch (Throwable ignored) {}
                        }
                    }
                    handleVideoFailure.run();
                }
            }), ConnectionsManager.RequestFlagFailOnServerErrors);
        };
        timer[0] = () -> {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            cleanup.run();
            android.util.Log.w("ColgramFreeSticker", "upload timeout attempt=" + uploadAttempt
                    + " video=" + isVideoOutput + " bytes=" + outFile.length());
            handleVideoFailure.run();
        };
        AndroidUtilities.runOnUIThread(() -> {
            getNotificationCenter().addObserver(obs[0], NotificationCenter.fileUploaded);
            getNotificationCenter().addObserver(obs[0], NotificationCenter.fileUploadFailed);
            AndroidUtilities.runOnUIThread(timer[0], org.colgram.core.ColgramFreePremiumStickers.UPLOAD_WAIT_TIMEOUT_MS);
            try {
                fileLoader.uploadFile(uploadPath, false, true, ConnectionsManager.FileTypeFile);
            } catch (Throwable e) {
                FileLog.e(e);
                if (done.compareAndSet(false, true)) {
                    cleanup.run();
                    handleVideoFailure.run();
                }
            }
        });
    }

    private void colgramConvertAndSendFreePremiumSticker(
            final TLRPC.Document origDoc,
            final File srcFile,
            final String flightKey,
            final int origSourceFormat,
            final long peer,
            final MessageObject replyToMsg,
            final MessageObject replyToTopMsg,
            final TL_stories.StoryItem storyItem,
            final ChatActivity.ReplyQuote quote,
            final MessageObject.SendAnimationData sendAnimationData,
            final boolean notify,
            final int scheduleDate,
            final int scheduleRepeatPeriod,
            final SendMessageChatArguments sendMessageChatArguments,
            final long stars,
            final long monoForumPeerId,
            final MessageSuggestionParams suggestionParams,
            final boolean invertMedia,
            final long effectId) {
        final Runnable failTerminal = () -> {
            if (flightKey != null) {
                colgramCompleteInFlightFreeSticker(flightKey, origDoc.id, origSourceFormat, null);
            } else {
                colgramNotifyFreePremiumStickerError();
            }
        };
        try {
            final FileLoader fileLoader = FileLoader.getInstance(currentAccount);
            final File cacheDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE);
            if (cacheDir == null) {
                failTerminal.run();
                return;
            }
            if (!cacheDir.exists()) {
                cacheDir.mkdirs();
            }
            final long nowMs = System.currentTimeMillis();
            org.colgram.core.ColgramFreePremiumStickers.pruneStaleCacheFiles(cacheDir, nowMs);

            final int format = org.colgram.core.ColgramFreePremiumStickers.classifyStickerFormat(
                    origDoc.mime_type, srcFile != null ? srcFile.getAbsolutePath() : null);
            final int effectiveSourceFormat = origSourceFormat != org.colgram.core.ColgramFreePremiumStickers.FORMAT_UNKNOWN
                    ? origSourceFormat : format;
            final String altEmoji = org.colgram.core.ColgramFreePremiumStickers.normalizeStickerAlt(
                    MessageObject.findAnimatedEmojiEmoticon(origDoc, ""));
            final boolean isEncrypted = DialogObject.isEncryptedDialog(peer);

            File outFile = null;
            String outMime = null;
            String outFileName = null;
            int outW = org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE;
            int outH = org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE;
            double outVideoDuration = 0.0d;
            boolean isVideoOutput = false;
            Bitmap thumbBitmap = null;

            if (format == org.colgram.core.ColgramFreePremiumStickers.FORMAT_TGS
                    && srcFile != null && srcFile.isFile() && srcFile.length() > 0L) {
                File webmTarget = new File(cacheDir, org.colgram.core.ColgramFreePremiumStickers.buildDeterministicCacheFileNameV4(origDoc.id, "webm"));
                boolean webmReady = org.colgram.core.ColgramFreePremiumStickers.hasValidWebmHeader(webmTarget);
                if (!webmReady) {
                    webmReady = org.telegram.messenger.video.WebmEncoder.colgramEncodeLottieToWebm(
                            srcFile,
                            webmTarget,
                            org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE,
                            30,
                            org.colgram.core.ColgramFreePremiumStickers.MAX_VIDEO_DURATION_MS);
                }
                if (webmReady && org.colgram.core.ColgramFreePremiumStickers.hasValidWebmHeader(webmTarget)) {
                    outFile = webmTarget;
                    outMime = "video/webm";
                    outFileName = "sticker.webm";
                    outW = org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE;
                    outH = org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE;
                    outVideoDuration = org.colgram.core.ColgramFreePremiumStickers.DEFAULT_VIDEO_DURATION_SEC;
                    isVideoOutput = true;
                    if (isEncrypted) {
                        thumbBitmap = colgramExtractWebmThumbBitmap(fileLoader, origDoc, webmTarget);
                    }
                }
            } else if (format == org.colgram.core.ColgramFreePremiumStickers.FORMAT_WEBM
                    && srcFile != null && srcFile.isFile() && srcFile.length() > 0L) {
                int[] wh = new int[]{org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE, org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE};
                double[] dur = new double[]{org.colgram.core.ColgramFreePremiumStickers.DEFAULT_VIDEO_DURATION_SEC};
                colgramExtractWebmMeta(origDoc, wh, dur);
                File webmTarget = new File(cacheDir, org.colgram.core.ColgramFreePremiumStickers.buildDeterministicCacheFileNameV4(origDoc.id, "webm"));
                boolean webmReady = org.colgram.core.ColgramFreePremiumStickers.hasValidWebmHeader(webmTarget);
                if (!webmReady) {
                    if (org.colgram.core.ColgramFreePremiumStickers.canReuseWebmBytesDirectly(wh[0], wh[1], dur[0], srcFile.length())) {
                        webmReady = org.colgram.core.ColgramFreePremiumStickers.copyFileClean(srcFile, webmTarget);
                    } else {
                        webmReady = org.telegram.messenger.video.WebmEncoder.colgramReencodeWebmToStickerBudget(
                                srcFile, webmTarget, wh[0], wh[1], dur[0]);
                    }
                }
                if (webmReady && org.colgram.core.ColgramFreePremiumStickers.hasValidWebmHeader(webmTarget)) {
                    outFile = webmTarget;
                    outMime = "video/webm";
                    outFileName = "sticker.webm";
                    outW = wh[0];
                    outH = wh[1];
                    outVideoDuration = dur[0];
                    isVideoOutput = true;
                    if (isEncrypted) {
                        thumbBitmap = colgramExtractWebmThumbBitmap(fileLoader, origDoc, webmTarget);
                    }
                }
            }

            if (outFile == null && format == org.colgram.core.ColgramFreePremiumStickers.FORMAT_WEBP
                    && srcFile != null && srcFile.isFile() && srcFile.length() > 0L) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try {
                    BitmapFactory.decodeFile(srcFile.getAbsolutePath(), bounds);
                } catch (Throwable ignored) {}
                File webpTarget = new File(cacheDir, org.colgram.core.ColgramFreePremiumStickers.buildDeterministicCacheFileNameV4(origDoc.id, "webp"));
                if (org.colgram.core.ColgramFreePremiumStickers.canReuseWebpBytesDirectly(bounds.outWidth, bounds.outHeight, srcFile.length())
                        && org.colgram.core.ColgramFreePremiumStickers.copyFileClean(srcFile, webpTarget)) {
                    outFile = webpTarget;
                    outMime = "image/webp";
                    outFileName = "sticker.webp";
                    outW = bounds.outWidth;
                    outH = bounds.outHeight;
                    if (isEncrypted) {
                        thumbBitmap = ImageLoader.loadBitmap(webpTarget.getAbsolutePath(), null, 400, 400, true);
                    }
                } else {
                    Bitmap decoded = ImageLoader.loadBitmap(srcFile.getAbsolutePath(), null, 512, 512, true);
                    if (decoded != null) {
                        Bitmap scaled = colgramScaleBitmapForSticker(decoded);
                        if (scaled != decoded) {
                            decoded.recycle();
                        }
                        if (scaled != null && colgramSaveBitmapAsStickerWebp(scaled, webpTarget)) {
                            outFile = webpTarget;
                            outMime = "image/webp";
                            outFileName = "sticker.webp";
                            outW = scaled.getWidth();
                            outH = scaled.getHeight();
                            if (isEncrypted) {
                                thumbBitmap = scaled;
                            } else {
                                scaled.recycle();
                            }
                        } else if (scaled != null) {
                            scaled.recycle();
                        }
                    }
                }
            }

            if (outFile == null) {
                File staticFallback = colgramBuildStaticFallbackWebp(fileLoader, origDoc, srcFile, cacheDir, format);
                if (staticFallback != null && staticFallback.isFile() && staticFallback.length() > 0L) {
                    outFile = staticFallback;
                    outMime = "image/webp";
                    outFileName = "sticker.webp";
                    if (isEncrypted) {
                        thumbBitmap = ImageLoader.loadBitmap(staticFallback.getAbsolutePath(), null, 400, 400, true);
                    }
                }
            }

            if (outFile == null || !outFile.isFile() || outFile.length() <= 0L || outMime == null) {
                if (thumbBitmap != null && !thumbBitmap.isRecycled()) {
                    thumbBitmap.recycle();
                }
                failTerminal.run();
                return;
            }

            if (!isEncrypted) {
                final boolean wasVideo = isVideoOutput;
                final Runnable staticFallback = () -> {
                    File fb = colgramBuildStaticFallbackWebp(fileLoader, origDoc, srcFile, cacheDir, format);
                    if (fb == null || !fb.isFile() || fb.length() <= 0L) {
                        failTerminal.run();
                        return;
                    }
                    colgramUploadFreeStickerViaServer(
                            origDoc, fb, "image/webp", altEmoji, false, 0, flightKey, effectiveSourceFormat,
                            peer, replyToMsg, replyToTopMsg, storyItem, quote, sendAnimationData, notify,
                            scheduleDate, scheduleRepeatPeriod, sendMessageChatArguments, stars,
                            monoForumPeerId, suggestionParams, invertMedia, effectId, null);
                };
                colgramUploadFreeStickerViaServer(
                        origDoc, outFile, outMime, altEmoji, wasVideo, 0, flightKey, effectiveSourceFormat,
                        peer, replyToMsg, replyToTopMsg, storyItem, quote, sendAnimationData, notify,
                        scheduleDate, scheduleRepeatPeriod, sendMessageChatArguments, stars,
                        monoForumPeerId, suggestionParams, invertMedia, effectId,
                        wasVideo ? staticFallback : null);
                return;
            }

            final TLRPC.TL_document freeDoc = new TLRPC.TL_document();
            freeDoc.id = 0;
            freeDoc.access_hash = 0;
            freeDoc.dc_id = 0;
            freeDoc.date = getConnectionsManager().getCurrentTime();
            freeDoc.file_reference = new byte[0];
            freeDoc.mime_type = outMime;
            freeDoc.size = outFile.length();

            TLRPC.TL_documentAttributeFilename fnAttr = new TLRPC.TL_documentAttributeFilename();
            fnAttr.file_name = outFileName;
            freeDoc.attributes.add(fnAttr);

            TLRPC.TL_documentAttributeSticker stickerAttr = new TLRPC.TL_documentAttributeSticker();
            stickerAttr.alt = altEmoji;
            stickerAttr.stickerset = new TLRPC.TL_inputStickerSetEmpty();
            freeDoc.attributes.add(stickerAttr);

            if (isVideoOutput) {
                freeDoc.attributes.add(new TLRPC.TL_documentAttributeAnimated());
                TLRPC.TL_documentAttributeVideo videoAttr = new TLRPC.TL_documentAttributeVideo();
                videoAttr.w = outW;
                videoAttr.h = outH;
                videoAttr.duration = outVideoDuration;
                videoAttr.supports_streaming = true;
                videoAttr.nosound = true;
                freeDoc.attributes.add(videoAttr);
            } else {
                TLRPC.TL_documentAttributeImageSize sizeAttr = new TLRPC.TL_documentAttributeImageSize();
                sizeAttr.w = outW;
                sizeAttr.h = outH;
                freeDoc.attributes.add(sizeAttr);
            }

            if (thumbBitmap != null && !thumbBitmap.isRecycled()) {
                try {
                    Bitmap.CompressFormat thumbFmt = Build.VERSION.SDK_INT >= 30
                            ? Bitmap.CompressFormat.WEBP_LOSSY
                            : Bitmap.CompressFormat.WEBP;
                    TLRPC.PhotoSize thumb = ImageLoader.scaleAndSaveImage(
                            null, thumbBitmap, thumbFmt, false,
                            400, 400, 88, true, 0, 0, false);
                    if (thumb != null) {
                        freeDoc.thumbs.add(thumb);
                        freeDoc.flags |= 1;
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                } finally {
                    if (!thumbBitmap.isRecycled()) {
                        thumbBitmap.recycle();
                    }
                }
            }

            final String finalOutPath = outFile.getAbsolutePath();
            AndroidUtilities.runOnUIThread(() -> {
                SendMessageParams freeParams = SendMessageParams.of(
                        freeDoc, null, finalOutPath, peer, replyToMsg, replyToTopMsg,
                        null, null, null, null, notify, scheduleDate, scheduleRepeatPeriod,
                        0, null, sendAnimationData, false);
                freeParams.replyToStoryItem = storyItem;
                freeParams.replyQuote = quote;
                freeParams.sendMessageChatArguments = sendMessageChatArguments;
                freeParams.payStars = stars;
                freeParams.monoForumPeer = monoForumPeerId;
                freeParams.suggestionParams = suggestionParams;
                freeParams.invert_media = invertMedia;
                if (effectId != 0L) {
                    freeParams.effect_id = effectId;
                }
                sendMessage(freeParams);
            });
        } catch (Throwable e) {
            FileLog.e(e);
            failTerminal.run();
        }
    }

    private static File colgramBuildStaticFallbackWebp(FileLoader fileLoader, TLRPC.Document origDoc, File srcFile, File cacheDir, int format) {
        Bitmap rendered = null;
        try {
            if (format == org.colgram.core.ColgramFreePremiumStickers.FORMAT_TGS
                    && srcFile != null && srcFile.isFile() && srcFile.length() > 0L) {
                rendered = colgramRenderTgsToBitmap(srcFile);
            }
            if (rendered == null && srcFile != null && srcFile.isFile() && srcFile.length() > 0L
                    && format != org.colgram.core.ColgramFreePremiumStickers.FORMAT_WEBM) {
                Bitmap rawBmp = ImageLoader.loadBitmap(srcFile.getAbsolutePath(), null, 512, 512, true);
                if (rawBmp != null) {
                    rendered = colgramScaleBitmapForSticker(rawBmp);
                    if (rendered != rawBmp) {
                        rawBmp.recycle();
                    }
                }
            }
            if (rendered == null) {
                rendered = colgramDecodeFallbackThumbBitmap(fileLoader, origDoc);
            }
            if (rendered == null) {
                return null;
            }
            File webpTarget = new File(cacheDir, org.colgram.core.ColgramFreePremiumStickers.buildDeterministicCacheFileNameV4(origDoc.id, "webp"));
            if (colgramSaveBitmapAsStickerWebp(rendered, webpTarget)) {
                return webpTarget;
            }
            return null;
        } finally {
            if (rendered != null && !rendered.isRecycled()) {
                rendered.recycle();
            }
        }
    }

    private static File colgramResolveExistingStickerFile(FileLoader fileLoader, TLRPC.Document document) {
        if (document == null) {
            return null;
        }
        try {
            if (!TextUtils.isEmpty(document.localPath)) {
                File local = new File(document.localPath);
                if (local.isFile() && local.length() > 0L) {
                    return local;
                }
            }
            if (fileLoader != null) {
                File cached = fileLoader.getPathToAttach(document, true);
                if (cached != null && cached.isFile() && cached.length() > 0L) {
                    return cached;
                }
                File direct = fileLoader.getPathToAttach(document, false);
                if (direct != null && direct.isFile() && direct.length() > 0L) {
                    return direct;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Bitmap colgramRenderTgsToBitmap(File tgsFile) {
        org.telegram.ui.Components.RLottieNative lottie = null;
        try {
            lottie = org.telegram.ui.Components.RLottieNative.createFromFile(tgsFile.getAbsolutePath());
            if (lottie == null) {
                String json = ImageLoader.decompressGzip(tgsFile);
                if (!TextUtils.isEmpty(json)) {
                    lottie = org.telegram.ui.Components.RLottieNative.createFromRawJson(json);
                }
            }
            if (lottie == null) {
                return null;
            }
            int size = org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE;
            int[] candidates = org.colgram.core.ColgramFreePremiumStickers.candidateFrameIndices(lottie.getFrameCount());
            Bitmap bmp = null;
            try {
                bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                int lastValidFrame = -1;
                for (int i = 0; i < candidates.length; i++) {
                    int rc = lottie.getFrame(candidates[i], bmp, true);
                    if (rc >= 0) {
                        lastValidFrame = candidates[i];
                        if (colgramBitmapHasVisiblePixels(bmp)) {
                            return bmp;
                        }
                    }
                }
                if (lastValidFrame >= 0) {
                    lottie.getFrame(lastValidFrame, bmp, true);
                    return bmp;
                }
                bmp.recycle();
                return null;
            } catch (Throwable inner) {
                if (bmp != null && !bmp.isRecycled()) {
                    bmp.recycle();
                }
                throw inner;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        } finally {
            if (lottie != null) {
                try {
                    lottie.recycle();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean colgramBitmapHasVisiblePixels(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) {
            return false;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w <= 0 || h <= 0) {
            return false;
        }
        int stepX = Math.max(1, w / 16);
        int stepY = Math.max(1, h / 16);
        int visible = 0;
        for (int y = stepY / 2; y < h; y += stepY) {
            for (int x = stepX / 2; x < w; x += stepX) {
                if (((bmp.getPixel(x, y) >>> 24) & 0xFF) >= 24) {
                    visible++;
                    if (visible >= 4) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static Bitmap colgramScaleBitmapForSticker(Bitmap src) {
        if (src == null || src.isRecycled()) {
            return null;
        }
        int[] dims = org.colgram.core.ColgramFreePremiumStickers.computeStickerDimensions(src.getWidth(), src.getHeight());
        if (src.getWidth() == dims[0] && src.getHeight() == dims[1]) {
            return src;
        }
        try {
            return Bitmap.createScaledBitmap(src, dims[0], dims[1], true);
        } catch (Throwable e) {
            FileLog.e(e);
            return src;
        }
    }

    private static Bitmap colgramDecodeFallbackThumbBitmap(FileLoader fileLoader, TLRPC.Document document) {
        if (fileLoader == null || document == null || document.thumbs == null || document.thumbs.isEmpty()) {
            return null;
        }
        try {
            TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(document.thumbs, 512);
            if (thumb == null || thumb instanceof TLRPC.TL_photoSizeEmpty || thumb instanceof TLRPC.TL_photoPathSize || thumb instanceof TLRPC.TL_photoStrippedSize) {
                return null;
            }
            File thumbFile = fileLoader.getPathToAttach(thumb, true);
            if (thumbFile == null || !thumbFile.isFile() || thumbFile.length() <= 0L) {
                thumbFile = fileLoader.getPathToAttach(thumb, false);
            }
            if (thumbFile == null || !thumbFile.isFile() || thumbFile.length() <= 0L) {
                return null;
            }
            Bitmap raw = ImageLoader.loadBitmap(thumbFile.getAbsolutePath(), null, 512, 512, true);
            if (raw == null) {
                return null;
            }
            Bitmap scaled = colgramScaleBitmapForSticker(raw);
            if (scaled != raw) {
                raw.recycle();
            }
            return scaled;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean colgramSaveBitmapAsStickerWebp(Bitmap bmp, File outFile) {
        if (bmp == null || bmp.isRecycled() || outFile == null) {
            return false;
        }
        try {
            byte[] encoded = null;
            if (Build.VERSION.SDK_INT >= 30) {
                java.io.ByteArrayOutputStream losslessOut = new java.io.ByteArrayOutputStream();
                if (bmp.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, losslessOut)
                        && losslessOut.size() > 0
                        && losslessOut.size() <= org.colgram.core.ColgramFreePremiumStickers.MAX_WEBP_BYTES) {
                    encoded = losslessOut.toByteArray();
                } else {
                    int[] qualities = new int[]{92, 82, 70};
                    for (int q : qualities) {
                        java.io.ByteArrayOutputStream lossyOut = new java.io.ByteArrayOutputStream();
                        if (bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, lossyOut)
                                && lossyOut.size() > 0
                                && lossyOut.size() <= org.colgram.core.ColgramFreePremiumStickers.MAX_WEBP_BYTES) {
                            encoded = lossyOut.toByteArray();
                            break;
                        }
                    }
                }
            } else {
                int[] qualities = new int[]{95, 84, 72};
                for (int q : qualities) {
                    java.io.ByteArrayOutputStream legacyOut = new java.io.ByteArrayOutputStream();
                    if (bmp.compress(Bitmap.CompressFormat.WEBP, q, legacyOut)
                            && legacyOut.size() > 0
                            && legacyOut.size() <= org.colgram.core.ColgramFreePremiumStickers.MAX_WEBP_BYTES) {
                        encoded = legacyOut.toByteArray();
                        break;
                    }
                }
            }
            if (encoded == null || encoded.length == 0) {
                return false;
            }
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(encoded);
                fos.flush();
            }
            return outFile.isFile() && outFile.length() > 0L;
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                if (outFile.exists()) {
                    outFile.delete();
                }
            } catch (Throwable ignored) {}
            return false;
        }
    }

    private static void colgramExtractWebmMeta(TLRPC.Document document, int[] whOut, double[] durationOut) {
        int rawW = 0;
        int rawH = 0;
        double rawDur = 0.0d;
        if (document != null && document.attributes != null) {
            for (int i = 0; i < document.attributes.size(); i++) {
                TLRPC.DocumentAttribute attr = document.attributes.get(i);
                if (attr instanceof TLRPC.TL_documentAttributeVideo) {
                    rawW = attr.w;
                    rawH = attr.h;
                    rawDur = attr.duration;
                    break;
                } else if (attr instanceof TLRPC.TL_documentAttributeImageSize && rawW <= 0 && rawH <= 0) {
                    rawW = attr.w;
                    rawH = attr.h;
                }
            }
        }
        int[] dims = org.colgram.core.ColgramFreePremiumStickers.computeStickerDimensions(rawW, rawH);
        whOut[0] = dims[0];
        whOut[1] = dims[1];
        durationOut[0] = org.colgram.core.ColgramFreePremiumStickers.clampVideoDuration(rawDur);
    }

    private static Bitmap colgramExtractWebmThumbBitmap(FileLoader fileLoader, TLRPC.Document document, File webmFile) {
        Bitmap fromThumb = colgramDecodeFallbackThumbBitmap(fileLoader, document);
        if (fromThumb != null) {
            return fromThumb;
        }
        if (webmFile == null || !webmFile.isFile()) {
            return null;
        }
        MediaMetadataRetriever retriever = null;
        try {
            retriever = new MediaMetadataRetriever();
            retriever.setDataSource(webmFile.getAbsolutePath());
            Bitmap frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame != null) {
                Bitmap scaled = colgramScaleBitmapForSticker(frame);
                if (scaled != frame) {
                    frame.recycle();
                }
                return scaled;
            }
        } catch (Throwable ignored) {
        } finally {
            if (retriever != null) {
                try {
                    retriever.release();
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static void colgramNotifyFreePremiumStickerError() {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                org.telegram.ui.ColgramUiKit.showNotice(
                        ApplicationLoader.applicationContext,
                        R.drawable.msg_info,
                        "Не удалось загрузить стикер — попробуйте ещё раз",
                        true);
            } catch (Throwable ignored) {}
        });
    }
"""


def _patch_send_messages_helper(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "SendMessagesHelper.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Intercept sendSticker(...) + install sanitized free-upload pipeline helpers
    changed |= _patch_variants(
        path,
        [
            (
                "    public void sendSticker(TLRPC.Document document, String query, long peer, CharSequence caption, VideoEditedInfo videoEditedInfo, MessageObject replyToMsg, MessageObject replyToTopMsg, TL_stories.StoryItem storyItem, ChatActivity.ReplyQuote quote, MessageObject.SendAnimationData sendAnimationData, boolean notify, int scheduleDate, int scheduleRepeatPeriod, boolean updateStickersOrder, Object parentObject, SendMessageChatArguments sendMessageChatArguments, long stars, long monoForumPeerId, MessageSuggestionParams suggestionParams, boolean invertMedia) {\n"
                "        if (document == null) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            _SEND_MESSAGES_HELPER_PIPELINE
            + "\n"
            + "    public void sendSticker(TLRPC.Document document, String query, long peer, CharSequence caption, VideoEditedInfo videoEditedInfo, MessageObject replyToMsg, MessageObject replyToTopMsg, TL_stories.StoryItem storyItem, ChatActivity.ReplyQuote quote, MessageObject.SendAnimationData sendAnimationData, boolean notify, int scheduleDate, int scheduleRepeatPeriod, boolean updateStickersOrder, Object parentObject, SendMessageChatArguments sendMessageChatArguments, long stars, long monoForumPeerId, MessageSuggestionParams suggestionParams, boolean invertMedia) {\n"
            + "        if (document == null) {\n"
            + "            return;\n"
            + "        }\n"
            + "        // COLGRAM_CG36_FREE_PREM_SEND_STICKER = 1\n"
            + "        if (colgramTrySendFreePremiumSticker(document, query, peer, caption, videoEditedInfo, replyToMsg, replyToTopMsg, storyItem, quote, sendAnimationData, notify, scheduleDate, scheduleRepeatPeriod, updateStickersOrder, parentObject, sendMessageChatArguments, stars, monoForumPeerId, suggestionParams, invertMedia, 0L)) {\n"
            + "            return;\n"
            + "        }"
        ),
        "SendMessagesHelper.java intercept Premium stickers for free sanitized upload (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_SEND_STICKER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 1b. Upgrade existing v1 free-premium-sticker pipeline in-place with null/leak hardening (CG36 v2)
    if "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE = 1" in _read_norm(path)[0]:
        changed |= _patch_variants(
            path,
            [
                (
                    "            observerHolder[0] = (id, account, args) -> {\n"
                    "                if (args != null && args.length > 0 && args[0] instanceof String && attachName.equals(args[0])) {\n"
                    "                    finishAsync.run();\n"
                    "                }\n"
                    "            };\n"
                    "            timeoutHolder[0] = finishAsync;\n"
                    "            AndroidUtilities.runOnUIThread(() -> {\n"
                    "                getNotificationCenter().addObserver(observerHolder[0], NotificationCenter.fileLoaded);\n"
                    "                getNotificationCenter().addObserver(observerHolder[0], NotificationCenter.fileLoadFailed);\n"
                    "                AndroidUtilities.runOnUIThread(timeoutHolder[0], org.colgram.core.ColgramFreePremiumStickers.DOWNLOAD_WAIT_TIMEOUT_MS);\n"
                    "                fileLoader.loadFile(ImageLocation.getForDocument(document), parentObject, null, FileLoader.PRIORITY_HIGH, 1);\n"
                    "                Utilities.globalQueue.postRunnable(() -> {\n"
                    "                    File readyNow = colgramResolveExistingStickerFile(fileLoader, document);\n"
                    "                    if (readyNow != null) {\n"
                    "                        AndroidUtilities.runOnUIThread(finishAsync);\n"
                    "                    }\n"
                    "                });\n"
                    "            });"
                ),
            ],
            (
                "            observerHolder[0] = (id, account, args) -> {\n"
                "                if (args != null && args.length > 0 && args[0] instanceof String && TextUtils.equals(attachName, (String) args[0])) {\n"
                "                    finishAsync.run();\n"
                "                }\n"
                "            };\n"
                "            timeoutHolder[0] = finishAsync;\n"
                "            AndroidUtilities.runOnUIThread(() -> {\n"
                "                ImageLocation stickerLoc = ImageLocation.getForDocument(document);\n"
                "                if (stickerLoc == null) {\n"
                "                    finishAsync.run();\n"
                "                    return;\n"
                "                }\n"
                "                getNotificationCenter().addObserver(observerHolder[0], NotificationCenter.fileLoaded);\n"
                "                getNotificationCenter().addObserver(observerHolder[0], NotificationCenter.fileLoadFailed);\n"
                "                AndroidUtilities.runOnUIThread(timeoutHolder[0], org.colgram.core.ColgramFreePremiumStickers.DOWNLOAD_WAIT_TIMEOUT_MS);\n"
                "                try {\n"
                "                    fileLoader.loadFile(stickerLoc, parentObject, null, FileLoader.PRIORITY_HIGH, 1);\n"
                "                } catch (Throwable e) {\n"
                "                    FileLog.e(e);\n"
                "                    finishAsync.run();\n"
                "                    return;\n"
                "                }\n"
                "                Utilities.globalQueue.postRunnable(() -> {\n"
                "                    File readyNow = colgramResolveExistingStickerFile(fileLoader, document);\n"
                "                    if (readyNow != null) {\n"
                "                        AndroidUtilities.runOnUIThread(finishAsync);\n"
                "                    }\n"
                "                });\n"
                "            });"
            ),
            "SendMessagesHelper.java harden free Premium sticker observer & loadFile (CG36 v2)",
            marker="COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V2 = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "            int size = org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE;\n"
                    "            int[] candidates = org.colgram.core.ColgramFreePremiumStickers.candidateFrameIndices(lottie.getFrameCount());\n"
                    "            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);\n"
                    "            int lastValidFrame = -1;\n"
                    "            for (int i = 0; i < candidates.length; i++) {\n"
                    "                int rc = lottie.getFrame(candidates[i], bmp, true);\n"
                    "                if (rc >= 0) {\n"
                    "                    lastValidFrame = candidates[i];\n"
                    "                    if (colgramBitmapHasVisiblePixels(bmp)) {\n"
                    "                        return bmp;\n"
                    "                    }\n"
                    "                }\n"
                    "            }\n"
                    "            if (lastValidFrame >= 0) {\n"
                    "                lottie.getFrame(lastValidFrame, bmp, true);\n"
                    "                return bmp;\n"
                    "            }\n"
                    "            bmp.recycle();\n"
                    "            return null;"
                ),
            ],
            (
                "            int size = org.colgram.core.ColgramFreePremiumStickers.MAX_STICKER_SIDE;\n"
                "            int[] candidates = org.colgram.core.ColgramFreePremiumStickers.candidateFrameIndices(lottie.getFrameCount());\n"
                "            Bitmap bmp = null;\n"
                "            try {\n"
                "                bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);\n"
                "                int lastValidFrame = -1;\n"
                "                for (int i = 0; i < candidates.length; i++) {\n"
                "                    int rc = lottie.getFrame(candidates[i], bmp, true);\n"
                "                    if (rc >= 0) {\n"
                "                        lastValidFrame = candidates[i];\n"
                "                        if (colgramBitmapHasVisiblePixels(bmp)) {\n"
                "                            return bmp;\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "                if (lastValidFrame >= 0) {\n"
                "                    lottie.getFrame(lastValidFrame, bmp, true);\n"
                "                    return bmp;\n"
                "                }\n"
                "                bmp.recycle();\n"
                "                return null;\n"
                "            } catch (Throwable inner) {\n"
                "                if (bmp != null && !bmp.isRecycled()) {\n"
                "                    bmp.recycle();\n"
                "                }\n"
                "                throw inner;\n"
                "            }"
            ),
            "SendMessagesHelper.java recycle TGS bitmap on exception (CG36 v2)",
            marker="COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V2 = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                "    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE = 1\n",
            ],
            (
                "    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE = 1\n"
                "    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V2 = 1\n"
            ),
            "SendMessagesHelper.java stamp CG36 v2 sticker pipeline marker",
            marker="COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V2 = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 1c. Upgrade existing V1/V2 free-premium-sticker pipeline in-place to V3 (animated VP9 WEBM + TL_messages_uploadMedia)
    cur_norm, cur_eol = _read_norm(path)
    if (
        "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE = 1" in cur_norm
        and "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V4 = 1" not in cur_norm
    ):
        v_start = cur_norm.find("    // COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE = 1\n")
        v_end = cur_norm.find("    private static File colgramResolveExistingStickerFile(", v_start if v_start >= 0 else 0)
        if v_start >= 0 and v_end > v_start:
            new_v3_block = _SEND_MESSAGES_HELPER_PIPELINE.split(
                "    private static File colgramResolveExistingStickerFile(", 1
            )[0]
            if eol_patch_fn is not None:
                changed |= bool(eol_patch_fn(
                    path,
                    cur_norm[v_start:v_end],
                    new_v3_block,
                    "SendMessagesHelper.java upgrade free Premium stickers to V4 single-flight animated VP9 WEBM + TL_messages_uploadMedia (CG84.1)",
                ))
            else:
                changed |= _write_if_changed(path, cur_norm, cur_norm[:v_start] + new_v3_block + cur_norm[v_end:], cur_eol)

    # 2. Safety guard in sendMessage(SendMessageParams) preserving effect_id for direct callers
    changed |= _patch_variants(
        path,
        [
            (
                "        final SendMessageChatArguments sendMessageChatArguments = sendMessageParams.sendMessageChatArguments != null ?\n"
                "                sendMessageParams.sendMessageChatArguments : SendMessageChatArguments.EMPTY;"
            ),
        ],
        (
            "        // COLGRAM_CG36_FREE_PREM_SEND_PARAMS_GUARD = 1\n"
            "        if (sendMessageParams != null\n"
            "                && sendMessageParams.retryMessageObject == null\n"
            "                && sendMessageParams.document != null\n"
            "                && sendMessageParams.document.access_hash != 0L\n"
            "                && colgramTrySendFreePremiumSticker(\n"
            "                        sendMessageParams.document,\n"
            "                        sendMessageParams.params != null ? sendMessageParams.params.get(\"query\") : null,\n"
            "                        sendMessageParams.peer,\n"
            "                        sendMessageParams.caption,\n"
            "                        sendMessageParams.videoEditedInfo,\n"
            "                        sendMessageParams.replyToMsg,\n"
            "                        sendMessageParams.replyToTopMsg,\n"
            "                        sendMessageParams.replyToStoryItem,\n"
            "                        sendMessageParams.replyQuote,\n"
            "                        sendMessageParams.sendAnimationData,\n"
            "                        sendMessageParams.notify,\n"
            "                        sendMessageParams.scheduleDate,\n"
            "                        sendMessageParams.scheduleRepeatPeriod,\n"
            "                        sendMessageParams.updateStickersOrder,\n"
            "                        sendMessageParams.parentObject,\n"
            "                        sendMessageParams.sendMessageChatArguments,\n"
            "                        sendMessageParams.payStars,\n"
            "                        sendMessageParams.monoForumPeer,\n"
            "                        sendMessageParams.suggestionParams,\n"
            "                        sendMessageParams.invert_media,\n"
            "                        sendMessageParams.effect_id)) {\n"
            "            return;\n"
            "        }\n"
            "        final SendMessageChatArguments sendMessageChatArguments = sendMessageParams.sendMessageChatArguments != null ?\n"
            "                sendMessageParams.sendMessageChatArguments : SendMessageChatArguments.EMPTY;"
        ),
        "SendMessagesHelper.java guard direct SendMessageParams Premium sticker sends (CG36)",
        marker="COLGRAM_CG36_FREE_PREM_SEND_PARAMS_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def apply_cg36_free_premium_stickers_patches(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False
    changed |= _patch_emoji_view(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_content_preview_viewer(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_stickers_alert(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_sticker_cells(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_mentions_adapter(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_send_messages_helper(repo_path, eol_patch_fn=eol_patch_fn)
    return changed


apply = apply_cg36_free_premium_stickers_patches

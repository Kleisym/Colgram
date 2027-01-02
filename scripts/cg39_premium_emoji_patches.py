# -*- coding: utf-8 -*-
"""CG39 Grand Finale: FakeChat Premium Custom Emojis + Custom Emoji Reactions & Max Free Local Premium.

Unlocks all upstream Telegram Premium gates inside FakeChat (`ColgramFakeChatActivity`) and
adds safe, 100% client-side Telegram Premium enhancements without risking server-side
`400 PREMIUM_ACCOUNT_REQUIRED` errors:

1. EmojiView.java (7 FakeChat custom emoji gates):
   - Upgrades `allowEmojisForNonPremium(boolean)` so enabling it refreshes `featuredEmojiSets`,
     re-runs `processEmoji(true)` / `updateRows()` / `notifyDataSetChanged(true)`, refreshes
     `emojiTabs.updateEmojiPacks(getEmojipacks())` (removing `PremiumLockIconView`), updates
     `EmojiPackHeader` buttons, and signals `DiffUtil.areContentsTheSame` on flag change.
   - Fixes `EmojiGridAdapter.onBindViewHolder` to honor `|| allowEmojisForNonPremium`.
   - Fixes `EmojiTabsStrip.doIncludeFeatured()` to honor `|| allowEmojisForNonPremium`.
   - Fixes `EmojiGridAdapter` pack-header divider to honor `&& !allowEmojisForNonPremium`.
   - Fixes `SearchField` category bar to honor `|| allowEmojisForNonPremium || fragment instanceof ColgramFakeChatActivity`.
   - Fixes `EmojiSearchAdapter` suggestions & pack search to honor `|| allowEmojisForNonPremium`.
   - Fixes `ContentPreviewViewer` `needSend(CONTENT_TYPE_EMOJI)` & `sendEmoji` so FakeChat can
     long-press send custom emojis without `ChatActivity` + `isPremium()` rejection.
2. CustomEmojiReactionsWindow.java, SelectAnimatedEmojiDialog.java, ReactionsContainerLayout.java:
   - Unlocks Custom Emoji Reactions whenever `baseFragment` / `fragment` is `ColgramFakeChatActivity`,
     calls `selectAnimatedEmojiDialog.setColgramAllowNonPremium(true)`, honors `colgramAllowNonPremium`
     in long-press & pack headers, and preserves custom emoji reactions in `ReactionsContainerLayout`.
3. ChatActivity.java (anchors strictly disjoint from Bypass/Channel patches):
   - Unlocks instant 1-tap "Translate Entire Chat" bar when `ColgramPremiumConfig.isLocalTranslatorEnabled()`.
   - Suppresses `PremiumSpeedPromo` (>=150MB files) when `hidePremiumUpsells && downloadSpeedBoost`.
   - Suppresses voice-transcribe Premium upsell hint when `hidePremiumUpsells && localVoiceTranscribe`.
4. DialogsActivity.java:
   - Suppresses `PREMIUM_RESTORE`, `PREMIUM_CHRISTMAS`, `PREMIUM_UPGRADE`, `PREMIUM_ANNUAL`,
     and download-speed promo pill when `ColgramPremiumConfig.isHidePremiumUpsellsEnabled()`.
5. PeerStoriesView.java:
   - Replaces padlock icon (`msg_stealth_locked`) with unlocked `msg_stories_stealth2` icon +
     direct 1-tap toggle for Colgram Ghost Stories (`ColgramConfig.isStealthStoriesEnabled()`).

Strictly 2-pass idempotent, EOL-preserving, and preserves all upstream Colgram patcher markers.
"""
from __future__ import annotations

import os
import pathlib
from typing import Callable, Optional, Sequence, Tuple, Union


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
    marker_hit = (
        any(m and m.replace("\r\n", "\n") in norm for m in marker)
        if isinstance(marker, (tuple, list))
        else bool(marker and marker.replace("\r\n", "\n") in norm)
    )
    if marker_hit or (new_norm and new_norm in norm):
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
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(path, anchors[0].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg39_premium_emoji_patches: missing anchor for {label} in {path}")


def _patch_emoji_view(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "EmojiView.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # 1a. Upgrade allowEmojisForNonPremium(boolean) to populate featuredEmojiSets, refresh rows, tabs, and headers
    changed |= _patch_variants(
        path,
        [
            (
                "    private boolean allowEmojisForNonPremium;\n"
                "    public void allowEmojisForNonPremium(boolean allow) {\n"
                "        allowEmojisForNonPremium = allow;\n"
                "    }"
            ),
        ],
        (
            "    // COLGRAM_CG39_EMOJI_ALLOW_NON_PREMIUM_REFRESH = 1\n"
            "    private boolean allowEmojisForNonPremium;\n"
            "    public void allowEmojisForNonPremium(boolean allow) {\n"
            "        boolean changed = allowEmojisForNonPremium != allow;\n"
            "        allowEmojisForNonPremium = allow;\n"
            "        if (allow && (changed || featuredEmojiSets.isEmpty())) {\n"
            "            try {\n"
            "                final MediaDataController mdc = MediaDataController.getInstance(currentAccount);\n"
            "                if (mdc != null) {\n"
            "                    mdc.checkFeaturedEmoji();\n"
            "                    ArrayList<TLRPC.StickerSetCovered> featured = mdc.getFeaturedEmojiSets();\n"
            "                    featuredEmojiSets.clear();\n"
            "                    if (featured != null) {\n"
            "                        for (int a = 0, N = featured.size(); a < N; a++) {\n"
            "                            TLRPC.StickerSetCovered set = featured.get(a);\n"
            "                            if (set != null && set.set != null && (!mdc.isStickerPackInstalled(set.set.id) || installedEmojiSets.contains(set.set.id))) {\n"
            "                                featuredEmojiSets.add(set);\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            } catch (Throwable ignored) {}\n"
            "            if (emojiAdapter != null) {\n"
            "                if (frozen) {\n"
            "                    emojiAdapter.processEmoji(true);\n"
            "                    emojiAdapter.updateRows();\n"
            "                } else {\n"
            "                    emojiAdapter.notifyDataSetChanged(true);\n"
            "                }\n"
            "            }\n"
            "            if (emojiTabs != null) {\n"
            "                emojiTabs.updateEmojiPacks(getEmojipacks());\n"
            "            }\n"
            "            if (emojiGridView != null) {\n"
            "                for (int i = 0, n = emojiGridView.getChildCount(); i < n; i++) {\n"
            "                    View child = emojiGridView.getChildAt(i);\n"
            "                    if (child instanceof EmojiPackHeader) {\n"
            "                        ((EmojiPackHeader) child).updateState(false);\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "EmojiView.java upgrade allowEmojisForNonPremium to refresh featured sets, rows, tabs, and headers (CG39)",
        marker="COLGRAM_CG39_EMOJI_ALLOW_NON_PREMIUM_REFRESH = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 1b. Reflect allowEmojisForNonPremium changes in EmojiGridAdapter DiffUtil.areContentsTheSame
    changed |= _patch_variants(
        path,
        [
            (
                "        public void notifyDataSetChanged(boolean updateEmojipack) {\n"
                "            if (frozen) {\n"
                "                return;\n"
                "            }\n"
                "            ArrayList<Integer> prevRowHashCodes = new ArrayList<>(rowHashCodes);\n"
                "\n"
                "            final MediaDataController mediaDataController = MediaDataController.getInstance(currentAccount);\n"
                "            ArrayList<TLRPC.StickerSetCovered> featured = mediaDataController.getFeaturedEmojiSets();\n"
                "            featuredEmojiSets.clear();\n"
                "            for (int a = 0, N = featured.size(); a < N; a++) {\n"
                "                TLRPC.StickerSetCovered set = featured.get(a);\n"
                "                if (!mediaDataController.isStickerPackInstalled(set.set.id) || installedEmojiSets.contains(set.set.id)) {\n"
                "                    featuredEmojiSets.add(set);\n"
                "                }\n"
                "            }\n"
                "\n"
                "            processEmoji(updateEmojipack);\n"
                "            updateRows();\n"
                "            if (trendingEmojiAdapter != null) {\n"
                "                trendingEmojiAdapter.notifyDataSetChanged();\n"
                "            }\n"
                "//            super.notifyDataSetChanged();\n"
                "\n"
                "            DiffUtil.calculateDiff(new DiffUtil.Callback() {\n"
                "                @Override\n"
                "                public int getOldListSize() {\n"
                "                    return prevRowHashCodes.size();\n"
                "                }\n"
                "\n"
                "                @Override\n"
                "                public int getNewListSize() {\n"
                "                    return rowHashCodes.size();\n"
                "                }\n"
                "\n"
                "                @Override\n"
                "                public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {\n"
                "                    return prevRowHashCodes.get(oldItemPosition).equals(rowHashCodes.get(newItemPosition));\n"
                "                }\n"
                "\n"
                "                @Override\n"
                "                public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {\n"
                "                    return true;\n"
                "                }\n"
                "            }, false).dispatchUpdatesTo(this);\n"
                "        }"
            ),
        ],
        (
            "        // COLGRAM_CG39_EMOJI_DIFF_CONTENTS_REFRESH = 1\n"
            "        private boolean colgramLastDiffAllowNonPremium;\n"
            "        public void notifyDataSetChanged(boolean updateEmojipack) {\n"
            "            if (frozen) {\n"
            "                return;\n"
            "            }\n"
            "            final boolean colgramAllowChanged = colgramLastDiffAllowNonPremium != allowEmojisForNonPremium;\n"
            "            colgramLastDiffAllowNonPremium = allowEmojisForNonPremium;\n"
            "            ArrayList<Integer> prevRowHashCodes = new ArrayList<>(rowHashCodes);\n"
            "\n"
            "            final MediaDataController mediaDataController = MediaDataController.getInstance(currentAccount);\n"
            "            ArrayList<TLRPC.StickerSetCovered> featured = mediaDataController.getFeaturedEmojiSets();\n"
            "            featuredEmojiSets.clear();\n"
            "            for (int a = 0, N = featured.size(); a < N; a++) {\n"
            "                TLRPC.StickerSetCovered set = featured.get(a);\n"
            "                if (!mediaDataController.isStickerPackInstalled(set.set.id) || installedEmojiSets.contains(set.set.id)) {\n"
            "                    featuredEmojiSets.add(set);\n"
            "                }\n"
            "            }\n"
            "\n"
            "            processEmoji(updateEmojipack);\n"
            "            updateRows();\n"
            "            if (trendingEmojiAdapter != null) {\n"
            "                trendingEmojiAdapter.notifyDataSetChanged();\n"
            "            }\n"
            "//            super.notifyDataSetChanged();\n"
            "\n"
            "            DiffUtil.calculateDiff(new DiffUtil.Callback() {\n"
            "                @Override\n"
            "                public int getOldListSize() {\n"
            "                    return prevRowHashCodes.size();\n"
            "                }\n"
            "\n"
            "                @Override\n"
            "                public int getNewListSize() {\n"
            "                    return rowHashCodes.size();\n"
            "                }\n"
            "\n"
            "                @Override\n"
            "                public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {\n"
            "                    return prevRowHashCodes.get(oldItemPosition).equals(rowHashCodes.get(newItemPosition));\n"
            "                }\n"
            "\n"
            "                @Override\n"
            "                public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {\n"
            "                    return !colgramAllowChanged;\n"
            "                }\n"
            "            }, false).dispatchUpdatesTo(this);\n"
            "        }"
        ),
        "EmojiView.java DiffUtil.areContentsTheSame reflects allowEmojisForNonPremium change (CG39)",
        marker="COLGRAM_CG39_EMOJI_DIFF_CONTENTS_REFRESH = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. EmojiGridAdapter.onBindViewHolder honors allowEmojisForNonPremium
    changed |= _patch_variants(
        path,
        [
            (
                "                        if (code == null) {\n"
                "                            final boolean isPremium = UserConfig.getInstance(currentAccount).isPremium();\n"
                "                            final int maxlen = emojiLayoutManager.getSpanCount() * 3;"
            ),
        ],
        (
            "                        if (code == null) {\n"
            "                            // COLGRAM_CG39_EMOJI_BIND_ALLOW_NON_PREMIUM = 1\n"
            "                            final boolean isPremium = UserConfig.getInstance(currentAccount).isPremium() || allowEmojisForNonPremium;\n"
            "                            final int maxlen = emojiLayoutManager.getSpanCount() * 3;"
        ),
        "EmojiView.java EmojiGridAdapter.onBindViewHolder honors allowEmojisForNonPremium (CG39)",
        marker="COLGRAM_CG39_EMOJI_BIND_ALLOW_NON_PREMIUM = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. EmojiTabsStrip.doIncludeFeatured() honors allowEmojisForNonPremium
    changed |= _patch_variants(
        path,
        [
            (
                "            @Override\n"
                "            protected boolean doIncludeFeatured() {\n"
                "                return !(featuredEmojiSets.size() > 0 && featuredEmojiSets.get(0).set != null && MessagesController.getEmojiSettings(currentAccount).getLong(\"emoji_featured_hidden\", 0) != featuredEmojiSets.get(0).set.id && UserConfig.getInstance(UserConfig.selectedAccount).isPremium());\n"
                "            }"
            ),
        ],
        (
            "            @Override\n"
            "            protected boolean doIncludeFeatured() {\n"
            "                // COLGRAM_CG39_EMOJI_TABS_INCLUDE_FEATURED = 1\n"
            "                return !(featuredEmojiSets.size() > 0 && featuredEmojiSets.get(0).set != null && MessagesController.getEmojiSettings(currentAccount).getLong(\"emoji_featured_hidden\", 0) != featuredEmojiSets.get(0).set.id && (UserConfig.getInstance(UserConfig.selectedAccount).isPremium() || allowEmojisForNonPremium));\n"
            "            }"
        ),
        "EmojiView.java EmojiTabsStrip.doIncludeFeatured honors allowEmojisForNonPremium (CG39)",
        marker="COLGRAM_CG39_EMOJI_TABS_INCLUDE_FEATURED = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. EmojiGridAdapter pack-header divider honors allowEmojisForNonPremium
    changed |= _patch_variants(
        path,
        [
            (
                "                    EmojiPack before = a - 1 >= 0 ? emojipacksProcessed.get(a - 1) : null;\n"
                "                    boolean divider = pack2 != null && pack2.featured && !(before != null && !before.free && before.installed && !UserConfig.getInstance(currentAccount).isPremium());"
            ),
        ],
        (
            "                    EmojiPack before = a - 1 >= 0 ? emojipacksProcessed.get(a - 1) : null;\n"
            "                    // COLGRAM_CG39_EMOJI_PACK_HEADER_DIVIDER = 1\n"
            "                    boolean divider = pack2 != null && pack2.featured && !(before != null && !before.free && before.installed && !UserConfig.getInstance(currentAccount).isPremium() && !allowEmojisForNonPremium);"
        ),
        "EmojiView.java EmojiGridAdapter pack-header divider honors allowEmojisForNonPremium (CG39)",
        marker="COLGRAM_CG39_EMOJI_PACK_HEADER_DIVIDER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 5. SearchField category bar honors allowEmojisForNonPremium / ColgramFakeChatActivity
    # Preserves cg28_privacy_protocol_patches.py marker verbatim!
    changed |= _patch_variants(
        path,
        [
            (
                "            TLRPC.User colgramCurUser = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n"
                "            boolean colgramBotAccount = colgramCurUser != null && colgramCurUser.bot;\n"
                "            if (!colgramBotAccount && (type != 1 || allowAnimatedEmoji && UserConfig.getInstance(EmojiView.this.currentAccount).isPremium())) {"
            ),
            (
                "            if (type != 1 || allowAnimatedEmoji && UserConfig.getInstance(EmojiView.this.currentAccount).isPremium()) {"
            ),
        ],
        (
            "            TLRPC.User colgramCurUser = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n"
            "            boolean colgramBotAccount = colgramCurUser != null && colgramCurUser.bot;\n"
            "            // COLGRAM_CG39_EMOJI_SEARCH_CATEGORIES = 1\n"
            "            if (!colgramBotAccount && (type != 1 || allowAnimatedEmoji && (UserConfig.getInstance(EmojiView.this.currentAccount).isPremium() || allowEmojisForNonPremium || fragment instanceof org.telegram.ui.ColgramFakeChatActivity))) {"
        ),
        "EmojiView.java SearchField category bar honors allowEmojisForNonPremium and ColgramFakeChatActivity (CG39)",
        marker="COLGRAM_CG39_EMOJI_SEARCH_CATEGORIES = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 6. EmojiSearchAdapter honors allowEmojisForNonPremium
    changed |= _patch_variants(
        path,
        [
            (
                "                                        }, null, SharedConfig.suggestAnimatedEmoji || UserConfig.getInstance(currentAccount).isPremium(), false, true, 25);\n"
                "                                },\n"
                "                                next -> {\n"
                "                                    if (SharedConfig.suggestAnimatedEmoji || UserConfig.getInstance(currentAccount).isPremium()) {"
            ),
        ],
        (
            "                                        // COLGRAM_CG39_EMOJI_SEARCH_ADAPTER = 1\n"
            "                                        }, null, SharedConfig.suggestAnimatedEmoji || UserConfig.getInstance(currentAccount).isPremium() || allowEmojisForNonPremium, false, true, 25);\n"
            "                                },\n"
            "                                next -> {\n"
            "                                    if (SharedConfig.suggestAnimatedEmoji || UserConfig.getInstance(currentAccount).isPremium() || allowEmojisForNonPremium) {"
        ),
        "EmojiView.java EmojiSearchAdapter honors allowEmojisForNonPremium (CG39)",
        marker="COLGRAM_CG39_EMOJI_SEARCH_ADAPTER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 7a. ContentPreviewViewer sendEmoji supports FakeChat & allowEmojisForNonPremium
    changed |= _patch_variants(
        path,
        [
            (
                "        @Override\n"
                "        public void sendEmoji(TLRPC.Document emoji) {\n"
                "            if (fragment instanceof ChatActivity) {\n"
                "                ((ChatActivity) fragment).sendAnimatedEmoji(emoji, true, 0);\n"
                "            }\n"
                "        }"
            ),
        ],
        (
            "        @Override\n"
            "        public void sendEmoji(TLRPC.Document emoji) {\n"
            "            // COLGRAM_CG39_EMOJI_PREVIEW_SEND = 1\n"
            "            if (fragment instanceof ChatActivity) {\n"
            "                ((ChatActivity) fragment).sendAnimatedEmoji(emoji, true, 0);\n"
            "            } else if (allowEmojisForNonPremium && emoji != null) {\n"
            "                AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).putDocument(emoji);\n"
            "                addEmojiToRecent(\"animated_\" + emoji.id);\n"
            "                if (fragment instanceof org.telegram.ui.ColgramFakeChatActivity) {\n"
            "                    ((org.telegram.ui.ColgramFakeChatActivity) fragment).sendCustomEmojiDirect(emoji);\n"
            "                } else if (delegate != null) {\n"
            "                    delegate.onCustomEmojiSelected(emoji.id, emoji, MessageObject.findAnimatedEmojiEmoticon(emoji), false);\n"
            "                }\n"
            "            }\n"
            "        }"
        ),
        "EmojiView.java ContentPreviewViewer sendEmoji unlocks FakeChat custom emoji send (CG39)",
        marker="COLGRAM_CG39_EMOJI_PREVIEW_SEND = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 7b. ContentPreviewViewer needSend supports FakeChat & allowEmojisForNonPremium
    # Preserves cg28_privacy_protocol_patches.py marker verbatim!
    changed |= _patch_variants(
        path,
        [
            (
                "        @Override\n"
                "        public boolean needSend(int contentType) {\n"
                "            if (contentType == ContentPreviewViewer.CONTENT_TYPE_EMOJI) {\n"
                "                TLRPC.User selfU = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n"
                "                boolean botSelf = selfU != null && selfU.bot;\n"
                "                return fragment instanceof ChatActivity && ((ChatActivity) fragment).canSendMessage() && (UserConfig.getInstance(EmojiView.this.currentAccount).isPremium() || botSelf || ((ChatActivity) fragment).getCurrentUser() != null && UserObject.isUserSelf(((ChatActivity) fragment).getCurrentUser()));\n"
                "            }\n"
                "            return true;\n"
                "        }"
            ),
        ],
        (
            "        @Override\n"
            "        public boolean needSend(int contentType) {\n"
            "            if (contentType == ContentPreviewViewer.CONTENT_TYPE_EMOJI) {\n"
            "                TLRPC.User selfU = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n"
            "                boolean botSelf = selfU != null && selfU.bot;\n"
            "                // COLGRAM_CG39_EMOJI_PREVIEW_NEED_SEND = 1\n"
            "                if (allowEmojisForNonPremium && (fragment instanceof org.telegram.ui.ColgramFakeChatActivity || delegate != null)) {\n"
            "                    return true;\n"
            "                }\n"
            "                return fragment instanceof ChatActivity && ((ChatActivity) fragment).canSendMessage() && (UserConfig.getInstance(EmojiView.this.currentAccount).isPremium() || botSelf || ((ChatActivity) fragment).getCurrentUser() != null && UserObject.isUserSelf(((ChatActivity) fragment).getCurrentUser()));\n"
            "            }\n"
            "            return true;\n"
            "        }"
        ),
        "EmojiView.java ContentPreviewViewer needSend unlocks FakeChat custom emoji send (CG39)",
        marker="COLGRAM_CG39_EMOJI_PREVIEW_NEED_SEND = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_custom_emoji_reactions_window(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "Reactions",
        "CustomEmojiReactionsWindow.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # 8a. Unlock onEmojiSelected for ColgramFakeChatActivity (preserves ui_premium_patches.py marker verbatim)
    changed |= _patch_variants(
        path,
        [
            (
                "                boolean colgramSavedTagsFree = reactionsContainerLayout.getWindowType() == SelectAnimatedEmojiDialog.TYPE_TAGS\n"
                "                        && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
                "                if (baseFragment != null && !reactionsContainerLayout.channelReactions && reactionsContainerLayout.getWindowType() != SelectAnimatedEmojiDialog.TYPE_STICKER_SET_EMOJI && !colgramSavedTagsFree && !UserConfig.getInstance(baseFragment.getCurrentAccount()).isPremium()) {"
            ),
        ],
        (
            "                // COLGRAM_CG39_FAKECHAT_REACTION_SELECT = 1\n"
            "                boolean colgramSavedTagsFree = reactionsContainerLayout.getWindowType() == SelectAnimatedEmojiDialog.TYPE_TAGS\n"
            "                        && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
            "                boolean colgramFakeChatFree = baseFragment instanceof org.telegram.ui.ColgramFakeChatActivity;\n"
            "                if (baseFragment != null && !reactionsContainerLayout.channelReactions && reactionsContainerLayout.getWindowType() != SelectAnimatedEmojiDialog.TYPE_STICKER_SET_EMOJI && !colgramSavedTagsFree && !colgramFakeChatFree && !UserConfig.getInstance(baseFragment.getCurrentAccount()).isPremium()) {"
        ),
        "CustomEmojiReactionsWindow.java unlock FakeChat custom emoji reaction selection (CG39)",
        marker="COLGRAM_CG39_FAKECHAT_REACTION_SELECT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8b. Call selectAnimatedEmojiDialog.setColgramAllowNonPremium(true) for ColgramFakeChatActivity
    changed |= _patch_variants(
        path,
        [
            (
                "            @Override\n"
                "            protected void invalidateParent() {\n"
                "                containerView.invalidate();\n"
                "            }\n"
                "        };\n"
                "        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {"
            ),
        ],
        (
            "            @Override\n"
            "            protected void invalidateParent() {\n"
            "                containerView.invalidate();\n"
            "            }\n"
            "        };\n"
            "        // COLGRAM_CG39_FAKECHAT_REACTION_DIALOG_UNLOCK = 1\n"
            "        if (baseFragment instanceof org.telegram.ui.ColgramFakeChatActivity) {\n"
            "            selectAnimatedEmojiDialog.setColgramAllowNonPremium(true);\n"
            "        }\n"
            "        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {"
        ),
        "CustomEmojiReactionsWindow.java setColgramAllowNonPremium(true) for FakeChat (CG39)",
        marker="COLGRAM_CG39_FAKECHAT_REACTION_DIALOG_UNLOCK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_select_animated_emoji_dialog(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "SelectAnimatedEmojiDialog.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # 8c-1. Upgrade setColgramAllowNonPremium to refresh tabs/adapter (preserves cg28_local_profile_patches marker)
    changed |= _patch_variants(
        path,
        [
            (
                "    public boolean colgramAllowNonPremium;\n"
                "    public SelectAnimatedEmojiDialog setColgramAllowNonPremium(boolean allow) {\n"
                "        this.colgramAllowNonPremium = allow;\n"
                "        return this;\n"
                "    }"
            ),
        ],
        (
            "    // COLGRAM_CG39_SELECT_DIALOG_NON_PREMIUM_REFRESH = 1\n"
            "    public boolean colgramAllowNonPremium;\n"
            "    public SelectAnimatedEmojiDialog setColgramAllowNonPremium(boolean allow) {\n"
            "        boolean changed = this.colgramAllowNonPremium != allow;\n"
            "        this.colgramAllowNonPremium = allow;\n"
            "        if (changed && emojiTabs != null) {\n"
            "            emojiTabs.updateEmojiPacks(packs);\n"
            "            if (adapter != null) {\n"
            "                adapter.notifyDataSetChanged();\n"
            "            }\n"
            "        }\n"
            "        return this;\n"
            "    }"
        ),
        "SelectAnimatedEmojiDialog.java refresh tabs/adapter in setColgramAllowNonPremium (CG39)",
        marker="COLGRAM_CG39_SELECT_DIALOG_NON_PREMIUM_REFRESH = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8c-2. Auto-enable colgramAllowNonPremium in constructor for ColgramFakeChatActivity
    changed |= _patch_variants(
        path,
        [
            (
                "        this.includeEmpty = includeEmpty;\n"
                "        this.baseFragment = baseFragment;"
            ),
        ],
        (
            "        this.includeEmpty = includeEmpty;\n"
            "        this.baseFragment = baseFragment;\n"
            "        // COLGRAM_CG39_SELECT_DIALOG_FAKECHAT_CTOR = 1\n"
            "        if (baseFragment instanceof org.telegram.ui.ColgramFakeChatActivity) {\n"
            "            this.colgramAllowNonPremium = true;\n"
            "        }"
        ),
        "SelectAnimatedEmojiDialog.java constructor auto-unlocks ColgramFakeChatActivity (CG39)",
        marker="COLGRAM_CG39_SELECT_DIALOG_FAKECHAT_CTOR = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8d. Long-press custom emoji reaction honors colgramAllowNonPremium (:984)
    changed |= _patch_variants(
        path,
        [
            (
                "                    ImageViewEmoji imageViewEmoji = (ImageViewEmoji) view;\n"
                "                    if (!imageViewEmoji.isDefaultReaction && !UserConfig.getInstance(currentAccount).isPremium()) {"
            ),
        ],
        (
            "                    ImageViewEmoji imageViewEmoji = (ImageViewEmoji) view;\n"
            "                    // COLGRAM_CG39_SELECT_DIALOG_LONGPRESS_UNLOCK = 1\n"
            "                    if (!imageViewEmoji.isDefaultReaction && !colgramAllowNonPremium && !UserConfig.getInstance(currentAccount).isPremium()) {"
        ),
        "SelectAnimatedEmojiDialog.java long-press custom emoji reaction honors colgramAllowNonPremium (CG39)",
        marker="COLGRAM_CG39_SELECT_DIALOG_LONGPRESS_UNLOCK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8e. Pack header lock honors colgramAllowNonPremium (:2635-2636)
    # Preserves ui_premium_patches.py marker verbatim!
    changed |= _patch_variants(
        path,
        [
            (
                "                    if (type != TYPE_SET_REPLY_ICON && type != TYPE_SET_REPLY_ICON_BOTTOM && type != TYPE_CHAT_REACTIONS && !(type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n"
                "                        lock = !pack.free && !UserConfig.getInstance(currentAccount).isPremium();\n"
                "                    }"
            ),
        ],
        (
            "                    // COLGRAM_CG39_SELECT_DIALOG_HEADER_UNLOCK = 1\n"
            "                    if (type != TYPE_SET_REPLY_ICON && type != TYPE_SET_REPLY_ICON_BOTTOM && type != TYPE_CHAT_REACTIONS && !(type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n"
            "                        lock = !pack.free && !colgramAllowNonPremium && !UserConfig.getInstance(currentAccount).isPremium();\n"
            "                    }"
        ),
        "SelectAnimatedEmojiDialog.java pack header lock honors colgramAllowNonPremium (CG39)",
        marker="COLGRAM_CG39_SELECT_DIALOG_HEADER_UNLOCK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_reactions_container_layout(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "ReactionsContainerLayout.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # 8f. Keep custom emoji reactions in topReactions for ColgramFakeChatActivity (:1440)
    changed |= _patch_variants(
        path,
        [
            (
                "            for (int i = 0; i < topReactions.size(); i++) {\n"
                "                ReactionsLayoutInBubble.VisibleReaction visibleReaction = ReactionsLayoutInBubble.VisibleReaction.fromTL(topReactions.get(i));\n"
                "                if (!hashSet.contains(visibleReaction) && (type == TYPE_TAGS || UserConfig.getInstance(currentAccount).isPremium() || visibleReaction.documentId == 0)) {"
            ),
        ],
        (
            "            for (int i = 0; i < topReactions.size(); i++) {\n"
            "                ReactionsLayoutInBubble.VisibleReaction visibleReaction = ReactionsLayoutInBubble.VisibleReaction.fromTL(topReactions.get(i));\n"
            "                // COLGRAM_CG39_FAKECHAT_TOP_REACTIONS = 1\n"
            "                if (!hashSet.contains(visibleReaction) && (type == TYPE_TAGS || UserConfig.getInstance(currentAccount).isPremium() || fragment instanceof org.telegram.ui.ColgramFakeChatActivity || visibleReaction.documentId == 0)) {"
        ),
        "ReactionsContainerLayout.java keep custom emoji reactions for FakeChat (CG39)",
        marker="COLGRAM_CG39_FAKECHAT_TOP_REACTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8g. Do not lock premium reactions in ColgramFakeChatActivity (:1475)
    # Preserves ui_premium_patches.py marker verbatim!
    changed |= _patch_variants(
        path,
        [
            (
                "    private void checkPremiumReactions(List<TLRPC.TL_availableReaction> reactions) {\n"
                "        premiumLockedReactions.clear();\n"
                "        if (UserConfig.getInstance(currentAccount).isPremium() || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "    private void checkPremiumReactions(List<TLRPC.TL_availableReaction> reactions) {\n"
            "        premiumLockedReactions.clear();\n"
            "        // COLGRAM_CG39_FAKECHAT_CHECK_PREMIUM_REACTIONS = 1\n"
            "        if (UserConfig.getInstance(currentAccount).isPremium() || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) || fragment instanceof org.telegram.ui.ColgramFakeChatActivity) {\n"
            "            return;\n"
            "        }"
        ),
        "ReactionsContainerLayout.java unlock premium reactions in FakeChat (CG39)",
        marker="COLGRAM_CG39_FAKECHAT_CHECK_PREMIUM_REACTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_chat_activity(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ChatActivity.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # 9a. Unlock instant 1-tap "Translate Entire Chat" bar (:30224)
    changed |= _patch_variants(
        path,
        [
            (
                "        boolean showTranslate = (\n"
                "            getUserConfig().isPremium() || currentChat != null && currentChat.autotranslation ?\n"
                "                getMessagesController().getTranslateController().isDialogTranslatable(getDialogId()) && !getMessagesController().getTranslateController().isTranslateDialogHidden(getDialogId()) :\n"
                "                !getMessagesController().premiumFeaturesBlocked() && preferences.getInt(\"dialog_show_translate_count\" + did, 5) <= 0\n"
                "        ) || DEBUG_TOP_PANELS;"
            ),
        ],
        (
            "        // COLGRAM_CG39_INSTANT_TRANSLATE_BAR = 1\n"
            "        boolean showTranslate = (\n"
            "            getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled() || currentChat != null && currentChat.autotranslation ?\n"
            "                getMessagesController().getTranslateController().isDialogTranslatable(getDialogId()) && !getMessagesController().getTranslateController().isTranslateDialogHidden(getDialogId()) :\n"
            "                !getMessagesController().premiumFeaturesBlocked() && preferences.getInt(\"dialog_show_translate_count\" + did, 5) <= 0\n"
            "        ) || DEBUG_TOP_PANELS;"
        ),
        "ChatActivity.java unlock instant 1-tap Translate Entire Chat bar (CG39)",
        marker=("COLGRAM_CG39_INSTANT_TRANSLATE_BAR = 1", "getMessagesController().getTranslateController().hasDialogAccess(getDialogId()) ?"),
        eol_patch_fn=eol_patch_fn,
    )

    # 9b. Suppress PremiumSpeedPromo (>=150MB files) when hidePremiumUpsells && downloadSpeedBoost (:32042)
    changed |= _patch_variants(
        path,
        [
            (
                "            if (!getUserConfig().isPremium() && !getMessagesController().premiumFeaturesBlocked() && message.getDocument() != null && message.getDocument().size >= 150 * 1024 * 1024 && FileLoader.getInstance(currentAccount).isLoadingFile(FileLoader.getAttachFileName(message.getDocument())) && chatMode != MODE_SAVED) {\n"
                "                items.add(LocaleController.getString(R.string.PremiumSpeedPromo));"
            ),
        ],
        (
            "            // COLGRAM_CG39_SUPPRESS_SPEED_PROMO = 1\n"
            "            if (!getUserConfig().isPremium() && !getMessagesController().premiumFeaturesBlocked() && !(org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled() && org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) && message.getDocument() != null && message.getDocument().size >= 150 * 1024 * 1024 && FileLoader.getInstance(currentAccount).isLoadingFile(FileLoader.getAttachFileName(message.getDocument())) && chatMode != MODE_SAVED) {\n"
            "                items.add(LocaleController.getString(R.string.PremiumSpeedPromo));"
        ),
        "ChatActivity.java suppress PremiumSpeedPromo when DownloadSpeedBoost and HidePremiumUpsells are active (CG39)",
        marker="COLGRAM_CG39_SUPPRESS_SPEED_PROMO = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 9c. Suppress voice-transcribe Premium upsell hint when local STT & hidePremiumUpsells enabled (:2174)
    changed |= _patch_variants(
        path,
        [
            (
                "            if (!getMessagesController().premiumFeaturesBlocked() && getMessagesController().transcribeAudioTrialWeeklyNumber <= 0 && !getMessagesController().didPressTranscribeButtonEnough() && !getUserConfig().isPremium() && !TextUtils.isEmpty(message) && messages != null) {\n"
                "                for (int i = 1; i < Math.min(5, messages.size()); ++i) {\n"
                "                    MessageObject msg = messages.get(i);\n"
                "                    if (msg != null && !msg.isOutOwner() && (msg.isVoice() || msg.isRoundVideo()) && msg.isContentUnread()) {\n"
                "                        TranscribeButton.showOffTranscribe(msg);\n"
                "                    }\n"
                "                }\n"
                "            }"
            ),
        ],
        (
            "            // COLGRAM_CG39_SUPPRESS_VOICE_TRANSCRIBE_UPSELL = 1\n"
            "            if (!getMessagesController().premiumFeaturesBlocked() && !(org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled() && org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()) && getMessagesController().transcribeAudioTrialWeeklyNumber <= 0 && !getMessagesController().didPressTranscribeButtonEnough() && !getUserConfig().isPremium() && !TextUtils.isEmpty(message) && messages != null) {\n"
            "                for (int i = 1; i < Math.min(5, messages.size()); ++i) {\n"
            "                    MessageObject msg = messages.get(i);\n"
            "                    if (msg != null && !msg.isOutOwner() && (msg.isVoice() || msg.isRoundVideo()) && msg.isContentUnread()) {\n"
            "                        TranscribeButton.showOffTranscribe(msg);\n"
            "                    }\n"
            "                }\n"
            "            }"
        ),
        "ChatActivity.java suppress voice-transcribe Premium upsell hint when local STT is active (CG39)",
        marker="COLGRAM_CG39_SUPPRESS_VOICE_TRANSCRIBE_UPSELL = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_dialogs_activity(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DialogsActivity.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # 10a. Suppress PREMIUM_RESTORE, PREMIUM_CHRISTMAS, PREMIUM_UPGRADE, PREMIUM_ANNUAL hints (:6065, :6072, :6079)
    changed |= _patch_variants(
        path,
        [
            (
                "    public boolean isPremiumRestoreHintVisible() {\n"
                "        if (!MessagesController.getInstance(currentAccount).premiumFeaturesBlocked() && folderId == 0 && communityId == 0) {\n"
                "            return MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_RESTORE\") && !getUserConfig().isPremium() && MediaDataController.getInstance(currentAccount).getPremiumHintAnnualDiscount(false) != null;\n"
                "        }\n"
                "        return false;\n"
                "    }\n"
                "\n"
                "    public boolean isPremiumChristmasHintVisible() {\n"
                "        if (!MessagesController.getInstance(currentAccount).premiumFeaturesBlocked() && folderId == 0 && communityId == 0) {\n"
                "            return MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_CHRISTMAS\");\n"
                "        }\n"
                "        return false;\n"
                "    }\n"
                "\n"
                "    public boolean isPremiumHintVisible() {\n"
                "        if (!MessagesController.getInstance(currentAccount).premiumFeaturesBlocked() && folderId == 0 && communityId == 0) {\n"
                "            if (MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_UPGRADE\") && getUserConfig().isPremium() || MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_ANNUAL\") && !getUserConfig().isPremium()) {"
            ),
        ],
        (
            "    public boolean isPremiumRestoreHintVisible() {\n"
            "        // COLGRAM_CG39_HIDE_DIALOGS_PREMIUM_HINTS = 1\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (!MessagesController.getInstance(currentAccount).premiumFeaturesBlocked() && folderId == 0 && communityId == 0) {\n"
            "            return MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_RESTORE\") && !getUserConfig().isPremium() && MediaDataController.getInstance(currentAccount).getPremiumHintAnnualDiscount(false) != null;\n"
            "        }\n"
            "        return false;\n"
            "    }\n"
            "\n"
            "    public boolean isPremiumChristmasHintVisible() {\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (!MessagesController.getInstance(currentAccount).premiumFeaturesBlocked() && folderId == 0 && communityId == 0) {\n"
            "            return MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_CHRISTMAS\");\n"
            "        }\n"
            "        return false;\n"
            "    }\n"
            "\n"
            "    public boolean isPremiumHintVisible() {\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (!MessagesController.getInstance(currentAccount).premiumFeaturesBlocked() && folderId == 0 && communityId == 0) {\n"
            "            if (MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_UPGRADE\") && getUserConfig().isPremium() || MessagesController.getInstance(currentAccount).pendingSuggestions.contains(\"PREMIUM_ANNUAL\") && !getUserConfig().isPremium()) {"
        ),
        "DialogsActivity.java suppress PREMIUM_RESTORE/CHRISTMAS/UPGRADE/ANNUAL upsells (CG39)",
        marker="COLGRAM_CG39_HIDE_DIALOGS_PREMIUM_HINTS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 10b. Suppress download-speed promo pill in chat list (:6970)
    changed |= _patch_variants(
        path,
        [
            (
                "        boolean visible = !getUserConfig().isPremium() && !getMessagesController().premiumFeaturesBlocked() && visibleByDownload && visibleByPosition;\n"
                "        animatorSpeedButtonVisible.setValue(visible, true);"
            ),
        ],
        (
            "        // COLGRAM_CG39_HIDE_DIALOGS_SPEED_PILL = 1\n"
            "        boolean visible = !getUserConfig().isPremium() && !getMessagesController().premiumFeaturesBlocked() && !org.colgram.core.ColgramPremiumConfig.isHidePremiumUpsellsEnabled() && visibleByDownload && visibleByPosition;\n"
            "        animatorSpeedButtonVisible.setValue(visible, true);"
        ),
        "DialogsActivity.java suppress download-speed promo pill when HidePremiumUpsells is active (CG39)",
        marker="COLGRAM_CG39_HIDE_DIALOGS_SPEED_PILL = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_peer_stories_view(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Stories", "PeerStoriesView.java",
    )
    if not os.path.isfile(path):
        return False

    # 11. Replace padlock icon (msg_stealth_locked) with unlocked Stealth icon + direct Ghost Stories toggle
    return _patch_variants(
        path,
        [
            (
                "        } else {\n"
                "            Drawable lockIcon2 = ContextCompat.getDrawable(getContext(), R.drawable.msg_gallery_locked2);\n"
                "            lockIcon2.setColorFilter(new PorterDuffColorFilter(ColorUtils.blendARGB(Color.WHITE, Color.BLACK, 0.5f), PorterDuff.Mode.MULTIPLY));\n"
                "            CombinedDrawable combinedDrawable2 = new CombinedDrawable(\n"
                "                    ContextCompat.getDrawable(getContext(), R.drawable.msg_stealth_locked),\n"
                "                    lockIcon2\n"
                "            ) {\n"
                "                @Override\n"
                "                public void setColorFilter(ColorFilter colorFilter) {\n"
                "\n"
                "                }\n"
                "            };\n"
                "            ActionBarMenuSubItem item2 = ActionBarMenuItem.addItem(popupLayout, R.drawable.msg_stories_stealth2, getString(R.string.StealthModeButton), false, resourcesProvider);\n"
                "            item2.setOnClickListener(v -> {\n"
                "                StealthModeAlert stealthModeAlert = new StealthModeAlert(getContext(), getY() + storyContainer.getY(), StealthModeAlert.TYPE_FROM_STORIES, resourcesProvider);\n"
                "                delegate.showDialog(stealthModeAlert);\n"
                "                if (popupMenu != null) {\n"
                "                    popupMenu.dismiss();\n"
                "                }\n"
                "            });\n"
                "            item2.setIcon(combinedDrawable2);\n"
                "        }"
            ),
        ],
        (
            "        } else {\n"
            "            // COLGRAM_CG39_GHOST_STORIES_UNLOCKED_STEALTH = 1\n"
            "            final boolean ghostOn = org.colgram.core.ColgramConfig.isStealthStoriesEnabled();\n"
            "            final String label = ghostOn\n"
            "                    ? (getString(R.string.StealthModeButton) + \" (Ghost: ВКЛ)\")\n"
            "                    : getString(R.string.StealthModeButton);\n"
            "            ActionBarMenuSubItem item2 = ActionBarMenuItem.addItem(popupLayout, R.drawable.msg_stories_stealth2, label, false, resourcesProvider);\n"
            "            item2.setOnClickListener(v -> {\n"
            "                boolean next = !org.colgram.core.ColgramConfig.isStealthStoriesEnabled();\n"
            "                org.colgram.core.ColgramConfig.setStealthStoriesEnabled(next);\n"
            "                org.telegram.ui.ColgramUiKit.showNotice(\n"
            "                        getContext(),\n"
            "                        R.drawable.msg_stories_stealth2,\n"
            "                        next\n"
            "                                ? \"Режим призрака для историй (Colgram Ghost Stories) включён\"\n"
            "                                : \"Режим призрака для историй выключен\",\n"
            "                        false);\n"
            "                if (popupMenu != null) {\n"
            "                    popupMenu.dismiss();\n"
            "                }\n"
            "            });\n"
            "        }"
        ),
        "PeerStoriesView.java unlock Stealth icon and direct Ghost Stories toggle (CG39)",
        marker="COLGRAM_CG39_GHOST_STORIES_UNLOCKED_STEALTH = 1",
        eol_patch_fn=eol_patch_fn,
    )


def apply(repo_path: Union[pathlib.Path, str], eol_patch_fn=None) -> bool:
    repo_root = os.fspath(repo_path)
    changed = False
    changed |= _patch_emoji_view(repo_root, eol_patch_fn=eol_patch_fn)
    changed |= _patch_custom_emoji_reactions_window(repo_root, eol_patch_fn=eol_patch_fn)
    changed |= _patch_select_animated_emoji_dialog(repo_root, eol_patch_fn=eol_patch_fn)
    changed |= _patch_reactions_container_layout(repo_root, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity(repo_root, eol_patch_fn=eol_patch_fn)
    changed |= _patch_dialogs_activity(repo_root, eol_patch_fn=eol_patch_fn)
    changed |= _patch_peer_stories_view(repo_root, eol_patch_fn=eol_patch_fn)
    return changed


apply_cg39_premium_emoji_patches = apply

# -*- coding: utf-8 -*-
"""CG30 Anti-Reactions (Global / Per-Folder / Per-Chat) Modular Patches.

Exports:
    def apply_cg30_anti_reactions_patches(repo_path: str, patch_file_eol=None) -> None

Wires native UI & suppression hooks across 5 Telegram source files:
1. ChatMessageCell.java:
   - Suppresses reactionsLayoutInBubble measurement, layout, drawing, scrim preview,
     unread-reaction checks, and reaction pill touch events when
     ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId) is true.
   - Tracks colgramLastReactionsHidden so live toggling forces dataChanged & immediate rebind.
2. DialogCell.java:
   - Zeroes reactionMentionCount (suppressing unread heart badge & "Reacted ..." preview)
     and gates readHash reaction bits when hidden for currentDialogId.
3. ChatActivity.java:
   - Suppresses bottom-right unread-reactions jump button (BUTTON_REACTIONS).
   - Suppresses double-tap reactions (canDoubleTap / onDoubleTap) & popup reactions viewer.
   - Adds 1-tap 3-dot overflow menu item ("Скрыть реакции" / "Показать реакции") toggling
     ColgramAntiReactionsHelper.toggleForChat(...), refreshing visible messages & showing Bulletin.
   - Syncs onResume() via ColgramAntiReactionsStore.getRevision() if changed externally.
4. DialogsActivity.java:
   - Adds "Анти-реакции в папке" / "Показать реакции в папке" to custom folder tab
     long-press popup (filterOptions), refreshing visible dialogs & showing Bulletin.
5. NotificationsController.java:
   - Suppresses reaction push/loaded notifications (isReactionPush / isStoryReactionPush)
     and gates isGlobalNotificationsEnabled(..., isReaction, isStoryReaction).

Strictly 2-pass idempotent across live Telegram-Src and pristine f2908b14 + 010.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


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


def _patch_pairs(
    filepath: str,
    pairs: Sequence[Tuple[str, str]],
    label: str,
    marker: str = "",
    patch_file_eol: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    """Apply the first matching (anchor, replacement) pair with EOL preservation and 2-pass idempotency."""
    if not os.path.isfile(filepath):
        return False
    norm, eol = _read_norm(filepath)
    if marker and marker in norm:
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    for anchor, replacement in pairs:
        anchor_norm = anchor.replace("\r\n", "\n")
        repl_norm = replacement.replace("\r\n", "\n")
        if _tlm.is_replacement_present(norm, repl_norm):
            return False
        matched = _tlm.find_matching_anchor(norm, anchor_norm, repl_norm)
        if matched is not None:
            m_old, m_new = matched
            if patch_file_eol is not None:
                return bool(patch_file_eol(filepath, m_old, m_new, label))
            new_norm = norm.replace(m_old, m_new, 1)
            return _write_if_changed(filepath, norm, new_norm, eol)
    if patch_file_eol is not None and pairs:
        return bool(patch_file_eol(filepath, pairs[0][0], pairs[0][1], label))
    raise RuntimeError(f"cg30_anti_reactions_patches: anchor missing for {label} in {filepath}")


def _patch_chat_message_cell(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "Cells",
        "ChatMessageCell.java",
    )
    if not os.path.isfile(path):
        return

    # 1. Field tracking last hidden state so toggling forces re-measure/rebind
    _patch_pairs(
        path,
        [
            (
                "    public final ReactionsLayoutInBubble reactionsLayoutInBubble = new ReactionsLayoutInBubble(this, serviceFill);",
                "    public final ReactionsLayoutInBubble reactionsLayoutInBubble = new ReactionsLayoutInBubble(this, serviceFill);\n"
                "    private boolean colgramLastReactionsHidden;",
            ),
            (
                "    public final ReactionsLayoutInBubble reactionsLayoutInBubble = new ReactionsLayoutInBubble(this);",
                "    public final ReactionsLayoutInBubble reactionsLayoutInBubble = new ReactionsLayoutInBubble(this);\n"
                "    private boolean colgramLastReactionsHidden;",
            ),
        ],
        "ChatMessageCell add colgramLastReactionsHidden field (CG30)",
        marker="private boolean colgramLastReactionsHidden;",
        patch_file_eol=patch_file_eol,
    )

    # 2. Detect live Anti-Reactions toggle in isUserDataChanged()
    _patch_pairs(
        path,
        [
            (
                "        if (lastReactions != currentMessageObject.messageOwner.reactions) {\n"
                "            return true;\n"
                "        }",
                "        if (lastReactions != currentMessageObject.messageOwner.reactions) {\n"
                "            return true;\n"
                "        }\n"
                "        if (colgramLastReactionsHidden != org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentMessageObject.getDialogId())) {\n"
                "            return true;\n"
                "        }",
            ),
        ],
        "ChatMessageCell.isUserDataChanged detect Anti-Reactions toggle (CG30)",
        marker="if (colgramLastReactionsHidden != org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentMessageObject.getDialogId()))",
        patch_file_eol=patch_file_eol,
    )

    # 3. Force dataChanged in setMessageObject when Anti-Reactions state flipped
    _patch_pairs(
        path,
        [
            (
                "        if (messageChanged || dataChanged || groupChanged || pollChanged || widthChanged && messageObject.isPoll() || isPhotoDataChanged(messageObject) || pinnedBottom != bottomNear || pinnedTop != topNear) {",
                "        boolean colgramNowReactionsHidden = messageObject != null\n"
                "                && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, messageObject.getDialogId());\n"
                "        if (colgramLastReactionsHidden != colgramNowReactionsHidden) {\n"
                "            dataChanged = true;\n"
                "        }\n"
                "        if (messageChanged || dataChanged || groupChanged || pollChanged || widthChanged && messageObject.isPoll() || isPhotoDataChanged(messageObject) || pinnedBottom != bottomNear || pinnedTop != topNear) {",
            ),
        ],
        "ChatMessageCell.setMessageObject mark dataChanged on Anti-Reactions change (CG30)",
        marker="boolean colgramNowReactionsHidden = messageObject != null",
        patch_file_eol=patch_file_eol,
    )

    # 4. Suppress reactionsLayoutInBubble when Anti-Reactions active for dialog
    _patch_pairs(
        path,
        [
            (
                "            if (messageIdChanged || messageObject.reactionsChanged || wasPlayingRound != isPlayingRound) {\n"
                "                messageObject.reactionsChanged = false;\n"
                "                boolean isTag = messageObject.messageOwner != null && messageObject.messageOwner.reactions != null && messageObject.messageOwner.reactions.reactions_as_tags;\n"
                "                if (messageObject.shouldDrawReactions() && !messageObject.isExpiredStory() && (currentPosition == null || ((currentPosition.flags & MessageObject.POSITION_FLAG_BOTTOM) != 0))) {",
                "            boolean colgramReactionsHidden = org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, messageObject.getDialogId());\n"
                "            if (messageIdChanged || messageObject.reactionsChanged || wasPlayingRound != isPlayingRound || colgramLastReactionsHidden != colgramReactionsHidden) {\n"
                "                colgramLastReactionsHidden = colgramReactionsHidden;\n"
                "                messageObject.reactionsChanged = false;\n"
                "                boolean isTag = messageObject.messageOwner != null && messageObject.messageOwner.reactions != null && messageObject.messageOwner.reactions.reactions_as_tags;\n"
                "                if (!colgramReactionsHidden && messageObject.shouldDrawReactions() && !messageObject.isExpiredStory() && (currentPosition == null || ((currentPosition.flags & MessageObject.POSITION_FLAG_BOTTOM) != 0))) {",
            ),
        ],
        "ChatMessageCell.setMessageObject hide reactionsLayoutInBubble when Anti-Reactions enabled (CG30)",
        marker="boolean colgramReactionsHidden = org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, messageObject.getDialogId());",
        patch_file_eol=patch_file_eol,
    )

    # 5. Suppress reaction pill touch events when hidden
    _patch_pairs(
        path,
        [
            (
                "    private boolean checkReactionsTouchEvent(MotionEvent event) {\n",
                "    private boolean checkReactionsTouchEvent(MotionEvent event) {\n"
                "        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentMessageObject.getDialogId())) {\n"
                "            return false;\n"
                "        }\n",
            ),
        ],
        "ChatMessageCell.checkReactionsTouchEvent suppress when hidden (CG30)",
        marker="private boolean checkReactionsTouchEvent(MotionEvent event) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(",
        patch_file_eol=patch_file_eol,
    )

    # 6. Suppress scrim reaction draw & preview when hidden
    _patch_pairs(
        path,
        [
            (
                "    public void drawScrimReaction(Canvas canvas, Integer scrimViewReaction, float progress, boolean direction) {\n",
                "    public void drawScrimReaction(Canvas canvas, Integer scrimViewReaction, float progress, boolean direction) {\n"
                "        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentMessageObject.getDialogId())) {\n"
                "            return;\n"
                "        }\n",
            ),
        ],
        "ChatMessageCell.drawScrimReaction suppress when hidden (CG30)",
        marker="public void drawScrimReaction(Canvas canvas, Integer scrimViewReaction, float progress, boolean direction) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(",
        patch_file_eol=patch_file_eol,
    )
    _patch_pairs(
        path,
        [
            (
                "    public void drawScrimReactionPreview(View view, Canvas canvas, int offset, Integer scrimViewReaction, float progress) {\n",
                "    public void drawScrimReactionPreview(View view, Canvas canvas, int offset, Integer scrimViewReaction, float progress) {\n"
                "        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentMessageObject.getDialogId())) {\n"
                "            return;\n"
                "        }\n",
            ),
        ],
        "ChatMessageCell.drawScrimReactionPreview suppress when hidden (CG30)",
        marker="public void drawScrimReactionPreview(View view, Canvas canvas, int offset, Integer scrimViewReaction, float progress) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(",
        patch_file_eol=patch_file_eol,
    )

    # 7. Suppress unread reactions viewport check when hidden
    _patch_pairs(
        path,
        [
            (
                "    public boolean checkUnreadReactions(float clipTop, int clipBottom) {\n",
                "    public boolean checkUnreadReactions(float clipTop, int clipBottom) {\n"
                "        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentMessageObject.getDialogId())) {\n"
                "            return false;\n"
                "        }\n",
            ),
        ],
        "ChatMessageCell.checkUnreadReactions suppress when hidden (CG30)",
        marker="public boolean checkUnreadReactions(float clipTop, int clipBottom) {\n        if (currentMessageObject != null && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(",
        patch_file_eol=patch_file_eol,
    )


def _patch_dialog_cell(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "Cells",
        "DialogCell.java",
    )
    if not os.path.isfile(path):
        return

    # 1. Full update(): zero reactionMentionCount when hidden for currentDialogId
    _patch_pairs(
        path,
        [
            (
                "            if (forumTopic != null) {\n"
                "                unreadCount = forumTopic.unread_count;\n"
                "                mentionCount = forumTopic.unread_mentions_count;\n"
                "                reactionMentionCount = forumTopic.unread_reactions_count;\n"
                "                pollVotesMentionCount = forumTopic.unread_poll_votes_count;\n"
                "            }",
                "            if (forumTopic != null) {\n"
                "                unreadCount = forumTopic.unread_count;\n"
                "                mentionCount = forumTopic.unread_mentions_count;\n"
                "                reactionMentionCount = forumTopic.unread_reactions_count;\n"
                "                pollVotesMentionCount = forumTopic.unread_poll_votes_count;\n"
                "            }\n"
                "            if (org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId)) {\n"
                "                reactionMentionCount = 0;\n"
                "            }",
            ),
        ],
        "DialogCell.update suppress reactionMentionCount badge & preview (CG30)",
        marker="if (org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId)) {\n                reactionMentionCount = 0;\n            }",
        patch_file_eol=patch_file_eol,
    )

    # 2. Incremental mask != 0 update: zero newReactionCout when hidden
    _patch_pairs(
        path,
        [
            (
                "                        if (dialog != null && (unreadCount != newCount || markUnread != dialog.unread_mark || mentionCount != newMentionCount || reactionMentionCount != newReactionCout)) {",
                "                        if (org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId)) {\n"
                "                            newReactionCout = 0;\n"
                "                        }\n"
                "                        if (dialog != null && (unreadCount != newCount || markUnread != dialog.unread_mark || mentionCount != newMentionCount || reactionMentionCount != newReactionCout)) {",
            ),
        ],
        "DialogCell.update incremental branch suppress newReactionCout (CG30)",
        marker="if (org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId)) {\n                            newReactionCout = 0;\n                        }",
        patch_file_eol=patch_file_eol,
    )

    # 3. DialogCell draw-state readHash: gate unread_reactions bits on !shouldHideReactions
    _patch_pairs(
        path,
        [
            (
                "            long readHash = dialog.read_inbox_max_id + ((long) dialog.read_outbox_max_id << 8) + ((long) (dialog.unread_count + (dialog.unread_mark ? -1 : 0)) << 16) +\n"
                "                    (dialog.unread_reactions_count > 0 ? (1 << 18) : 0) +\n"
                "                    (dialog.unread_mentions_count > 0 ? (1 << 19) : 0) +\n"
                "                    (dialog.unread_poll_votes_count > 0 ? (1 << 21) : 0);\n"
                "\n"
                "            if (isForumCell()) {\n"
                "                int[] f = MessagesController.getInstance(currentAccount).getTopicsController().getForumUnreadCount(-currentDialogId);\n"
                "                if (f[2] > 0) {\n"
                "                    readHash |= (1 << 20);\n"
                "                }",
                "            boolean colgramHideReactions = org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId);\n"
                "            long readHash = dialog.read_inbox_max_id + ((long) dialog.read_outbox_max_id << 8) + ((long) (dialog.unread_count + (dialog.unread_mark ? -1 : 0)) << 16) +\n"
                "                    (!colgramHideReactions && dialog.unread_reactions_count > 0 ? (1 << 18) : 0) +\n"
                "                    (dialog.unread_mentions_count > 0 ? (1 << 19) : 0) +\n"
                "                    (dialog.unread_poll_votes_count > 0 ? (1 << 21) : 0);\n"
                "\n"
                "            if (isForumCell()) {\n"
                "                int[] f = MessagesController.getInstance(currentAccount).getTopicsController().getForumUnreadCount(-currentDialogId);\n"
                "                if (!colgramHideReactions && f[2] > 0) {\n"
                "                    readHash |= (1 << 20);\n"
                "                }",
            ),
        ],
        "DialogCell readHash gate unread_reactions bits on Anti-Reactions (CG30)",
        marker="boolean colgramHideReactions = org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, currentDialogId);",
        patch_file_eol=patch_file_eol,
    )


def _patch_chat_activity(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ChatActivity.java",
    )
    if not os.path.isfile(path):
        return

    # 1. Menu item ID & state fields
    _patch_pairs(
        path,
        [
            (
                "    private final static int tag_message = 28;",
                "    private final static int colgram_toggle_anti_reactions = 198;\n"
                "    private ActionBarMenuItem.Item colgramAntiReactionsItem;\n"
                "    private long colgramLastAntiReactionsRev = -1L;\n"
                "    private final static int tag_message = 28;",
            ),
        ],
        "ChatActivity declare colgram_toggle_anti_reactions menu id & fields (CG30)",
        marker="private final static int colgram_toggle_anti_reactions = 198;",
        patch_file_eol=patch_file_eol,
    )

    # 2. Suppress double-tap reaction when Anti-Reactions enabled
    _patch_pairs(
        path,
        [
            (
                "            return messageObject != null && !messageObject.isDateObject && !messageObject.isSending() && messageObject.canSetReaction() && !messageObject.isEditing() && !actionBar.isActionModeShowed() && !isSecretChat() && !isInScheduleMode() && !messageObject.isSponsored();",
                "            if (ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)) {\n"
                "                return false;\n"
                "            }\n"
                "            return messageObject != null && !messageObject.isDateObject && !messageObject.isSending() && messageObject.canSetReaction() && !messageObject.isEditing() && !actionBar.isActionModeShowed() && !isSecretChat() && !isInScheduleMode() && !messageObject.isSponsored();",
            ),
        ],
        "ChatActivity.canDoubleTap suppress double-tap reaction when hidden (CG30)",
        marker="if (ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)) {\n                return false;\n            }\n            return messageObject != null && !messageObject.isDateObject",
        patch_file_eol=patch_file_eol,
    )
    _patch_pairs(
        path,
        [
            (
                "        public void onDoubleTap(View view, int position, float x, float y) {\n"
                "            if (getParentActivity() == null || isSecretChat() || isInScheduleMode() || isInPreviewMode() || isQuickRepliesOrWelcomeMessagesMode()) {\n"
                "                return;\n"
                "            }",
                "        public void onDoubleTap(View view, int position, float x, float y) {\n"
                "            if (getParentActivity() == null || isSecretChat() || isInScheduleMode() || isInPreviewMode() || isQuickRepliesOrWelcomeMessagesMode() || ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)) {\n"
                "                return;\n"
                "            }",
            ),
        ],
        "ChatActivity.onDoubleTap suppress double-tap reaction when hidden (CG30)",
        marker="isQuickRepliesOrWelcomeMessagesMode() || ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)",
        patch_file_eol=patch_file_eol,
    )

    # 3. 3-dot overflow menu click dispatch
    _patch_pairs(
        path,
        [
            (
                "                } else if (id == topic_close) {",
                "                } else if (id == colgram_toggle_anti_reactions) {\n"
                "                    colgramToggleAntiReactionsForCurrentChat();\n"
                "                } else if (id == topic_close) {",
            ),
        ],
        "ChatActivity.onItemClick handle colgram_toggle_anti_reactions (CG30)",
        marker="} else if (id == colgram_toggle_anti_reactions) {",
        patch_file_eol=patch_file_eol,
    )

    # 4. Refresh label/visibility whenever 3-dot submenu opens
    _patch_pairs(
        path,
        [
            (
                "                }\n"
                "\n"
                "                @Override\n"
                "                public void onHideSubMenu() {",
                "                    // colgram-anti-reactions-submenu-refresh\n"
                "                    colgramUpdateAntiReactionsHeaderItem();\n"
                "                }\n"
                "\n"
                "                @Override\n"
                "                public void onHideSubMenu() {",
            ),
        ],
        "ChatActivity.onShowSubMenu refresh colgramAntiReactionsItem (CG30)",
        marker="// colgram-anti-reactions-submenu-refresh",
        patch_file_eol=patch_file_eol,
    )

    # 5. Add 3-dot overflow menu sub-item
    _patch_pairs(
        path,
        [
            (
                "            if (currentUser != null && currentUser.self && getDialogId() != UserObject.VERIFY) {\n"
                "                headerItem.lazilyAddSubItem(add_shortcut, R.drawable.msg_home, LocaleController.getString(R.string.AddShortcut));\n"
                "            }",
                "            // colgram-anti-reactions-header-item\n"
                "            colgramAntiReactionsItem = headerItem.lazilyAddSubItem(\n"
                "                    colgram_toggle_anti_reactions,\n"
                "                    R.drawable.msg_reactions,\n"
                "                    ColgramAntiReactionsHelper.getChatMenuTitle(currentAccount, dialog_id));\n"
                "            colgramUpdateAntiReactionsHeaderItem();\n"
                "            if (currentUser != null && currentUser.self && getDialogId() != UserObject.VERIFY) {\n"
                "                headerItem.lazilyAddSubItem(add_shortcut, R.drawable.msg_home, LocaleController.getString(R.string.AddShortcut));\n"
                "            }",
            ),
        ],
        "ChatActivity.createView add colgramAntiReactionsItem to headerItem (CG30)",
        marker="// colgram-anti-reactions-header-item",
        patch_file_eol=patch_file_eol,
    )

    # 6. Suppress bottom-right unread-reactions jump button & define helper methods
    _patch_pairs(
        path,
        [
            (
                "    private void updateReactionsMentionButton(boolean animated) {\n"
                "        if (getParentActivity() == null) {\n"
                "            return;\n"
                "        }\n"
                "        boolean visible = reactionsMentionCount > 0 && (chatMode == 0 || chatMode == MODE_SUGGESTIONS);\n"
                "        sideControlsButtonsLayout.showButton(ChatActivitySideControlsButtonsLayout.BUTTON_REACTIONS, visible, animated);\n"
                "        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_REACTIONS, reactionsMentionCount, animated);\n"
                "    }",
                "    private void updateReactionsMentionButton(boolean animated) {\n"
                "        if (getParentActivity() == null) {\n"
                "            return;\n"
                "        }\n"
                "        boolean visible = reactionsMentionCount > 0 && (chatMode == 0 || chatMode == MODE_SUGGESTIONS)\n"
                "                && !ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id);\n"
                "        sideControlsButtonsLayout.showButton(ChatActivitySideControlsButtonsLayout.BUTTON_REACTIONS, visible, animated);\n"
                "        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_REACTIONS, visible ? reactionsMentionCount : 0, animated);\n"
                "    }\n"
                "\n"
                "    // colgram-anti-reactions-chat-helpers\n"
                "    private boolean colgramCanShowAntiReactionsItem() {\n"
                "        return dialog_id != 0L && (chatMode == 0 || chatMode == MODE_SUGGESTIONS);\n"
                "    }\n"
                "\n"
                "    private void colgramUpdateAntiReactionsHeaderItem() {\n"
                "        if (colgramAntiReactionsItem == null) {\n"
                "            return;\n"
                "        }\n"
                "        boolean visible = colgramCanShowAntiReactionsItem();\n"
                "        colgramAntiReactionsItem.setVisibility(visible ? View.VISIBLE : View.GONE);\n"
                "        if (visible) {\n"
                "            colgramAntiReactionsItem.setText(ColgramAntiReactionsHelper.getChatMenuTitle(currentAccount, dialog_id));\n"
                "        }\n"
                "    }\n"
                "\n"
                "    private void colgramToggleAntiReactionsForCurrentChat() {\n"
                "        if (!colgramCanShowAntiReactionsItem()) {\n"
                "            return;\n"
                "        }\n"
                "        boolean nowMuted = ColgramAntiReactionsHelper.toggleForChat(getParentActivity(), currentAccount, dialog_id);\n"
                "        colgramLastAntiReactionsRev = org.colgram.core.ColgramAntiReactionsStore.getRevision();\n"
                "        colgramUpdateAntiReactionsHeaderItem();\n"
                "        updateReactionsMentionButton(true);\n"
                "        if (chatAdapter != null) {\n"
                "            chatAdapter.notifyDataSetChanged();\n"
                "        }\n"
                "        updateVisibleRows();\n"
                "        if (BulletinFactory.canShowBulletin(ChatActivity.this)) {\n"
                "            BulletinFactory.of(ChatActivity.this).createSimpleBulletin(\n"
                "                    nowMuted ? R.raw.ic_mute : R.raw.ic_unmute,\n"
                "                    ColgramAntiReactionsHelper.buildChatToggleNotice(currentAccount, dialog_id, nowMuted)\n"
                "            ).show();\n"
                "        }\n"
                "    }",
            ),
        ],
        "ChatActivity.updateReactionsMentionButton suppress & add chat Anti-Reactions helpers (CG30)",
        marker="// colgram-anti-reactions-chat-helpers",
        patch_file_eol=patch_file_eol,
    )

    # 7. Sync ChatActivity onResume if Anti-Reactions changed from Settings/Folder
    _patch_pairs(
        path,
        [
            (
                "        activityResumeTime = System.currentTimeMillis();",
                "        activityResumeTime = System.currentTimeMillis();\n"
                "        long colgramAntiRev = org.colgram.core.ColgramAntiReactionsStore.getRevision();\n"
                "        if (colgramLastAntiReactionsRev == -1L) {\n"
                "            colgramLastAntiReactionsRev = colgramAntiRev;\n"
                "        } else if (colgramLastAntiReactionsRev != colgramAntiRev) {\n"
                "            colgramLastAntiReactionsRev = colgramAntiRev;\n"
                "            colgramUpdateAntiReactionsHeaderItem();\n"
                "            updateReactionsMentionButton(false);\n"
                "            if (chatAdapter != null) {\n"
                "                chatAdapter.notifyDataSetChanged();\n"
                "            }\n"
                "            updateVisibleRows();\n"
                "        }",
            ),
        ],
        "ChatActivity.onResume sync Anti-Reactions revision changes (CG30)",
        marker="long colgramAntiRev = org.colgram.core.ColgramAntiReactionsStore.getRevision();",
        patch_file_eol=patch_file_eol,
    )

    # 8. Suppress reaction viewer row in message popup menu when Anti-Reactions enabled
    _patch_pairs(
        path,
        [
            (
                "            final boolean isReactionsViewAvailable = !isEphemeral && !suggestEdit && !isSecretChat() && !isInScheduleMode() && currentUser == null && primaryMessage.hasReactions() && (!ChatObject.isChannel(currentChat) || currentChat.megagroup) && !ChatObject.isMonoForum(currentChat) && !availableReacts.isEmpty() && primaryMessage.messageOwner.reactions.can_see_list && !primaryMessage.isSecretMedia();",
                "            final boolean isReactionsViewAvailable = !ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id) && !isEphemeral && !suggestEdit && !isSecretChat() && !isInScheduleMode() && currentUser == null && primaryMessage.hasReactions() && (!ChatObject.isChannel(currentChat) || currentChat.megagroup) && !ChatObject.isMonoForum(currentChat) && !availableReacts.isEmpty() && primaryMessage.messageOwner.reactions.can_see_list && !primaryMessage.isSecretMedia();",
            ),
        ],
        "ChatActivity.createMenu suppress isReactionsViewAvailable when Anti-Reactions enabled (CG30)",
        marker="final boolean isReactionsViewAvailable = !ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)",
        patch_file_eol=patch_file_eol,
    )


def _patch_dialogs_activity(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "DialogsActivity.java",
    )
    if not os.path.isfile(path):
        return

    _patch_pairs(
        path,
        [
            (
                "                            .addIf(!defaultTab, R.drawable.msg_delete, LocaleController.getString(R.string.FilterDeleteItem), true, () -> {\n"
                "                                showDeleteAlert(dialogFilter);\n"
                "                            })",
                "                            // colgram-anti-reactions-folder-tab-menu\n"
                "                            .addIf(!defaultTab && dialogFilter != null,\n"
                "                                    R.drawable.msg_reactions,\n"
                "                                    ColgramAntiReactionsHelper.getFolderMenuTitle(currentAccount, dialogFilter != null ? dialogFilter.id : 0),\n"
                "                                    () -> {\n"
                "                                        if (dialogFilter != null) {\n"
                "                                            boolean colgramMuted = ColgramAntiReactionsHelper.toggleForFolder(\n"
                "                                                    getParentActivity(), currentAccount, dialogFilter.id);\n"
                "                                            updateVisibleRows(MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);\n"
                "                                            if (BulletinFactory.canShowBulletin(DialogsActivity.this)) {\n"
                "                                                String colgramFolderName = dialogFilter.name != null ? dialogFilter.name : \"\";\n"
                "                                                BulletinFactory.of(DialogsActivity.this).createSimpleBulletin(\n"
                "                                                        colgramMuted ? R.raw.ic_mute : R.raw.ic_unmute,\n"
                "                                                        colgramMuted\n"
                "                                                                ? (\"Анти-реакции в папке «\" + colgramFolderName + \"» включены\")\n"
                "                                                                : (\"Реакции в папке «\" + colgramFolderName + \"» снова отображаются\")\n"
                "                                                ).show();\n"
                "                                            }\n"
                "                                        }\n"
                "                                    })\n"
                "                            .addIf(!defaultTab, R.drawable.msg_delete, LocaleController.getString(R.string.FilterDeleteItem), true, () -> {\n"
                "                                showDeleteAlert(dialogFilter);\n"
                "                            })",
            ),
        ],
        "DialogsActivity folder tab long-press menu add Anti-Reactions toggle (CG30)",
        marker="// colgram-anti-reactions-folder-tab-menu",
        patch_file_eol=patch_file_eol,
    )


def _patch_notifications_controller(repo_path: str, patch_file_eol=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "NotificationsController.java",
    )
    if not os.path.isfile(path):
        return

    # 1. processNewMessages(): skip reaction pushes when hidden for dialogId
    _patch_pairs(
        path,
        [
            (
                "                int mid = messageObject.getId();\n"
                "                long randomId = messageObject.isFcmMessage() ? messageObject.messageOwner.random_id : 0;\n"
                "                long dialogId = messageObject.getDialogId();",
                "                int mid = messageObject.getId();\n"
                "                long randomId = messageObject.isFcmMessage() ? messageObject.messageOwner.random_id : 0;\n"
                "                long dialogId = messageObject.getDialogId();\n"
                "                if ((messageObject.isReactionPush || messageObject.isStoryReactionPush)\n"
                "                        && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId)) {\n"
                "                    continue;\n"
                "                }",
            ),
        ],
        "NotificationsController.processNewMessages suppress reaction notifications (CG30)",
        marker="long dialogId = messageObject.getDialogId();\n                if ((messageObject.isReactionPush || messageObject.isStoryReactionPush)\n                        && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId))",
        patch_file_eol=patch_file_eol,
    )

    # 2. processLoadedUnreadMessages() messages loop: skip reaction pushes when hidden
    _patch_pairs(
        path,
        [
            (
                "                    long dialog_id = messageObject.getDialogId();\n"
                "                    long original_dialog_id = dialog_id;\n"
                "                    long topicId = MessageObject.getTopicId(currentAccount, messageObject.messageOwner, getMessagesController().isForum(messageObject));",
                "                    long dialog_id = messageObject.getDialogId();\n"
                "                    if ((messageObject.isReactionPush || messageObject.isStoryReactionPush)\n"
                "                            && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id)) {\n"
                "                        continue;\n"
                "                    }\n"
                "                    long original_dialog_id = dialog_id;\n"
                "                    long topicId = MessageObject.getTopicId(currentAccount, messageObject.messageOwner, getMessagesController().isForum(messageObject));",
            ),
        ],
        "NotificationsController.processLoadedUnreadMessages messages loop suppress reactions (CG30)",
        marker="long dialog_id = messageObject.getDialogId();\n                    if ((messageObject.isReactionPush || messageObject.isStoryReactionPush)\n                            && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialog_id))",
        patch_file_eol=patch_file_eol,
    )

    # 3. processLoadedUnreadMessages() push loop: skip reaction pushes when hidden
    _patch_pairs(
        path,
        [
            (
                "                    long dialogId = messageObject.getDialogId();\n"
                "                    long originalDialogId = dialogId;\n"
                "                    long topicId = MessageObject.getTopicId(currentAccount, messageObject.messageOwner, getMessagesController().isForum(messageObject));",
                "                    long dialogId = messageObject.getDialogId();\n"
                "                    if ((messageObject.isReactionPush || messageObject.isStoryReactionPush)\n"
                "                            && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId)) {\n"
                "                        continue;\n"
                "                    }\n"
                "                    long originalDialogId = dialogId;\n"
                "                    long topicId = MessageObject.getTopicId(currentAccount, messageObject.messageOwner, getMessagesController().isForum(messageObject));",
            ),
        ],
        "NotificationsController.processLoadedUnreadMessages push loop suppress reactions (CG30)",
        marker="long dialogId = messageObject.getDialogId();\n                    if ((messageObject.isReactionPush || messageObject.isStoryReactionPush)\n                            && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId))",
        patch_file_eol=patch_file_eol,
    )

    # 4. isGlobalNotificationsEnabled(dialogId, forceChannel, isReaction, isStoryReaction)
    _patch_pairs(
        path,
        [
            (
                "    public boolean isGlobalNotificationsEnabled(long dialogId, Boolean forceChannel, boolean isReaction, boolean isStoryReaction) {\n"
                "        int type;",
                "    public boolean isGlobalNotificationsEnabled(long dialogId, Boolean forceChannel, boolean isReaction, boolean isStoryReaction) {\n"
                "        if ((isReaction || isStoryReaction)\n"
                "                && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId)) {\n"
                "            return false;\n"
                "        }\n"
                "        int type;",
            ),
        ],
        "NotificationsController.isGlobalNotificationsEnabled suppress reactions when hidden (CG30)",
        marker="if ((isReaction || isStoryReaction)\n                && org.telegram.ui.ColgramAntiReactionsHelper.shouldHideReactions(currentAccount, dialogId))",
        patch_file_eol=patch_file_eol,
    )


def apply_cg30_anti_reactions_patches(repo_path: str, patch_file_eol=None) -> None:
    _patch_chat_message_cell(repo_path, patch_file_eol=patch_file_eol)
    _patch_dialog_cell(repo_path, patch_file_eol=patch_file_eol)
    _patch_chat_activity(repo_path, patch_file_eol=patch_file_eol)
    _patch_dialogs_activity(repo_path, patch_file_eol=patch_file_eol)
    _patch_notifications_controller(repo_path, patch_file_eol=patch_file_eol)


apply = apply_cg30_anti_reactions_patches

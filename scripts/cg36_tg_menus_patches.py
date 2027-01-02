# -*- coding: utf-8 -*-
"""CG36 Track 3: Flagship Native Telegram 12.x «Просмотрено» & Menu Geometry Patch Helper.

Applies 2-pass idempotent, EOL-preserving refinements across Telegram-Src:
1. MessageSeenView.java:
   - Adds `Theme.ResourcesProvider` support to `MessageSeenView` and `MessageSeenView.UserCell`
     (keeping legacy 4-arg / 1-arg constructors binary-compatible) so per-chat themes, Night,
     Dark Blue, Cyber, and custom surfaces render with exact native Telegram colors.
   - Fixes `updateView()`: clamps negative `users.size() - 1` right-padding math when 0 viewers,
     hides `avatarsImageView` cleanly when empty, and notifies `listView.getAdapter()` when
     async read participants arrive.
   - Upgrades selector corner radius from legacy 6dp to Telegram 12.x's 12dp popup corner radius,
     adds crisp `key_dialogButtonSelector` ripple on `UserCell`, binds `currentAccount` properly,
     and aligns `createListView()` item height to `UserCell`'s exact 48dp measure height.
2. ChatActivity.java:
   - Passes `themeDelegate` into `MessageSeenView` and removes the opaque solid background clash
     on the «Просмотрено» swipe-back sub-page so Telegram 12.x's Liquid Glass popup surface
     transitions smoothly identically to `ReactedUsersListView`.
   - Adds a clean Telegram-native message context menu organizer right before building
     `ActionBarMenuSubItem` rows: places ALL stock Telegram actions (`Ответить`, `Копировать`,
     `Переслать`, `Закрепить`, `Изменить`, `Перевести`, `Удалить`, etc.) FIRST in authentic
     Telegram order, separates Colgram's extra actions cleanly below a native `GapView` (8dp),
     preserves top/bottom rounded corners around the separator, and styles `Удалить только у себя`
     (option 9990) with Telegram's native destructive red tint (`Theme.key_text_RedRegular`).
3. TextSettingsCell.java, TextCheckCell.java, TextDetailSettingsCell.java:
   - Unifies colorful Telegram 12.x squircle icon rows to exact 64dp text & hairline divider
     inset (`18dp` left margin + `29dp` squircle + `17dp` gap = `64dp`, matching stock Telegram
     `SettingsActivity.SettingCell`'s `18 + 28 + 18 = 64dp`) so mixed rows inside the same
     section card line up to the single pixel.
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
    raise RuntimeError(f"cg36_tg_menus_patches: missing anchor for {label} in {path}")


def _patch_message_seen_view(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "MessageSeenView.java"
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. ResourcesProvider overload + 12dp Liquid Glass selector radius + proper themed colors
    changed |= _patch_variants(
        path,
        [
            (
                "    FlickerLoadingView flickerLoadingView;\n"
                "\n"
                "    public MessageSeenView(@NonNull Context context, int currentAccount, MessageObject messageObject, TLRPC.Chat chat) {\n"
                "        super(context);\n"
                "        this.currentAccount = currentAccount;\n"
                "        isVoice = (messageObject.isRoundVideo() || messageObject.isVoice());\n"
                "        flickerLoadingView = new FlickerLoadingView(context);\n"
                "        flickerLoadingView.setColors(Theme.key_actionBarDefaultSubmenuBackground, Theme.key_listSelector, -1);\n"
                "        flickerLoadingView.setViewType(FlickerLoadingView.MESSAGE_SEEN_TYPE);\n"
                "        flickerLoadingView.setIsSingleCell(false);\n"
                "        addView(flickerLoadingView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT));\n"
                "\n"
                "        titleView = new SimpleTextView(context);\n"
                "        titleView.setTextSize(16);\n"
                "        titleView.setEllipsizeByGradient(true);\n"
                "        titleView.setRightPadding(AndroidUtilities.dp(62));\n"
                "\n"
                "        addView(titleView, LayoutHelper.createFrame(0, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, 40, 0, 0, 0));\n"
                "\n"
                "        avatarsImageView = new AvatarsImageView(context, false);\n"
                "        avatarsImageView.setStyle(AvatarsDrawable.STYLE_MESSAGE_SEEN);\n"
                "        avatarsImageView.setAvatarsTextSize(AndroidUtilities.dp(22));\n"
                "        addView(avatarsImageView, LayoutHelper.createFrame(24 + 12 + 12 + 8, LayoutHelper.MATCH_PARENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 0, 0));\n"
                "\n"
                "        titleView.setTextColor(Theme.getColor(Theme.key_actionBarDefaultSubmenuItem));\n"
                "\n"
                "        TLRPC.TL_messages_getMessageReadParticipants req = new TLRPC.TL_messages_getMessageReadParticipants();\n"
                "        req.msg_id = messageObject.getId();\n"
                "        req.peer = MessagesController.getInstance(currentAccount).getInputPeer(messageObject.getDialogId());\n"
                "\n"
                "        iconView = new ImageView(context);\n"
                "        addView(iconView, LayoutHelper.createFrame(24, 24, Gravity.LEFT | Gravity.CENTER_VERTICAL, 11, 0, 0, 0));\n"
                "        Drawable drawable = ContextCompat.getDrawable(context, isVoice ? R.drawable.msg_played : R.drawable.msg_seen).mutate();\n"
                "        drawable.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_actionBarDefaultSubmenuItemIcon), PorterDuff.Mode.MULTIPLY));\n"
                "        iconView.setImageDrawable(drawable);"
            ),
            (
                "    FlickerLoadingView flickerLoadingView;\n"
                "\n"
                "    public MessageSeenView(@NonNull Context context, int currentAccount, MessageObject messageObject, TLRPC.Chat chat) {\n"
                "        super(context);\n"
                "        this.currentAccount = currentAccount;\n"
                "        isVoice = (messageObject.isRoundVideo() || messageObject.isVoice());\n"
                "        flickerLoadingView = new FlickerLoadingView(context);\n"
                "        flickerLoadingView.setColors(Theme.key_actionBarDefaultSubmenuBackground, Theme.key_listSelector, -1);\n"
                "        flickerLoadingView.setViewType(FlickerLoadingView.MESSAGE_SEEN_TYPE);\n"
                "        flickerLoadingView.setIsSingleCell(false);\n"
                "        addView(flickerLoadingView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT));\n"
                "\n"
                "        titleView = new SimpleTextView(context);\n"
                "        titleView.setTextSize(16);\n"
                "        titleView.setEllipsizeByGradient(true);\n"
                "        titleView.setRightPadding(AndroidUtilities.dp(62));\n"
                "\n"
                "        addView(titleView, LayoutHelper.createFrame(0, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, 40, 0, 0, 0));\n"
                "\n"
                "        avatarsImageView = new AvatarsImageView(context, false);\n"
                "        avatarsImageView.setStyle(AvatarsDrawable.STYLE_MESSAGE_SEEN);\n"
                "        avatarsImageView.setAvatarsTextSize(AndroidUtilities.dp(22));\n"
                "        addView(avatarsImageView, LayoutHelper.createFrame(24 + 12 + 12 + 8, LayoutHelper.MATCH_PARENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 0, 0));\n"
                "\n"
                "        ThemeBind.textColor(titleView, Theme.key_actionBarDefaultSubmenuItem);\n"
                "\n"
                "        TLRPC.TL_messages_getMessageReadParticipants req = new TLRPC.TL_messages_getMessageReadParticipants();\n"
                "        req.msg_id = messageObject.getId();\n"
                "        req.peer = MessagesController.getInstance(currentAccount).getInputPeer(messageObject.getDialogId());\n"
                "\n"
                "        iconView = new ImageView(context);\n"
                "        addView(iconView, LayoutHelper.createFrame(24, 24, Gravity.LEFT | Gravity.CENTER_VERTICAL, 11, 0, 0, 0));\n"
                "        Drawable drawable = ContextCompat.getDrawable(context, isVoice ? R.drawable.msg_played : R.drawable.msg_seen).mutate();\n"
                "        ThemeBind.drawableColorFilter(this, drawable, Theme.key_actionBarDefaultSubmenuItemIcon, PorterDuff.Mode.MULTIPLY);\n"
                "        iconView.setImageDrawable(drawable);"
            ),
        ],
        (
            "    // COLGRAM_CG36_SEEN_VIEW_THEME = 1\n"
            "    private final Theme.ResourcesProvider resourcesProvider;\n"
            "    FlickerLoadingView flickerLoadingView;\n"
            "\n"
            "    public MessageSeenView(@NonNull Context context, int currentAccount, MessageObject messageObject, TLRPC.Chat chat) {\n"
            "        this(context, currentAccount, messageObject, chat, null);\n"
            "    }\n"
            "\n"
            "    public MessageSeenView(@NonNull Context context, int currentAccount, MessageObject messageObject, TLRPC.Chat chat, Theme.ResourcesProvider resourcesProvider) {\n"
            "        super(context);\n"
            "        this.currentAccount = currentAccount;\n"
            "        this.resourcesProvider = resourcesProvider;\n"
            "        isVoice = (messageObject.isRoundVideo() || messageObject.isVoice());\n"
            "        flickerLoadingView = new FlickerLoadingView(context, resourcesProvider);\n"
            "        flickerLoadingView.setColors(Theme.key_actionBarDefaultSubmenuBackground, Theme.key_listSelector, -1);\n"
            "        flickerLoadingView.setViewType(FlickerLoadingView.MESSAGE_SEEN_TYPE);\n"
            "        flickerLoadingView.setIsSingleCell(false);\n"
            "        addView(flickerLoadingView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT));\n"
            "\n"
            "        titleView = new SimpleTextView(context);\n"
            "        titleView.setTextSize(16);\n"
            "        titleView.setEllipsizeByGradient(true);\n"
            "        titleView.setRightPadding(AndroidUtilities.dp(62));\n"
            "\n"
            "        addView(titleView, LayoutHelper.createFrame(0, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, 40, 0, 0, 0));\n"
            "\n"
            "        avatarsImageView = new AvatarsImageView(context, false);\n"
            "        avatarsImageView.setStyle(AvatarsDrawable.STYLE_MESSAGE_SEEN);\n"
            "        avatarsImageView.setAvatarsTextSize(AndroidUtilities.dp(22));\n"
            "        addView(avatarsImageView, LayoutHelper.createFrame(24 + 12 + 12 + 8, LayoutHelper.MATCH_PARENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 0, 0));\n"
            "\n"
            "        ThemeBind.textColor(titleView, Theme.key_actionBarDefaultSubmenuItem, resourcesProvider);\n"
            "\n"
            "        iconView = new ImageView(context);\n"
            "        addView(iconView, LayoutHelper.createFrame(24, 24, Gravity.LEFT | Gravity.CENTER_VERTICAL, 11, 0, 0, 0));\n"
            "        Drawable drawable = ContextCompat.getDrawable(context, isVoice ? R.drawable.msg_played : R.drawable.msg_seen).mutate();\n"
            "        ThemeBind.drawableColorFilter(this, drawable, Theme.key_actionBarDefaultSubmenuItemIcon, resourcesProvider, PorterDuff.Mode.MULTIPLY);\n"
            "        iconView.setImageDrawable(drawable);"
        ),
        "MessageSeenView.java add ResourcesProvider constructor & themed colors (CG36)",
        marker="COLGRAM_CG36_SEEN_VIEW_THEME = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Match Telegram 12.x 12dp popup top corner selector radius
    changed |= _patch_variants(
        path,
        [
            "        setBackground(Theme.createRadSelectorDrawable(themedSelectorColor = Theme.getColor(Theme.key_dialogButtonSelector), 6, 0));",
            "        setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_dialogButtonSelector), 6, 0));",
        ],
        "        // COLGRAM_CG36_SEEN_RADIUS = 1\n"
        "        ThemeBind.clear(this);\n"
        "        setBackground(Theme.createRadSelectorDrawable(themedSelectorColor = Theme.getColor(Theme.key_dialogButtonSelector, resourcesProvider), 12, 0));",
        "MessageSeenView.java match 12dp Liquid Glass popup top selector radius (CG36)",
        marker="COLGRAM_CG36_SEEN_RADIUS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. Fix updateView() empty-viewers rightPadding clamp + avatar visibility + live adapter refresh
    changed |= _patch_variants(
        path,
        [
            (
                "        titleView.setRightPadding(AndroidUtilities.dp(8 + 24 + Math.min(2, users.size() - 1) * 12 + 6));\n"
                "\n"
                "        avatarsImageView.commitTransition(false);\n"
                "        if (peerIds.size() == 1 && users.get(0) != null) {\n"
                "            titleView.setText(ContactsController.formatName(users.get(0)));\n"
                "        } else {\n"
                "            if (peerIds.size() == 0) {\n"
                "                titleView.setText(LocaleController.getString(R.string.NobodyViewed));\n"
                "            } else {\n"
                "                titleView.setText(LocaleController.formatPluralString(isVoice ? \"MessagePlayed\" : \"MessageSeen\", peerIds.size()));\n"
                "            }\n"
                "        }\n"
                "        titleView.animate().alpha(1f).setDuration(220).start();\n"
                "        avatarsImageView.animate().alpha(1f).setDuration(220).start();\n"
                "        flickerLoadingView.animate().alpha(0f).setDuration(220).setListener(new HideViewAfterAnimation(flickerLoadingView)).start();\n"
                "\n"
                "        if (listView != null && listView.getAdapter() != null) {\n"
                "//            listView.getAdapter().notifyDataSetChanged();\n"
                "        }"
            ),
        ],
        (
            "        // COLGRAM_CG36_SEEN_UPDATE = 1\n"
            "        if (users.isEmpty()) {\n"
            "            titleView.setRightPadding(AndroidUtilities.dp(14));\n"
            "            avatarsImageView.setVisibility(View.GONE);\n"
            "        } else {\n"
            "            avatarsImageView.setVisibility(View.VISIBLE);\n"
            "            titleView.setRightPadding(AndroidUtilities.dp(8 + 24 + Math.max(0, Math.min(2, users.size() - 1)) * 12 + 6));\n"
            "        }\n"
            "\n"
            "        avatarsImageView.commitTransition(false);\n"
            "        if (peerIds.size() == 1 && users.get(0) != null) {\n"
            "            titleView.setText(ContactsController.formatName(users.get(0)));\n"
            "        } else {\n"
            "            if (peerIds.size() == 0) {\n"
            "                titleView.setText(LocaleController.getString(R.string.NobodyViewed));\n"
            "            } else {\n"
            "                titleView.setText(LocaleController.formatPluralString(isVoice ? \"MessagePlayed\" : \"MessageSeen\", peerIds.size()));\n"
            "            }\n"
            "        }\n"
            "        titleView.animate().alpha(1f).setDuration(220).start();\n"
            "        if (!users.isEmpty()) {\n"
            "            avatarsImageView.animate().alpha(1f).setDuration(220).start();\n"
            "        }\n"
            "        flickerLoadingView.animate().alpha(0f).setDuration(220).setListener(new HideViewAfterAnimation(flickerLoadingView)).start();\n"
            "\n"
            "        if (listView != null && listView.getAdapter() != null) {\n"
            "            listView.getAdapter().notifyDataSetChanged();\n"
            "        }"
        ),
        "MessageSeenView.java fix updateView padding, empty avatar visibility, and live adapter refresh (CG36)",
        marker="COLGRAM_CG36_SEEN_UPDATE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. Align createListView() 48dp row height + pass resourcesProvider & currentAccount to UserCell
    changed |= _patch_variants(
        path,
        [
            (
                "                int listViewTotalHeight = AndroidUtilities.dp(4) + AndroidUtilities.dp(50) * getAdapter().getItemCount();\n"
                "\n"
                "                if (listViewTotalHeight > height) {\n"
                "                    listViewTotalHeight = height;\n"
                "                }\n"
                "\n"
                "                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(listViewTotalHeight, MeasureSpec.EXACTLY));\n"
                "            }\n"
                "        };\n"
                "        listView.setLayoutManager(new LinearLayoutManager(getContext()));\n"
                "        listView.addItemDecoration(new RecyclerView.ItemDecoration() {\n"
                "            @Override\n"
                "            public void getItemOffsets(@NonNull Rect outRect, @NonNull View view, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {\n"
                "                int p = parent.getChildAdapterPosition(view);\n"
                "                if (p == users.size() - 1) {\n"
                "                    outRect.bottom = AndroidUtilities.dp(4);\n"
                "                }\n"
                "            }\n"
                "        });\n"
                "        listView.setAdapter(new RecyclerListView.SelectionAdapter() {\n"
                "\n"
                "            @Override\n"
                "            public boolean isEnabled(RecyclerView.ViewHolder holder) {\n"
                "                return true;\n"
                "            }\n"
                "\n"
                "            @Override\n"
                "            public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {\n"
                "                UserCell userCell = new UserCell(parent.getContext());\n"
                "                userCell.setLayoutParams(new RecyclerView.LayoutParams(LayoutHelper.MATCH_PARENT, AndroidUtilities.dp(50)));\n"
                "                return new RecyclerListView.Holder(userCell);\n"
                "            }"
            ),
        ],
        (
            "                // COLGRAM_CG36_SEEN_LIST_ROWS = 1\n"
            "                int listViewTotalHeight = AndroidUtilities.dp(4) + AndroidUtilities.dp(48) * getAdapter().getItemCount();\n"
            "\n"
            "                if (listViewTotalHeight > height) {\n"
            "                    listViewTotalHeight = height;\n"
            "                }\n"
            "\n"
            "                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(listViewTotalHeight, MeasureSpec.EXACTLY));\n"
            "            }\n"
            "        };\n"
            "        listView.setLayoutManager(new LinearLayoutManager(getContext()));\n"
            "        listView.addItemDecoration(new RecyclerView.ItemDecoration() {\n"
            "            @Override\n"
            "            public void getItemOffsets(@NonNull Rect outRect, @NonNull View view, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {\n"
            "                int p = parent.getChildAdapterPosition(view);\n"
            "                if (p == users.size() - 1) {\n"
            "                    outRect.bottom = AndroidUtilities.dp(4);\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "        listView.setAdapter(new RecyclerListView.SelectionAdapter() {\n"
            "\n"
            "            @Override\n"
            "            public boolean isEnabled(RecyclerView.ViewHolder holder) {\n"
            "                return true;\n"
            "            }\n"
            "\n"
            "            @Override\n"
            "            public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {\n"
            "                UserCell userCell = new UserCell(parent.getContext(), resourcesProvider);\n"
            "                userCell.setCurrentAccount(currentAccount);\n"
            "                userCell.setLayoutParams(new RecyclerView.LayoutParams(LayoutHelper.MATCH_PARENT, AndroidUtilities.dp(48)));\n"
            "                return new RecyclerListView.Holder(userCell);\n"
            "            }"
        ),
        "MessageSeenView.createListView align 48dp height & themed UserCell (CG36)",
        marker="COLGRAM_CG36_SEEN_LIST_ROWS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 5. UserCell: ResourcesProvider + setCurrentAccount + crisp press selector + themed check span
    changed |= _patch_variants(
        path,
        [
            (
                "        public UserCell(Context context) {\n"
                "            super(context);\n"
                "            avatarImageView = new BackupImageView(context);\n"
                "            avatarImageView.setRoundRadius(AndroidUtilities.dp(18));\n"
                "\n"
                "            nameView = new SimpleTextView(context);\n"
                "            nameView.setTextSize(16);\n"
                "            nameView.setEllipsizeByGradient(!LocaleController.isRTL);\n"
                "            nameView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
                "            ThemeBind.textColor(nameView, Theme.key_actionBarDefaultSubmenuItem);\n"
                "            nameView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);\n"
                "\n"
                "            statusBadgeComponent = new StatusBadgeComponent(this);\n"
                "            nameView.setDrawablePadding(AndroidUtilities.dp(3));\n"
                "\n"
                "            readView = new TextView(context);\n"
                "            readView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);\n"
                "            readView.setLines(1);\n"
                "            readView.setEllipsize(TextUtils.TruncateAt.END);\n"
                "            readView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
                "            ThemeBind.textColor(readView, Theme.key_windowBackgroundWhiteGrayText);"
            ),
            (
                "        public UserCell(Context context) {\n"
                "            super(context);\n"
                "            avatarImageView = new BackupImageView(context);\n"
                "            avatarImageView.setRoundRadius(AndroidUtilities.dp(18));\n"
                "\n"
                "            nameView = new SimpleTextView(context);\n"
                "            nameView.setTextSize(16);\n"
                "            nameView.setEllipsizeByGradient(!LocaleController.isRTL);\n"
                "            nameView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
                "            nameView.setTextColor(Theme.getColor(Theme.key_actionBarDefaultSubmenuItem));\n"
                "            nameView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);\n"
                "\n"
                "            statusBadgeComponent = new StatusBadgeComponent(this);\n"
                "            nameView.setDrawablePadding(AndroidUtilities.dp(3));\n"
                "\n"
                "            readView = new TextView(context);\n"
                "            readView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);\n"
                "            readView.setLines(1);\n"
                "            readView.setEllipsize(TextUtils.TruncateAt.END);\n"
                "            readView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
                "            readView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));"
            ),
        ],
        (
            "        // COLGRAM_CG36_USERCELL_THEME = 1\n"
            "        private final Theme.ResourcesProvider resourcesProvider;\n"
            "\n"
            "        public UserCell(Context context) {\n"
            "            this(context, null);\n"
            "        }\n"
            "\n"
            "        public UserCell(Context context, Theme.ResourcesProvider resourcesProvider) {\n"
            "            super(context);\n"
            "            this.resourcesProvider = resourcesProvider;\n"
            "            ThemeBind.clear(this);\n"
            "            setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_dialogButtonSelector, resourcesProvider), 0, 0));\n"
            "            avatarImageView = new BackupImageView(context);\n"
            "            avatarImageView.setRoundRadius(AndroidUtilities.dp(18));\n"
            "\n"
            "            nameView = new SimpleTextView(context);\n"
            "            nameView.setTextSize(16);\n"
            "            nameView.setEllipsizeByGradient(!LocaleController.isRTL);\n"
            "            nameView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
            "            ThemeBind.textColor(nameView, Theme.key_actionBarDefaultSubmenuItem, resourcesProvider);\n"
            "            nameView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);\n"
            "\n"
            "            statusBadgeComponent = new StatusBadgeComponent(this);\n"
            "            nameView.setDrawablePadding(AndroidUtilities.dp(3));\n"
            "\n"
            "            readView = new TextView(context);\n"
            "            readView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);\n"
            "            readView.setLines(1);\n"
            "            readView.setEllipsize(TextUtils.TruncateAt.END);\n"
            "            readView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
            "            ThemeBind.textColor(readView, Theme.key_windowBackgroundWhiteGrayText, resourcesProvider);"
        ),
        "MessageSeenView.UserCell add ResourcesProvider & press selector (CG36)",
        marker="COLGRAM_CG36_USERCELL_THEME = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_variants(
        path,
        [
            (
                "        public void setUser(TLObject object, int date) {\n"
                "            setUser(object, date, false);\n"
                "        }\n"
                "\n"
                "        public void setUser(TLObject object, int date, boolean isVote) {\n"
                "            this.object = object;\n"
                "            updateStatus(false);\n"
                "\n"
                "            if (object != null) {\n"
                "                avatarDrawable.setInfo(currentAccount, object);\n"
                "                ImageLocation imageLocation = ImageLocation.getForUserOrChat(currentAccount, object, ImageLocation.TYPE_SMALL);\n"
                "                avatarImageView.setImage(imageLocation, \"50_50\", avatarDrawable, object);\n"
                "                nameView.setText(ContactsController.formatName(object));\n"
                "            }\n"
                "\n"
                "            if (date <= 0) {\n"
                "                readView.setVisibility(GONE);\n"
                "                nameView.setTranslationY(AndroidUtilities.dp(9));\n"
                "            } else {\n"
                "                readView.setText(TextUtils.concat((isVote ? votedDrawable : seenDrawable).getSpanned(getContext(), null), LocaleController.formatSeenDate(date)));"
            ),
        ],
        (
            "        // COLGRAM_CG36_USERCELL_ACCOUNT = 1\n"
            "        public void setCurrentAccount(int account) {\n"
            "            if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {\n"
            "                this.currentAccount = account;\n"
            "            }\n"
            "        }\n"
            "\n"
            "        public void setUser(TLObject object, int date) {\n"
            "            setUser(object, date, false);\n"
            "        }\n"
            "\n"
            "        public void setUser(TLObject object, int date, boolean isVote) {\n"
            "            this.object = object;\n"
            "            updateStatus(false);\n"
            "\n"
            "            if (object != null) {\n"
            "                avatarDrawable.setInfo(currentAccount, object);\n"
            "                ImageLocation imageLocation = ImageLocation.getForUserOrChat(currentAccount, object, ImageLocation.TYPE_SMALL);\n"
            "                avatarImageView.setImage(imageLocation, \"50_50\", avatarDrawable, object);\n"
            "                nameView.setText(ContactsController.formatName(object));\n"
            "            }\n"
            "\n"
            "            if (date <= 0) {\n"
            "                readView.setVisibility(GONE);\n"
            "                nameView.setTranslationY(AndroidUtilities.dp(9));\n"
            "            } else {\n"
            "                readView.setText(TextUtils.concat((isVote ? votedDrawable : seenDrawable).getSpanned(getContext(), resourcesProvider), LocaleController.formatSeenDate(date)));"
        ),
        "MessageSeenView.UserCell add setCurrentAccount & pass resourcesProvider to seenDrawable (CG36)",
        marker="COLGRAM_CG36_USERCELL_ACCOUNT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_variants(
        path,
        [
            "            nameView.setRightDrawable(statusBadgeComponent.updateDrawable(object, Theme.getColor(Theme.key_chats_verifiedBackground), animated));",
        ],
        "            // COLGRAM_CG36_USERCELL_BADGE = 1\n"
        "            nameView.setRightDrawable(statusBadgeComponent.updateDrawable(object, Theme.getColor(Theme.key_chats_verifiedBackground, resourcesProvider), animated));",
        "MessageSeenView.UserCell theme statusBadgeComponent with resourcesProvider (CG36)",
        marker="COLGRAM_CG36_USERCELL_BADGE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 6. CG88: Import UserObject for reliable name/@username fallback in MessageSeenView
    changed |= _patch_variants(
        path,
        [
            "import org.telegram.messenger.UserConfig;\n",
        ],
        "import org.telegram.messenger.UserConfig;\nimport org.telegram.messenger.UserObject;\n",
        "MessageSeenView.java import UserObject (CG88)",
        marker="import org.telegram.messenger.UserObject;",
        eol_patch_fn=eol_patch_fn,
    )

    # 7. CG88: Fix titleView width collapse & gradient hardware-layer blanking inside popup swipe-back
    changed |= _patch_variants(
        path,
        [
            (
                "        titleView.setVisibility(View.VISIBLE);\n"
                "        titleView.getLayoutParams().width = getMeasuredWidth() - AndroidUtilities.dp(40);\n"
                "        ignoreLayout = false;"
            ),
        ],
        (
            "        // COLGRAM_CG88_SEEN_TITLE_FIX = 1\n"
            "        titleView.setVisibility(View.VISIBLE);\n"
            "        titleView.setEllipsizeByGradient(false);\n"
            "        titleView.setAlpha(1f);\n"
            "        titleView.getLayoutParams().width = Math.max(AndroidUtilities.dp(120), getMeasuredWidth() - AndroidUtilities.dp(40));\n"
            "        ignoreLayout = false;"
        ),
        "MessageSeenView.onMeasure clamp titleView width >= 120dp and disable gradient layer (CG88)",
        marker="COLGRAM_CG88_SEEN_TITLE_FIX = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8. CG88: Robust single-viewer display name resolution in updateView()
    changed |= _patch_variants(
        path,
        [
            (
                "        if (peerIds.size() == 1 && users.get(0) != null) {\n"
                "            titleView.setText(ContactsController.formatName(users.get(0)));\n"
                "        } else {"
            ),
        ],
        (
            "        // COLGRAM_CG88_SEEN_SINGLE_NAME = 1\n"
            "        if (peerIds.size() == 1 && users.get(0) != null) {\n"
            "            TLObject cgSingle = users.get(0);\n"
            "            String cgSingleName = \"\";\n"
            "            if (cgSingle instanceof TLRPC.User) {\n"
            "                TLRPC.User cgU = (TLRPC.User) cgSingle;\n"
            "                cgSingleName = UserObject.getUserName(cgU);\n"
            "                if (TextUtils.isEmpty(cgSingleName)) {\n"
            "                    String cgUn = UserObject.getPublicUsername(cgU);\n"
            "                    if (!TextUtils.isEmpty(cgUn)) {\n"
            "                        cgSingleName = \"@\" + cgUn;\n"
            "                    }\n"
            "                }\n"
            "                if (TextUtils.isEmpty(cgSingleName)) {\n"
            "                    cgSingleName = ContactsController.formatName(cgU);\n"
            "                }\n"
            "                if (TextUtils.isEmpty(cgSingleName)) {\n"
            "                    cgSingleName = \"Пользователь #\" + cgU.id;\n"
            "                }\n"
            "            } else if (cgSingle instanceof TLRPC.Chat) {\n"
            "                TLRPC.Chat cgC = (TLRPC.Chat) cgSingle;\n"
            "                cgSingleName = cgC.title != null ? cgC.title.trim() : \"\";\n"
            "                if (TextUtils.isEmpty(cgSingleName)) {\n"
            "                    cgSingleName = ContactsController.formatName(cgC);\n"
            "                }\n"
            "                if (TextUtils.isEmpty(cgSingleName)) {\n"
            "                    cgSingleName = \"Чат #\" + cgC.id;\n"
            "                }\n"
            "            } else {\n"
            "                cgSingleName = ContactsController.formatName(cgSingle);\n"
            "            }\n"
            "            titleView.setText(cgSingleName);\n"
            "        } else {"
        ),
        "MessageSeenView.updateView resolve single viewer name with username/id fallback (CG88)",
        marker="COLGRAM_CG88_SEEN_SINGLE_NAME = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 9. CG88: Enforce minimum listView width during ChatScrimPopupContainerLayout UNSPECIFIED pre-measure
    changed |= _patch_variants(
        path,
        [
            (
                "                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(listViewTotalHeight, MeasureSpec.EXACTLY));\n"
                "            }\n"
                "        };\n"
                "        listView.setLayoutManager(new LinearLayoutManager(getContext()));"
            ),
        ],
        (
            "                // COLGRAM_CG88_SEEN_LIST_MINW = 1\n"
            "                int cgWMode = MeasureSpec.getMode(widthSpec);\n"
            "                int cgWSize = MeasureSpec.getSize(widthSpec);\n"
            "                int cgMinW = AndroidUtilities.dp(220);\n"
            "                if (cgWMode == MeasureSpec.UNSPECIFIED || cgWSize < AndroidUtilities.dp(160)) {\n"
            "                    widthSpec = MeasureSpec.makeMeasureSpec(Math.max(cgMinW, cgWSize), cgWMode == MeasureSpec.UNSPECIFIED ? MeasureSpec.AT_MOST : MeasureSpec.EXACTLY);\n"
            "                }\n"
            "                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(listViewTotalHeight, MeasureSpec.EXACTLY));\n"
            "            }\n"
            "        };\n"
            "        listView.setLayoutManager(new LinearLayoutManager(getContext()));"
        ),
        "MessageSeenView.createListView enforce min width on UNSPECIFIED measure (CG88)",
        marker="COLGRAM_CG88_SEEN_LIST_MINW = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 10. CG88: UserCell MATCH_PARENT name/read width, disable hardware gradient clip, outside badge & min width
    changed |= _patch_variants(
        path,
        [
            (
                "            nameView = new SimpleTextView(context);\n"
                "            nameView.setTextSize(16);\n"
                "            nameView.setEllipsizeByGradient(!LocaleController.isRTL);\n"
                "            nameView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
                "            ThemeBind.textColor(nameView, Theme.key_actionBarDefaultSubmenuItem, resourcesProvider);\n"
                "            nameView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);\n"
                "\n"
                "            statusBadgeComponent = new StatusBadgeComponent(this);\n"
                "            nameView.setDrawablePadding(AndroidUtilities.dp(3));\n"
                "\n"
                "            readView = new TextView(context);\n"
                "            readView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);\n"
                "            readView.setLines(1);\n"
                "            readView.setEllipsize(TextUtils.TruncateAt.END);\n"
                "            readView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
                "            ThemeBind.textColor(readView, Theme.key_windowBackgroundWhiteGrayText, resourcesProvider);\n"
                "            readView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);\n"
                "\n"
                "            if (LocaleController.isRTL) {\n"
                "                addView(avatarImageView, LayoutHelper.createFrame(34, 34, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 10, 0));\n"
                "                addView(nameView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.RIGHT | Gravity.TOP, 8, 5.33f, 55, 0));\n"
                "                addView(readView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.RIGHT | Gravity.TOP, 13, 19, 55, 0));\n"
                "            } else {\n"
                "                addView(avatarImageView, LayoutHelper.createFrame(34, 34, Gravity.LEFT | Gravity.CENTER_VERTICAL, 10f, 0, 0, 0));\n"
                "                addView(nameView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 55, 5.33f, 8, 0));\n"
                "                addView(readView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 55, 19, 13, 0));\n"
                "            }\n"
                "        }\n"
                "\n"
                "        @Override\n"
                "        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
                "            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(48), View.MeasureSpec.EXACTLY));\n"
                "        }"
            ),
        ],
        (
            "            // COLGRAM_CG88_SEEN_NAMES_FIX = 1\n"
            "            setMinimumWidth(AndroidUtilities.dp(220));\n"
            "            nameView = new SimpleTextView(context);\n"
            "            nameView.setTextSize(16);\n"
            "            nameView.setEllipsizeByGradient(false);\n"
            "            nameView.setRightDrawableOutside(true);\n"
            "            nameView.setRightPadding(AndroidUtilities.dp(4));\n"
            "            nameView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
            "            ThemeBind.textColor(nameView, Theme.key_actionBarDefaultSubmenuItem, resourcesProvider);\n"
            "            nameView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);\n"
            "\n"
            "            statusBadgeComponent = new StatusBadgeComponent(this);\n"
            "            nameView.setDrawablePadding(AndroidUtilities.dp(3));\n"
            "\n"
            "            readView = new TextView(context);\n"
            "            readView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);\n"
            "            readView.setLines(1);\n"
            "            readView.setEllipsize(TextUtils.TruncateAt.END);\n"
            "            readView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);\n"
            "            ThemeBind.textColor(readView, Theme.key_windowBackgroundWhiteGrayText, resourcesProvider);\n"
            "            readView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);\n"
            "\n"
            "            if (LocaleController.isRTL) {\n"
            "                addView(avatarImageView, LayoutHelper.createFrame(34, 34, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 10, 0));\n"
            "                addView(nameView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.RIGHT | Gravity.TOP, 8, 5.33f, 55, 0));\n"
            "                addView(readView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.RIGHT | Gravity.TOP, 13, 19, 55, 0));\n"
            "            } else {\n"
            "                addView(avatarImageView, LayoutHelper.createFrame(34, 34, Gravity.LEFT | Gravity.CENTER_VERTICAL, 10f, 0, 0, 0));\n"
            "                addView(nameView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 55, 5.33f, 8, 0));\n"
            "                addView(readView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 55, 19, 13, 0));\n"
            "            }\n"
            "        }\n"
            "\n"
            "        @Override\n"
            "        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
            "            int cgWMode = MeasureSpec.getMode(widthMeasureSpec);\n"
            "            int cgWSize = MeasureSpec.getSize(widthMeasureSpec);\n"
            "            int cgMinW = AndroidUtilities.dp(220);\n"
            "            if (cgWMode == MeasureSpec.UNSPECIFIED || cgWSize < AndroidUtilities.dp(160)) {\n"
            "                widthMeasureSpec = MeasureSpec.makeMeasureSpec(Math.max(cgMinW, cgWSize), MeasureSpec.EXACTLY);\n"
            "            }\n"
            "            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(48), View.MeasureSpec.EXACTLY));\n"
            "        }"
        ),
        "MessageSeenView.UserCell fix width collapse, gradient layer, outside badge & min width (CG88)",
        marker="COLGRAM_CG88_SEEN_NAMES_FIX = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 11. CG88: UserCell.setUser robust display name fallback + visibility/alpha/color guard
    changed |= _patch_variants(
        path,
        [
            (
                "            if (object != null) {\n"
                "                avatarDrawable.setInfo(currentAccount, object);\n"
                "                ImageLocation imageLocation = ImageLocation.getForUserOrChat(currentAccount, object, ImageLocation.TYPE_SMALL);\n"
                "                avatarImageView.setImage(imageLocation, \"50_50\", avatarDrawable, object);\n"
                "                nameView.setText(ContactsController.formatName(object));\n"
                "            }"
            ),
        ],
        (
            "            // COLGRAM_CG88_USERCELL_SETUSER_FIX = 1\n"
            "            if (object != null) {\n"
            "                avatarDrawable.setInfo(currentAccount, object);\n"
            "                ImageLocation imageLocation = ImageLocation.getForUserOrChat(currentAccount, object, ImageLocation.TYPE_SMALL);\n"
            "                avatarImageView.setImage(imageLocation, \"50_50\", avatarDrawable, object);\n"
            "                String cgDisplayName = \"\";\n"
            "                if (object instanceof TLRPC.User) {\n"
            "                    TLRPC.User cgU = (TLRPC.User) object;\n"
            "                    cgDisplayName = UserObject.getUserName(cgU);\n"
            "                    if (TextUtils.isEmpty(cgDisplayName)) {\n"
            "                        String cgUn = UserObject.getPublicUsername(cgU);\n"
            "                        if (!TextUtils.isEmpty(cgUn)) {\n"
            "                            cgDisplayName = \"@\" + cgUn;\n"
            "                        }\n"
            "                    }\n"
            "                    if (TextUtils.isEmpty(cgDisplayName)) {\n"
            "                        cgDisplayName = ContactsController.formatName(cgU);\n"
            "                    }\n"
            "                    if (TextUtils.isEmpty(cgDisplayName)) {\n"
            "                        cgDisplayName = \"Пользователь #\" + cgU.id;\n"
            "                    }\n"
            "                } else if (object instanceof TLRPC.Chat) {\n"
            "                    TLRPC.Chat cgC = (TLRPC.Chat) object;\n"
            "                    cgDisplayName = cgC.title != null ? cgC.title.trim() : \"\";\n"
            "                    if (TextUtils.isEmpty(cgDisplayName)) {\n"
            "                        cgDisplayName = ContactsController.formatName(cgC);\n"
            "                    }\n"
            "                    if (TextUtils.isEmpty(cgDisplayName)) {\n"
            "                        cgDisplayName = \"Чат #\" + cgC.id;\n"
            "                    }\n"
            "                } else {\n"
            "                    cgDisplayName = ContactsController.formatName(object);\n"
            "                }\n"
            "                int cgNameColor = Theme.getColor(Theme.key_actionBarDefaultSubmenuItem, resourcesProvider);\n"
            "                if ((cgNameColor >>> 24) == 0) {\n"
            "                    cgNameColor = Theme.getColor(Theme.key_dialogTextBlack, resourcesProvider);\n"
            "                    if ((cgNameColor >>> 24) == 0) {\n"
            "                        cgNameColor = 0xFFFFFFFF;\n"
            "                    }\n"
            "                    nameView.setTextColor(cgNameColor);\n"
            "                }\n"
            "                nameView.setVisibility(VISIBLE);\n"
            "                nameView.setAlpha(1f);\n"
            "                nameView.setText(cgDisplayName);\n"
            "                nameView.requestLayout();\n"
            "                nameView.invalidate();\n"
            "            }"
        ),
        "MessageSeenView.UserCell.setUser robust name fallback and visibility/color guard (CG88)",
        marker="COLGRAM_CG88_USERCELL_SETUSER_FIX = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_chat_activity_seen_and_menu(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ChatActivity.java"
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Pass themeDelegate into MessageSeenView & remove opaque solid background clash on swipe-back sub-page
    changed |= _patch_variants(
        path,
        [
            (
                "                if (showMessageSeen) {\n"
                "                    messageSeenView = new MessageSeenView(contentView.getContext(), currentAccount, message, currentChat);\n"
                "                    FrameLayout messageSeenLayout = new FrameLayout(contentView.getContext());\n"
                "                    messageSeenLayout.addView(messageSeenView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));\n"
                "                    MessageSeenView finalMessageSeenView = messageSeenView;\n"
                "\n"
                "                    ActionBarMenuSubItem cell = new ActionBarMenuSubItem(getParentActivity(), true, false, themeDelegate);\n"
                "                    cell.setItemHeight(44);\n"
                "                    cell.setTextAndIcon(LocaleController.getString(R.string.Back), R.drawable.msg_arrow_back);\n"
                "                    cell.getTextView().setPadding(LocaleController.isRTL ? 0 : AndroidUtilities.dp(40), 0, LocaleController.isRTL ? AndroidUtilities.dp(40) : 0, 0);\n"
                "\n"
                "                    FrameLayout backContainer = new FrameLayout(contentView.getContext());\n"
                "\n"
                "                    LinearLayout linearLayout = new LinearLayout(contentView.getContext());\n"
                "                    ThemeBind.backgroundColor(linearLayout, Theme.key_actionBarDefaultSubmenuBackground, getResourceProvider());\n"
                "                    linearLayout.setOrientation(LinearLayout.VERTICAL);"
            ),
            (
                "                if (showMessageSeen) {\n"
                "                    messageSeenView = new MessageSeenView(contentView.getContext(), currentAccount, message, currentChat);\n"
                "                    FrameLayout messageSeenLayout = new FrameLayout(contentView.getContext());\n"
                "                    messageSeenLayout.addView(messageSeenView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));\n"
                "                    MessageSeenView finalMessageSeenView = messageSeenView;\n"
                "\n"
                "                    ActionBarMenuSubItem cell = new ActionBarMenuSubItem(getParentActivity(), true, false, themeDelegate);\n"
                "                    cell.setItemHeight(44);\n"
                "                    cell.setTextAndIcon(LocaleController.getString(R.string.Back), R.drawable.msg_arrow_back);\n"
                "                    cell.getTextView().setPadding(LocaleController.isRTL ? 0 : AndroidUtilities.dp(40), 0, LocaleController.isRTL ? AndroidUtilities.dp(40) : 0, 0);\n"
                "\n"
                "                    FrameLayout backContainer = new FrameLayout(contentView.getContext());\n"
                "\n"
                "                    LinearLayout linearLayout = new LinearLayout(contentView.getContext());\n"
                "                    linearLayout.setBackgroundColor(getThemedColor(Theme.key_actionBarDefaultSubmenuBackground));\n"
                "                    linearLayout.setOrientation(LinearLayout.VERTICAL);"
            ),
        ],
        (
            "                if (showMessageSeen) {\n"
            "                    // COLGRAM_CG36_SEEN_SWIPEBACK = 1\n"
            "                    messageSeenView = new MessageSeenView(contentView.getContext(), currentAccount, message, currentChat, themeDelegate);\n"
            "                    FrameLayout messageSeenLayout = new FrameLayout(contentView.getContext());\n"
            "                    messageSeenLayout.addView(messageSeenView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));\n"
            "                    MessageSeenView finalMessageSeenView = messageSeenView;\n"
            "\n"
            "                    ActionBarMenuSubItem cell = new ActionBarMenuSubItem(getParentActivity(), true, false, themeDelegate);\n"
            "                    cell.setItemHeight(44);\n"
            "                    cell.setTextAndIcon(LocaleController.getString(R.string.Back), R.drawable.msg_arrow_back);\n"
            "                    cell.getTextView().setPadding(LocaleController.isRTL ? 0 : AndroidUtilities.dp(40), 0, LocaleController.isRTL ? AndroidUtilities.dp(40) : 0, 0);\n"
            "\n"
            "                    FrameLayout backContainer = new FrameLayout(contentView.getContext());\n"
            "\n"
            "                    LinearLayout linearLayout = new LinearLayout(contentView.getContext());\n"
            "                    ThemeBind.clear(linearLayout);\n"
            "                    linearLayout.setOrientation(LinearLayout.VERTICAL);"
        ),
        "ChatActivity.java pass themeDelegate to MessageSeenView & match Liquid Glass swipe-back surface (CG36)",
        marker="COLGRAM_CG36_SEEN_SWIPEBACK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Organize message context popup: stock Telegram actions FIRST, then native GapView separator,
    #    then Colgram actions cleanly below with Telegram destructive red tint on 'Удалить только у себя' (9990)
    changed |= _patch_variants(
        path,
        [
            (
                "                scrimPopupWindowItems = new ActionBarMenuSubItem[items.size()];\n"
                "                scrimPopupRedItem = null;\n"
                "                for (int a = 0, N = items.size(); a < N; a++) {\n"
                "                    final Integer option = options.get(a);\n"
                "                    if (option == OPTION_DELETE && showWelcomeMessageRevertOption(selectedObject)) {\n"
                "                        continue;\n"
                "                    }\n"
                "\n"
                "                    ActionBarMenuSubItem cell = new ActionBarMenuSubItem(getParentActivity(), a == 0, a == N - 1, themeDelegate);\n"
                "                    cell.setMinimumWidth(AndroidUtilities.dp(200));\n"
                "                    cell.setTextAndIcon(items.get(a), icons.get(a));"
            ),
            (
                "                scrimPopupWindowItems = new ActionBarMenuSubItem[items.size()];\n"
                "                for (int a = 0, N = items.size(); a < N; a++) {\n"
                "                    final Integer option = options.get(a);\n"
                "                    if (option == OPTION_DELETE && showWelcomeMessageRevertOption(selectedObject)) {\n"
                "                        continue;\n"
                "                    }\n"
                "\n"
                "                    ActionBarMenuSubItem cell = new ActionBarMenuSubItem(getParentActivity(), a == 0, a == N - 1, themeDelegate);\n"
                "                    cell.setMinimumWidth(AndroidUtilities.dp(200));\n"
                "                    cell.setTextAndIcon(items.get(a), icons.get(a));"
            ),
        ],
        (
            "                // COLGRAM_CG36_NATIVE_MSG_MENU_ORDER = 1\n"
            "                int colgramExtraSplitIndex = -1;\n"
            "                if (items.size() == options.size() && items.size() == icons.size() && items.size() > 1) {\n"
            "                    ArrayList<CharSequence> cgNativeItems = new ArrayList<>(items.size());\n"
            "                    ArrayList<Integer> cgNativeOptions = new ArrayList<>(options.size());\n"
            "                    ArrayList<Integer> cgNativeIcons = new ArrayList<>(icons.size());\n"
            "                    ArrayList<CharSequence> cgExtraItems = new ArrayList<>();\n"
            "                    ArrayList<Integer> cgExtraOptions = new ArrayList<>();\n"
            "                    ArrayList<Integer> cgExtraIcons = new ArrayList<>();\n"
            "                    CharSequence cgLocalDelItem = null;\n"
            "                    Integer cgLocalDelOpt = null;\n"
            "                    Integer cgLocalDelIcon = null;\n"
            "                    for (int cgIdx = 0; cgIdx < options.size(); cgIdx++) {\n"
            "                        int optId = options.get(cgIdx);\n"
            "                        if (optId == 9990) {\n"
            "                            cgLocalDelItem = items.get(cgIdx);\n"
            "                            cgLocalDelOpt = optId;\n"
            "                            cgLocalDelIcon = icons.get(cgIdx);\n"
            "                        } else if (optId >= 9988 && optId <= 9992) {\n"
            "                            cgExtraItems.add(items.get(cgIdx));\n"
            "                            cgExtraOptions.add(optId);\n"
            "                            cgExtraIcons.add(icons.get(cgIdx));\n"
            "                        } else {\n"
            "                            cgNativeItems.add(items.get(cgIdx));\n"
            "                            cgNativeOptions.add(optId);\n"
            "                            cgNativeIcons.add(icons.get(cgIdx));\n"
            "                        }\n"
            "                    }\n"
            "                    if (cgLocalDelOpt != null) {\n"
            "                        cgExtraItems.add(cgLocalDelItem);\n"
            "                        cgExtraOptions.add(cgLocalDelOpt);\n"
            "                        cgExtraIcons.add(cgLocalDelIcon);\n"
            "                    }\n"
            "                    if (!cgNativeOptions.isEmpty() && !cgExtraOptions.isEmpty()) {\n"
            "                        colgramExtraSplitIndex = cgNativeOptions.size();\n"
            "                        items.clear();\n"
            "                        options.clear();\n"
            "                        icons.clear();\n"
            "                        items.addAll(cgNativeItems);\n"
            "                        options.addAll(cgNativeOptions);\n"
            "                        icons.addAll(cgNativeIcons);\n"
            "                        items.addAll(cgExtraItems);\n"
            "                        options.addAll(cgExtraOptions);\n"
            "                        icons.addAll(cgExtraIcons);\n"
            "                    }\n"
            "                }\n"
            "                scrimPopupWindowItems = new ActionBarMenuSubItem[items.size()];\n"
            "                scrimPopupRedItem = null;\n"
            "                for (int a = 0, N = items.size(); a < N; a++) {\n"
            "                    final Integer option = options.get(a);\n"
            "                    if (option == OPTION_DELETE && showWelcomeMessageRevertOption(selectedObject)) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    if (a == colgramExtraSplitIndex) {\n"
            "                        popupLayout.addView(new ActionBarPopupWindow.GapView(contentView.getContext(), themeDelegate), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 8));\n"
            "                    }\n"
            "                    boolean cgRowTop = (a == 0) || (a == colgramExtraSplitIndex);\n"
            "                    boolean cgRowBottom = (a == N - 1) || (colgramExtraSplitIndex > 0 && a == colgramExtraSplitIndex - 1);\n"
            "                    ActionBarMenuSubItem cell = new ActionBarMenuSubItem(getParentActivity(), cgRowTop, cgRowBottom, themeDelegate);\n"
            "                    cell.setMinimumWidth(AndroidUtilities.dp(200));\n"
            "                    cell.setTextAndIcon(items.get(a), icons.get(a));\n"
            "                    if (option == 9990) {\n"
            "                        cell.setColorKeys(Theme.key_text_RedRegular, Theme.key_text_RedRegular);\n"
            "                        scrimPopupRedItem = cell;\n"
            "                        cell.setSelectorColorKey(Theme.key_text_RedRegular, .12f);\n"
            "                    }"
        ),
        "ChatActivity.java organize message context popup native-first with GapView & destructive tint (CG36)",
        marker="COLGRAM_CG36_NATIVE_MSG_MENU_ORDER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. CG88: Enforce min width >= 240dp on showMessageSeen swipe-back container so UserCell never collapses
    changed |= _patch_variants(
        path,
        [
            (
                "                    LinearLayout linearLayout = new LinearLayout(contentView.getContext());\n"
                "                    ThemeBind.clear(linearLayout);\n"
                "                    linearLayout.setOrientation(LinearLayout.VERTICAL);"
            ),
        ],
        (
            "                    // COLGRAM_CG88_SEEN_SWIPEBACK_MINW = 1\n"
            "                    LinearLayout linearLayout = new LinearLayout(contentView.getContext()) {\n"
            "                        @Override\n"
            "                        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
            "                            int cgWMode = MeasureSpec.getMode(widthMeasureSpec);\n"
            "                            int cgWSize = MeasureSpec.getSize(widthMeasureSpec);\n"
            "                            int cgMinW = AndroidUtilities.dp(240);\n"
            "                            if (cgWMode == MeasureSpec.UNSPECIFIED || cgWSize < AndroidUtilities.dp(220)) {\n"
            "                                widthMeasureSpec = MeasureSpec.makeMeasureSpec(Math.max(cgMinW, cgWSize), cgWMode == MeasureSpec.UNSPECIFIED ? MeasureSpec.AT_MOST : MeasureSpec.EXACTLY);\n"
            "                            }\n"
            "                            super.onMeasure(widthMeasureSpec, heightMeasureSpec);\n"
            "                        }\n"
            "                    };\n"
            "                    linearLayout.setMinimumWidth(AndroidUtilities.dp(240));\n"
            "                    ThemeBind.clear(linearLayout);\n"
            "                    linearLayout.setOrientation(LinearLayout.VERTICAL);"
        ),
        "ChatActivity.java enforce min width 240dp on MessageSeenView swipeback container (CG88)",
        marker="COLGRAM_CG88_SEEN_SWIPEBACK_MINW = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_settings_cells_alignment(repo_path: str, eol_patch_fn=None) -> bool:
    cells_dir = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Cells"
    )
    changed = False

    # 1. TextSettingsCell: align colorful squircle rows to Telegram 12.x 64dp text & divider inset
    ts_path = os.path.join(cells_dir, "TextSettingsCell.java")
    if os.path.isfile(ts_path):
        changed |= _patch_variants(
            ts_path,
            [
                (
                    "        int leftMarginPx = AndroidUtilities.dp(imageView.getVisibility() == VISIBLE ? 58 : padding);\n"
                    "        int rightMarginPx = AndroidUtilities.dp(Math.max(12, padding - 4));\n"
                    "        int innerW = Math.max(0, totalW - getPaddingLeft() - getPaddingRight() - leftMarginPx - rightMarginPx);\n"
                    "        if (valueImageView.getVisibility() == VISIBLE) {\n"
                    "            valueImageView.measure(MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
                    "        }\n"
                    "        if (imageView.getVisibility() == VISIBLE) {\n"
                    "            if (imageViewIsColorful) {\n"
                    "                imageView.measure(MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY));"
                ),
            ],
            (
                "        // COLGRAM_CG36_SETTINGS_CELL_ALIGN = 1\n"
                "        int leftMarginPx = AndroidUtilities.dp(imageView.getVisibility() == VISIBLE ? (imageViewIsColorful ? 64 : 58) : padding);\n"
                "        int rightMarginPx = AndroidUtilities.dp(Math.max(12, padding - 4));\n"
                "        int innerW = Math.max(0, totalW - getPaddingLeft() - getPaddingRight() - leftMarginPx - rightMarginPx);\n"
                "        if (valueImageView.getVisibility() == VISIBLE) {\n"
                "            valueImageView.measure(MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
                "        }\n"
                "        if (imageView.getVisibility() == VISIBLE) {\n"
                "            if (imageViewIsColorful) {\n"
                "                imageView.measure(MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(29), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(29), MeasureSpec.EXACTLY));"
            ),
            "TextSettingsCell.onMeasure unify colorful icon 29dp & 64dp text inset (CG36)",
            marker="COLGRAM_CG36_SETTINGS_CELL_ALIGN = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            ts_path,
            [
                (
                    "            if (LocaleController.isRTL) {\n"
                    "                params.rightMargin = AndroidUtilities.dp(58);\n"
                    "            } else {\n"
                    "                params.leftMargin = AndroidUtilities.dp(58);\n"
                    "            }\n"
                    "        }\n"
                    "        textView.setLayoutParams(params);\n"
                    "        requestLayout();\n"
                    "    }\n"
                    "\n"
                    "    public void setEnabled(boolean value, ArrayList<Animator> animators) {"
                ),
            ],
            (
                "            // COLGRAM_CG36_COLORFUL_MARGIN = 1\n"
                "            if (LocaleController.isRTL) {\n"
                "                params.rightMargin = AndroidUtilities.dp(64);\n"
                "            } else {\n"
                "                params.leftMargin = AndroidUtilities.dp(64);\n"
                "            }\n"
                "            if (imageView.getLayoutParams() instanceof MarginLayoutParams) {\n"
                "                MarginLayoutParams ivLp = (MarginLayoutParams) imageView.getLayoutParams();\n"
                "                ivLp.leftMargin = AndroidUtilities.dp(18);\n"
                "                ivLp.rightMargin = AndroidUtilities.dp(18);\n"
                "                imageView.setLayoutParams(ivLp);\n"
                "            }\n"
                "        }\n"
                "        textView.setLayoutParams(params);\n"
                "        requestLayout();\n"
                "    }\n"
                "\n"
                "    public void setEnabled(boolean value, ArrayList<Animator> animators) {"
            ),
            "TextSettingsCell.setColorfulIcon unify 18dp icon margin & 64dp text margin (CG36)",
            marker="COLGRAM_CG36_COLORFUL_MARGIN = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            ts_path,
            [
                "            int offset = AndroidUtilities.dp(imageView.getVisibility() == View.VISIBLE ? 58 : 20);",
            ],
            "            // COLGRAM_CG36_DIVIDER_ALIGN = 1\n"
            "            int offset = AndroidUtilities.dp(imageView.getVisibility() == View.VISIBLE ? (imageViewIsColorful ? 64 : 58) : 20);",
            "TextSettingsCell.dispatchDraw align colorful divider to 64dp (CG36)",
            marker="COLGRAM_CG36_DIVIDER_ALIGN = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 2. TextCheckCell: unify 64dp text & divider inset
    tc_path = os.path.join(cells_dir, "TextCheckCell.java")
    if os.path.isfile(tc_path):
        changed |= _patch_variants(
            tc_path,
            [
                "        int iconMargin = AndroidUtilities.dp(62);",
            ],
            "        // COLGRAM_CG36_CHECK_MARGIN = 1\n"
            "        int iconMargin = AndroidUtilities.dp(64);",
            "TextCheckCell.setColorfullIcon unify 64dp text inset (CG36)",
            marker="COLGRAM_CG36_CHECK_MARGIN = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            tc_path,
            [
                "                    int divLeft = imageView.getVisibility() == VISIBLE ? AndroidUtilities.dp(62) : AndroidUtilities.dp(padding);",
            ],
            "                    // COLGRAM_CG36_CHECK_DIVIDER = 1\n"
            "                    int divLeft = imageView.getVisibility() == VISIBLE ? AndroidUtilities.dp(64) : AndroidUtilities.dp(padding);",
            "TextCheckCell.onDraw align divider to 64dp (CG36)",
            marker="COLGRAM_CG36_CHECK_DIVIDER = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 3. TextDetailSettingsCell: align compact 29dp squircle dividers to 64dp (keep stock 52dp icons at 71dp)
    td_path = os.path.join(cells_dir, "TextDetailSettingsCell.java")
    if os.path.isfile(td_path):
        changed |= _patch_variants(
            td_path,
            [
                "            canvas.drawLine(LocaleController.isRTL ? 0 : AndroidUtilities.dp(imageView.getVisibility() == VISIBLE ? 71 : 20), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(imageView.getVisibility() == VISIBLE ? 71 : 20) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);",
            ],
            "            // COLGRAM_CG36_DETAIL_DIVIDER = 1\n"
            "            int cgDivInset = imageView.getVisibility() == VISIBLE ? (imageView.getWidth() > 0 && imageView.getWidth() <= AndroidUtilities.dp(34) ? 64 : 71) : 20;\n"
            "            canvas.drawLine(LocaleController.isRTL ? 0 : AndroidUtilities.dp(cgDivInset), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(cgDivInset) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);",
            "TextDetailSettingsCell.onDraw align 29dp squircle divider to 64dp (CG36)",
            marker="COLGRAM_CG36_DETAIL_DIVIDER = 1",
            eol_patch_fn=eol_patch_fn,
        )

    return changed


def _patch_item_menu_seen_views(repo_path: str, eol_patch_fn=None) -> bool:
    ui_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    changed = False
    for fname in ("PollItemMenu.java", "TodoItemMenu.java"):
        fpath = os.path.join(ui_dir, fname)
        if not os.path.isfile(fpath):
            continue
        changed |= _patch_variants(
            fpath,
            [
                "            messageSeenView = new MessageSeenView(getContext(), chatActivity.getCurrentAccount(), message, chatActivity.currentChat);",
            ],
            (
                "            // COLGRAM_CG88_ITEMMENU_SEEN_FIX = 1\n"
                "            messageSeenView = new MessageSeenView(getContext(), chatActivity.getCurrentAccount(), message, chatActivity.currentChat, resourcesProvider);"
            ),
            f"{fname} pass resourcesProvider to MessageSeenView (CG88)",
            marker="COLGRAM_CG88_ITEMMENU_SEEN_FIX = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            fpath,
            [
                (
                    "            LinearLayout linearLayout = new LinearLayout(getContext());\n"
                    "            ThemeBind.backgroundColor(linearLayout, Theme.key_actionBarDefaultSubmenuBackground, resourcesProvider);\n"
                    "            linearLayout.setOrientation(LinearLayout.VERTICAL);"
                ),
                (
                    "            LinearLayout linearLayout = new LinearLayout(getContext());\n"
                    "            linearLayout.setBackgroundColor(Theme.getColor(Theme.key_actionBarDefaultSubmenuBackground, resourcesProvider));\n"
                    "            linearLayout.setOrientation(LinearLayout.VERTICAL);"
                ),
            ],
            (
                "            // COLGRAM_CG88_ITEMMENU_SEEN_MINW = 1\n"
                "            LinearLayout linearLayout = new LinearLayout(getContext()) {\n"
                "                @Override\n"
                "                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
                "                    int cgWMode = MeasureSpec.getMode(widthMeasureSpec);\n"
                "                    int cgWSize = MeasureSpec.getSize(widthMeasureSpec);\n"
                "                    int cgMinW = AndroidUtilities.dp(240);\n"
                "                    if (cgWMode == MeasureSpec.UNSPECIFIED || cgWSize < AndroidUtilities.dp(220)) {\n"
                "                        widthMeasureSpec = MeasureSpec.makeMeasureSpec(Math.max(cgMinW, cgWSize), cgWMode == MeasureSpec.UNSPECIFIED ? MeasureSpec.AT_MOST : MeasureSpec.EXACTLY);\n"
                "                    }\n"
                "                    super.onMeasure(widthMeasureSpec, heightMeasureSpec);\n"
                "                }\n"
                "            };\n"
                "            linearLayout.setMinimumWidth(AndroidUtilities.dp(240));\n"
                "            ThemeBind.backgroundColor(linearLayout, Theme.key_actionBarDefaultSubmenuBackground, resourcesProvider);\n"
                "            linearLayout.setOrientation(LinearLayout.VERTICAL);"
            ),
            f"{fname} enforce min width 240dp on MessageSeenView container (CG88)",
            marker="COLGRAM_CG88_ITEMMENU_SEEN_MINW = 1",
            eol_patch_fn=eol_patch_fn,
        )
    return changed


def apply_cg36_tg_menus_patches(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False
    changed |= _patch_message_seen_view(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity_seen_and_menu(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_item_menu_seen_views(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_settings_cells_alignment(repo_path, eol_patch_fn=eol_patch_fn)
    return changed


apply = apply_cg36_tg_menus_patches

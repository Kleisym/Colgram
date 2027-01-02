#!/usr/bin/env python3
"""
CG28 Track 4 upstream patches: Local Profile Gifts & Visual Profile Customization Studio (#970).

Called from scripts/apply-patches.py as:
    cg28_local_profile_patches.apply(repo_path, patch_file, _patch_file_eol)

Guarantees:
- Strictly read-time cosmetics overlays (ZERO TLRPC.User / UserFull in-place mutation,
  ZERO global UserConfig.isPremium() flip).
- ZERO server RPCs for local gifts (ProfileGiftsView, ProfileGiftsContainer, StarsController,
  StarGiftSheet all guard local gifts via ColgramLocalProfileHelper.isLocalGift / isLocalSlug).
- Strictly 2-pass idempotent (0 misses, 0 Pass-2 rewrites) preserving exact file EOLs.
"""

import os


def _join(repo_path: str, rel: str) -> str:
    return os.path.join(repo_path, *rel.split("/"))


def _read_norm(path: str) -> str:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        return fh.read().replace("\r\n", "\n")


def _patch_once(path: str, anchor: str, replacement: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if not os.path.isfile(path):
        eol_patch_fn(path, anchor, replacement, label)
        return
    norm = _read_norm(path)
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if (marker and marker in norm) or _tlm.is_replacement_present(norm, replacement.replace("\r\n", "\n")):
        return
    eol_patch_fn(path, anchor, replacement, label)


def _patch_upgrade(path: str, pristine_anchor: str, old_anchor: str, replacement: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if not os.path.isfile(path):
        eol_patch_fn(path, pristine_anchor, replacement, label)
        return
    norm = _read_norm(path)
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    repl_n = replacement.replace("\r\n", "\n")
    if (marker and marker in norm) or _tlm.is_replacement_present(norm, repl_n):
        return
    if old_anchor:
        matched = _tlm.find_matching_anchor(norm, old_anchor.replace("\r\n", "\n"), repl_n)
        if matched is not None:
            eol_patch_fn(path, matched[0], matched[1], label)
            return
    eol_patch_fn(path, pristine_anchor, replacement, label)


def _patch_variants(path: str, anchors: list, replacement: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if not os.path.isfile(path):
        eol_patch_fn(path, anchors[-1], replacement, label)
        return
    norm = _read_norm(path)
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    repl_n = replacement.replace("\r\n", "\n")
    if (marker and marker in norm) or _tlm.is_replacement_present(norm, repl_n):
        return
    for anchor in anchors:
        if anchor:
            matched = _tlm.find_matching_anchor(norm, anchor.replace("\r\n", "\n"), repl_n)
            if matched is not None:
                eol_patch_fn(path, matched[0], matched[1], label)
                return
    eol_patch_fn(path, anchors[-1], replacement, label)


# ---------------------------------------------------------------------------
# 1. ProfileGiftsView.java
# ---------------------------------------------------------------------------

def _patch_profile_gifts_view(repo_path: str, eol_patch_fn) -> None:
    path = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Stars/ProfileGiftsView.java")

    # 1a. Attach / detach null-safe emojiDrawable + offline RLottieDrawable lifecycle
    _patch_variants(
        path,
        [
            "        for (Gift gift : gifts) {\n"
            "            gift.emojiDrawable.addView(this);\n"
            "            if (gift.symbol != null) {\n"
            "                gift.symbol.attach(this);\n"
            "            }\n"
            "        }",
            "        for (Gift gift : gifts) {\n"
            "            gift.emojiDrawable.addView(this);\n"
            "        }",
        ],
        "        for (Gift gift : gifts) {\n"
        "            if (gift.emojiDrawable != null) gift.emojiDrawable.addView(this);\n"
        "            if (gift.symbol != null) gift.symbol.attach(this);\n"
        "            if (gift.colgramOfflineDrawable != null) gift.colgramOfflineDrawable.start();\n"
        "        }",
        "ProfileGiftsView attach null-safe + offline RLottie",
        eol_patch_fn,
        marker="gift.colgramOfflineDrawable != null) gift.colgramOfflineDrawable.start()",
    )
    _patch_variants(
        path,
        [
            "        for (Gift gift : gifts) {\n"
            "            gift.emojiDrawable.removeView(this);\n"
            "            if (gift.symbol != null) {\n"
            "                gift.symbol.detach(this);\n"
            "            }\n"
            "        }",
            "        for (Gift gift : gifts) {\n"
            "            gift.emojiDrawable.removeView(this);\n"
            "        }",
        ],
        "        for (Gift gift : gifts) {\n"
        "            if (gift.emojiDrawable != null) gift.emojiDrawable.removeView(this);\n"
        "            if (gift.symbol != null) gift.symbol.detach(this);\n"
        "            if (gift.colgramOfflineDrawable != null) gift.colgramOfflineDrawable.stop();\n"
        "        }",
        "ProfileGiftsView detach null-safe + offline RLottie",
        eol_patch_fn,
        marker="gift.colgramOfflineDrawable != null) gift.colgramOfflineDrawable.stop()",
    )

    # 1b. Backdrop null safety + regular local gift ctor + visual fingerprint + colgramOfflineDrawable
    _pgv_has_135 = os.path.isfile(path) and "private final TLRPC.Document patternDocument;" in open(path, "r", encoding="utf-8", errors="ignore").read()
    _patch_variants(
        path,
        [
            "        public final int color;\n"
            "        public final String slug;\n"
            "        private final TLRPC.Document patternDocument;\n"
            "        private StarsReactionsSheet.Particles particles;\n\n"
            "        public int position = -1;\n\n"
            "        public Gift(TL_stars.TL_starGiftUnique gift) {\n"
            "            id = gift.id;\n"
            "            document = gift.getDocument();\n"
            "            documentId = document == null ? 0 : document.id;\n"
            "            final TLGen_StarGiftAttribute_starGiftAttributeBackdrop backdrop = findAttribute(gift.attributes, TLGen_StarGiftAttribute_starGiftAttributeBackdrop.class);\n"
            "            color = backdrop.center_color | 0xFF000000;\n"
            "            slug = gift.slug;\n"
            "            final TLGen_StarGiftAttribute_starGiftAttributePattern pattern = findAttribute(gift.attributes, TLGen_StarGiftAttribute_starGiftAttributePattern.class);\n"
            "            patternDocument = pattern == null ? null : pattern.document;\n"
            "            initParticles();\n"
            "        }\n\n"
            "        public Gift(TLRPC.TL_emojiStatusCollectible status) {\n"
            "            id = status.collectible_id;\n"
            "            document = null;\n"
            "            documentId = status.document_id;\n"
            "            color = status.center_color | 0xFF000000;\n"
            "            slug = status.slug;\n"
            "            patternDocument = null;\n"
            "            initParticles();\n"
            "        }\n\n"
            "        private void initParticles() {\n"
            "            particles = new StarsReactionsSheet.Particles(StarsReactionsSheet.Particles.TYPE_RADIAL, 6);\n"
            "            final float gsz = dp(36);\n"
            "            particles.bounds.set(-gsz / 2.0f, -gsz / 2.0f, gsz / 2.0f, gsz / 2.0f);\n"
            "        }\n\n"
            "        public boolean equals(Gift b) {\n"
            "            return b != null && b.id == id;\n"
            "        }",
            "        public final long id;\n"
            "        public final TLRPC.Document document;\n"
            "        public final long documentId;\n"
            "        public final int color, edgeColor;\n"
            "        public final String slug;\n"
            "        private StarsReactionsSheet.Particles particles;\n\n"
            "        public int position = -1;\n\n"
            "        public Gift(TL_stars.TL_starGiftUnique gift) {\n"
            "            id = gift.id;\n"
            "            document = gift.getDocument();\n"
            "            documentId = document == null ? 0 : document.id;\n"
            "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(gift.attributes, TL_stars.starGiftAttributeBackdrop.class);\n"
            "            color = backdrop.center_color | 0xFF000000;\n"
            "            edgeColor = backdrop.edge_color | 0xFF000000;\n"
            "            slug = gift.slug;\n"
            "            initParticles();\n"
            "        }\n\n"
            "        public Gift(TLRPC.TL_emojiStatusCollectible status) {\n"
            "            id = status.collectible_id;\n"
            "            document = null;\n"
            "            documentId = status.document_id;\n"
            "            color = status.center_color | 0xFF000000;\n"
            "            edgeColor = status.edge_color | 0xFF000000;\n"
            "            slug = status.slug;\n"
            "            initParticles();\n"
            "        }\n\n"
            "        private void initParticles() {\n"
            "            particles = new StarsReactionsSheet.Particles(StarsReactionsSheet.Particles.TYPE_RADIAL, 6);\n"
            "            final float gsz = dp(36);\n"
            "            particles.bounds.set(-gsz / 2.0f, -gsz / 2.0f, gsz / 2.0f, gsz / 2.0f);\n"
            "        }\n\n"
            "        public boolean equals(Gift b) {\n"
            "            return b != null && b.id == id;\n"
            "        }",
        ],
        (
            "        public final int color;\n"
            "        public final String slug;\n"
            "        public final String colgramVisualKey;\n"
            "        private final TLRPC.Document patternDocument;\n"
            "        private StarsReactionsSheet.Particles particles;\n\n"
            "        public int position = -1;\n\n"
            "        public Gift(TL_stars.TL_starGiftUnique gift) {\n"
            "            id = gift.id;\n"
            "            document = gift.getDocument();\n"
            "            documentId = document == null ? 0 : document.id;\n"
            "            final TLGen_StarGiftAttribute_starGiftAttributeBackdrop backdrop = findAttribute(gift.attributes, TLGen_StarGiftAttribute_starGiftAttributeBackdrop.class);\n"
            "            color = backdrop != null ? (backdrop.center_color | 0xFF000000) : 0xFF5B7DA6;\n"
            "            slug = gift.slug;\n"
            "            final TLGen_StarGiftAttribute_starGiftAttributePattern pattern = findAttribute(gift.attributes, TLGen_StarGiftAttribute_starGiftAttributePattern.class);\n"
            "            patternDocument = pattern == null ? null : pattern.document;\n"
            "            colgramVisualKey = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftVisualKey(currentAccount, gift);\n"
            "            initParticles();\n"
            "        }\n\n"
            "        public Gift(TL_stars.StarGift gift, int bgColor) {\n"
            "            id = gift.id;\n"
            "            document = gift.getDocument();\n"
            "            documentId = document == null ? 0 : document.id;\n"
            "            color = bgColor | 0xFF000000;\n"
            "            slug = gift.slug;\n"
            "            patternDocument = null;\n"
            "            colgramVisualKey = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftVisualKey(currentAccount, gift);\n"
            "            initParticles();\n"
            "        }\n\n"
            "        public Gift(TLRPC.TL_emojiStatusCollectible status) {\n"
            "            id = status.collectible_id;\n"
            "            document = null;\n"
            "            documentId = status.document_id;\n"
            "            color = status.center_color | 0xFF000000;\n"
            "            slug = status.slug;\n"
            "            patternDocument = null;\n"
            "            colgramVisualKey = status.document_id + \":\" + color;\n"
            "            initParticles();\n"
            "        }\n\n"
            "        private void initParticles() {\n"
            "            particles = new StarsReactionsSheet.Particles(StarsReactionsSheet.Particles.TYPE_RADIAL, 6);\n"
            "            final float gsz = dp(36);\n"
            "            particles.bounds.set(-gsz / 2.0f, -gsz / 2.0f, gsz / 2.0f, gsz / 2.0f);\n"
            "        }\n\n"
            "        public boolean equals(Gift b) {\n"
            "            if (b == null || b.id != id) return false;\n"
            "            return colgramVisualKey == null ? b.colgramVisualKey == null : colgramVisualKey.equals(b.colgramVisualKey);\n"
            "        }"
            if _pgv_has_135 else
            "        public final long id;\n"
            "        public final TLRPC.Document document;\n"
            "        public final long documentId;\n"
            "        public final int color, edgeColor;\n"
        "        public final String slug;\n"
        "        public final String colgramVisualKey;\n"
        "        private StarsReactionsSheet.Particles particles;\n\n"
        "        public int position = -1;\n\n"
        "        public Gift(TL_stars.TL_starGiftUnique gift) {\n"
        "            id = gift.id;\n"
        "            document = gift.getDocument();\n"
        "            documentId = document == null ? 0 : document.id;\n"
        "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(gift.attributes, TL_stars.starGiftAttributeBackdrop.class);\n"
        "            color = backdrop != null ? (backdrop.center_color | 0xFF000000) : 0xFF5B7DA6;\n"
        "            edgeColor = backdrop != null ? (backdrop.edge_color | 0xFF000000) : 0xFF3E5A82;\n"
        "            slug = gift.slug;\n"
        "            colgramVisualKey = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftVisualKey(currentAccount, gift);\n"
        "            initParticles();\n"
        "        }\n\n"
        "        public Gift(TL_stars.StarGift gift, int bgColor) {\n"
        "            id = gift.id;\n"
        "            document = gift.getDocument();\n"
        "            documentId = document == null ? 0 : document.id;\n"
        "            color = bgColor | 0xFF000000;\n"
        "            edgeColor = bgColor | 0xFF000000;\n"
        "            slug = gift.slug;\n"
        "            colgramVisualKey = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftVisualKey(currentAccount, gift);\n"
        "            initParticles();\n"
        "        }\n\n"
        "        public Gift(TLRPC.TL_emojiStatusCollectible status) {\n"
        "            id = status.collectible_id;\n"
        "            document = null;\n"
        "            documentId = status.document_id;\n"
        "            color = status.center_color | 0xFF000000;\n"
        "            edgeColor = status.edge_color | 0xFF000000;\n"
        "            slug = status.slug;\n"
        "            colgramVisualKey = status.document_id + \":\" + color;\n"
        "            initParticles();\n"
        "        }\n\n"
        "        private void initParticles() {\n"
        "            particles = new StarsReactionsSheet.Particles(StarsReactionsSheet.Particles.TYPE_RADIAL, 6);\n"
        "            final float gsz = dp(36);\n"
        "            particles.bounds.set(-gsz / 2.0f, -gsz / 2.0f, gsz / 2.0f, gsz / 2.0f);\n"
        "        }\n\n"
        "        public boolean equals(Gift b) {\n"
        "            if (b == null || b.id != id) return false;\n"
        "            return colgramVisualKey == null ? b.colgramVisualKey == null : colgramVisualKey.equals(b.colgramVisualKey);\n"
        "        }"
        ),
        "ProfileGiftsView Gift backdrop null safety + regular local ctor + visualKey",
        eol_patch_fn,
        marker="public final String colgramVisualKey;",
    )
    _patch_variants(
        path,
        [
            "        public AnimatedEmojiDrawable emojiDrawable;\n"
            "        public AnimatedFloat animatedFloat;\n\n"
            "        public final RectF bounds = new RectF();\n"
            "        public final ButtonBounce bounce = new ButtonBounce(ProfileGiftsView.this);\n\n"
            "        public void copy(Gift b) {\n"
            "            gradient = b.gradient;\n"
            "            emojiDrawable = b.emojiDrawable;\n"
            "            gradientPaint = b.gradientPaint;\n"
            "            drop = b.drop;\n"
            "            sparkles = b.sparkles;\n"
            "            symbol = b.symbol;\n"
            "            hasIcon = b.hasIcon;\n"
            "            animatedFloat = b.animatedFloat;\n"
            "            particles = b.particles;\n"
            "            position = b.position;\n"
            "        }",
            "        public AnimatedEmojiDrawable emojiDrawable;\n"
            "        public AnimatedFloat animatedFloat;\n\n"
            "        public final RectF bounds = new RectF();\n"
            "        public final ButtonBounce bounce = new ButtonBounce(ProfileGiftsView.this);\n\n"
            "        public void copy(Gift b) {\n"
            "            gradient = b.gradient;\n"
            "            emojiDrawable = b.emojiDrawable;\n"
            "            gradientPaint = b.gradientPaint;\n"
            "            bubblePaint = b.bubblePaint;\n"
            "            animatedFloat = b.animatedFloat;\n"
            "            particles = b.particles;\n"
            "            position = b.position;\n"
            "        }",
            "        public AnimatedEmojiDrawable emojiDrawable;\n"
            "        public AnimatedFloat animatedFloat;\n\n"
            "        public final RectF bounds = new RectF();\n"
            "        public final ButtonBounce bounce = new ButtonBounce(ProfileGiftsView.this);\n\n"
            "        public void copy(Gift b) {\n"
            "            gradient = b.gradient;\n"
            "            emojiDrawable = b.emojiDrawable;\n"
            "            gradientPaint = b.gradientPaint;\n"
            "            animatedFloat = b.animatedFloat;\n"
            "            particles = b.particles;\n"
            "            position = b.position;\n"
            "        }",
        ],
        (
            "        public AnimatedEmojiDrawable emojiDrawable;\n"
            "        public org.telegram.ui.Components.RLottieDrawable colgramOfflineDrawable;\n"
            "        public AnimatedFloat animatedFloat;\n\n"
            "        public final RectF bounds = new RectF();\n"
            "        public final ButtonBounce bounce = new ButtonBounce(ProfileGiftsView.this);\n\n"
            "        public void copy(Gift b) {\n"
            "            gradient = b.gradient;\n"
            "            emojiDrawable = b.emojiDrawable;\n"
            "            colgramOfflineDrawable = b.colgramOfflineDrawable;\n"
            "            gradientPaint = b.gradientPaint;\n"
            "            drop = b.drop;\n"
            "            sparkles = b.sparkles;\n"
            "            symbol = b.symbol;\n"
            "            hasIcon = b.hasIcon;\n"
            "            animatedFloat = b.animatedFloat;\n"
            "            particles = b.particles;\n"
            "            position = b.position;\n"
            "        }"
            if _pgv_has_135 else
            "        public AnimatedEmojiDrawable emojiDrawable;\n"
            "        public org.telegram.ui.Components.RLottieDrawable colgramOfflineDrawable;\n"
            "        public AnimatedFloat animatedFloat;\n\n"
            "        public final RectF bounds = new RectF();\n"
            "        public final ButtonBounce bounce = new ButtonBounce(ProfileGiftsView.this);\n\n"
            "        public void copy(Gift b) {\n"
            "            gradient = b.gradient;\n"
            "            emojiDrawable = b.emojiDrawable;\n"
            "            colgramOfflineDrawable = b.colgramOfflineDrawable;\n"
            "            gradientPaint = b.gradientPaint;\n"
            "            bubblePaint = b.bubblePaint;\n"
            "            animatedFloat = b.animatedFloat;\n"
            "            particles = b.particles;\n"
            "            position = b.position;\n"
            "        }"
        ),
        "ProfileGiftsView Gift colgramOfflineDrawable field + copy",
        eol_patch_fn,
        marker="colgramOfflineDrawable = b.colgramOfflineDrawable;",
    )
    _patch_variants(
        path,
        [
            "                emojiDrawable.setBounds(-side / 2, -side / 2, side / 2, side / 2);\n"
            "                emojiDrawable.setAlpha((int) (0xFF * bubbleAlpha));\n"
            "                emojiDrawable.draw(canvas);\n"
            "                canvas.restore();\n"
            "            }",
            "            if (emojiDrawable != null) {\n"
            "                final int sz = dp(BUBBLE_GIFT);\n"
            "                emojiDrawable.setBounds(-sz / 2, -sz / 2, sz / 2, sz / 2);\n"
            "                emojiDrawable.setAlpha((int) (0xFF * bubbleAlpha));\n"
            "                emojiDrawable.draw(canvas);\n"
            "            }",
        ],
        (
            "                emojiDrawable.setBounds(-side / 2, -side / 2, side / 2, side / 2);\n"
            "                emojiDrawable.setAlpha((int) (0xFF * bubbleAlpha));\n"
            "                emojiDrawable.draw(canvas);\n"
            "                canvas.restore();\n"
            "            } else if (colgramOfflineDrawable != null) {\n"
            "                canvas.save();\n"
            "                canvas.translate(bubbleX, bubbleY);\n"
            "                final int side = (int) (r * BUBBLE_GIFT / BUBBLE_RADIUS);\n"
            "                colgramOfflineDrawable.setBounds(-side / 2, -side / 2, side / 2, side / 2);\n"
            "                colgramOfflineDrawable.setAlpha((int) (0xFF * bubbleAlpha));\n"
            "                colgramOfflineDrawable.draw(canvas);\n"
            "                canvas.restore();\n"
            "            }"
            if _pgv_has_135 else
            "            if (emojiDrawable != null) {\n"
            "                final int sz = dp(BUBBLE_GIFT);\n"
            "                emojiDrawable.setBounds(-sz / 2, -sz / 2, sz / 2, sz / 2);\n"
            "                emojiDrawable.setAlpha((int) (0xFF * bubbleAlpha));\n"
            "                emojiDrawable.draw(canvas);\n"
            "            } else if (colgramOfflineDrawable != null) {\n"
            "                final int sz = dp(BUBBLE_GIFT);\n"
            "                colgramOfflineDrawable.setBounds(-sz / 2, -sz / 2, sz / 2, sz / 2);\n"
            "                colgramOfflineDrawable.setAlpha((int) (0xFF * bubbleAlpha));\n"
            "                colgramOfflineDrawable.draw(canvas);\n"
            "            }"
        ),
        "ProfileGiftsView drawBubble offline RLottie fallback",
        eol_patch_fn,
        marker="colgramOfflineDrawable.setAlpha((int) (0xFF * bubbleAlpha));",
    )
    _patch_once(
        path,
        "            if (emojiDrawable != null) {\n"
        "                final int sz = dp(24);\n"
        "                emojiDrawable.setBounds(-sz / 2, -sz / 2, sz / 2, sz / 2);\n"
        "                emojiDrawable.setAlpha((int) (0xFF * alpha));\n"
        "                emojiDrawable.draw(canvas);\n"
        "            }",
        "            if (emojiDrawable != null) {\n"
        "                final int sz = dp(24);\n"
        "                emojiDrawable.setBounds(-sz / 2, -sz / 2, sz / 2, sz / 2);\n"
        "                emojiDrawable.setAlpha((int) (0xFF * alpha));\n"
        "                emojiDrawable.draw(canvas);\n"
        "            } else if (colgramOfflineDrawable != null) {\n"
        "                final int sz = dp(26);\n"
        "                colgramOfflineDrawable.setBounds(-sz / 2, -sz / 2, sz / 2, sz / 2);\n"
        "                colgramOfflineDrawable.setAlpha((int) (0xFF * alpha));\n"
        "                colgramOfflineDrawable.draw(canvas);\n"
        "            }",
        "ProfileGiftsView draw offline RLottie fallback",
        eol_patch_fn,
        marker="else if (colgramOfflineDrawable != null)",
    )

    # 1c. update(): enable for local gifts, expand slots up to 12, offline RLottie fallback
    _patch_variants(
        path,
        [
            "        if (!MessagesController.getInstance(currentAccount).config.enableGiftsInProfile.get()) {\n"
            "            return;\n"
            "        }\n\n"
            "        maxCount = MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get();",
            "        if (!MessagesController.getInstance(currentAccount).enableGiftsInProfile) {\n"
            "            return;\n"
            "        }\n\n"
            "        maxCount = MessagesController.getInstance(currentAccount).stargiftsPinnedToTopLimit;",
        ],
        "        final boolean colgramHasLocal = org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts(currentAccount, dialogId);\n"
        "        if (!MessagesController.getInstance(currentAccount).config.enableGiftsInProfile.get() && !colgramHasLocal) {\n"
        "            return;\n"
        "        }\n\n"
        "        maxCount = MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get();\n"
        "        if (colgramHasLocal) {\n"
        "            int localPinned = org.colgram.core.ColgramLocalProfileStore.getPinnedGifts(currentAccount).size();\n"
        "            maxCount = Math.min(12, Math.max(maxCount, localPinned));\n"
        "        }",
        "ProfileGiftsView update allow local gifts + expand maxCount to 12",
        eol_patch_fn,
        marker="colgramHasLocal = org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts",
    )
    _patch_upgrade(
        path,
        "                if (!savedGift.unsaved && savedGift.pinned_to_top && savedGift.gift instanceof TL_stars.TL_starGiftUnique) {\n"
        "                    final Gift gift = new Gift((TL_stars.TL_starGiftUnique) savedGift.gift);\n"
        "                    if (!giftIds.contains(gift.id)) {\n"
        "                        gifts.add(gift);\n"
        "                        giftIds.add(gift.id);\n"
        "                    }\n"
        "                }",
        "                if (!savedGift.unsaved && savedGift.pinned_to_top && savedGift.gift instanceof TL_stars.TL_starGiftUnique) {\n"
        "                    if (gifts.size() >= Math.max(6, maxCount)) continue;\n"
        "                    final Gift gift = new Gift((TL_stars.TL_starGiftUnique) savedGift.gift);\n"
        "                    if (!giftIds.contains(gift.id)) {\n"
        "                        gifts.add(gift);\n"
        "                        giftIds.add(gift.id);\n"
        "                    }\n"
        "                }",
        "                if (!savedGift.unsaved && savedGift.pinned_to_top && savedGift.gift != null && (savedGift.gift instanceof TL_stars.TL_starGiftUnique || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedGift))) {\n"
        "                    if (gifts.size() >= Math.max(6, maxCount)) continue;\n"
        "                    final Gift gift = savedGift.gift instanceof TL_stars.TL_starGiftUnique\n"
        "                            ? new Gift((TL_stars.TL_starGiftUnique) savedGift.gift)\n"
        "                            : new Gift(savedGift.gift, org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftBackdropColor(currentAccount, savedGift.gift));\n"
        "                    if (!giftIds.contains(gift.id)) {\n"
        "                        gifts.add(gift);\n"
        "                        giftIds.add(gift.id);\n"
        "                    }\n"
        "                }",
        "ProfileGiftsView cap floating header gifts + allow pinned regular local gifts",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftBackdropColor(currentAccount, savedGift.gift)",
    )
    _patch_once(
        path,
        "            for (int j = 0; j < oldGifts.size(); ++j) {\n"
        "                if (oldGifts.get(j).id == g.id) {\n"
        "                    oldGift = oldGifts.get(j);\n"
        "                    break;\n"
        "                }\n"
        "            }",
        "            for (int j = 0; j < oldGifts.size(); ++j) {\n"
        "                if (oldGifts.get(j).equals(g)) {\n"
        "                    oldGift = oldGifts.get(j);\n"
        "                    break;\n"
        "                }\n"
        "            }",
        "ProfileGiftsView match oldGift by visualKey so edited gifts refresh immediately",
        eol_patch_fn,
        marker="if (oldGifts.get(j).equals(g)) {",
    )
    _patch_once(
        path,
        "            for (int j = 0; j < gifts.size(); ++j) {\n"
        "                if (gifts.get(j).id == g.id) {\n"
        "                    newGift = gifts.get(j);\n"
        "                    break;\n"
        "                }\n"
        "            }",
        "            for (int j = 0; j < gifts.size(); ++j) {\n"
        "                if (gifts.get(j).equals(g)) {\n"
        "                    newGift = gifts.get(j);\n"
        "                    break;\n"
        "                }\n"
        "            }",
        "ProfileGiftsView cleanup oldGift by visualKey so edited drawables never leak",
        eol_patch_fn,
        marker="if (gifts.get(j).equals(g)) {",
    )
    _patch_once(
        path,
        "                if (g.document != null) {\n"
        "                    g.emojiDrawable = AnimatedEmojiDrawable.make(currentAccount, AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES, g.document);\n"
        "                } else {\n"
        "                    g.emojiDrawable = AnimatedEmojiDrawable.make(currentAccount, AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES, g.documentId);\n"
        "                }\n"
        "                g.animatedFloat = new AnimatedFloat(this, 0, 320, null);\n"
        "                g.animatedFloat.force(0.0f);\n"
        "                if (isAttachedToWindow()) {\n"
        "                    g.emojiDrawable.addView(this);\n"
        "                }",
        "                if (g.document != null) {\n"
        "                    g.emojiDrawable = AnimatedEmojiDrawable.make(currentAccount, AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES, g.document);\n"
        "                } else if (g.documentId == 0 && org.telegram.ui.ColgramLocalProfileHelper.isLocalSlug(g.slug)) {\n"
        "                    g.colgramOfflineDrawable = org.telegram.ui.ColgramLocalProfileHelper.createOfflineGiftDrawableBySlug(currentAccount, g.slug, dp(28));\n"
        "                    g.colgramOfflineDrawable.setCallback(this);\n"
        "                } else {\n"
        "                    g.emojiDrawable = AnimatedEmojiDrawable.make(currentAccount, AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES, g.documentId);\n"
        "                }\n"
        "                g.animatedFloat = new AnimatedFloat(this, 0, 320, null);\n"
        "                g.animatedFloat.force(0.0f);\n"
        "                if (isAttachedToWindow() && g.emojiDrawable != null) {\n"
        "                    g.emojiDrawable.addView(this);\n"
        "                }",
        "ProfileGiftsView create offline RLottieDrawable when local document null",
        eol_patch_fn,
        marker="createOfflineGiftDrawableBySlug(currentAccount, g.slug",
    )
    _patch_variants(
        path,
        [
            "            if (newGift == null) {\n"
            "                g.emojiDrawable.removeView(this);\n"
            "                g.emojiDrawable = null;\n"
            "                g.gradient = null;\n"
            "                if (g.symbol != null) {\n"
            "                    g.symbol.detach(this);\n"
            "                    g.symbol = null;\n"
            "                }\n"
            "            }",
            "            if (newGift == null) {\n"
            "                if (g.emojiDrawable != null) {\n"
            "                    g.emojiDrawable.removeView(this);\n"
            "                    g.emojiDrawable = null;\n"
            "                }\n"
            "                if (g.colgramOfflineDrawable != null) {\n"
            "                    g.colgramOfflineDrawable.stop();\n"
            "                    g.colgramOfflineDrawable = null;\n"
            "                }\n"
            "                g.gradient = null;\n"
            "            }",
            "            if (newGift == null) {\n"
            "                g.emojiDrawable.removeView(this);\n"
            "                g.emojiDrawable = null;\n"
            "                g.gradient = null;\n"
            "            }",
        ],
        (
            "            if (newGift == null) {\n"
            "                if (g.emojiDrawable != null) {\n"
            "                    g.emojiDrawable.removeView(this);\n"
            "                    g.emojiDrawable = null;\n"
            "                }\n"
            "                if (g.colgramOfflineDrawable != null) {\n"
            "                    g.colgramOfflineDrawable.stop();\n"
            "                    g.colgramOfflineDrawable.setCallback(null);\n"
            "                    g.colgramOfflineDrawable.recycle(false);\n"
            "                    g.colgramOfflineDrawable = null;\n"
            "                }\n"
            "                g.gradient = null;\n"
            "                if (g.symbol != null) {\n"
            "                    g.symbol.detach(this);\n"
            "                    g.symbol = null;\n"
            "                }\n"
            "            }"
            if _pgv_has_135 else
            "            if (newGift == null) {\n"
            "                if (g.emojiDrawable != null) {\n"
            "                    g.emojiDrawable.removeView(this);\n"
            "                    g.emojiDrawable = null;\n"
            "                }\n"
            "                if (g.colgramOfflineDrawable != null) {\n"
            "                    g.colgramOfflineDrawable.stop();\n"
            "                    g.colgramOfflineDrawable.setCallback(null);\n"
            "                    g.colgramOfflineDrawable.recycle(false);\n"
            "                    g.colgramOfflineDrawable = null;\n"
            "                }\n"
            "                g.gradient = null;\n"
            "            }"
        ),
        "ProfileGiftsView cleanup null-safe emojiDrawable + recycle offline RLottie",
        eol_patch_fn,
        marker="g.colgramOfflineDrawable.setCallback(null);\n                    g.colgramOfflineDrawable.recycle(false);",
    )

    # 1d. Orbital slots 6..11 in dispatchDraw
    _patch_once(
        path,
        "                default: // bottom right\n"
        "                    gx = acx * 4f / 3f + (dp(12) * expandScale);\n"
        "                    gy = ay + ah - dp(16);\n"
        "                    delayValue = 0;\n"
        "                    break;\n"
        "            }",
        "                case 5: // bottom right\n"
        "                    gx = acx * 4f / 3f + (dp(12) * expandScale);\n"
        "                    gy = ay + ah - dp(16);\n"
        "                    delayValue = 0;\n"
        "                    break;\n"
        "                case 6: // outer far-left top\n"
        "                    gx = acx * 0.25f - (dp(10) * expandScale);\n"
        "                    gy = ay + dp(6);\n"
        "                    delayValue = 0.5f;\n"
        "                    break;\n"
        "                case 7: // outer far-right top\n"
        "                    gx = acx * 1.75f + (dp(10) * expandScale);\n"
        "                    gy = ay + dp(6);\n"
        "                    delayValue = 0.5f;\n"
        "                    break;\n"
        "                case 8: // outer far-left bottom\n"
        "                    gx = acx * 0.28f - (dp(8) * expandScale);\n"
        "                    gy = ay + ah - dp(6);\n"
        "                    delayValue = 1.1f;\n"
        "                    break;\n"
        "                case 9: // outer far-right bottom\n"
        "                    gx = acx * 1.72f + (dp(8) * expandScale);\n"
        "                    gy = ay + ah - dp(6);\n"
        "                    delayValue = 1.1f;\n"
        "                    break;\n"
        "                case 10: // upper left crown\n"
        "                    gx = acx - dp(44) * expandScale;\n"
        "                    gy = ay - dp(18);\n"
        "                    delayValue = 0.3f;\n"
        "                    break;\n"
        "                default: // upper right crown (slot 11+)\n"
        "                    gx = acx + dp(44) * expandScale;\n"
        "                    gy = ay - dp(18);\n"
        "                    delayValue = 0.3f;\n"
        "                    break;\n"
        "            }",
        "ProfileGiftsView orbital slots 6..11",
        eol_patch_fn,
        marker="case 6: // outer far-left top",
    )

    # 1e. Intercept onGiftClick for local gifts (ZERO Browser.openUrl)
    _patch_once(
        path,
        "    public void onGiftClick(Gift gift) {\n"
        "        Browser.openUrl(getContext(), \"https://t.me/nft/\" + gift.slug);\n"
        "    }",
        "    public void onGiftClick(Gift gift) {\n"
        "        if (gift != null && org.telegram.ui.ColgramLocalProfileHelper.openLocalGiftSheetBySlug(getContext(), currentAccount, dialogId, gift.slug, resourcesProvider)) {\n"
        "            return;\n"
        "        }\n"
        "        Browser.openUrl(getContext(), \"https://t.me/nft/\" + gift.slug);\n"
        "    }",
        "ProfileGiftsView onGiftClick intercept local gift",
        eol_patch_fn,
        marker="openLocalGiftSheetBySlug(getContext(), currentAccount, dialogId, gift.slug",
    )


# ---------------------------------------------------------------------------
# 2. StarsController.java
# ---------------------------------------------------------------------------

def _patch_stars_controller(repo_path: str, eol_patch_fn) -> None:
    path = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarsController.java")

    # 2a. Merge local gifts in GiftsList constructor & invalidate()
    _patch_once(
        path,
        "        public GiftsList(int currentAccount, long dialogId, boolean load) {\n"
        "            this.currentAccount = currentAccount;\n"
        "            this.dialogId = dialogId;\n"
        "            if (load) load();\n"
        "        }",
        "        public GiftsList(int currentAccount, long dialogId, boolean load) {\n"
        "            this.currentAccount = currentAccount;\n"
        "            this.dialogId = dialogId;\n"
        "            int colgramLocalCount = org.telegram.ui.ColgramLocalProfileHelper.mergeIntoGiftsList(\n"
        "                    currentAccount, dialogId, gifts,\n"
        "                    isInclude_hidden(), isInclude_displayed(), isInclude_unlimited(), isInclude_limited(), isInclude_unique(), !sort_by_date);\n"
        "            if (colgramLocalCount > 0) {\n"
        "                totalCount = Math.max(totalCount, colgramLocalCount);\n"
        "            }\n"
        "            if (load) load();\n"
        "        }",
        "StarsController.GiftsList ctor merge local gifts",
        eol_patch_fn,
        marker="int colgramLocalCount = org.telegram.ui.ColgramLocalProfileHelper.mergeIntoGiftsList(",
    )
    _patch_once(
        path,
        "            loading = false;\n"
        "            gifts.clear();\n"
        "            lastOffset = null;\n"
        "            endReached = false;\n"
        "            if (load || shown) load();",
        "            loading = false;\n"
        "            gifts.clear();\n"
        "            lastOffset = null;\n"
        "            endReached = false;\n"
        "            if (!isCollection) {\n"
        "                int colgramLocalCount = org.telegram.ui.ColgramLocalProfileHelper.mergeIntoGiftsList(\n"
        "                        currentAccount, dialogId, gifts,\n"
        "                        isInclude_hidden(), isInclude_displayed(), isInclude_unlimited(), isInclude_limited(), isInclude_unique(), !sort_by_date);\n"
        "                totalCount = colgramLocalCount;\n"
        "            }\n"
        "            if (load || shown) load();",
        "StarsController.GiftsList invalidate re-merge local gifts",
        eol_patch_fn,
        marker="if (!isCollection) {\n                int colgramLocalCount = org.telegram.ui.ColgramLocalProfileHelper.mergeIntoGiftsList(",
    )

    # 2b. Merge local gifts on GiftsList.load() completion (even when server empty or offline!)
    _patch_once(
        path,
        "                    endReached = gifts.size() > totalCount || lastOffset == null;\n"
        "                } else {\n"
        "                    endReached = true;\n"
        "                }\n"
        "                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.starUserGiftsLoaded, dialogId, GiftsList.this);",
        "                    endReached = gifts.size() > totalCount || lastOffset == null;\n"
        "                } else {\n"
        "                    endReached = true;\n"
        "                }\n"
        "                if (!isCollection && craftingGiftId == 0) {\n"
        "                    int colgramServerCount = res instanceof TL_stars.TL_payments_savedStarGifts ? ((TL_stars.TL_payments_savedStarGifts) res).count : 0;\n"
        "                    int colgramLocalCount = org.telegram.ui.ColgramLocalProfileHelper.mergeIntoGiftsList(\n"
        "                            currentAccount, dialogId, gifts,\n"
        "                            isInclude_hidden(), isInclude_displayed(), isInclude_unlimited(), isInclude_limited(), isInclude_unique(), !sort_by_date);\n"
        "                    totalCount = Math.max(gifts.size(), colgramServerCount + colgramLocalCount);\n"
        "                }\n"
        "                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.starUserGiftsLoaded, dialogId, GiftsList.this);",
        "StarsController.GiftsList load merge local gifts",
        eol_patch_fn,
        marker="if (!isCollection && craftingGiftId == 0) {\n                    int colgramServerCount",
    )

    # 2c. Filter local gifts out of togglePinned / sendPinnedOrder RPCs, exclude local pins from real pin limit, and filter collection add/remove RPCs
    _patch_variants(
        path,
        [
            "        public boolean togglePinned(TL_stars.SavedStarGift gift, boolean pin, boolean fixLimit) {\n"
            "            if (gift == null) {\n"
            "                return false;\n"
            "            }\n"
            "            if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) {\n"
            "                long localId = org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(gift);\n"
            "                if (localId > 0L) {\n"
            "                    org.colgram.core.ColgramLocalProfileStore.setPinned(currentAccount, localId, pin);\n"
            "                }\n"
            "                gift.pinned_to_top = pin;\n"
            "                org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                return false;\n"
            "            }\n"
            "            boolean hitLimit = false;\n"
            "            final ArrayList<TL_stars.SavedStarGift> pinned = getPinned();\n"
            "            if (pinned.contains(gift)) {\n"
            "                if (pin) {\n"
            "                    return false;\n"
            "                }\n"
            "                pinned.remove(gift);\n"
            "            } else {\n"
            "                if (!pin) {\n"
            "                    return false;\n"
            "                }\n"
            "                if (pinned.size() + 1 > MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get()) {\n"
            "                    if (fixLimit) {\n"
            "                        hitLimit = true;\n"
            "                        while (pinned.size() > 0 && pinned.size() + 1 > MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get()) {\n"
            "                            TL_stars.SavedStarGift pinnedGift = pinned.remove(pinned.size() - 1);\n"
            "                            pinnedGift.pinned_to_top = false;\n"
            "                        }\n"
            "                    } else {\n"
            "                        return true;\n"
            "                    }\n"
            "                }\n"
            "                pinned.add(gift);\n"
            "            }\n"
            "            gift.pinned_to_top = pin;\n"
            "            gifts.removeAll(pinned);\n"
            "            if (sort_by_date && !isCollection) {\n"
            "                Collections.sort(gifts, (a, b) -> b.date - a.date);\n"
            "            }\n"
            "            gifts.addAll(0, pinned);\n"
            "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.starUserGiftsLoaded, dialogId, GiftsList.this);\n"
            "            sendPinnedOrder();\n"
            "            return hitLimit;\n"
            "        }",
            "        public boolean togglePinned(TL_stars.SavedStarGift gift, boolean pin, boolean fixLimit) {\n"
            "            if (gift == null) {\n"
            "                return false;\n"
            "            }\n"
            "            boolean hitLimit = false;\n"
            "            final ArrayList<TL_stars.SavedStarGift> pinned = getPinned();\n"
            "            if (pinned.contains(gift)) {\n"
            "                if (pin) {\n"
            "                    return false;\n"
            "                }\n"
            "                pinned.remove(gift);\n"
            "            } else {\n"
            "                if (!pin) {\n"
            "                    return false;\n"
            "                }\n"
            "                if (pinned.size() + 1 > MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get()) {\n"
            "                    if (fixLimit) {\n"
            "                        hitLimit = true;\n"
            "                        while (pinned.size() > 0 && pinned.size() + 1 > MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get()) {\n"
            "                            TL_stars.SavedStarGift pinnedGift = pinned.remove(pinned.size() - 1);\n"
            "                            pinnedGift.pinned_to_top = false;\n"
            "                        }\n"
            "                    } else {\n"
            "                        return true;\n"
            "                    }\n"
            "                }\n"
            "                pinned.add(gift);\n"
            "            }\n"
            "            gift.pinned_to_top = pin;\n"
            "            gifts.removeAll(pinned);\n"
            "            if (sort_by_date && !isCollection) {\n"
            "                Collections.sort(gifts, (a, b) -> b.date - a.date);\n"
            "            }\n"
            "            gifts.addAll(0, pinned);\n"
            "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.starUserGiftsLoaded, dialogId, GiftsList.this);\n"
            "            sendPinnedOrder();\n"
            "            return hitLimit;\n"
            "        }",
            "        public boolean togglePinned(TL_stars.SavedStarGift gift, boolean pin, boolean fixLimit) {\n"
            "            if (gift == null) {\n"
            "                return false;\n"
            "            }\n"
            "            boolean hitLimit = false;\n"
            "            final ArrayList<TL_stars.SavedStarGift> pinned = getPinned();\n"
            "            if (pinned.contains(gift)) {\n"
            "                if (pin) {\n"
            "                    return false;\n"
            "                }\n"
            "                pinned.remove(gift);\n"
            "            } else {\n"
            "                if (!pin) {\n"
            "                    return false;\n"
            "                }\n"
            "                if (pinned.size() + 1 > MessagesController.getInstance(currentAccount).stargiftsPinnedToTopLimit) {\n"
            "                    if (fixLimit) {\n"
            "                        hitLimit = true;\n"
            "                        while (pinned.size() > 0 && pinned.size() + 1 > MessagesController.getInstance(currentAccount).stargiftsPinnedToTopLimit) {\n"
            "                            TL_stars.SavedStarGift pinnedGift = pinned.remove(pinned.size() - 1);\n"
            "                            pinnedGift.pinned_to_top = false;\n"
            "                        }\n"
            "                    } else {\n"
            "                        return true;\n"
            "                    }\n"
            "                }\n"
            "                pinned.add(gift);\n"
            "            }\n"
            "            gift.pinned_to_top = pin;\n"
            "            gifts.removeAll(pinned);\n"
            "            if (sort_by_date && !isCollection) {\n"
            "                Collections.sort(gifts, (a, b) -> b.date - a.date);\n"
            "            }\n"
            "            gifts.addAll(0, pinned);\n"
            "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.starUserGiftsLoaded, dialogId, GiftsList.this);\n"
            "            sendPinnedOrder();\n"
            "            return hitLimit;\n"
            "        }",
        ],
        "        public boolean togglePinned(TL_stars.SavedStarGift gift, boolean pin, boolean fixLimit) {\n"
        "            if (gift == null) {\n"
        "                return false;\n"
        "            }\n"
        "            if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) {\n"
        "                long localId = org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(gift);\n"
        "                if (localId > 0L) {\n"
        "                    org.colgram.core.ColgramLocalProfileStore.setPinned(currentAccount, localId, pin);\n"
        "                }\n"
        "                gift.pinned_to_top = pin;\n"
        "                org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                return false;\n"
        "            }\n"
        "            boolean hitLimit = false;\n"
        "            final ArrayList<TL_stars.SavedStarGift> colgramAllPinned = getPinned();\n"
        "            final ArrayList<TL_stars.SavedStarGift> pinned = new ArrayList<>(colgramAllPinned.size());\n"
        "            final ArrayList<TL_stars.SavedStarGift> colgramLocalPinned = new ArrayList<>();\n"
        "            for (TL_stars.SavedStarGift g : colgramAllPinned) {\n"
        "                if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) {\n"
        "                    colgramLocalPinned.add(g);\n"
        "                } else {\n"
        "                    pinned.add(g);\n"
        "                }\n"
        "            }\n"
        "            if (pinned.contains(gift)) {\n"
        "                if (pin) {\n"
        "                    return false;\n"
        "                }\n"
        "                pinned.remove(gift);\n"
        "            } else {\n"
        "                if (!pin) {\n"
        "                    return false;\n"
        "                }\n"
        "                if (pinned.size() + 1 > MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get()) {\n"
        "                    if (fixLimit) {\n"
        "                        hitLimit = true;\n"
        "                        while (pinned.size() > 0 && pinned.size() + 1 > MessagesController.getInstance(currentAccount).config.stargiftsPinnedToTopLimit.get()) {\n"
        "                            TL_stars.SavedStarGift pinnedGift = pinned.remove(pinned.size() - 1);\n"
        "                            pinnedGift.pinned_to_top = false;\n"
        "                        }\n"
        "                    } else {\n"
        "                        return true;\n"
        "                    }\n"
        "                }\n"
        "                pinned.add(gift);\n"
        "            }\n"
        "            gift.pinned_to_top = pin;\n"
        "            gifts.removeAll(colgramLocalPinned);\n"
        "            gifts.removeAll(pinned);\n"
        "            if (sort_by_date && !isCollection) {\n"
        "                Collections.sort(gifts, (a, b) -> b.date - a.date);\n"
        "            }\n"
        "            gifts.addAll(0, pinned);\n"
        "            if (!colgramLocalPinned.isEmpty()) {\n"
        "                gifts.addAll(0, colgramLocalPinned);\n"
        "            }\n"
        "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.starUserGiftsLoaded, dialogId, GiftsList.this);\n"
        "            sendPinnedOrder();\n"
        "            return hitLimit;\n"
        "        }",
        "StarsController.GiftsList togglePinned local zero-RPC guard + server-only pin limit (CG33)",
        eol_patch_fn,
        marker="final ArrayList<TL_stars.SavedStarGift> colgramLocalPinned = new ArrayList<>();",
    )
    _patch_once(
        path,
        "        public void addGifts(int id, ArrayList<TL_stars.SavedStarGift> gifts, boolean insert) {\n"
        "            if (gifts.isEmpty()) return;\n"
        "            final GiftsList list = getListById(id);",
        "        public void addGifts(int id, ArrayList<TL_stars.SavedStarGift> gifts, boolean insert) {\n"
        "            if (gifts == null || gifts.isEmpty()) return;\n"
        "            final ArrayList<TL_stars.SavedStarGift> colgramFilteredAdd = new ArrayList<>(gifts.size());\n"
        "            for (TL_stars.SavedStarGift colgramG : gifts) {\n"
        "                if (colgramG != null && !org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(colgramG)) {\n"
        "                    colgramFilteredAdd.add(colgramG);\n"
        "                }\n"
        "            }\n"
        "            if (colgramFilteredAdd.isEmpty()) return;\n"
        "            gifts = colgramFilteredAdd;\n"
        "            final GiftsList list = getListById(id);",
        "StarsController.GiftsCollections addGifts filter local gifts (zero RPC)",
        eol_patch_fn,
        marker="colgramFilteredAdd",
    )
    _patch_once(
        path,
        "        public void removeGifts(int id, final ArrayList<TL_stars.SavedStarGift> gifts) {\n"
        "            if (gifts.isEmpty()) return;\n"
        "            final GiftsList list = getListById(id);",
        "        public void removeGifts(int id, ArrayList<TL_stars.SavedStarGift> gifts) {\n"
        "            if (gifts == null || gifts.isEmpty()) return;\n"
        "            final ArrayList<TL_stars.SavedStarGift> colgramFilteredRemove = new ArrayList<>(gifts.size());\n"
        "            for (TL_stars.SavedStarGift colgramG : gifts) {\n"
        "                if (colgramG != null && !org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(colgramG)) {\n"
        "                    colgramFilteredRemove.add(colgramG);\n"
        "                }\n"
        "            }\n"
        "            if (colgramFilteredRemove.isEmpty()) return;\n"
        "            gifts = colgramFilteredRemove;\n"
        "            final GiftsList list = getListById(id);",
        "StarsController.GiftsCollections removeGifts filter local gifts (zero RPC)",
        eol_patch_fn,
        marker="colgramFilteredRemove",
    )
    _patch_once(
        path,
        "        public void sendPinnedOrder() {\n"
        "            if (isCollection) {\n"
        "                final TL_stars.updateStarGiftCollection req = new TL_stars.updateStarGiftCollection();\n"
        "                req.peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);\n"
        "                req.collection_id = collectionId;\n"
        "                req.flags |= 8;\n"
        "                for (TL_stars.SavedStarGift g : gifts) {\n"
        "                    req.order.add(getInput(g));\n"
        "                }\n"
        "                ConnectionsManager.getInstance(currentAccount).sendRequest(req, null, ConnectionsManager.RequestFlagInvokeAfter);\n"
        "            } else {\n"
        "                final TL_stars.toggleStarGiftsPinnedToTop req = new TL_stars.toggleStarGiftsPinnedToTop();\n"
        "                req.peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);\n"
        "                for (TL_stars.SavedStarGift pinnedGift : getPinned()) {\n"
        "                    req.stargift.add(getInput(pinnedGift));\n"
        "                }\n"
        "                ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {\n\n"
        "                }, ConnectionsManager.RequestFlagInvokeAfter);\n"
        "            }\n"
        "        }",
        "        public void sendPinnedOrder() {\n"
        "            org.telegram.ui.ColgramLocalProfileHelper.syncLocalPinnedOrderFromList(currentAccount, dialogId, gifts);\n"
        "            boolean colgramHasServerGifts = false;\n"
        "            for (TL_stars.SavedStarGift g : gifts) {\n"
        "                if (!org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) {\n"
        "                    colgramHasServerGifts = true;\n"
        "                    break;\n"
        "                }\n"
        "            }\n"
        "            if (!colgramHasServerGifts) {\n"
        "                return;\n"
        "            }\n"
        "            if (isCollection) {\n"
        "                final TL_stars.updateStarGiftCollection req = new TL_stars.updateStarGiftCollection();\n"
        "                req.peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);\n"
        "                req.collection_id = collectionId;\n"
        "                req.flags |= 8;\n"
        "                for (TL_stars.SavedStarGift g : gifts) {\n"
        "                    if (!org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) {\n"
        "                        req.order.add(getInput(g));\n"
        "                    }\n"
        "                }\n"
        "                if (!req.order.isEmpty()) {\n"
        "                    ConnectionsManager.getInstance(currentAccount).sendRequest(req, null, ConnectionsManager.RequestFlagInvokeAfter);\n"
        "                }\n"
        "            } else {\n"
        "                final TL_stars.toggleStarGiftsPinnedToTop req = new TL_stars.toggleStarGiftsPinnedToTop();\n"
        "                req.peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);\n"
        "                for (TL_stars.SavedStarGift pinnedGift : getPinned()) {\n"
        "                    if (!org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(pinnedGift)) {\n"
        "                        req.stargift.add(getInput(pinnedGift));\n"
        "                    }\n"
        "                }\n"
        "                ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {\n\n"
        "                }, ConnectionsManager.RequestFlagInvokeAfter);\n"
        "            }\n"
        "        }",
        "StarsController.GiftsList sendPinnedOrder filter local gifts",
        eol_patch_fn,
        marker="syncLocalPinnedOrderFromList(currentAccount, dialogId, gifts)",
    )


# ---------------------------------------------------------------------------
# 3. ProfileGiftsContainer.java
# ---------------------------------------------------------------------------

def _patch_profile_gifts_container(repo_path: str, eol_patch_fn) -> None:
    path = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Gifts/ProfileGiftsContainer.java")

    # 3a. Reordering tap guard (zero saveStarGift RPC for local gifts)
    _patch_once(
        path,
        "                if (reordering) {\n"
        "                    if (isCollection) return;\n"
        "                    if (!(userGift.gift instanceof TL_stars.TL_starGiftUnique)) {\n"
        "                        return;\n"
        "                    }",
        "                if (reordering) {\n"
        "                    if (isCollection) return;\n"
        "                    if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(userGift)) {\n"
        "                        long localId = org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(userGift);\n"
        "                        if (localId > 0L) {\n"
        "                            org.colgram.core.ColgramLocalProfileStore.togglePin(currentAccount, localId);\n"
        "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        }\n"
        "                        return;\n"
        "                    }\n"
        "                    if (!(userGift.gift instanceof TL_stars.TL_starGiftUnique)) {\n"
        "                        return;\n"
        "                    }",
        "ProfileGiftsContainer reordering tap local guard",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(userGift)) {\n                        long localId",
    )

    # 3b. Local-only long-press menu (Pin/Wear/Hide/Edit/Duplicate/Move/Delete, ZERO server RPCs; read-only for draft localId <= 0)
    _patch_variants(
        path,
        [
            "                final ItemOptions o = ItemOptions.makeOptions(parent.fragment, view, true);\n"
            "                parent.currentMenu = o;\n"
            "                if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
            "                    final long localId = org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift);\n"
            "                    final boolean worn = org.telegram.ui.ColgramLocalProfileHelper.isLocalGiftWorn(currentAccount, savedStarGift.gift);\n"
            "                    o.add(savedStarGift.pinned_to_top ? R.drawable.msg_unpin : R.drawable.msg_pin,\n"
            "                            savedStarGift.pinned_to_top ? \"Открепить из шапки\" : \"Закрепить в шапке\", () -> {\n"
            "                        if (localId > 0L) {\n"
            "                            org.colgram.core.ColgramLocalProfileStore.togglePin(currentAccount, localId);\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    if (savedStarGift.gift instanceof TL_stars.TL_starGiftUnique) {\n"
            "                        o.add(worn ? R.drawable.filled_crown_off : R.drawable.filled_crown_on,\n"
            "                                worn ? \"Снять с шапки профиля\" : \"Оформить шапку подарком\", () -> {\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftWear(currentAccount, savedStarGift.gift);\n"
            "                        });\n"
            "                    }\n"
            "                    o.add(R.drawable.msg_secret, savedStarGift.unsaved ? \"Показать в профиле\" : \"Скрыть из профиля\", () -> {\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftHidden(currentAccount, savedStarGift);\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_edit, \"Редактировать подарок\", () -> {\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(parent.fragment, localId);\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_copy, \"Дублировать подарок\", () -> {\n"
            "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.duplicateGift(currentAccount, localId) != null) {\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_go_up, \"Переместить выше\", () -> {\n"
            "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.moveGift(currentAccount, localId, -1)) {\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_go_down, \"Переместить ниже\", () -> {\n"
            "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.moveGift(currentAccount, localId, +1)) {\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_delete, \"Удалить локальный подарок\", true, () -> {\n"
            "                        if (localId > 0L) {\n"
            "                            org.colgram.core.ColgramLocalProfileStore.removeGift(currentAccount, localId);\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.setGravity(Gravity.RIGHT);\n"
            "                    o.setBlur(true);\n"
            "                    o.allowMoveScrim();\n"
            "                    o.show();\n"
            "                    return true;\n"
            "                }",
            "                final ItemOptions o = ItemOptions.makeOptions(parent.fragment, view, true);\n"
            "                parent.currentMenu = o;\n"
            "                if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
            "                    final long localId = org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift);\n"
            "                    o.add(savedStarGift.pinned_to_top ? R.drawable.msg_unpin : R.drawable.msg_pin,\n"
            "                            savedStarGift.pinned_to_top ? \"Открепить из шапки\" : \"Закрепить в шапке\", () -> {\n"
            "                        if (localId > 0L) {\n"
            "                            org.colgram.core.ColgramLocalProfileStore.togglePin(currentAccount, localId);\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_edit, \"Редактировать подарок\", () -> {\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(parent.fragment, localId);\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_go_up, \"Переместить выше\", () -> {\n"
            "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.moveGift(currentAccount, localId, -1)) {\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_go_down, \"Переместить ниже\", () -> {\n"
            "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.moveGift(currentAccount, localId, +1)) {\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.add(R.drawable.msg_delete, \"Удалить локальный подарок\", true, () -> {\n"
            "                        if (localId > 0L) {\n"
            "                            org.colgram.core.ColgramLocalProfileStore.removeGift(currentAccount, localId);\n"
            "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        }\n"
            "                    });\n"
            "                    o.setGravity(Gravity.RIGHT);\n"
            "                    o.setBlur(true);\n"
            "                    o.allowMoveScrim();\n"
            "                    o.show();\n"
            "                    return true;\n"
            "                }",
            "                final ItemOptions o = ItemOptions.makeOptions(parent.fragment, view, true);\n"
            "                parent.currentMenu = o;",
        ],
        "                final ItemOptions o = ItemOptions.makeOptions(parent.fragment, view, true);\n"
        "                parent.currentMenu = o;\n"
        "                if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
        "                    final long localId = org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift);\n"
        "                    if (localId <= 0L) {\n"
        "                        return true;\n"
        "                    }\n"
        "                    final boolean worn = org.telegram.ui.ColgramLocalProfileHelper.isLocalGiftWorn(currentAccount, savedStarGift.gift);\n"
        "                    o.add(savedStarGift.pinned_to_top ? R.drawable.msg_unpin : R.drawable.msg_pin,\n"
        "                            savedStarGift.pinned_to_top ? \"Открепить из шапки\" : \"Закрепить в шапке\", () -> {\n"
        "                        if (localId > 0L) {\n"
        "                            org.colgram.core.ColgramLocalProfileStore.togglePin(currentAccount, localId);\n"
        "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        }\n"
        "                    });\n"
        "                    if (savedStarGift.gift instanceof TL_stars.TL_starGiftUnique) {\n"
        "                        o.add(worn ? R.drawable.filled_crown_off : R.drawable.filled_crown_on,\n"
        "                                worn ? \"Снять с шапки профиля\" : \"Оформить шапку подарком\", () -> {\n"
        "                            org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftWear(currentAccount, savedStarGift.gift);\n"
        "                        });\n"
        "                    }\n"
        "                    o.add(R.drawable.msg_secret, savedStarGift.unsaved ? \"Показать в профиле\" : \"Скрыть из профиля\", () -> {\n"
        "                        org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftHidden(currentAccount, savedStarGift);\n"
        "                    });\n"
        "                    o.add(R.drawable.msg_edit, \"Редактировать подарок\", () -> {\n"
        "                        org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(parent.fragment, localId);\n"
        "                    });\n"
        "                    o.add(R.drawable.msg_copy, \"Дублировать подарок\", () -> {\n"
        "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.duplicateGift(currentAccount, localId) != null) {\n"
        "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        }\n"
        "                    });\n"
        "                    o.add(R.drawable.msg_go_up, \"Переместить выше\", () -> {\n"
        "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.moveGift(currentAccount, localId, -1)) {\n"
        "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        }\n"
        "                    });\n"
        "                    o.add(R.drawable.msg_go_down, \"Переместить ниже\", () -> {\n"
        "                        if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.moveGift(currentAccount, localId, +1)) {\n"
        "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        }\n"
        "                    });\n"
        "                    o.add(R.drawable.msg_delete, \"Удалить локальный подарок\", true, () -> {\n"
        "                        if (localId > 0L) {\n"
        "                            org.colgram.core.ColgramLocalProfileStore.removeGift(currentAccount, localId);\n"
        "                            org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        }\n"
        "                    });\n"
        "                    o.setGravity(Gravity.RIGHT);\n"
        "                    o.setBlur(true);\n"
        "                    o.allowMoveScrim();\n"
        "                    o.show();\n"
        "                    return true;\n"
        "                }",
        "ProfileGiftsContainer local-only long-press menu (CG30 full actions + read-only draft guard)",
        eol_patch_fn,
        marker="if (localId <= 0L) {\n                        return true;\n                    }\n                    final boolean worn =",
    )

    # 3b2. UnpinSheet: never show or evict local pinned gifts when replacing a real pinned gift
    _patch_once(
        path,
        "                for (TL_stars.SavedStarGift g : giftsList.gifts) {\n"
        "                    if (g.pinned_to_top) {\n"
        "                        items.add(PeerColorActivity.GiftCell.Factory.asGiftCell(g).setChecked(selectedGift == g.gift.id).setSpanCount(1));\n"
        "                    }\n"
        "                }",
        "                for (TL_stars.SavedStarGift g : giftsList.gifts) {\n"
        "                    if (g.pinned_to_top && !org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) {\n"
        "                        items.add(PeerColorActivity.GiftCell.Factory.asGiftCell(g).setChecked(selectedGift == g.gift.id).setSpanCount(1));\n"
        "                    }\n"
        "                }",
        "ProfileGiftsContainer.UnpinSheet skip local gifts in unpin list",
        eol_patch_fn,
        marker="if (g.pinned_to_top && !org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g))",
    )
    _patch_once(
        path,
        "                for (int i = 0; i < pinned.size(); ++i) {\n"
        "                    if (pinned.get(i).gift.id == selectedGift) {\n"
        "                        index = i;\n"
        "                        replacing = pinned.get(i);\n"
        "                        break;\n"
        "                    }\n"
        "                }",
        "                for (int i = 0; i < pinned.size(); ++i) {\n"
        "                    if (!org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(pinned.get(i)) && pinned.get(i).gift.id == selectedGift) {\n"
        "                        index = i;\n"
        "                        replacing = pinned.get(i);\n"
        "                        break;\n"
        "                    }\n"
        "                }",
        "ProfileGiftsContainer.UnpinSheet skip local gifts during pin replacement",
        eol_patch_fn,
        marker="!org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(pinned.get(i)) && pinned.get(i).gift.id == selectedGift",
    )

    # 3c. getGiftsCount fallback includes local gifts count
    _patch_once(
        path,
        "        if (dialogId >= 0) {\n"
        "            final TLRPC.UserFull userFull = MessagesController.getInstance(currentAccount).getUserFull(dialogId);\n"
        "            return userFull != null ? userFull.stargifts_count : 0;\n"
        "        }",
        "        if (dialogId >= 0) {\n"
        "            final TLRPC.UserFull userFull = MessagesController.getInstance(currentAccount).getUserFull(dialogId);\n"
        "            int serverCount = userFull != null ? userFull.stargifts_count : 0;\n"
        "            return serverCount + org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftsCount(currentAccount, dialogId);\n"
        "        }",
        "ProfileGiftsContainer getGiftsCount include local count",
        eol_patch_fn,
        marker="getLocalGiftsCount(currentAccount, dialogId)",
    )


def _patch_select_gifts_bottom_sheet(repo_path: str, eol_patch_fn) -> None:
    path = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Gifts/SelectGiftsBottomSheet.java")

    _patch_once(
        path,
        "            for (TL_stars.SavedStarGift g : list.gifts) {\n"
        "                if (g.collection_id.contains(collectionId))\n"
        "                    continue;",
        "            for (TL_stars.SavedStarGift g : list.gifts) {\n"
        "                if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g))\n"
        "                    continue;\n"
        "                if (g.collection_id.contains(collectionId))\n"
        "                    continue;",
        "SelectGiftsBottomSheet fillItems filter out local gifts (zero RPC)",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g))\n                    continue;",
    )
    _patch_once(
        path,
        "            if (item != null && item.object instanceof TL_stars.SavedStarGift) {\n"
        "                TL_stars.SavedStarGift g = (TL_stars.SavedStarGift) item.object;\n"
        "                final long id = g.msg_id == 0 ? g.saved_id : g.msg_id;",
        "            if (item != null && item.object instanceof TL_stars.SavedStarGift) {\n"
        "                TL_stars.SavedStarGift g = (TL_stars.SavedStarGift) item.object;\n"
        "                if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) return;\n"
        "                final long id = g.msg_id == 0 ? g.saved_id : g.msg_id;",
        "SelectGiftsBottomSheet click filter out local gifts",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) return;",
    )
    _patch_once(
        path,
        "                for (TL_stars.SavedStarGift g : list.gifts) {\n"
        "                    if (g.msg_id != 0 && g.msg_id == msg_id || g.saved_id == msg_id) {\n"
        "                        gift = g;\n"
        "                        break;\n"
        "                    }\n"
        "                }\n\n"
        "                if (gift != null) {\n"
        "                    selectedGifts.add(gift);\n"
        "                }\n"
        "            }\n\n"
        "            whenSelected.run(selectedGifts);\n"
        "            dismiss();",
        "                for (TL_stars.SavedStarGift g : list.gifts) {\n"
        "                    if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) {\n"
        "                        continue;\n"
        "                    }\n"
        "                    if (g.msg_id != 0 && g.msg_id == msg_id || g.saved_id == msg_id) {\n"
        "                        gift = g;\n"
        "                        break;\n"
        "                    }\n"
        "                }\n\n"
        "                if (gift != null) {\n"
        "                    selectedGifts.add(gift);\n"
        "                }\n"
        "            }\n\n"
        "            if (!selectedGifts.isEmpty()) {\n"
        "                whenSelected.run(selectedGifts);\n"
        "            }\n"
        "            dismiss();",
        "SelectGiftsBottomSheet submit filter out local gifts",
        eol_patch_fn,
        marker="if (!selectedGifts.isEmpty()) {\n                whenSelected.run(selectedGifts);",
    )


# ---------------------------------------------------------------------------
# 4. GiftSheet.java & StarsIntroActivity.java (Offline RLottie Fallback)
# ---------------------------------------------------------------------------

def _patch_gift_sheet_and_stars_intro(repo_path: str, eol_patch_fn) -> None:
    gift_sheet = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Gifts/GiftSheet.java")
    _patch_variants(
        gift_sheet,
        [
            "            if (userGift.gift != null && userGift.gift.getDocument() == null && org.telegram.ui.ColgramLocalProfileHelper.applyOfflineFallbackToBackupImageView(currentAccount, imageView, userGift.gift, 64)) {\n"
            "                lastDocument = null;\n"
            "                lastDocumentId = 0;\n"
            "            } else {\n"
            "                setSticker(userGift.gift.getDocument(), userGift);\n"
            "            }\n"
            "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(userGift.gift.attributes, TL_stars.starGiftAttributeBackdrop.class);",
            "            setSticker(userGift.gift.getDocument(), userGift);\n"
            "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(userGift.gift.attributes, TL_stars.starGiftAttributeBackdrop.class);",
        ],
        "            if (userGift.gift != null && userGift.gift.getDocument() == null && org.telegram.ui.ColgramLocalProfileHelper.applyOfflineFallbackToBackupImageView(currentAccount, imageView, userGift.gift, 64)) {\n"
        "                lastDocument = null;\n"
        "                lastDocumentId = 0;\n"
        "            } else {\n"
        "                org.telegram.ui.ColgramLocalProfileHelper.recycleOfflineDrawableFromBackupImageView(imageView);\n"
        "                setSticker(userGift.gift.getDocument(), userGift);\n"
        "            }\n"
        "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(userGift.gift.attributes, TL_stars.starGiftAttributeBackdrop.class);",
        "GiftSheet.GiftCell SavedStarGift offline RLottie fallback + recycle on rebind",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramLocalProfileHelper.recycleOfflineDrawableFromBackupImageView(imageView);\n                setSticker(userGift.gift.getDocument(), userGift);",
    )
    _patch_variants(
        gift_sheet,
        [
            "            if (gift != null && gift.getDocument() == null && org.telegram.ui.ColgramLocalProfileHelper.applyOfflineFallbackToBackupImageView(currentAccount, imageView, gift, 64)) {\n"
            "                lastDocument = null;\n"
            "                lastDocumentId = 0;\n"
            "            } else {\n"
            "                setSticker(gift.getDocument(), gift);\n"
            "            }\n"
            "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(gift.attributes, TL_stars.starGiftAttributeBackdrop.class);",
            "            setSticker(gift.getDocument(), gift);\n"
            "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(gift.attributes, TL_stars.starGiftAttributeBackdrop.class);",
        ],
        "            if (gift != null && gift.getDocument() == null && org.telegram.ui.ColgramLocalProfileHelper.applyOfflineFallbackToBackupImageView(currentAccount, imageView, gift, 64)) {\n"
        "                lastDocument = null;\n"
        "                lastDocumentId = 0;\n"
        "            } else {\n"
        "                org.telegram.ui.ColgramLocalProfileHelper.recycleOfflineDrawableFromBackupImageView(imageView);\n"
        "                setSticker(gift.getDocument(), gift);\n"
        "            }\n"
        "            final TL_stars.starGiftAttributeBackdrop backdrop = findAttribute(gift.attributes, TL_stars.starGiftAttributeBackdrop.class);",
        "GiftSheet.GiftCell StarGift offline RLottie fallback + recycle on rebind",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramLocalProfileHelper.recycleOfflineDrawableFromBackupImageView(imageView);\n                setSticker(gift.getDocument(), gift);",
    )

    stars_intro = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarsIntroActivity.java")
    _patch_once(
        stars_intro,
        "    public static void setGiftImage(ImageReceiver imageReceiver, TL_stars.StarGift gift, int size) {\n"
        "        setGiftImage(imageReceiver, gift == null ? null : gift.getDocument(), size);\n"
        "    }",
        "    public static void setGiftImage(ImageReceiver imageReceiver, TL_stars.StarGift gift, int size) {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.applyOfflineFallbackToImageReceiver(UserConfig.selectedAccount, imageReceiver, gift, size)) {\n"
        "            return;\n"
        "        }\n"
        "        setGiftImage(imageReceiver, gift == null ? null : gift.getDocument(), size);\n"
        "    }",
        "StarsIntroActivity setGiftImage offline RLottie fallback",
        eol_patch_fn,
        marker="applyOfflineFallbackToImageReceiver(UserConfig.selectedAccount, imageReceiver, gift, size)",
    )


# ---------------------------------------------------------------------------
# 5. StarGiftSheet.java (ALL Zero-RPC Guards)
# ---------------------------------------------------------------------------

def _patch_star_gift_sheet(repo_path: str, eol_patch_fn) -> None:
    path = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarGiftSheet.java")

    # 5a. onMenuPressed: local-only Pin / Wear / Hide / Edit / Duplicate / Delete menu (ZERO server RPCs; read-only for draft localId <= 0)
    _patch_variants(
        path,
        [
            "    private void onMenuPressed(View btn) {\n"
            "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
            "            final long localId = savedStarGift != null ? org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift) : org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(getGift());\n"
            "            final boolean pinned = savedStarGift != null && savedStarGift.pinned_to_top;\n"
            "            final boolean hidden = savedStarGift != null && savedStarGift.unsaved;\n"
            "            final TL_stars.TL_starGiftUnique uGift = getUniqueGift();\n"
            "            final boolean worn = uGift != null && org.telegram.ui.ColgramLocalProfileHelper.isLocalGiftWorn(currentAccount, uGift);\n"
            "            ItemOptions.makeOptions(container, resourcesProvider, btn)\n"
            "                .add(pinned ? R.drawable.msg_unpin : R.drawable.msg_pin, pinned ? \"Открепить из шапки\" : \"Закрепить в шапке\", () -> {\n"
            "                    if (localId > 0L) {\n"
            "                        boolean nowPinned = org.colgram.core.ColgramLocalProfileStore.togglePin(currentAccount, localId);\n"
            "                        if (savedStarGift != null) {\n"
            "                            savedStarGift.pinned_to_top = nowPinned;\n"
            "                            if (nowPinned) savedStarGift.unsaved = false;\n"
            "                        }\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
            "                        if (nowPinned) {\n"
            "                            getBulletinFactory().createSimpleBulletin(R.raw.ic_pin, getString(R.string.Gift2PinnedTitle), getString(R.string.Gift2PinnedSubtitle)).show();\n"
            "                        } else {\n"
            "                            getBulletinFactory().createSimpleBulletin(R.raw.ic_unpin, getString(R.string.Gift2Unpinned)).show();\n"
            "                        }\n"
            "                    }\n"
            "                })\n"
            "                .addIf(uGift != null, worn ? R.drawable.filled_crown_off : R.drawable.filled_crown_on, worn ? \"Снять с шапки профиля\" : \"Оформить шапку подарком\", () -> {\n"
            "                    toggleWear();\n"
            "                })\n"
            "                .addIf(savedStarGift != null, R.drawable.msg_secret, hidden ? \"Показать в профиле\" : \"Скрыть из профиля\", () -> {\n"
            "                    toggleShow();\n"
            "                })\n"
            "                .add(R.drawable.msg_edit, \"Редактировать подарок\", () -> {\n"
            "                    dismiss();\n"
            "                    org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(LaunchActivity.getSafeLastFragment(), localId);\n"
            "                })\n"
            "                .add(R.drawable.msg_copy, \"Дублировать подарок\", () -> {\n"
            "                    if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.duplicateGift(currentAccount, localId) != null) {\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
            "                        getBulletinFactory().createSimpleBulletin(R.raw.copy, \"Копия подарка добавлена в профиль\").show();\n"
            "                    }\n"
            "                })\n"
            "                .add(R.drawable.msg_delete, \"Удалить локальный подарок\", true, () -> {\n"
            "                    if (localId > 0L) {\n"
            "                        org.colgram.core.ColgramLocalProfileStore.removeGift(currentAccount, localId);\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
            "                        dismiss();\n"
            "                    }\n"
            "                })\n"
            "                .setDrawScrim(false)\n"
            "                .setOnTopOfScrim()\n"
            "                .setDimAlpha(0)\n"
            "                .translate(0, -dp(2))\n"
            "                .show();\n"
            "            return;\n"
            "        }\n"
            "        final String link = getLink();\n"
            "        final TL_stars.TL_starGiftUnique giftUnique = getUniqueGift();",
            "    private void onMenuPressed(View btn) {\n"
            "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
            "            final long localId = savedStarGift != null ? org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift) : org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(getGift());\n"
            "            final boolean pinned = savedStarGift != null && savedStarGift.pinned_to_top;\n"
            "            ItemOptions.makeOptions(container, resourcesProvider, btn)\n"
            "                .add(pinned ? R.drawable.msg_unpin : R.drawable.msg_pin, pinned ? \"Открепить из шапки\" : \"Закрепить в шапке\", () -> {\n"
            "                    if (localId > 0L) {\n"
            "                        org.colgram.core.ColgramLocalProfileStore.togglePin(currentAccount, localId);\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        dismiss();\n"
            "                    }\n"
            "                })\n"
            "                .add(R.drawable.msg_edit, \"Редактировать подарок\", () -> {\n"
            "                    dismiss();\n"
            "                    org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(LaunchActivity.getSafeLastFragment(), localId);\n"
            "                })\n"
            "                .add(R.drawable.msg_delete, \"Удалить локальный подарок\", true, () -> {\n"
            "                    if (localId > 0L) {\n"
            "                        org.colgram.core.ColgramLocalProfileStore.removeGift(currentAccount, localId);\n"
            "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
            "                        dismiss();\n"
            "                    }\n"
            "                })\n"
            "                .setDrawScrim(false)\n"
            "                .setOnTopOfScrim()\n"
            "                .setDimAlpha(0)\n"
            "                .translate(0, -dp(2))\n"
            "                .show();\n"
            "            return;\n"
            "        }\n"
            "        final String link = getLink();\n"
            "        final TL_stars.TL_starGiftUnique giftUnique = getUniqueGift();",
            "    private void onMenuPressed(View btn) {\n"
            "        final String link = getLink();\n"
            "        final TL_stars.TL_starGiftUnique giftUnique = getUniqueGift();",
        ],
        "    private void onMenuPressed(View btn) {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
        "            final long localId = savedStarGift != null ? org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift) : org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(getGift());\n"
        "            if (localId <= 0L) {\n"
        "                getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, org.telegram.ui.ColgramLocalProfileHelper.LOCAL_PREVIEW_TAG).show();\n"
        "                return;\n"
        "            }\n"
        "            final boolean pinned = savedStarGift != null && savedStarGift.pinned_to_top;\n"
        "            final boolean hidden = savedStarGift != null && savedStarGift.unsaved;\n"
        "            final TL_stars.TL_starGiftUnique uGift = getUniqueGift();\n"
        "            final boolean worn = uGift != null && org.telegram.ui.ColgramLocalProfileHelper.isLocalGiftWorn(currentAccount, uGift);\n"
        "            ItemOptions.makeOptions(container, resourcesProvider, btn)\n"
        "                .add(pinned ? R.drawable.msg_unpin : R.drawable.msg_pin, pinned ? \"Открепить из шапки\" : \"Закрепить в шапке\", () -> {\n"
        "                    if (localId > 0L) {\n"
        "                        boolean nowPinned = org.colgram.core.ColgramLocalProfileStore.togglePin(currentAccount, localId);\n"
        "                        if (savedStarGift != null) {\n"
        "                            savedStarGift.pinned_to_top = nowPinned;\n"
        "                            if (nowPinned) savedStarGift.unsaved = false;\n"
        "                        }\n"
        "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
        "                        if (nowPinned) {\n"
        "                            getBulletinFactory().createSimpleBulletin(R.raw.ic_pin, getString(R.string.Gift2PinnedTitle), getString(R.string.Gift2PinnedSubtitle)).show();\n"
        "                        } else {\n"
        "                            getBulletinFactory().createSimpleBulletin(R.raw.ic_unpin, getString(R.string.Gift2Unpinned)).show();\n"
        "                        }\n"
        "                    }\n"
        "                })\n"
        "                .addIf(uGift != null, worn ? R.drawable.filled_crown_off : R.drawable.filled_crown_on, worn ? \"Снять с шапки профиля\" : \"Оформить шапку подарком\", () -> {\n"
        "                    toggleWear();\n"
        "                })\n"
        "                .addIf(savedStarGift != null, R.drawable.msg_secret, hidden ? \"Показать в профиле\" : \"Скрыть из профиля\", () -> {\n"
        "                    toggleShow();\n"
        "                })\n"
        "                .add(R.drawable.msg_edit, \"Редактировать подарок\", () -> {\n"
        "                    dismiss();\n"
        "                    org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(LaunchActivity.getSafeLastFragment(), localId);\n"
        "                })\n"
        "                .add(R.drawable.msg_copy, \"Дублировать подарок\", () -> {\n"
        "                    if (localId > 0L && org.colgram.core.ColgramLocalProfileStore.duplicateGift(currentAccount, localId) != null) {\n"
        "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
        "                        getBulletinFactory().createSimpleBulletin(R.raw.copy, \"Копия подарка добавлена в профиль\").show();\n"
        "                    }\n"
        "                })\n"
        "                .add(R.drawable.msg_delete, \"Удалить локальный подарок\", true, () -> {\n"
        "                    if (localId > 0L) {\n"
        "                        org.colgram.core.ColgramLocalProfileStore.removeGift(currentAccount, localId);\n"
        "                        org.telegram.ui.ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);\n"
        "                        if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
        "                        dismiss();\n"
        "                    }\n"
        "                })\n"
        "                .setDrawScrim(false)\n"
        "                .setOnTopOfScrim()\n"
        "                .setDimAlpha(0)\n"
        "                .translate(0, -dp(2))\n"
        "                .show();\n"
        "            return;\n"
        "        }\n"
        "        final String link = getLink();\n"
        "        final TL_stars.TL_starGiftUnique giftUnique = getUniqueGift();",
        "StarGiftSheet onMenuPressed local menu (CG30 full actions + read-only draft guard)",
        eol_patch_fn,
        marker="if (localId <= 0L) {\n                getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, org.telegram.ui.ColgramLocalProfileHelper.LOCAL_PREVIEW_TAG).show();\n                return;\n            }",
    )

    # 5a2. Local wear/transfer/resell/share/theme/craft/upgrade/convert/hide guards (1:1 Telegram UI, ZERO RPCs)
    _patch_once(
        path,
        "    private boolean canSetAsTheme() {\n"
        "        final TL_stars.TL_starGiftUnique giftUnique = getUniqueGift();\n"
        "        if (giftUnique == null || !giftUnique.theme_available) {\n"
        "            return false;\n"
        "        }",
        "    private boolean canSetAsTheme() {\n"
        "        final TL_stars.TL_starGiftUnique giftUnique = getUniqueGift();\n"
        "        if (giftUnique == null || !giftUnique.theme_available || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(giftUnique)) {\n"
        "            return false;\n"
        "        }",
        "StarGiftSheet canSetAsTheme false for local gifts",
        eol_patch_fn,
        marker="!giftUnique.theme_available || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(giftUnique)",
    )
    _patch_once(
        path,
        "    private void onWearPressed(View v) {\n"
        "        if (UserConfig.getInstance(currentAccount).isPremium() && (isWorn(currentAccount, getUniqueGift()) || shownWearInfo)) {\n"
        "            toggleWear();\n"
        "            return;\n"
        "        }",
        "    private void onWearPressed(View v) {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getUniqueGift())) {\n"
        "            toggleWear();\n"
        "            return;\n"
        "        }\n"
        "        if (UserConfig.getInstance(currentAccount).isPremium() && (isWorn(currentAccount, getUniqueGift()) || shownWearInfo)) {\n"
        "            toggleWear();\n"
        "            return;\n"
        "        }",
        "StarGiftSheet onWearPressed local instant wear toggle",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getUniqueGift())) {\n            toggleWear();",
    )
    _patch_once(
        path,
        "    public static boolean isWorn(int currentAccount, TL_stars.TL_starGiftUnique gift) {\n"
        "        if (gift == null) return false;",
        "    public static boolean isWorn(int currentAccount, TL_stars.TL_starGiftUnique gift) {\n"
        "        if (gift == null) return false;\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) {\n"
        "            return org.telegram.ui.ColgramLocalProfileHelper.isLocalGiftWorn(currentAccount, gift);\n"
        "        }",
        "StarGiftSheet isWorn check local gift wear state",
        eol_patch_fn,
        marker="return org.telegram.ui.ColgramLocalProfileHelper.isLocalGiftWorn(currentAccount, gift);",
    )
    _patch_variants(
        path,
        [
            "    public void toggleWear(boolean checkedLevel) {\n"
            "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
            "        if (gift == null) return;\n"
            "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) {\n"
            "            final boolean worn = org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftWear(currentAccount, gift);\n"
            "            topView.buttons[1].set(worn ? R.drawable.filled_crown_off : R.drawable.filled_crown_on, getString(worn ? R.string.Gift2ActionWearOff : R.string.Gift2ActionWear), true);\n"
            "            if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
            "            if (ownerTextView != null) {\n"
            "                showHint(AndroidUtilities.replaceTags(formatString(worn ? R.string.Gift2ActionWearDone : R.string.Gift2ActionWearOffDone, getGiftName())), ownerTextView, true);\n"
            "            } else {\n"
            "                getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, AndroidUtilities.replaceTags(formatString(worn ? R.string.Gift2ActionWearDone : R.string.Gift2ActionWearOffDone, getGiftName()))).show();\n"
            "            }\n"
            "            return;\n"
            "        }",
            "    public void toggleWear(boolean checkedLevel) {\n"
            "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
            "        if (gift == null) return;",
        ],
        "    public void toggleWear(boolean checkedLevel) {\n"
        "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
        "        if (gift == null) return;\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) {\n"
        "            if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(gift)) {\n"
        "                return;\n"
        "            }\n"
        "            final boolean worn = org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftWear(currentAccount, gift);\n"
        "            topView.buttons[1].set(worn ? R.drawable.filled_crown_off : R.drawable.filled_crown_on, getString(worn ? R.string.Gift2ActionWearOff : R.string.Gift2ActionWear), true);\n"
        "            if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
        "            if (ownerTextView != null) {\n"
        "                showHint(AndroidUtilities.replaceTags(formatString(worn ? R.string.Gift2ActionWearDone : R.string.Gift2ActionWearOffDone, getGiftName())), ownerTextView, true);\n"
        "            } else {\n"
        "                getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, AndroidUtilities.replaceTags(formatString(worn ? R.string.Gift2ActionWearDone : R.string.Gift2ActionWearOffDone, getGiftName()))).show();\n"
        "            }\n"
        "            return;\n"
        "        }",
        "StarGiftSheet toggleWear purely local zero-RPC handler + read-only draft guard",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(gift)) {\n                return;\n            }\n            final boolean worn =",
    )
    _patch_once(
        path,
        "    public void onSharePressed(View btn) {\n"
        "        if (shareAlert != null && shareAlert.isShown()) {",
        "    public void onSharePressed(View btn) {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
        "            getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, \"Локальный подарок\", \"Подарок существует только на вашем устройстве\").show();\n"
        "            return;\n"
        "        }\n"
        "        if (shareAlert != null && shareAlert.isShown()) {",
        "StarGiftSheet onSharePressed local zero-RPC notice",
        eol_patch_fn,
        marker="Подарок существует только на вашем устройстве",
    )
    _patch_once(
        path,
        "    public void onUpdatePriceClick(View btn) {\n"
        "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();",
        "    public void onUpdatePriceClick(View btn) {\n"
        "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
        "            getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, \"Локальный подарок\", \"Продажа на маркете недоступна для локального подарка\").show();\n"
        "            return;\n"
        "        }",
        "StarGiftSheet onUpdatePriceClick local zero-RPC notice",
        eol_patch_fn,
        marker="Продажа на маркете недоступна для локального подарка",
    )
    _patch_variants(
        path,
        [
            "    public void onResellPressed(View btn) {\n"
            "        final TL_stars.TL_starGiftUnique onchainGift = getUniqueGift();",
            "    public void onResellPressed(View btn) {\n"
            "        if (btn.getAlpha() < 0.99f) {",
        ],
        "    public void onResellPressed(View btn) {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
        "            getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, \"Локальный подарок\", \"Продажа на маркете недоступна для локального подарка\").show();\n"
        "            return;\n"
        "        }\n"
        "        final TL_stars.TL_starGiftUnique onchainGift = getUniqueGift();",
        "StarGiftSheet onResellPressed local zero-RPC notice",
        eol_patch_fn,
        marker="onResellPressed(View btn) {\n        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift",
    )
    _patch_once(
        path,
        "    public void openTransfer() {\n"
        "        if (currentHintView != null) {",
        "    public void openTransfer() {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
        "            getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, \"Локальный подарок\", \"Передача недоступна — подарок виден только вам\").show();\n"
        "            return;\n"
        "        }\n"
        "        if (currentHintView != null) {",
        "StarGiftSheet openTransfer local zero-RPC notice",
        eol_patch_fn,
        marker="Передача недоступна — подарок виден только вам",
    )
    _patch_once(
        path,
        "                    final TL_stars.StarGift gift = getGift();\n"
        "                    GiftAuctionController.getInstance(currentAccount).requestAuctionUpgrades(gift.gift_id, attrs -> {",
        "                    final TL_stars.StarGift gift = getGift();\n"
        "                    if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
        "                        showHint(LocaleController.formatString(R.string.Gift2RarityHint, percents(TLStarGiftAttributeHelper.getRarityPermille(attr))), textViewArr[0], false);\n"
        "                        loading[0] = false;\n"
        "                        return;\n"
        "                    }\n"
        "                    GiftAuctionController.getInstance(currentAccount).requestAuctionUpgrades(gift.gift_id, attrs -> {",
        "StarGiftSheet addAttributeRow local zero-RPC rarity tooltip",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n                        showHint(LocaleController.formatString(R.string.Gift2RarityHint",
    )
    _patch_once(
        path,
        "    public boolean showCraft() {\n"
        "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
        "        if (gift == null || gift.crafted) return false;",
        "    public boolean showCraft() {\n"
        "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
        "        if (gift == null || gift.crafted || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) return false;",
        "StarGiftSheet showCraft false for local gifts",
        eol_patch_fn,
        marker="public boolean showCraft() {\n        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n        if (gift == null || gift.crafted || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift))",
    )
    _patch_once(
        path,
        "    public boolean canCraft() {\n"
        "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
        "        if (gift == null || gift.crafted) return false;",
        "    public boolean canCraft() {\n"
        "        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n"
        "        if (gift == null || gift.crafted || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) return false;",
        "StarGiftSheet canCraft false for local gifts",
        eol_patch_fn,
        marker="public boolean canCraft() {\n        final TL_stars.TL_starGiftUnique gift = getUniqueGift();\n        if (gift == null || gift.crafted || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift))",
    )
    _patch_once(
        path,
        "    private void convert() {\n"
        "        final long selfId = UserConfig.getInstance(currentAccount).getClientUserId();",
        "    private void convert() {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
        "            getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, \"Локальный подарок\", \"Конвертация в звёзды недоступна для локального подарка\").show();\n"
        "            return;\n"
        "        }\n"
        "        final long selfId = UserConfig.getInstance(currentAccount).getClientUserId();",
        "StarGiftSheet convert local zero-RPC guard",
        eol_patch_fn,
        marker="Конвертация в звёзды недоступна для локального подарка",
    )
    _patch_variants(
        path,
        [
            "    private void toggleShow() {\n"
            "        if (button.isLoading()) return;\n"
            "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
            "            final boolean hidden = org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftHidden(currentAccount, savedStarGift);\n"
            "            if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
            "            dismiss();\n"
            "            final BaseFragment lastFragment = LaunchActivity.getSafeLastFragment();\n"
            "            if (lastFragment != null) {\n"
            "                final TLRPC.Document stDoc = savedStarGift.gift != null ? savedStarGift.gift.getDocument() : null;\n"
            "                if (stDoc != null) {\n"
            "                    BulletinFactory.of(lastFragment).createEmojiBulletin(\n"
            "                        stDoc,\n"
            "                        LocaleController.getString(hidden ? R.string.Gift2MadePrivateTitle : R.string.Gift2MadePublicTitle),\n"
            "                        LocaleController.getString(hidden ? R.string.Gift2MadePrivate : R.string.Gift2MadePublic)\n"
            "                    ).show(true);\n"
            "                } else {\n"
            "                    BulletinFactory.of(lastFragment).createSimpleBulletin(\n"
            "                        R.raw.chats_infotip,\n"
            "                        LocaleController.getString(hidden ? R.string.Gift2MadePrivateTitle : R.string.Gift2MadePublicTitle)\n"
            "                    ).show(true);\n"
            "                }\n"
            "            }\n"
            "            return;\n"
            "        }",
            "    private void toggleShow() {\n"
            "        if (button.isLoading()) return;",
        ],
        "    private void toggleShow() {\n"
        "        if (button.isLoading()) return;\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
        "            if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)) {\n"
        "                return;\n"
        "            }\n"
        "            final boolean hidden = org.telegram.ui.ColgramLocalProfileHelper.toggleLocalGiftHidden(currentAccount, savedStarGift);\n"
        "            if (onGiftUpdatedListener != null) onGiftUpdatedListener.run();\n"
        "            dismiss();\n"
        "            final BaseFragment lastFragment = LaunchActivity.getSafeLastFragment();\n"
        "            if (lastFragment != null) {\n"
        "                final TLRPC.Document stDoc = savedStarGift.gift != null ? savedStarGift.gift.getDocument() : null;\n"
        "                if (stDoc != null) {\n"
        "                    BulletinFactory.of(lastFragment).createEmojiBulletin(\n"
        "                        stDoc,\n"
        "                        LocaleController.getString(hidden ? R.string.Gift2MadePrivateTitle : R.string.Gift2MadePublicTitle),\n"
        "                        LocaleController.getString(hidden ? R.string.Gift2MadePrivate : R.string.Gift2MadePublic)\n"
        "                    ).show(true);\n"
        "                } else {\n"
        "                    BulletinFactory.of(lastFragment).createSimpleBulletin(\n"
        "                        R.raw.chats_infotip,\n"
        "                        LocaleController.getString(hidden ? R.string.Gift2MadePrivateTitle : R.string.Gift2MadePublicTitle)\n"
        "                    ).show(true);\n"
        "                }\n"
        "            }\n"
        "            return;\n"
        "        }",
        "StarGiftSheet toggleShow purely local hide/show handler + read-only draft guard",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)) {\n                return;\n            }\n            final boolean hidden =",
    )
    _patch_variants(
        path,
        [
            "    private void openUpgrade() {\n"
            "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
            "            long localId = savedStarGift != null ? org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift) : org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(getGift());\n"
            "            dismiss();\n"
            "            org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(LaunchActivity.getSafeLastFragment(), localId);\n"
            "            return;\n"
            "        }\n"
            "        if (currentHintView != null) {",
            "    private void openUpgrade() {\n"
            "        if (currentHintView != null) {",
        ],
        "    private void openUpgrade() {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
        "            long localId = savedStarGift != null ? org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(savedStarGift) : org.telegram.ui.ColgramLocalProfileHelper.extractLocalId(getGift());\n"
        "            dismiss();\n"
        "            if (localId > 0L) {\n"
        "                org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(LaunchActivity.getSafeLastFragment(), localId);\n"
        "            }\n"
        "            return;\n"
        "        }\n"
        "        if (currentHintView != null) {",
        "StarGiftSheet openUpgrade redirect saved local gift to studio editor (no-op for draft)",
        eol_patch_fn,
        marker="if (localId > 0L) {\n                org.telegram.ui.ColgramLocalProfileHelper.openLocalProfileStudio(LaunchActivity.getSafeLastFragment(), localId);",
    )
    _patch_once(
        path,
        "    private void doUpgrade() {\n"
        "        if (button.isLoading()) return;",
        "    private void doUpgrade() {\n"
        "        if (button.isLoading()) return;\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(getGift())) {\n"
        "            return;\n"
        "        }",
        "StarGiftSheet doUpgrade local zero-RPC guard",
        eol_patch_fn,
        marker="private void doUpgrade() {\n        if (button.isLoading()) return;\n        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift",
    )

    # 5b. set(TL_starGiftUnique): show authentic 1:1 action bar (Wear/Transfer/Resell) with local guards (read-only for draft localId <= 0), custom sender, skip value stats, guard canDelete
    _patch_variants(
        path,
        [
            "        final boolean withActions = walletTransaction == null;\n"
            "        topView.setInWallet(withActions && walletCollectible == null && sitsInBuiltInWallet(gift));\n"
            "        topView.setGift(gift, withActions && isMineWithActions(currentAccount, owner_id), withActions && isMineWithActions(currentAccount, host_id), isWorn(currentAccount, getUniqueGift()), getLink() != null, rolling);",
            "        final boolean colgramIsLocal = org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift);\n"
            "        topView.setGift(gift, isMineWithActions(currentAccount, owner_id), !colgramIsLocal && isMineWithActions(currentAccount, host_id), isWorn(currentAccount, getUniqueGift()), !colgramIsLocal && getLink() != null, rolling);",
            "        final boolean colgramIsLocal = org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift);\n"
            "        topView.setGift(gift, !colgramIsLocal && isMineWithActions(currentAccount, owner_id), !colgramIsLocal && isMineWithActions(currentAccount, host_id), !colgramIsLocal && isWorn(currentAccount, getUniqueGift()), !colgramIsLocal && getLink() != null, rolling);",
            "        topView.setGift(gift, isMineWithActions(currentAccount, owner_id), isMineWithActions(currentAccount, host_id), isWorn(currentAccount, getUniqueGift()), getLink() != null, rolling);",
        ],
        "        final boolean withActions = walletTransaction == null;\n"
        "        final boolean colgramIsLocal = org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift);\n"
        "        final boolean colgramIsDraftPreview = org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(gift);\n"
        "        topView.setInWallet(!colgramIsLocal && withActions && walletCollectible == null && sitsInBuiltInWallet(gift));\n"
        "        topView.setGift(gift, withActions && !colgramIsDraftPreview && isMineWithActions(currentAccount, owner_id), withActions && !colgramIsLocal && isMineWithActions(currentAccount, host_id), !colgramIsDraftPreview && isWorn(currentAccount, getUniqueGift()), !colgramIsLocal && getLink() != null, rolling);",
        "StarGiftSheet topView.setGift 1:1 local action bar (read-only for draft preview)",
        eol_patch_fn,
        marker="final boolean colgramIsDraftPreview = org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)",
    )
    _patch_upgrade(
        path,
        "                } else if (owner_id == 0 && gift.owner_name != null) {\n"
        "                    tableView.addRow(getString(R.string.Gift2Owner), gift.owner_name);\n"
        "                } else if (owner_id != 0) {\n"
        "                    TableRow row = tableView.addRowUserWithEmojiStatus(getString(R.string.Gift2Owner), currentAccount, owner_id, () -> openProfile(owner_id));\n"
        "                    ownerTextView = ((TableView.TableRowContent) row.getChildAt(1)).getChildAt(0);\n"
        "                }",
        "                } else if (colgramIsLocal) {\n"
        "                    if (owner_id != 0) {\n"
        "                        TableRow row = tableView.addRowUserWithEmojiStatus(getString(R.string.Gift2Owner), currentAccount, owner_id, () -> openProfile(owner_id));\n"
        "                        ownerTextView = ((TableView.TableRowContent) row.getChildAt(1)).getChildAt(0);\n"
        "                    }\n"
        "                    String colgramSender = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftSenderLabel(currentAccount, savedStarGift);\n"
        "                    if (!TextUtils.isEmpty(colgramSender)) {\n"
        "                        tableView.addRow(getString(R.string.Gift2From), colgramSender);\n"
        "                    }\n"
        "                } else if (owner_id == 0 && gift.owner_name != null) {\n"
        "                    tableView.addRow(getString(R.string.Gift2Owner), gift.owner_name);\n"
        "                } else if (owner_id != 0) {\n"
        "                    TableRow row = tableView.addRowUserWithEmojiStatus(getString(R.string.Gift2Owner), currentAccount, owner_id, () -> openProfile(owner_id));\n"
        "                    ownerTextView = ((TableView.TableRowContent) row.getChildAt(1)).getChildAt(0);\n"
        "                }",
        "                } else if (colgramIsLocal) {\n"
        "                    if (owner_id != 0) {\n"
        "                        TableRow row = tableView.addRowUserWithEmojiStatus(getString(R.string.Gift2Owner), currentAccount, owner_id, () -> openProfile(owner_id));\n"
        "                        ownerTextView = ((TableView.TableRowContent) row.getChildAt(1)).getChildAt(0);\n"
        "                    }\n"
        "                    long colgramSenderUid = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftSenderUserId(currentAccount, savedStarGift);\n"
        "                    if (colgramSenderUid > 0L) {\n"
        "                        tableView.addRowUser(getString(R.string.Gift2From), currentAccount, colgramSenderUid, () -> openProfile(colgramSenderUid), null, null);\n"
        "                    } else {\n"
        "                        String colgramSender = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftSenderLabel(currentAccount, savedStarGift);\n"
        "                        if (!TextUtils.isEmpty(colgramSender)) {\n"
        "                            tableView.addRow(getString(R.string.Gift2From), colgramSender);\n"
        "                        }\n"
        "                    }\n"
        "                } else if (owner_id == 0 && gift.owner_name != null) {\n"
        "                    tableView.addRow(getString(R.string.Gift2Owner), gift.owner_name);\n"
        "                } else if (owner_id != 0) {\n"
        "                    TableRow row = tableView.addRowUserWithEmojiStatus(getString(R.string.Gift2Owner), currentAccount, owner_id, () -> openProfile(owner_id));\n"
        "                    ownerTextView = ((TableView.TableRowContent) row.getChildAt(1)).getChildAt(0);\n"
        "                }",
        "StarGiftSheet unique gift authentic sender row (real user or custom name)",
        eol_patch_fn,
        marker="colgramSenderUid = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftSenderUserId",
    )
    _patch_once(
        path,
        "            if (!TextUtils.isEmpty(gift.slug) && (gift.flags & 256) != 0) {",
        "            if (!colgramIsLocal && !TextUtils.isEmpty(gift.slug) && (gift.flags & 256) != 0) {",
        "StarGiftSheet skip openValueStats for local gifts",
        eol_patch_fn,
        marker="if (!colgramIsLocal && !TextUtils.isEmpty(gift.slug) && (gift.flags & 256) != 0)",
    )
    _patch_once(
        path,
        "            final boolean canDelete = (\n"
        "                isMine(currentAccount, DialogObject.getPeerDialogId(gift.owner_id)) && (",
        "            final boolean canDelete = !colgramIsLocal && (\n"
        "                isMine(currentAccount, DialogObject.getPeerDialogId(gift.owner_id)) && (",
        "StarGiftSheet guard canDelete against local gift RPC",
        eol_patch_fn,
        marker="final boolean canDelete = !colgramIsLocal && (",
    )

    # 5c. set(SavedStarGift): non-unique custom sender, local banner, skip toggleShow RPC
    _patch_variants(
        path,
        [
            "            if (selfId != fromId || isForChannel) {\n"
            "                final TLRPC.User fromUser = MessagesController.getInstance(currentAccount).getUser(fromId);\n"
            "                tableView.addRowUser(getString(R.string.Gift2From), currentAccount, fromId, () -> openProfile(fromId), fromId != selfId && fromId != UserObject.ANONYMOUS && !fromBot && !UserObject.isDeleted(fromUser) && !isForChannel ? getString(R.string.Gift2ButtonSendGift) : null, () -> {\n"
            "                    openGiftSheet(fromId);\n"
            "                });\n"
            "            }",
            "            if (selfId != fromId || isForChannel) {\n"
            "                final TLRPC.User fromUser = MessagesController.getInstance(currentAccount).getUser(fromId);\n"
            "                tableView.addRowUser(getString(R.string.Gift2From), currentAccount, fromId, () -> openProfile(fromId), fromId != selfId && fromId != UserObject.ANONYMOUS && !fromBot && !UserObject.isDeleted(fromUser) && !isForChannel ? getString(R.string.Gift2ButtonSendGift) : null, () -> {\n"
            "                    new GiftSheet(getContext(), currentAccount, fromId, this::dismiss).show();\n"
            "                });\n"
            "            }",
        ],
        "            if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
        "                String colgramSender = org.telegram.ui.ColgramLocalProfileHelper.getLocalGiftSenderLabel(currentAccount, savedStarGift);\n"
        "                tableView.addRow(getString(R.string.Gift2From), TextUtils.isEmpty(colgramSender) ? \"Анонимно\" : colgramSender);\n"
        "            } else if (selfId != fromId || isForChannel) {\n"
        "                final TLRPC.User fromUser = MessagesController.getInstance(currentAccount).getUser(fromId);\n"
        "                tableView.addRowUser(getString(R.string.Gift2From), currentAccount, fromId, () -> openProfile(fromId), fromId != selfId && fromId != UserObject.ANONYMOUS && !fromBot && !UserObject.isDeleted(fromUser) && !isForChannel ? getString(R.string.Gift2ButtonSendGift) : null, () -> {\n"
        "                    openGiftSheet(fromId);\n"
        "                });\n"
        "            }",
        "StarGiftSheet non-unique custom sender row",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n                String colgramSender",
    )
    _patch_variants(
        path,
        [
            "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
            "            beforeTableTextView.setVisibility(View.VISIBLE);\n"
            "            beforeTableTextView.setText(org.telegram.ui.ColgramLocalProfileHelper.LOCAL_BANNER_TEXT);\n"
            "            beforeTableTextView.setTextColor(Theme.getColor(Theme.key_dialogTextGray2, resourcesProvider));\n"
            "        } else if (savedStarGift.refunded) {\n"
            "            beforeTableTextView.setVisibility(View.VISIBLE);\n"
            "            beforeTableTextView.setText(getString(R.string.Gift2Refunded));",
            "        if (savedStarGift.refunded) {\n"
            "            beforeTableTextView.setVisibility(View.VISIBLE);\n"
            "            beforeTableTextView.setText(getString(R.string.Gift2Refunded));",
        ],
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
        "            beforeTableTextView.setVisibility(View.VISIBLE);\n"
        "            beforeTableTextView.setText(org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)\n"
        "                    ? org.telegram.ui.ColgramLocalProfileHelper.LOCAL_PREVIEW_TAG\n"
        "                    : org.telegram.ui.ColgramLocalProfileHelper.LOCAL_BANNER_TEXT);\n"
        "            beforeTableTextView.setTextColor(Theme.getColor(Theme.key_dialogTextGray2, resourcesProvider));\n"
        "        } else if (savedStarGift.refunded) {\n"
        "            beforeTableTextView.setVisibility(View.VISIBLE);\n"
        "            beforeTableTextView.setText(getString(R.string.Gift2Refunded));",
        "StarGiftSheet local banner in beforeTableTextView (draft preview tag for localId <= 0)",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)\n                    ? org.telegram.ui.ColgramLocalProfileHelper.LOCAL_PREVIEW_TAG",
    )
    _patch_variants(
        path,
        [
            "        } else if (myProfile && isMine(currentAccount, dialogId)) { // colgram-local-toggle-show-enabled",
            "        } else if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift)) {\n"
            "            afterTableTextView.setVisibility(View.GONE);\n"
            "        } else if (myProfile && isMine(currentAccount, dialogId)) {",
            "        } else if (myProfile && isMine(currentAccount, dialogId)) {",
        ],
        "        } else if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)) {\n"
        "            afterTableTextView.setVisibility(View.GONE);\n"
        "        } else if (myProfile && isMine(currentAccount, dialogId)) { // colgram-local-toggle-show-enabled",
        "StarGiftSheet enable native Hide/Show link for saved local gifts, hide for draft preview",
        eol_patch_fn,
        marker="} else if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)) {\n            afterTableTextView.setVisibility(View.GONE);",
    )

    # 5d. getLink(), getInputStarGift(), show() zero-RPC guards
    _patch_once(
        path,
        "    private String getLink() {\n"
        "        final TL_stars.StarGift starGift = getGift();\n"
        "        if (starGift instanceof TL_stars.TL_starGiftUnique && starGift.slug != null) {",
        "    private String getLink() {\n"
        "        final TL_stars.StarGift starGift = getGift();\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(starGift)) {\n"
        "            return null;\n"
        "        }\n"
        "        if (starGift instanceof TL_stars.TL_starGiftUnique && starGift.slug != null) {",
        "StarGiftSheet getLink null for local gifts",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(starGift)) {\n            return null;",
    )
    _patch_once(
        path,
        "        if (slug != null && slugStarGift == null) {",
        "        if (slug != null && slugStarGift == null && org.telegram.ui.ColgramLocalProfileHelper.isLocalSlug(slug)) {\n"
        "            long localId = org.telegram.ui.ColgramLocalProfileHelper.extractLocalIdFromSlug(slug);\n"
        "            org.colgram.core.ColgramLocalProfileStore.LocalGiftSpec spec = org.colgram.core.ColgramLocalProfileStore.getGiftById(currentAccount, localId);\n"
        "            if (spec != null) {\n"
        "                TL_stars.SavedStarGift built = org.telegram.ui.ColgramLocalProfileHelper.buildSavedStarGift(currentAccount, spec);\n"
        "                if (built != null) {\n"
        "                    set(built, null);\n"
        "                    super.show();\n"
        "                }\n"
        "            }\n"
        "            return;\n"
        "        }\n"
        "        if (slug != null && slugStarGift == null) {",
        "StarGiftSheet show() skip getUniqueStarGift RPC for colgram_local_ slug",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramLocalProfileHelper.isLocalSlug(slug)",
    )
    _patch_once(
        path,
        "    public static TL_stars.InputSavedStarGift getInputStarGift(long dialogId, TL_stars.SavedStarGift g) {\n"
        "        if (!TextUtils.isEmpty(g.gift.slug)) {",
        "    public static TL_stars.InputSavedStarGift getInputStarGift(long dialogId, TL_stars.SavedStarGift g) {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) {\n"
        "            return null;\n"
        "        }\n"
        "        if (!TextUtils.isEmpty(g.gift.slug)) {",
        "StarGiftSheet static getInputStarGift null for local gifts",
        eol_patch_fn,
        marker="if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) {\n            return null;",
    )
    _patch_once(
        path,
        "    private TL_stars.InputSavedStarGift getInputStarGift() {\n"
        "        if (dialogId < 0) {",
        "    private TL_stars.InputSavedStarGift getInputStarGift() {\n"
        "        if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(slugStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalSlug(slug)) {\n"
        "            return null;\n"
        "        }\n"
        "        if (dialogId < 0) {",
        "StarGiftSheet instance getInputStarGift null for local gifts",
        eol_patch_fn,
        marker="isLocalGift(savedStarGift) || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(slugStarGift)",
    )


# ---------------------------------------------------------------------------
# 6. ProfileActivity.java & SharedMediaLayout.java
# ---------------------------------------------------------------------------

def _patch_profile_and_shared_media(repo_path: str, eol_patch_fn) -> None:
    profile = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java")

    # 6a. Menu ID constant + click handler + own profile menu shortcut
    _patch_once(
        profile,
        "    private final static int disable_no_forwards = 47;",
        "    private final static int disable_no_forwards = 47;\n"
        "    private final static int colgram_local_profile = 198;",
        "ProfileActivity colgram_local_profile menu constant",
        eol_patch_fn,
        marker="private final static int colgram_local_profile = 198;",
    )
    _patch_once(
        profile,
        "                } else if (id == edit_color) {\n"
        "//                    if (!getUserConfig().isPremium()) {\n"
        "//                        showDialog(new PremiumFeatureBottomSheet(ProfileActivity.this, PremiumPreviewFragment.PREMIUM_FEATURE_NAME_COLOR, true));\n"
        "//                        return;\n"
        "//                    }\n"
        "                    presentFragment(new PeerColorActivity(0).startOnProfile().setOnApplied(ProfileActivity.this));",
        "                } else if (id == edit_color) {\n"
        "//                    if (!getUserConfig().isPremium()) {\n"
        "//                        showDialog(new PremiumFeatureBottomSheet(ProfileActivity.this, PremiumPreviewFragment.PREMIUM_FEATURE_NAME_COLOR, true));\n"
        "//                        return;\n"
        "//                    }\n"
        "                    presentFragment(new PeerColorActivity(0).startOnProfile().setOnApplied(ProfileActivity.this));\n"
        "                } else if (id == colgram_local_profile) {\n"
        "                    presentFragment(new ColgramLocalProfileActivity());",
        "ProfileActivity actionBar click colgram_local_profile",
        eol_patch_fn,
        marker="else if (id == colgram_local_profile)",
    )
    _patch_once(
        profile,
        "                editColorItem = otherItem.addSubItem(edit_color, R.drawable.menu_profile_colors, LocaleController.getString(R.string.ProfileColorEdit));\n"
        "                updateEditColorIcon();",
        "                editColorItem = otherItem.addSubItem(edit_color, R.drawable.menu_profile_colors, LocaleController.getString(R.string.ProfileColorEdit));\n"
        "                updateEditColorIcon();\n"
        "                if (ColgramLocalProfileHelper.shouldShowProfileMenuShortcut(currentAccount, user.id)) {\n"
        "                    otherItem.addSubItem(colgram_local_profile, R.drawable.menu_gift, \"Оформление и подарки (локально)\");\n"
        "                }",
        "ProfileActivity otherItem optional local profile studio shortcut",
        eol_patch_fn,
        marker="shouldShowProfileMenuShortcut(currentAccount, user.id)",
    )

    # 6b. Gifts tab visibility gates in ProfileActivity (:3683, :10624)
    _patch_once(
        profile,
        "        } else if (openGifts && (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0)) {",
        "        } else if (openGifts && (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0 || ColgramLocalProfileHelper.hasLocalGifts(currentAccount, did))) {",
        "ProfileActivity openGifts gate include local gifts",
        eol_patch_fn,
        marker="ColgramLocalProfileHelper.hasLocalGifts(currentAccount, did)",
    )
    _patch_once(
        profile,
        "        if (!hasMedia && (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0)) {\n"
        "            hasMedia = true;\n"
        "        }",
        "        if (!hasMedia && (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0 || ColgramLocalProfileHelper.hasLocalGifts(currentAccount, getDialogId()))) {\n"
        "            hasMedia = true;\n"
        "        }",
        "ProfileActivity hasMedia gate include local gifts",
        eol_patch_fn,
        marker="ColgramLocalProfileHelper.hasLocalGifts(currentAccount, getDialogId())",
    )

    # 6c. Profile header backdrop / pattern / collectible status overlay (:11345-11362 / 13.4.6 :12411-12427)
    _patch_variants(
        profile,
        [
            "            final MessagesController.PeerColor wasPeerColor = peerColor;\n"
            "            peerColor = MessagesController.PeerColor.fromCollectible(emojiStatus);\n"
            "            if (peerColor == null) {\n"
            "                final int colorId = UserObject.getProfileColorId(user);\n"
            "                final MessagesController.PeerColors peerColors = MessagesController.getInstance(currentAccount).profilePeerColors;\n"
            "                peerColor = peerColors == null ? null : peerColors.getColor(colorId);\n"
            "            }\n"
            "            if (wasPeerColor != peerColor) {\n"
            "                updatedPeerColor();\n"
            "            }\n"
            "            if (topView != null) {\n"
            "                topView.setBackgroundEmojiId(emojiStatus instanceof TLRPC.TL_emojiStatusCollectible ? ((TLRPC.TL_emojiStatusCollectible) emojiStatus).pattern_document_id : UserObject.getOnlyProfileEmojiId(user), emojiStatus instanceof TLRPC.TL_emojiStatusCollectible, true);\n"
            "            }\n"
            "            if (ratingView != null) {\n"
            "                ratingView.updateColors(peerColor);\n"
            "            }\n"
            "            setCollectibleGiftStatus(emojiStatus instanceof TLRPC.TL_emojiStatusCollectible ? (TLRPC.TL_emojiStatusCollectible) emojiStatus : null);",
            "            final MessagesController.PeerColor wasPeerColor = peerColor;\n"
            "            peerColor = MessagesController.PeerColor.fromCollectible(user.emoji_status);\n"
            "            if (peerColor == null) {\n"
            "                final int colorId = UserObject.getProfileColorId(user);\n"
            "                final MessagesController.PeerColors peerColors = MessagesController.getInstance(currentAccount).profilePeerColors;\n"
            "                peerColor = peerColors == null ? null : peerColors.getColor(colorId);\n"
            "            }\n"
            "            if (wasPeerColor != peerColor) {\n"
            "                updatedPeerColor();\n"
            "            }\n"
            "            if (topView != null) {\n"
            "                topView.setBackgroundEmojiId(UserObject.getProfileEmojiId(user), user != null && user.emoji_status instanceof TLRPC.TL_emojiStatusCollectible, true);\n"
            "            }\n"
            "            if (ratingView != null) {\n"
            "                ratingView.updateColors(peerColor);\n"
            "            }\n"
            "            setCollectibleGiftStatus(user.emoji_status instanceof TLRPC.TL_emojiStatusCollectible ? (TLRPC.TL_emojiStatusCollectible) user.emoji_status : null);",
        ],
        "            final MessagesController.PeerColor wasPeerColor = peerColor;\n"
        "            final TLRPC.EmojiStatus colgramLocalStatusHdr = ColgramLocalProfileHelper.getLocalEmojiStatus(currentAccount, user.id);\n"
        "            final TLRPC.EmojiStatus colgramEffStatusHdr = colgramLocalStatusHdr != null ? colgramLocalStatusHdr : emojiStatus;\n"
        "            final MessagesController.PeerColor colgramLocalPeerColor = ColgramLocalProfileHelper.getLocalProfilePeerColor(currentAccount, user.id);\n"
        "            if (colgramLocalPeerColor != null) {\n"
        "                peerColor = colgramLocalPeerColor;\n"
        "            } else {\n"
        "                peerColor = MessagesController.PeerColor.fromCollectible(colgramEffStatusHdr);\n"
        "                if (peerColor == null) {\n"
        "                    final int colorId = UserObject.getProfileColorId(user);\n"
        "                    final MessagesController.PeerColors peerColors = MessagesController.getInstance(currentAccount).profilePeerColors;\n"
        "                    peerColor = peerColors == null ? null : peerColors.getColor(colorId);\n"
        "                }\n"
        "            }\n"
        "            if (wasPeerColor != peerColor) {\n"
        "                updatedPeerColor();\n"
        "            }\n"
        "            if (topView != null) {\n"
        "                topView.setBackgroundEmojiId(colgramEffStatusHdr instanceof TLRPC.TL_emojiStatusCollectible ? ((TLRPC.TL_emojiStatusCollectible) colgramEffStatusHdr).pattern_document_id : UserObject.getOnlyProfileEmojiId(user), colgramEffStatusHdr instanceof TLRPC.TL_emojiStatusCollectible, true);\n"
        "            }\n"
        "            if (ratingView != null) {\n"
        "                ratingView.updateColors(peerColor);\n"
        "            }\n"
        "            setCollectibleGiftStatus(colgramEffStatusHdr instanceof TLRPC.TL_emojiStatusCollectible ? (TLRPC.TL_emojiStatusCollectible) colgramEffStatusHdr : null);",
        "ProfileActivity header peerColor + pattern + collectible overlay",
        eol_patch_fn,
        marker="colgramLocalPeerColor = ColgramLocalProfileHelper.getLocalProfilePeerColor",
    )

    # 6d. Profile header badges (verified, custom badge, emoji status, premium star) + rightDrawableOnClick guard
    _patch_variants(
        profile,
        [
            "                if (user.scam || user.fake) {\n"
            "                    nameTextView.setRightDrawable2(getScamDrawable(user.scam ? 0 : 1));\n"
            "                    nameTextViewRightDrawable2ContentDescription = LocaleController.getString(R.string.ScamMessage);\n"
            "                } else if (user.verified) {\n"
            "                    nameTextView.setRightDrawable2(getVerifiedCrossfadeDrawable());\n"
            "                    nameTextViewRightDrawable2ContentDescription = LocaleController.getString(R.string.AccDescrVerified);\n"
            "                } else {\n"
            "                    nameTextView.setRightDrawable2(null);\n"
            "                    nameTextViewRightDrawable2ContentDescription = null;\n"
            "                }\n"
            "                if (user != null && !MessagesController.isSupportUser(user) && DialogObject.getEmojiStatusDocumentId(emojiStatus) != 0) {\n"
            "                    rightIconIsStatus = true;\n"
            "                    nameTextView.setRightDrawable(getEmojiStatusDrawable(emojiStatus, true, true));\n"
            "                    nameTextViewRightDrawableContentDescription = LocaleController.getString(R.string.AccDescrPremium);\n"
            "                } else if (getMessagesController().isPremiumUser(user)) {\n"
            "                    rightIconIsPremium = true;\n"
            "                    nameTextView.setRightDrawable(getEmojiStatusDrawable(null, true, true));\n"
            "                    nameTextViewRightDrawableContentDescription = LocaleController.getString(R.string.AccDescrPremium);\n"
            "                } else {\n"
            "                    nameTextView.setRightDrawable(null);\n"
            "                    nameTextViewRightDrawableContentDescription = null;\n"
            "                }\n"
            "                if (leftIcon == null && currentEncryptedChat == null && user.bot_verification_icon != 0) {\n"
            "                    nameTextView.setLeftDrawableOutside(true);\n"
            "                    leftIcon = getBotVerificationDrawable(user.bot_verification_icon, false);\n"
            "                } else {\n"
            "                    nameTextView.setLeftDrawableOutside(false);\n"
            "                }\n"
            "                nameTextView.setLeftDrawable(leftIcon);\n"
            "                if (rightIconIsStatus || rightIconIsPremium) {\n"
            "                    nameTextView.setRightDrawableOutside(true);\n"
            "                }\n"
            "                if (user.self && getMessagesController().isPremiumUser(user)) {\n"
            "                    nameTextView.setRightDrawableOnClick(v -> {\n"
            "                        showStatusSelect();\n"
            "                    });\n"
            "                }",
        ],
        "                final boolean colgramVerified = user.verified || ColgramLocalProfileHelper.isLocalOfficialVerified(currentAccount, user.id);\n"
        "                final TLRPC.EmojiStatus colgramLocalStatus = ColgramLocalProfileHelper.getLocalEmojiStatus(currentAccount, user.id);\n"
        "                final TLRPC.EmojiStatus colgramEffStatus = colgramLocalStatus != null ? colgramLocalStatus : emojiStatus;\n"
        "                final long colgramCustomBadge = ColgramLocalProfileHelper.getLocalCustomBadgeDocId(currentAccount, user.id);\n"
        "                final long colgramEffBotIcon = colgramCustomBadge != 0L ? colgramCustomBadge : user.bot_verification_icon;\n"
        "                if (user.scam || user.fake) {\n"
        "                    nameTextView.setRightDrawable2(getScamDrawable(user.scam ? 0 : 1));\n"
        "                    nameTextViewRightDrawable2ContentDescription = LocaleController.getString(R.string.ScamMessage);\n"
        "                } else if (colgramVerified) {\n"
        "                    nameTextView.setRightDrawable2(getVerifiedCrossfadeDrawable());\n"
        "                    nameTextViewRightDrawable2ContentDescription = LocaleController.getString(R.string.AccDescrVerified);\n"
        "                } else {\n"
        "                    nameTextView.setRightDrawable2(null);\n"
        "                    nameTextViewRightDrawable2ContentDescription = null;\n"
        "                }\n"
        "                if (user != null && !MessagesController.isSupportUser(user) && DialogObject.getEmojiStatusDocumentId(colgramEffStatus) != 0) {\n"
        "                    rightIconIsStatus = true;\n"
        "                    nameTextView.setRightDrawable(getEmojiStatusDrawable(colgramEffStatus, true, true));\n"
        "                    nameTextViewRightDrawableContentDescription = LocaleController.getString(R.string.AccDescrPremium);\n"
        "                } else if (getMessagesController().isPremiumUser(user)) {\n"
        "                    rightIconIsPremium = true;\n"
        "                    nameTextView.setRightDrawable(getEmojiStatusDrawable(null, true, true));\n"
        "                    nameTextViewRightDrawableContentDescription = LocaleController.getString(R.string.AccDescrPremium);\n"
        "                } else {\n"
        "                    nameTextView.setRightDrawable(null);\n"
        "                    nameTextViewRightDrawableContentDescription = null;\n"
        "                }\n"
        "                if (leftIcon == null && currentEncryptedChat == null && colgramEffBotIcon != 0) {\n"
        "                    nameTextView.setLeftDrawableOutside(true);\n"
        "                    leftIcon = getBotVerificationDrawable(colgramEffBotIcon, false);\n"
        "                } else {\n"
        "                    nameTextView.setLeftDrawableOutside(false);\n"
        "                }\n"
        "                nameTextView.setLeftDrawable(leftIcon);\n"
        "                if (rightIconIsStatus || rightIconIsPremium) {\n"
        "                    nameTextView.setRightDrawableOutside(true);\n"
        "                }\n"
        "                if (user.self && (getMessagesController().isPremiumUser(user) || colgramLocalStatus != null)) {\n"
        "                    nameTextView.setRightDrawableOnClick(v -> {\n"
        "                        if (ColgramLocalProfileHelper.hasAnyLocalStatusOrPremiumOverride(currentAccount, user.id) && !getUserConfig().isPremium()) {\n"
        "                            presentFragment(new ColgramLocalProfileActivity());\n"
        "                            return;\n"
        "                        }\n"
        "                        showStatusSelect();\n"
        "                    });\n"
        "                }",
        "ProfileActivity local verified/status/custom badge overlays + click guard",
        eol_patch_fn,
        marker="final boolean colgramVerified = user.verified || ColgramLocalProfileHelper.isLocalOfficialVerified",
    )

    # 6e. Collectible hint click guard (:16705)
    _patch_once(
        profile,
        "            collectibleHint.setOnClickListener(v -> {\n"
        "                Browser.openUrl(getContext(), \"https://\" + getMessagesController().linkPrefix + \"/nft/\" + slug);\n"
        "            });",
        "            collectibleHint.setOnClickListener(v -> {\n"
        "                if (ColgramLocalProfileHelper.openLocalGiftSheetBySlug(getContext(), currentAccount, getDialogId(), slug, resourcesProvider)) {\n"
        "                    return;\n"
        "                }\n"
        "                Browser.openUrl(getContext(), \"https://\" + getMessagesController().linkPrefix + \"/nft/\" + slug);\n"
        "            });",
        "ProfileActivity collectibleHint click local gift guard",
        eol_patch_fn,
        marker="if (ColgramLocalProfileHelper.openLocalGiftSheetBySlug(getContext(), currentAccount, getDialogId(), slug",
    )

    # 6f. Local custom verification description row (:14067 / 13.4.6 :15009 / 13.5.0 :14825)
    _patch_variants(
        profile,
        [
            "                        TL_bots.BotVerification bot_verification = userInfo != null ? userInfo.bot_verification : chatInfo != null ? chatInfo.bot_verification : null;",
            "                        TL_bots.botVerification bot_verification = userInfo != null ? userInfo.bot_verification : chatInfo != null ? chatInfo.bot_verification : null;",
            "                        TLGen_BotVerification bot_verification = userInfo != null ? userInfo.bot_verification : chatInfo != null ? chatInfo.bot_verification : null;",
        ],
        "                        TLGen_BotVerification bot_verification = userInfo != null ? userInfo.bot_verification : chatInfo != null ? chatInfo.bot_verification : null;\n"
        "                        if (bot_verification == null) {\n"
        "                            bot_verification = ColgramLocalProfileHelper.getLocalBotVerification(currentAccount, did);\n"
        "                        }",
        "ProfileActivity local custom verification description row",
        eol_patch_fn,
        marker="ColgramLocalProfileHelper.getLocalBotVerification(currentAccount, did)",
    )

    # 6g. Local Star Rating overlays (:5684, :9266, :10394, :16755-16886)
    _patch_once(
        profile,
        "        ratingView.setOnClickListener(this::showStarRatingBottomSheet);\n"
        "        if (userInfo != null) {\n"
        "            ratingView.set(userInfo.stars_rating);\n"
        "        }",
        "        ratingView.setOnClickListener(this::showStarRatingBottomSheet);\n"
        "        final TL_stars.Tl_starsRating colgramInitRating = ColgramLocalProfileHelper.getLocalStarRating(currentAccount, userId);\n"
        "        if (colgramInitRating != null) {\n"
        "            ratingView.set(colgramInitRating);\n"
        "        } else if (userInfo != null) {\n"
        "            ratingView.set(userInfo.stars_rating);\n"
        "        }",
        "ProfileActivity createView local star rating",
        eol_patch_fn,
        marker="colgramInitRating = ColgramLocalProfileHelper.getLocalStarRating",
    )
    _patch_once(
        profile,
        "            if (uid == userId) {\n"
        "                userInfo = (TLRPC.UserFull) args[1];\n"
        "                if (ratingView != null) {\n"
        "                    ratingView.set(userInfo.stars_rating);\n"
        "                }",
        "            if (uid == userId) {\n"
        "                userInfo = (TLRPC.UserFull) args[1];\n"
        "                if (ratingView != null) {\n"
        "                    TL_stars.Tl_starsRating colgramRating = ColgramLocalProfileHelper.getLocalStarRating(currentAccount, userId);\n"
        "                    ratingView.set(colgramRating != null ? colgramRating : userInfo.stars_rating);\n"
        "                }",
        "ProfileActivity userInfoDidLoad local star rating",
        eol_patch_fn,
        marker="TL_stars.Tl_starsRating colgramRating = ColgramLocalProfileHelper.getLocalStarRating(currentAccount, userId);\n                    ratingView.set(colgramRating != null",
    )
    _patch_once(
        profile,
        "        userInfo = value;\n"
        "        if (ratingView != null) {\n"
        "            ratingView.set(userInfo.stars_rating);\n"
        "        }",
        "        userInfo = value;\n"
        "        if (ratingView != null) {\n"
        "            TL_stars.Tl_starsRating colgramRating = ColgramLocalProfileHelper.getLocalStarRating(currentAccount, userId);\n"
        "            ratingView.set(colgramRating != null ? colgramRating : (userInfo != null ? userInfo.stars_rating : null));\n"
        "        }",
        "ProfileActivity setUserInfo local star rating",
        eol_patch_fn,
        marker="ratingView.set(colgramRating != null ? colgramRating : (userInfo != null ? userInfo.stars_rating : null))",
    )
    _patch_once(
        profile,
        "        final TLRPC.UserFull userFull = getUserInfo();\n"
        "        if (userFull == null || userFull.stars_rating == null) {\n"
        "            return;\n"
        "        }",
        "        final TLRPC.UserFull userFull = getUserInfo();\n"
        "        final TL_stars.Tl_starsRating colgramLocalRating = ColgramLocalProfileHelper.getLocalStarRating(currentAccount, getDialogId());\n"
        "        final TL_stars.Tl_starsRating colgramEffectiveRating = colgramLocalRating != null ? colgramLocalRating : (userFull != null ? userFull.stars_rating : null);\n"
        "        if (colgramEffectiveRating == null) {\n"
        "            return;\n"
        "        }",
        "ProfileActivity showStarRatingBottomSheet local rating lookup",
        eol_patch_fn,
        marker="colgramLocalRating = ColgramLocalProfileHelper.getLocalStarRating(currentAccount, getDialogId())",
    )
    _patch_once(
        profile,
        "            limitPreviewView.setStarRating(userFull.stars_rating);",
        "            limitPreviewView.setStarRating(colgramEffectiveRating);",
        "ProfileActivity showStarRatingBottomSheet bind effective rating",
        eol_patch_fn,
        marker="limitPreviewView.setStarRating(colgramEffectiveRating);",
    )
    _patch_once(
        profile,
        "        if (userFull.stars_my_pending_rating != null) {",
        "        if (colgramLocalRating == null && userFull != null && userFull.stars_my_pending_rating != null) {",
        "ProfileActivity showStarRatingBottomSheet skip pending rating when local",
        eol_patch_fn,
        marker="colgramLocalRating == null && userFull != null && userFull.stars_my_pending_rating != null",
    )
    _patch_once(
        profile,
        "        if (userFull.id == UserConfig.getInstance(currentAccount).getClientUserId()) {\n"
        "            titleView2.setText(AndroidUtilities.replaceTags(LocaleController.getString(R.string.StarRatingSelfDescription)));\n"
        "        } else {",
        "        if (colgramLocalRating != null) {\n"
        "            titleView2.setText(\"Локальный предпросмотр · видите только вы\");\n"
        "        } else if (userFull != null && userFull.id == UserConfig.getInstance(currentAccount).getClientUserId()) {\n"
        "            titleView2.setText(AndroidUtilities.replaceTags(LocaleController.getString(R.string.StarRatingSelfDescription)));\n"
        "        } else {",
        "ProfileActivity showStarRatingBottomSheet local preview note",
        eol_patch_fn,
        marker="titleView2.setText(\"Локальный предпросмотр · видите только вы\");",
    )

    # 6h. Local Bio Preview Override (:10727, :10746, :13734-13755)
    _patch_once(
        profile,
        "                boolean hasInfo = userInfo != null && !TextUtils.isEmpty(userInfo.about) || user != null && !TextUtils.isEmpty(username);",
        "                String colgramLocalBio = ColgramLocalProfileHelper.getLocalBioOverride(currentAccount, userId);\n"
        "                boolean hasInfo = (userInfo != null && !TextUtils.isEmpty(userInfo.about)) || colgramLocalBio != null || (user != null && !TextUtils.isEmpty(username));",
        "ProfileActivity hasInfo include local bio override",
        eol_patch_fn,
        marker="colgramLocalBio = ColgramLocalProfileHelper.getLocalBioOverride(currentAccount, userId)",
    )
    _patch_once(
        profile,
        "                if (userInfo != null && !TextUtils.isEmpty(userInfo.about)) {\n"
        "                    userInfoRow = rowCount++;\n"
        "                }",
        "                if ((userInfo != null && !TextUtils.isEmpty(userInfo.about)) || colgramLocalBio != null) {\n"
        "                    userInfoRow = rowCount++;\n"
        "                }",
        "ProfileActivity userInfoRow include local bio override",
        eol_patch_fn,
        marker="((userInfo != null && !TextUtils.isEmpty(userInfo.about)) || colgramLocalBio != null)",
    )
    _patch_once(
        profile,
        "                    if (position == userInfoRow) {\n"
        "                        TLRPC.User user = userInfo.user != null ? userInfo.user : getMessagesController().getUser(userInfo.id);\n"
        "                        boolean addlinks = isBot || (user != null && user.premium && userInfo.about != null);\n"
        "                        aboutLinkCell.setTextAndValue(userInfo.about, LocaleController.getString(R.string.UserBio), addlinks);\n"
        "                    } else if (position == channelInfoRow) {\n"
        "                        String text = chatInfo.about;\n"
        "                        while (text.contains(\"\\n\\n\\n\")) {\n"
        "                            text = text.replace(\"\\n\\n\\n\", \"\\n\\n\");\n"
        "                        }\n"
        "                        aboutLinkCell.setTextAndValue(text, LocaleController.getString(R.string.DescriptionPlaceholder), ChatObject.isChannel(currentChat) && !currentChat.megagroup);\n"
        "                    } else if (position == bioRow) {\n"
        "                        String value;\n"
        "                        if (userInfo == null || !TextUtils.isEmpty(userInfo.about)) {\n"
        "                            value = userInfo == null ? LocaleController.getString(R.string.Loading) : userInfo.about;\n"
        "                            aboutLinkCell.setTextAndValue(value, LocaleController.getString(R.string.UserBio), getUserConfig().isPremium());\n"
        "                            currentBio = userInfo != null ? userInfo.about : null;\n"
        "                        } else {\n"
        "                            aboutLinkCell.setTextAndValue(LocaleController.getString(R.string.UserBio), LocaleController.getString(R.string.UserBioDetail), false);\n"
        "                            currentBio = null;\n"
        "                        }\n"
        "                        aboutLinkCell.setMoreButtonDisabled(true);\n"
        "                    }",
        "                    if (position == userInfoRow) {\n"
        "                        String colgramBio = ColgramLocalProfileHelper.getLocalBioOverride(currentAccount, userId);\n"
        "                        TLRPC.User user = (userInfo != null && userInfo.user != null) ? userInfo.user : getMessagesController().getUser(userId);\n"
        "                        String bioText = colgramBio != null ? colgramBio : (userInfo != null ? userInfo.about : \"\");\n"
        "                        boolean addlinks = isBot || ((user != null && (user.premium || ColgramLocalProfileHelper.getLocalPremiumBadge(currentAccount, user.id))) && bioText != null);\n"
        "                        aboutLinkCell.setTextAndValue(bioText, LocaleController.getString(R.string.UserBio), addlinks);\n"
        "                    } else if (position == channelInfoRow) {\n"
        "                        String text = chatInfo.about;\n"
        "                        while (text.contains(\"\\n\\n\\n\")) {\n"
        "                            text = text.replace(\"\\n\\n\\n\", \"\\n\\n\");\n"
        "                        }\n"
        "                        aboutLinkCell.setTextAndValue(text, LocaleController.getString(R.string.DescriptionPlaceholder), ChatObject.isChannel(currentChat) && !currentChat.megagroup);\n"
        "                    } else if (position == bioRow) {\n"
        "                        String colgramBio = ColgramLocalProfileHelper.getLocalBioOverride(currentAccount, userId);\n"
        "                        boolean colgramBioLinks = getUserConfig().isPremium() || ColgramLocalProfileHelper.getLocalPremiumBadge(currentAccount, userId);\n"
        "                        String value;\n"
        "                        if (colgramBio != null) {\n"
        "                            aboutLinkCell.setTextAndValue(colgramBio, LocaleController.getString(R.string.UserBio), colgramBioLinks);\n"
        "                            currentBio = colgramBio;\n"
        "                        } else if (userInfo == null || !TextUtils.isEmpty(userInfo.about)) {\n"
        "                            value = userInfo == null ? LocaleController.getString(R.string.Loading) : userInfo.about;\n"
        "                            aboutLinkCell.setTextAndValue(value, LocaleController.getString(R.string.UserBio), colgramBioLinks);\n"
        "                            currentBio = userInfo != null ? userInfo.about : null;\n"
        "                        } else {\n"
        "                            aboutLinkCell.setTextAndValue(LocaleController.getString(R.string.UserBio), LocaleController.getString(R.string.UserBioDetail), false);\n"
        "                            currentBio = null;\n"
        "                        }\n"
        "                        aboutLinkCell.setMoreButtonDisabled(true);\n"
        "                    }",
        "ProfileActivity bind local bio preview override",
        eol_patch_fn,
        marker="String colgramBio = ColgramLocalProfileHelper.getLocalBioOverride(currentAccount, userId);",
    )

    _patch_once(
        profile,
        "                } else if (sharedMediaLayout != null) {\n"
        "                    sharedMediaLayout.updateTabs(true);\n"
        "                }",
        "                } else if (sharedMediaLayout != null) {\n"
        "                    sharedMediaLayout.updateTabs(true);\n"
        "                    updateSelectedMediaTabText();\n"
        "                }",
        "ProfileActivity starUserGiftsLoaded refresh selected media tab count text",
        eol_patch_fn,
        marker="sharedMediaLayout.updateTabs(true);\n                    updateSelectedMediaTabText();",
    )

    # 6i. SharedMediaLayout.java Gifts tab visibility gates (:1620, :1634, :6861)
    sml = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Components/SharedMediaLayout.java")
    _patch_once(
        sml,
        "        } else if (main_tab instanceof TLRPC.TL_profileTabGifts && (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0)) {",
        "        } else if (main_tab instanceof TLRPC.TL_profileTabGifts && (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0 || org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts(parent != null ? parent.getCurrentAccount() : UserConfig.selectedAccount, did))) {",
        "SharedMediaLayout initialTab main_tab gifts include local",
        eol_patch_fn,
        marker="TL_profileTabGifts && (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0 || org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts",
    )
    _patch_once(
        sml,
        "        } else if (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0) {",
        "        } else if (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0 || org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts(parent != null ? parent.getCurrentAccount() : UserConfig.selectedAccount, did)) {",
        "SharedMediaLayout initialTab default gifts include local",
        eol_patch_fn,
        marker="} else if (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0 || org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts",
    )
    _patch_once(
        sml,
        "        boolean hasGifts = giftsContainer != null && (userInfo != null && userInfo.stargifts_count > 0 || info != null && info.stargifts_count > 0);",
        "        boolean hasGifts = giftsContainer != null && (userInfo != null && userInfo.stargifts_count > 0 || info != null && info.stargifts_count > 0 || org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts(profileActivity != null ? profileActivity.getCurrentAccount() : UserConfig.selectedAccount, dialog_id));",
        "SharedMediaLayout updateTabs hasGifts include local",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts(profileActivity != null",
    )


# ---------------------------------------------------------------------------
# 7. UserObject.java, DialogObject.java, MessagesController.java
# ---------------------------------------------------------------------------

def _patch_read_time_models(repo_path: str, eol_patch_fn) -> None:
    user_obj = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/messenger/UserObject.java")
    _patch_once(
        user_obj,
        "    public static Long getEmojiStatusDocumentId(TLRPC.User user) {\n"
        "        if (user == null) {\n"
        "            return null;\n"
        "        }\n"
        "        return getEmojiStatusDocumentId(user.emoji_status);\n"
        "    }",
        "    public static Long getEmojiStatusDocumentId(TLRPC.User user) {\n"
        "        if (user == null) {\n"
        "            return null;\n"
        "        }\n"
        "        Long colgramDoc = org.telegram.ui.ColgramLocalProfileHelper.getEmojiStatusDocumentIdOverlay(user);\n"
        "        if (colgramDoc != null) {\n"
        "            return colgramDoc;\n"
        "        }\n"
        "        return getEmojiStatusDocumentId(user.emoji_status);\n"
        "    }",
        "UserObject getEmojiStatusDocumentId local overlay",
        eol_patch_fn,
        marker="getEmojiStatusDocumentIdOverlay(user)",
    )
    _patch_once(
        user_obj,
        "    public static int getColorId(TLRPC.User user) {\n"
        "        if (user == null) return 0;\n"
        "        if (user.color instanceof TLRPC.TL_peerColor && (user.color.flags & 1) != 0) return user.color.color;\n"
        "        return (int) (user.id % 7);\n"
        "    }\n\n"
        "    public static long getEmojiId(TLRPC.User user) {\n"
        "        if (user != null && user.color instanceof TLRPC.TL_peerColor && (user.color.flags & 2) != 0) return user.color.background_emoji_id;\n"
        "        return 0;\n"
        "    }\n\n"
        "    public static int getProfileColorId(TLRPC.User user) {\n"
        "        if (user == null) return 0;\n"
        "        if (user.profile_color instanceof TLRPC.TL_peerColor && (user.profile_color.flags & 1) != 0) return user.profile_color.color;\n"
        "        return -1;\n"
        "    }\n\n"
        "    public static long getProfileEmojiId(TLRPC.User user) {\n"
        "        if (user != null && user.emoji_status instanceof TLRPC.TL_emojiStatusCollectible) {\n"
        "            return ((TLRPC.TL_emojiStatusCollectible) user.emoji_status).pattern_document_id;\n"
        "        }\n"
        "        if (user != null && user.profile_color != null && (user.profile_color.flags & 2) != 0) return user.profile_color.background_emoji_id;\n"
        "        return 0;\n"
        "    }\n\n"
        "    public static long getOnlyProfileEmojiId(TLRPC.User user) {\n"
        "        if (user != null && user.profile_color instanceof TLRPC.TL_peerColor && (user.profile_color.flags & 2) != 0) return user.profile_color.background_emoji_id;\n"
        "        return 0;\n"
        "    }",
        "    public static int getColorId(TLRPC.User user) {\n"
        "        if (user == null) return 0;\n"
        "        int colgramAccent = org.telegram.ui.ColgramLocalProfileHelper.getAccentColorIdOverlay(user);\n"
        "        if (colgramAccent >= 0) return colgramAccent;\n"
        "        if (user.color instanceof TLRPC.TL_peerColor && (user.color.flags & 1) != 0) return user.color.color;\n"
        "        return (int) (user.id % 7);\n"
        "    }\n\n"
        "    public static long getEmojiId(TLRPC.User user) {\n"
        "        long colgramAccentEmoji = org.telegram.ui.ColgramLocalProfileHelper.getAccentEmojiIdOverlay(user);\n"
        "        if (colgramAccentEmoji != 0L) return colgramAccentEmoji;\n"
        "        if (user != null && user.color instanceof TLRPC.TL_peerColor && (user.color.flags & 2) != 0) return user.color.background_emoji_id;\n"
        "        return 0;\n"
        "    }\n\n"
        "    public static int getProfileColorId(TLRPC.User user) {\n"
        "        if (user == null) return 0;\n"
        "        int colgramProf = org.telegram.ui.ColgramLocalProfileHelper.getProfileColorIdOverlay(user);\n"
        "        if (colgramProf >= 0) return colgramProf;\n"
        "        if (user.profile_color instanceof TLRPC.TL_peerColor && (user.profile_color.flags & 1) != 0) return user.profile_color.color;\n"
        "        return -1;\n"
        "    }\n\n"
        "    public static long getProfileEmojiId(TLRPC.User user) {\n"
        "        long colgramProfEmoji = org.telegram.ui.ColgramLocalProfileHelper.getProfileEmojiIdOverlay(user);\n"
        "        if (colgramProfEmoji != 0L) return colgramProfEmoji;\n"
        "        if (user != null && user.emoji_status instanceof TLRPC.TL_emojiStatusCollectible) {\n"
        "            return ((TLRPC.TL_emojiStatusCollectible) user.emoji_status).pattern_document_id;\n"
        "        }\n"
        "        if (user != null && user.profile_color != null && (user.profile_color.flags & 2) != 0) return user.profile_color.background_emoji_id;\n"
        "        return 0;\n"
        "    }\n\n"
        "    public static long getOnlyProfileEmojiId(TLRPC.User user) {\n"
        "        long colgramProfEmoji = org.telegram.ui.ColgramLocalProfileHelper.getProfileEmojiIdOverlay(user);\n"
        "        if (colgramProfEmoji != 0L) return colgramProfEmoji;\n"
        "        if (user != null && user.profile_color instanceof TLRPC.TL_peerColor && (user.profile_color.flags & 2) != 0) return user.profile_color.background_emoji_id;\n"
        "        return 0;\n"
        "    }",
        "UserObject color + pattern local overlays",
        eol_patch_fn,
        marker="getAccentColorIdOverlay(user)",
    )

    dialog_obj = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/messenger/DialogObject.java")
    _patch_once(
        dialog_obj,
        "    public static boolean isEmojiStatusCollectible(long dialogId) {\n"
        "        if (dialogId >= 0) {",
        "    public static boolean isEmojiStatusCollectible(long dialogId) {\n"
        "        if (dialogId > 0 && org.telegram.ui.ColgramLocalProfileHelper.isCollectibleStatusOverlay(UserConfig.selectedAccount, dialogId)) {\n"
        "            return true;\n"
        "        }\n"
        "        if (dialogId >= 0) {",
        "DialogObject isEmojiStatusCollectible local overlay",
        eol_patch_fn,
        marker="isCollectibleStatusOverlay(UserConfig.selectedAccount, dialogId)",
    )
    _patch_once(
        dialog_obj,
        "    public static long getEmojiStatusDocumentId(long dialogId) {\n"
        "        if (dialogId >= 0) {",
        "    public static long getEmojiStatusDocumentId(long dialogId) {\n"
        "        if (dialogId > 0) {\n"
        "            long colgramDoc = org.telegram.ui.ColgramLocalProfileHelper.getLocalEmojiStatusDocumentId(UserConfig.selectedAccount, dialogId);\n"
        "            if (colgramDoc != 0L) return colgramDoc;\n"
        "        }\n"
        "        if (dialogId >= 0) {",
        "DialogObject getEmojiStatusDocumentId local overlay",
        eol_patch_fn,
        marker="getLocalEmojiStatusDocumentId(UserConfig.selectedAccount, dialogId)",
    )
    _patch_once(
        dialog_obj,
        "    public static long getBotVerificationIcon(TLObject object) {\n"
        "        if (object instanceof TLRPC.User) {",
        "    public static long getBotVerificationIcon(TLObject object) {\n"
        "        long colgramIcon = org.telegram.ui.ColgramLocalProfileHelper.getCustomBadgeIconOverlay(object);\n"
        "        if (colgramIcon != 0L) {\n"
        "            return colgramIcon;\n"
        "        }\n"
        "        if (object instanceof TLRPC.User) {",
        "DialogObject getBotVerificationIcon local custom badge overlay",
        eol_patch_fn,
        marker="getCustomBadgeIconOverlay(object)",
    )

    msg_ctrl = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
    _patch_once(
        msg_ctrl,
        "    public boolean isPremiumUser(TLRPC.User currentUser) {\n"
        "        return currentUser != null && currentUser.premium && !isSupportUser(currentUser);\n"
        "    }",
        "    public boolean isPremiumUser(TLRPC.User currentUser) {\n"
        "        if (currentUser == null || isSupportUser(currentUser)) return false;\n"
        "        return currentUser.premium || org.telegram.ui.ColgramLocalProfileHelper.getLocalPremiumBadge(currentAccount, currentUser.id);\n"
        "    }",
        "MessagesController isPremiumUser local visual badge overlay",
        eol_patch_fn,
        marker="getLocalPremiumBadge(currentAccount, currentUser.id)",
    )


# ---------------------------------------------------------------------------
# 8. DialogsActivity.java, DialogCell.java, ChatAvatarContainer.java, SelectAnimatedEmojiDialog.java
# ---------------------------------------------------------------------------

def _patch_dialogs_and_chat_headers(repo_path: str, eol_patch_fn) -> None:
    dialogs = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java")
    _patch_once(
        dialogs,
        "        if (emojiStatusId != null) {\n"
        "            final boolean isCollectible = user.emoji_status instanceof TLRPC.TL_emojiStatusCollectible;\n"
        "            statusDrawable.set(emojiStatusId, animated);\n"
        "            statusDrawable.setParticles(isCollectible, animated);\n"
        "            if (isCollectible) {\n"
        "                statusDrawableGiftId = ((TLRPC.TL_emojiStatusCollectible) user.emoji_status).collectible_id;\n"
        "            }\n"
        "            actionBar.setRightDrawableOnClick(e -> {\n"
        "                if (dialogStoriesCellVisible && dialogStoriesCell != null && !dialogStoriesCell.isExpanded()) {\n"
        "                    scrollToTop(true, true);\n"
        "                    return;\n"
        "                }\n"
        "                showSelectStatusDialog();\n"
        "            });",
        "        if (emojiStatusId != null) {\n"
        "            final TLRPC.TL_emojiStatusCollectible colgramCol = user != null ? ColgramLocalProfileHelper.getLocalCollectibleEmojiStatus(currentAccount, user.id) : null;\n"
        "            final boolean isCollectible = colgramCol != null || (user != null && user.emoji_status instanceof TLRPC.TL_emojiStatusCollectible);\n"
        "            statusDrawable.set(emojiStatusId, animated);\n"
        "            statusDrawable.setParticles(isCollectible, animated);\n"
        "            if (colgramCol != null) {\n"
        "                statusDrawableGiftId = colgramCol.collectible_id;\n"
        "            } else if (user != null && user.emoji_status instanceof TLRPC.TL_emojiStatusCollectible) {\n"
        "                statusDrawableGiftId = ((TLRPC.TL_emojiStatusCollectible) user.emoji_status).collectible_id;\n"
        "            }\n"
        "            actionBar.setRightDrawableOnClick(e -> {\n"
        "                if (dialogStoriesCellVisible && dialogStoriesCell != null && !dialogStoriesCell.isExpanded()) {\n"
        "                    scrollToTop(true, true);\n"
        "                    return;\n"
        "                }\n"
        "                if (user != null && ColgramLocalProfileHelper.hasAnyLocalStatusOrPremiumOverride(currentAccount, user.id) && !getUserConfig().isPremium()) {\n"
        "                    presentFragment(new ColgramLocalProfileActivity());\n"
        "                    return;\n"
        "                }\n"
        "                showSelectStatusDialog();\n"
        "            });",
        "DialogsActivity updateStatus local collectible + click guard (emoji)",
        eol_patch_fn,
        marker="colgramCol = user != null ? ColgramLocalProfileHelper.getLocalCollectibleEmojiStatus",
    )
    _patch_once(
        dialogs,
        "            statusDrawable.set(premiumStar, animated);\n"
        "            statusDrawable.setParticles(false, animated);\n"
        "            actionBar.setRightDrawableOnClick(e -> {\n"
        "                if (dialogStoriesCellVisible && dialogStoriesCell != null && !dialogStoriesCell.isExpanded()) {\n"
        "                    scrollToTop(true, true);\n"
        "                    return;\n"
        "                }\n"
        "                showSelectStatusDialog();\n"
        "            });",
        "            statusDrawable.set(premiumStar, animated);\n"
        "            statusDrawable.setParticles(false, animated);\n"
        "            actionBar.setRightDrawableOnClick(e -> {\n"
        "                if (dialogStoriesCellVisible && dialogStoriesCell != null && !dialogStoriesCell.isExpanded()) {\n"
        "                    scrollToTop(true, true);\n"
        "                    return;\n"
        "                }\n"
        "                if (ColgramLocalProfileHelper.hasAnyLocalStatusOrPremiumOverride(currentAccount, user.id) && !getUserConfig().isPremium()) {\n"
        "                    presentFragment(new ColgramLocalProfileActivity());\n"
        "                    return;\n"
        "                }\n"
        "                showSelectStatusDialog();\n"
        "            });",
        "DialogsActivity updateStatus local premium star click guard",
        eol_patch_fn,
        marker="if (ColgramLocalProfileHelper.hasAnyLocalStatusOrPremiumOverride(currentAccount, user.id) && !getUserConfig().isPremium()) {\n                    presentFragment(new ColgramLocalProfileActivity());\n                    return;\n                }\n                showSelectStatusDialog();",
    )

    dialog_cell = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java")
    _patch_once(
        dialog_cell,
        "                        } else {\n"
        "                            drawVerified = !forbidVerified && user.verified;\n"
        "                            drawBotVerified = !forbidVerified && !UserObject.isUserSelf(user) && user.bot_verification_icon != 0;\n"
        "                        }",
        "                        } else {\n"
        "                            drawVerified = !forbidVerified && (user.verified || org.telegram.ui.ColgramLocalProfileHelper.isLocalOfficialVerified(currentAccount, user.id));\n"
        "                            boolean colgramSelfCustomBadge = org.telegram.ui.ColgramLocalProfileHelper.getLocalCustomBadgeDocId(currentAccount, user.id) != 0L;\n"
        "                            drawBotVerified = !forbidVerified && ((!UserObject.isUserSelf(user) && user.bot_verification_icon != 0) || colgramSelfCustomBadge);\n"
        "                        }",
        "DialogCell local verified + custom badge overlay",
        eol_patch_fn,
        marker="colgramSelfCustomBadge = org.telegram.ui.ColgramLocalProfileHelper.getLocalCustomBadgeDocId",
    )

    chat_avatar = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAvatarContainer.java")
    _patch_variants(
        chat_avatar,
        [
            "    public void setTitle(CharSequence value, boolean scam, boolean fake, boolean spam, boolean verified, boolean premium, TLRPC.EmojiStatus emojiStatus, boolean animated) {\n"
            "        if (value != null) {",
            "    public void setTitle(CharSequence value, boolean scam, boolean fake, boolean verified, boolean premium, TLRPC.EmojiStatus emojiStatus, boolean animated) {\n"
            "        if (value != null) {",
        ],
        "    public void setTitle(CharSequence value, boolean scam, boolean fake, boolean spam, boolean verified, boolean premium, TLRPC.EmojiStatus emojiStatus, boolean animated) {\n"
        "        if (parentFragment != null && parentFragment.getCurrentUser() != null && UserObject.isUserSelf(parentFragment.getCurrentUser())) {\n"
        "            long selfId = parentFragment.getCurrentUser().id;\n"
        "            if (org.telegram.ui.ColgramLocalProfileHelper.isLocalOfficialVerified(currentAccount, selfId)) {\n"
        "                verified = true;\n"
        "            }\n"
        "            if (org.telegram.ui.ColgramLocalProfileHelper.getLocalPremiumBadge(currentAccount, selfId)) {\n"
        "                premium = true;\n"
        "            }\n"
        "            TLRPC.EmojiStatus localSt = org.telegram.ui.ColgramLocalProfileHelper.getLocalEmojiStatus(currentAccount, selfId);\n"
        "            if (localSt != null) {\n"
        "                emojiStatus = localSt;\n"
        "            }\n"
        "        }\n"
        "        if (value != null) {",
        "ChatAvatarContainer setTitle local cosmetics overlay",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramLocalProfileHelper.isLocalOfficialVerified(currentAccount, selfId)",
    )

    # SelectAnimatedEmojiDialog: allow non-premium custom emoji selection in local studio pickers
    emoji_dlg = _join(repo_path, "TMessagesProj/src/main/java/org/telegram/ui/SelectAnimatedEmojiDialog.java")
    _patch_once(
        emoji_dlg,
        "    public final static int TYPE_AI_STYLE_ICON = 15;\n"
        "    public boolean isBottom() {",
        "    public final static int TYPE_AI_STYLE_ICON = 15;\n"
        "    public boolean colgramAllowNonPremium;\n"
        "    public SelectAnimatedEmojiDialog setColgramAllowNonPremium(boolean allow) {\n"
        "        this.colgramAllowNonPremium = allow;\n"
        "        return this;\n"
        "    }\n"
        "    public boolean isBottom() {",
        "SelectAnimatedEmojiDialog setColgramAllowNonPremium helper",
        eol_patch_fn,
        marker="public SelectAnimatedEmojiDialog setColgramAllowNonPremium(boolean allow)",
    )
    _patch_once(
        emoji_dlg,
        "                @Override\n"
        "                protected boolean allowEmojisForNonPremium() {\n"
        "                    return type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
        "                }",
        "                @Override\n"
        "                protected boolean allowEmojisForNonPremium() {\n"
        "                    return colgramAllowNonPremium || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled());\n"
        "                }",
        "SelectAnimatedEmojiDialog EmojiTabsStrip allowEmojisForNonPremium",
        eol_patch_fn,
        marker="return colgramAllowNonPremium || (type == TYPE_TAGS",
    )
    _patch_once(
        emoji_dlg,
        "                        boolean colgramTagsFree = type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();",
        "                        boolean colgramTagsFree = colgramAllowNonPremium || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled());",
        "SelectAnimatedEmojiDialog EmojiPackButton colgramAllowNonPremium",
        eol_patch_fn,
        marker="boolean colgramTagsFree = colgramAllowNonPremium ||",
    )


def apply(repo_path, patch_file, _patch_file_eol):
    _patch_profile_gifts_view(repo_path, _patch_file_eol)
    _patch_stars_controller(repo_path, _patch_file_eol)
    _patch_profile_gifts_container(repo_path, _patch_file_eol)
    _patch_select_gifts_bottom_sheet(repo_path, _patch_file_eol)
    _patch_gift_sheet_and_stars_intro(repo_path, _patch_file_eol)
    _patch_star_gift_sheet(repo_path, _patch_file_eol)
    _patch_profile_and_shared_media(repo_path, _patch_file_eol)
    _patch_read_time_models(repo_path, _patch_file_eol)
    _patch_dialogs_and_chat_headers(repo_path, _patch_file_eol)

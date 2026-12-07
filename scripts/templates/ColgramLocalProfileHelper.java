package org.telegram.ui;

import android.content.Context;
import android.graphics.Color;
import android.text.TextUtils;
import android.util.Base64;

import org.colgram.core.ColgramLocalProfileStore;
import org.colgram.core.ColgramLocalProfileStore.CosmeticsSpec;
import org.colgram.core.ColgramLocalProfileStore.LocalGiftSpec;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_bots;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.RLottieDrawable;
import org.telegram.ui.Stars.StarGiftSheet;
import org.telegram.ui.Stars.StarsController;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ColgramLocalProfileHelper — Runtime bridge between {@link ColgramLocalProfileStore} and
 * Telegram 12.10.6 profile, gift, and badge rendering pipelines.
 *
 * Strictly read-time overlays: NEVER mutates {@link TLRPC.User} or {@link TLRPC.UserFull} in-place,
 * NEVER flips global {@link UserConfig#isPremium()}, and NEVER sends server RPCs for local items.
 */
public final class ColgramLocalProfileHelper {

    public static final long LOCAL_ID_BASE = -1000001L;
    public static final String LOCAL_SLUG_PREFIX = "colgram_local_";
    public static final String LOCAL_BANNER_TEXT = "Локальный подарок · видите только вы";
    public static final String LOCAL_PREVIEW_TAG = "Локальный предпросмотр · видите только вы";

    private static final ConcurrentHashMap<String, TLRPC.Document> DOC_B64_CACHE = new ConcurrentHashMap<>();
    private static volatile MessagesController.PeerColors fallbackProfilePeerColors;

    private ColgramLocalProfileHelper() {}

    // -------------------------------------------------------------------------
    // O(1) Local Gift Identification
    // -------------------------------------------------------------------------

    public static long toSyntheticId(long localId) {
        long safe = localId > 0L ? localId : 1L;
        return LOCAL_ID_BASE - safe;
    }

    public static String toLocalSlug(long localId) {
        return LOCAL_SLUG_PREFIX + Math.max(1L, localId);
    }

    public static boolean isLocalSlug(String slug) {
        return slug != null && slug.startsWith(LOCAL_SLUG_PREFIX);
    }

    public static boolean isLocalGift(TL_stars.StarGift gift) {
        if (gift == null) return false;
        return gift.id <= LOCAL_ID_BASE || isLocalSlug(gift.slug);
    }

    public static boolean isLocalGift(TL_stars.SavedStarGift saved) {
        if (saved == null) return false;
        if ((saved.flags & 2048) != 0 && saved.saved_id <= LOCAL_ID_BASE) {
            return true;
        }
        return isLocalGift(saved.gift);
    }

    public static long extractLocalIdFromSlug(String slug) {
        if (!isLocalSlug(slug)) return 0L;
        try {
            long id = Long.parseLong(slug.substring(LOCAL_SLUG_PREFIX.length()));
            return id > 0L ? id : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static long extractLocalId(TL_stars.StarGift gift) {
        if (gift == null) return 0L;
        if (gift.id <= LOCAL_ID_BASE) {
            return LOCAL_ID_BASE - gift.id;
        }
        return extractLocalIdFromSlug(gift.slug);
    }

    public static long extractLocalId(TL_stars.SavedStarGift saved) {
        if (saved == null) return 0L;
        if ((saved.flags & 2048) != 0 && saved.saved_id <= LOCAL_ID_BASE) {
            return LOCAL_ID_BASE - saved.saved_id;
        }
        return extractLocalId(saved.gift);
    }

    // -------------------------------------------------------------------------
    // Account & Self Scope Helpers (Read-Time Only)
    // -------------------------------------------------------------------------

    public static boolean isSelf(int account, long userId) {
        if (userId <= 0L) return false;
        try {
            return UserConfig.getInstance(account).getClientUserId() == userId;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isSelfUser(int account, TLRPC.User user) {
        if (user == null) return false;
        return user.self || isSelf(account, user.id);
    }

    /** Resolves owning account index for static UserObject/DialogObject helpers that lack account arg. */
    public static int resolveAccountForUser(TLRPC.User user) {
        if (user == null || user.id <= 0L) return -1;
        int sel = UserConfig.selectedAccount;
        if (sel >= 0 && sel < UserConfig.MAX_ACCOUNT_COUNT && isSelf(sel, user.id)) {
            return sel;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (a == sel) continue;
            if (isSelf(a, user.id)) {
                return a;
            }
        }
        return user.self ? Math.max(0, sel) : -1;
    }

    public static boolean isActiveForSelf(int account, long userId) {
        return account >= 0 && isSelf(account, userId) && ColgramLocalProfileStore.isEnabled(account);
    }

    public static boolean shouldShowProfileMenuShortcut(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return false;
        return ColgramLocalProfileStore.getCosmetics(account).showProfileMenuShortcut;
    }

    // -------------------------------------------------------------------------
    // Read-Time Cosmetics Overlays (Zero TLRPC.User Mutation)
    // -------------------------------------------------------------------------

    public static boolean getLocalPremiumBadge(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return false;
        return ColgramLocalProfileStore.getCosmetics(account).premiumBadge;
    }

    public static String getLocalVerifiedMode(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return ColgramLocalProfileStore.VERIFIED_NONE;
        return ColgramLocalProfileStore.getCosmetics(account).verifiedMode;
    }

    public static boolean isLocalOfficialVerified(int account, long userId) {
        return ColgramLocalProfileStore.VERIFIED_OFFICIAL.equals(getLocalVerifiedMode(account, userId));
    }

    public static long getLocalCustomBadgeDocId(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return 0L;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (!ColgramLocalProfileStore.VERIFIED_CUSTOM.equals(c.verifiedMode)) return 0L;
        return c.customBadgeDocId;
    }

    public static String getLocalCustomBadgeText(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return "";
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (!ColgramLocalProfileStore.VERIFIED_CUSTOM.equals(c.verifiedMode)) return "";
        return c.customBadgeText;
    }

    public static TL_bots.botVerification getLocalBotVerification(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return null;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (!ColgramLocalProfileStore.VERIFIED_CUSTOM.equals(c.verifiedMode)) return null;
        if (TextUtils.isEmpty(c.customBadgeText)) return null;
        TL_bots.botVerification bv = new TL_bots.botVerification();
        bv.bot_id = userId;
        bv.icon = c.customBadgeDocId;
        bv.description = c.customBadgeText;
        return bv;
    }

    public static long getLocalEmojiStatusDocumentId(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return 0L;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (c.emojiStatusCollectibleGiftId > 0L) {
            LocalGiftSpec g = ColgramLocalProfileStore.getGiftById(account, c.emojiStatusCollectibleGiftId);
            if (g != null) {
                TLRPC.Document doc = resolveGiftDocument(account, g);
                if (doc != null && doc.id != 0L) {
                    return doc.id;
                }
                if (g.modelDocId != 0L) {
                    return g.modelDocId;
                }
            }
        }
        return c.emojiStatusDocId;
    }

    public static TLRPC.TL_emojiStatusCollectible getLocalCollectibleEmojiStatus(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return null;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (c.emojiStatusCollectibleGiftId <= 0L) return null;
        LocalGiftSpec g = ColgramLocalProfileStore.getGiftById(account, c.emojiStatusCollectibleGiftId);
        if (g == null) return null;
        long docId = 0L;
        TLRPC.Document doc = resolveGiftDocument(account, g);
        if (doc != null && doc.id != 0L) {
            docId = doc.id;
        } else if (g.modelDocId != 0L) {
            docId = g.modelDocId;
        } else {
            docId = c.emojiStatusDocId;
        }
        if (docId == 0L) return null;
        TLRPC.TL_emojiStatusCollectible st = new TLRPC.TL_emojiStatusCollectible();
        st.collectible_id = toSyntheticId(g.localId);
        st.document_id = docId;
        st.title = TextUtils.isEmpty(g.title) ? "Подарок" : g.title;
        st.slug = toLocalSlug(g.localId);
        st.pattern_document_id = g.patternDocId != 0L ? g.patternDocId : c.profilePatternDocId;
        st.center_color = g.centerRgb & 0x00FFFFFF;
        st.edge_color = g.edgeRgb & 0x00FFFFFF;
        st.pattern_color = g.patternRgb & 0x00FFFFFF;
        st.text_color = g.textRgb & 0x00FFFFFF;
        return st;
    }

    public static TLRPC.EmojiStatus getLocalEmojiStatus(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return null;
        TLRPC.TL_emojiStatusCollectible collectible = getLocalCollectibleEmojiStatus(account, userId);
        if (collectible != null) return collectible;
        long docId = getLocalEmojiStatusDocumentId(account, userId);
        if (docId != 0L) {
            TLRPC.TL_emojiStatus st = new TLRPC.TL_emojiStatus();
            st.document_id = docId;
            return st;
        }
        return null;
    }

    public static boolean hasAnyLocalStatusOrPremiumOverride(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return false;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        return c.premiumBadge || c.emojiStatusDocId != 0L || c.emojiStatusCollectibleGiftId > 0L;
    }

    public static int getLocalProfileColorId(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return ColgramLocalProfileStore.PROFILE_COLOR_UNSET;
        return ColgramLocalProfileStore.getCosmetics(account).profileColorId;
    }

    public static long getLocalProfileEmojiId(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return 0L;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (c.profilePatternDocId != 0L) {
            return c.profilePatternDocId;
        }
        TLRPC.TL_emojiStatusCollectible col = getLocalCollectibleEmojiStatus(account, userId);
        return col != null ? col.pattern_document_id : 0L;
    }

    public static int getLocalAccentColorId(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return ColgramLocalProfileStore.ACCENT_COLOR_UNSET;
        return ColgramLocalProfileStore.getCosmetics(account).accentColorId;
    }

    public static long getLocalAccentEmojiId(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return 0L;
        return ColgramLocalProfileStore.getCosmetics(account).accentPatternDocId;
    }

    public static TLRPC.TL_peerColor buildLocalPeerColor(int colorId, long patternDocId) {
        TLRPC.TL_peerColor pc = new TLRPC.TL_peerColor();
        if (colorId >= 0) {
            pc.flags |= 1;
            pc.color = colorId;
        }
        if (patternDocId != 0L) {
            pc.flags |= 2;
            pc.background_emoji_id = patternDocId;
        }
        return pc;
    }

    public static MessagesController.PeerColor getLocalProfilePeerColor(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return null;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (c.profileColorId == ColgramLocalProfileStore.PROFILE_COLOR_CUSTOM) {
            return buildCustomRgbPeerColor(c.profileCustomCenterRgb, c.profileCustomEdgeRgb, c.profilePatternDocId);
        }
        if (c.profileColorId >= 0) {
            MessagesController.PeerColors colors = MessagesController.getInstance(account).profilePeerColors;
            MessagesController.PeerColor resolved = colors != null ? colors.getColor(c.profileColorId) : null;
            if (resolved == null) {
                resolved = getFallbackProfilePeerColors().getColor(c.profileColorId);
            }
            if (resolved != null) return resolved;
        }
        TLRPC.TL_emojiStatusCollectible col = getLocalCollectibleEmojiStatus(account, userId);
        if (col != null) {
            return MessagesController.PeerColor.fromCollectible(col);
        }
        return null;
    }

    public static MessagesController.PeerColors getFallbackProfilePeerColors() {
        MessagesController.PeerColors local = fallbackProfilePeerColors;
        if (local == null) {
            local = MessagesController.PeerColors.createDefaultFallback(MessagesController.PeerColors.TYPE_PROFILE);
            fallbackProfilePeerColors = local;
        }
        return local;
    }

    public static MessagesController.PeerColor buildCustomRgbPeerColor(int centerRgb, int edgeRgb, long patternDocId) {
        int cRgb = centerRgb & 0x00FFFFFF;
        int eRgb = edgeRgb & 0x00FFFFFF;
        if (cRgb == 0 && eRgb == 0) {
            cRgb = 0x5B7DA6;
            eRgb = 0x344B6E;
        } else if (eRgb == 0) {
            eRgb = darkenRgb(cRgb, 0.65f);
        }
        TLRPC.TL_emojiStatusCollectible synth = new TLRPC.TL_emojiStatusCollectible();
        synth.center_color = cRgb;
        synth.edge_color = eRgb;
        synth.pattern_color = darkenRgb(eRgb, 0.55f);
        synth.text_color = lightenRgb(cRgb, 0.72f);
        synth.pattern_document_id = patternDocId;
        return MessagesController.PeerColor.fromCollectible(synth);
    }

    public static TL_stars.Tl_starsRating getLocalStarRating(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return null;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(account);
        if (!c.starRatingEnabled) return null;
        TL_stars.Tl_starsRating rating = new TL_stars.Tl_starsRating();
        rating.flags = TLObject.FLAG_0;
        rating.level = c.starRatingLevel;
        rating.stars = c.starRatingStars;
        long span = Math.max(100L, Math.abs(c.starRatingStars) / 3L);
        rating.current_level_stars = Math.max(0L, c.starRatingStars - span / 2L);
        rating.next_level_stars = c.starRatingStars + span;
        return rating;
    }

    public static String getLocalBioOverride(int account, long userId) {
        if (!isActiveForSelf(account, userId)) return null;
        String bio = ColgramLocalProfileStore.getCosmetics(account).bioOverride;
        return TextUtils.isEmpty(bio) ? null : bio;
    }

    // Static convenience bridges for UserObject / DialogObject (auto-resolves owning account)

    public static Long getEmojiStatusDocumentIdOverlay(TLRPC.User user) {
        int acc = resolveAccountForUser(user);
        if (acc < 0) return null;
        long docId = getLocalEmojiStatusDocumentId(acc, user.id);
        return docId != 0L ? Long.valueOf(docId) : null;
    }

    public static int getAccentColorIdOverlay(TLRPC.User user) {
        int acc = resolveAccountForUser(user);
        if (acc < 0) return ColgramLocalProfileStore.ACCENT_COLOR_UNSET;
        return getLocalAccentColorId(acc, user.id);
    }

    public static long getAccentEmojiIdOverlay(TLRPC.User user) {
        int acc = resolveAccountForUser(user);
        if (acc < 0) return 0L;
        return getLocalAccentEmojiId(acc, user.id);
    }

    public static int getProfileColorIdOverlay(TLRPC.User user) {
        int acc = resolveAccountForUser(user);
        if (acc < 0) return ColgramLocalProfileStore.PROFILE_COLOR_UNSET;
        int id = getLocalProfileColorId(acc, user.id);
        return id >= 0 ? id : ColgramLocalProfileStore.PROFILE_COLOR_UNSET;
    }

    public static long getProfileEmojiIdOverlay(TLRPC.User user) {
        int acc = resolveAccountForUser(user);
        if (acc < 0) return 0L;
        return getLocalProfileEmojiId(acc, user.id);
    }

    public static long getCustomBadgeIconOverlay(TLObject obj) {
        if (!(obj instanceof TLRPC.User)) return 0L;
        TLRPC.User user = (TLRPC.User) obj;
        int acc = resolveAccountForUser(user);
        if (acc < 0) return 0L;
        return getLocalCustomBadgeDocId(acc, user.id);
    }

    public static boolean isCollectibleStatusOverlay(int account, long dialogId) {
        if (dialogId <= 0L) return false;
        return getLocalCollectibleEmojiStatus(account, dialogId) != null;
    }

    // -------------------------------------------------------------------------
    // 3-Tier Sticker Resolution & Offline RLottieDrawable Fallback
    // -------------------------------------------------------------------------

    public static String serializeDocumentB64(TLRPC.Document doc) {
        if (doc == null) return "";
        SerializedData sd = null;
        try {
            sd = new SerializedData();
            doc.serializeToStream(sd);
            byte[] bytes = sd.toByteArray();
            if (bytes == null || bytes.length == 0) return "";
            String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
            DOC_B64_CACHE.put(cacheKey(b64), doc);
            return b64;
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (sd != null) {
                try { sd.cleanup(); } catch (Throwable ignored) {}
            }
        }
    }

    public static TLRPC.Document deserializeDocumentB64(String b64) {
        if (TextUtils.isEmpty(b64)) return null;
        String key = cacheKey(b64);
        TLRPC.Document cached = DOC_B64_CACHE.get(key);
        if (cached != null) return cached;
        SerializedData sd = null;
        try {
            byte[] bytes = Base64.decode(b64, Base64.NO_WRAP);
            if (bytes == null || bytes.length < 4) return null;
            sd = new SerializedData(bytes);
            int ctor = sd.readInt32(false);
            TLRPC.Document doc = TLRPC.Document.TLdeserialize(sd, ctor, false);
            if (doc != null) {
                if (DOC_B64_CACHE.size() > 128) {
                    DOC_B64_CACHE.clear();
                }
                DOC_B64_CACHE.put(key, doc);
            }
            return doc;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (sd != null) {
                try { sd.cleanup(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String cacheKey(String b64) {
        return b64.length() + ":" + b64.hashCode();
    }

    public static TLRPC.Document resolveGiftDocument(int account, LocalGiftSpec spec) {
        if (spec == null) return null;
        // Tier 1a: persisted serialized TLRPC.Document (survives offline restart)
        if (!TextUtils.isEmpty(spec.modelDocB64)) {
            TLRPC.Document doc = deserializeDocumentB64(spec.modelDocB64);
            if (doc != null) return doc;
        }
        // Tier 1b: live/cached Telegram Star Gifts catalog
        if (spec.catalogGiftId != 0L) {
            try {
                StarsController sc = StarsController.getInstance(account);
                if (sc != null) {
                    if (sc.gifts.isEmpty() && sc.sortedGifts.isEmpty() && !sc.giftsLoading) {
                        sc.loadStarGifts();
                    }
                    TLRPC.Document found = findCatalogDocument(sc.gifts, spec.catalogGiftId);
                    if (found == null) {
                        found = findCatalogDocument(sc.sortedGifts, spec.catalogGiftId);
                    }
                    if (found != null) return found;
                }
            } catch (Throwable ignored) {}
        }
        // Tier 2: custom emoji / animated sticker document
        if (spec.modelDocId > 0L) {
            try {
                TLRPC.Document doc = AnimatedEmojiDrawable.findDocument(account, spec.modelDocId);
                if (doc != null) return doc;
                AnimatedEmojiDrawable.getDocumentFetcher(account).fetchDocument(spec.modelDocId, fetched -> {
                    if (fetched != null) {
                        notifyProfileUpdated(account);
                    }
                });
            } catch (Throwable ignored) {}
        }
        // Tier 3: null triggers offline R.raw.* RLottieDrawable fallback
        return null;
    }

    public static TLRPC.Document resolvePatternDocument(int account, LocalGiftSpec spec) {
        if (spec == null) return null;
        if (!TextUtils.isEmpty(spec.patternDocB64)) {
            TLRPC.Document doc = deserializeDocumentB64(spec.patternDocB64);
            if (doc != null) return doc;
        }
        if (spec.patternDocId > 0L) {
            try {
                TLRPC.Document doc = AnimatedEmojiDrawable.findDocument(account, spec.patternDocId);
                if (doc != null) return doc;
                AnimatedEmojiDrawable.getDocumentFetcher(account).fetchDocument(spec.patternDocId, fetched -> {
                    if (fetched != null) {
                        notifyProfileUpdated(account);
                    }
                });
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static TLRPC.Document findCatalogDocument(ArrayList<TL_stars.StarGift> list, long giftId) {
        if (list == null) return null;
        for (int i = 0, n = list.size(); i < n; i++) {
            TL_stars.StarGift g = list.get(i);
            if (g != null && (g.id == giftId || g.gift_id == giftId)) {
                TLRPC.Document d = g.getDocument();
                if (d != null) return d;
            }
        }
        return null;
    }

    public static int resolveFallbackRawRes(String key) {
        if (key == null) return R.raw.gift;
        switch (key) {
            case "premium_gift":      return R.raw.premium_gift;
            case "gift_upgrade":      return R.raw.gift_upgrade;
            case "cake":              return R.raw.cake;
            case "star_premium_2":    return R.raw.star_premium_2;
            case "emoji_stars":       return R.raw.emoji_stars;
            case "fire_on":           return R.raw.fire_on;
            case "stars_topup":       return R.raw.stars_topup;
            case "stars_send":        return R.raw.stars_send;
            case "email_setup_heart": return R.raw.email_setup_heart;
            case "msg_emoji_cat":     return R.raw.msg_emoji_cat;
            case "star_fill":         return R.raw.star_fill;
            case "gift":
            default:                  return R.raw.gift;
        }
    }

    public static String resolveFallbackKeyForGift(int account, TL_stars.StarGift gift) {
        long localId = extractLocalId(gift);
        if (localId > 0L) {
            LocalGiftSpec spec = ColgramLocalProfileStore.getGiftById(account, localId);
            if (spec != null && !TextUtils.isEmpty(spec.fallbackRawKey)) {
                return spec.fallbackRawKey;
            }
        }
        return "gift";
    }

    public static RLottieDrawable createOfflineGiftDrawable(String fallbackRawKey, int sizePx) {
        int rawRes = resolveFallbackRawRes(fallbackRawKey);
        int sz = Math.max(AndroidUtilities.dp(20), sizePx);
        RLottieDrawable drawable = new RLottieDrawable(rawRes, sz, sz);
        drawable.setAllowDecodeSingleFrame(true);
        if (ColgramMenuChrome.canRunRichMotion(org.telegram.messenger.ApplicationLoader.applicationContext)) {
            drawable.setAutoRepeat(1);
            drawable.start();
        } else {
            drawable.setAutoRepeat(0);
            drawable.stop();
        }
        return drawable;
    }

    public static RLottieDrawable createOfflineGiftDrawable(int account, TL_stars.StarGift gift, int sizePx) {
        return createOfflineGiftDrawable(resolveFallbackKeyForGift(account, gift), sizePx);
    }

    public static RLottieDrawable createOfflineGiftDrawableBySlug(int account, String slug, int sizePx) {
        long localId = extractLocalIdFromSlug(slug);
        String key = "gift";
        if (localId > 0L) {
            LocalGiftSpec spec = ColgramLocalProfileStore.getGiftById(account, localId);
            if (spec != null && !TextUtils.isEmpty(spec.fallbackRawKey)) {
                key = spec.fallbackRawKey;
            }
        }
        return createOfflineGiftDrawable(key, sizePx);
    }

    public static boolean applyOfflineFallbackToImageReceiver(int account,
                                                              org.telegram.messenger.ImageReceiver receiver,
                                                              TL_stars.StarGift gift,
                                                              int sizeDp) {
        if (receiver == null || gift == null || gift.getDocument() != null || !isLocalGift(gift)) {
            return false;
        }
        int px = AndroidUtilities.dp(Math.max(24, sizeDp));
        RLottieDrawable drawable = createOfflineGiftDrawable(account, gift, px);
        receiver.setImageBitmap(drawable);
        return true;
    }

    public static boolean applyOfflineFallbackToBackupImageView(int account,
                                                                BackupImageView imageView,
                                                                TL_stars.StarGift gift,
                                                                int sizeDp) {
        if (imageView == null || gift == null || gift.getDocument() != null || !isLocalGift(gift)) {
            return false;
        }
        int px = AndroidUtilities.dp(Math.max(24, sizeDp));
        RLottieDrawable drawable = createOfflineGiftDrawable(account, gift, px);
        imageView.setImageDrawable(drawable);
        return true;
    }

    // -------------------------------------------------------------------------
    // Synthetic TL_stars Builders (ProfileGiftsView / GiftCell / StarGiftSheet Safe)
    // -------------------------------------------------------------------------

    public static TL_stars.StarGiftAttributeRarity buildRarity(LocalGiftSpec spec) {
        String kind = spec != null ? spec.rarityKind : ColgramLocalProfileStore.RARITY_PERMILLE;
        if (ColgramLocalProfileStore.RARITY_UNCOMMON.equals(kind)) {
            return new TL_stars.TL_starGiftAttributeRarityUncommon();
        }
        if (ColgramLocalProfileStore.RARITY_RARE.equals(kind)) {
            return new TL_stars.TL_starGiftAttributeRarityRare();
        }
        if (ColgramLocalProfileStore.RARITY_EPIC.equals(kind)) {
            return new TL_stars.TL_starGiftAttributeRarityEpic();
        }
        if (ColgramLocalProfileStore.RARITY_LEGENDARY.equals(kind)) {
            return new TL_stars.TL_starGiftAttributeRarityLegendary();
        }
        TL_stars.TL_starGiftAttributeRarity r = new TL_stars.TL_starGiftAttributeRarity();
        r.permille = spec != null ? Math.max(1, Math.min(1000, spec.rarityPermille)) : 15;
        return r;
    }

    public static TL_stars.SavedStarGift buildSavedStarGift(int account, LocalGiftSpec spec) {
        if (spec == null) return null;
        long localId = Math.max(1L, spec.localId);
        long synthId = toSyntheticId(localId);
        long selfId = 0L;
        try {
            selfId = UserConfig.getInstance(account).getClientUserId();
        } catch (Throwable ignored) {}

        TL_stars.TL_savedStarGift saved = new TL_stars.TL_savedStarGift();
        saved.saved_id = synthId;
        saved.msg_id = 0;
        saved.flags = 2048; // FLAG_11 (saved_id) only; explicitly zero FLAG 8 (msg_id)
        saved.drop_original_details_stars = -1L; // CRITICAL: prevents StarGiftSheet:4311 delete button RPC trap
        saved.date = spec.dateSec > 0 ? spec.dateSec : (int) (System.currentTimeMillis() / 1000L);
        saved.pinned_to_top = spec.pinnedToTop;
        if (saved.pinned_to_top) {
            saved.flags |= TLObject.FLAG_12;
        }
        saved.unsaved = false;
        saved.refunded = false;
        saved.can_upgrade = false;
        saved.convert_stars = 0L;
        saved.upgrade_stars = 0L;
        saved.gift_num = spec.num;

        // Always mark name_hidden=true on TL level so GiftCell:1891 shows pin badge and never looks up fake userId
        saved.name_hidden = true;
        saved.flags |= 1;

        if (!TextUtils.isEmpty(spec.message)) {
            saved.message = new TLRPC.TL_textWithEntities();
            saved.message.text = spec.message;
            saved.flags |= 4;
        }

        TLRPC.Document modelDoc = resolveGiftDocument(account, spec);
        if (spec.isUnique) {
            TL_stars.TL_starGiftUnique unique = new TL_stars.TL_starGiftUnique();
            unique.id = synthId;
            unique.gift_id = spec.catalogGiftId != 0L ? spec.catalogGiftId : synthId;
            unique.title = TextUtils.isEmpty(spec.title) ? "Подарок" : spec.title;
            unique.slug = toLocalSlug(localId);
            unique.num = Math.max(1, spec.num);
            unique.availability_issued = Math.max(1, spec.availabilityIssued);
            unique.availability_total = Math.max(unique.availability_issued, spec.availabilityTotal);
            unique.limited = spec.limited;
            if (selfId > 0L) {
                TLRPC.TL_peerUser ownerPeer = new TLRPC.TL_peerUser();
                ownerPeer.user_id = selfId;
                unique.owner_id = ownerPeer;
                unique.flags |= 1;
            }
            if (!spec.senderAnonymous && !TextUtils.isEmpty(spec.senderName)) {
                unique.owner_name = spec.senderName;
            }

            // ALWAYS include starGiftAttributeModel
            TL_stars.starGiftAttributeModel modelAttr = new TL_stars.starGiftAttributeModel();
            modelAttr.name = TextUtils.isEmpty(spec.modelName) ? unique.title : spec.modelName;
            modelAttr.document = modelDoc;
            modelAttr.rarity = buildRarity(spec);
            unique.attributes.add(modelAttr);

            // ALWAYS include starGiftAttributeBackdrop (ProfileGiftsView:178 NPEs without it!)
            TL_stars.starGiftAttributeBackdrop backdropAttr = new TL_stars.starGiftAttributeBackdrop();
            backdropAttr.backdrop_id = spec.backdropId;
            backdropAttr.name = TextUtils.isEmpty(spec.backdropName) ? "Midnight Blue" : spec.backdropName;
            backdropAttr.center_color = spec.centerRgb & 0x00FFFFFF;
            backdropAttr.edge_color = spec.edgeRgb & 0x00FFFFFF;
            backdropAttr.pattern_color = spec.patternRgb & 0x00FFFFFF;
            backdropAttr.text_color = spec.textRgb & 0x00FFFFFF;
            backdropAttr.rarity = buildRarity(spec);
            unique.attributes.add(backdropAttr);

            // Optional starGiftAttributePattern
            TLRPC.Document patternDoc = resolvePatternDocument(account, spec);
            if (patternDoc != null) {
                TL_stars.starGiftAttributePattern patternAttr = new TL_stars.starGiftAttributePattern();
                patternAttr.name = TextUtils.isEmpty(spec.patternName) ? "Узор" : spec.patternName;
                patternAttr.document = patternDoc;
                patternAttr.rarity = buildRarity(spec);
                unique.attributes.add(patternAttr);
            }

            // Optional starGiftAttributeOriginalDetails (without sender_id flag so StarGiftSheet never opens fake user)
            if (!TextUtils.isEmpty(spec.message) && selfId > 0L) {
                TL_stars.starGiftAttributeOriginalDetails orig = new TL_stars.starGiftAttributeOriginalDetails();
                TLRPC.TL_peerUser recipientPeer = new TLRPC.TL_peerUser();
                recipientPeer.user_id = selfId;
                orig.recipient_id = recipientPeer;
                orig.date = saved.date;
                orig.message = saved.message;
                orig.flags = 2;
                unique.attributes.add(orig);
            }

            saved.gift = unique;
        } else {
            TL_stars.TL_starGift regular = new TL_stars.TL_starGift();
            regular.id = synthId;
            regular.gift_id = spec.catalogGiftId != 0L ? spec.catalogGiftId : synthId;
            regular.title = TextUtils.isEmpty(spec.title) ? "Подарок" : spec.title;
            regular.slug = toLocalSlug(localId);
            regular.sticker = modelDoc;
            regular.limited = spec.limited;
            regular.availability_total = Math.max(1, spec.availabilityTotal);
            regular.availability_remains = Math.max(0, regular.availability_total - Math.max(1, spec.availabilityIssued));
            regular.stars = 50L;
            regular.convert_stars = 0L;
            saved.gift = regular;
        }

        return saved;
    }

    public static String getLocalGiftSenderLabel(int account, TL_stars.SavedStarGift saved) {
        long localId = extractLocalId(saved);
        if (localId <= 0L) return null;
        LocalGiftSpec spec = ColgramLocalProfileStore.getGiftById(account, localId);
        if (spec == null) return "Анонимно";
        if (spec.senderAnonymous || TextUtils.isEmpty(spec.senderName)) {
            return "Анонимно";
        }
        return spec.senderName;
    }

    // -------------------------------------------------------------------------
    // StarsController.GiftsList Integration & Instant Refresh
    // -------------------------------------------------------------------------

    public static boolean hasLocalGifts(int account, long dialogId) {
        return isActiveForSelf(account, dialogId) && ColgramLocalProfileStore.getGiftCount(account) > 0;
    }

    public static int getLocalGiftsCount(int account, long dialogId) {
        if (!isActiveForSelf(account, dialogId)) return 0;
        return ColgramLocalProfileStore.getGiftCount(account);
    }

    /**
     * Merges local gifts into {@code gifts} (stripping any previously merged local items first).
     * Returns the number of local gifts currently present in {@code gifts}.
     */
    public static int mergeIntoGiftsList(int account,
                                         long dialogId,
                                         ArrayList<TL_stars.SavedStarGift> gifts,
                                         boolean includeUnsaved,
                                         boolean includeSaved,
                                         boolean includeUnlimited,
                                         boolean includeLimited,
                                         boolean includeUnique,
                                         boolean sortByValue) {
        if (gifts == null) return 0;
        for (int i = gifts.size() - 1; i >= 0; i--) {
            if (isLocalGift(gifts.get(i))) {
                gifts.remove(i);
            }
        }
        if (!hasLocalGifts(account, dialogId) || !includeSaved) {
            return 0;
        }

        List<LocalGiftSpec> specs = ColgramLocalProfileStore.getGifts(account);
        if (specs.isEmpty()) return 0;

        ArrayList<TL_stars.SavedStarGift> pinnedLocal = new ArrayList<>();
        ArrayList<TL_stars.SavedStarGift> regularLocal = new ArrayList<>();
        for (int i = 0; i < specs.size(); i++) {
            LocalGiftSpec spec = specs.get(i);
            if (spec == null) continue;
            if (spec.isUnique) {
                if (!includeUnique) continue;
            } else if (spec.limited) {
                if (!includeLimited) continue;
            } else {
                if (!includeUnlimited) continue;
            }
            TL_stars.SavedStarGift built = buildSavedStarGift(account, spec);
            if (built == null) continue;
            if (built.pinned_to_top) {
                pinnedLocal.add(built);
            } else {
                regularLocal.add(built);
            }
        }

        if (!pinnedLocal.isEmpty()) {
            gifts.addAll(0, pinnedLocal);
        }
        if (!regularLocal.isEmpty()) {
            int insertIdx = 0;
            while (insertIdx < gifts.size() && gifts.get(insertIdx) != null && gifts.get(insertIdx).pinned_to_top) {
                insertIdx++;
            }
            gifts.addAll(insertIdx, regularLocal);
        }
        return pinnedLocal.size() + regularLocal.size();
    }

    /** Persists pin state & relative order of local gifts back to store (called from StarsController.GiftsList). */
    public static void syncLocalPinnedOrderFromList(int account, long dialogId, ArrayList<TL_stars.SavedStarGift> gifts) {
        if (!isSelf(account, dialogId) || gifts == null) return;
        List<Long> orderedLocalIds = new ArrayList<>();
        for (int i = 0; i < gifts.size(); i++) {
            TL_stars.SavedStarGift g = gifts.get(i);
            if (isLocalGift(g)) {
                long localId = extractLocalId(g);
                if (localId > 0L) {
                    orderedLocalIds.add(localId);
                    ColgramLocalProfileStore.setPinned(account, localId, g.pinned_to_top);
                }
            }
        }
        if (orderedLocalIds.size() >= 2) {
            ColgramLocalProfileStore.reorderGifts(account, orderedLocalIds);
        }
    }

    public static void notifyProfileUpdated(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                long selfId = UserConfig.getInstance(account).getClientUserId();
                if (selfId > 0L) {
                    StarsController sc = StarsController.getInstance(account);
                    if (sc != null) {
                        StarsController.GiftsList list = sc.getProfileGiftsList(selfId, false);
                        if (list != null) {
                            int localCount = mergeIntoGiftsList(
                                    account, selfId, list.gifts,
                                    list.isInclude_hidden(), list.isInclude_displayed(),
                                    list.isInclude_unlimited(), list.isInclude_limited(),
                                    list.isInclude_unique(), !list.sort_by_date
                            );
                            int serverCount = 0;
                            for (int i = 0; i < list.gifts.size(); i++) {
                                if (!isLocalGift(list.gifts.get(i))) serverCount++;
                            }
                            list.totalCount = Math.max(list.gifts.size(), serverCount + localCount);
                            list.notifyUpdate();
                        } else {
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.starUserGiftsLoaded, selfId, null);
                        }
                    }
                    TLRPC.UserFull full = MessagesController.getInstance(account).getUserFull(selfId);
                    if (full != null) {
                        NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.userInfoDidLoad, selfId, full, 0);
                    }
                }
                int mask = MessagesController.UPDATE_MASK_NAME
                        | MessagesController.UPDATE_MASK_STATUS
                        | MessagesController.UPDATE_MASK_EMOJI_STATUS
                        | MessagesController.UPDATE_MASK_USER_PRINT;
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, mask);
            } catch (Throwable ignored) {}
        });
    }

    // -------------------------------------------------------------------------
    // Local Gift Sheet & Studio Launchers (Zero Browser.openUrl / Zero Server RPC)
    // -------------------------------------------------------------------------

    public static void openLocalGiftSheet(BaseFragment fragment, int account, TL_stars.SavedStarGift savedGift) {
        if (savedGift == null) return;
        Context ctx = fragment != null ? fragment.getContext() : LaunchActivity.instance;
        Theme.ResourcesProvider rp = fragment != null ? fragment.getResourceProvider() : null;
        if (ctx == null) return;
        long selfId = UserConfig.getInstance(account).getClientUserId();
        StarsController.GiftsList list = StarsController.getInstance(account).getProfileGiftsList(selfId, false);
        new StarGiftSheet(ctx, account, selfId, rp)
                .set(savedGift, list)
                .show();
    }

    public static boolean openLocalGiftSheetBySlug(Context ctx, int account, long dialogId, String slug, Theme.ResourcesProvider rp) {
        if (!isLocalSlug(slug)) return false;
        long localId = extractLocalIdFromSlug(slug);
        if (localId <= 0L) return true;
        LocalGiftSpec spec = ColgramLocalProfileStore.getGiftById(account, localId);
        if (spec == null) return true;
        TL_stars.SavedStarGift built = buildSavedStarGift(account, spec);
        if (built == null) return true;
        Context safeCtx = ctx != null ? ctx : LaunchActivity.instance;
        if (safeCtx == null) return true;
        long targetDid = dialogId > 0L ? dialogId : UserConfig.getInstance(account).getClientUserId();
        StarsController.GiftsList list = StarsController.getInstance(account).getProfileGiftsList(targetDid, false);
        new StarGiftSheet(safeCtx, account, targetDid, rp)
                .set(built, list)
                .show();
        return true;
    }

    public static void openLocalProfileStudio(BaseFragment fragment) {
        openLocalProfileStudio(fragment, 0L);
    }

    public static void openLocalProfileStudio(BaseFragment fragment, long editGiftLocalId) {
        BaseFragment host = fragment != null ? fragment : LaunchActivity.getSafeLastFragment();
        if (host == null) return;
        ColgramLocalProfileActivity act = new ColgramLocalProfileActivity();
        if (editGiftLocalId > 0L) {
            act.setPendingEditGiftId(editGiftLocalId);
        }
        host.presentFragment(act);
    }

    private static int darkenRgb(int rgb, float factor) {
        int r = Math.max(0, Math.min(255, Math.round(((rgb >> 16) & 0xFF) * factor)));
        int g = Math.max(0, Math.min(255, Math.round(((rgb >> 8) & 0xFF) * factor)));
        int b = Math.max(0, Math.min(255, Math.round((rgb & 0xFF) * factor)));
        return (r << 16) | (g << 8) | b;
    }

    private static int lightenRgb(int rgb, float mixWhite) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        r = Math.min(255, Math.round(r + (255 - r) * mixWhite));
        g = Math.min(255, Math.round(g + (255 - g) * mixWhite));
        b = Math.min(255, Math.round(b + (255 - b) * mixWhite));
        return (r << 16) | (g << 8) | b;
    }

    public static int argbFromRgb(int rgb) {
        return Color.rgb((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
    }
}

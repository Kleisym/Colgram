package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.colgram.core.ColgramAntiReactionsStore;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.Switch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * ColgramAntiReactionsHelper — Runtime bridge between {@link ColgramAntiReactionsStore} and
 * Telegram's message cells, dialog list, folder tabs, notifications, and settings sheet.
 *
 * Designed for zero frame-time overhead on {@code ChatMessageCell} measure/layout/draw:
 * - Global ON or zero muted folders resolves in O(1) via volatile RAM state.
 * - Per-folder membership uses a per-account, revision-keyed, short-TTL {@link ConcurrentHashMap}
 *   so hot rendering loops never iterate {@link MessagesController#dialogFilters} per frame.
 *
 * Strictly zero Koliti imports so this template compiles in both {@code --koliti} and
 * {@code --no-koliti} build flavors.
 */
public final class ColgramAntiReactionsHelper {

    private static final long FOLDER_CACHE_TTL_MS = 1500L;
    private static final int MAX_CACHED_DIALOGS_PER_ACCOUNT = 1024;

    private static final AtomicReferenceArray<AccountFolderCache> FOLDER_CACHES =
            new AtomicReferenceArray<>(UserConfig.MAX_ACCOUNT_COUNT);

    private static final class AccountFolderCache {
        final long accountKey;
        final long storeRevision;
        final int filtersSize;
        final long builtAtMs;
        final boolean archiveMuted;
        final List<MessagesController.DialogFilter> mutedFilters;
        final ConcurrentHashMap<Long, Boolean> dialogMutedMap = new ConcurrentHashMap<>();

        AccountFolderCache(
                long accountKey,
                long storeRevision,
                int filtersSize,
                long builtAtMs,
                boolean archiveMuted,
                List<MessagesController.DialogFilter> mutedFilters) {
            this.accountKey = accountKey;
            this.storeRevision = storeRevision;
            this.filtersSize = filtersSize;
            this.builtAtMs = builtAtMs;
            this.archiveMuted = archiveMuted;
            this.mutedFilters = mutedFilters;
        }
    }

    private ColgramAntiReactionsHelper() {
    }

    private static void ensureInit(Context context) {
        Context ctx = context != null ? context : ApplicationLoader.applicationContext;
        if (ctx != null) {
            ColgramAntiReactionsStore.init(ctx);
        }
    }

    public static long resolveAccountKey(int account) {
        int safeAccount = (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT)
                ? account
                : Math.max(0, UserConfig.selectedAccount);
        long clientUserId = 0L;
        try {
            UserConfig uc = UserConfig.getInstance(safeAccount);
            if (uc != null) {
                clientUserId = uc.getClientUserId();
            }
        } catch (Throwable ignored) {
        }
        return ColgramAntiReactionsStore.resolveAccountKey(clientUserId, safeAccount);
    }

    public static void invalidateCache(int account) {
        if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
            FOLDER_CACHES.set(account, null);
        }
    }

    public static void invalidateAllCaches() {
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            FOLDER_CACHES.set(i, null);
        }
    }

    /**
     * Fast O(1) hot-path check determining whether reactions, reaction badges, and reaction
     * notifications should be hidden for {@code dialogId} on {@code account}.
     */
    public static boolean shouldHideReactions(int account, long dialogId) {
        ensureInit(null);
        if (ColgramAntiReactionsStore.isGlobalEnabled()) {
            return true;
        }
        if (dialogId == 0L || account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return false;
        }
        long accountKey = resolveAccountKey(account);
        if (ColgramAntiReactionsStore.isChatEnabled(accountKey, dialogId)) {
            return true;
        }
        if (ColgramAntiReactionsStore.getMutedFolderCount(accountKey) == 0) {
            return false;
        }
        boolean folderMuted = isDialogInMutedFolderCached(account, accountKey, dialogId);
        return ColgramAntiReactionsStore.shouldHideReactions(false, false, folderMuted);
    }

    public static boolean isChatMuted(int account, long dialogId) {
        ensureInit(null);
        if (dialogId == 0L) return false;
        return ColgramAntiReactionsStore.isChatEnabled(resolveAccountKey(account), dialogId);
    }

    public static boolean isFolderMuted(int account, int filterId) {
        ensureInit(null);
        if (filterId <= 0) return false;
        return ColgramAntiReactionsStore.isFolderEnabled(resolveAccountKey(account), filterId);
    }

    private static boolean isDialogInMutedFolderCached(int account, long accountKey, long dialogId) {
        try {
            MessagesController mc = MessagesController.getInstance(account);
            if (mc == null) {
                return false;
            }
            ArrayList<MessagesController.DialogFilter> filters = mc.dialogFilters;
            int filtersSize = filters == null ? 0 : filters.size();
            long storeRev = ColgramAntiReactionsStore.getRevision();
            long now = SystemClock.uptimeMillis();

            AccountFolderCache cache = FOLDER_CACHES.get(account);
            if (cache == null
                    || cache.accountKey != accountKey
                    || cache.storeRevision != storeRev
                    || cache.filtersSize != filtersSize
                    || (now - cache.builtAtMs) >= FOLDER_CACHE_TTL_MS) {
                Set<Integer> mutedIds = ColgramAntiReactionsStore.getMutedFolderIds(accountKey);
                boolean archiveMuted = mutedIds.contains(ColgramAntiReactionsStore.FILTER_ID_ARCHIVE);
                List<MessagesController.DialogFilter> matchedFilters = Collections.emptyList();
                if (filters != null && !filters.isEmpty()) {
                    ArrayList<MessagesController.DialogFilter> tmp = null;
                    int sizeSnapshot = filters.size();
                    for (int i = 0; i < sizeSnapshot; i++) {
                        MessagesController.DialogFilter f;
                        try {
                            f = filters.get(i);
                        } catch (IndexOutOfBoundsException ignored) {
                            break;
                        }
                        if (f != null && !f.isDefault() && mutedIds.contains(f.id)) {
                            if (tmp == null) tmp = new ArrayList<>(4);
                            tmp.add(f);
                        }
                    }
                    if (tmp != null) {
                        matchedFilters = tmp;
                    }
                }
                cache = new AccountFolderCache(accountKey, storeRev, filtersSize, now, archiveMuted, matchedFilters);
                FOLDER_CACHES.set(account, cache);
            }

            if (!cache.archiveMuted && cache.mutedFilters.isEmpty()) {
                return false;
            }

            Boolean cached = cache.dialogMutedMap.get(dialogId);
            if (cached != null) {
                return cached.booleanValue();
            }

            boolean result = false;
            if (cache.archiveMuted) {
                TLRPC.Dialog d = mc.dialogs_dict.get(dialogId);
                if (d != null && d.folder_id == 1) {
                    result = true;
                }
            }
            if (!result && !cache.mutedFilters.isEmpty()) {
                AccountInstance ai = AccountInstance.getInstance(account);
                if (ai != null) {
                    for (int i = 0, n = cache.mutedFilters.size(); i < n; i++) {
                        MessagesController.DialogFilter f = cache.mutedFilters.get(i);
                        if (f != null && f.includesDialog(ai, dialogId)) {
                            result = true;
                            break;
                        }
                    }
                }
            }

            if (cache.dialogMutedMap.size() < MAX_CACHED_DIALOGS_PER_ACCOUNT) {
                cache.dialogMutedMap.put(dialogId, result);
            }
            return result;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Toggle & Refresh Helpers
    // -------------------------------------------------------------------------

    public static boolean toggleForChat(Context context, int account, long dialogId) {
        ensureInit(context);
        if (dialogId == 0L) return false;
        long accountKey = resolveAccountKey(account);
        boolean nowMuted = ColgramAntiReactionsStore.toggleChat(accountKey, dialogId);
        invalidateCache(account);
        notifyUiRefresh(account);
        return nowMuted;
    }

    public static boolean toggleForFolder(Context context, int account, int filterId) {
        ensureInit(context);
        if (filterId <= 0) return false;
        long accountKey = resolveAccountKey(account);
        boolean nowMuted = ColgramAntiReactionsStore.toggleFolder(accountKey, filterId);
        invalidateCache(account);
        notifyUiRefresh(account);
        return nowMuted;
    }

    public static void setGlobalEnabled(Context context, int account, boolean enabled) {
        ensureInit(context);
        ColgramAntiReactionsStore.setGlobalEnabled(enabled);
        invalidateAllCaches();
        notifyUiRefresh(account);
    }

    public static void clearMutedChats(Context context, int account) {
        ensureInit(context);
        ColgramAntiReactionsStore.clearMutedChats(resolveAccountKey(account));
        invalidateCache(account);
        notifyUiRefresh(account);
    }

    public static void notifyUiRefresh(int account) {
        Runnable task = () -> {
            try {
                if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.updateInterfaces,
                            MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);
                } else {
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        if (UserConfig.getInstance(a).isClientActivated()) {
                            NotificationCenter.getInstance(a).postNotificationName(
                                    NotificationCenter.updateInterfaces,
                                    MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        };
        try {
            AndroidUtilities.runOnUIThread(task);
        } catch (Throwable ignored) {
            task.run();
        }
    }

    // -------------------------------------------------------------------------
    // Labels & Summaries
    // -------------------------------------------------------------------------

    public static String getChatMenuTitle(int account, long dialogId) {
        return isChatMuted(account, dialogId) ? "Показать реакции" : "Скрыть реакции";
    }

    public static String getFolderMenuTitle(int account, int filterId) {
        return isFolderMuted(account, filterId) ? "Показать реакции в папке" : "Анти-реакции в папке";
    }

    public static String getSettingsSummary(int account) {
        ensureInit(null);
        return ColgramAntiReactionsStore.formatSummary(resolveAccountKey(account));
    }

    public static String buildChatToggleNotice(int account, long dialogId, boolean nowChatMuted) {
        if (nowChatMuted) {
            return "Реакции скрыты в этом чате";
        }
        if (shouldHideReactions(account, dialogId)) {
            return "Анти-реакции чата выкл (реакции всё ещё скрыты глобально или в папке)";
        }
        return "Реакции снова отображаются в этом чате";
    }

    // -------------------------------------------------------------------------
    // Native Aero Bottom Sheet for Colgram Settings
    // -------------------------------------------------------------------------

    public static void showAntiReactionsSettingsSheet(BaseFragment fragment) {
        showAntiReactionsSettingsSheet(fragment, null);
    }

    public static void showAntiReactionsSettingsSheet(BaseFragment fragment, Runnable onChanged) {
        if (fragment == null) return;
        Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        ensureInit(act);
        final int account = fragment.getCurrentAccount();
        final long accountKey = resolveAccountKey(account);
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);

        final LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);

        // Live status chip banner
        final TextView liveStatusPill = ColgramUiKit.makePillChip(
                act,
                "Статус: " + ColgramAntiReactionsStore.formatSummary(accountKey),
                pal.accentSoft,
                pal.accentPrimary,
                pal.borderAccent);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pillLp.bottomMargin = AndroidUtilities.dp(12);
        content.addView(liveStatusPill, pillLp);

        final Runnable notifyChange = () -> {
            liveStatusPill.setText("Статус: " + ColgramAntiReactionsStore.formatSummary(accountKey));
            if (onChanged != null) {
                try {
                    onChanged.run();
                } catch (Throwable ignored) {
                }
            }
        };

        // 1. Global toggle card
        LinearLayout globalCard = makeSectionCard(act, pal);
        addSwitchRow(
                act,
                rp,
                pal,
                globalCard,
                "Анти-реакции везде",
                "Скрывать реакции на сообщениях, сердечки и уведомления во всех чатах",
                ColgramAntiReactionsStore.isGlobalEnabled(),
                false,
                checked -> {
                    setGlobalEnabled(act, account, checked);
                    notifyChange.run();
                });
        content.addView(globalCard, makeCardLp(12));

        // 2. Folders card
        content.addView(makeSectionTitle(act, pal, "ПАПКИ"), makeSectionHeaderLp());
        LinearLayout foldersCard = makeSectionCard(act, pal);

        ArrayList<MessagesController.DialogFilter> customFilters = new ArrayList<>();
        try {
            MessagesController mc = MessagesController.getInstance(account);
            if (mc != null) {
                ArrayList<MessagesController.DialogFilter> allFilters = mc.getDialogFilters();
                if (allFilters != null) {
                    for (int i = 0; i < allFilters.size(); i++) {
                        MessagesController.DialogFilter f = allFilters.get(i);
                        if (f != null && !f.isDefault() && f.id > 0) {
                            customFilters.add(f);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // Archive pseudo-folder row first or after custom folders
        for (int i = 0; i < customFilters.size(); i++) {
            final MessagesController.DialogFilter f = customFilters.get(i);
            final int filterId = f.id;
            final String title = TextUtils.isEmpty(f.name) ? ("Папка #" + filterId) : f.name;
            addSwitchRow(
                    act,
                    rp,
                    pal,
                    foldersCard,
                    title,
                    "Скрывать реакции во всех чатах этой папки",
                    ColgramAntiReactionsStore.isFolderEnabled(accountKey, filterId),
                    true,
                    checked -> {
                        ColgramAntiReactionsStore.setFolderEnabled(accountKey, filterId, checked);
                        invalidateCache(account);
                        notifyUiRefresh(account);
                        notifyChange.run();
                    });
        }
        addSwitchRow(
                act,
                rp,
                pal,
                foldersCard,
                "Архив",
                "Скрывать реакции во всех архивных чатах",
                ColgramAntiReactionsStore.isFolderEnabled(accountKey, ColgramAntiReactionsStore.FILTER_ID_ARCHIVE),
                false,
                checked -> {
                    ColgramAntiReactionsStore.setFolderEnabled(
                            accountKey, ColgramAntiReactionsStore.FILTER_ID_ARCHIVE, checked);
                    invalidateCache(account);
                    notifyUiRefresh(account);
                    notifyChange.run();
                });
        content.addView(foldersCard, makeCardLp(customFilters.isEmpty() ? 6 : 12));

        if (customFilters.isEmpty()) {
            TextView folderHint = makeHintText(
                    act, pal,
                    "Создайте папки Telegram — они появятся здесь; также зажмите вкладку папки на главном экране.");
            LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hintLp.bottomMargin = AndroidUtilities.dp(12);
            content.addView(folderHint, hintLp);
        }

        // 3. Muted chats card
        content.addView(makeSectionTitle(act, pal, "ОТДЕЛЬНЫЕ ЧАТЫ"), makeSectionHeaderLp());
        final LinearLayout chatsCard = makeSectionCard(act, pal);
        final Runnable[] rebuildChatsHolder = new Runnable[1];
        rebuildChatsHolder[0] = () -> {
            chatsCard.removeAllViews();
            Set<Long> mutedChats = ColgramAntiReactionsStore.getMutedChatIds(accountKey);
            int count = mutedChats.size();

            LinearLayout headerRow = new LinearLayout(act);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            headerRow.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(12), AndroidUtilities.dp(14), AndroidUtilities.dp(10));

            TextView countTv = new TextView(act);
            countTv.setText(count > 0 ? ("Скрыто чатов: " + count) : "Нет отдельных чатов");
            countTv.setTextColor(pal.textPrimary);
            countTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            countTv.setTypeface(AndroidUtilities.bold());
            headerRow.addView(countTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            if (count > 0) {
                TextView clearBtn = ColgramUiKit.makePillChip(
                        act,
                        "Очистить все",
                        ColgramUiKit.withAlpha(pal.semanticCrimson, pal.dark ? 0x33 : 0x1E),
                        pal.semanticCrimson,
                        ColgramUiKit.withAlpha(pal.semanticCrimson, 0x55));
                clearBtn.setOnClickListener(v -> {
                    clearMutedChats(act, account);
                    rebuildChatsHolder[0].run();
                    notifyChange.run();
                });
                headerRow.addView(clearBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            }
            chatsCard.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            if (count == 0) {
                TextView emptyTv = makeHintText(act, pal, "Откройте любой чат → ⋮ → «Скрыть реакции»");
                emptyTv.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), AndroidUtilities.dp(12));
                chatsCard.addView(emptyTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                return;
            }

            List<Long> sorted = new ArrayList<>(mutedChats);
            Collections.sort(sorted);
            int limit = Math.min(sorted.size(), 50);
            for (int i = 0; i < limit; i++) {
                final long did = sorted.get(i);
                addDivider(act, pal, chatsCard);

                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(10));

                TextView nameTv = new TextView(act);
                nameTv.setText(resolveDialogDisplayName(account, did));
                nameTv.setTextColor(pal.textPrimary);
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
                nameTv.setSingleLine(true);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(nameTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

                TextView removeChip = ColgramUiKit.makePillChip(
                        act,
                        "Показать",
                        pal.chipSurface,
                        pal.textSecondary,
                        pal.borderSubtle);
                removeChip.setOnClickListener(v -> {
                    ColgramAntiReactionsStore.setChatEnabled(accountKey, did, false);
                    invalidateCache(account);
                    notifyUiRefresh(account);
                    rebuildChatsHolder[0].run();
                    notifyChange.run();
                });
                row.addView(removeChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
                chatsCard.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
            if (sorted.size() > limit) {
                TextView moreTv = makeHintText(act, pal, "И ещё " + (sorted.size() - limit) + " чатов…");
                moreTv.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(4), AndroidUtilities.dp(14), AndroidUtilities.dp(12));
                chatsCard.addView(moreTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        };
        rebuildChatsHolder[0].run();
        content.addView(chatsCard, makeCardLp(4));

        BottomSheet sheet = ColgramUiKit.showCustomViewSheet(
                act,
                rp,
                R.drawable.msg_reactions,
                "Анти-реакции",
                "Скрывайте реакции на сообщениях, сердечки в списке чатов и уведомления глобально, для отдельных папок или конкретных чатов.",
                content,
                "Готово",
                s -> true,
                null,
                null,
                null,
                false,
                false);
        if (sheet != null) {
            ColgramUiKit.addOnDismissListener(sheet, d -> {
                invalidateCache(account);
                notifyUiRefresh(account);
                notifyChange.run();
            });
        }
    }

    private interface OnToggleListener {
        void onToggled(boolean checked);
    }

    private static LinearLayout makeSectionCard(Context ctx, ColgramAeroStyler.Palette pal) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ColgramUiKit.makeRoundedBg(
                pal.cardSurface, ColgramUiKit.INNER_CARD_RADIUS_DP, pal.borderSubtle, 1f));
        return card;
    }

    private static LinearLayout.LayoutParams makeCardLp(int bottomMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = AndroidUtilities.dp(bottomMarginDp);
        return lp;
    }

    private static TextView makeSectionTitle(Context ctx, ColgramAeroStyler.Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(pal.textSecondary);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setLetterSpacing(0.06f);
        return tv;
    }

    private static LinearLayout.LayoutParams makeSectionHeaderLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = AndroidUtilities.dp(4);
        lp.bottomMargin = AndroidUtilities.dp(6);
        return lp;
    }

    private static TextView makeHintText(Context ctx, ColgramAeroStyler.Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(pal.textSecondary);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tv.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
        return tv;
    }

    private static void addDivider(Context ctx, ColgramAeroStyler.Palette pal, LinearLayout parent) {
        View div = new View(ctx);
        div.setBackgroundColor(pal.borderSubtle);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1);
        lp.leftMargin = AndroidUtilities.dp(14);
        lp.rightMargin = AndroidUtilities.dp(14);
        parent.addView(div, lp);
    }

    private static void addSwitchRow(
            Context ctx,
            Theme.ResourcesProvider rp,
            ColgramAeroStyler.Palette pal,
            LinearLayout parent,
            String title,
            String subtitle,
            boolean initialChecked,
            boolean needDivider,
            OnToggleListener listener) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(11), AndroidUtilities.dp(14), AndroidUtilities.dp(11));

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = new TextView(ctx);
        titleTv.setText(title);
        titleTv.setTextColor(pal.textPrimary);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(subtitle)) {
            TextView subTv = new TextView(ctx);
            subTv.setText(subtitle);
            subTv.setTextColor(pal.textSecondary);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            subTv.setMaxLines(2);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        }

        row.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 12, 0));

        final Switch sw = new Switch(ctx, rp);
        sw.setChecked(initialChecked, false);
        sw.setClickable(false);
        sw.setFocusable(false);
        row.addView(sw, LayoutHelper.createLinear(37, 20, Gravity.CENTER_VERTICAL));

        final boolean[] state = new boolean[]{initialChecked};
        row.setOnClickListener(v -> {
            state[0] = !state[0];
            sw.setChecked(state[0], true);
            if (listener != null) {
                listener.onToggled(state[0]);
            }
        });

        parent.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (needDivider) {
            addDivider(ctx, pal, parent);
        }
    }

    private static String resolveDialogDisplayName(int account, long dialogId) {
        try {
            MessagesController mc = MessagesController.getInstance(account);
            if (mc != null) {
                if (DialogObject.isUserDialog(dialogId)) {
                    TLRPC.User u = mc.getUser(dialogId);
                    if (u != null) {
                        String full = ContactsController.formatName(u.first_name, u.last_name);
                        if (!TextUtils.isEmpty(full)) return full;
                        if (!TextUtils.isEmpty(u.username)) return "@" + u.username;
                    }
                } else if (DialogObject.isChatDialog(dialogId)) {
                    TLRPC.Chat c = mc.getChat(-dialogId);
                    if (c != null && !TextUtils.isEmpty(c.title)) {
                        return c.title;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "Чат " + dialogId;
    }
}

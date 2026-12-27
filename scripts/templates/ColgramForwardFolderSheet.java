package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.colgram.core.ColgramForwardPacingPolicy;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * ColgramForwardFolderSheet — Native 2-step bottom sheet (ColgramUiKit / ColgramAeroStyler,
 * zero AlertDialog.Builder) for forwarding messages to an entire Telegram folder.
 *
 * Step 1: Lists custom folders with resolved writable & skipped counts.
 * Step 2: Scrollable checklist with per-chat opt-out, paid-stars safety guard (unchecked by default
 *         with ⭐ price badge), Select All / Deselect All, and two actions:
 *         "Выбрать в списке (N)" and "Переслать (N)".
 */
public final class ColgramForwardFolderSheet {

    public interface FolderActionCallback {
        void onSelectDialogs(ArrayList<Long> dialogIds);
        void onForwardNow(ArrayList<Long> dialogIds);
    }

    private static final class ResolvedChat {
        final long dialogId;
        final String title;
        final String subtitle;
        final long paidStars;
        boolean selected;

        ResolvedChat(long dialogId, String title, String subtitle, long paidStars, boolean selected) {
            this.dialogId = dialogId;
            this.title = title;
            this.subtitle = subtitle;
            this.paidStars = paidStars;
            this.selected = selected;
        }
    }

    private static final class FolderEntry {
        final MessagesController.DialogFilter filter;
        final List<ResolvedChat> writable;
        final int skippedCount;

        FolderEntry(MessagesController.DialogFilter filter, List<ResolvedChat> writable, int skippedCount) {
            this.filter = filter;
            this.writable = writable;
            this.skippedCount = skippedCount;
        }
    }

    private ColgramForwardFolderSheet() {}

    /** Cross-track contract entry point from BaseFragment (e.g. DialogsActivity). */
    public static void show(BaseFragment parentFragment,
                            int currentAccount,
                            ArrayList<MessageObject> forwardingMessages,
                            MessagesController.DialogFilter preselectedFilter,
                            FolderActionCallback callback) {
        Context ctx = parentFragment != null ? parentFragment.getParentActivity() : null;
        Theme.ResourcesProvider rp = parentFragment != null ? parentFragment.getResourceProvider() : null;
        show(ctx, rp, currentAccount, forwardingMessages, preselectedFilter, callback);
    }

    /** Overload supporting ShareAlert where parentFragment may be null. */
    public static void show(Context context,
                            Theme.ResourcesProvider resourcesProvider,
                            int currentAccount,
                            ArrayList<MessageObject> forwardingMessages,
                            MessagesController.DialogFilter preselectedFilter,
                            FolderActionCallback callback) {
        if (context == null || callback == null) return;
        Activity act = AndroidUtilities.findActivity(context);
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        final int safeAccount = (currentAccount >= 0 && currentAccount < UserConfig.MAX_ACCOUNT_COUNT)
                ? currentAccount : UserConfig.selectedAccount;
        final List<FolderEntry> entries = resolveCustomFolders(safeAccount, forwardingMessages);

        if (preselectedFilter != null && !preselectedFilter.isDefault()) {
            FolderEntry direct = null;
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).filter.id == preselectedFilter.id) {
                    direct = entries.get(i);
                    break;
                }
            }
            if (direct == null) {
                direct = resolveSingleFolder(safeAccount, preselectedFilter, forwardingMessages);
            }
            if (direct.writable.isEmpty()) {
                ColgramUiKit.showNotice(act, R.drawable.msg_folders,
                        "В папке «" + plainFolderName(direct.filter) + "» нет доступных для отправки чатов", true);
                return;
            }
            openSheet(act, resourcesProvider, safeAccount, entries, direct, callback);
            return;
        }

        if (entries.isEmpty()) {
            ColgramUiKit.showNotice(act, R.drawable.msg_folders,
                    "Нет пользовательских папок. Создайте папку в настройках Telegram.", false);
            return;
        }
        openSheet(act, resourcesProvider, safeAccount, entries, null, callback);
    }

    /** Returns true when the account has at least one custom (non-default) Telegram folder. */
    public static boolean hasCustomFolders(int currentAccount) {
        int safeAcc = (currentAccount >= 0 && currentAccount < UserConfig.MAX_ACCOUNT_COUNT)
                ? currentAccount : UserConfig.selectedAccount;
        MessagesController mc = MessagesController.getInstance(safeAcc);
        if (mc == null) return false;
        ArrayList<MessagesController.DialogFilter> filters = mc.getDialogFilters();
        if (filters == null) return false;
        for (int i = 0, n = filters.size(); i < n; i++) {
            MessagesController.DialogFilter f = filters.get(i);
            if (f != null && !f.isDefault()) {
                return true;
            }
        }
        return false;
    }

    private static List<FolderEntry> resolveCustomFolders(int account, ArrayList<MessageObject> forwardingMessages) {
        List<FolderEntry> out = new ArrayList<>();
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return out;
        ArrayList<MessagesController.DialogFilter> filters = mc.getDialogFilters();
        if (filters == null) return out;
        for (int i = 0, n = filters.size(); i < n; i++) {
            MessagesController.DialogFilter f = filters.get(i);
            if (f == null || f.isDefault()) continue;
            out.add(resolveSingleFolder(account, f, forwardingMessages));
        }
        return out;
    }

    private static FolderEntry resolveSingleFolder(int account,
                                                   MessagesController.DialogFilter filter,
                                                   ArrayList<MessageObject> forwardingMessages) {
        List<ResolvedChat> writable = new ArrayList<>();
        int skipped = 0;
        MessagesController mc = MessagesController.getInstance(account);
        AccountInstance ai = AccountInstance.getInstance(account);
        if (mc == null || ai == null || filter == null) {
            return new FolderEntry(filter, writable, skipped);
        }

        LinkedHashSet<Long> matchedIds = new LinkedHashSet<>();
        ArrayList<TLRPC.Dialog> allDialogs = mc.getAllDialogs();
        if (allDialogs != null) {
            for (int i = 0, n = allDialogs.size(); i < n; i++) {
                TLRPC.Dialog d = allDialogs.get(i);
                if (d == null || d.id == 0L || org.telegram.messenger.DialogObject.isFolderDialogId(d.id)) continue;
                if (filter.includesDialog(ai, d.id, d)) {
                    matchedIds.add(d.id);
                }
            }
        }
        if (filter.alwaysShow != null) {
            for (int i = 0, n = filter.alwaysShow.size(); i < n; i++) {
                Long did = filter.alwaysShow.get(i);
                if (did == null || did == 0L || matchedIds.contains(did)) continue;
                TLRPC.Dialog d = mc.dialogs_dict.get(did);
                if (d != null) {
                    matchedIds.add(did);
                } else if (did > 0L && mc.getUser(did) != null) {
                    matchedIds.add(did);
                } else if (did < 0L && mc.getChat(-did) != null) {
                    matchedIds.add(did);
                }
            }
        }

        for (Long didObj : matchedIds) {
            long did = didObj.longValue();
            if (!isDialogWritableForForward(mc, did, forwardingMessages)) {
                skipped++;
                continue;
            }
            long paidStars = 0L;
            try {
                paidStars = mc.getSendPaidMessagesStars(did);
            } catch (Throwable ignored) {}
            String title = resolveDialogTitle(mc, account, did);
            String sub = resolveDialogSubtitle(mc, did, paidStars);
            boolean preChecked = paidStars <= 0L;
            writable.add(new ResolvedChat(did, title, sub, paidStars, preChecked));
        }

        return new FolderEntry(filter, writable, skipped);
    }

    public static boolean isDialogWritableForForward(MessagesController mc,
                                                     long dialogId,
                                                     ArrayList<MessageObject> forwardingMessages) {
        if (mc == null || dialogId == 0L) return false;
        if (DialogObject.isEncryptedDialog(dialogId) || DialogObject.isFolderDialogId(dialogId)) {
            return false;
        }
        if (dialogId < 0L) {
            TLRPC.Chat chat = mc.getChat(-dialogId);
            if (chat == null) return false;
            if (ChatObject.isNotInChat(chat)) return false;
            if (ChatObject.isChannel(chat) && !chat.creator
                    && (chat.admin_rights == null || !chat.admin_rights.post_messages)
                    && !chat.megagroup) {
                return false;
            }
            if (chat.gigagroup && !ChatObject.hasAdminRights(chat)) {
                return false;
            }
            if (!ChatObject.canSendMessages(chat)) {
                return false;
            }
            if (forwardingMessages != null) {
                for (int i = 0, n = forwardingMessages.size(); i < n; i++) {
                    MessageObject msg = forwardingMessages.get(i);
                    if (msg != null && SendMessagesHelper.canSendMessageToChat(chat, msg) != 0) {
                        return false;
                    }
                }
            }
        } else {
            TLRPC.User user = mc.getUser(dialogId);
            if (user != null && user.deleted) {
                return false;
            }
        }
        return true;
    }

    private static String resolveDialogTitle(MessagesController mc, int account, long did) {
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (did == selfId && selfId > 0L) {
            return "Избранное";
        }
        if (did > 0L) {
            TLRPC.User u = mc.getUser(did);
            if (u != null) {
                String fn = u.first_name != null ? u.first_name.trim() : "";
                String ln = u.last_name != null ? u.last_name.trim() : "";
                String full = (fn + " " + ln).trim();
                if (!full.isEmpty()) return full;
                if (!TextUtils.isEmpty(u.username)) return "@" + u.username;
            }
            return "Пользователь " + did;
        }
        TLRPC.Chat c = mc.getChat(-did);
        if (c != null && !TextUtils.isEmpty(c.title)) {
            return c.title;
        }
        return "Чат " + did;
    }

    private static String resolveDialogSubtitle(MessagesController mc, long did, long paidStars) {
        String base;
        if (did > 0L) {
            TLRPC.User u = mc.getUser(did);
            base = (u != null && u.bot) ? "Бот" : "Личный чат";
        } else {
            TLRPC.Chat c = mc.getChat(-did);
            if (c != null && ChatObject.isChannel(c) && !c.megagroup) {
                base = "Канал";
            } else {
                base = "Группа";
            }
        }
        if (paidStars > 0L) {
            return base + " · ⭐ " + paidStars + " Stars (снято по умолчанию)";
        }
        return base;
    }

    private static CharSequence renderFolderTitle(MessagesController.DialogFilter filter, TextView target) {
        if (filter == null) return "Папка";
        String raw = filter.name == null ? "" : filter.name;
        if (raw.isEmpty()) return "Папка #" + filter.id;
        SpannableStringBuilder ssb = new SpannableStringBuilder(raw);
        try {
            if (filter.entities != null && !filter.entities.isEmpty()) {
                MessageObject.addEntitiesToText(ssb, filter.entities, false, false, false, false);
            }
            CharSequence replaced = Emoji.replaceEmoji(
                    ssb,
                    target != null ? target.getPaint().getFontMetricsInt() : null,
                    false);
            if (replaced != null) return replaced;
        } catch (Throwable ignored) {}
        return ssb;
    }

    private static String plainFolderName(MessagesController.DialogFilter filter) {
        if (filter == null || TextUtils.isEmpty(filter.name)) return "Папка";
        return filter.name;
    }

    private static void openSheet(Activity act,
                                  Theme.ResourcesProvider rp,
                                  int account,
                                  List<FolderEntry> allEntries,
                                  FolderEntry initialEntry,
                                  FolderActionCallback callback) {
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final BottomSheet sheet = new BottomSheet(act, false, rp);
        final LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        final FrameLayout contentHost = new FrameLayout(act);
        root.addView(contentHost, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        sheet.setCustomView(root);

        final Runnable[] showStep1Ref = new Runnable[1];
        final java.util.function.Consumer<FolderEntry>[] showStep2Ref = new java.util.function.Consumer[1];

        showStep1Ref[0] = () -> {
            contentHost.removeAllViews();
            contentHost.addView(buildStep1View(act, pal, allEntries, entry -> {
                if (entry.writable.isEmpty()) {
                    ColgramUiKit.showNotice(act, R.drawable.msg_folders,
                            "В папке «" + plainFolderName(entry.filter) + "» нет чатов с правом отправки", true);
                    return;
                }
                showStep2Ref[0].accept(entry);
            }));
        };

        showStep2Ref[0] = entry -> {
            contentHost.removeAllViews();
            boolean canGoBack = allEntries.size() > 1 && initialEntry == null;
            contentHost.addView(buildStep2View(
                    act, pal, entry, canGoBack ? showStep1Ref[0] : null, sheet, callback));
        };

        if (initialEntry != null) {
            showStep2Ref[0].accept(initialEntry);
        } else {
            showStep1Ref[0].run();
        }

        try {
            sheet.show();
        } catch (Throwable ignored) {}
    }

    private static View buildStep1View(Activity act,
                                       ColgramAeroStyler.Palette pal,
                                       List<FolderEntry> entries,
                                       java.util.function.Consumer<FolderEntry> onPickFolder) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        box.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_folders, pal.accentPrimary,
                "Переслать в папку",
                "Выберите папку Telegram — затем можно снять лишние чаты", null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(true);
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        for (int i = 0; i < entries.size(); i++) {
            final FolderEntry entry = entries.get(i);
            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(ColgramUiKit.dp(14), ColgramUiKit.dp(12), ColgramUiKit.dp(14), ColgramUiKit.dp(12));
            card.setBackground(ColgramUiKit.makeRippleCardBg(
                    pal.cardSurface, ColgramUiKit.withAlpha(pal.accentPrimary, 28),
                    ColgramUiKit.INNER_CARD_RADIUS_DP, pal.borderSubtle, 1f));

            FrameLayout badge = ColgramUiKit.makeIconBadge(
                    act, R.drawable.msg_folders, pal.accentPrimary,
                    ColgramUiKit.withAlpha(pal.accentPrimary, 26),
                    ColgramUiKit.withAlpha(pal.accentPrimary, 52));
            card.addView(badge, LayoutHelper.createLinear(34, 34, 0, 0, 12, 0));

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView titleTv = new TextView(act);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(pal.textPrimary);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleTv.setText(renderFolderTitle(entry.filter, titleTv));
            texts.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView subTv = new TextView(act);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            subTv.setTextColor(pal.textSecondary);
            String countLabel = formatChatCountRu(entry.writable.size());
            if (entry.skippedCount > 0) {
                countLabel += " · " + entry.skippedCount + " пропущено";
            }
            subTv.setText(countLabel);
            texts.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            card.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView countPill = ColgramUiKit.makePillChip(
                    act, String.valueOf(entry.writable.size()),
                    ColgramUiKit.withAlpha(entry.writable.isEmpty() ? pal.textSecondary : pal.accentPrimary, 26),
                    entry.writable.isEmpty() ? pal.textSecondary : pal.accentPrimary,
                    Color.TRANSPARENT);
            card.addView(countPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));

            card.setOnClickListener(v -> onPickFolder.accept(entry));
            list.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        int maxListH = Math.min(AndroidUtilities.dp(380), (int) (AndroidUtilities.displaySize.y * 0.52f));
        box.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        scroll.post(() -> {
            if (scroll.getHeight() > maxListH) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) scroll.getLayoutParams();
                lp.height = maxListH;
                scroll.setLayoutParams(lp);
            }
        });
        return box;
    }

    private static View buildStep2View(Activity act,
                                       ColgramAeroStyler.Palette pal,
                                       FolderEntry entry,
                                       Runnable onBack,
                                       BottomSheet sheet,
                                       FolderActionCallback callback) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        String sub = formatChatCountRu(entry.writable.size())
                + (entry.skippedCount > 0 ? " · " + entry.skippedCount + " недоступно" : "");
        box.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_folders, pal.accentPrimary,
                "Папка: " + plainFolderName(entry.filter),
                sub, null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Controls row: Back (optional) + Select All + Deselect All
        LinearLayout controlsRow = new LinearLayout(act);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);

        if (onBack != null) {
            TextView backChip = ColgramUiKit.makePillChip(
                    act, "← Папки", pal.cardElevated, pal.textPrimary, pal.borderSubtle);
            backChip.setOnClickListener(v -> onBack.run());
            controlsRow.addView(backChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        }
        TextView selectAllChip = ColgramUiKit.makePillChip(
                act, "Выбрать все", ColgramUiKit.withAlpha(pal.accentPrimary, 24), pal.accentPrimary, Color.TRANSPARENT);
        TextView selectNoneChip = ColgramUiKit.makePillChip(
                act, "Снять все", pal.cardElevated, pal.textSecondary, pal.borderSubtle);
        controlsRow.addView(selectAllChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        controlsRow.addView(selectNoneChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        box.addView(controlsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Large-batch anti-flood warning banner (shown dynamically when selected > 50)
        final TextView warnBanner = new TextView(act);
        warnBanner.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        warnBanner.setTextColor(pal.semanticAmber);
        warnBanner.setPadding(ColgramUiKit.dp(12), ColgramUiKit.dp(8), ColgramUiKit.dp(12), ColgramUiKit.dp(8));
        warnBanner.setBackground(ColgramUiKit.makeRoundedBg(
                ColgramUiKit.withAlpha(pal.semanticAmber, 22), 12f,
                ColgramUiKit.withAlpha(pal.semanticAmber, 64), 1f));
        warnBanner.setText("Выбрано больше 50 чатов — Colgram автоматически замедлит отправку (500 мс/чат), чтобы избежать FLOOD_WAIT.");
        box.addView(warnBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(true);
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        final List<ImageView> checkIcons = new ArrayList<>(entry.writable.size());
        final TextView selectBtn = ColgramUiKit.makeCtaButton(
                act, pal, "Выбрать в списке (0)", pal.cardElevated, pal.textPrimary, true, pal.borderSubtle);
        final TextView forwardBtn = ColgramUiKit.makeCtaButton(
                act, pal, "Переслать (0)", pal.accentPrimary, pal.onAccentPrimary, false, Color.TRANSPARENT);

        final Runnable updateCounters = () -> {
            int sel = 0;
            for (int i = 0; i < entry.writable.size(); i++) {
                ResolvedChat rc = entry.writable.get(i);
                if (rc.selected) sel++;
                ImageView iv = checkIcons.get(i);
                updateCheckBadge(iv, rc.selected, pal);
            }
            selectBtn.setText("Выбрать в списке (" + sel + ")");
            forwardBtn.setText("Переслать (" + sel + ")");
            selectBtn.setAlpha(sel > 0 ? 1f : 0.45f);
            forwardBtn.setAlpha(sel > 0 ? 1f : 0.45f);
            warnBanner.setVisibility(ColgramForwardPacingPolicy.shouldWarnLargeBatch(sel) ? View.VISIBLE : View.GONE);
        };

        for (int i = 0; i < entry.writable.size(); i++) {
            final ResolvedChat rc = entry.writable.get(i);
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(ColgramUiKit.dp(12), ColgramUiKit.dp(10), ColgramUiKit.dp(12), ColgramUiKit.dp(10));
            row.setBackground(ColgramUiKit.makeRippleCardBg(
                    pal.cardSurface, ColgramUiKit.withAlpha(pal.accentPrimary, 22),
                    12f, pal.borderSubtle, 1f));

            ImageView checkIv = new ImageView(act);
            checkIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            checkIv.setPadding(ColgramUiKit.dp(4), ColgramUiKit.dp(4), ColgramUiKit.dp(4), ColgramUiKit.dp(4));
            checkIcons.add(checkIv);
            row.addView(checkIv, LayoutHelper.createLinear(24, 24, 0, 0, 12, 0));

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView titleTv = new TextView(act);
            titleTv.setText(rc.title);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(pal.textPrimary);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView subTv = new TextView(act);
            subTv.setText(rc.subtitle);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            subTv.setTextColor(rc.paidStars > 0L ? pal.semanticAmber : pal.textSecondary);
            subTv.setSingleLine(true);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            row.setOnClickListener(v -> {
                rc.selected = !rc.selected;
                updateCounters.run();
            });
            list.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
        }

        selectAllChip.setOnClickListener(v -> {
            for (ResolvedChat rc : entry.writable) {
                rc.selected = (rc.paidStars <= 0L);
            }
            // If every chat is paid-stars, select all explicitly on tap
            boolean any = false;
            for (ResolvedChat rc : entry.writable) {
                if (rc.selected) { any = true; break; }
            }
            if (!any) {
                for (ResolvedChat rc : entry.writable) rc.selected = true;
            }
            updateCounters.run();
        });
        selectNoneChip.setOnClickListener(v -> {
            for (ResolvedChat rc : entry.writable) rc.selected = false;
            updateCounters.run();
        });

        int maxListH = Math.min(AndroidUtilities.dp(320), (int) (AndroidUtilities.displaySize.y * 0.44f));
        box.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));
        scroll.post(() -> {
            if (scroll.getHeight() > maxListH) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) scroll.getLayoutParams();
                lp.height = maxListH;
                scroll.setLayoutParams(lp);
            }
        });

        selectBtn.setOnClickListener(v -> {
            ArrayList<Long> ids = collectSelected(entry.writable);
            if (ids.isEmpty()) return;
            sheet.dismiss();
            callback.onSelectDialogs(ids);
        });
        forwardBtn.setOnClickListener(v -> {
            ArrayList<Long> ids = collectSelected(entry.writable);
            if (ids.isEmpty()) return;
            sheet.dismiss();
            callback.onForwardNow(ids);
        });

        LinearLayout actions = ColgramUiKit.buildAdaptiveActionButtons(act, selectBtn, forwardBtn, 1f, 1.15f);
        box.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        updateCounters.run();
        return box;
    }

    private static ArrayList<Long> collectSelected(List<ResolvedChat> chats) {
        ArrayList<Long> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < chats.size(); i++) {
            ResolvedChat rc = chats.get(i);
            if (rc.selected && seen.add(rc.dialogId)) {
                out.add(rc.dialogId);
            }
        }
        return out;
    }

    private static void updateCheckBadge(ImageView iv, boolean checked, ColgramAeroStyler.Palette pal) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        if (checked) {
            bg.setColor(pal.accentPrimary);
            iv.setImageResource(R.drawable.msg_select);
            iv.setColorFilter(new PorterDuffColorFilter(pal.onAccentPrimary, PorterDuff.Mode.SRC_IN));
        } else {
            bg.setColor(Color.TRANSPARENT);
            bg.setStroke(ColgramUiKit.dp(1.5f), pal.borderSubtle);
            iv.setImageDrawable(null);
        }
        iv.setBackground(bg);
    }

    private static String formatChatCountRu(int n) {
        int mod100 = Math.abs(n) % 100;
        int mod10 = Math.abs(n) % 10;
        if (mod100 >= 11 && mod100 <= 14) return n + " чатов";
        if (mod10 == 1) return n + " чат";
        if (mod10 >= 2 && mod10 <= 4) return n + " чата";
        return n + " чатов";
    }
}

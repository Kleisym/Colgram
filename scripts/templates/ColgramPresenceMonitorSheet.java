package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.colgram.core.ColgramObservedPresenceStore;
import org.colgram.core.ColgramPresenceWatchlistStore;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.LayoutHelper;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Flagship {@link ColgramUiKit} bottom sheets for per-user VIP presence monitoring,
 * alert configuration, diagnostic privacy hints, and activity history timeline.
 */
public final class ColgramPresenceMonitorSheet {

    private ColgramPresenceMonitorSheet() {}

    public static void show(final BaseFragment fragment, final int currentAccount, final long userId) {
        if (fragment == null || userId <= 0L) return;
        final Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final Context appCtx = ApplicationLoader.applicationContext;
        ColgramPresenceWatchlistStore.init(appCtx);

        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final TLRPC.User user = mc.getUser(userId);
        final String displayName = buildUserName(user, userId);

        final LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        int hPad = ColgramUiKit.dp(16f);
        container.setPadding(hPad, ColgramUiKit.dp(4f), hPad, ColgramUiKit.dp(8f));

        final BottomSheet[] sheetRef = new BottomSheet[1];
        final Runnable render = new Runnable() {
            @Override
            public void run() {
                container.removeAllViews();
                final int nowSec = ConnectionsManager.colgramPeekCurrentTime(currentAccount);
                final ColgramPresenceWatchlistStore.VipEntry entry =
                        ColgramPresenceWatchlistStore.getVipEntry(appCtx, userId);
                final boolean vipOn = entry != null;

                // Top status & quick actions card
                LinearLayout topCard = ColgramUiKit.makeCard(act, pal, true);
                topCard.setOrientation(LinearLayout.VERTICAL);
                int cPad = ColgramUiKit.dp(14f);
                topCard.setPadding(cPad, ColgramUiKit.dp(12f), cPad, ColgramUiKit.dp(12f));

                LinearLayout pillRow = new LinearLayout(act);
                pillRow.setOrientation(LinearLayout.HORIZONTAL);
                pillRow.setGravity(Gravity.CENTER_VERTICAL);

                String slotText = "VIP: " + ColgramPresenceWatchlistStore.getVipCount()
                        + "/" + ColgramPresenceWatchlistStore.MAX_VIP_USERS;
                TextView slotPill = ColgramUiKit.makePillChip(
                        act, slotText, pal.accentSoft, pal.accentPrimary, pal.borderAccent);
                pillRow.addView(slotPill, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

                int obsSec = ColgramObservedPresenceStore.getObservedLastSeenSec(appCtx, userId);
                String lastText = obsSec > 0
                        ? ("Посл.: " + formatTimestamp(obsSec, nowSec))
                        : "Нет замеченной активности";
                TextView lastTv = new TextView(act);
                lastTv.setText(lastText);
                lastTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                lastTv.setTextColor(pal.textSecondary);
                lastTv.setSingleLine(true);
                lastTv.setEllipsize(TextUtils.TruncateAt.END);
                pillRow.addView(lastTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                topCard.addView(pillRow, LayoutHelper.createLinear(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

                TextView refreshBtn = ColgramUiKit.makeCtaButton(
                        act, pal, "Обновить сейчас", pal.accentSoft, pal.accentPrimary, true, pal.borderAccent);
                refreshBtn.setOnClickListener(v -> {
                    refreshBtn.setText("Обновляю…");
                    refreshBtn.setEnabled(false);
                    ColgramPresenceMonitorEngine.requestImmediateVipRefresh(currentAccount, userId, () -> {
                        if (sheetRef[0] != null && sheetRef[0].isShowing()) {
                            run();
                        }
                    });
                });
                topCard.addView(refreshBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40));
                container.addView(topCard, LayoutHelper.createLinear(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

                // Honest privacy diagnostic banner
                if (user != null && user.status != null && user.status.by_me) {
                    container.addView(makeHintCard(
                            act, pal,
                            "У вас скрыто собственное время захода — Telegram в ответ скрывает статусы других (без Premium). Colgram всё равно фиксирует реальные действия: прочтения, набор текста, сообщения, реакции и истории."),
                            LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
                } else if (user == null || user.status == null
                        || ColgramObservedPresenceStore.isHiddenStatus(user.status.expires)) {
                    container.addView(makeHintCard(
                            act, pal,
                            "Этот контакт скрыл точное время входа («недавно»). Colgram отслеживает реальные сигналы: прочтения ЛС и голосовых, набор текста, реакции, сообщения и истории."),
                            LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
                }

                // Toggles card
                LinearLayout toggleCard = ColgramUiKit.makeCard(act, pal, false);
                toggleCard.setOrientation(LinearLayout.VERTICAL);

                TextCheckCell masterCell = new TextCheckCell(act, rp);
                masterCell.setColgramWrapTitle(true);
                masterCell.setTextAndCheck("Мониторинг активности", vipOn, vipOn);
                masterCell.setOnClickListener(v -> {
                    if (!vipOn) {
                        boolean ok = ColgramPresenceWatchlistStore.addOrEnableVip(appCtx, userId, nowSec);
                        if (!ok) {
                            ColgramUiKit.showNotice(fragment, R.drawable.msg_info,
                                    "Достигнут лимит " + ColgramPresenceWatchlistStore.MAX_VIP_USERS + " контактов", true);
                            return;
                        }
                        ColgramPresenceMonitorEngine.requestImmediateVipRefresh(currentAccount, userId, null);
                    } else {
                        ColgramPresenceWatchlistStore.removeVip(appCtx, userId);
                    }
                    NotificationCenter.getInstance(currentAccount)
                            .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_STATUS);
                    run();
                });
                toggleCard.addView(masterCell, LayoutHelper.createLinear(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                if (vipOn) {
                    TextCheckCell onlineCell = new TextCheckCell(act, rp);
                    onlineCell.setColgramWrapTitle(true);
                    onlineCell.setTextAndCheck("Уведомлять о входе / активности", entry.notifyOnline, true);
                    onlineCell.setOnClickListener(v -> {
                        ColgramPresenceWatchlistStore.updateVipOptions(
                                appCtx, userId, !entry.notifyOnline, entry.notifyRead, entry.notifyTyping, entry.cooldownSec);
                        run();
                    });
                    toggleCard.addView(onlineCell, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                    TextCheckCell readCell = new TextCheckCell(act, rp);
                    readCell.setColgramWrapTitle(true);
                    readCell.setTextAndCheck("Уведомлять о прочтении сообщений", entry.notifyRead, true);
                    readCell.setOnClickListener(v -> {
                        ColgramPresenceWatchlistStore.updateVipOptions(
                                appCtx, userId, entry.notifyOnline, !entry.notifyRead, entry.notifyTyping, entry.cooldownSec);
                        run();
                    });
                    toggleCard.addView(readCell, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                    TextCheckCell typingCell = new TextCheckCell(act, rp);
                    typingCell.setColgramWrapTitle(true);
                    typingCell.setTextAndCheck("Уведомлять при наборе текста", entry.notifyTyping, true);
                    typingCell.setOnClickListener(v -> {
                        ColgramPresenceWatchlistStore.updateVipOptions(
                                appCtx, userId, entry.notifyOnline, entry.notifyRead, !entry.notifyTyping, entry.cooldownSec);
                        run();
                    });
                    toggleCard.addView(typingCell, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                    // Cooldown chips row
                    LinearLayout cdRow = new LinearLayout(act);
                    cdRow.setOrientation(LinearLayout.HORIZONTAL);
                    cdRow.setGravity(Gravity.CENTER_VERTICAL);
                    cdRow.setPadding(ColgramUiKit.dp(16f), ColgramUiKit.dp(10f), ColgramUiKit.dp(16f), ColgramUiKit.dp(12f));
                    TextView cdLabel = new TextView(act);
                    cdLabel.setText("Пауза:");
                    cdLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                    cdLabel.setTextColor(pal.textSecondary);
                    cdRow.addView(cdLabel, LayoutHelper.createLinear(
                            LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
                    for (final int choice : ColgramPresenceWatchlistStore.COOLDOWN_CHOICES_SEC) {
                        boolean selected = entry.cooldownSec == choice;
                        TextView chip = ColgramUiKit.makePillChip(
                                act,
                                (choice / 60) + " мин",
                                selected ? pal.accentPrimary : pal.cardSurface,
                                selected ? pal.onAccentPrimary : pal.textPrimary,
                                selected ? pal.accentPrimary : pal.borderSubtle);
                        chip.setOnClickListener(v -> {
                            ColgramPresenceWatchlistStore.updateVipOptions(
                                    appCtx, userId, entry.notifyOnline, entry.notifyRead, entry.notifyTyping, choice);
                            run();
                        });
                        cdRow.addView(chip, LayoutHelper.createLinear(
                                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
                    }
                    toggleCard.addView(cdRow, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                }
                container.addView(toggleCard, LayoutHelper.createLinear(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

                // Timeline card
                if (vipOn) {
                    LinearLayout histCard = ColgramUiKit.makeCard(act, pal, false);
                    histCard.setOrientation(LinearLayout.VERTICAL);
                    histCard.setPadding(cPad, ColgramUiKit.dp(12f), cPad, ColgramUiKit.dp(12f));

                    LinearLayout headRow = new LinearLayout(act);
                    headRow.setOrientation(LinearLayout.HORIZONTAL);
                    headRow.setGravity(Gravity.CENTER_VERTICAL);
                    TextView hTitle = new TextView(act);
                    hTitle.setText("Журнал активности");
                    hTitle.setTypeface(AndroidUtilities.bold());
                    hTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                    hTitle.setTextColor(pal.textPrimary);
                    headRow.addView(hTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                    List<ColgramPresenceWatchlistStore.PresenceEvent> events =
                            ColgramPresenceWatchlistStore.getHistory(appCtx, userId);
                    if (!events.isEmpty()) {
                        TextView clearBtn = new TextView(act);
                        clearBtn.setText("Очистить");
                        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                        clearBtn.setTextColor(pal.accentPrimary);
                        clearBtn.setOnClickListener(v -> {
                            ColgramPresenceWatchlistStore.clearHistory(appCtx, userId);
                            run();
                        });
                        headRow.addView(clearBtn, LayoutHelper.createLinear(
                                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
                    }
                    histCard.addView(headRow, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

                    if (events.isEmpty()) {
                        TextView empty = new TextView(act);
                        empty.setText("Пока нет событий. Как только контакт проявит активность, она появится здесь.");
                        empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                        empty.setTextColor(pal.textSecondary);
                        histCard.addView(empty, LayoutHelper.createLinear(
                                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                    } else {
                        for (int i = 0; i < events.size(); i++) {
                            ColgramPresenceWatchlistStore.PresenceEvent ev = events.get(i);
                            LinearLayout row = new LinearLayout(act);
                            row.setOrientation(LinearLayout.VERTICAL);
                            row.setPadding(0, ColgramUiKit.dp(5f), 0, ColgramUiKit.dp(5f));

                            TextView lbl = new TextView(act);
                            lbl.setText(ColgramPresenceWatchlistStore.labelForSource(ev.source, ev.durationSec, true));
                            lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                            lbl.setTextColor(pal.textPrimary);
                            row.addView(lbl, LayoutHelper.createLinear(
                                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                            TextView ts = new TextView(act);
                            ts.setText(formatTimestamp(ev.timestampSec, nowSec));
                            ts.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                            ts.setTextColor(pal.textSecondary);
                            row.addView(ts, LayoutHelper.createLinear(
                                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                            histCard.addView(row, LayoutHelper.createLinear(
                                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                        }
                    }
                    container.addView(histCard, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                }
            }
        };
        render.run();

        String subtitle = user != null ? LocaleController.formatUserStatus(currentAccount, user) : ("ID " + userId);
        sheetRef[0] = ColgramUiKit.showCustomViewSheet(
                act, rp, R.drawable.msg_online,
                displayName, subtitle,
                container,
                null, null,
                null, null,
                "Закрыть",
                false, false);
    }

    public static void showWatchlistManager(final BaseFragment fragment, final int currentAccount) {
        if (fragment == null) return;
        final Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final Context appCtx = ApplicationLoader.applicationContext;
        ColgramPresenceWatchlistStore.init(appCtx);

        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        int hPad = ColgramUiKit.dp(16f);
        list.setPadding(hPad, ColgramUiKit.dp(4f), hPad, ColgramUiKit.dp(8f));
        final BottomSheet[] sheetRef = new BottomSheet[1];

        final Runnable render = new Runnable() {
            @Override
            public void run() {
                list.removeAllViews();
                long[] ids = ColgramPresenceWatchlistStore.getVipUserIds();
                int nowSec = ConnectionsManager.colgramPeekCurrentTime(currentAccount);
                if (ids.length == 0) {
                    TextView empty = new TextView(act);
                    empty.setText("Список пуст. Откройте профиль контакта и включите «Мониторинг онлайна».");
                    empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                    empty.setTextColor(pal.textSecondary);
                    empty.setPadding(0, ColgramUiKit.dp(12f), 0, ColgramUiKit.dp(12f));
                    list.addView(empty, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                    return;
                }
                MessagesController mc = MessagesController.getInstance(currentAccount);
                for (final long uid : ids) {
                    LinearLayout card = ColgramUiKit.makeCard(act, pal, false);
                    card.setOrientation(LinearLayout.HORIZONTAL);
                    card.setGravity(Gravity.CENTER_VERTICAL);
                    int cp = ColgramUiKit.dp(12f);
                    card.setPadding(cp, ColgramUiKit.dp(10f), cp, ColgramUiKit.dp(10f));

                    LinearLayout info = new LinearLayout(act);
                    info.setOrientation(LinearLayout.VERTICAL);
                    TextView nameTv = new TextView(act);
                    nameTv.setText(buildUserName(mc.getUser(uid), uid));
                    nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                    nameTv.setTypeface(AndroidUtilities.bold());
                    nameTv.setTextColor(pal.textPrimary);
                    info.addView(nameTv, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                    int obs = ColgramObservedPresenceStore.getObservedLastSeenSec(appCtx, uid);
                    TextView subTv = new TextView(act);
                    subTv.setText(obs > 0 ? ("Посл.: " + formatTimestamp(obs, nowSec)) : "Ожидание сигнала");
                    subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                    subTv.setTextColor(pal.textSecondary);
                    info.addView(subTv, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                    card.addView(info, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                    TextView delBtn = ColgramUiKit.makePillChip(
                            act, "Убрать", pal.cardSurface, pal.textSecondary, pal.borderSubtle);
                    delBtn.setOnClickListener(v -> {
                        ColgramPresenceWatchlistStore.removeVip(appCtx, uid);
                        run();
                    });
                    card.addView(delBtn, LayoutHelper.createLinear(
                            LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));

                    card.setOnClickListener(v -> {
                        if (sheetRef[0] != null) sheetRef[0].dismiss();
                        show(fragment, currentAccount, uid);
                    });
                    list.addView(card, LayoutHelper.createLinear(
                            LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
                }
            }
        };
        render.run();

        sheetRef[0] = ColgramUiKit.showCustomViewSheet(
                act, rp, R.drawable.msg_online,
                "Отслеживаемые контакты",
                ColgramPresenceWatchlistStore.getVipCount() + "/" + ColgramPresenceWatchlistStore.MAX_VIP_USERS + " слотов",
                list,
                null, null,
                null, null,
                "Закрыть",
                false, false);
    }

    private static View makeHintCard(Context ctx, ColgramAeroStyler.Palette pal, String text) {
        LinearLayout card = ColgramUiKit.makeCard(ctx, pal, false);
        card.setPadding(ColgramUiKit.dp(12f), ColgramUiKit.dp(10f), ColgramUiKit.dp(12f), ColgramUiKit.dp(10f));
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        tv.setTextColor(pal.textSecondary);
        card.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return card;
    }

    private static String buildUserName(TLRPC.User user, long userId) {
        if (user == null) return "Пользователь " + userId;
        String f = user.first_name != null ? user.first_name.trim() : "";
        String l = user.last_name != null ? user.last_name.trim() : "";
        if (!f.isEmpty() && !l.isEmpty()) return f + " " + l;
        if (!f.isEmpty()) return f;
        if (!l.isEmpty()) return l;
        return "Пользователь " + userId;
    }

    private static String formatTimestamp(int unixSec, int nowSec) {
        if (unixSec <= 0) return "—";
        try {
            Date d = new Date(unixSec * 1000L);
            String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(d);
            if (nowSec > 0 && nowSec - unixSec < 86_400) {
                return "Сегодня, " + time;
            }
            if (nowSec > 0 && nowSec - unixSec < 172_800) {
                return "Вчера, " + time;
            }
            return new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(d);
        } catch (Throwable ignored) {
            return String.valueOf(unixSec);
        }
    }
}

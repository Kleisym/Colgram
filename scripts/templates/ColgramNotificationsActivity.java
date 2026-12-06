package org.telegram.ui;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramNotificationCenter;
import org.colgram.core.ColgramNotificationPrefs;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.List;

/**
 * ColgramNotificationsActivity — Ultra-flexible local notification center configuration for Colgram.
 *
 * Telegram-native styling via ColgramMenuChrome, ColgramUiKit sheets, and BulletinFactory.
 */
public class ColgramNotificationsActivity extends BaseFragment {

    private static final int REQ_POST_NOTIFICATIONS = 9421;

    private static final int VIEW_TYPE_HERO = 0;
    private static final int VIEW_TYPE_HEADER = 1;
    private static final int VIEW_TYPE_CHECK = 2;
    private static final int VIEW_TYPE_SETTING = 3;
    private static final int VIEW_TYPE_DETAIL = 4;
    private static final int VIEW_TYPE_INFO = 5;
    private static final int VIEW_TYPE_SHADOW = 6;

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private boolean resumedOnce;

    private int rowCount;
    private int heroRow;

    private int mainHeaderRow;
    private int permissionRow;
    private int masterEnabledRow;
    private int mainInfoRow;

    private int categoriesHeaderRow;
    private int catDeletedRow;
    private int catEditedRow;
    private int catDefenderRow;
    private int catBypassRow;
    private int catColemailerRow;
    private int catStorageRow;
    private int catOtaRow;
    private int defenderCriticalOnlyRow;
    private int categoriesSectionRow;

    private int styleHeaderRow;
    private int displayStyleRow;
    private int soundEnabledRow;
    private int vibrationModeRow;
    private int lockscreenModeRow;
    private int showPreviewRow;
    private int styleSectionRow;

    private int filtersHeaderRow;
    private int chatScopeRow;
    private int ignoreMutedRow;
    private int suppressActiveChatRow;
    private int ignoreSelfRow;
    private int groupNotificationsRow;
    private int cooldownRow;
    private int filtersSectionRow;

    private int quietHeaderRow;
    private int quietEnabledRow;
    private int quietStartRow;
    private int quietEndRow;
    private int quietBehaviorRow;
    private int quietInfoRow;

    private int toolsHeaderRow;
    private int testNotificationRow;
    private int systemChannelsRow;
    private int telegramNotificationsRow;
    private int antiSpamRow;
    private int resetRow;
    private int toolsSectionRow;

    public ColgramNotificationsActivity() {
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        Activity act = getParentActivity();
        if (act != null) {
            ColgramNotificationCenter.init(act);
        }
        updateRows();
        return true;
    }

    private void updateRows() {
        rowCount = 0;
        heroRow = rowCount++;

        mainHeaderRow = rowCount++;
        permissionRow = rowCount++;
        masterEnabledRow = rowCount++;
        mainInfoRow = rowCount++;

        categoriesHeaderRow = rowCount++;
        catDeletedRow = rowCount++;
        catEditedRow = rowCount++;
        catDefenderRow = rowCount++;
        catBypassRow = rowCount++;
        catColemailerRow = rowCount++;
        catStorageRow = rowCount++;
        catOtaRow = rowCount++;
        defenderCriticalOnlyRow = rowCount++;
        categoriesSectionRow = rowCount++;

        styleHeaderRow = rowCount++;
        displayStyleRow = rowCount++;
        soundEnabledRow = rowCount++;
        vibrationModeRow = rowCount++;
        lockscreenModeRow = rowCount++;
        showPreviewRow = rowCount++;
        styleSectionRow = rowCount++;

        filtersHeaderRow = rowCount++;
        chatScopeRow = rowCount++;
        ignoreMutedRow = rowCount++;
        suppressActiveChatRow = rowCount++;
        ignoreSelfRow = rowCount++;
        groupNotificationsRow = rowCount++;
        cooldownRow = rowCount++;
        filtersSectionRow = rowCount++;

        quietHeaderRow = rowCount++;
        quietEnabledRow = rowCount++;
        quietStartRow = rowCount++;
        quietEndRow = rowCount++;
        quietBehaviorRow = rowCount++;
        quietInfoRow = rowCount++;

        toolsHeaderRow = rowCount++;
        testNotificationRow = rowCount++;
        systemChannelsRow = rowCount++;
        telegramNotificationsRow = rowCount++;
        antiSpamRow = rowCount++;
        resetRow = rowCount++;
        toolsSectionRow = rowCount++;
    }

    @Override
    public View createView(Context context) {
        ColgramNotificationCenter.init(context);

        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Уведомления Colgram");
        ColgramMenuChrome.styleActionBar(actionBar);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        FrameLayout frameLayout = new FrameLayout(context);
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fragmentView = frameLayout;

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        ColgramMenuChrome.setupTelegramSectionsList(listView);
        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);
        frameLayout.addView(listView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listView.setOnItemClickListener((view, position) -> handleRowClick(view, position));

        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!resumedOnce) {
            resumedOnce = true;
            return;
        }
        refreshAll();
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQ_POST_NOTIFICATIONS) {
            return;
        }
        refreshAll();
        boolean granted = grantResults != null
                && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            showBulletin(R.drawable.msg_check_s, "Разрешение на уведомления выдано");
        } else {
            Activity act = getParentActivity();
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                ColgramUiKit.showConfirmSheet(
                        act,
                        resourceProvider,
                        R.drawable.msg_notifications,
                        "Уведомления заблокированы системой",
                        "Чтобы Android показывал уведомления от Colgram, включите разрешение в системных настройках приложения.",
                        "Открыть настройки",
                        false,
                        () -> ColgramNotificationCenter.openSystemNotificationSettings(act),
                        "Позже",
                        null
                );
            }
        }
    }

    private boolean canOpenSheet() {
        Activity act = getParentActivity();
        return act != null && !act.isFinishing() && !act.isDestroyed();
    }

    private void refreshAll() {
        if (listAdapter != null && !isFinishing()) {
            listAdapter.notifyDataSetChanged();
        }
    }

    private void showBulletin(int iconRes, CharSequence text) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || text == null) {
            return;
        }
        try {
            Drawable icon = iconRes != 0 ? ContextCompat.getDrawable(act, iconRes) : null;
            if (icon != null) {
                Drawable tinted = icon.mutate();
                tinted.setColorFilter(Theme.getColor(Theme.key_undo_infoColor, resourceProvider), PorterDuff.Mode.SRC_IN);
                BulletinFactory.of(this).createSimpleBulletin(tinted, text).show();
            } else {
                BulletinFactory.of(this).createSimpleBulletin(text, "").show();
            }
        } catch (Throwable ignored) {
            ColgramUiKit.showNotice(this, iconRes, text, false);
        }
    }

    private void requestOrOpenAndroidNotificationPermission() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !ColgramNotificationCenter.hasPostNotificationsPermission(act)) {
            act.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
            return;
        }
        if (!ColgramNotificationCenter.openSystemNotificationSettings(act)) {
            showBulletin(R.drawable.msg_info, "Не удалось открыть системные настройки уведомлений");
        }
    }

    private void promptPermissionIfMissingAfterEnable() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !ColgramNotificationCenter.hasPostNotificationsPermission(act)) {
            act.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
        } else if (!ColgramNotificationCenter.areAndroidNotificationsEnabled(act)) {
            ColgramUiKit.showConfirmSheet(
                    act,
                    resourceProvider,
                    R.drawable.msg_notifications,
                    "Включите уведомления в Android",
                    "В системных настройках Android уведомления для Colgram сейчас отключены. Открыть настройки?",
                    "Открыть настройки",
                    false,
                    () -> ColgramNotificationCenter.openSystemNotificationSettings(act),
                    "Позже",
                    null
            );
        }
    }

    private void handleRowClick(View view, int position) {
        Activity act = getParentActivity();
        if (act == null) return;

        if (position == permissionRow) {
            requestOrOpenAndroidNotificationPermission();
        } else if (position == masterEnabledRow) {
            boolean next = !ColgramNotificationPrefs.isMasterEnabled();
            ColgramNotificationPrefs.setMasterEnabled(next);
            if (next) {
                ColgramNotificationCenter.init(act);
            }
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(next);
            }
            refreshAll();
            if (next) {
                promptPermissionIfMissingAfterEnable();
            }
        } else if (position == catDeletedRow) {
            toggleCategory(view, ColgramNotificationPrefs.CAT_DELETED);
        } else if (position == catEditedRow) {
            toggleCategory(view, ColgramNotificationPrefs.CAT_EDITED);
        } else if (position == catDefenderRow) {
            toggleCategory(view, ColgramNotificationPrefs.CAT_DEFENDER);
            if (listAdapter != null && defenderCriticalOnlyRow >= 0) {
                listAdapter.notifyItemChanged(defenderCriticalOnlyRow);
            }
        } else if (position == catBypassRow) {
            toggleCategory(view, ColgramNotificationPrefs.CAT_BYPASS);
        } else if (position == catColemailerRow) {
            toggleCategory(view, ColgramNotificationPrefs.CAT_COLEMAILER);
        } else if (position == catStorageRow) {
            toggleCategory(view, ColgramNotificationPrefs.CAT_STORAGE);
        } else if (position == catOtaRow) {
            toggleCategory(view, ColgramNotificationPrefs.CAT_OTA);
        } else if (position == defenderCriticalOnlyRow) {
            boolean next = !ColgramNotificationPrefs.isDefenderCriticalOnly();
            ColgramNotificationPrefs.setDefenderCriticalOnly(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
        } else if (position == displayStyleRow) {
            showDisplayStylePicker();
        } else if (position == soundEnabledRow) {
            boolean next = !ColgramNotificationPrefs.isSoundEnabled();
            ColgramNotificationPrefs.setSoundEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null) listAdapter.notifyItemChanged(heroRow);
        } else if (position == vibrationModeRow) {
            showVibrationPicker();
        } else if (position == lockscreenModeRow) {
            showLockscreenPicker();
        } else if (position == showPreviewRow) {
            boolean next = !ColgramNotificationPrefs.isShowContentPreview();
            ColgramNotificationPrefs.setShowContentPreview(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
        } else if (position == chatScopeRow) {
            showChatScopePicker();
        } else if (position == ignoreMutedRow) {
            boolean next = !ColgramNotificationPrefs.isIgnoreMutedChats();
            ColgramNotificationPrefs.setIgnoreMutedChats(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
        } else if (position == suppressActiveChatRow) {
            boolean next = !ColgramNotificationPrefs.isSuppressInActiveChat();
            ColgramNotificationPrefs.setSuppressInActiveChat(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
        } else if (position == ignoreSelfRow) {
            boolean next = !ColgramNotificationPrefs.isIgnoreSelfActions();
            ColgramNotificationPrefs.setIgnoreSelfActions(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
        } else if (position == groupNotificationsRow) {
            boolean next = !ColgramNotificationPrefs.isGroupNotifications();
            ColgramNotificationPrefs.setGroupNotifications(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
        } else if (position == cooldownRow) {
            showCooldownPicker();
        } else if (position == quietEnabledRow) {
            boolean next = !ColgramNotificationPrefs.isQuietHoursEnabled();
            ColgramNotificationPrefs.setQuietHoursEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            refreshAll();
        } else if (position == quietStartRow) {
            showQuietHourPicker(true);
        } else if (position == quietEndRow) {
            showQuietHourPicker(false);
        } else if (position == quietBehaviorRow) {
            showQuietBehaviorPicker();
        } else if (position == testNotificationRow) {
            boolean sent = ColgramNotificationCenter.sendTestNotification(act);
            if (sent) {
                showBulletin(R.drawable.msg_notifications, "Тестовое уведомление отправлено");
            } else {
                requestOrOpenAndroidNotificationPermission();
            }
        } else if (position == systemChannelsRow) {
            if (!ColgramNotificationCenter.openSystemNotificationSettings(act)) {
                showBulletin(R.drawable.msg_info, "Не удалось открыть системные каналы Android");
            }
        } else if (position == telegramNotificationsRow) {
            presentFragment(new NotificationsSettingsActivity());
        } else if (position == antiSpamRow) {
            presentFragment(new ColgramAntiSpamActivity());
        } else if (position == resetRow) {
            showResetConfirmSheet();
        }
    }

    private void toggleCategory(View view, int category) {
        boolean next = !ColgramNotificationPrefs.isCategoryEnabled(category);
        ColgramNotificationPrefs.setCategoryEnabled(category, next);
        if (view instanceof TextCheckCell) {
            ((TextCheckCell) view).setChecked(next);
        }
        if (listAdapter != null) {
            listAdapter.notifyItemChanged(heroRow);
        }
    }

    private void showDisplayStylePicker() {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        int cur = ColgramNotificationPrefs.getDisplayStyle();
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(3);
        items.add(new ColgramUiKit.ChoiceItem(
                "Всплывающие",
                "Баннер поверх экрана (IMPORTANCE_HIGH)",
                R.drawable.msg_notifications, ColgramMenuChrome.COLOR_CRIMSON,
                cur == ColgramNotificationPrefs.STYLE_HEADS_UP, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Обычные",
                "В шторке со звуком/вибрацией (IMPORTANCE_DEFAULT)",
                R.drawable.msg_unmute, ColgramMenuChrome.COLOR_BLUE,
                cur == ColgramNotificationPrefs.STYLE_DEFAULT, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Тихие",
                "Без звука и вибрации, только значок (IMPORTANCE_LOW)",
                R.drawable.msg_mute, ColgramMenuChrome.COLOR_SLATE,
                cur == ColgramNotificationPrefs.STYLE_SILENT, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_notifications,
                "Стиль показа уведомлений",
                "Переключение сразу меняет системный канал Android 8–16",
                items,
                which -> {
                    ColgramNotificationPrefs.setDisplayStyle(which);
                    refreshAll();
                }
        );
    }

    private void showVibrationPicker() {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        int cur = ColgramNotificationPrefs.getVibrationMode();
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(4);
        items.add(new ColgramUiKit.ChoiceItem(
                "Выкл", "Без вибрации", R.drawable.msg_mute, ColgramMenuChrome.COLOR_SLATE,
                cur == ColgramNotificationPrefs.VIBRATION_OFF, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Короткая", "Один короткий импульс (120 мс)", R.drawable.msg_notifications, ColgramMenuChrome.COLOR_BLUE,
                cur == ColgramNotificationPrefs.VIBRATION_SHORT, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Двойная", "Два отчётливых импульса", R.drawable.msg_notifications, ColgramMenuChrome.COLOR_VIOLET,
                cur == ColgramNotificationPrefs.VIBRATION_DOUBLE, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Длинная", "Продолжительная вибрация (380 мс)", R.drawable.msg_notifications, ColgramMenuChrome.COLOR_AMBER,
                cur == ColgramNotificationPrefs.VIBRATION_LONG, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_notifications,
                "Режим вибрации",
                null,
                items,
                which -> {
                    ColgramNotificationPrefs.setVibrationMode(which);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(vibrationModeRow);
                    }
                }
        );
    }

    private void showLockscreenPicker() {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        int cur = ColgramNotificationPrefs.getLockscreenMode();
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(3);
        items.add(new ColgramUiKit.ChoiceItem(
                "Полный текст",
                "Показывать заголовок и текст на экране блокировки",
                R.drawable.msg_viewchats, ColgramMenuChrome.COLOR_BLUE,
                cur == ColgramNotificationPrefs.LOCKSCREEN_FULL, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Только заголовок",
                "Скрывать текст сообщений на заблокированном экране",
                R.drawable.msg_secret, ColgramMenuChrome.COLOR_EMERALD,
                cur == ColgramNotificationPrefs.LOCKSCREEN_TITLE_ONLY, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Скрыть",
                "Не показывать уведомления Colgram на экране блокировки",
                R.drawable.msg_stealth_locked, ColgramMenuChrome.COLOR_CRIMSON,
                cur == ColgramNotificationPrefs.LOCKSCREEN_HIDDEN, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_secret,
                "Приватность на экране блокировки",
                null,
                items,
                which -> {
                    ColgramNotificationPrefs.setLockscreenMode(which);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(lockscreenModeRow);
                    }
                }
        );
    }

    private void showChatScopePicker() {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        int cur = ColgramNotificationPrefs.getChatScope();
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(3);
        items.add(new ColgramUiKit.ChoiceItem(
                "Только ЛС",
                "Только личные диалоги 1-на-1",
                R.drawable.msg_secret, ColgramMenuChrome.COLOR_BLUE,
                cur == ColgramNotificationPrefs.CHAT_SCOPE_DM_ONLY, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "ЛС и группы",
                "Личные чаты и групповые беседы (без каналов)",
                R.drawable.msg_groups, ColgramMenuChrome.COLOR_TEAL,
                cur == ColgramNotificationPrefs.CHAT_SCOPE_DM_AND_GROUPS, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Все чаты",
                "Личные чаты, группы и каналы",
                R.drawable.msg_channel, ColgramMenuChrome.COLOR_VIOLET,
                cur == ColgramNotificationPrefs.CHAT_SCOPE_ALL, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_groups,
                "Область чатов для событий сообщений",
                "Применяется к уведомлениям об удалённых и изменённых сообщениях",
                items,
                which -> {
                    ColgramNotificationPrefs.setChatScope(which);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(heroRow);
                        listAdapter.notifyItemChanged(chatScopeRow);
                    }
                }
        );
    }

    private void showCooldownPicker() {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        int[] choices = ColgramNotificationPrefs.COOLDOWN_CHOICES;
        int cur = ColgramNotificationPrefs.getCooldownSeconds();
        String[] labels = new String[choices.length];
        int selected = -1;
        for (int i = 0; i < choices.length; i++) {
            labels[i] = ColgramNotificationPrefs.getCooldownLabel(choices[i]);
            if (choices[i] == cur) {
                selected = i;
            }
        }
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_speed,
                "Анти-спам задержка на категорию",
                "Минимальный интервал между повторными уведомлениями одной категории",
                labels,
                selected,
                which -> {
                    ColgramNotificationPrefs.setCooldownSeconds(choices[which]);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(cooldownRow);
                    }
                }
        );
    }

    private void showQuietHourPicker(boolean isStart) {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        int cur = isStart
                ? ColgramNotificationPrefs.getQuietStartHour()
                : ColgramNotificationPrefs.getQuietEndHour();
        String[] hours = new String[24];
        for (int h = 0; h < 24; h++) {
            hours[h] = ColgramNotificationPrefs.formatHour(h);
        }
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_stories_timer,
                isStart ? "Начало тихих часов" : "Конец тихих часов",
                "Поддерживается переход через полночь (например, 23:00–08:00)",
                hours,
                cur,
                which -> {
                    if (isStart) {
                        ColgramNotificationPrefs.setQuietStartHour(which);
                    } else {
                        ColgramNotificationPrefs.setQuietEndHour(which);
                    }
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(heroRow);
                        listAdapter.notifyItemChanged(isStart ? quietStartRow : quietEndRow);
                    }
                }
        );
    }

    private void showQuietBehaviorPicker() {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        boolean suppress = ColgramNotificationPrefs.isQuietSuppressCompletely();
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(2);
        items.add(new ColgramUiKit.ChoiceItem(
                "Тихий режим",
                "Уведомления приходят без звука, вибрации и всплытия",
                R.drawable.msg_mute, ColgramMenuChrome.COLOR_INDIGO,
                !suppress, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Полностью отключать",
                "События Colgram не выводятся во время тихих часов",
                R.drawable.msg_block, ColgramMenuChrome.COLOR_CRIMSON,
                suppress, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_stories_timer,
                "Поведение в тихие часы",
                null,
                items,
                which -> {
                    ColgramNotificationPrefs.setQuietSuppressCompletely(which == 1);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(quietBehaviorRow);
                    }
                }
        );
    }

    private void showResetConfirmSheet() {
        if (!canOpenSheet()) return;
        Activity act = getParentActivity();
        ColgramUiKit.showConfirmSheet(
                act,
                resourceProvider,
                R.drawable.msg_reset,
                "Сбросить настройки уведомлений?",
                "Все категории, стиль показа, фильтры чатов, задержка и тихие часы вернутся к значениям по умолчанию.",
                "Сбросить",
                true,
                () -> {
                    ColgramNotificationPrefs.resetToDefaults();
                    refreshAll();
                    showBulletin(R.drawable.msg_reset, "Настройки уведомлений Colgram сброшены");
                },
                "Отмена",
                null
        );
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {

        private final Context context;

        ListAdapter(Context context) {
            this.context = context;
            setHasStableIds(true);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getItemCount() {
            return rowCount;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int p = holder.getAdapterPosition();
            return p != heroRow
                    && p != mainHeaderRow && p != mainInfoRow
                    && p != categoriesHeaderRow && p != categoriesSectionRow
                    && p != styleHeaderRow && p != styleSectionRow
                    && p != filtersHeaderRow && p != filtersSectionRow
                    && p != quietHeaderRow && p != quietInfoRow
                    && p != toolsHeaderRow && p != toolsSectionRow;
        }

        @Override
        public int getItemViewType(int position) {
            if (position == heroRow) {
                return VIEW_TYPE_HERO;
            }
            if (position == mainHeaderRow || position == categoriesHeaderRow
                    || position == styleHeaderRow || position == filtersHeaderRow
                    || position == quietHeaderRow || position == toolsHeaderRow) {
                return VIEW_TYPE_HEADER;
            }
            if (position == permissionRow) {
                return VIEW_TYPE_DETAIL;
            }
            if (position == mainInfoRow || position == quietInfoRow) {
                return VIEW_TYPE_INFO;
            }
            if (position == categoriesSectionRow || position == styleSectionRow
                    || position == filtersSectionRow || position == toolsSectionRow) {
                return VIEW_TYPE_SHADOW;
            }
            if (position == masterEnabledRow
                    || position == catDeletedRow || position == catEditedRow
                    || position == catDefenderRow || position == catBypassRow
                    || position == catColemailerRow || position == catStorageRow
                    || position == catOtaRow || position == defenderCriticalOnlyRow
                    || position == soundEnabledRow || position == showPreviewRow
                    || position == ignoreMutedRow || position == suppressActiveChatRow
                    || position == ignoreSelfRow || position == groupNotificationsRow
                    || position == quietEnabledRow) {
                return VIEW_TYPE_CHECK;
            }
            return VIEW_TYPE_SETTING;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case VIEW_TYPE_HERO:
                    view = new ColgramMenuChrome.HeroBannerCell(context);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
                case VIEW_TYPE_HEADER:
                    view = new HeaderCell(context, resourceProvider);
                    break;
                case VIEW_TYPE_CHECK:
                    view = new TextCheckCell(context, resourceProvider);
                    break;
                case VIEW_TYPE_DETAIL:
                    view = new TextDetailSettingsCell(context);
                    break;
                case VIEW_TYPE_INFO:
                    view = new TextInfoPrivacyCell(context, resourceProvider);
                    break;
                case VIEW_TYPE_SHADOW:
                    view = new ShadowSectionCell(context, resourceProvider);
                    break;
                case VIEW_TYPE_SETTING:
                default:
                    view = new TextSettingsCell(context, resourceProvider);
                    break;
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            int viewType = holder.getItemViewType();
            boolean masterOn = ColgramNotificationPrefs.isMasterEnabled();
            boolean quietOn = ColgramNotificationPrefs.isQuietHoursEnabled();
            boolean styleSilent = ColgramNotificationPrefs.getDisplayStyle() == ColgramNotificationPrefs.STYLE_SILENT;

            holder.itemView.setAlpha(1f);

            if (viewType == VIEW_TYPE_HERO) {
                boolean hasPerm = ColgramNotificationCenter.hasPostNotificationsPermission(context);
                boolean sysEnabled = ColgramNotificationCenter.areAndroidNotificationsEnabled(context);
                boolean androidReady = hasPerm && sysEnabled;
                ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                int accent = !masterOn
                        ? ColgramMenuChrome.COLOR_SLATE
                        : (androidReady ? ColgramMenuChrome.COLOR_BLUE : ColgramMenuChrome.COLOR_AMBER);
                String pill = !masterOn ? "ВЫКЛ" : (androidReady ? "АКТИВНЫ" : "НУЖНЫ ПРАВА");
                String quietChip = quietOn
                        ? ("Тихие: " + ColgramNotificationPrefs.formatHour(ColgramNotificationPrefs.getQuietStartHour())
                                + "–" + ColgramNotificationPrefs.formatHour(ColgramNotificationPrefs.getQuietEndHour()))
                        : "Тихие: выкл";
                hero.bind(
                        R.drawable.msg_notifications,
                        accent,
                        "Уведомления Colgram",
                        "Локальный центр событий, стилей и приватности",
                        pill,
                        ColgramNotificationPrefs.getEnabledCategoryCount() + "/" + ColgramNotificationPrefs.TOTAL_CATEGORIES + " категорий",
                        ColgramNotificationPrefs.getDisplayStyleLabel(ColgramNotificationPrefs.getDisplayStyle()),
                        ColgramNotificationPrefs.getChatScopeLabel(ColgramNotificationPrefs.getChatScope()),
                        quietChip
                );
                return;
            }

            if (viewType == VIEW_TYPE_HEADER) {
                HeaderCell cell = (HeaderCell) holder.itemView;
                if (position == mainHeaderRow) {
                    cell.setText("Основные настройки");
                    ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_BLUE, 0xFF60A5FA);
                } else if (position == categoriesHeaderRow) {
                    cell.setText("Категории событий");
                    ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_EMERALD, 0xFF34D399);
                } else if (position == styleHeaderRow) {
                    cell.setText("Стиль, звук и приватность");
                    ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_VIOLET, 0xFFA78BFA);
                } else if (position == filtersHeaderRow) {
                    cell.setText("Фильтры чатов и анти-спам");
                    ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_CYAN, 0xFF22D3EE);
                } else if (position == quietHeaderRow) {
                    cell.setText("Тихие часы");
                    ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_INDIGO, 0xFF818CF8);
                } else if (position == toolsHeaderRow) {
                    cell.setText("Инструменты и Telegram");
                    ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_AMBER, 0xFFFBBF24);
                }
                return;
            }

            if (viewType == VIEW_TYPE_INFO) {
                TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                if (position == mainInfoRow) {
                    cell.setText("Все уведомления Colgram формируются локально на устройстве без сторонних серверов и телеметрии.");
                } else if (position == quietInfoRow) {
                    cell.setText("В тихие часы уведомления автоматически переводятся в тихий режим или полностью отключаются. Поддерживается переход через полночь.");
                }
                return;
            }

            if (viewType == VIEW_TYPE_SHADOW) {
                return;
            }

            // Visual affordance for dependent controls without locking user out of pre-configuration
            boolean isCoreOrTool = position == permissionRow || position == masterEnabledRow
                    || position == testNotificationRow || position == systemChannelsRow
                    || position == telegramNotificationsRow || position == antiSpamRow || position == resetRow;
            float alpha = 1f;
            if (!masterOn && !isCoreOrTool) {
                alpha = 0.56f;
            } else if (position == defenderCriticalOnlyRow
                    && !ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_DEFENDER)) {
                alpha = 0.58f;
            } else if (styleSilent && (position == soundEnabledRow || position == vibrationModeRow)) {
                alpha = 0.58f;
            } else if (!quietOn && (position == quietStartRow || position == quietEndRow || position == quietBehaviorRow)) {
                alpha = 0.58f;
            }
            holder.itemView.setAlpha(alpha);

            if (viewType == VIEW_TYPE_DETAIL && position == permissionRow) {
                boolean hasPerm = ColgramNotificationCenter.hasPostNotificationsPermission(context);
                boolean sysEnabled = ColgramNotificationCenter.areAndroidNotificationsEnabled(context);
                boolean androidReady = hasPerm && sysEnabled;
                TextDetailSettingsCell cell = (TextDetailSettingsCell) holder.itemView;
                String statusText;
                int iconColor;
                if (!hasPerm) {
                    statusText = "Не выдано (Android 13+) — нажмите, чтобы запросить";
                    iconColor = ColgramMenuChrome.COLOR_CRIMSON;
                } else if (!sysEnabled) {
                    statusText = "Отключено в системе Android — нажмите для настроек";
                    iconColor = ColgramMenuChrome.COLOR_AMBER;
                } else {
                    statusText = "Разрешено в Android — нажмите для системных настроек";
                    iconColor = ColgramMenuChrome.COLOR_EMERALD;
                }
                ColgramMenuChrome.applyDetailIcon(
                        cell,
                        "Статус разрешения Android",
                        statusText,
                        androidReady ? R.drawable.msg_check_s : R.drawable.msg_notifications,
                        iconColor,
                        true
                );
                return;
            }

            if (viewType == VIEW_TYPE_CHECK) {
                TextCheckCell cell = (TextCheckCell) holder.itemView;
                if (position == masterEnabledRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_notifications);
                    cell.setTextAndCheck("Уведомления от Colgram", masterOn, false);
                } else if (position == catDeletedRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_delete);
                    cell.setTextAndCheck("Удалённые сообщения", ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_DELETED), true);
                } else if (position == catEditedRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_edit);
                    cell.setTextAndCheck("Изменённые сообщения", ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_EDITED), true);
                } else if (position == catDefenderRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);
                    cell.setTextAndCheck("Бот-защитник Colgram", ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_DEFENDER), true);
                } else if (position == catBypassRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_CYAN, R.drawable.msg_online);
                    cell.setTextAndCheck("Обход сети и маршруты", ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_BYPASS), true);
                } else if (position == catColemailerRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_VIOLET, R.drawable.msg_bots);
                    cell.setTextAndCheck("Рассыльщик Colemailer", ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_COLEMAILER), true);
                } else if (position == catStorageRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_TEAL, R.drawable.msg_filled_storageusage);
                    cell.setTextAndCheck("Хранилище и автоочистка", ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_STORAGE), true);
                } else if (position == catOtaRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_download);
                    cell.setTextAndCheck("Обновления Colgram (OTA)", ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_OTA), true);
                } else if (position == defenderCriticalOnlyRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_ROSE, R.drawable.outline_shield_check);
                    cell.setColgramWrapTitle(true);
                    cell.setTextAndCheck("Защитник: только критичные", ColgramNotificationPrefs.isDefenderCriticalOnly(), false);
                } else if (position == soundEnabledRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_unmute);
                    cell.setTextAndCheck("Звук", ColgramNotificationPrefs.isSoundEnabled(), true);
                } else if (position == showPreviewRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_viewchats);
                    cell.setColgramWrapTitle(true);
                    cell.setTextAndCheck("Показывать текст сообщений", ColgramNotificationPrefs.isShowContentPreview(), false);
                } else if (position == ignoreMutedRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_SLATE, R.drawable.msg_mute);
                    cell.setTextAndCheck("Игнорировать заглушённые", ColgramNotificationPrefs.isIgnoreMutedChats(), true);
                } else if (position == suppressActiveChatRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_CYAN, R.drawable.msg_viewchats);
                    cell.setTextAndCheck("Скрывать в открытом чате", ColgramNotificationPrefs.isSuppressInActiveChat(), true);
                } else if (position == ignoreSelfRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_block);
                    cell.setTextAndCheck("Игнорировать свои действия", ColgramNotificationPrefs.isIgnoreSelfActions(), true);
                } else if (position == groupNotificationsRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_TEAL, R.drawable.msg_folders);
                    cell.setTextAndCheck("Группировать уведомления", ColgramNotificationPrefs.isGroupNotifications(), true);
                } else if (position == quietEnabledRow) {
                    ColgramMenuChrome.applyCheckIcon(cell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_stories_timer);
                    cell.setTextAndCheck("Включить тихие часы", quietOn, true);
                }
                return;
            }

            if (viewType == VIEW_TYPE_SETTING) {
                TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                if (position == displayStyleRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_notifications, ColgramMenuChrome.COLOR_VIOLET);
                    cell.setTextAndValue("Стиль показа",
                            ColgramNotificationPrefs.getDisplayStyleLabel(ColgramNotificationPrefs.getDisplayStyle()), true);
                } else if (position == vibrationModeRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_notifications, ColgramMenuChrome.COLOR_AMBER);
                    cell.setTextAndValue("Вибрация",
                            ColgramNotificationPrefs.getVibrationLabel(ColgramNotificationPrefs.getVibrationMode()), true);
                } else if (position == lockscreenModeRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_secret, ColgramMenuChrome.COLOR_CRIMSON);
                    cell.setTextAndValue("Экран блокировки",
                            ColgramNotificationPrefs.getLockscreenLabel(ColgramNotificationPrefs.getLockscreenMode()), true);
                } else if (position == chatScopeRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_groups, ColgramMenuChrome.COLOR_CYAN);
                    cell.setTextAndValue("Область чатов",
                            ColgramNotificationPrefs.getChatScopeLabel(ColgramNotificationPrefs.getChatScope()), true);
                } else if (position == cooldownRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_speed, ColgramMenuChrome.COLOR_AMBER);
                    cell.setTextAndValue("Анти-спам задержка",
                            ColgramNotificationPrefs.getCooldownLabel(ColgramNotificationPrefs.getCooldownSeconds()), false);
                } else if (position == quietStartRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_stories_timer, ColgramMenuChrome.COLOR_INDIGO);
                    cell.setTextAndValue("Начало",
                            ColgramNotificationPrefs.formatHour(ColgramNotificationPrefs.getQuietStartHour()), true);
                } else if (position == quietEndRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_stories_timer, ColgramMenuChrome.COLOR_BLUE);
                    cell.setTextAndValue("Конец",
                            ColgramNotificationPrefs.formatHour(ColgramNotificationPrefs.getQuietEndHour()), true);
                } else if (position == quietBehaviorRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_mute, ColgramMenuChrome.COLOR_SLATE);
                    cell.setTextAndValue("Поведение",
                            ColgramNotificationPrefs.isQuietSuppressCompletely() ? "Полностью отключать" : "Тихий режим", false);
                } else if (position == testNotificationRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_notifications, ColgramMenuChrome.COLOR_EMERALD);
                    cell.setTextAndValue("Отправить тестовое уведомление", "Тест", true);
                } else if (position == systemChannelsRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_settings, ColgramMenuChrome.COLOR_BLUE);
                    cell.setTextAndValue("Системные каналы Android", "Открыть", true);
                } else if (position == telegramNotificationsRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_unmute, ColgramMenuChrome.COLOR_CYAN);
                    cell.setTextAndValue("Уведомления Telegram", "Настройки", true);
                } else if (position == antiSpamRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_block, ColgramMenuChrome.COLOR_VIOLET);
                    cell.setTextAndValue("Фильтр рекламы", "Антиспам", true);
                } else if (position == resetRow) {
                    ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_reset, ColgramMenuChrome.COLOR_CRIMSON);
                    cell.setTextAndValue("Сбросить настройки уведомлений", "Сброс", false);
                }
            }
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> list = new ArrayList<>();
        ThemeDescription.ThemeDescriptionDelegate delegate = () -> {
            ColgramMenuChrome.styleActionBar(actionBar);
            if (listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    }
                }
            }
        };

        list.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, delegate, Theme.key_windowBackgroundGray));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, null, Theme.key_actionBarDefault));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR,
                null, null, null, null, Theme.key_actionBarDefaultIcon));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR,
                null, null, null, null, Theme.key_actionBarDefaultTitle));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR,
                null, null, null, null, Theme.key_actionBarDefaultSelector));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR,
                null, null, null, null, Theme.key_listSelector));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{HeaderCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlueHeader));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrack));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrackChecked));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteValueText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextDetailSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextDetailSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText2));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextInfoPrivacyCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText4));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR,
                new Class[]{View.class}, Theme.dividerPaint, null, null, Theme.key_divider));
        return list;
    }
}

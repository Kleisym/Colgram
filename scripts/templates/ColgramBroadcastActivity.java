package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramColemailerEngine;
import org.colgram.core.ColgramConfig;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ColgramNativeColemailerBridge;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * ColgramBroadcastActivity — Flagship Folder Broadcaster UI for Colgram:
 *   - Hero banner & live progress bar with Pause / Resume / Stop
 *   - Master switches: Broadcaster ON/OFF & opt-in Saved-Messages `!инструкция` commands (OFF by default)
 *   - Multi-folder picker with live resolved recipient count + per-chat Include/Exclude sheet
 *   - Recipient filter switches (muted, bots, archived, read-only channels, DMs only, groups only)
 *   - Anti-flood pacing (min..max jitter sec, batch size & pause, auto-repeat interval)
 *   - Message template editor ({name}, {first_name}, {username}, {time}) + SAF media picker + Dry-Run
 *   - Live per-chat delivery log (sent / FloodWait / failed / skipped)
 */
public class ColgramBroadcastActivity extends BaseFragment {

    private static final int MENU_START = 1;
    private static final int MENU_HELP = 2;
    private static final int REQ_PICK_MEDIA = 4912;
    private static final long MAX_MEDIA_COPY_BYTES = 50L * 1024L * 1024L;

    private static final int ROW_HERO = 0;
    private static final int ROW_PROGRESS = 1;
    private static final int ROW_HEADER = 2;
    private static final int ROW_CHECK = 3;
    private static final int ROW_ACTION = 4;
    private static final int ROW_DETAIL = 5;
    private static final int ROW_INFO = 6;
    private static final int ROW_SHADOW = 7;

    private static final int ACT_NONE = 0;
    private static final int ACT_TOGGLE_ENABLED = 1;
    private static final int ACT_TOGGLE_COMMANDS = 2;
    private static final int ACT_SHOW_HELP = 3;
    private static final int ACT_START_RUN = 4;
    private static final int ACT_PAUSE_RESUME = 5;
    private static final int ACT_STOP_RUN = 6;
    private static final int ACT_TOGGLE_FOLDER = 7;
    private static final int ACT_INCLUDE_EXCLUDE = 8;
    private static final int ACT_FILTER_MUTED = 9;
    private static final int ACT_FILTER_BOTS = 10;
    private static final int ACT_FILTER_ARCHIVED = 11;
    private static final int ACT_FILTER_READONLY = 12;
    private static final int ACT_FILTER_DMS = 13;
    private static final int ACT_FILTER_GROUPS = 14;
    private static final int ACT_EDIT_JITTER = 15;
    private static final int ACT_EDIT_BATCH = 16;
    private static final int ACT_EDIT_REPEAT = 17;
    private static final int ACT_EDIT_TEMPLATE = 18;
    private static final int ACT_PICK_MEDIA = 19;
    private static final int ACT_DRY_RUN = 20;
    private static final int ACT_CLEAR_LOG = 21;
    private static final int ACT_RESET_ALL = 22;

    private static final class Row {
        final int viewType;
        final String title;
        final String value;
        final boolean checked;
        final int actionId;
        final int iconRes;
        final int iconColor;
        final int folderId;
        final String folderName;

        Row(int viewType, String title, String value, boolean checked, int actionId,
            int iconRes, int iconColor) {
            this(viewType, title, value, checked, actionId, iconRes, iconColor, 0, null);
        }

        Row(int viewType, String title, String value, boolean checked, int actionId,
            int iconRes, int iconColor, int folderId, String folderName) {
            this.viewType = viewType;
            this.title = title;
            this.value = value;
            this.checked = checked;
            this.actionId = actionId;
            this.iconRes = iconRes;
            this.iconColor = iconColor;
            this.folderId = folderId;
            this.folderName = folderName;
        }
    }

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private final List<Row> rows = new ArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;

    private List<ColgramNativeColemailerBridge.FolderInfo> cachedFolders = new ArrayList<>();
    private int cachedResolvedCount = 0;

    public ColgramBroadcastActivity() {
        super();
    }

    private boolean safeExecute(Runnable task) {
        if (destroyed || executor.isShutdown()) {
            return false;
        }
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private ColgramColemailerEngine.BroadcastCampaign activeCampaign() {
        return ColgramColemailerEngine.getInstance().getOrCreateDefaultCampaign(currentAccount);
    }

    @Override
    public View createView(Context context) {
        ColgramConfig.init(context);

        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Рассыльщик по папкам");
        ColgramMenuChrome.styleActionBar(actionBar);

        ActionBarMenu menu = actionBar.createMenu();
        menu.addItem(MENU_START, R.drawable.msg_send).setContentDescription("Запустить рассылку");
        menu.addItem(MENU_HELP, R.drawable.msg_info).setContentDescription("Инструкция команд");

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_START) {
                    confirmAndStartRun();
                } else if (id == MENU_HELP) {
                    showCommandsHelpSheet();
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
        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);

        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) return;
            handleRowClick(view, rows.get(position));
        });

        ColgramNativeColemailerBridge.setRunProgressListener(() -> {
            if (!destroyed) {
                rebuildRows();
            }
        });

        refreshFoldersAndCount();
        return fragmentView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        ColgramNativeColemailerBridge.setRunProgressListener(null);
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onFragmentDestroy();
    }

    private void refreshFoldersAndCount() {
        if (destroyed) return;
        cachedFolders = ColgramNativeColemailerBridge.listAvailableFolders(currentAccount);
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        cachedResolvedCount = ColgramNativeColemailerBridge.resolveCampaignCandidates(currentAccount, camp).size();
        rebuildRows();
    }

    private void handleRowClick(View view, Row row) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        switch (row.actionId) {
            case ACT_TOGGLE_ENABLED: {
                boolean next = !ColgramConfig.isBroadcasterEnabled();
                ColgramConfig.setBroadcasterEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                if (next) {
                    ColgramNativeColemailerBridge.rescheduleScheduler();
                } else {
                    ColgramNativeColemailerBridge.stopScheduler();
                }
                rebuildRows();
                break;
            }
            case ACT_TOGGLE_COMMANDS: {
                boolean next = !ColgramConfig.isColemailerCommandsEnabled();
                ColgramConfig.setColemailerCommandsEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                ColgramUiKit.showNotice(this, R.drawable.msg_bots,
                        next ? "Команды !инструкция включены (только «Избранное»)"
                                : "Команды !инструкция отключены", false);
                rebuildRows();
                break;
            }
            case ACT_SHOW_HELP:
                showCommandsHelpSheet();
                break;
            case ACT_START_RUN:
                confirmAndStartRun();
                break;
            case ACT_PAUSE_RESUME: {
                ColgramNativeColemailerBridge.RunSnapshot snap = ColgramNativeColemailerBridge.getRunSnapshot();
                if (snap.running) {
                    if (snap.paused) {
                        ColgramNativeColemailerBridge.resumeActiveRun();
                        ColgramUiKit.showNotice(this, R.drawable.msg_send, "Рассылка возобновлена", false);
                    } else {
                        ColgramNativeColemailerBridge.pauseActiveRun();
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Рассылка на паузе", false);
                    }
                    rebuildRows();
                }
                break;
            }
            case ACT_STOP_RUN:
                ColgramNativeColemailerBridge.stopActiveRun();
                ColgramUiKit.showNotice(this, R.drawable.msg_delete, "Рассылка остановлена", false);
                rebuildRows();
                break;
            case ACT_TOGGLE_FOLDER: {
                if (row.folderId != 0) {
                    boolean hadId = camp.folderIds.contains(row.folderId);
                    boolean hadName = row.folderName != null && camp.folderNames.contains(row.folderName);
                    if (hadId || hadName) {
                        camp.folderIds.remove(row.folderId);
                        if (row.folderName != null) camp.folderNames.remove(row.folderName);
                    } else {
                        camp.folderIds.add(row.folderId);
                        if (row.folderName != null) camp.folderNames.add(row.folderName);
                    }
                    camp.folderName = camp.folderNames.isEmpty() ? "" : camp.folderNames.iterator().next();
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                }
                break;
            }
            case ACT_INCLUDE_EXCLUDE:
                showIncludeExcludeSheet();
                break;
            case ACT_FILTER_MUTED:
                toggleFilterFlag(ColgramColemailerEngine.FILTER_SKIP_MUTED);
                break;
            case ACT_FILTER_BOTS:
                toggleFilterFlag(ColgramColemailerEngine.FILTER_SKIP_BOTS);
                break;
            case ACT_FILTER_ARCHIVED:
                toggleFilterFlag(ColgramColemailerEngine.FILTER_SKIP_ARCHIVED);
                break;
            case ACT_FILTER_READONLY:
                toggleFilterFlag(ColgramColemailerEngine.FILTER_SKIP_READONLY_CHANNELS);
                break;
            case ACT_FILTER_DMS:
                toggleFilterFlag(ColgramColemailerEngine.FILTER_DMS_ONLY);
                break;
            case ACT_FILTER_GROUPS:
                toggleFilterFlag(ColgramColemailerEngine.FILTER_GROUPS_ONLY);
                break;
            case ACT_EDIT_JITTER:
                showJitterEditorSheet();
                break;
            case ACT_EDIT_BATCH:
                showBatchEditorSheet();
                break;
            case ACT_EDIT_REPEAT:
                showRepeatEditorSheet();
                break;
            case ACT_EDIT_TEMPLATE:
                showTemplateEditorSheet();
                break;
            case ACT_PICK_MEDIA:
                showMediaActionSheet();
                break;
            case ACT_DRY_RUN:
                showDryRunSheet();
                break;
            case ACT_CLEAR_LOG:
                engine.clearDeliveryLog();
                ColgramUiKit.showNotice(this, R.drawable.msg_clearcache, "Журнал доставки очищен", false);
                rebuildRows();
                break;
            case ACT_RESET_ALL:
                confirmResetAll();
                break;
            default:
                break;
        }
    }

    private void toggleFilterFlag(int flag) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        camp.filterFlags ^= flag;
        if (flag == ColgramColemailerEngine.FILTER_DMS_ONLY
                && (camp.filterFlags & ColgramColemailerEngine.FILTER_DMS_ONLY) != 0) {
            camp.filterFlags &= ~ColgramColemailerEngine.FILTER_GROUPS_ONLY;
        } else if (flag == ColgramColemailerEngine.FILTER_GROUPS_ONLY
                && (camp.filterFlags & ColgramColemailerEngine.FILTER_GROUPS_ONLY) != 0) {
            camp.filterFlags &= ~ColgramColemailerEngine.FILTER_DMS_ONLY;
        }
        engine.addOrUpdateCampaign(camp);
        refreshFoldersAndCount();
    }

    private void confirmAndStartRun() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        if (TextUtils.isEmpty(camp.text) && TextUtils.isEmpty(camp.mediaPath)) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Сначала задайте текст или медиа-вложение", true);
            showTemplateEditorSheet();
            return;
        }
        List<ColgramColemailerEngine.DialogCandidate> targets =
                ColgramNativeColemailerBridge.resolveCampaignCandidates(currentAccount, camp);
        if (targets.isEmpty()) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Нет получателей: выберите папки или чаты", true);
            return;
        }
        String summary = "Получателей: " + targets.size()
                + "\nПауза между чатами: " + camp.minDelaySec + "–" + camp.maxDelaySec + " сек"
                + "\nПачка: " + camp.batchSize + " чатов (пауза " + camp.batchPauseSec + " сек)"
                + (TextUtils.isEmpty(camp.mediaPath) ? "" : "\nВложение: " + new File(camp.mediaPath).getName());
        ColgramUiKit.showConfirmSheet(
                act,
                resourceProvider,
                R.drawable.msg_send,
                "Запустить рассылку?",
                summary,
                "Запустить (" + targets.size() + ")",
                false,
                () -> {
                    ColgramConfig.setBroadcasterEnabled(true);
                    int n = ColgramNativeColemailerBridge.startFolderBroadcastRun(currentAccount, camp.name);
                    if (n > 0) {
                        ColgramUiKit.showNotice(this, R.drawable.msg_send,
                                "Рассылка запущена · получателей: " + n, false);
                    }
                    rebuildRows();
                },
                LocaleController.getString(R.string.Cancel),
                null
        );
    }

    private void showCommandsHelpSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final String guide = ColgramColemailerEngine.formatBangInstructionText();
        ColgramUiKit.showInfoSheet(
                act,
                resourceProvider,
                R.drawable.msg_bots,
                "Команды !инструкция (Избранное)",
                guide,
                "Копировать",
                () -> {
                    AndroidUtilities.addToClipboard(guide);
                    ColgramUiKit.showNotice(this, R.drawable.msg_copy, "Инструкция скопирована", false);
                },
                "Понятно",
                null,
                true
        );
    }

    private void showIncludeExcludeSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        List<ColgramColemailerEngine.DialogCandidate> all =
                ColgramNativeColemailerBridge.listAllSelectableDialogs(currentAccount);
        if (all.isEmpty()) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Список чатов пока пуст", false);
            return;
        }
        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);

        TextView hint = new TextView(act);
        hint.setText("Нажмите на чат, чтобы переключить: По умолчанию → + Включить → − Исключить");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        hint.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourceProvider));
        hint.setPadding(0, 0, 0, AndroidUtilities.dp(8));
        container.addView(hint);

        final java.util.LinkedHashSet<Long> draftInclude = new java.util.LinkedHashSet<>(camp.includeChatIds);
        final java.util.LinkedHashSet<Long> draftExclude = new java.util.LinkedHashSet<>(camp.excludeChatIds);

        int cap = Math.min(all.size(), 60);
        for (int i = 0; i < cap; i++) {
            final ColgramColemailerEngine.DialogCandidate c = all.get(i);
            final TextSettingsCell cell = new TextSettingsCell(act, resourceProvider);
            updateIncludeExcludeCell(cell, draftInclude, draftExclude, c, i + 1 < cap);
            cell.setOnClickListener(v -> {
                if (draftInclude.contains(c.dialogId)) {
                    draftInclude.remove(c.dialogId);
                    draftExclude.add(c.dialogId);
                } else if (draftExclude.contains(c.dialogId)) {
                    draftExclude.remove(c.dialogId);
                } else {
                    draftInclude.add(c.dialogId);
                }
                updateIncludeExcludeCell(cell, draftInclude, draftExclude, c, true);
            });
            container.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        ColgramUiKit.showCustomViewSheet(
                act,
                resourceProvider,
                R.drawable.msg_folders,
                "Включить / исключить чаты",
                "Точечные исключения и принудительное добавление поверх папок",
                container,
                "Сохранить",
                sheet -> {
                    camp.includeChatIds.clear();
                    camp.includeChatIds.addAll(draftInclude);
                    camp.excludeChatIds.clear();
                    camp.excludeChatIds.addAll(draftExclude);
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                    return true;
                },
                "Сбросить список",
                sheet -> {
                    draftInclude.clear();
                    draftExclude.clear();
                    camp.includeChatIds.clear();
                    camp.excludeChatIds.clear();
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                    return true;
                },
                LocaleController.getString(R.string.Cancel),
                true,
                false
        );
    }

    private static void updateIncludeExcludeCell(TextSettingsCell cell,
                                                 java.util.Set<Long> includeChatIds,
                                                 java.util.Set<Long> excludeChatIds,
                                                 ColgramColemailerEngine.DialogCandidate c,
                                                 boolean divider) {
        String badge;
        int color;
        if (includeChatIds.contains(c.dialogId)) {
            badge = "+ Включён";
            color = ColgramMenuChrome.COLOR_EMERALD;
        } else if (excludeChatIds.contains(c.dialogId)) {
            badge = "− Исключён";
            color = ColgramMenuChrome.COLOR_CRIMSON;
        } else {
            badge = c.isDm ? "ЛС" : "Группа";
            color = ColgramMenuChrome.COLOR_SLATE;
        }
        ColgramMenuChrome.applySettingIcon(cell, c.isDm ? R.drawable.msg_contacts : R.drawable.msg_groups, color);
        cell.setTextAndValue(c.title, badge, divider);
    }

    private void showJitterEditorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_settings,
                "Задержка между чатами (джиттер)",
                "Укажите диапазон в секундах (например: 3-8). Случайная пауза снижает риск FloodWait.",
                "мин-макс (сек), напр. 2-6",
                camp.minDelaySec + "-" + camp.maxDelaySec,
                InputType.TYPE_CLASS_TEXT,
                false,
                false,
                true,
                "Сохранить",
                raw -> {
                    ColgramColemailerEngine.BangCommand parsed =
                            ColgramColemailerEngine.parseBangCommand("!интервал " + (raw == null ? "" : raw));
                    if (parsed != null && parsed.valid) {
                        camp.minDelaySec = parsed.intA;
                        camp.maxDelaySec = parsed.intB;
                        ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                        rebuildRows();
                    } else {
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Формат: 2-6 (в секундах)", true);
                    }
                },
                null,
                null
        );
    }

    private void showBatchEditorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_settings,
                "Пачка и пауза (анти-флуд)",
                "Сколько чатов отправить подряд и сколько секунд отдохнуть после пачки (например: 10 30).",
                "размер_пачки пауза_сек",
                camp.batchSize + " " + camp.batchPauseSec,
                InputType.TYPE_CLASS_TEXT,
                false,
                false,
                true,
                "Сохранить",
                raw -> {
                    ColgramColemailerEngine.BangCommand parsed =
                            ColgramColemailerEngine.parseBangCommand("!пачка " + (raw == null ? "" : raw));
                    if (parsed != null && parsed.valid) {
                        camp.batchSize = parsed.intA;
                        camp.batchPauseSec = parsed.intB;
                        ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                        rebuildRows();
                    } else {
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Формат: 10 30", true);
                    }
                },
                null,
                null
        );
    }

    private void showRepeatEditorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_retry,
                "Автоповтор по расписанию (мин)",
                "0 = только ручной запуск кнопкой «Старт». Укажите минуты (например 60) для автоповтора.",
                "минут (0 = выкл)",
                String.valueOf(camp.repeatIntervalMin),
                InputType.TYPE_CLASS_NUMBER,
                false,
                false,
                true,
                "Сохранить",
                raw -> {
                    int mins = 0;
                    try {
                        mins = Math.max(0, Math.min(10080, Integer.parseInt(raw == null ? "0" : raw.trim())));
                    } catch (NumberFormatException ignored) {}
                    camp.repeatIntervalMin = mins;
                    if (mins > 0) {
                        camp.mode = ColgramColemailerEngine.MODE_INTERVAL;
                        camp.intervalSec = mins * 60L;
                        camp.enabled = true;
                        ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                        ColgramColemailerEngine.getInstance().armMissingBaselines(currentAccount, System.currentTimeMillis() / 1000L);
                        ColgramNativeColemailerBridge.rescheduleScheduler();
                    } else {
                        camp.enabled = false;
                        ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                        ColgramNativeColemailerBridge.rescheduleScheduler();
                    }
                    rebuildRows();
                },
                null,
                null
        );
    }

    private void showTemplateEditorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        String currentBody = camp.text;
        String btns = ColgramColemailerEngine.formatButtonsPreview(camp.getButtonsSnapshot());
        if (!btns.isEmpty()) {
            currentBody = currentBody + "\n\n" + btns;
        }
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_edit,
                "Шаблон сообщения",
                "Теги: {name}, {first_name}, {username}, {time}. Кнопки внизу: [Сайт](https://example.com)",
                "Привет, {first_name}! …",
                currentBody,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                false,
                false,
                false,
                "Сохранить",
                raw -> {
                    ColgramColemailerEngine.ParsedPost parsed =
                            ColgramColemailerEngine.extractButtonsFromPost(raw == null ? "" : raw);
                    camp.text = parsed.body;
                    camp.buttons.clear();
                    camp.buttons.addAll(parsed.buttons);
                    ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                    rebuildRows();
                },
                null,
                null
        );
    }

    private void showMediaActionSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        if (TextUtils.isEmpty(camp.mediaPath)) {
            openSafMediaPicker();
            return;
        }
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(2);
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать другой файл (SAF)", new File(camp.mediaPath).getName(), R.drawable.msg_filehq));
        items.add(ColgramUiKit.ChoiceItem.destructive("Убрать вложение", "Отправлять только текст", R.drawable.msg_delete));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_filehq,
                "Медиа-вложение",
                camp.mediaPath,
                items,
                idx -> {
                    if (idx == 0) {
                        openSafMediaPicker();
                    } else if (idx == 1) {
                        camp.mediaPath = "";
                        ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                        rebuildRows();
                    }
                }
        );
    }

    private void openSafMediaPicker() {
        if (getParentActivity() == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_PICK_MEDIA);
        } catch (Throwable t) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info,
                    "Не удалось открыть выбор файла: " + t.getMessage(), true);
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_PICK_MEDIA) {
            super.onActivityResultFragment(requestCode, resultCode, data);
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null || getParentActivity() == null) return;
        final Uri uri = data.getData();
        final Context appCtx = getParentActivity().getApplicationContext();
        safeExecute(() -> {
            String copiedPath = copyUriToStaging(appCtx, uri);
            mainHandler.post(() -> {
                if (destroyed) return;
                if (copiedPath == null) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info,
                            "Не удалось подготовить файл (лимит 50 МБ)", true);
                    return;
                }
                ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
                camp.mediaPath = copiedPath;
                ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                rebuildRows();
                ColgramUiKit.showNotice(this, R.drawable.msg_filehq,
                        "Вложение прикреплено: " + new File(copiedPath).getName(), false);
            });
        });
    }

    private static String copyUriToStaging(Context ctx, Uri uri) {
        try {
            String name = "media_file";
            try (Cursor c = ctx.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String dn = c.getString(0);
                    if (!TextUtils.isEmpty(dn)) name = dn;
                }
            } catch (Throwable ignored) {}
            name = name.replaceAll("[^a-zA-Z0-9._\\-а-яА-ЯёЁ]", "_");
            File dir = new File(ctx.getCacheDir(), "colgram_broadcast_media");
            if (!dir.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            File out = new File(dir, System.currentTimeMillis() + "_" + name);
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 FileOutputStream fos = new FileOutputStream(out)) {
                if (in == null) return null;
                byte[] buf = new byte[8192];
                long total = 0L;
                int r;
                while ((r = in.read(buf)) > 0) {
                    total += r;
                    if (total > MAX_MEDIA_COPY_BYTES) {
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                        return null;
                    }
                    fos.write(buf, 0, r);
                }
                fos.flush();
            }
            return out.getAbsolutePath();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void showDryRunSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        List<ColgramColemailerEngine.DialogCandidate> targets =
                ColgramNativeColemailerBridge.resolveCampaignCandidates(currentAccount, camp);
        StringBuilder sb = new StringBuilder();
        sb.append("Папки: ").append(camp.folderNames.isEmpty() ? "не выбраны" : TextUtils.join(", ", camp.folderNames)).append('\n');
        sb.append("Фильтры: ").append(ColgramColemailerEngine.formatFilterSummary(camp.filterFlags)).append('\n');
        sb.append("Итого получателей: ").append(targets.size()).append("\n\n");
        if (!TextUtils.isEmpty(camp.text)) {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            String sampleName = targets.isEmpty() ? "Алексей" : targets.get(0).title;
            String sampleUname = targets.isEmpty() ? "username" : targets.get(0).username;
            String rendered = ColgramColemailerEngine.renderBroadcastTemplate(
                    camp.text, sampleName, sampleUname,
                    cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE));
            sb.append("Предпросмотр сообщения:\n").append(rendered).append("\n\n");
        } else {
            sb.append("Текст сообщения не задан.\n\n");
        }
        sb.append("Первые получатели:\n");
        int lim = Math.min(targets.size(), 25);
        for (int i = 0; i < lim; i++) {
            ColgramColemailerEngine.DialogCandidate c = targets.get(i);
            sb.append(i + 1).append(". ").append(c.title)
                    .append(c.isDm ? " [ЛС]" : " [Группа]").append('\n');
        }
        if (targets.size() > lim) {
            sb.append("… и ещё ").append(targets.size() - lim).append(" чатов.");
        }
        ColgramUiKit.showInfoSheet(
                act,
                resourceProvider,
                R.drawable.msg_search,
                "Пробный прогон (Dry-Run)",
                sb.toString().trim(),
                "Закрыть",
                null,
                null,
                null,
                true
        );
    }

    private void confirmResetAll() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramUiKit.showConfirmSheet(
                act,
                resourceProvider,
                R.drawable.msg_delete,
                "Сбросить настройки рассылки?",
                "Будут очищены выбранные папки, шаблон текста, вложение и ручные исключения.",
                "Сбросить",
                true,
                () -> {
                    ColgramNativeColemailerBridge.stopActiveRun();
                    ColgramColemailerEngine.getInstance().resetCampaignSettings(activeCampaign().name);
                    refreshFoldersAndCount();
                    ColgramUiKit.showNotice(this, R.drawable.msg_delete, "Настройки рассылки сброшены", false);
                },
                LocaleController.getString(R.string.Cancel),
                null
        );
    }

    private void rebuildRows() {
        rows.clear();
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        ColgramNativeColemailerBridge.RunSnapshot snap = ColgramNativeColemailerBridge.getRunSnapshot();

        rows.add(new Row(ROW_HERO, "Рассыльщик по папкам",
                snap.running ? (snap.paused ? "На паузе: " + snap.processed + "/" + snap.total
                        : "Отправка: " + snap.processed + "/" + snap.total)
                        : ("Получателей по фильтрам: " + cachedResolvedCount),
                false, ACT_NONE, 0, 0));

        if (snap.running || snap.total > 0) {
            rows.add(new Row(ROW_PROGRESS,
                    snap.running ? (snap.paused ? "Пауза" : "Идёт отправка") : "Последний запуск",
                    snap.currentChatTitle,
                    false, ACT_NONE, 0, 0));
        }

        // Controls
        rows.add(new Row(ROW_HEADER, "Управление и команды", null, false, ACT_NONE, 0, 0));
        rows.add(new Row(ROW_CHECK, "Рассыльщик Colgram", null,
                ColgramConfig.isBroadcasterEnabled(), ACT_TOGGLE_ENABLED,
                R.drawable.msg_send, ColgramMenuChrome.COLOR_BLUE));
        rows.add(new Row(ROW_CHECK, "Управление командами (!инструкция)", null,
                ColgramConfig.isColemailerCommandsEnabled(), ACT_TOGGLE_COMMANDS,
                R.drawable.msg_bots, ColgramMenuChrome.COLOR_VIOLET));
        rows.add(new Row(ROW_ACTION, "Справка по командам (!инструкция)",
                "только «Избранное» (выкл. по умолчанию)", false, ACT_SHOW_HELP,
                R.drawable.msg_info, ColgramMenuChrome.COLOR_INDIGO));
        if (snap.running) {
            rows.add(new Row(ROW_ACTION, snap.paused ? "Продолжить рассылку" : "Поставить на паузу",
                    snap.processed + "/" + snap.total, false, ACT_PAUSE_RESUME,
                    R.drawable.msg_retry, ColgramMenuChrome.COLOR_AMBER));
            rows.add(new Row(ROW_ACTION, "Остановить рассылку",
                    "прервать очередь немедленно", false, ACT_STOP_RUN,
                    R.drawable.msg_delete, ColgramMenuChrome.COLOR_CRIMSON));
        } else {
            rows.add(new Row(ROW_ACTION, "Запустить рассылку сейчас",
                    "получателей: " + cachedResolvedCount, false, ACT_START_RUN,
                    R.drawable.msg_send, ColgramMenuChrome.COLOR_EMERALD));
        }
        rows.add(new Row(ROW_INFO,
                "Команды !инструкция, !папки, !текст, !старт работают строго у вас в «Избранном» и никогда не срабатывают от чужих сообщений.",
                null, false, ACT_NONE, 0, 0));

        // Multi-folder picker
        rows.add(new Row(ROW_HEADER, "Папки Telegram (получателей: " + cachedResolvedCount + ")",
                null, false, ACT_NONE, 0, 0));
        if (cachedFolders.isEmpty()) {
            rows.add(new Row(ROW_INFO, "Папки Telegram не найдены. Создайте папку в настройках Telegram или выберите чаты вручную ниже.",
                    null, false, ACT_NONE, 0, 0));
        } else {
            for (ColgramNativeColemailerBridge.FolderInfo fi : cachedFolders) {
                boolean selected = camp.folderIds.contains(fi.id) || camp.folderNames.contains(fi.name);
                rows.add(new Row(ROW_CHECK, fi.name + " (" + fi.chatCount + ")", null,
                        selected, ACT_TOGGLE_FOLDER,
                        R.drawable.msg_folders, selected ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_SLATE,
                        fi.id, fi.name));
            }
        }
        rows.add(new Row(ROW_ACTION, "Включить / исключить чаты вручную",
                "+" + camp.includeChatIds.size() + " / −" + camp.excludeChatIds.size(), false, ACT_INCLUDE_EXCLUDE,
                R.drawable.msg_groups, ColgramMenuChrome.COLOR_CYAN));
        rows.add(new Row(ROW_SHADOW, null, null, false, ACT_NONE, 0, 0));

        // Filters
        rows.add(new Row(ROW_HEADER, "Фильтры получателей", null, false, ACT_NONE, 0, 0));
        rows.add(new Row(ROW_CHECK, "Пропускать чаты без звука (мут)", null,
                (camp.filterFlags & ColgramColemailerEngine.FILTER_SKIP_MUTED) != 0, ACT_FILTER_MUTED,
                R.drawable.msg_mute, ColgramMenuChrome.COLOR_AMBER));
        rows.add(new Row(ROW_CHECK, "Пропускать ботов", null,
                (camp.filterFlags & ColgramColemailerEngine.FILTER_SKIP_BOTS) != 0, ACT_FILTER_BOTS,
                R.drawable.msg_bots, ColgramMenuChrome.COLOR_INDIGO));
        rows.add(new Row(ROW_CHECK, "Пропускать архив", null,
                (camp.filterFlags & ColgramColemailerEngine.FILTER_SKIP_ARCHIVED) != 0, ACT_FILTER_ARCHIVED,
                R.drawable.msg_archive, ColgramMenuChrome.COLOR_TEAL));
        rows.add(new Row(ROW_CHECK, "Пропускать каналы только для чтения", null,
                (camp.filterFlags & ColgramColemailerEngine.FILTER_SKIP_READONLY_CHANNELS) != 0, ACT_FILTER_READONLY,
                R.drawable.msg_channel, ColgramMenuChrome.COLOR_BLUE));
        rows.add(new Row(ROW_CHECK, "Только личные сообщения (ЛС)", null,
                (camp.filterFlags & ColgramColemailerEngine.FILTER_DMS_ONLY) != 0, ACT_FILTER_DMS,
                R.drawable.msg_contacts, ColgramMenuChrome.COLOR_EMERALD));
        rows.add(new Row(ROW_CHECK, "Только группы и супергруппы", null,
                (camp.filterFlags & ColgramColemailerEngine.FILTER_GROUPS_ONLY) != 0, ACT_FILTER_GROUPS,
                R.drawable.msg_groups, ColgramMenuChrome.COLOR_VIOLET));
        rows.add(new Row(ROW_SHADOW, null, null, false, ACT_NONE, 0, 0));

        // Anti-flood & timing
        rows.add(new Row(ROW_HEADER, "Анти-флуд и расписание", null, false, ACT_NONE, 0, 0));
        rows.add(new Row(ROW_ACTION, "Интервал между чатами (джиттер)",
                camp.minDelaySec + "–" + camp.maxDelaySec + " сек", false, ACT_EDIT_JITTER,
                R.drawable.msg_settings, ColgramMenuChrome.COLOR_BLUE));
        rows.add(new Row(ROW_ACTION, "Размер пачки и пауза",
                camp.batchSize + " чатов / " + camp.batchPauseSec + " сек", false, ACT_EDIT_BATCH,
                R.drawable.msg_settings, ColgramMenuChrome.COLOR_CYAN));
        rows.add(new Row(ROW_ACTION, "Автоповтор рассылки",
                camp.repeatIntervalMin > 0 ? ("каждые " + camp.repeatIntervalMin + " мин") : "выкл (ручной)",
                false, ACT_EDIT_REPEAT, R.drawable.msg_retry, ColgramMenuChrome.COLOR_INDIGO));
        rows.add(new Row(ROW_SHADOW, null, null, false, ACT_NONE, 0, 0));

        // Message & Dry-Run
        rows.add(new Row(ROW_HEADER, "Шаблон сообщения и вложение", null, false, ACT_NONE, 0, 0));
        String tplPreview = TextUtils.isEmpty(camp.text)
                ? "не задан (нажмите для ввода)"
                : (camp.text.length() > 32 ? camp.text.substring(0, 32) + "…" : camp.text);
        rows.add(new Row(ROW_ACTION, "Текст шаблона", tplPreview, false, ACT_EDIT_TEMPLATE,
                R.drawable.msg_edit, ColgramMenuChrome.COLOR_EMERALD));
        rows.add(new Row(ROW_ACTION, "Медиа-вложение (фото / файл)",
                TextUtils.isEmpty(camp.mediaPath) ? "нет" : new File(camp.mediaPath).getName(),
                false, ACT_PICK_MEDIA, R.drawable.msg_filehq, ColgramMenuChrome.COLOR_VIOLET));
        rows.add(new Row(ROW_ACTION, "Пробный прогон (Dry-Run)",
                "проверить получателей без отправки", false, ACT_DRY_RUN,
                R.drawable.msg_search, ColgramMenuChrome.COLOR_CYAN));
        rows.add(new Row(ROW_ACTION, "Сбросить настройки рассылки",
                "очистить папки и шаблон", false, ACT_RESET_ALL,
                R.drawable.msg_delete, ColgramMenuChrome.COLOR_CRIMSON));
        rows.add(new Row(ROW_SHADOW, null, null, false, ACT_NONE, 0, 0));

        // Delivery Log
        List<ColgramColemailerEngine.DeliveryEntry> log = engine.listDeliveryLog(15);
        rows.add(new Row(ROW_HEADER, "Журнал доставки (" + log.size() + ")", null, false, ACT_NONE, 0, 0));
        if (log.isEmpty()) {
            rows.add(new Row(ROW_INFO, "Журнал пуст. После запуска здесь появятся статусы: sent, FloodWait, failed, skipped.",
                    null, false, ACT_NONE, 0, 0));
        } else {
            SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
            for (ColgramColemailerEngine.DeliveryEntry e : log) {
                int cColor = ColgramColemailerEngine.DELIVERY_SENT.equals(e.status)
                        ? ColgramMenuChrome.COLOR_EMERALD
                        : ColgramColemailerEngine.DELIVERY_FLOOD_WAIT.equals(e.status)
                                ? ColgramMenuChrome.COLOR_AMBER
                                : ColgramColemailerEngine.DELIVERY_SKIPPED.equals(e.status)
                                        ? ColgramMenuChrome.COLOR_SLATE
                                        : ColgramMenuChrome.COLOR_CRIMSON;
                String sub = sdf.format(new Date(e.timestampMs)) + " · " + e.status
                        + (TextUtils.isEmpty(e.detail) ? "" : " · " + e.detail);
                rows.add(new Row(ROW_DETAIL, e.chatTitle, sub, false, ACT_NONE, R.drawable.msg_info, cColor));
            }
            rows.add(new Row(ROW_ACTION, "Очистить журнал доставки", "", false, ACT_CLEAR_LOG,
                    R.drawable.msg_clearcache, ColgramMenuChrome.COLOR_SLATE));
        }
        rows.add(new Row(ROW_SHADOW, null, null, false, ACT_NONE, 0, 0));

        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
    }

    private static final class ProgressCardCell extends LinearLayout {
        private final TextView titleView;
        private final TextView detailView;
        private final ColgramUiKit.ColgramProgressBarView progressBar;

        ProgressCardCell(Context ctx) {
            super(ctx);
            setOrientation(VERTICAL);
            setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(12), AndroidUtilities.dp(18), AndroidUtilities.dp(12));
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

            titleView = new TextView(ctx);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            titleView.setTypeface(AndroidUtilities.bold());
            addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            detailView = new TextView(ctx);
            detailView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            addView(detailView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 8));

            progressBar = new ColgramUiKit.ColgramProgressBarView(ctx);
            addView(progressBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 6));
            updateTheme();
        }

        void bind(ColgramNativeColemailerBridge.RunSnapshot snap) {
            String st = snap.running ? (snap.paused ? "На паузе" : "Отправка…") : "Завершено";
            titleView.setText(st + " · " + snap.processed + " / " + snap.total);
            String cur = TextUtils.isEmpty(snap.currentChatTitle) ? "" : (" • " + snap.currentChatTitle);
            detailView.setText("Отправлено: " + snap.sent + " · Ошибок: " + snap.failed
                    + " · Пропущено: " + snap.skipped + cur);
            float frac = snap.total > 0 ? Math.min(1f, Math.max(0f, snap.processed / (float) snap.total)) : 0f;
            progressBar.setProgressFraction(frac, true);
        }

        void updateTheme() {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            detailView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        }
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        ListAdapter(Context context) {
            this.context = context;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int pos = holder.getAdapterPosition();
            if (pos < 0 || pos >= rows.size()) return false;
            return rows.get(pos).actionId != ACT_NONE;
        }

        @Override
        public int getItemViewType(int position) {
            if (position < 0 || position >= rows.size()) return ROW_SHADOW;
            return rows.get(position).viewType;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case ROW_HERO:
                    view = new ColgramMenuChrome.HeroBannerCell(context);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
                case ROW_PROGRESS:
                    view = new ProgressCardCell(context);
                    break;
                case ROW_HEADER:
                    view = new HeaderCell(context, resourceProvider);
                    break;
                case ROW_CHECK:
                    view = new TextCheckCell(context, resourceProvider);
                    break;
                case ROW_ACTION:
                    view = new TextSettingsCell(context, resourceProvider);
                    break;
                case ROW_DETAIL:
                    view = new TextDetailSettingsCell(context);
                    break;
                case ROW_INFO:
                    view = new TextInfoPrivacyCell(context, resourceProvider);
                    break;
                case ROW_SHADOW:
                default:
                    view = new ShadowSectionCell(context, resourceProvider);
                    break;
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (position < 0 || position >= rows.size()) return;
            Row row = rows.get(position);
            boolean divider = position + 1 < rows.size()
                    && (rows.get(position + 1).viewType == ROW_CHECK
                        || rows.get(position + 1).viewType == ROW_ACTION
                        || rows.get(position + 1).viewType == ROW_DETAIL);
            switch (holder.getItemViewType()) {
                case ROW_HERO: {
                    ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                    ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
                    ColgramNativeColemailerBridge.RunSnapshot snap = ColgramNativeColemailerBridge.getRunSnapshot();
                    int accent = snap.running
                            ? (snap.paused ? ColgramMenuChrome.COLOR_AMBER : ColgramMenuChrome.COLOR_EMERALD)
                            : ColgramMenuChrome.COLOR_BLUE;
                    String pill = snap.running
                            ? (snap.paused ? "Пауза" : (snap.processed + "/" + snap.total))
                            : (ColgramConfig.isBroadcasterEnabled() ? "Готов" : "Выкл");
                    hero.bind(R.drawable.msg_send, accent,
                            "Рассыльщик по папкам", row.value, pill,
                            "Папок: " + camp.folderNames.size(),
                            "Чатов: " + cachedResolvedCount,
                            "Отправлено: " + camp.sentCount);
                    break;
                }
                case ROW_PROGRESS:
                    ((ProgressCardCell) holder.itemView).bind(ColgramNativeColemailerBridge.getRunSnapshot());
                    break;
                case ROW_HEADER: {
                    HeaderCell hc = (HeaderCell) holder.itemView;
                    hc.setText(row.title);
                    ColgramMenuChrome.styleHeader(hc, 0xFF1D4ED8, 0xFF60A5FA);
                    break;
                }
                case ROW_CHECK: {
                    TextCheckCell tc = (TextCheckCell) holder.itemView;
                    ColgramMenuChrome.applyCheckIcon(tc, row.iconColor, row.iconRes);
                    tc.setTextAndCheck(row.title, row.checked, divider);
                    break;
                }
                case ROW_ACTION: {
                    TextSettingsCell ts = (TextSettingsCell) holder.itemView;
                    ColgramMenuChrome.applySettingIcon(ts, row.iconRes, row.iconColor);
                    ts.setTextAndValue(row.title, row.value == null ? "" : row.value, divider);
                    break;
                }
                case ROW_DETAIL: {
                    TextDetailSettingsCell td = (TextDetailSettingsCell) holder.itemView;
                    ColgramMenuChrome.applyDetailIcon(td, row.title, row.value == null ? "" : row.value,
                            row.iconRes, row.iconColor, divider);
                    break;
                }
                case ROW_INFO:
                    ((TextInfoPrivacyCell) holder.itemView).setText(row.title);
                    break;
                case ROW_SHADOW:
                default:
                    break;
            }
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> list = new ArrayList<>();
        list.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, null, Theme.key_windowBackgroundGray));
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
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_BACKGROUNDFILTER,
                new Class[]{TextInfoPrivacyCell.class}, null, null, null, Theme.key_windowBackgroundGrayShadow));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextInfoPrivacyCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText4));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR,
                new Class[]{View.class}, Theme.dividerPaint, null, null, Theme.key_divider));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{ColgramMenuChrome.HeroBannerCell.class, ProgressCardCell.class}, null, null, () -> {
            if (listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    } else if (ch instanceof ProgressCardCell) {
                        ((ProgressCardCell) ch).updateTheme();
                    }
                }
            }
        }, Theme.key_windowBackgroundWhite));
        return list;
    }
}

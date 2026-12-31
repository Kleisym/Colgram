package org.telegram.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.Html;
import android.text.InputType;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.URLSpan;
import android.text.style.UnderlineSpan;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramColemailerEngine;
import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramForegroundService;
import org.colgram.core.ColgramPowerGuard;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.utils.code.highlight.CodeHighlighting;
import org.telegram.messenger.ColgramNativeColemailerBridge;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextCaption;
import org.telegram.ui.Components.EmojiView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.QuoteSpan;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.Switch;
import org.telegram.ui.Components.TextStyleSpan;
import org.telegram.ui.Components.URLSpanReplacement;
import org.telegram.ui.Components.URLSpanUserMention;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private static final long MAX_MEDIA_COPY_BYTES = 256L * 1024L * 1024L;

    private static final int ROW_HERO = 0;
    private static final int ROW_PROGRESS = 1;
    private static final int ROW_HEADER = 2;
    private static final int ROW_CHECK = 3;
    private static final int ROW_ACTION = 4;
    private static final int ROW_DETAIL = 5;
    private static final int ROW_INFO = 6;
    private static final int ROW_SHADOW = 7;
    private static final int ROW_SAVED_CAMPAIGN = 8;
    private static final int ROW_KOLITI_TIP = 9;
    private static final int ROW_BG_WARNING = 10;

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
    private static final int ACT_FOCUS_CHAT_TOGGLE_INCLUDE = 23;
    private static final int ACT_FOCUS_CHAT_ONLY = 24;
    private static final int ACT_FOCUS_CHAT_TOGGLE_EXCLUDE = 25;
    private static final int ACT_FOCUS_FOLDER_TOGGLE = 26;
    private static final int ACT_FOCUS_FOLDER_ONLY = 27;
    private static final int ACT_SEND_INSTRUCTION_SAVED = 28;
    private static final int ACT_PAUSE_ALL_ACTIVE = 29;
    private static final int ACT_SAVED_CAMPAIGN_CLICK = 30;
    private static final int ACT_FIX_BG_PERMS = 31;

    private static final String ARG_FOCUS_DIALOG_ID = "focus_dialog_id";
    private static final String ARG_FOCUS_TITLE = "focus_title";
    private static final String ARG_FOCUS_FOLDER_ID = "focus_folder_id";
    private static final String ARG_FOCUS_FOLDER_NAME = "focus_folder_name";
    private static final String ARG_CAMPAIGN_NAME = "campaign_name";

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
        final String campaignName;

        Row(int viewType, String title, String value, boolean checked, int actionId,
            int iconRes, int iconColor) {
            this(viewType, title, value, checked, actionId, iconRes, iconColor, 0, null, null);
        }

        Row(int viewType, String title, String value, boolean checked, int actionId,
            int iconRes, int iconColor, int folderId, String folderName) {
            this(viewType, title, value, checked, actionId, iconRes, iconColor, folderId, folderName, null);
        }

        Row(int viewType, String title, String value, boolean checked, int actionId,
            int iconRes, int iconColor, int folderId, String folderName, String campaignName) {
            this.viewType = viewType;
            this.title = title;
            this.value = value;
            this.checked = checked;
            this.actionId = actionId;
            this.iconRes = iconRes;
            this.iconColor = iconColor;
            this.folderId = folderId;
            this.folderName = folderName;
            this.campaignName = campaignName;
        }
    }

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private final List<Row> rows = new ArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;

    private static final long PROGRESS_UI_DEBOUNCE_MS = 250L;

    private List<ColgramNativeColemailerBridge.FolderInfo> cachedFolders = new ArrayList<>();
    private int cachedResolvedCount = 0;
    private final java.util.Map<String, Integer> cachedSavedTargetCounts = new java.util.HashMap<>();
    private long lastProgressUiUpdateMs = 0L;
    private boolean progressRefreshScheduled = false;
    private final Runnable debouncedProgressRefreshRunnable = this::applyProgressUiUpdate;
    private final Runnable runProgressListener = this::scheduleDebouncedProgressUpdate;

    private long focusDialogId = 0L;
    private String focusTitle = "";
    private int focusFolderId = 0;
    private String focusFolderName = "";
    private boolean focusFolderAutoApplied = false;
    private String editingCampaignName = ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME;

    private final Runnable broadcastStateListener = () -> {
        if (!destroyed) {
            refreshFoldersAndCount();
        }
    };

    private BottomSheet activeTemplateSheet;
    private Runnable activeTemplateCleanup;

    public ColgramBroadcastActivity() {
        super();
    }

    public ColgramBroadcastActivity(Bundle args) {
        super(args);
    }

    public static ColgramBroadcastActivity openForChat(long dialogId, String title) {
        Bundle args = new Bundle();
        args.putLong(ARG_FOCUS_DIALOG_ID, dialogId);
        if (!TextUtils.isEmpty(title)) {
            args.putString(ARG_FOCUS_TITLE, title.trim());
        }
        return new ColgramBroadcastActivity(args);
    }

    public static ColgramBroadcastActivity openForFolder(int folderId, String folderName) {
        Bundle args = new Bundle();
        args.putInt(ARG_FOCUS_FOLDER_ID, folderId);
        if (!TextUtils.isEmpty(folderName)) {
            args.putString(ARG_FOCUS_FOLDER_NAME, folderName.trim());
        }
        return new ColgramBroadcastActivity(args);
    }

    public static ColgramBroadcastActivity openForCampaign(String campaignName) {
        Bundle args = new Bundle();
        if (!TextUtils.isEmpty(campaignName)) {
            args.putString(ARG_CAMPAIGN_NAME, campaignName.trim());
        }
        return new ColgramBroadcastActivity(args);
    }

    @Override
    public boolean onFragmentCreate() {
        if (!super.onFragmentCreate()) {
            return false;
        }
        if (arguments != null) {
            focusDialogId = arguments.getLong(ARG_FOCUS_DIALOG_ID, 0L);
            focusTitle = arguments.getString(ARG_FOCUS_TITLE, "");
            focusFolderId = arguments.getInt(ARG_FOCUS_FOLDER_ID, 0);
            focusFolderName = arguments.getString(ARG_FOCUS_FOLDER_NAME, "");
            String argCamp = arguments.getString(ARG_CAMPAIGN_NAME, "");
            if (!TextUtils.isEmpty(argCamp)) {
                editingCampaignName = argCamp.trim();
            }
        }
        return true;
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
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        if (!TextUtils.isEmpty(editingCampaignName)
                && !ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME.equals(editingCampaignName)) {
            ColgramColemailerEngine.BroadcastCampaign existing = engine.getCampaign(editingCampaignName);
            if (existing != null) {
                return existing;
            }
            editingCampaignName = ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME;
        }
        return engine.getOrCreateDefaultCampaign(currentAccount);
    }

    private static String formatCampaignDisplayName(ColgramColemailerEngine.BroadcastCampaign c) {
        if (c == null || TextUtils.isEmpty(c.name) || ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME.equals(c.name)) {
            return "Основная рассылка";
        }
        return c.name;
    }

    private static String formatChatsCountRu(int count) {
        int mod100 = Math.abs(count) % 100;
        int mod10 = mod100 % 10;
        if (mod100 >= 11 && mod100 <= 14) return count + " чатов";
        if (mod10 == 1) return count + " чат";
        if (mod10 >= 2 && mod10 <= 4) return count + " чата";
        return count + " чатов";
    }

    public static void showBroadcastBulletin(
            BaseFragment fragment,
            String title,
            String subtitle,
            String actionLabel,
            Runnable onAction) {
        if (fragment == null) return;
        try {
            if (BulletinFactory.canShowBulletin(fragment)) {
                BulletinFactory bf = BulletinFactory.of(fragment);
                if (!TextUtils.isEmpty(actionLabel) && onAction != null) {
                    bf.createSimpleBulletin(
                            R.raw.chats_infotip,
                            title,
                            subtitle == null ? "" : subtitle,
                            actionLabel,
                            onAction).show();
                } else if (!TextUtils.isEmpty(subtitle)) {
                    bf.createSimpleBulletin(R.raw.chats_infotip, title, subtitle).show();
                } else {
                    bf.createSimpleBulletin(R.raw.chats_infotip, title).show();
                }
                return;
            }
        } catch (Throwable ignored) {}
        String combined = TextUtils.isEmpty(subtitle) ? title : (title + "\n" + subtitle);
        ColgramUiKit.showNotice(fragment, R.drawable.msg_info, combined, false);
    }

    public static boolean hasSavedBroadcastsForDialog(int account, long dialogId) {
        return !ColgramNativeColemailerBridge.getCampaignsForDialog(account, dialogId).isEmpty();
    }

    public static boolean hasActiveBroadcastsForDialog(int account, long dialogId) {
        return !ColgramNativeColemailerBridge.getActiveCampaignsForDialog(account, dialogId).isEmpty();
    }

    public static void bindChatBroadcastMenuItems(
            int account,
            long dialogId,
            boolean eligible,
            ActionBarMenuItem.Item pauseItem,
            ActionBarMenuItem.Item manageItem,
            Theme.ResourcesProvider rp) {
        if (!eligible || dialogId == 0L) {
            if (pauseItem != null) {
                pauseItem.setVisibility(View.GONE);
            }
            return;
        }
        List<ColgramColemailerEngine.BroadcastCampaign> all =
                ColgramNativeColemailerBridge.getCampaignsForDialog(account, dialogId);
        List<ColgramColemailerEngine.BroadcastCampaign> active =
                ColgramNativeColemailerBridge.getActiveCampaignsForDialog(account, dialogId);
        if (pauseItem != null) {
            if (all.isEmpty()) {
                pauseItem.setVisibility(View.GONE);
            } else if (!active.isEmpty()) {
                pauseItem.setVisibility(View.VISIBLE);
                pauseItem.setIcon(R.drawable.msg_round_pause_m);
                pauseItem.setText(active.size() > 1
                        ? ("Приостановить рассылки (" + active.size() + ")")
                        : "Приостановить рассылку");
                int textCol = Theme.getColor(Theme.key_actionBarDefaultSubmenuItem, rp);
                int iconCol = Theme.getColor(Theme.key_color_orange, rp);
                if (iconCol == 0) iconCol = ColgramMenuChrome.COLOR_AMBER;
                pauseItem.setColors(textCol, iconCol);
            } else {
                pauseItem.setVisibility(View.VISIBLE);
                pauseItem.setIcon(R.drawable.msg_round_play_m);
                pauseItem.setText(all.size() > 1
                        ? ("Возобновить рассылки (" + all.size() + ")")
                        : "Возобновить рассылку");
                int textCol = Theme.getColor(Theme.key_actionBarDefaultSubmenuItem, rp);
                int iconCol = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
                if (iconCol == 0) iconCol = ColgramMenuChrome.COLOR_EMERALD;
                pauseItem.setColors(textCol, iconCol);
            }
        }
        if (manageItem != null && !all.isEmpty()) {
            manageItem.setVisibility(View.VISIBLE);
            manageItem.setText("Управление рассылками");
        }
    }

    public static void handleChatQuickPauseAction(
            BaseFragment fragment,
            int account,
            long dialogId,
            String chatTitle,
            Runnable onChanged) {
        if (fragment == null || dialogId == 0L) return;
        List<ColgramColemailerEngine.BroadcastCampaign> all =
                ColgramNativeColemailerBridge.getCampaignsForDialog(account, dialogId);
        if (all.isEmpty()) {
            fragment.presentFragment(openForChat(dialogId, chatTitle));
            return;
        }
        List<ColgramColemailerEngine.BroadcastCampaign> active =
                ColgramNativeColemailerBridge.getActiveCampaignsForDialog(account, dialogId);
        if (active.size() > 1 || (active.isEmpty() && all.size() > 1)) {
            showChatBroadcastControlSheet(fragment, account, dialogId, chatTitle, onChanged);
            return;
        }
        if (active.size() == 1) {
            final List<String> pausedNames = ColgramNativeColemailerBridge.pauseCampaignsForDialog(account, dialogId);
            if (onChanged != null) onChanged.run();
            showBroadcastBulletin(
                    fragment,
                    "Рассылка на паузе (сохранена)",
                    "Можно снова включить, изменить или удалить",
                    "Включить",
                    () -> {
                        ColgramNativeColemailerBridge.resumeCampaignsByName(account, pausedNames);
                        if (onChanged != null) onChanged.run();
                        showBroadcastBulletin(fragment, "Рассылка возобновлена", "Отправка снова активна", null, null);
                    });
            return;
        }
        final List<String> resumedNames = ColgramNativeColemailerBridge.resumePausedCampaignsForDialog(account, dialogId);
        if (onChanged != null) onChanged.run();
        if (!resumedNames.isEmpty()) {
            showBroadcastBulletin(
                    fragment,
                    "Рассылка возобновлена",
                    "Активна для этого чата",
                    "Пауза",
                    () -> {
                        ColgramNativeColemailerBridge.pauseCampaignsForDialog(account, dialogId);
                        if (onChanged != null) onChanged.run();
                        showBroadcastBulletin(
                                fragment,
                                "Рассылка на паузе (сохранена)",
                                "Можно снова включить, изменить или удалить",
                                null,
                                null);
                    });
        } else {
            fragment.presentFragment(openForChat(dialogId, chatTitle));
        }
    }

    public static void showChatBroadcastControlSheet(
            BaseFragment fragment,
            int account,
            long dialogId,
            String chatTitle,
            Runnable onChanged) {
        if (fragment == null) return;
        Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        List<ColgramColemailerEngine.BroadcastCampaign> all =
                ColgramNativeColemailerBridge.getCampaignsForDialog(account, dialogId);
        List<ColgramColemailerEngine.BroadcastCampaign> active =
                ColgramNativeColemailerBridge.getActiveCampaignsForDialog(account, dialogId);
        if (all.isEmpty()) {
            fragment.presentFragment(openForChat(dialogId, chatTitle));
            return;
        }

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);

        final BottomSheet[] sheetHolder = new BottomSheet[1];

        if (!active.isEmpty()) {
            TextView pauseAllInChatBtn = ColgramUiKit.makeCtaButton(
                    act,
                    pal,
                    "Приостановить все в этом чате (сохранить)",
                    ColgramMenuChrome.COLOR_AMBER,
                    0xFFFFFFFF,
                    false,
                    0);
            pauseAllInChatBtn.setOnClickListener(v -> {
                final List<String> pausedNames = ColgramNativeColemailerBridge.pauseCampaignsForDialog(account, dialogId);
                if (sheetHolder[0] != null) sheetHolder[0].dismiss();
                if (onChanged != null) onChanged.run();
                showBroadcastBulletin(
                        fragment,
                        "Рассылка на паузе (сохранена)",
                        "Приостановлено в чате: " + pausedNames.size(),
                        "Включить",
                        () -> {
                            ColgramNativeColemailerBridge.resumeCampaignsByName(account, pausedNames);
                            if (onChanged != null) onChanged.run();
                            showBroadcastBulletin(fragment, "Рассылки возобновлены", null, null, null);
                        });
            });
            container.addView(pauseAllInChatBtn,
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        for (int i = 0, n = all.size(); i < n; i++) {
            final ColgramColemailerEngine.BroadcastCampaign camp = all.get(i);
            final boolean isRunning = ColgramNativeColemailerBridge.isCampaignActivelyRunning(camp);
            final int targetCount = Math.max(camp.getTargetChatsSnapshot().size(),
                    ColgramNativeColemailerBridge.resolveCampaignCandidates(account, camp).size());
            final String sched = ColgramNativeColemailerBridge.formatCampaignScheduleSummary(camp);
            final SavedCampaignRowCell rowView = new SavedCampaignRowCell(act, rp);
            rowView.bind(
                    formatCampaignDisplayName(camp),
                    isRunning,
                    formatChatsCountRu(targetCount) + " · " + sched,
                    i + 1 < n,
                    checked -> {
                        boolean changed = ColgramNativeColemailerBridge.setCampaignPausedState(account, camp.name, checked);
                        if (onChanged != null) onChanged.run();
                        if (sheetHolder[0] != null) sheetHolder[0].dismiss();
                        if (!checked) {
                            showBroadcastBulletin(
                                    fragment,
                                    "Рассылка на паузе (сохранена)",
                                    "«" + formatCampaignDisplayName(camp) + "» — настройки сохранены",
                                    "Включить",
                                    () -> {
                                        ColgramNativeColemailerBridge.setCampaignPausedState(account, camp.name, true);
                                        if (onChanged != null) onChanged.run();
                                    });
                        } else if (!changed && ColgramColemailerEngine.isManualOnlyCampaign(camp)) {
                            ColgramUiKit.showNotice(fragment, R.drawable.msg_info,
                                    "Автоповтор выкл (ручной режим): запустите вручную или задайте автоповтор", false);
                        } else {
                            showBroadcastBulletin(
                                    fragment,
                                    "Рассылка возобновлена",
                                    "«" + formatCampaignDisplayName(camp) + "» активна",
                                    null,
                                    null);
                        }
                    });
            rowView.setOnRowClickListener(() -> {
                if (sheetHolder[0] != null) sheetHolder[0].dismiss();
                showCampaignQuickActionsSheet(
                        fragment,
                        account,
                        camp.name,
                        dialogId,
                        chatTitle,
                        onChanged,
                        () -> fragment.presentFragment(openForCampaign(camp.name)));
            });
            container.addView(rowView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        String sub = (TextUtils.isEmpty(chatTitle) ? ("Чат " + dialogId) : chatTitle)
                + " · активных: " + active.size() + " из " + all.size();
        sheetHolder[0] = ColgramUiKit.showCustomViewSheet(
                act,
                rp,
                R.drawable.msg_send,
                "Рассылки в этом чате",
                sub,
                container,
                "Управление рассылками",
                s -> {
                    fragment.presentFragment(openForChat(dialogId, chatTitle));
                    return true;
                },
                null,
                null,
                LocaleController.getString(R.string.Cancel),
                true,
                false
        );
    }

    public static void showCampaignQuickActionsSheet(
            BaseFragment fragment,
            int account,
            String campaignName,
            long contextDialogId,
            String contextChatTitle,
            Runnable onChanged,
            Runnable onEditCampaign) {
        if (fragment == null || TextUtils.isEmpty(campaignName)) return;
        Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramColemailerEngine.BroadcastCampaign camp =
                ColgramColemailerEngine.getInstance().getCampaign(campaignName);
        if (camp == null) return;

        final boolean isRunning = ColgramNativeColemailerBridge.isCampaignActivelyRunning(camp);
        final String displayName = formatCampaignDisplayName(camp);
        final List<ColgramColemailerEngine.DialogCandidate> resolved =
                ColgramNativeColemailerBridge.resolveCampaignCandidates(account, camp);
        final int targetCount = Math.max(camp.getTargetChatsSnapshot().size(), resolved.size());
        final boolean showExcludeSingle = targetCount > 1
                || (contextDialogId != 0L && ColgramNativeColemailerBridge.isDialogTargetedByCampaign(account, camp, contextDialogId));

        final List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(4);
        final List<Integer> actions = new ArrayList<>(4);

        items.add(ColgramUiKit.ChoiceItem.of(
                isRunning ? "Приостановить (сохранить)" : "Запустить снова",
                isRunning ? "Остановит отправку, все настройки останутся сохранены"
                        : "Возобновит сохранённую рассылку с прежними настройками",
                isRunning ? R.drawable.msg_round_pause_m : R.drawable.msg_round_play_m));
        actions.add(1);

        items.add(ColgramUiKit.ChoiceItem.of(
                "Редактировать",
                "Текст, медиа, чаты и группы, интервал и расписание",
                R.drawable.msg_edit));
        actions.add(2);

        if (showExcludeSingle) {
            String exTitle = (contextDialogId != 0L && targetCount <= 1)
                    ? "Отключить только в этом чате"
                    : "Отключить только в чате…";
            String exSub = (contextDialogId != 0L && !TextUtils.isEmpty(contextChatTitle) && targetCount <= 1)
                    ? ("Убрать «" + contextChatTitle + "», рассылка останется сохранена")
                    : "Убрать выбранную группу/чат, сохранив рассылку для остальных";
            items.add(ColgramUiKit.ChoiceItem.of(exTitle, exSub, R.drawable.msg_chats_remove));
            actions.add(3);
        }

        items.add(ColgramUiKit.ChoiceItem.destructive(
                "Удалить навсегда",
                "Безвозвратно удалить кампанию и её шаблон",
                R.drawable.msg_delete));
        actions.add(4);

        String subtitle = (isRunning ? "Активна" : "На паузе (сохранена)")
                + " · " + formatChatsCountRu(targetCount)
                + " · " + ColgramNativeColemailerBridge.formatCampaignScheduleSummary(camp);

        ColgramUiKit.showChoiceSheet(
                act,
                fragment.getResourceProvider(),
                R.drawable.msg_send,
                displayName,
                subtitle,
                items,
                idx -> {
                    if (idx < 0 || idx >= actions.size()) return;
                    int actCode = actions.get(idx);
                    if (actCode == 1) {
                        boolean next = !isRunning;
                        if (next && TextUtils.isEmpty(camp.text) && TextUtils.isEmpty(camp.mediaPath)) {
                            ColgramUiKit.showNotice(fragment, R.drawable.msg_info,
                                    "Сначала задайте текст или медиа-вложение", true);
                            if (onEditCampaign != null) onEditCampaign.run();
                            return;
                        }
                        if (next && ColgramColemailerEngine.isManualOnlyCampaign(camp)) {
                            ColgramNativeColemailerBridge.RunSnapshot curSnap = ColgramNativeColemailerBridge.getRunSnapshot();
                            if (curSnap.running && curSnap.paused && camp.name.equals(curSnap.campaignName)) {
                                ColgramNativeColemailerBridge.resumeActiveBroadcast();
                                if (onChanged != null) onChanged.run();
                                showBroadcastBulletin(
                                        fragment,
                                        "Рассылка возобновлена",
                                        "«" + displayName + "» продолжает отправку",
                                        "Пауза",
                                        () -> {
                                            ColgramNativeColemailerBridge.setCampaignPausedState(account, camp.name, false);
                                            if (onChanged != null) onChanged.run();
                                        });
                            } else {
                                ColgramConfig.setBroadcasterEnabled(true);
                                int startedCount = ColgramNativeColemailerBridge.startFolderBroadcastRun(account, camp.name);
                                if (onChanged != null) onChanged.run();
                                if (startedCount > 0) {
                                    showBroadcastBulletin(
                                            fragment,
                                            "Рассылка запущена",
                                            "«" + displayName + "» · получателей: " + startedCount,
                                            "Пауза",
                                            () -> {
                                                ColgramNativeColemailerBridge.setCampaignPausedState(account, camp.name, false);
                                                if (onChanged != null) onChanged.run();
                                            });
                                }
                            }
                            return;
                        }
                        ColgramNativeColemailerBridge.setCampaignPausedState(account, camp.name, next);
                        if (onChanged != null) onChanged.run();
                        if (!next) {
                            showBroadcastBulletin(
                                    fragment,
                                    "Рассылка на паузе — настройки сохранены",
                                    "«" + displayName + "» можно снова включить в любой момент",
                                    "Включить",
                                    () -> {
                                        ColgramNativeColemailerBridge.setCampaignPausedState(account, camp.name, true);
                                        if (onChanged != null) onChanged.run();
                                    });
                        } else {
                            showBroadcastBulletin(
                                    fragment,
                                    "Рассылка возобновлена",
                                    "«" + displayName + "» снова активна",
                                    "Пауза",
                                    () -> {
                                        ColgramNativeColemailerBridge.setCampaignPausedState(account, camp.name, false);
                                        if (onChanged != null) onChanged.run();
                                    });
                        }
                    } else if (actCode == 2) {
                        if (onEditCampaign != null) {
                            onEditCampaign.run();
                        } else {
                            fragment.presentFragment(openForCampaign(camp.name));
                        }
                    } else if (actCode == 3) {
                        if (contextDialogId != 0L && targetCount <= 1) {
                            ColgramNativeColemailerBridge.excludeDialogFromCampaign(account, camp.name, contextDialogId);
                            if (onChanged != null) onChanged.run();
                            showBroadcastBulletin(
                                    fragment,
                                    "Чат отключён от рассылки",
                                    "Рассылка «" + displayName + "» сохранена",
                                    null,
                                    null);
                        } else {
                            showExcludeSingleChatSheet(fragment, account, camp, onChanged);
                        }
                    } else if (actCode == 4) {
                        ColgramUiKit.showConfirmSheet(
                                act,
                                fragment.getResourceProvider(),
                                R.drawable.msg_delete,
                                "Удалить рассылку навсегда?",
                                "Рассылка «" + displayName + "» будет удалена без возможности восстановления.\n"
                                        + "Если нужно просто остановить отправку и вернуться позже — используйте паузу.",
                                "Удалить навсегда",
                                true,
                                () -> {
                                    ColgramNativeColemailerBridge.deleteCampaignPermanently(account, camp.name);
                                    if (onChanged != null) onChanged.run();
                                    showBroadcastBulletin(fragment, "Рассылка удалена", "«" + displayName + "»", null, null);
                                },
                                LocaleController.getString(R.string.Cancel),
                                null
                        );
                    }
                }
        );
    }

    public static void showExcludeSingleChatSheet(
            BaseFragment fragment,
            int account,
            ColgramColemailerEngine.BroadcastCampaign camp,
            Runnable onChanged) {
        if (fragment == null || camp == null) return;
        Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        java.util.LinkedHashMap<Long, String> targets = new java.util.LinkedHashMap<>();
        List<ColgramColemailerEngine.DialogCandidate> resolved =
                ColgramNativeColemailerBridge.resolveCampaignCandidates(account, camp);
        for (int i = 0, n = resolved.size(); i < n; i++) {
            ColgramColemailerEngine.DialogCandidate cand = resolved.get(i);
            if (cand != null && cand.dialogId != 0L) {
                targets.put(cand.dialogId, TextUtils.isEmpty(cand.title)
                        ? ColgramNativeColemailerBridge.resolveDialogTitlePublic(account, cand.dialogId)
                        : cand.title);
            }
        }
        for (Long id : camp.getTargetChatsSnapshot()) {
            if (id != null && id != 0L && !camp.excludeChatIds.contains(id) && !targets.containsKey(id)) {
                targets.put(id, ColgramNativeColemailerBridge.resolveDialogTitlePublic(account, id));
            }
        }
        for (Long id : new ArrayList<>(camp.includeChatIds)) {
            if (id != null && id != 0L && !camp.excludeChatIds.contains(id) && !targets.containsKey(id)) {
                targets.put(id, ColgramNativeColemailerBridge.resolveDialogTitlePublic(account, id));
            }
        }
        if (targets.isEmpty()) {
            ColgramUiKit.showNotice(fragment, R.drawable.msg_info, "У этой рассылки нет выбранных чатов", false);
            return;
        }
        final List<Long> dialogIds = new ArrayList<>(targets.keySet());
        final List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(dialogIds.size());
        for (int i = 0, n = dialogIds.size(); i < n; i++) {
            long did = dialogIds.get(i);
            String title = targets.get(did);
            items.add(ColgramUiKit.ChoiceItem.of(
                    title,
                    (did > 0L ? "Личный чат" : "Группа / канал") + " · нажмите, чтобы отключить",
                    did > 0L ? R.drawable.msg_contacts : R.drawable.msg_groups));
        }
        ColgramUiKit.showChoiceSheet(
                act,
                fragment.getResourceProvider(),
                R.drawable.msg_chats_remove,
                "Отключить только в чате",
                "Кампания «" + formatCampaignDisplayName(camp) + "» останется сохранена для остальных чатов",
                items,
                idx -> {
                    if (idx < 0 || idx >= dialogIds.size()) return;
                    long did = dialogIds.get(idx);
                    String title = targets.get(did);
                    ColgramNativeColemailerBridge.excludeDialogFromCampaign(account, camp.name, did);
                    if (onChanged != null) onChanged.run();
                    showBroadcastBulletin(
                            fragment,
                            "Отключено в чате «" + title + "»",
                            "Рассылка сохранена для остальных чатов",
                            null,
                            null);
                }
        );
    }

    public static View createChatActiveBannerView(
            BaseFragment fragment,
            int account,
            long dialogId,
            String chatTitle,
            Theme.ResourcesProvider rp,
            Runnable onChanged) {
        Context ctx = fragment != null && fragment.getContext() != null
                ? fragment.getContext()
                : (fragment != null ? fragment.getParentActivity() : null);
        ChatActiveBannerView view = new ChatActiveBannerView(ctx, rp);
        view.setOnClickListener(v -> showChatBroadcastControlSheet(fragment, account, dialogId, chatTitle, onChanged));
        view.pauseButton.setOnClickListener(v -> handleChatQuickPauseAction(fragment, account, dialogId, chatTitle, onChanged));
        view.bind(account, dialogId, rp);
        return view;
    }

    public static void bindChatActiveBannerView(
            View bannerView,
            int account,
            long dialogId,
            Theme.ResourcesProvider rp) {
        if (bannerView instanceof ChatActiveBannerView) {
            ((ChatActiveBannerView) bannerView).bind(account, dialogId, rp);
        }
    }

    private static final class ChatActiveBannerView extends LinearLayout {
        private final ImageView iconView;
        private final TextView titleView;
        final TextView pauseButton;

        ChatActiveBannerView(Context ctx, Theme.ResourcesProvider rp) {
            super(ctx);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));

            iconView = new ImageView(ctx);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iconView.setImageResource(R.drawable.msg_send);
            addView(iconView, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            titleView = new TextView(ctx);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            titleView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            pauseButton = new TextView(ctx);
            pauseButton.setText("Пауза");
            pauseButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            pauseButton.setTypeface(AndroidUtilities.bold());
            pauseButton.setSingleLine(true);
            pauseButton.setGravity(Gravity.CENTER);
            pauseButton.setMinHeight(AndroidUtilities.dp(28));
            pauseButton.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(4), AndroidUtilities.dp(12), AndroidUtilities.dp(4));
            addView(pauseButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            applyColors(rp);
        }

        void bind(int account, long dialogId, Theme.ResourcesProvider rp) {
            List<ColgramColemailerEngine.BroadcastCampaign> active =
                    ColgramNativeColemailerBridge.getActiveCampaignsForDialog(account, dialogId);
            if (active.size() > 1) {
                titleView.setText("Рассылка активна (" + active.size() + ")");
            } else if (active.size() == 1) {
                ColgramColemailerEngine.BroadcastCampaign c = active.get(0);
                if (!TextUtils.isEmpty(c.name) && !ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME.equals(c.name)) {
                    titleView.setText("Рассылка активна · " + c.name);
                } else {
                    titleView.setText("Рассылка активна");
                }
            } else {
                titleView.setText("Рассылка активна");
            }
            applyColors(rp);
        }

        private void applyColors(Theme.ResourcesProvider rp) {
            setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 2));
            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            if (accent == 0) accent = ColgramMenuChrome.COLOR_BLUE;
            iconView.setColorFilter(ColgramMenuChrome.COLOR_EMERALD, PorterDuff.Mode.SRC_IN);
            int titleColor = Theme.getColor(Theme.key_chat_topPanelTitle, rp);
            if (titleColor == 0) titleColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            titleView.setTextColor(titleColor);
            int pauseAccent = ColgramMenuChrome.COLOR_AMBER;
            int pillBg = ColgramUiKit.withAlpha(pauseAccent, Theme.isCurrentThemeDark() ? 0x36 : 0x22);
            int pillRipple = ColgramUiKit.withAlpha(pauseAccent, 0x44);
            pauseButton.setBackground(ColgramUiKit.makeRippleCardBg(pillBg, pillRipple, 999f, 0, 0f));
            int cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
            int pauseInk = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    pauseAccent, cardBg, 0xFFFDE68A, 0xFFB45309, 4.5);
            pauseButton.setTextColor(pauseInk);
        }
    }

    @Override
    public View createView(Context context) {
        ColgramConfig.init(context);

        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Рассыльщик по папкам");
        ColgramMenuChrome.styleActionBar(actionBar);

        ActionBarMenu menu = actionBar.createMenu();
        View startItem = menu.addItem(MENU_START, R.drawable.msg_send);
        startItem.setContentDescription("Запустить рассылку");
        startItem.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_colemailer_start");
        View helpItem = menu.addItem(MENU_HELP, R.drawable.msg_info);
        helpItem.setContentDescription("Интерактивный гайд");
        helpItem.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_colemailer_help");

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_START) {
                    confirmAndStartRun();
                } else if (id == MENU_HELP) {
                    ColgramGuideSheet.showGuide(ColgramBroadcastActivity.this, ColgramGuideSheet.GUIDE_COLEMAILER);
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
        listView.post(() -> {
            if (listView != null && listView.isAttachedToWindow()) {
                ColgramMenuChrome.Motion.playSectionIconPop(listView);
            }
        });

        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) return;
            handleRowClick(view, rows.get(position));
        });

        ColgramNativeColemailerBridge.setRunProgressListener(runProgressListener);
        ColgramNativeColemailerBridge.addBroadcastStateListener(broadcastStateListener);

        if (focusFolderId > 0 && !focusFolderAutoApplied) {
            focusFolderAutoApplied = true;
            cachedFolders = ColgramNativeColemailerBridge.listAvailableFolders(currentAccount);
            if (TextUtils.isEmpty(focusFolderName)) {
                for (ColgramNativeColemailerBridge.FolderInfo fi : cachedFolders) {
                    if (fi.id == focusFolderId && !TextUtils.isEmpty(fi.name)) {
                        focusFolderName = fi.name;
                        break;
                    }
                }
            }
            ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
            if (camp.folderIds.isEmpty()) {
                camp.folderIds.add(focusFolderId);
                if (!TextUtils.isEmpty(focusFolderName)) {
                    camp.folderNames.add(focusFolderName);
                    if (TextUtils.isEmpty(camp.folderName)) {
                        camp.folderName = focusFolderName;
                    }
                }
                ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
            }
        }

        refreshFoldersAndCount();
        return fragmentView;
    }

    @Override
    public void onPause() {
        if (listView != null) {
            for (int i = 0; i < listView.getChildCount(); i++) {
                View ch = listView.getChildAt(i);
                if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                    ((ColgramMenuChrome.HeroBannerCell) ch).setLivePulse(false, 0);
                } else if (ch instanceof SavedCampaignRowCell) {
                    ((SavedCampaignRowCell) ch).statusPulseDot.stopAnim();
                }
            }
        }
        super.onPause();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!destroyed && listAdapter != null) {
            rebuildRows();
        }
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        progressRefreshScheduled = false;
        dismissActiveTemplateSheet();
        ColgramNativeColemailerBridge.clearRunProgressListener(runProgressListener);
        ColgramNativeColemailerBridge.removeBroadcastStateListener(broadcastStateListener);
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onFragmentDestroy();
    }

    private void dismissActiveTemplateSheet() {
        Runnable cleanup = activeTemplateCleanup;
        activeTemplateCleanup = null;
        if (cleanup != null) {
            try {
                cleanup.run();
            } catch (Throwable ignored) {}
        }
        BottomSheet s = activeTemplateSheet;
        activeTemplateSheet = null;
        if (s != null) {
            try {
                if (s.isShowing()) {
                    s.dismiss();
                }
            } catch (Throwable ignored) {}
        }
    }

    private void refreshFoldersAndCount() {
        if (destroyed) return;
        cachedFolders = ColgramNativeColemailerBridge.listAvailableFolders(currentAccount);
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        cachedResolvedCount = ColgramNativeColemailerBridge.resolveCampaignCandidates(currentAccount, camp).size();
        cachedSavedTargetCounts.clear();
        List<ColgramColemailerEngine.BroadcastCampaign> saved = engine.listSavedCampaigns(currentAccount);
        for (int i = 0, n = saved.size(); i < n; i++) {
            ColgramColemailerEngine.BroadcastCampaign sc = saved.get(i);
            int cnt = Math.max(sc.getTargetChatsSnapshot().size(),
                    ColgramNativeColemailerBridge.resolveCampaignCandidates(currentAccount, sc).size());
            cachedSavedTargetCounts.put(sc.name, cnt);
        }
        rebuildRows();
    }

    private void scheduleDebouncedProgressUpdate() {
        if (destroyed) return;
        long now = android.os.SystemClock.uptimeMillis();
        long elapsed = now - lastProgressUiUpdateMs;
        if (elapsed >= PROGRESS_UI_DEBOUNCE_MS) {
            mainHandler.removeCallbacks(debouncedProgressRefreshRunnable);
            progressRefreshScheduled = false;
            applyProgressUiUpdate();
        } else if (!progressRefreshScheduled) {
            progressRefreshScheduled = true;
            mainHandler.postDelayed(debouncedProgressRefreshRunnable, Math.max(16L, PROGRESS_UI_DEBOUNCE_MS - elapsed));
        }
    }

    private void applyProgressUiUpdate() {
        progressRefreshScheduled = false;
        if (destroyed || listAdapter == null) return;
        lastProgressUiUpdateMs = android.os.SystemClock.uptimeMillis();
        ColgramNativeColemailerBridge.RunSnapshot snap = ColgramNativeColemailerBridge.getRunSnapshot();
        int heroIdx = -1;
        int progressIdx = -1;
        for (int i = 0, n = rows.size(); i < n; i++) {
            int vt = rows.get(i).viewType;
            if (vt == ROW_HERO && heroIdx < 0) heroIdx = i;
            else if (vt == ROW_PROGRESS && progressIdx < 0) progressIdx = i;
        }
        if (progressIdx < 0 || !snap.running) {
            rebuildRows();
            return;
        }
        if (heroIdx >= 0) {
            Row prevHero = rows.get(heroIdx);
            String heroSub = snap.paused
                    ? ("На паузе: " + snap.processed + "/" + snap.total)
                    : ("Отправка: " + snap.processed + "/" + snap.total);
            rows.set(heroIdx, new Row(ROW_HERO, prevHero.title, heroSub,
                    prevHero.checked, prevHero.actionId, prevHero.iconRes, prevHero.iconColor));
            listAdapter.notifyItemChanged(heroIdx);
        }
        Row prevProg = rows.get(progressIdx);
        rows.set(progressIdx, new Row(ROW_PROGRESS,
                snap.paused ? "Пауза" : "Идёт отправка",
                snap.currentChatTitle,
                !snap.paused || prevProg.iconColor > 0,
                ACT_NONE, 0, prevProg.iconColor));
        listAdapter.notifyItemChanged(progressIdx);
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
            case ACT_SEND_INSTRUCTION_SAVED: {
                if (!ColgramConfig.isColemailerCommandsEnabled()) {
                    ColgramConfig.setColemailerCommandsEnabled(true);
                }
                boolean sent = ColgramNativeColemailerBridge.sendInstructionToSavedMessages(currentAccount);
                ColgramUiKit.showNotice(this, R.drawable.msg_bots,
                        sent ? "Инструкция !инструкция отправлена в «Избранное»"
                                : "Не удалось отправить в «Избранное» — войдите в аккаунт", !sent);
                rebuildRows();
                break;
            }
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
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Текущая отправка на паузе (автоповтор по расписанию не изменён)", false);
                    }
                    rebuildRows();
                }
                break;
            }
            case ACT_STOP_RUN:
                ColgramNativeColemailerBridge.stopActiveRun();
                ColgramUiKit.showNotice(this, R.drawable.msg_delete, "Текущая отправка остановлена (автоповтор по расписанию остаётся активным)", false);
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
            case ACT_FOCUS_CHAT_TOGGLE_INCLUDE: {
                if (focusDialogId != 0L) {
                    boolean included = camp.includeChatIds.contains(focusDialogId)
                            && !camp.excludeChatIds.contains(focusDialogId);
                    if (included) {
                        camp.includeChatIds.remove(focusDialogId);
                        ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                "Чат убран из принудительно включённых", false);
                    } else {
                        camp.excludeChatIds.remove(focusDialogId);
                        camp.includeChatIds.add(focusDialogId);
                        ColgramUiKit.showNotice(this, R.drawable.msg_send,
                                "Чат добавлен в рассылку", false);
                    }
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                }
                break;
            }
            case ACT_FOCUS_CHAT_ONLY: {
                if (focusDialogId != 0L) {
                    camp.folderIds.clear();
                    camp.folderNames.clear();
                    camp.folderName = "";
                    camp.includeChatIds.clear();
                    camp.excludeChatIds.clear();
                    camp.targetChats.clear();
                    camp.includeChatIds.add(focusDialogId);
                    camp.targetChats.add(focusDialogId);
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                    String label = TextUtils.isEmpty(focusTitle) ? ("ID " + focusDialogId) : focusTitle;
                    ColgramUiKit.showNotice(this, R.drawable.msg_send,
                            "Рассылка настроена ТОЛЬКО для «" + label + "»", false);
                }
                break;
            }
            case ACT_FOCUS_CHAT_TOGGLE_EXCLUDE: {
                if (focusDialogId != 0L) {
                    boolean excluded = camp.excludeChatIds.contains(focusDialogId);
                    if (excluded) {
                        camp.excludeChatIds.remove(focusDialogId);
                        ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                "Исключение снято для этого чата", false);
                    } else {
                        camp.includeChatIds.remove(focusDialogId);
                        camp.excludeChatIds.add(focusDialogId);
                        ColgramUiKit.showNotice(this, R.drawable.msg_block,
                                "Чат исключён из рассылки", false);
                    }
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                }
                break;
            }
            case ACT_FOCUS_FOLDER_TOGGLE: {
                if (focusFolderId > 0) {
                    boolean hadId = camp.folderIds.contains(focusFolderId);
                    boolean hadName = !TextUtils.isEmpty(focusFolderName) && camp.folderNames.contains(focusFolderName);
                    if (hadId || hadName) {
                        camp.folderIds.remove(focusFolderId);
                        if (!TextUtils.isEmpty(focusFolderName)) camp.folderNames.remove(focusFolderName);
                    } else {
                        camp.folderIds.add(focusFolderId);
                        if (!TextUtils.isEmpty(focusFolderName)) camp.folderNames.add(focusFolderName);
                    }
                    camp.folderName = camp.folderNames.isEmpty() ? "" : camp.folderNames.iterator().next();
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                }
                break;
            }
            case ACT_FOCUS_FOLDER_ONLY: {
                if (focusFolderId > 0) {
                    camp.folderIds.clear();
                    camp.folderNames.clear();
                    camp.includeChatIds.clear();
                    camp.excludeChatIds.clear();
                    camp.folderIds.add(focusFolderId);
                    if (!TextUtils.isEmpty(focusFolderName)) {
                        camp.folderNames.add(focusFolderName);
                        camp.folderName = focusFolderName;
                    } else {
                        camp.folderName = "";
                    }
                    engine.addOrUpdateCampaign(camp);
                    refreshFoldersAndCount();
                    String fname = TextUtils.isEmpty(focusFolderName) ? ("#" + focusFolderId) : focusFolderName;
                    ColgramUiKit.showNotice(this, R.drawable.msg_folders,
                            "Выбрана ТОЛЬКО папка «" + fname + "»", false);
                }
                break;
            }
            case ACT_PAUSE_ALL_ACTIVE:
                pauseAllRunningBroadcasts();
                break;
            case ACT_SAVED_CAMPAIGN_CLICK:
                if (!TextUtils.isEmpty(row.campaignName)) {
                    showSavedCampaignActionSheet(row.campaignName);
                }
                break;
            case ACT_FIX_BG_PERMS:
                handleBackgroundReliabilityFixClick(row.checked, row.iconColor != 0);
                break;
            default:
                break;
        }
    }

    private void pauseAllRunningBroadcasts() {
        final List<String> paused = ColgramNativeColemailerBridge.pauseAllActiveCampaigns(currentAccount);
        refreshFoldersAndCount();
        if (paused.isEmpty()) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Сейчас нет активных рассылок", false);
            return;
        }
        showBroadcastBulletin(
                this,
                "Все рассылки на паузе (сохранены)",
                "Приостановлено: " + paused.size() + " · настройки сохранены",
                "Включить",
                () -> {
                    ColgramNativeColemailerBridge.resumeCampaignsByName(currentAccount, paused);
                    refreshFoldersAndCount();
                    showBroadcastBulletin(this, "Рассылки возобновлены", null, null, null);
                });
    }

    private void showSavedCampaignActionSheet(String campaignName) {
        showCampaignQuickActionsSheet(
                this,
                currentAccount,
                campaignName,
                focusDialogId,
                focusTitle,
                this::refreshFoldersAndCount,
                () -> openEditOptionsForCampaign(campaignName));
    }

    private void openEditOptionsForCampaign(String campaignName) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        editingCampaignName = TextUtils.isEmpty(campaignName)
                ? ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME
                : campaignName;
        refreshFoldersAndCount();
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(4);
        items.add(ColgramUiKit.ChoiceItem.of(
                "Текст и форматирование",
                TextUtils.isEmpty(camp.text) ? "Задать текст, эмодзи и кнопки" : camp.text,
                R.drawable.msg_edit));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Медиа-вложение",
                TextUtils.isEmpty(camp.mediaPath) ? "Прикрепить фото / видео / файл" : new File(camp.mediaPath).getName(),
                R.drawable.msg_filehq));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Целевые чаты и группы",
                "Включить / исключить чаты вручную",
                R.drawable.msg_groups));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Расписание и интервал",
                ColgramNativeColemailerBridge.formatCampaignScheduleSummary(camp),
                R.drawable.msg_retry));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_edit,
                "Редактировать: " + formatCampaignDisplayName(camp),
                "Все изменения сохраняются автоматически",
                items,
                idx -> {
                    if (idx == 0) {
                        showTemplateEditorSheet();
                    } else if (idx == 1) {
                        showMediaActionSheet();
                    } else if (idx == 2) {
                        showIncludeExcludeSheet();
                    } else if (idx == 3) {
                        showRepeatEditorSheet();
                    }
                }
        );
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

        int cap = Math.min(all.size(), 200);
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
                        camp.mode = ColgramColemailerEngine.MODE_INTERVAL;
                        camp.intervalSec = 0L;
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
        dismissActiveTemplateSheet();

        final ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        final boolean[] allowHandleDismiss = new boolean[]{false};
        final AtomicBoolean dismissed = new AtomicBoolean(false);
        final AtomicBoolean resourcesCleaned = new AtomicBoolean(false);
        final int[] lastSel = new int[]{0, 0};
        final int[] pendingStyleFlags = new int[]{0};
        final int[] pendingInsert = new int[]{0, 0};
        final boolean[] suppressWatchers = new boolean[]{false};
        final boolean[] applyingPending = new boolean[]{false};
        final EmojiView[] emojiViewRef = new EmojiView[]{null};
        final FrameLayout[] emojiDrawerRef = new FrameLayout[]{null};
        final ScrollView[] scrollRef = new ScrollView[]{null};
        final EditTextCaption[] editRef = new EditTextCaption[]{null};

        final TextView[] fmtEmojiBtnRef = new TextView[1];
        final TextView[] fmtBoldBtnRef = new TextView[1];
        final TextView[] fmtItalicBtnRef = new TextView[1];
        final TextView[] fmtUnderlineBtnRef = new TextView[1];
        final TextView[] fmtStrikeBtnRef = new TextView[1];
        final TextView[] fmtMonoBtnRef = new TextView[1];
        final TextView[] fmtSpoilerBtnRef = new TextView[1];
        final TextView[] fmtQuoteBtnRef = new TextView[1];
        final TextView[] fmtLinkBtnRef = new TextView[1];
        final TextView[] fmtClearBtnRef = new TextView[1];

        final Runnable[] updateToolbarRef = new Runnable[1];
        final Runnable closeEmojiDrawer = () -> {
            if (emojiDrawerRef[0] != null) {
                emojiDrawerRef[0].setVisibility(View.GONE);
            }
            if (emojiViewRef[0] != null) {
                emojiViewRef[0].setVisibility(View.GONE);
                emojiViewRef[0].setShowing(false);
            }
            if (scrollRef[0] != null) {
                scrollRef[0].requestLayout();
            }
            if (updateToolbarRef[0] != null) {
                updateToolbarRef[0].run();
            }
        };

        final BottomSheet sheet = new BottomSheet(act, true, resourceProvider) {
            @Override
            protected boolean canDismissWithSwipe() {
                return allowHandleDismiss[0];
            }

            @Override
            public void onBackPressed() {
                if (emojiDrawerRef[0] != null && emojiDrawerRef[0].getVisibility() == View.VISIBLE) {
                    closeEmojiDrawer.run();
                    return;
                }
                super.onBackPressed();
            }
        };

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(8),
                AndroidUtilities.dp(16), AndroidUtilities.dp(16) + AndroidUtilities.navigationBarHeight);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        // Drag handle (exclusive swipe-dismiss zone)
        FrameLayout handleZone = new FrameLayout(act);
        handleZone.setPadding(0, AndroidUtilities.dp(4), 0, AndroidUtilities.dp(10));
        handleZone.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) allowHandleDismiss[0] = true;
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) allowHandleDismiss[0] = false;
            return false;
        });
        handleZone.addView(ColgramUiKit.makeDragHandle(act, pal),
                LayoutHelper.createFrame(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP, Gravity.CENTER));
        root.addView(handleZone, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Header
        LinearLayout headerRow = new LinearLayout(act);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout iconBadge = ColgramUiKit.makeIconBadge(
                act,
                R.drawable.msg_edit,
                pal.accentPrimary,
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2A : 0x16),
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x44));
        headerRow.addView(iconBadge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView titleTv = new TextView(act);
        titleTv.setText("Шаблон сообщения");
        titleTv.setTextColor(pal.textPrimary);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleCol.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subTv = new TextView(act);
        subTv.setText("Premium-эмодзи, форматирование и теги получателя");
        subTv.setTextColor(pal.textSecondary);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        titleCol.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
        headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        android.widget.ImageView closeBtn = ColgramMenuChrome.makeSheetCloseButton(act, pal, sheet::dismiss);
        headerRow.addView(closeBtn, LayoutHelper.createLinear(32, 32));
        root.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Scrollable composer body
        int screenH = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                ? AndroidUtilities.displaySize.y : AndroidUtilities.dp(720);
        final int normalMaxScrollH = Math.max(AndroidUtilities.dp(220), Math.min(AndroidUtilities.dp(460), (int) (screenH * 0.56f)));
        final int emojiOpenMaxScrollH = Math.max(AndroidUtilities.dp(150), Math.min(AndroidUtilities.dp(300), (int) (screenH * 0.30f)));

        ScrollView bodyScrollView = new ScrollView(act) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                boolean drawerOpen = emojiDrawerRef[0] != null && emojiDrawerRef[0].getVisibility() == View.VISIBLE;
                int activeMax = drawerOpen ? emojiOpenMaxScrollH : normalMaxScrollH;
                int hSize = MeasureSpec.getSize(heightMeasureSpec);
                int capped = hSize > 0 ? Math.min(hSize, activeMax) : activeMax;
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST));
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                allowHandleDismiss[0] = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                allowHandleDismiss[0] = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onTouchEvent(ev);
            }
        };
        bodyScrollView.setVerticalScrollBarEnabled(true);
        bodyScrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scrollRef[0] = bodyScrollView;

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, AndroidUtilities.dp(2), 0, AndroidUtilities.dp(4));
        bodyScrollView.addView(body, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        // 1-tap Formatting Toolbar
        HorizontalScrollView fmtScroll = new HorizontalScrollView(act);
        fmtScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout fmtBar = new LinearLayout(act);
        fmtBar.setOrientation(LinearLayout.HORIZONTAL);
        fmtBar.setGravity(Gravity.CENTER_VERTICAL);

        fmtEmojiBtnRef[0] = makeTemplateFormatPill(act, pal, "Эмодзи", AndroidUtilities.bold(), 0);
        fmtBoldBtnRef[0] = makeTemplateFormatPill(act, pal, "B", AndroidUtilities.bold(), 0);
        fmtItalicBtnRef[0] = makeTemplateFormatPill(act, pal, "I", AndroidUtilities.getTypeface("fonts/ritalic.ttf"), 0);
        fmtUnderlineBtnRef[0] = makeTemplateFormatPill(act, pal, "U", null, Paint.UNDERLINE_TEXT_FLAG);
        fmtStrikeBtnRef[0] = makeTemplateFormatPill(act, pal, "S", null, Paint.STRIKE_THRU_TEXT_FLAG);
        fmtMonoBtnRef[0] = makeTemplateFormatPill(act, pal, "Mono", Typeface.MONOSPACE, 0);
        fmtSpoilerBtnRef[0] = makeTemplateFormatPill(act, pal, "Спойлер", AndroidUtilities.bold(), 0);
        fmtQuoteBtnRef[0] = makeTemplateFormatPill(act, pal, "Цитата", AndroidUtilities.bold(), 0);
        fmtLinkBtnRef[0] = makeTemplateFormatPill(act, pal, "Ссылка", null, 0);
        fmtClearBtnRef[0] = makeTemplateFormatPill(act, pal, "Сброс", AndroidUtilities.bold(), 0);

        TextView[] fmtButtons = new TextView[]{
                fmtEmojiBtnRef[0], fmtBoldBtnRef[0], fmtItalicBtnRef[0], fmtUnderlineBtnRef[0],
                fmtStrikeBtnRef[0], fmtMonoBtnRef[0], fmtSpoilerBtnRef[0], fmtQuoteBtnRef[0],
                fmtLinkBtnRef[0], fmtClearBtnRef[0]
        };
        for (int i = 0; i < fmtButtons.length; i++) {
            fmtBar.addView(fmtButtons[i], LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, i == fmtButtons.length - 1 ? 0 : 6, 0));
        }
        fmtScroll.addView(fmtBar, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        body.addView(fmtScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // 1-tap Template Variable Chips Row
        HorizontalScrollView varScroll = new HorizontalScrollView(act);
        varScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout varBar = new LinearLayout(act);
        varBar.setOrientation(LinearLayout.HORIZONTAL);
        varBar.setGravity(Gravity.CENTER_VERTICAL);
        String[] placeholders = new String[]{"{name}", "{first_name}", "{username}", "{time}"};
        for (int i = 0; i < placeholders.length; i++) {
            final String token = placeholders[i];
            TextView chip = ColgramUiKit.makePillChip(
                    act,
                    token,
                    ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x26 : 0x14),
                    pal.accentPrimary,
                    ColgramUiKit.withAlpha(pal.accentPrimary, 0x44));
            chip.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(5), AndroidUtilities.dp(10), AndroidUtilities.dp(5));
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            chip.setOnClickListener(v -> {
                EditTextCaption et = editRef[0];
                if (et == null) return;
                Editable ed = et.getText();
                if (ed == null) return;
                int[] sel = resolveTemplateSelection(et, ed, lastSel);
                ed.replace(sel[0], sel[1], token);
                int nextPos = sel[0] + token.length();
                et.setSelection(nextPos, nextPos);
                lastSel[0] = nextPos;
                lastSel[1] = nextPos;
                if (updateToolbarRef[0] != null) updateToolbarRef[0].run();
            });
            varBar.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, i == placeholders.length - 1 ? 0 : 6, 0));
        }
        varScroll.addView(varBar, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        body.addView(varScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Telegram-native EditTextCaption supporting Premium AnimatedEmojiSpan, QuoteSpan, TextStyleSpan, URLSpanReplacement
        final EditTextCaption editText = new EditTextCaption(act, resourceProvider) {
            @Override
            public boolean onTextContextMenuItem(int id) {
                if (id == android.R.id.paste) {
                    if (handleTemplateRichPaste(this, lastSel, suppressWatchers, applyingPending, pendingInsert, updateToolbarRef[0])) {
                        return true;
                    }
                }
                return super.onTextContextMenuItem(id);
            }

            @Override
            protected void extendActionMode(ActionMode mode, Menu menu) {
                ChatActivity.fillActionModeMenu(menu, null, true, true);
                super.extendActionMode(mode, menu);
            }

            @Override
            protected void onSelectionChanged(int selStart, int selEnd) {
                super.onSelectionChanged(selStart, selEnd);
                if (suppressWatchers[0]) return;
                int len = getText() != null ? getText().length() : 0;
                int a = Math.max(0, Math.min(selStart, len));
                int b = Math.max(0, Math.min(selEnd, len));
                if (a > b) {
                    int t = a;
                    a = b;
                    b = t;
                }
                lastSel[0] = a;
                lastSel[1] = b;
                if (updateToolbarRef[0] != null) {
                    updateToolbarRef[0].run();
                }
            }
        };
        editRef[0] = editText;
        editText.setAllowTextEntitiesIntersection(true);
        editText.quoteColor = pal.accentPrimary;
        if (Build.VERSION.SDK_INT >= 28) {
            editText.setFallbackLineSpacing(false);
        }
        editText.setHint("Привет, {first_name}! Добавьте текст, Premium-эмодзи и стили…");
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        editText.setTextColor(pal.textPrimary);
        editText.setHintTextColor(pal.textSecondary);
        editText.setCursorColor(pal.accentPrimary);
        editText.setCursorSize(AndroidUtilities.dp(19));
        editText.setCursorWidth(1.6f);
        editText.setHandlesColor(pal.accentPrimary);
        editText.setHighlightColor(ColgramUiKit.withAlpha(pal.accentPrimary, 0x38));
        editText.setLinkTextColor(pal.accentPrimary);
        editText.setBackground(null);
        editText.setPadding(0, 0, 0, 0);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        editText.setSingleLine(false);
        editText.setMinLines(4);
        editText.setMaxLines(9);
        editText.setGravity(Gravity.TOP | Gravity.START);
        editText.setVerticalScrollBarEnabled(true);

        // Restore existing template + entities + buttons with exact QuoteSpan ordering
        Paint.FontMetricsInt initFm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
        SpannableStringBuilder initSsb = buildEditableSpannableFromEntities(
                camp.text, camp.getEntitiesSnapshot(), camp.getButtonsSnapshot(), initFm, true);
        suppressWatchers[0] = true;
        try {
            editText.setText(initSsb);
            int initLen = editText.getText() != null ? editText.getText().length() : 0;
            editText.setSelection(initLen, initLen);
            lastSel[0] = initLen;
            lastSel[1] = initLen;
        } finally {
            suppressWatchers[0] = false;
        }
        editText.updateAnimatedEmoji(true);
        editText.invalidateQuotes(true);

        editText.setOnTouchListener((v, ev) -> {
            allowHandleDismiss[0] = false;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                closeEmojiDrawer.run();
            }
            if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && v.getParent() != null) {
                v.getParent().requestDisallowInterceptTouchEvent(false);
            }
            return false;
        });

        editText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (suppressWatchers[0] || applyingPending[0]) return;
                if (pendingStyleFlags[0] != 0 && count > 0) {
                    pendingInsert[0] = start;
                    pendingInsert[1] = count;
                } else {
                    pendingInsert[1] = 0;
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (suppressWatchers[0] || applyingPending[0]) return;
                if (s != null && pendingStyleFlags[0] != 0 && pendingInsert[1] > 0) {
                    int applyStart = Math.max(0, pendingInsert[0]);
                    int applyEnd = Math.min(s.length(), pendingInsert[0] + pendingInsert[1]);
                    pendingInsert[1] = 0;
                    if (applyStart < applyEnd) {
                        applyingPending[0] = true;
                        try {
                            TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
                            run.flags = pendingStyleFlags[0];
                            MediaDataController.addStyleToText(new TextStyleSpan(run), applyStart, applyEnd, s, true);
                            if ((pendingStyleFlags[0] & TextStyleSpan.FLAG_STYLE_SPOILER) != 0) {
                                editText.invalidateEffects();
                            }
                        } finally {
                            applyingPending[0] = false;
                        }
                    }
                }
                if (updateToolbarRef[0] != null) updateToolbarRef[0].run();
            }
        });

        LinearLayout inputBox = ColgramUiKit.makeInputContainer(act, pal, editText, false);
        inputBox.setClipChildren(false);
        inputBox.setClipToPadding(false);
        body.addView(inputBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        TextView footerHint = new TextView(act);
        footerHint.setText("Кнопки внизу сообщения: [Сайт](https://example.com) || [Канал](https://t.me/...)");
        footerHint.setTextColor(pal.textSecondary);
        footerHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        body.addView(footerHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        root.addView(bodyScrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Embedded native EmojiView drawer OUTSIDE ScrollView (prevents RecyclerListView/ScrollView gesture conflict)
        FrameLayout emojiDrawerContainer = new FrameLayout(act);
        emojiDrawerContainer.setVisibility(View.GONE);
        emojiDrawerContainer.setPadding(AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1), AndroidUtilities.dp(1));
        emojiDrawerContainer.setBackground(ColgramUiKit.makeRoundedBg(
                pal.cardSurface, ColgramUiKit.CARD_RADIUS_DP, pal.borderSubtle, 1f));
        if (Build.VERSION.SDK_INT >= 21) {
            emojiDrawerContainer.setClipToOutline(true);
        }
        emojiDrawerRef[0] = emojiDrawerContainer;
        root.addView(emojiDrawerContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 260, 0, 0, 0, 8));

        // Toolbar updater
        updateToolbarRef[0] = () -> {
            boolean emojiOpen = emojiDrawerContainer.getVisibility() == View.VISIBLE;
            fmtEmojiBtnRef[0].setText(emojiOpen ? "Клавиатура" : "Эмодзи");
            styleTemplateFormatPill(fmtEmojiBtnRef[0], pal, emojiOpen);
            Editable ed = editText.getText();
            int[] sel = resolveTemplateSelection(editText, ed, lastSel);
            int start = sel[0];
            int end = sel[1];
            int activeFlags = (start < end) ? editText.getCurrentStyle(start, end) : pendingStyleFlags[0];
            styleTemplateFormatPill(fmtBoldBtnRef[0], pal, (activeFlags & TextStyleSpan.FLAG_STYLE_BOLD) != 0);
            styleTemplateFormatPill(fmtItalicBtnRef[0], pal, (activeFlags & TextStyleSpan.FLAG_STYLE_ITALIC) != 0);
            styleTemplateFormatPill(fmtUnderlineBtnRef[0], pal, (activeFlags & TextStyleSpan.FLAG_STYLE_UNDERLINE) != 0);
            styleTemplateFormatPill(fmtStrikeBtnRef[0], pal, (activeFlags & TextStyleSpan.FLAG_STYLE_STRIKE) != 0);
            styleTemplateFormatPill(fmtMonoBtnRef[0], pal, (activeFlags & TextStyleSpan.FLAG_STYLE_MONO) != 0);
            styleTemplateFormatPill(fmtSpoilerBtnRef[0], pal, (activeFlags & TextStyleSpan.FLAG_STYLE_SPOILER) != 0);
            styleTemplateFormatPill(fmtQuoteBtnRef[0], pal, findIntersectingTemplateQuotes(ed, start, end).length > 0);
            boolean linkActive = false;
            if (ed != null) {
                URLSpanReplacement[] urls = ed.getSpans(start, end, URLSpanReplacement.class);
                if (urls != null) {
                    for (URLSpanReplacement u : urls) {
                        int ss = ed.getSpanStart(u);
                        int se = ed.getSpanEnd(u);
                        if (start == end ? (ss <= start && start <= se) : (se > start && ss < end)) {
                            linkActive = true;
                            break;
                        }
                    }
                }
            }
            styleTemplateFormatPill(fmtLinkBtnRef[0], pal, linkActive);
            styleTemplateFormatPill(fmtClearBtnRef[0], pal, false);
        };
        editText.setDelegate(updateToolbarRef[0]::run);

        // Wire toolbar buttons
        fmtEmojiBtnRef[0].setOnClickListener(v -> {
            if (emojiDrawerContainer.getVisibility() == View.VISIBLE) {
                closeEmojiDrawer.run();
                editText.requestFocus();
                AndroidUtilities.showKeyboard(editText);
                return;
            }
            AndroidUtilities.hideKeyboard(editText);
            if (emojiViewRef[0] == null) {
                EmojiView ev = new EmojiView(
                        ColgramBroadcastActivity.this,
                        true,
                        false,
                        false,
                        act,
                        false,
                        null,
                        null,
                        true,
                        resourceProvider,
                        false);
                ev.allowEmojisForNonPremium(false);
                ev.forceHideSettingsButton();
                ev.setAllow(true, false, false, false);
                ev.emojiCacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
                ev.setVisibility(View.GONE);
                ev.didReceivedNotification(
                        NotificationCenter.stickersDidLoad,
                        currentAccount,
                        MediaDataController.TYPE_EMOJIPACKS,
                        Boolean.TRUE);
                MediaDataController.getInstance(currentAccount).checkStickers(MediaDataController.TYPE_EMOJIPACKS);
                ev.setDelegate(new EmojiView.EmojiViewDelegate() {
                    @Override
                    public boolean onBackspace() {
                        if (editText.length() == 0) return false;
                        editText.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
                        return true;
                    }

                    @Override
                    public void onEmojiSelected(String symbol) {
                        if (dismissed.get() || TextUtils.isEmpty(symbol)) return;
                        Editable ed = editText.getText();
                        if (ed == null) return;
                        int[] sel = resolveTemplateSelection(editText, ed, lastSel);
                        Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
                        CharSequence replaced = Emoji.replaceEmoji(symbol, fm, false, null);
                        if (replaced == null) replaced = symbol;
                        ed.replace(sel[0], sel[1], replaced);
                        int nextPos = sel[0] + replaced.length();
                        editText.setSelection(nextPos, nextPos);
                        lastSel[0] = nextPos;
                        lastSel[1] = nextPos;
                        updateToolbarRef[0].run();
                    }

                    @Override
                    public void onCustomEmojiSelected(long documentId, TLRPC.Document document, String emoticon, boolean isRecent) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (dismissed.get()) return;
                            long docId = document != null ? document.id : documentId;
                            if (docId == 0L) return;
                            Editable ed = editText.getText();
                            if (ed == null) return;
                            int[] sel = resolveTemplateSelection(editText, ed, lastSel);
                            Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
                            String fallback = !TextUtils.isEmpty(emoticon) ? emoticon : "\uD83D\uDE00";
                            SpannableString emoji = new SpannableString(fallback);
                            AnimatedEmojiSpan span = document != null
                                    ? new AnimatedEmojiSpan(document, fm)
                                    : new AnimatedEmojiSpan(docId, fm);
                            if (!isRecent) {
                                span.fromEmojiKeyboard = true;
                            }
                            span.cacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
                            emoji.setSpan(span, 0, emoji.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            ed.replace(sel[0], sel[1], emoji);
                            int nextPos = sel[0] + emoji.length();
                            editText.setSelection(nextPos, nextPos);
                            lastSel[0] = nextPos;
                            lastSel[1] = nextPos;
                            editText.updateAnimatedEmoji(true);
                            updateToolbarRef[0].run();
                        });
                    }

                    @Override
                    public void onAnimatedEmojiUnlockClick() {
                        ColgramUiKit.showNotice(ColgramBroadcastActivity.this, R.drawable.msg_info,
                                "Премиум-эмодзи доступны с Telegram Premium (бесплатные паки работают всегда)", false);
                    }
                });
                emojiViewRef[0] = ev;
                emojiDrawerContainer.removeAllViews();
                emojiDrawerContainer.addView(ev, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            }
            emojiDrawerContainer.setVisibility(View.VISIBLE);
            emojiViewRef[0].setVisibility(View.VISIBLE);
            emojiViewRef[0].setShowing(true);
            emojiViewRef[0].onOpen(true, false);
            bodyScrollView.requestLayout();
            updateToolbarRef[0].run();
        });

        View.OnClickListener styleToggleFactory = v -> {
            Object tag = v.getTag();
            if (!(tag instanceof Integer)) return;
            int flag = (Integer) tag;
            Editable ed = editText.getText();
            int[] sel = resolveTemplateSelection(editText, ed, lastSel);
            if (ed != null && sel[0] < sel[1]) {
                editText.setSelection(sel[0], sel[1]);
                editText.setSelectionOverride(-1, -1);
                editText.toggleStyleForSelection(flag);
            } else {
                if ((pendingStyleFlags[0] & flag) == 0) {
                    if (flag == TextStyleSpan.FLAG_STYLE_MONO) {
                        pendingStyleFlags[0] = TextStyleSpan.FLAG_STYLE_MONO;
                    } else {
                        pendingStyleFlags[0] &= ~TextStyleSpan.FLAG_STYLE_MONO;
                        pendingStyleFlags[0] |= flag;
                    }
                } else {
                    pendingStyleFlags[0] &= ~flag;
                }
            }
            updateToolbarRef[0].run();
        };
        fmtBoldBtnRef[0].setTag(TextStyleSpan.FLAG_STYLE_BOLD);
        fmtBoldBtnRef[0].setOnClickListener(styleToggleFactory);
        fmtItalicBtnRef[0].setTag(TextStyleSpan.FLAG_STYLE_ITALIC);
        fmtItalicBtnRef[0].setOnClickListener(styleToggleFactory);
        fmtUnderlineBtnRef[0].setTag(TextStyleSpan.FLAG_STYLE_UNDERLINE);
        fmtUnderlineBtnRef[0].setOnClickListener(styleToggleFactory);
        fmtStrikeBtnRef[0].setTag(TextStyleSpan.FLAG_STYLE_STRIKE);
        fmtStrikeBtnRef[0].setOnClickListener(styleToggleFactory);
        fmtMonoBtnRef[0].setTag(TextStyleSpan.FLAG_STYLE_MONO);
        fmtMonoBtnRef[0].setOnClickListener(styleToggleFactory);
        fmtSpoilerBtnRef[0].setTag(TextStyleSpan.FLAG_STYLE_SPOILER);
        fmtSpoilerBtnRef[0].setOnClickListener(styleToggleFactory);

        fmtQuoteBtnRef[0].setOnClickListener(v -> {
            Editable ed = editText.getText();
            if (ed == null) return;
            int[] sel = resolveTemplateSelection(editText, ed, lastSel);
            QuoteSpan.QuoteStyleSpan[] existing = findIntersectingTemplateQuotes(ed, sel[0], sel[1]);
            if (existing.length > 0) {
                int qStart = ed.length();
                int qEnd = 0;
                boolean anyCollapsing = false;
                for (QuoteSpan.QuoteStyleSpan qs : existing) {
                    int ss = ed.getSpanStart(qs);
                    int se = ed.getSpanEnd(qs);
                    if (ss >= 0 && ss < qStart) qStart = ss;
                    if (se > qEnd) qEnd = se;
                    if (qs.span != null && qs.span.isCollapsing) anyCollapsing = true;
                }
                int preLen = ed.length();
                removeTemplateQuoteSpans(ed, existing);
                if (!anyCollapsing) {
                    int delta = preLen - ed.length();
                    qEnd = Math.max(qStart, Math.min(ed.length(), qEnd - delta));
                    while (qEnd > qStart && ed.charAt(qEnd - 1) == '\n') qEnd--;
                    if (qStart < qEnd) {
                        editText.setSelection(qStart, qEnd);
                        editText.setSelectionOverride(-1, -1);
                        editText.makeSelectedQuote(true);
                    } else {
                        editText.invalidateQuotes(true);
                        editText.invalidateEffects();
                    }
                } else {
                    editText.invalidateQuotes(true);
                    editText.invalidateEffects();
                }
                updateToolbarRef[0].run();
                return;
            }
            int[] target = (sel[0] < sel[1]) ? sel : expandTemplateLine(ed, sel[0]);
            if (target[0] >= target[1]) {
                ColgramUiKit.showNotice(ColgramBroadcastActivity.this, R.drawable.msg_info,
                        "Введите или выделите строку для цитаты", false);
                return;
            }
            editText.setSelection(target[0], target[1]);
            editText.setSelectionOverride(-1, -1);
            editText.makeSelectedQuote(false);
            updateToolbarRef[0].run();
        });
        fmtQuoteBtnRef[0].setOnLongClickListener(v -> {
            Editable ed = editText.getText();
            if (ed == null) return true;
            int[] sel = resolveTemplateSelection(editText, ed, lastSel);
            QuoteSpan.QuoteStyleSpan[] existing = findIntersectingTemplateQuotes(ed, sel[0], sel[1]);
            int tStart;
            int tEnd;
            if (existing.length > 0) {
                tStart = ed.length();
                tEnd = 0;
                for (QuoteSpan.QuoteStyleSpan qs : existing) {
                    int ss = ed.getSpanStart(qs);
                    int se = ed.getSpanEnd(qs);
                    if (ss >= 0 && ss < tStart) tStart = ss;
                    if (se > tEnd) tEnd = se;
                }
                int preLen = ed.length();
                removeTemplateQuoteSpans(ed, existing);
                int delta = preLen - ed.length();
                tEnd = Math.max(tStart, Math.min(ed.length(), tEnd - delta));
                while (tEnd > tStart && ed.charAt(tEnd - 1) == '\n') tEnd--;
            } else {
                int[] target = (sel[0] < sel[1]) ? sel : expandTemplateLine(ed, sel[0]);
                tStart = target[0];
                tEnd = target[1];
            }
            if (tStart < tEnd) {
                editText.setSelection(tStart, tEnd);
                editText.setSelectionOverride(-1, -1);
                editText.makeSelectedQuote(true);
                updateToolbarRef[0].run();
            }
            return true;
        });

        fmtLinkBtnRef[0].setOnClickListener(v -> {
            Editable ed = editText.getText();
            if (ed == null) return;
            int[] sel = resolveTemplateSelection(editText, ed, lastSel);
            if (sel[0] < sel[1]) {
                editText.setSelection(sel[0], sel[1]);
                editText.setSelectionOverride(-1, -1);
                editText.makeSelectedUrl(updateToolbarRef[0]::run);
                return;
            }
            final int insertPos = sel[0];
            editText.showInputDialog(
                    LocaleController.getString(R.string.CreateLink),
                    LocaleController.getString(R.string.URL),
                    "https://",
                    true,
                    url -> {
                        if (dismissed.get()) return;
                        String clean = url == null ? "" : url.trim();
                        if (clean.isEmpty() || "http://".equalsIgnoreCase(clean) || "https://".equalsIgnoreCase(clean)) {
                            return;
                        }
                        String targetUrl = clean.contains("://") ? clean : ("https://" + clean);
                        Editable curEd = editText.getText();
                        if (curEd == null) return;
                        int pos = Math.max(0, Math.min(insertPos, curEd.length()));
                        SpannableString linked = new SpannableString(clean);
                        linked.setSpan(new URLSpanReplacement(targetUrl), 0, linked.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        curEd.insert(pos, linked);
                        int nextPos = pos + linked.length();
                        editText.setSelection(nextPos, nextPos);
                        lastSel[0] = nextPos;
                        lastSel[1] = nextPos;
                        updateToolbarRef[0].run();
                    });
        });

        fmtClearBtnRef[0].setOnClickListener(v -> {
            pendingStyleFlags[0] = 0;
            Editable ed = editText.getText();
            int[] sel = resolveTemplateSelection(editText, ed, lastSel);
            if (ed != null && sel[0] < sel[1]) {
                editText.setSelection(sel[0], sel[1]);
                editText.setSelectionOverride(-1, -1);
                editText.makeSelectedRegular();
                URLSpanReplacement[] urlSpans = ed.getSpans(sel[0], sel[1], URLSpanReplacement.class);
                if (urlSpans != null) {
                    for (URLSpanReplacement us : urlSpans) {
                        if (us == null) continue;
                        int ss = ed.getSpanStart(us);
                        int se = ed.getSpanEnd(us);
                        ed.removeSpan(us);
                        if (ss >= 0 && ss < sel[0]) {
                            ed.setSpan(new URLSpanReplacement(us.getURL(), us.getTextStyleRun()), ss, sel[0], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        if (se > sel[1] && se <= ed.length()) {
                            ed.setSpan(new URLSpanReplacement(us.getURL(), us.getTextStyleRun()), sel[1], se, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                    }
                }
            }
            updateToolbarRef[0].run();
        });

        updateToolbarRef[0].run();

        // Sticky CTA bar
        LinearLayout ctaBar = new LinearLayout(act);
        ctaBar.setOrientation(LinearLayout.HORIZONTAL);
        TextView cancelBtn = ColgramUiKit.makeCtaButton(
                act, LocaleController.getString(R.string.Cancel),
                pal.cardSurface, pal.textPrimary, true, pal.borderSubtle);
        cancelBtn.setOnClickListener(v -> sheet.dismiss());

        TextView saveBtn = ColgramUiKit.makeCtaButton(
                act, "Сохранить",
                pal.accentPrimary, 0xFFFFFFFF, false, 0);
        saveBtn.setOnClickListener(v -> {
            CharSequence stripped = QuoteSpan.stripNewlineHacks(editText.getTextToUse());
            SpannableStringBuilder copy = stripped == null
                    ? new SpannableStringBuilder()
                    : new SpannableStringBuilder(stripped);
            CharSequence[] box = new CharSequence[]{copy};
            ArrayList<TLRPC.MessageEntity> tl = MediaDataController.getInstance(currentAccount).getEntities(box, true);
            String finalText = box[0] == null ? "" : box[0].toString();
            ColgramColemailerEngine.ParsedPost parsed = ColgramColemailerEngine.extractButtonsFromPost(finalText);
            List<ColgramColemailerEngine.TextEntity> converted =
                    mergeTemplateBlockquoteEntities(
                            ColgramNativeColemailerBridge.fromTlMessageEntities(tl, parsed.body.length()));
            camp.text = parsed.body;
            camp.setEntities(converted);
            camp.buttons.clear();
            camp.buttons.addAll(parsed.buttons);
            ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
            sheet.dismiss();
            rebuildRows();
            ColgramUiKit.showNotice(ColgramBroadcastActivity.this, R.drawable.msg_edit,
                    converted.isEmpty()
                            ? "Шаблон сохранён"
                            : ("Шаблон сохранён (эмодзи/стилей: " + converted.size() + ")"),
                    false);
        });

        ctaBar.addView(cancelBtn, LayoutHelper.createLinear(0, ColgramUiKit.CTA_HEIGHT_DP, 1f, 0, 0, 8, 0));
        ctaBar.addView(saveBtn, LayoutHelper.createLinear(0, ColgramUiKit.CTA_HEIGHT_DP, 1.35f));
        root.addView(ctaBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final Runnable cleanupOnClose = () -> {
            dismissed.set(true);
            if (resourcesCleaned.compareAndSet(false, true)) {
                try { editText.hideActionMode(); } catch (Throwable ignored) {}
                try { editText.closeCreationLinkDialog(true); } catch (Throwable ignored) {}
                try { editText.recycleEmojis(); } catch (Throwable ignored) {}
                EmojiView ev = emojiViewRef[0];
                if (ev != null) {
                    try {
                        NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
                        if (nc != null) {
                            nc.removeObserver(ev, NotificationCenter.stickersDidLoad);
                            nc.removeObserver(ev, NotificationCenter.recentDocumentsDidLoad);
                            nc.removeObserver(ev, NotificationCenter.groupStickersDidLoad);
                        }
                    } catch (Throwable ignored) {}
                    try { ev.onDestroy(); } catch (Throwable ignored) {}
                    emojiViewRef[0] = null;
                }
                emojiDrawerContainer.removeAllViews();
            }
            if (activeTemplateSheet == sheet) {
                activeTemplateSheet = null;
                activeTemplateCleanup = null;
            }
        };
        activeTemplateSheet = sheet;
        activeTemplateCleanup = cleanupOnClose;

        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) { cleanupOnClose.run(); }
        });

        sheet.setCustomView(root);
        try {
            Dialog shown = showDialog(sheet, true, d -> cleanupOnClose.run());
            if (shown == null) {
                sheet.setOnDismissListener(d -> cleanupOnClose.run());
                sheet.show();
            }
        } catch (Throwable err) {
            FileLog.e(err);
            cleanupOnClose.run();
        }
    }

    private SpannableStringBuilder buildEditableSpannableFromEntities(
            String text,
            List<ColgramColemailerEngine.TextEntity> entities,
            List<List<ColgramColemailerEngine.ButtonSpec>> buttons,
            Paint.FontMetricsInt fm,
            boolean forEditable) {
        SpannableStringBuilder ssb = new SpannableStringBuilder(text == null ? "" : text);
        int textLen = ssb.length();
        List<ColgramColemailerEngine.TextEntity> blockquotes = new ArrayList<>();

        if (entities != null && !entities.isEmpty() && textLen > 0) {
            for (int i = 0; i < entities.size(); i++) {
                ColgramColemailerEngine.TextEntity ent = entities.get(i);
                if (ent == null || TextUtils.isEmpty(ent.type) || ent.offset < 0 || ent.length <= 0) continue;
                int s = Math.max(0, Math.min(ent.offset, textLen));
                int e = Math.max(s, Math.min(ent.offset + ent.length, textLen));
                if (e <= s) continue;

                switch (ent.type) {
                    case "bold":
                        applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_BOLD);
                        break;
                    case "italic":
                        applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_ITALIC);
                        break;
                    case "underline":
                        applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_UNDERLINE);
                        break;
                    case "strike":
                        applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_STRIKE);
                        break;
                    case "code":
                        applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_MONO);
                        break;
                    case "spoiler":
                        applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_SPOILER);
                        break;
                    case "pre": {
                        TextStyleSpan.TextStyleRun preRun = new TextStyleSpan.TextStyleRun();
                        preRun.flags = TextStyleSpan.FLAG_STYLE_MONO;
                        preRun.lng = ent.language;
                        ssb.setSpan(
                                new CodeHighlighting.Span(false, 0, preRun, ent.language, ssb.subSequence(s, e).toString()),
                                s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        break;
                    }
                    case "text_url":
                        if (!TextUtils.isEmpty(ent.url)) {
                            ssb.setSpan(new URLSpanReplacement(ent.url), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        break;
                    case "mention_name":
                        if (ent.userId > 0L) {
                            ssb.setSpan(new URLSpanUserMention(Long.toString(ent.userId), 3), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        break;
                    case "custom_emoji":
                        if (ent.documentId != 0L) {
                            TLRPC.Document doc = null;
                            try {
                                doc = AnimatedEmojiDrawable.findDocument(currentAccount, ent.documentId);
                            } catch (Throwable ignored) {}
                            AnimatedEmojiSpan sp = doc != null
                                    ? new AnimatedEmojiSpan(doc, fm)
                                    : new AnimatedEmojiSpan(ent.documentId, fm);
                            sp.cacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
                            ssb.setSpan(sp, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        break;
                    case "blockquote":
                        blockquotes.add(ent);
                        break;
                    default:
                        break;
                }
            }
        }

        Emoji.replaceEmoji(ssb, fm, false, null);

        if (!blockquotes.isEmpty()) {
            List<TemplateQuoteRange> quoteRanges = new ArrayList<>(blockquotes.size());
            for (int i = 0; i < blockquotes.size(); i++) {
                ColgramColemailerEngine.TextEntity bq = blockquotes.get(i);
                int s = Math.max(0, Math.min(bq.offset, ssb.length()));
                int e = Math.max(s, Math.min(bq.offset + bq.length, ssb.length()));
                if (e > s) {
                    quoteRanges.add(new TemplateQuoteRange(s, e, bq.collapsed));
                }
            }
            applyMergedTemplateQuotesDescending(ssb, quoteRanges, forEditable);
        }

        if (buttons != null && !buttons.isEmpty()) {
            String btns = ColgramColemailerEngine.formatButtonsPreview(buttons);
            if (!btns.isEmpty()) {
                if (ssb.length() > 0) {
                    ssb.append("\n\n");
                }
                ssb.append(btns);
            }
        }
        return ssb;
    }

    private static void applySimpleStyleSpan(SpannableStringBuilder ssb, int start, int end, int flag) {
        TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
        run.flags = flag;
        MediaDataController.addStyleToText(new TextStyleSpan(run), start, end, ssb, true);
    }

    private static TextView makeTemplateFormatPill(Context ctx, ColgramAeroStyler.Palette pal,
                                                   String label, Typeface typeface, int extraPaintFlags) {
        TextView pill = ColgramUiKit.makePillChip(ctx, label, pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        pill.setMinWidth(AndroidUtilities.dp(32));
        pill.setMinHeight(AndroidUtilities.dp(30));
        pill.setPadding(AndroidUtilities.dp(9), AndroidUtilities.dp(5), AndroidUtilities.dp(9), AndroidUtilities.dp(5));
        pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        if (typeface != null) {
            pill.setTypeface(typeface);
        }
        if (extraPaintFlags != 0) {
            pill.setPaintFlags(pill.getPaintFlags() | extraPaintFlags);
        }
        return pill;
    }

    private static void styleTemplateFormatPill(TextView pill, ColgramAeroStyler.Palette pal, boolean active) {
        if (pill == null) return;
        pill.setTextColor(active ? pal.accentPrimary : pal.textPrimary);
        pill.setBackground(ColgramUiKit.makeRoundedBg(
                active ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2F : 0x1A) : pal.chipSurface,
                ColgramUiKit.PILL_RADIUS_DP,
                active ? ColgramUiKit.withAlpha(pal.accentPrimary, 0x66) : pal.borderSubtle,
                1f));
    }

    private static int[] resolveTemplateSelection(EditTextCaption et, Editable ed, int[] lastSel) {
        if (et == null || ed == null) return new int[]{0, 0};
        int len = ed.length();
        int s = et.getSelectionStart();
        int e = et.getSelectionEnd();
        if (s < 0 || e < 0) {
            s = lastSel[0];
            e = lastSel[1];
        }
        s = Math.max(0, Math.min(s, len));
        e = Math.max(0, Math.min(e, len));
        if (s > e) {
            int tmp = s;
            s = e;
            e = tmp;
        }
        return new int[]{s, e};
    }

    private static int[] expandTemplateLine(Editable ed, int pos) {
        if (ed == null || ed.length() == 0) return new int[]{0, 0};
        int len = ed.length();
        int p = Math.max(0, Math.min(pos, len));
        int ls = p;
        while (ls > 0 && ed.charAt(ls - 1) != '\n') ls--;
        int le = p;
        while (le < len && ed.charAt(le) != '\n') le++;
        return new int[]{ls, le};
    }

    private static QuoteSpan.QuoteStyleSpan[] findIntersectingTemplateQuotes(Editable ed, int start, int end) {
        if (ed == null) return new QuoteSpan.QuoteStyleSpan[0];
        int[] check = (start == end) ? expandTemplateLine(ed, start) : new int[]{start, end};
        int rStart = check[0];
        int rEnd = check[1];
        if (rStart >= rEnd) {
            return ed.getSpans(start, end, QuoteSpan.QuoteStyleSpan.class);
        }
        QuoteSpan.QuoteStyleSpan[] all = ed.getSpans(rStart, rEnd, QuoteSpan.QuoteStyleSpan.class);
        if (all == null || all.length == 0) return new QuoteSpan.QuoteStyleSpan[0];
        ArrayList<QuoteSpan.QuoteStyleSpan> matches = new ArrayList<>(all.length);
        for (QuoteSpan.QuoteStyleSpan qs : all) {
            int ss = ed.getSpanStart(qs);
            int se = ed.getSpanEnd(qs);
            if (se > rStart && ss < rEnd) matches.add(qs);
        }
        return matches.toArray(new QuoteSpan.QuoteStyleSpan[0]);
    }

    private static void removeTemplateQuoteSpans(Editable ed, QuoteSpan.QuoteStyleSpan[] spans) {
        if (ed == null || spans == null) return;
        for (QuoteSpan.QuoteStyleSpan qs : spans) {
            if (qs == null) continue;
            ed.removeSpan(qs);
            if (qs.span != null) {
                ed.removeSpan(qs.span);
                if (qs.span.collapsedSpan != null) {
                    ed.removeSpan(qs.span.collapsedSpan);
                }
            }
        }
        QuoteSpan.QuoteButtonNewLineSpan[] hacks = ed.getSpans(0, ed.length(), QuoteSpan.QuoteButtonNewLineSpan.class);
        if (hacks != null) {
            for (int i = hacks.length - 1; i >= 0; i--) {
                int hs = ed.getSpanStart(hacks[i]);
                int he = ed.getSpanEnd(hacks[i]);
                ed.removeSpan(hacks[i]);
                if (hs >= 0 && he > hs && he <= ed.length()) {
                    ed.delete(hs, he);
                }
            }
        }
    }

    private static final class TemplateQuoteRange {
        int start;
        int end;
        boolean collapsed;

        TemplateQuoteRange(int start, int end, boolean collapsed) {
            this.start = start;
            this.end = end;
            this.collapsed = collapsed;
        }
    }

    private static final class TemplateOpenTag {
        static final int KIND_NONE = 0;
        static final int KIND_QUOTE = 1;
        static final int KIND_CUSTOM_EMOJI = 2;
        static final int KIND_SPOILER = 3;
        static final int KIND_PRE = 4;
        static final int KIND_CODE = 5;

        final int kind;
        final int start;
        final boolean collapsed;
        final String lang;
        final long documentId;

        TemplateOpenTag(int kind, int start, boolean collapsed, String lang, long documentId) {
            this.kind = kind;
            this.start = start;
            this.collapsed = collapsed;
            this.lang = lang;
            this.documentId = documentId;
        }
    }

    private static final class TemplateHtmlSpanHandler implements Html.TagHandler, ContentHandler {
        private final ArrayList<TemplateQuoteRange> quotes = new ArrayList<>();
        private final ArrayList<int[]> spoilers = new ArrayList<>();
        private final ArrayList<TemplateOpenTag> pres = new ArrayList<>();
        private final ArrayList<int[]> codes = new ArrayList<>();
        private final ArrayList<TemplateOpenTag> customEmojis = new ArrayList<>();

        private final ArrayDeque<Integer> tagKindStack = new ArrayDeque<>();
        private final ArrayDeque<TemplateOpenTag> quoteStack = new ArrayDeque<>();
        private final ArrayDeque<TemplateOpenTag> emojiStack = new ArrayDeque<>();
        private final ArrayDeque<TemplateOpenTag> spoilerStack = new ArrayDeque<>();
        private final ArrayDeque<TemplateOpenTag> preStack = new ArrayDeque<>();
        private final ArrayDeque<TemplateOpenTag> codeStack = new ArrayDeque<>();

        private ContentHandler wrapped;
        private Editable output;

        private static String attr(Attributes attrs, String name) {
            if (attrs == null || name == null) return null;
            for (int i = 0, n = attrs.getLength(); i < n; i++) {
                String local = attrs.getLocalName(i);
                String qName = attrs.getQName(i);
                if (name.equalsIgnoreCase(local) || name.equalsIgnoreCase(qName)) {
                    return attrs.getValue(i);
                }
            }
            return null;
        }

        private static long parseLongSafe(String raw) {
            if (TextUtils.isEmpty(raw)) return 0L;
            try {
                return Long.parseLong(raw.trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }

        @Override
        public void handleTag(boolean opening, String tag, Editable out, XMLReader xmlReader) {
            if (wrapped == null) {
                output = out;
                wrapped = xmlReader.getContentHandler();
                xmlReader.setContentHandler(this);
                tagKindStack.addLast(TemplateOpenTag.KIND_NONE);
            }
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes) throws SAXException {
            String tag = !TextUtils.isEmpty(localName) ? localName : (qName == null ? "" : qName);
            String lower = tag.toLowerCase(Locale.ROOT);
            int len = output != null ? output.length() : 0;

            if (lower.equals("animated-emoji") || lower.startsWith("animated-emoji") || lower.equals("tg-emoji")) {
                String docRaw = attr(attributes, "data-document-id");
                if (docRaw == null) docRaw = attr(attributes, "emoji-id");
                if (docRaw == null) docRaw = attr(attributes, "document-id");
                long docId = parseLongSafe(docRaw);
                if (docId != 0L) {
                    emojiStack.addLast(new TemplateOpenTag(TemplateOpenTag.KIND_CUSTOM_EMOJI, len, false, null, docId));
                    tagKindStack.addLast(TemplateOpenTag.KIND_CUSTOM_EMOJI);
                    return;
                }
            } else if (lower.equals("blockquote")) {
                String cls = attr(attributes, "class");
                boolean collapsed = attr(attributes, "collapsed") != null
                        || attr(attributes, "data-collapsed") != null
                        || (cls != null && cls.contains("telegram-collapsed-quote"));
                quoteStack.addLast(new TemplateOpenTag(TemplateOpenTag.KIND_QUOTE, len, collapsed, null, 0L));
                tagKindStack.addLast(TemplateOpenTag.KIND_QUOTE);
                return;
            } else if (lower.equals("details")) {
                quoteStack.addLast(new TemplateOpenTag(TemplateOpenTag.KIND_QUOTE, len, true, null, 0L));
                tagKindStack.addLast(TemplateOpenTag.KIND_QUOTE);
                return;
            } else if (lower.equals("spoiler") || lower.equals("tg-spoiler")) {
                spoilerStack.addLast(new TemplateOpenTag(TemplateOpenTag.KIND_SPOILER, len, false, null, 0L));
                tagKindStack.addLast(TemplateOpenTag.KIND_SPOILER);
                return;
            } else if (lower.equals("span")) {
                String cls = attr(attributes, "class");
                if (cls != null && cls.contains("tg-spoiler")) {
                    spoilerStack.addLast(new TemplateOpenTag(TemplateOpenTag.KIND_SPOILER, len, false, null, 0L));
                    tagKindStack.addLast(TemplateOpenTag.KIND_SPOILER);
                    return;
                }
            } else if (lower.equals("pre")) {
                String lang = attr(attributes, "language");
                if (lang == null) lang = attr(attributes, "lang");
                if (lang == null) lang = attr(attributes, "lng");
                preStack.addLast(new TemplateOpenTag(TemplateOpenTag.KIND_PRE, len, false, lang, 0L));
                tagKindStack.addLast(TemplateOpenTag.KIND_PRE);
                return;
            } else if (lower.equals("code")) {
                codeStack.addLast(new TemplateOpenTag(TemplateOpenTag.KIND_CODE, len, false, null, 0L));
                tagKindStack.addLast(TemplateOpenTag.KIND_CODE);
                return;
            }

            tagKindStack.addLast(TemplateOpenTag.KIND_NONE);
            wrapped.startElement(uri, localName, qName, attributes);
        }

        @Override
        public void endElement(String uri, String localName, String qName) throws SAXException {
            int kind = tagKindStack.isEmpty() ? TemplateOpenTag.KIND_NONE : tagKindStack.removeLast();
            int len = output != null ? output.length() : 0;
            if (kind == TemplateOpenTag.KIND_CUSTOM_EMOJI) {
                if (!emojiStack.isEmpty()) {
                    TemplateOpenTag open = emojiStack.removeLast();
                    if (len > open.start) {
                        customEmojis.add(open);
                        customEmojiEnds.add(len);
                    }
                }
                return;
            } else if (kind == TemplateOpenTag.KIND_QUOTE) {
                if (!quoteStack.isEmpty()) {
                    TemplateOpenTag open = quoteStack.removeLast();
                    if (len > open.start) {
                        quotes.add(new TemplateQuoteRange(open.start, len, open.collapsed));
                    }
                }
                return;
            } else if (kind == TemplateOpenTag.KIND_SPOILER) {
                if (!spoilerStack.isEmpty()) {
                    TemplateOpenTag open = spoilerStack.removeLast();
                    if (len > open.start) {
                        spoilers.add(new int[]{open.start, len});
                    }
                }
                return;
            } else if (kind == TemplateOpenTag.KIND_PRE) {
                if (!preStack.isEmpty()) {
                    TemplateOpenTag open = preStack.removeLast();
                    if (len > open.start) {
                        pres.add(open);
                        preEnds.add(len);
                    }
                }
                return;
            } else if (kind == TemplateOpenTag.KIND_CODE) {
                if (!codeStack.isEmpty()) {
                    TemplateOpenTag open = codeStack.removeLast();
                    if (len > open.start) {
                        codes.add(new int[]{open.start, len});
                    }
                }
                return;
            }
            wrapped.endElement(uri, localName, qName);
        }

        private final ArrayList<Integer> customEmojiEnds = new ArrayList<>();
        private final ArrayList<Integer> preEnds = new ArrayList<>();

        @Override public void setDocumentLocator(Locator locator) { wrapped.setDocumentLocator(locator); }
        @Override public void startDocument() throws SAXException { wrapped.startDocument(); }
        @Override public void endDocument() throws SAXException { wrapped.endDocument(); }
        @Override public void startPrefixMapping(String prefix, String uri) throws SAXException { wrapped.startPrefixMapping(prefix, uri); }
        @Override public void endPrefixMapping(String prefix) throws SAXException { wrapped.endPrefixMapping(prefix); }
        @Override public void characters(char[] ch, int start, int length) throws SAXException { wrapped.characters(ch, start, length); }
        @Override public void ignorableWhitespace(char[] ch, int start, int length) throws SAXException { wrapped.ignorableWhitespace(ch, start, length); }
        @Override public void processingInstruction(String target, String data) throws SAXException { wrapped.processingInstruction(target, data); }
        @Override public void skippedEntity(String name) throws SAXException { wrapped.skippedEntity(name); }
    }

    private static List<TemplateQuoteRange> mergeTemplateQuoteRanges(
            CharSequence text, List<TemplateQuoteRange> raw, boolean trimEdgeNewlines) {
        if (raw == null || raw.isEmpty() || text == null || text.length() == 0) {
            return Collections.emptyList();
        }
        int maxLen = text.length();
        ArrayList<TemplateQuoteRange> cleaned = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            TemplateQuoteRange r = raw.get(i);
            if (r == null) continue;
            int s = Math.max(0, Math.min(r.start, maxLen));
            int e = Math.max(s, Math.min(r.end, maxLen));
            if (trimEdgeNewlines) {
                while (s < e && text.charAt(s) == '\n') s++;
                while (e > s && text.charAt(e - 1) == '\n') e--;
            }
            if (e > s) {
                cleaned.add(new TemplateQuoteRange(s, e, r.collapsed));
            }
        }
        if (cleaned.isEmpty()) return Collections.emptyList();
        Collections.sort(cleaned, (a, b) -> {
            int c = Integer.compare(a.start, b.start);
            return c != 0 ? c : Integer.compare(b.end, a.end);
        });
        ArrayList<TemplateQuoteRange> merged = new ArrayList<>(cleaned.size());
        TemplateQuoteRange cur = new TemplateQuoteRange(cleaned.get(0).start, cleaned.get(0).end, cleaned.get(0).collapsed);
        for (int i = 1; i < cleaned.size(); i++) {
            TemplateQuoteRange next = cleaned.get(i);
            // Merge overlapping or directly-adjacent ranges (e.g., split mid-line blockquotes)
            if (next.start <= cur.end) {
                if (next.end > cur.end) cur.end = next.end;
                cur.collapsed = cur.collapsed || next.collapsed;
            } else {
                merged.add(cur);
                cur = new TemplateQuoteRange(next.start, next.end, next.collapsed);
            }
        }
        merged.add(cur);
        return merged;
    }

    private static void applyMergedTemplateQuotesDescending(
            SpannableStringBuilder ssb, List<TemplateQuoteRange> raw, boolean forEditable) {
        List<TemplateQuoteRange> merged = mergeTemplateQuoteRanges(ssb, raw, forEditable);
        if (merged.isEmpty()) return;
        // Apply strictly back-to-front so QuoteSpan.putQuoteToEditable's inserted '\n'
        // boundaries can never shift earlier quote or AnimatedEmojiSpan offsets.
        for (int i = merged.size() - 1; i >= 0; i--) {
            TemplateQuoteRange r = merged.get(i);
            int s = Math.max(0, Math.min(r.start, ssb.length()));
            int e = Math.max(s, Math.min(r.end, ssb.length()));
            if (e <= s) continue;
            if (forEditable) {
                QuoteSpan.putQuoteToEditable(ssb, s, e, r.collapsed);
            } else {
                QuoteSpan.putQuote(ssb, s, e, r.collapsed);
            }
        }
    }

    private static List<ColgramColemailerEngine.TextEntity> mergeTemplateBlockquoteEntities(
            List<ColgramColemailerEngine.TextEntity> src) {
        if (src == null || src.size() <= 1) return src;
        ArrayList<TemplateQuoteRange> rawQuotes = null;
        ArrayList<ColgramColemailerEngine.TextEntity> others = null;
        for (int i = 0; i < src.size(); i++) {
            ColgramColemailerEngine.TextEntity e = src.get(i);
            if (e != null && "blockquote".equals(e.type) && e.offset >= 0 && e.length > 0) {
                if (rawQuotes == null) rawQuotes = new ArrayList<>();
                rawQuotes.add(new TemplateQuoteRange(e.offset, e.offset + e.length, e.collapsed));
            } else if (e != null) {
                if (others == null) others = new ArrayList<>(src.size());
                others.add(e);
            }
        }
        if (rawQuotes == null || rawQuotes.size() <= 1) return src;
        Collections.sort(rawQuotes, (a, b) -> {
            int c = Integer.compare(a.start, b.start);
            return c != 0 ? c : Integer.compare(b.end, a.end);
        });
        ArrayList<ColgramColemailerEngine.TextEntity> out = others != null ? others : new ArrayList<>(rawQuotes.size());
        TemplateQuoteRange cur = rawQuotes.get(0);
        for (int i = 1; i < rawQuotes.size(); i++) {
            TemplateQuoteRange next = rawQuotes.get(i);
            if (next.start <= cur.end) {
                if (next.end > cur.end) cur.end = next.end;
                cur.collapsed = cur.collapsed || next.collapsed;
            } else {
                out.add(new ColgramColemailerEngine.TextEntity(
                        "blockquote", cur.start, cur.end - cur.start, 0L, "", "", cur.collapsed, 0L));
                cur = next;
            }
        }
        out.add(new ColgramColemailerEngine.TextEntity(
                "blockquote", cur.start, cur.end - cur.start, 0L, "", "", cur.collapsed, 0L));
        return out;
    }

    private static boolean hasTemplateQuoteAtSelection(Editable ed, int start, int end) {
        if (ed == null || ed.length() == 0) return false;
        QuoteSpan.QuoteStyleSpan[] spans = ed.getSpans(start, end, QuoteSpan.QuoteStyleSpan.class);
        if (spans != null) {
            for (QuoteSpan.QuoteStyleSpan qs : spans) {
                int ss = ed.getSpanStart(qs);
                int se = ed.getSpanEnd(qs);
                if (start == end ? (ss <= start && start <= se) : (ss < end && se > start)) {
                    return true;
                }
            }
        }
        QuoteSpan[] qSpans = ed.getSpans(start, end, QuoteSpan.class);
        if (qSpans != null) {
            for (QuoteSpan qs : qSpans) {
                int ss = ed.getSpanStart(qs);
                int se = ed.getSpanEnd(qs);
                if (start == end ? (ss <= start && start <= se) : (ss < end && se > start)) {
                    return true;
                }
            }
        }
        return false;
    }

    private SpannableStringBuilder parseTemplateHtmlForPaste(
            String rawHtml, Paint.FontMetricsInt fm, boolean stripQuotes) {
        if (TextUtils.isEmpty(rawHtml)) return null;
        String normalizedHtml = rawHtml.replace("\r\n", "\n").replace('\r', '\n');
        TemplateHtmlSpanHandler handler = new TemplateHtmlSpanHandler();
        Spanned spanned;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            spanned = Html.fromHtml("<inject>" + normalizedHtml + "</inject>", Html.FROM_HTML_MODE_COMPACT, null, handler);
        } else {
            spanned = Html.fromHtml("<inject>" + normalizedHtml + "</inject>", null, handler);
        }
        if (spanned == null) return null;

        SpannableStringBuilder ssb = new SpannableStringBuilder(spanned.toString());
        int len = ssb.length();
        if (len == 0) return ssb;

        Object[] spans = spanned.getSpans(0, spanned.length(), Object.class);
        ArrayList<TLRPC.MessageEntity> styleEntities = new ArrayList<>();
        ArrayList<TemplateQuoteRange> quoteRanges = new ArrayList<>(handler.quotes);

        if (spans != null) {
            for (Object sp : spans) {
                int s = Math.max(0, Math.min(spanned.getSpanStart(sp), len));
                int e = Math.max(s, Math.min(spanned.getSpanEnd(sp), len));
                if (e <= s) continue;
                if (sp instanceof StyleSpan) {
                    int st = ((StyleSpan) sp).getStyle();
                    if ((st & Typeface.BOLD) != 0) {
                        TLRPC.TL_messageEntityBold ent = new TLRPC.TL_messageEntityBold();
                        ent.offset = s;
                        ent.length = e - s;
                        styleEntities.add(ent);
                    }
                    if ((st & Typeface.ITALIC) != 0) {
                        TLRPC.TL_messageEntityItalic ent = new TLRPC.TL_messageEntityItalic();
                        ent.offset = s;
                        ent.length = e - s;
                        styleEntities.add(ent);
                    }
                } else if (sp instanceof UnderlineSpan) {
                    TLRPC.TL_messageEntityUnderline ent = new TLRPC.TL_messageEntityUnderline();
                    ent.offset = s;
                    ent.length = e - s;
                    styleEntities.add(ent);
                } else if (sp instanceof StrikethroughSpan) {
                    TLRPC.TL_messageEntityStrike ent = new TLRPC.TL_messageEntityStrike();
                    ent.offset = s;
                    ent.length = e - s;
                    styleEntities.add(ent);
                } else if (sp instanceof android.text.style.QuoteSpan) {
                    quoteRanges.add(new TemplateQuoteRange(s, e, false));
                }
            }
        }
        for (int[] sp : handler.spoilers) {
            int s = Math.max(0, Math.min(sp[0], len));
            int e = Math.max(s, Math.min(sp[1], len));
            if (e > s) {
                TLRPC.TL_messageEntitySpoiler ent = new TLRPC.TL_messageEntitySpoiler();
                ent.offset = s;
                ent.length = e - s;
                styleEntities.add(ent);
            }
        }
        if (!styleEntities.isEmpty()) {
            MediaDataController.addTextStyleRuns(styleEntities, ssb, ssb);
        }
        for (int[] cd : handler.codes) {
            int s = Math.max(0, Math.min(cd[0], len));
            int e = Math.max(s, Math.min(cd[1], len));
            if (e > s) {
                applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_MONO);
            }
        }
        for (int i = 0; i < handler.pres.size(); i++) {
            TemplateOpenTag open = handler.pres.get(i);
            int s = Math.max(0, Math.min(open.start, len));
            int e = Math.max(s, Math.min(handler.preEnds.get(i), len));
            if (e > s) {
                if (!TextUtils.isEmpty(open.lang)) {
                    TextStyleSpan.TextStyleRun preRun = new TextStyleSpan.TextStyleRun();
                    preRun.flags = TextStyleSpan.FLAG_STYLE_MONO;
                    preRun.lng = open.lang;
                    ssb.setSpan(new CodeHighlighting.Span(false, 0, preRun, open.lang, ssb.subSequence(s, e).toString()),
                            s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else {
                    applySimpleStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_MONO);
                }
            }
        }
        if (spans != null) {
            for (Object sp : spans) {
                if (!(sp instanceof URLSpan)) continue;
                int s = Math.max(0, Math.min(spanned.getSpanStart(sp), len));
                int e = Math.max(s, Math.min(spanned.getSpanEnd(sp), len));
                if (e <= s) continue;
                String url = ((URLSpan) sp).getURL();
                if (TextUtils.isEmpty(url)) continue;
                String label = ssb.subSequence(s, e).toString();
                if (label.equals(url)) {
                    ssb.setSpan(new URLSpan(url), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else {
                    ssb.setSpan(new URLSpanReplacement(url), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        }
        for (int i = 0; i < handler.customEmojis.size(); i++) {
            TemplateOpenTag open = handler.customEmojis.get(i);
            int s = Math.max(0, Math.min(open.start, len));
            int e = Math.max(s, Math.min(handler.customEmojiEnds.get(i), len));
            if (e <= s || open.documentId == 0L) continue;
            TLRPC.Document doc = null;
            try {
                doc = AnimatedEmojiDrawable.findDocument(currentAccount, open.documentId);
            } catch (Throwable ignored) {}
            AnimatedEmojiSpan emojiSpan = doc != null
                    ? new AnimatedEmojiSpan(doc, fm)
                    : new AnimatedEmojiSpan(open.documentId, fm);
            emojiSpan.cacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
            ssb.setSpan(emojiSpan, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        Emoji.replaceEmoji(ssb, fm, false, null);
        if (!stripQuotes && !quoteRanges.isEmpty()) {
            applyMergedTemplateQuotesDescending(ssb, quoteRanges, true);
        }
        for (int i = ssb.length() - 1; i >= 0; i--) {
            if (ssb.charAt(i) == '\r') {
                if (i + 1 < ssb.length() && ssb.charAt(i + 1) == '\n') {
                    ssb.delete(i, i + 1);
                } else {
                    ssb.replace(i, i + 1, "\n");
                }
            }
        }
        return ssb;
    }

    private SpannableStringBuilder sanitizeSpannedClipForTemplate(
            CharSequence source, Paint.FontMetricsInt fm, boolean stripQuotes) {
        if (!(source instanceof Spanned)) return null;
        CharSequence stripped = QuoteSpan.stripNewlineHacks(source);
        if (!(stripped instanceof Spanned)) return null;
        Spanned sp = (Spanned) stripped;
        Object[] all = sp.getSpans(0, sp.length(), Object.class);
        if (all == null || all.length == 0) return null;
        boolean hasRich = false;
        for (Object obj : all) {
            if (obj instanceof QuoteSpan || obj instanceof QuoteSpan.QuoteStyleSpan
                    || obj instanceof AnimatedEmojiSpan || obj instanceof TextStyleSpan
                    || obj instanceof URLSpanReplacement || obj instanceof CodeHighlighting.Span
                    || obj instanceof URLSpanUserMention) {
                hasRich = true;
                break;
            }
        }
        if (!hasRich) return null;

        SpannableStringBuilder ssb = new SpannableStringBuilder(sp.toString());
        int len = ssb.length();
        ArrayList<TemplateQuoteRange> quoteRanges = new ArrayList<>();
        for (Object obj : all) {
            int s = Math.max(0, Math.min(sp.getSpanStart(obj), len));
            int e = Math.max(s, Math.min(sp.getSpanEnd(obj), len));
            if (e <= s) continue;
            if (obj instanceof QuoteSpan) {
                quoteRanges.add(new TemplateQuoteRange(s, e, ((QuoteSpan) obj).isCollapsing));
            } else if (obj instanceof QuoteSpan.QuoteStyleSpan) {
                QuoteSpan qs = ((QuoteSpan.QuoteStyleSpan) obj).span;
                quoteRanges.add(new TemplateQuoteRange(s, e, qs != null && qs.isCollapsing));
            } else if (obj instanceof AnimatedEmojiSpan) {
                AnimatedEmojiSpan src = (AnimatedEmojiSpan) obj;
                long docId = src.getDocumentId();
                TLRPC.Document doc = src.document;
                if (doc == null && docId != 0L) {
                    try { doc = AnimatedEmojiDrawable.findDocument(currentAccount, docId); } catch (Throwable ignored) {}
                }
                if (doc != null || docId != 0L) {
                    AnimatedEmojiSpan copy = doc != null
                            ? new AnimatedEmojiSpan(doc, fm)
                            : new AnimatedEmojiSpan(docId, fm);
                    copy.cacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
                    ssb.setSpan(copy, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } else if (obj instanceof TextStyleSpan) {
                TextStyleSpan.TextStyleRun srcRun = ((TextStyleSpan) obj).getTextStyleRun();
                if (srcRun != null) {
                    ssb.setSpan(new TextStyleSpan(new TextStyleSpan.TextStyleRun(srcRun)), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } else if (obj instanceof URLSpanReplacement) {
                URLSpanReplacement srcUrl = (URLSpanReplacement) obj;
                ssb.setSpan(new URLSpanReplacement(srcUrl.getURL(), srcUrl.getTextStyleRun()), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (obj instanceof URLSpanUserMention) {
                URLSpanUserMention srcM = (URLSpanUserMention) obj;
                ssb.setSpan(new URLSpanUserMention(srcM.getURL(), 3), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (obj instanceof CodeHighlighting.Span) {
                CodeHighlighting.Span srcCode = (CodeHighlighting.Span) obj;
                ssb.setSpan(new CodeHighlighting.Span(false, 0, srcCode.style, srcCode.lng, ssb.subSequence(s, e).toString()),
                        s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        Emoji.replaceEmoji(ssb, fm, false, null);
        if (!stripQuotes && !quoteRanges.isEmpty()) {
            applyMergedTemplateQuotesDescending(ssb, quoteRanges, true);
        }
        for (int i = ssb.length() - 1; i >= 0; i--) {
            if (ssb.charAt(i) == '\r') {
                if (i + 1 < ssb.length() && ssb.charAt(i + 1) == '\n') {
                    ssb.delete(i, i + 1);
                } else {
                    ssb.replace(i, i + 1, "\n");
                }
            }
        }
        return ssb;
    }

    private boolean handleTemplateRichPaste(
            EditTextCaption editText,
            int[] lastSel,
            boolean[] suppressWatchers,
            boolean[] applyingPending,
            int[] pendingInsert,
            Runnable updateToolbar) {
        if (editText == null || editText.getContext() == null) return false;
        try {
            ClipboardManager cm = (ClipboardManager) editText.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clipData = cm != null ? cm.getPrimaryClip() : null;
            if (clipData == null || clipData.getItemCount() == 0) return false;
            Editable existing = editText.getText();
            if (existing == null) return false;

            int[] sel = resolveTemplateSelection(editText, existing, lastSel);
            int start = sel[0];
            int end = sel[1];
            boolean insideExistingQuote = hasTemplateQuoteAtSelection(existing, start, end);
            Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;

            SpannableStringBuilder pasted = null;
            ClipData.Item item = clipData.getItemAt(0);
            if (item != null && clipData.getDescription() != null && clipData.getDescription().hasMimeType("text/html")) {
                String html = item.getHtmlText();
                if (!TextUtils.isEmpty(html)) {
                    pasted = parseTemplateHtmlForPaste(html, fm, insideExistingQuote);
                }
            }
            if ((pasted == null || pasted.length() == 0) && item != null) {
                pasted = sanitizeSpannedClipForTemplate(item.getText(), fm, insideExistingQuote);
            }
            if (pasted == null) {
                return false;
            }

            boolean pastedStartsWithQuote = false;
            boolean pastedEndsWithQuote = false;
            QuoteSpan[] pastedQuotes = pasted.getSpans(0, pasted.length(), QuoteSpan.class);
            if (pastedQuotes != null) {
                for (QuoteSpan pq : pastedQuotes) {
                    if (pasted.getSpanStart(pq) == 0) pastedStartsWithQuote = true;
                    if (pasted.getSpanEnd(pq) == pasted.length()) pastedEndsWithQuote = true;
                }
            }

            SpannableStringBuilder result = new SpannableStringBuilder(existing);
            if (start > 0 && start <= result.length() && result.charAt(start - 1) != '\n' && pastedStartsWithQuote) {
                pasted.insert(0, "\n");
            }
            if (end < result.length() && result.charAt(end) != '\n' && pastedEndsWithQuote) {
                pasted.append('\n');
            }
            result.replace(start, end, pasted);

            suppressWatchers[0] = true;
            applyingPending[0] = true;
            pendingInsert[1] = 0;
            try {
                editText.setText(result);
                int nextPos = Math.max(0, Math.min(start + pasted.length(),
                        editText.getText() != null ? editText.getText().length() : 0));
                editText.setSelection(nextPos, nextPos);
                lastSel[0] = nextPos;
                lastSel[1] = nextPos;
            } finally {
                applyingPending[0] = false;
                suppressWatchers[0] = false;
            }
            editText.updateAnimatedEmoji(true);
            editText.invalidateQuotes(true);
            editText.invalidateEffects();
            if (updateToolbar != null) {
                updateToolbar.run();
            }
            return true;
        } catch (Throwable err) {
            FileLog.e(err);
            return false;
        }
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
                        String oldMediaPath = camp.mediaPath;
                        camp.mediaPath = "";
                        ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                        ColgramNativeColemailerBridge.deleteStagedMediaIfUnreferenced(
                                act.getApplicationContext(), oldMediaPath, camp.name);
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
                            "Не удалось подготовить файл (лимит 256 МБ)", true);
                    return;
                }
                ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
                String oldMediaPath = camp.mediaPath;
                camp.mediaPath = copiedPath;
                ColgramColemailerEngine.getInstance().addOrUpdateCampaign(camp);
                if (!TextUtils.isEmpty(oldMediaPath) && !oldMediaPath.equals(copiedPath)) {
                    final String staleMedia = oldMediaPath;
                    final String campName = camp.name;
                    safeExecute(() -> ColgramNativeColemailerBridge.deleteStagedMediaIfUnreferenced(appCtx, staleMedia, campName));
                }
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
            File dir = ColgramNativeColemailerBridge.getMailerMediaDir(ctx);
            if (dir == null) {
                dir = new File(ctx.getFilesDir(), ColgramNativeColemailerBridge.MAILER_MEDIA_DIR_NAME);
                if (!dir.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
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
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        List<ColgramColemailerEngine.DialogCandidate> targets =
                ColgramNativeColemailerBridge.resolveCampaignCandidates(currentAccount, camp);

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);

        TextView metaTv = new TextView(act);
        metaTv.setText("Папки: " + (camp.folderNames.isEmpty() ? "не выбраны" : TextUtils.join(", ", camp.folderNames))
                + "\nФильтры: " + ColgramColemailerEngine.formatFilterSummary(camp.filterFlags)
                + "\nИтого получателей: " + targets.size());
        metaTv.setTextColor(pal.textSecondary);
        metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        metaTv.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
        container.addView(metaTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        LinearLayout previewCard = ColgramUiKit.makeCard(act, pal, false);
        TextView previewHeader = new TextView(act);
        previewHeader.setText("Предпросмотр сообщения");
        previewHeader.setTextColor(pal.textPrimary);
        previewHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        previewHeader.setTypeface(AndroidUtilities.bold());
        previewCard.addView(previewHeader, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        AnimatedEmojiSpan.TextViewEmojis previewTv = new AnimatedEmojiSpan.TextViewEmojis(act);
        previewTv.setCacheType(AnimatedEmojiDrawable.getCacheTypeForEnterView());
        previewTv.setTextColor(pal.textPrimary);
        previewTv.setLinkTextColor(pal.accentPrimary);
        previewTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        previewTv.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
        if (!TextUtils.isEmpty(camp.text)) {
            String sampleName = targets.isEmpty() ? "Алексей" : targets.get(0).title;
            String sampleUname = targets.isEmpty() ? "username" : targets.get(0).username;
            ColgramColemailerEngine.RenderedTemplate rendered =
                    ColgramColemailerEngine.renderBroadcastTemplateWithEntities(
                            camp.text, camp.getEntitiesSnapshot(), sampleName, null, sampleUname, System.currentTimeMillis());
            Paint.FontMetricsInt fm = previewTv.getPaint() != null ? previewTv.getPaint().getFontMetricsInt() : null;
            SpannableStringBuilder richPreview = buildEditableSpannableFromEntities(
                    rendered.text, rendered.entities, null, fm, false);
            previewTv.setText(richPreview);
        } else {
            previewTv.setText("Текст сообщения не задан.");
            previewTv.setTextColor(pal.textSecondary);
        }
        previewCard.addView(previewTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        container.addView(previewCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        StringBuilder listSb = new StringBuilder("Первые получатели:\n");
        int lim = Math.min(targets.size(), 25);
        for (int i = 0; i < lim; i++) {
            ColgramColemailerEngine.DialogCandidate c = targets.get(i);
            listSb.append(i + 1).append(". ").append(c.title)
                    .append(c.isDm ? " [ЛС]" : " [Группа]").append('\n');
        }
        if (targets.size() > lim) {
            listSb.append("… и ещё ").append(targets.size() - lim).append(" чатов.");
        } else if (targets.isEmpty()) {
            listSb.append("(нет подходящих чатов)");
        }
        TextView recipientsTv = new TextView(act);
        recipientsTv.setText(listSb.toString().trim());
        recipientsTv.setTextColor(pal.textPrimary);
        recipientsTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        recipientsTv.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
        container.addView(recipientsTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ColgramUiKit.showCustomViewSheet(
                act,
                resourceProvider,
                R.drawable.msg_search,
                "Пробный прогон (Dry-Run)",
                "Анимированные эмодзи, форматирование и итоговый список чатов",
                container,
                "Закрыть",
                sheet -> true,
                null,
                null,
                null,
                true,
                false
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
                    ColgramColemailerEngine.BroadcastCampaign cur = activeCampaign();
                    String oldMediaPath = cur.mediaPath;
                    ColgramNativeColemailerBridge.stopActiveRun();
                    ColgramColemailerEngine.getInstance().resetCampaignSettings(cur.name);
                    ColgramNativeColemailerBridge.deleteStagedMediaIfUnreferenced(
                            act.getApplicationContext(), oldMediaPath, cur.name);
                    refreshFoldersAndCount();
                    ColgramUiKit.showNotice(this, R.drawable.msg_delete, "Настройки рассылки сброшены", false);
                },
                LocaleController.getString(R.string.Cancel),
                null
        );
    }

    private static boolean isExactAlarmPermissionMissing(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 31) return false;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            return am != null && !am.canScheduleExactAlarms();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void handleBackgroundReliabilityFixClick(boolean needBattery, boolean needExactAlarm) {
        Context ctx = getParentActivity() != null ? getParentActivity() : getContext();
        if (ctx == null) return;
        if (needBattery && !ColgramPowerGuard.isBatteryExemptionGranted(ctx)) {
            ColgramForegroundService.requestBatteryExemption(ctx);
            return;
        }
        if (needExactAlarm && Build.VERSION.SDK_INT >= 31) {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
                i.setData(Uri.parse("package:" + ctx.getPackageName()));
                if (!(ctx instanceof Activity)) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                ctx.startActivity(i);
            } catch (Throwable t) {
                try {
                    Intent fallback = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
                    if (!(ctx instanceof Activity)) {
                        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    }
                    ctx.startActivity(fallback);
                } catch (Throwable ignored) {}
            }
        }
    }

    private void rebuildRows() {
        rows.clear();
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
        ColgramNativeColemailerBridge.RunSnapshot snap = ColgramNativeColemailerBridge.getRunSnapshot();
        List<ColgramColemailerEngine.BroadcastCampaign> savedCampaigns = engine.listSavedCampaigns(currentAccount);
        int activeSavedCount = 0;
        for (int i = 0, n = savedCampaigns.size(); i < n; i++) {
            if (ColgramNativeColemailerBridge.isCampaignActivelyRunning(savedCampaigns.get(i))) {
                activeSavedCount++;
            }
        }
        boolean anyRunning = (snap.running && !snap.paused) || activeSavedCount > 0;

        rows.add(new Row(ROW_HERO, "Рассыльщик по папкам",
                snap.running ? (snap.paused ? "На паузе: " + snap.processed + "/" + snap.total
                        : "Отправка: " + snap.processed + "/" + snap.total)
                        : (activeSavedCount > 0
                                ? ("Активных рассылок: " + activeSavedCount + " · получателей: " + cachedResolvedCount)
                                : ("Получателей по фильтрам: " + cachedResolvedCount)),
                false, ACT_NONE, 0, 0));

        if (snap.running || snap.total > 0 || anyRunning) {
            rows.add(new Row(ROW_PROGRESS,
                    snap.running ? (snap.paused ? "Пауза" : "Идёт отправка")
                            : (anyRunning ? ("Активных рассылок: " + activeSavedCount) : "Последний запуск"),
                    snap.running ? snap.currentChatTitle
                            : (anyRunning ? "Можно приостановить все сразу — настройки сохранятся" : snap.currentChatTitle),
                    anyRunning, ACT_NONE, 0, activeSavedCount));
        }

        Context warnCtx = getContext() != null ? getContext() : getParentActivity();
        if (warnCtx != null) {
            boolean needBattery = !ColgramPowerGuard.isBatteryExemptionGranted(warnCtx);
            boolean needExactAlarm = isExactAlarmPermissionMissing(warnCtx);
            if (needBattery || needExactAlarm) {
                String warnTitle = needBattery && needExactAlarm
                        ? "Ограничения фона для рассылок 24/7"
                        : (needBattery ? "Экономия батареи ограничивает фон" : "Нужны точные будильники в Doze");
                String warnSub = needBattery && needExactAlarm
                        ? "Отключите оптимизацию батареи и разрешите точные будильники, чтобы рассылки не задерживались при выключенном экране."
                        : (needBattery
                                ? "Отключите оптимизацию батареи для Colgram, чтобы рассылки работали 24/7 при выключенном экране."
                                : "Разрешите точные будильники Android, чтобы запланированные рассылки отправлялись точно по графику.");
                rows.add(new Row(ROW_BG_WARNING, warnTitle, warnSub,
                        needBattery, ACT_FIX_BG_PERMS, R.drawable.msg_info, needExactAlarm ? 1 : 0));
            }
        }

        rows.add(new Row(ROW_KOLITI_TIP, "Подсказка Колити по рассылкам",
                "Переключатель справа ставит рассылку на паузу без удаления. Тап по строке — изменить, запустить или удалить в 1 клик.",
                false, ACT_NONE, 0, 0));

        if (!savedCampaigns.isEmpty()) {
            List<ColgramColemailerEngine.BroadcastCampaign> ordered = new ArrayList<>(savedCampaigns);
            int inFocusChatCount = 0;
            if (focusDialogId != 0L) {
                List<ColgramColemailerEngine.BroadcastCampaign> matching = new ArrayList<>();
                List<ColgramColemailerEngine.BroadcastCampaign> others = new ArrayList<>();
                for (int i = 0, n = ordered.size(); i < n; i++) {
                    ColgramColemailerEngine.BroadcastCampaign sc = ordered.get(i);
                    if (ColgramNativeColemailerBridge.isDialogTargetedByCampaign(currentAccount, sc, focusDialogId)) {
                        matching.add(sc);
                    } else {
                        others.add(sc);
                    }
                }
                inFocusChatCount = matching.size();
                ordered.clear();
                ordered.addAll(matching);
                ordered.addAll(others);
            }
            String savedHeader = (focusDialogId != 0L && inFocusChatCount > 0)
                    ? ("Сохранённые рассылки (в этом чате: " + inFocusChatCount + " из " + ordered.size() + ")")
                    : ("Сохранённые рассылки (" + ordered.size() + ")");
            rows.add(new Row(ROW_HEADER, savedHeader, null, false, ACT_NONE, 0, 0));
            for (int i = 0, n = ordered.size(); i < n; i++) {
                ColgramColemailerEngine.BroadcastCampaign sc = ordered.get(i);
                boolean scRunning = ColgramNativeColemailerBridge.isCampaignActivelyRunning(sc);
                Integer cachedCnt = cachedSavedTargetCounts.get(sc.name);
                int targetCnt = cachedCnt != null
                        ? Math.max(sc.getTargetChatsSnapshot().size(), cachedCnt)
                        : Math.max(sc.getTargetChatsSnapshot().size(),
                                ColgramNativeColemailerBridge.resolveCampaignCandidates(currentAccount, sc).size());
                String sched = ColgramNativeColemailerBridge.formatCampaignScheduleSummary(sc);
                boolean hitsFocus = focusDialogId != 0L
                        && ColgramNativeColemailerBridge.isDialogTargetedByCampaign(currentAccount, sc, focusDialogId);
                String meta = formatChatsCountRu(targetCnt) + " · " + sched + (hitsFocus ? " · этот чат" : "");
                rows.add(new Row(ROW_SAVED_CAMPAIGN, formatCampaignDisplayName(sc), meta,
                        scRunning, ACT_SAVED_CAMPAIGN_CLICK, R.drawable.msg_send,
                        scRunning ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_SLATE,
                        0, null, sc.name));
            }
            rows.add(new Row(ROW_INFO,
                    "Выключение тумблера ставит рассылку на паузу без удаления. Нажмите на строку, чтобы приостановить, изменить, убрать один чат или удалить навсегда.",
                    null, false, ACT_NONE, 0, 0));
        }

        int richEntityCount = camp.getEntitiesSnapshot().size();
        String richBadge = richEntityCount > 0 ? ("стилей/эмодзи: " + richEntityCount) : "открыть редактор";

        if (focusDialogId != 0L) {
            String chatLabel = TextUtils.isEmpty(focusTitle) ? ("ID " + focusDialogId) : focusTitle;
            boolean chatIncluded = camp.includeChatIds.contains(focusDialogId)
                    && !camp.excludeChatIds.contains(focusDialogId);
            boolean chatExcluded = camp.excludeChatIds.contains(focusDialogId);
            rows.add(new Row(ROW_HEADER, "Быстрая настройка: " + chatLabel, null, false, ACT_NONE, 0, 0));
            rows.add(new Row(ROW_CHECK, "Включить чат в рассылку", null,
                    chatIncluded, ACT_FOCUS_CHAT_TOGGLE_INCLUDE,
                    R.drawable.msg_send, ColgramMenuChrome.COLOR_EMERALD));
            rows.add(new Row(ROW_ACTION, "Рассылать ТОЛЬКО в этот чат",
                    "очистить папки и выбрать чат", false, ACT_FOCUS_CHAT_ONLY,
                    R.drawable.msg_contacts, ColgramMenuChrome.COLOR_BLUE));
            rows.add(new Row(ROW_CHECK, "Исключить этот чат", null,
                    chatExcluded, ACT_FOCUS_CHAT_TOGGLE_EXCLUDE,
                    R.drawable.msg_block, ColgramMenuChrome.COLOR_CRIMSON));
            rows.add(new Row(ROW_ACTION, "Редактировать шаблон (эмодзи и стили)",
                    richBadge, false, ACT_EDIT_TEMPLATE,
                    R.drawable.msg_edit, ColgramMenuChrome.COLOR_VIOLET));
            rows.add(new Row(ROW_SHADOW, null, null, false, ACT_NONE, 0, 0));
        } else if (focusFolderId > 0) {
            String folderLabel = TextUtils.isEmpty(focusFolderName) ? ("#" + focusFolderId) : focusFolderName;
            boolean folderIncluded = camp.folderIds.contains(focusFolderId)
                    || (!TextUtils.isEmpty(focusFolderName) && camp.folderNames.contains(focusFolderName));
            rows.add(new Row(ROW_HEADER, "Папка: " + folderLabel, null, false, ACT_NONE, 0, 0));
            rows.add(new Row(ROW_ACTION, "Выбрать ТОЛЬКО эту папку",
                    "снять остальные папки", false, ACT_FOCUS_FOLDER_ONLY,
                    R.drawable.msg_folders, ColgramMenuChrome.COLOR_BLUE));
            rows.add(new Row(ROW_CHECK, "Включить папку в рассылку", null,
                    folderIncluded, ACT_FOCUS_FOLDER_TOGGLE,
                    R.drawable.msg_folders, ColgramMenuChrome.COLOR_EMERALD));
            rows.add(new Row(ROW_ACTION, "Редактировать шаблон",
                    richBadge, false, ACT_EDIT_TEMPLATE,
                    R.drawable.msg_edit, ColgramMenuChrome.COLOR_VIOLET));
            rows.add(new Row(ROW_ACTION, "Запустить сейчас",
                    "получателей: " + cachedResolvedCount, false, ACT_START_RUN,
                    R.drawable.msg_send, ColgramMenuChrome.COLOR_EMERALD));
            rows.add(new Row(ROW_SHADOW, null, null, false, ACT_NONE, 0, 0));
        }

        // Controls
        rows.add(new Row(ROW_HEADER, "Управление и команды", null, false, ACT_NONE, 0, 0));
        rows.add(new Row(ROW_CHECK, "Рассыльщик Colgram", null,
                ColgramConfig.isBroadcasterEnabled(), ACT_TOGGLE_ENABLED,
                R.drawable.msg_send, ColgramMenuChrome.COLOR_BLUE));
        boolean cmdsOn = ColgramConfig.isColemailerCommandsEnabled();
        rows.add(new Row(ROW_CHECK, "Управление командами (!инструкция)", null,
                cmdsOn, ACT_TOGGLE_COMMANDS,
                R.drawable.msg_bots, ColgramMenuChrome.COLOR_VIOLET));
        rows.add(new Row(ROW_ACTION, "Отправить !инструкция в Избранное",
                cmdsOn ? "Вкл · только «Избранное»" : "Выкл · включите для !инструкция", false, ACT_SEND_INSTRUCTION_SAVED,
                R.drawable.msg_send, ColgramMenuChrome.COLOR_INDIGO));
        rows.add(new Row(ROW_ACTION, "Справка по командам (!инструкция)",
                cmdsOn ? "Вкл · только «Избранное»" : "Выкл · включите для !инструкция", false, ACT_SHOW_HELP,
                R.drawable.msg_info, ColgramMenuChrome.COLOR_INDIGO));
        if (snap.running) {
            rows.add(new Row(ROW_ACTION, snap.paused ? "Продолжить рассылку" : "Поставить на паузу",
                    snap.processed + "/" + snap.total, false, ACT_PAUSE_RESUME,
                    R.drawable.msg_retry, ColgramMenuChrome.COLOR_AMBER));
            rows.add(new Row(ROW_ACTION, "Остановить рассылку",
                    "прервать текущую отправку (автоповтор остаётся по расписанию)", false, ACT_STOP_RUN,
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
                : (camp.text.length() > 28 ? camp.text.substring(0, 28) + "…" : camp.text)
                        + (richEntityCount > 0 ? (" · стилей: " + richEntityCount) : "");
        rows.add(new Row(ROW_ACTION, "Текст шаблона (эмодзи и стили)", tplPreview, false, ACT_EDIT_TEMPLATE,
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

    private static final class ProgressCardCell extends FrameLayout {
        private final LinearLayout card;
        private final FrameLayout iconBadge;
        private final TextView titleView;
        private final TextView statusPill;
        private final TextView detailView;
        private final ColgramUiKit.ColgramProgressBarView progressBar;
        private final TextView pauseAllButton;
        private int lastAccent = ColgramMenuChrome.COLOR_BLUE;

        ProgressCardCell(Context ctx, Runnable onPauseAllClick) {
            super(ctx);
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(6), AndroidUtilities.dp(12), AndroidUtilities.dp(6));

            card = new LinearLayout(ctx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(12), AndroidUtilities.dp(14), AndroidUtilities.dp(13));
            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout topRow = new LinearLayout(ctx);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            iconBadge = ColgramMenuChrome.createIconBadge(ctx, R.drawable.msg_send, ColgramMenuChrome.COLOR_BLUE);
            topRow.addView(iconBadge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

            LinearLayout textCol = new LinearLayout(ctx);
            textCol.setOrientation(LinearLayout.VERTICAL);
            topRow.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            titleView = new TextView(ctx);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setMaxLines(1);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            detailView = new TextView(ctx);
            detailView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            detailView.setMaxLines(2);
            detailView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(detailView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            statusPill = new TextView(ctx);
            statusPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            statusPill.setTypeface(AndroidUtilities.bold());
            statusPill.setSingleLine(true);
            statusPill.setPadding(AndroidUtilities.dp(9), AndroidUtilities.dp(4), AndroidUtilities.dp(9), AndroidUtilities.dp(4));
            topRow.addView(statusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            progressBar = new ColgramUiKit.ColgramProgressBarView(ctx);
            card.addView(progressBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 7));

            pauseAllButton = new TextView(ctx);
            pauseAllButton.setText("Приостановить все рассылки (сохранить)");
            pauseAllButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            pauseAllButton.setTypeface(AndroidUtilities.bold());
            pauseAllButton.setGravity(Gravity.CENTER);
            pauseAllButton.setMinHeight(AndroidUtilities.dp(42));
            pauseAllButton.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(8));
            pauseAllButton.setVisibility(View.GONE);
            pauseAllButton.setOnClickListener(v -> {
                if (onPauseAllClick != null) {
                    onPauseAllClick.run();
                }
            });
            card.addView(pauseAllButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
            updateTheme();
        }

        void bind(ColgramNativeColemailerBridge.RunSnapshot snap, boolean anyActive, int activeCount) {
            if (snap.running) {
                String st = snap.paused ? "Пауза" : "Идёт отправка";
                lastAccent = snap.paused ? ColgramMenuChrome.COLOR_AMBER : ColgramMenuChrome.COLOR_EMERALD;
                titleView.setText(snap.processed + " / " + snap.total + " чатов");
                statusPill.setText(st);
                String cur = TextUtils.isEmpty(snap.currentChatTitle) ? "" : (" • " + snap.currentChatTitle);
                detailView.setText("Отправлено: " + snap.sent + " · Ошибок: " + snap.failed
                        + " · Пропущено: " + snap.skipped + cur);
                progressBar.setVisibility(View.VISIBLE);
                float frac = snap.total > 0 ? Math.min(1f, Math.max(0f, snap.processed / (float) snap.total)) : 0f;
                progressBar.setProgressFraction(frac, true);
            } else if (anyActive) {
                lastAccent = ColgramMenuChrome.COLOR_EMERALD;
                titleView.setText("Активных рассылок: " + Math.max(1, activeCount));
                statusPill.setText("Активна");
                detailView.setText("Нажмите ниже, чтобы поставить все рассылки на паузу без удаления");
                progressBar.setVisibility(View.GONE);
            } else {
                lastAccent = ColgramMenuChrome.COLOR_BLUE;
                titleView.setText(snap.processed + " / " + snap.total + " чатов");
                statusPill.setText("Завершено");
                String cur = TextUtils.isEmpty(snap.currentChatTitle) ? "" : (" • " + snap.currentChatTitle);
                detailView.setText("Отправлено: " + snap.sent + " · Ошибок: " + snap.failed
                        + " · Пропущено: " + snap.skipped + cur);
                progressBar.setVisibility(View.VISIBLE);
                float frac = snap.total > 0 ? Math.min(1f, Math.max(0f, snap.processed / (float) snap.total)) : 0f;
                progressBar.setProgressFraction(frac, true);
            }
            pauseAllButton.setVisibility(anyActive ? View.VISIBLE : View.GONE);
            updateTheme();
        }

        void updateTheme() {
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            int cardBg = Theme.getColor(Theme.key_windowBackgroundWhite);
            if (cardBg == 0) cardBg = pal.cardSurface;
            int rim = ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x14 : 0x0C);
            card.setBackground(ColgramUiKit.makeRoundedBg(cardBg, 16f, rim, 0.75f));
            iconBadge.setBackground(ColgramMenuChrome.createTelegramSquircleDrawable(lastAccent, 10f));
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            detailView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            int pillBg = ColgramUiKit.withAlpha(lastAccent, pal.dark ? 0x2A : 0x16);
            int pillText = ColgramMenuChrome.resolveReadableAccent(lastAccent, cardBg, 4.5);
            statusPill.setBackground(ColgramUiKit.makeRoundedBg(pillBg, 999f, 0, 0f));
            statusPill.setTextColor(pillText);
            progressBar.setAccentColor(lastAccent, ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x1A : 0x12));
            int pauseAccent = ColgramMenuChrome.COLOR_AMBER;
            int btnBg = ColgramUiKit.withAlpha(pauseAccent, pal.dark ? 0x36 : 0x1E);
            int btnRipple = ColgramUiKit.withAlpha(pauseAccent, 0x44);
            int btnInk = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    pauseAccent, cardBg, 0xFFFDE68A, 0xFFB45309, 4.5);
            pauseAllButton.setBackground(ColgramUiKit.makeRippleCardBg(btnBg, btnRipple, 12f, 0, 0f));
            pauseAllButton.setTextColor(btnInk);
        }
    }

    private interface OnCampaignSwitchListener {
        void onToggle(boolean nextEnabled);
    }

    /** Compact zero-alloc breathing emerald status pulse indicator for active saved broadcasts. */
    private static final class CampaignPulseDotView extends View {
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int dotColor = ColgramMenuChrome.COLOR_EMERALD;
        private boolean pulseEnabled = false;
        private float pulsePhase = 0f;
        private ValueAnimator pulseAnim;

        CampaignPulseDotView(Context ctx) {
            super(ctx);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(AndroidUtilities.dp(1.2f));
            dotPaint.setStyle(Paint.Style.FILL);
        }

        void setPulseActive(boolean active, int color) {
            dotColor = color;
            pulseEnabled = active;
            setVisibility(active ? VISIBLE : GONE);
            syncAnim();
            invalidate();
        }

        private long lastPulseFrameMs;

        private void syncAnim() {
            Context ctx = getContext();
            boolean run = pulseEnabled
                    && isAttachedToWindow()
                    && getVisibility() == VISIBLE
                    && getWindowVisibility() == VISIBLE
                    && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                    && org.colgram.core.ColgramOptimizer.snapshotMotionState(ctx)
                    && ColgramMenuChrome.Motion.isMotionAllowed(ctx);
            if (run) {
                if (pulseAnim == null) {
                    lastPulseFrameMs = 0L;
                    // CG68: Single-shot pulse on state change instead of INFINITE loop (0fps idle).
                    pulseAnim = ValueAnimator.ofFloat(0f, 1f);
                    pulseAnim.setDuration(900L);
                    pulseAnim.setRepeatCount(0);
                    pulseAnim.setInterpolator(new LinearInterpolator());
                    pulseAnim.addUpdateListener(a -> {
                        Context c = getContext();
                        if (!isAttachedToWindow()
                                || org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                                || !org.colgram.core.ColgramOptimizer.snapshotMotionState(c)) {
                            stopAnim();
                            return;
                        }
                        long stepMs = Math.max(33L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(c));
                        long nowMs = android.os.SystemClock.uptimeMillis();
                        if (nowMs - lastPulseFrameMs < stepMs && (float) a.getAnimatedValue() < 0.99f) {
                            return;
                        }
                        lastPulseFrameMs = nowMs;
                        pulsePhase = (float) a.getAnimatedValue();
                        invalidate();
                    });
                    pulseAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            if (pulseAnim == animation) {
                                pulseAnim = null;
                                pulsePhase = 0f;
                                invalidate();
                            }
                        }
                    });
                    pulseAnim.start();
                }
            } else {
                stopAnim();
            }
        }

        private void stopAnim() {
            if (pulseAnim != null) {
                ValueAnimator a = pulseAnim;
                pulseAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            pulsePhase = 0f;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncAnim();
        }

        @Override
        protected void onDetachedFromWindow() {
            stopAnim();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (visibility == VISIBLE) {
                syncAnim();
            } else {
                stopAnim();
            }
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == VISIBLE) {
                syncAnim();
            } else {
                stopAnim();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float baseR = AndroidUtilities.dp(2.8f);
            float maxR = Math.min(cx, cy) - AndroidUtilities.dp(0.8f);
            if (pulseAnim != null && maxR > baseR) {
                float r = baseR + (maxR - baseR) * pulsePhase;
                int a = Math.round((1f - pulsePhase) * 165f);
                if (a > 2) {
                    ringPaint.setColor(ColgramUiKit.withAlpha(dotColor, a));
                    canvas.drawCircle(cx, cy, r, ringPaint);
                }
            }
            dotPaint.setColor(dotColor);
            canvas.drawCircle(cx, cy, baseR, dotPaint);
        }
    }

    private static final class SavedCampaignRowCell extends FrameLayout {
        private final Theme.ResourcesProvider rp;
        private final FrameLayout iconBadge;
        private final TextView titleView;
        private final CampaignPulseDotView statusPulseDot;
        private final TextView statusBadge;
        private final TextView subtitleView;
        private final FrameLayout switchHitBox;
        private final Switch checkBox;
        private boolean needDivider;
        private boolean activeState;
        private OnCampaignSwitchListener toggleListener;

        SavedCampaignRowCell(Context ctx, Theme.ResourcesProvider rp) {
            super(ctx);
            this.rp = rp;
            setWillNotDraw(false);
            setMinimumHeight(AndroidUtilities.dp(62));

            iconBadge = ColgramMenuChrome.createIconBadge(ctx, R.drawable.msg_send, ColgramMenuChrome.COLOR_EMERALD);
            addView(iconBadge, LayoutHelper.createFrame(29, 29, Gravity.LEFT | Gravity.CENTER_VERTICAL, 18, 0, 0, 0));

            LinearLayout textCol = new LinearLayout(ctx);
            textCol.setOrientation(LinearLayout.VERTICAL);
            addView(textCol, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 64, 9, 68, 9));

            LinearLayout topLine = new LinearLayout(ctx);
            topLine.setOrientation(LinearLayout.HORIZONTAL);
            topLine.setGravity(Gravity.CENTER_VERTICAL);
            textCol.addView(topLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            titleView = new TextView(ctx);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            topLine.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

            statusPulseDot = new CampaignPulseDotView(ctx);
            topLine.addView(statusPulseDot, LayoutHelper.createLinear(12, 12, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));

            statusBadge = new TextView(ctx);
            statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
            statusBadge.setTypeface(AndroidUtilities.bold());
            statusBadge.setSingleLine(true);
            statusBadge.setPadding(AndroidUtilities.dp(7), AndroidUtilities.dp(2), AndroidUtilities.dp(7), AndroidUtilities.dp(2));
            topLine.addView(statusBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            subtitleView = new TextView(ctx);
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            subtitleView.setSingleLine(true);
            subtitleView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            switchHitBox = new FrameLayout(ctx);
            checkBox = new Switch(ctx, rp);
            checkBox.setColors(Theme.key_switchTrack, Theme.key_switchTrackChecked,
                    Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundWhite);
            switchHitBox.addView(checkBox, LayoutHelper.createFrame(37, 20, Gravity.CENTER));
            switchHitBox.setOnClickListener(v -> {
                boolean next = !checkBox.isChecked();
                checkBox.setChecked(next, true);
                ColgramMenuChrome.Motion.animatePillStateChange(statusBadge, next);
                if (toggleListener != null) {
                    toggleListener.onToggle(next);
                }
            });
            addView(switchHitBox, LayoutHelper.createFrame(58, LayoutHelper.MATCH_PARENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            updateTheme();
        }

        void bind(String title, boolean active, String subtitle, boolean divider, OnCampaignSwitchListener onToggle) {
            this.activeState = active;
            this.needDivider = divider;
            this.toggleListener = onToggle;
            titleView.setText(title);
            statusBadge.setText(active ? "Активна" : "На паузе (сохранена)");
            statusPulseDot.setPulseActive(active, ColgramMenuChrome.COLOR_EMERALD);
            subtitleView.setText(subtitle == null ? "" : subtitle);
            checkBox.setChecked(active, false);
            setWillNotDraw(!divider);
            updateTheme();
            invalidate();
        }

        void setOnRowClickListener(Runnable listener) {
            if (listener != null) {
                setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 2));
                setOnClickListener(v -> listener.run());
            } else {
                setOnClickListener(null);
                setClickable(false);
            }
        }

        void updateTheme() {
            int accent = activeState ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_SLATE;
            int bg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
            iconBadge.setBackground(ColgramMenuChrome.createTelegramSquircleDrawable(accent, 9f));
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            boolean dark = Theme.isCurrentThemeDark();
            int pillBg = ColgramUiKit.withAlpha(accent, dark ? 0x2E : 0x18);
            int pillText = activeState
                    ? org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                            ColgramMenuChrome.COLOR_EMERALD, bg, 0xFF86EFAC, 0xFF15803D, 4.5)
                    : Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            statusBadge.setBackground(ColgramUiKit.makeRoundedBg(pillBg, 999f, 0, 0f));
            statusBadge.setTextColor(pillText);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (needDivider) {
                canvas.drawLine(AndroidUtilities.dp(64), getMeasuredHeight() - 1, getMeasuredWidth(), getMeasuredHeight() - 1, Theme.dividerPaint);
            }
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
                    view = new ProgressCardCell(context, ColgramBroadcastActivity.this::pauseAllRunningBroadcasts);
                    break;
                case ROW_SAVED_CAMPAIGN:
                    view = new SavedCampaignRowCell(context, resourceProvider);
                    break;
                case ROW_KOLITI_TIP:
                case ROW_BG_WARNING:
                    view = new ColgramUiKit.KolitiTipBannerCell(context, resourceProvider);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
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
            String guideTag = null;
            if (row.actionId == ACT_INCLUDE_EXCLUDE) guideTag = "guide_colemailer_include";
            else if (row.actionId == ACT_EDIT_TEMPLATE) guideTag = "guide_colemailer_template";
            else if (row.actionId == ACT_TOGGLE_COMMANDS) guideTag = "guide_colemailer_commands";
            else if (row.actionId == ACT_START_RUN) guideTag = "guide_colemailer_start_row";
            holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, guideTag);
            boolean divider = position + 1 < rows.size()
                    && (rows.get(position + 1).viewType == ROW_CHECK
                        || rows.get(position + 1).viewType == ROW_ACTION
                        || rows.get(position + 1).viewType == ROW_DETAIL
                        || rows.get(position + 1).viewType == ROW_SAVED_CAMPAIGN);
            switch (holder.getItemViewType()) {
                case ROW_HERO: {
                    ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                    ColgramColemailerEngine.BroadcastCampaign camp = activeCampaign();
                    ColgramNativeColemailerBridge.RunSnapshot snap = ColgramNativeColemailerBridge.getRunSnapshot();
                    boolean anyActive = ColgramNativeColemailerBridge.hasAnyActiveBroadcast(currentAccount);
                    int accent = (snap.running || anyActive)
                            ? (snap.running && snap.paused ? ColgramMenuChrome.COLOR_AMBER : ColgramMenuChrome.COLOR_EMERALD)
                            : ColgramMenuChrome.COLOR_BLUE;
                    String pill = snap.running
                            ? (snap.paused ? "Пауза" : (snap.processed + "/" + snap.total))
                            : (anyActive ? "Активна" : (ColgramConfig.isBroadcasterEnabled() ? "Готов" : "Выкл"));
                    hero.bind(R.drawable.msg_send, accent,
                            "Рассыльщик по папкам", row.value, pill,
                            "Папок: " + camp.folderNames.size(),
                            "Чатов: " + cachedResolvedCount,
                            "Отправлено: " + camp.sentCount);
                    hero.setLivePulse((snap.running && !snap.paused) || anyActive, accent);
                    ColgramMenuChrome.Motion.playHeroEntrance(hero);
                    break;
                }
                case ROW_PROGRESS:
                    ((ProgressCardCell) holder.itemView).bind(
                            ColgramNativeColemailerBridge.getRunSnapshot(),
                            row.checked,
                            row.iconColor);
                    break;
                case ROW_KOLITI_TIP:
                    ((ColgramUiKit.KolitiTipBannerCell) holder.itemView).bind(
                            row.title,
                            row.value,
                            "Показать",
                            ColgramMenuChrome.COLOR_CYAN,
                            () -> ColgramGuideSheet.showGuide(ColgramBroadcastActivity.this, ColgramGuideSheet.GUIDE_COLEMAILER));
                    break;
                case ROW_BG_WARNING: {
                    final boolean needBattery = row.checked;
                    final boolean needExactAlarm = row.iconColor != 0;
                    ((ColgramUiKit.KolitiTipBannerCell) holder.itemView).bind(
                            row.title,
                            row.value,
                            needBattery ? "Разрешить фон" : "Будильники",
                            ColgramMenuChrome.COLOR_AMBER,
                            () -> handleBackgroundReliabilityFixClick(needBattery, needExactAlarm));
                    break;
                }
                case ROW_SAVED_CAMPAIGN: {
                    SavedCampaignRowCell sc = (SavedCampaignRowCell) holder.itemView;
                    final String campName = row.campaignName;
                    sc.setOnRowClickListener(null);
                    sc.bind(row.title, row.checked, row.value, divider, nextEnabled -> {
                        if (TextUtils.isEmpty(campName)) return;
                        ColgramColemailerEngine.BroadcastCampaign target =
                                ColgramColemailerEngine.getInstance().getCampaign(campName);
                        if (nextEnabled && target != null
                                && TextUtils.isEmpty(target.text) && TextUtils.isEmpty(target.mediaPath)) {
                            ColgramUiKit.showNotice(ColgramBroadcastActivity.this, R.drawable.msg_info,
                                    "Сначала задайте текст или медиа-вложение", true);
                            openEditOptionsForCampaign(campName);
                            refreshFoldersAndCount();
                            return;
                        }
                        boolean changed = ColgramNativeColemailerBridge.setCampaignPausedState(currentAccount, campName, nextEnabled);
                        refreshFoldersAndCount();
                        if (!nextEnabled) {
                            showBroadcastBulletin(
                                    ColgramBroadcastActivity.this,
                                    "Рассылка на паузе — настройки сохранены",
                                    "«" + row.title + "» можно включить снова в любой момент",
                                    "Включить",
                                    () -> {
                                        ColgramNativeColemailerBridge.setCampaignPausedState(currentAccount, campName, true);
                                        refreshFoldersAndCount();
                                    });
                        } else if (!changed && target != null && ColgramColemailerEngine.isManualOnlyCampaign(target)) {
                            ColgramUiKit.showNotice(ColgramBroadcastActivity.this, R.drawable.msg_info,
                                    "Автоповтор выкл (ручной режим): нажмите «Запустить сейчас» или настройте автоповтор", false);
                        } else {
                            showBroadcastBulletin(
                                    ColgramBroadcastActivity.this,
                                    "Рассылка возобновлена",
                                    "«" + row.title + "» активна",
                                    null,
                                    null);
                        }
                    });
                    break;
                }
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
                            row.iconRes, row.iconColor, divider, row.actionId != ACT_NONE);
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
                new Class[]{ColgramMenuChrome.HeroBannerCell.class, ProgressCardCell.class, SavedCampaignRowCell.class, ColgramUiKit.KolitiTipBannerCell.class}, null, null, () -> {
            if (listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    } else if (ch instanceof ProgressCardCell) {
                        ((ProgressCardCell) ch).updateTheme();
                    } else if (ch instanceof SavedCampaignRowCell) {
                        ((SavedCampaignRowCell) ch).updateTheme();
                    } else if (ch instanceof ColgramUiKit.KolitiTipBannerCell) {
                        ((ColgramUiKit.KolitiTipBannerCell) ch).updateTheme();
                    }
                }
            }
            ColgramMenuChrome.styleActionBar(actionBar);
        }, Theme.key_windowBackgroundWhite));
        return list;
    }
}

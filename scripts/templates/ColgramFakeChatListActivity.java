package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramFakeChatStore;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CombinedDrawable;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EmojiView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ScamDrawable;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native Telegram-styled manager for Colgram's local Fake Chat / Sandbox Dialogue Studio.
 * Zero network calls, zero touches to Telegram's `cache4.db`.
 */
public class ColgramFakeChatListActivity extends BaseFragment implements ColgramFakeChatStore.ChangeListener {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_ADD = 2;
    private static final int MENU_GUIDE = 3;
    private static final int SUB_PICK_USER = 10;
    private static final int SUB_CREATE_CUSTOM = 11;
    private static final int SUB_IMPORT_JSON = 12;
    private static final int SUB_CREATE_GROUP = 13;

    public static final int REQ_PICK_AVATAR = 28501;

    private static final int TYPE_HEADER = 1;
    private static final int TYPE_ACTION = 2;
    private static final int TYPE_THREAD = 3;
    private static final int TYPE_EMPTY = 4;
    private static final int TYPE_INFO = 5;
    private static final int TYPE_SHADOW = 6;
    private static final int TYPE_CHECK = 7;

    private static final int ACT_PICK_TELEGRAM_USER = 101;
    private static final int ACT_CREATE_CUSTOM_CONTACT = 102;
    private static final int ACT_IMPORT_JSON = 103;
    private static final int ACT_CREATE_CUSTOM_GROUP = 104;

    private static final int CHK_STEALTH_MODE = 201;
    private static final int CHK_PLAY_SOUNDS = 202;
    private static final int CHK_DIRECTOR_MENU = 203;

    public interface AvatarPickedCallback {
        void onAvatarPicked(String localPath);
    }

    public interface ContactEditorSavedCallback {
        void onSaved(ColgramFakeChatStore.FakeThread saved, boolean isNew);
    }

    public interface EmojiStatusPickedCallback {
        void onEmojiPicked(long documentId);
    }

    private static final class RowItem {
        final int type;
        final int id;
        final String title;
        final String value;
        final int iconRes;
        final int iconColor;
        final boolean checked;
        final ColgramFakeChatStore.FakeThread thread;

        RowItem(int type, int id, String title, String value, int iconRes, int iconColor,
                boolean checked, ColgramFakeChatStore.FakeThread thread) {
            this.type = type;
            this.id = id;
            this.title = title;
            this.value = value;
            this.iconRes = iconRes;
            this.iconColor = iconColor;
            this.checked = checked;
            this.thread = thread;
        }
    }

    private final List<RowItem> rows = new ArrayList<>();
    private final List<ColgramFakeChatStore.FakeThread> threads = new ArrayList<>();
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "colgram-fake-chat-list-io");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean destroyed;
    private String searchQuery = "";
    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private AvatarPickedCallback pendingAvatarCallback;
    private long pendingAvatarThreadId;

    public ColgramFakeChatListActivity() {
        super();
    }

    @Override
    public boolean onFragmentCreate() {
        ColgramFakeChatStore.addListener(this);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        pendingAvatarCallback = null;
        ColgramFakeChatStore.removeListener(this);
        ioExec.shutdownNow();
        super.onFragmentDestroy();
    }

    @Override
    public void onResume() {
        super.onResume();
        reloadThreadsAsync();
    }

    @Override
    public void onFakeChatsChanged(int account) {
        if (destroyed || account != currentAccount) return;
        AndroidUtilities.runOnUIThread(this::reloadThreadsAsync);
    }

    @Override
    public View createView(Context context) {
        ColgramFakeChatStore.init(context);

        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setTitle("Фейк-чаты");
        actionBar.setAllowOverlayTitle(true);
        ColgramMenuChrome.styleActionBar(actionBar);

        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem searchItem = menu.addItem(MENU_SEARCH, R.drawable.msg_search).setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                    @Override
                    public void onSearchExpand() {
                        searchQuery = "";
                        rebuildRows();
                    }

                    @Override
                    public void onSearchCollapse() {
                        searchQuery = "";
                        rebuildRows();
                    }

                    @Override
                    public void onTextChanged(EditText editText) {
                        searchQuery = editText == null || editText.getText() == null
                                ? "" : editText.getText().toString().trim();
                        rebuildRows();
                    }
                });
        searchItem.setSearchFieldHint("Поиск фейк-чатов...");

        ActionBarMenuItem guideItem = menu.addItem(MENU_GUIDE, R.drawable.msg_info);
        guideItem.setContentDescription("Гайд по фейк-чатам");

        ActionBarMenuItem addItem = menu.addItem(MENU_ADD, R.drawable.msg_add);
        addItem.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_fakechat_create");
        addItem.setContentDescription("Новый фейк-чат");
        addItem.addSubItem(SUB_PICK_USER, R.drawable.msg_contacts, "Перенести из чата / группы / канала");
        addItem.addSubItem(SUB_CREATE_CUSTOM, R.drawable.msg_contact_add, "Создать своего собеседника");
        addItem.addSubItem(SUB_CREATE_GROUP, R.drawable.msg_groups_create, "Создать группу / канал");
        addItem.addSubItem(SUB_IMPORT_JSON, R.drawable.msg_download, "Импорт чата из JSON");

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_GUIDE) {
                    ColgramGuideSheet.showGuide(ColgramFakeChatListActivity.this, ColgramGuideSheet.GUIDE_FAKECHAT);
                } else if (id == SUB_PICK_USER) {
                    openTelegramUserPicker();
                } else if (id == SUB_CREATE_CUSTOM) {
                    openCreateCustomSheet();
                } else if (id == SUB_CREATE_GROUP) {
                    openCreateCustomGroupOrChannelSheet();
                } else if (id == SUB_IMPORT_JSON) {
                    openImportJsonSheet();
                }
            }
        });

        FrameLayout frameLayout = new FrameLayout(context);
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider));
        fragmentView = frameLayout;

        listView = new RecyclerListView(context, resourceProvider);
        listView.setVerticalScrollBarEnabled(false);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);
        ColgramMenuChrome.setupTelegramSectionsList(listView);

        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) return;
            RowItem item = rows.get(position);
            if (item.type == TYPE_CHECK) {
                handleCheckToggle(item.id);
            } else if (item.type == TYPE_ACTION) {
                if (item.id == ACT_PICK_TELEGRAM_USER) {
                    openTelegramUserPicker();
                } else if (item.id == ACT_CREATE_CUSTOM_CONTACT) {
                    openCreateCustomSheet();
                } else if (item.id == ACT_CREATE_CUSTOM_GROUP) {
                    openCreateCustomGroupOrChannelSheet();
                } else if (item.id == ACT_IMPORT_JSON) {
                    openImportJsonSheet();
                }
            } else if (item.type == TYPE_THREAD && item.thread != null) {
                presentFragment(ColgramFakeChatActivity.openThread(item.thread.id));
            }
        });

        listView.setOnItemLongClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) return false;
            RowItem item = rows.get(position);
            if (item.type != TYPE_THREAD || item.thread == null) return false;
            showThreadContextMenu(view, item.thread);
            return true;
        });

        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        rebuildRows();
        reloadThreadsAsync();
        return fragmentView;
    }

    private void handleCheckToggle(int checkId) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        if (checkId == CHK_STEALTH_MODE) {
            boolean next = !ColgramFakeChatStore.isStealthModeEnabled(ctx);
            ColgramFakeChatStore.setStealthModeEnabled(ctx, next);
            rebuildRows();
            ColgramUiKit.showNotice(this, R.drawable.msg_secret,
                    next ? "Режим без палева включён — чат 1:1 как настоящий Telegram"
                            : "Инструменты чата доступны в меню ⋮ и по удержанию скрепки или отправки",
                    false);
        } else if (checkId == CHK_PLAY_SOUNDS) {
            boolean next = !ColgramFakeChatStore.isSoundsEnabled(ctx);
            ColgramFakeChatStore.setSoundsEnabled(ctx, next);
            rebuildRows();
        } else if (checkId == CHK_DIRECTOR_MENU) {
            boolean next = !ColgramFakeChatStore.isDirectorMenuItemEnabled(ctx);
            ColgramFakeChatStore.setDirectorMenuItemEnabled(ctx, next);
            rebuildRows();
        }
    }

    private void reloadThreadsAsync() {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        final int acc = currentAccount;
        try {
            ioExec.execute(() -> {
                List<ColgramFakeChatStore.FakeThread> loaded = ColgramFakeChatStore.listThreads(ctx, acc);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) return;
                    threads.clear();
                    threads.addAll(loaded);
                    rebuildRows();
                });
            });
        } catch (Throwable ignored) {}
    }

    private List<ColgramFakeChatStore.FakeThread> getFilteredThreads() {
        if (TextUtils.isEmpty(searchQuery)) {
            return threads;
        }
        String q = searchQuery.toLowerCase(Locale.ROOT);
        List<ColgramFakeChatStore.FakeThread> filtered = new ArrayList<>();
        for (int i = 0; i < threads.size(); i++) {
            ColgramFakeChatStore.FakeThread t = threads.get(i);
            String title = resolveThreadTitle(t).toLowerCase(Locale.ROOT);
            String uname = t.customUsername == null ? "" : t.customUsername.toLowerCase(Locale.ROOT);
            String bio = t.customBio == null ? "" : t.customBio.toLowerCase(Locale.ROOT);
            String prev = t.lastMessagePreview == null ? "" : t.lastMessagePreview.toLowerCase(Locale.ROOT);
            if (title.contains(q) || uname.contains(q) || bio.contains(q) || prev.contains(q)) {
                filtered.add(t);
            }
        }
        return filtered;
    }

    private void rebuildRows() {
        rows.clear();
        Context ctx = getParentActivity();
        boolean searching = !TextUtils.isEmpty(searchQuery);
        List<ColgramFakeChatStore.FakeThread> visibleThreads = getFilteredThreads();

        if (!searching) {
            rows.add(new RowItem(TYPE_HEADER, 0, "Режим маскировки", null, 0, 0, false, null));
            boolean stealth = ColgramFakeChatStore.isStealthModeEnabled(ctx);
            boolean sounds = ColgramFakeChatStore.isSoundsEnabled(ctx);
            boolean dirMenu = ColgramFakeChatStore.isDirectorMenuItemEnabled(ctx);
            rows.add(new RowItem(TYPE_CHECK, CHK_STEALTH_MODE,
                    "Режим без палева",
                    "Максимальная маскировка 1:1 под Telegram; управление скрыто в меню ⋮ и по удержанию скрепки или отправки",
                    0, 0, stealth, null));
            rows.add(new RowItem(TYPE_CHECK, CHK_PLAY_SOUNDS,
                    "Звуки сообщений",
                    "Оригинальные звуки отправки и входящих авто-ответов Telegram",
                    0, 0, sounds, null));
            rows.add(new RowItem(TYPE_CHECK, CHK_DIRECTOR_MENU,
                    "Инструменты в меню ⋮",
                    "Смена отправителя («Писать от»), авто-ответ, статус и доп. инструменты внутри меню ⋮",
                    0, 0, dirMenu, null));

            rows.add(new RowItem(TYPE_SHADOW, 0, null, null, 0, 0, false, null));
            rows.add(new RowItem(TYPE_HEADER, 0, "Создать диалог", null, 0, 0, false, null));
            rows.add(new RowItem(TYPE_ACTION, ACT_PICK_TELEGRAM_USER,
                    "Перенести из чата / группы / канала",
                    "Полностью или часть",
                    R.drawable.msg_contacts, 0, false, null));
            rows.add(new RowItem(TYPE_ACTION, ACT_CREATE_CUSTOM_CONTACT,
                    "Создать своего собеседника",
                    "Имя, фото, статус, профиль",
                    R.drawable.msg_contact_add, 0, false, null));
            rows.add(new RowItem(TYPE_ACTION, ACT_CREATE_CUSTOM_GROUP,
                    "Создать группу или канал",
                    "Участники, посты, просмотры",
                    R.drawable.msg_groups_create, 0, false, null));
            rows.add(new RowItem(TYPE_ACTION, ACT_IMPORT_JSON,
                    "Импортировать чат из JSON",
                    "Резервная копия",
                    R.drawable.msg_download, 0, false, null));

            rows.add(new RowItem(TYPE_SHADOW, 0, null, null, 0, 0, false, null));
        }

        String chatsHeader = visibleThreads.isEmpty()
                ? (searching ? "Ничего не найдено" : "Сохранённые фейк-чаты")
                : ("Сохранённые фейк-чаты (" + visibleThreads.size() + ")");
        rows.add(new RowItem(TYPE_HEADER, 0, chatsHeader, null, 0, 0, false, null));

        if (visibleThreads.isEmpty()) {
            rows.add(new RowItem(TYPE_EMPTY, 0,
                    searching ? "По запросу «" + searchQuery + "» чатов нет" : "Пока нет сохранённых фейк-чатов",
                    searching
                            ? "Попробуйте изменить запрос или создать новый фейк-чат."
                            : "Выберите любого контакта Telegram или создайте своего собеседника выше.",
                    0, 0, false, null));
        } else {
            for (int i = 0; i < visibleThreads.size(); i++) {
                rows.add(new RowItem(TYPE_THREAD, 0, null, null, 0, 0, false, visibleThreads.get(i)));
            }
        }

        if (!searching) {
            rows.add(new RowItem(TYPE_INFO, 0,
                    "Внутри чата нет лишних кнопок и панелей — он выглядит 1:1 как настоящий Telegram. "
                            + "Короткое нажатие на микрофон (или удержание кнопки отправки с текстом) быстро меняет отправителя, "
                            + "удержание микрофона записывает голосовое, удержание скрепки открывает меню инструментов "
                            + "(авто-ответ с «печатает…», статус, системные события, форматирование), "
                            + "а во время звонка удержание имени или аватара открывает параметры звонка. "
                            + "Нажатие на шапку открывает профиль 1:1.",
                    null, 0, 0, false, null));
        }

        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
    }

    private void openTelegramUserPicker() {
        Bundle args = new Bundle();
        args.putBoolean("onlySelect", true);
        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_DEFAULT);
        args.putBoolean("allowGlobalSearch", true);
        args.putBoolean("checkCanWrite", false);
        DialogsActivity picker = new DialogsActivity(args);
        picker.setDelegate(new DialogsActivity.DialogsActivityDelegate() {
            @Override
            public boolean didSelectDialogs(
                    DialogsActivity fragment,
                    ArrayList<MessagesStorage.TopicKey> dids,
                    CharSequence message,
                    boolean param,
                    boolean notify,
                    int scheduleDate,
                    int scheduleRepeatPeriod,
                    TopicsFragment topicsFragment) {
                if (dids == null || dids.isEmpty()) {
                    return false;
                }
                long rawDialogId = dids.get(0).dialogId;
                if (rawDialogId == 0L) {
                    return false;
                }
                long resolvedDialogId = rawDialogId;
                boolean unresolvableEncrypted = false;
                if (DialogObject.isEncryptedDialog(rawDialogId)) {
                    int encId = DialogObject.getEncryptedChatId(rawDialogId);
                    TLRPC.EncryptedChat encChat = MessagesController.getInstance(currentAccount).getEncryptedChat(encId);
                    if (encChat != null && encChat.user_id > 0L) {
                        resolvedDialogId = encChat.user_id;
                    } else {
                        unresolvableEncrypted = true;
                    }
                }
                final long dialogId = resolvedDialogId;
                final boolean showEncryptedNotice = unresolvableEncrypted;
                fragment.finishFragment();
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) return;
                    if (showEncryptedNotice || dialogId == 0L) {
                        ColgramUiKit.showNotice(ColgramFakeChatListActivity.this, R.drawable.msg_secret,
                                "Секретный чат недоступен для прямого импорта — выберите обычный диалог", true);
                        return;
                    }
                    ColgramFakeChatActivity.showImportOrOpenSheet(
                            ColgramFakeChatListActivity.this, currentAccount, dialogId, null);
                }, 120);
                return true;
            }
        });
        presentFragment(picker);
    }

    private void openCreateCustomGroupOrChannelSheet() {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of(
                "Фейк-группа",
                "Несколько участников с именами и аватарами + полное редактирование",
                R.drawable.msg_groups_create));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Фейк-канал",
                "Посты канала с редактируемым счётчиком просмотров и реакциями",
                R.drawable.msg_channel));
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_groups_create,
                "Создать группу или канал", null, items, idx -> {
                    final String peerType = (idx == 1)
                            ? ColgramFakeChatStore.PEER_TYPE_CHANNEL
                            : ColgramFakeChatStore.PEER_TYPE_GROUP;
                    final String titleHint = (idx == 1) ? "Название канала" : "Название группы";
                    ColgramUiKit.showInputSheet(act, resourceProvider,
                            idx == 1 ? R.drawable.msg_channel : R.drawable.msg_groups_create,
                            idx == 1 ? "Новый фейк-канал" : "Новая фейк-группа",
                            "Введите название (аватар, число участников и описание можно изменить в профиле)",
                            titleHint, "",
                            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                            false, false, true, "Создать",
                            val -> {
                                String title = val == null ? "" : val.trim();
                                if (title.isEmpty()) {
                                    title = ColgramFakeChatStore.PEER_TYPE_CHANNEL.equals(peerType) ? "Канал" : "Группа";
                                }
                                int defMembers = ColgramFakeChatStore.PEER_TYPE_CHANNEL.equals(peerType) ? 1250 : 48;
                                ColgramFakeChatStore.FakeThread created = ColgramFakeChatStore.createCustomGroupOrChannelThread(
                                        act, currentAccount, peerType, title, "", "", defMembers, false, "");
                                if (created != null) {
                                    reloadThreadsAsync();
                                    presentFragment(ColgramFakeChatActivity.openThread(created.id));
                                } else {
                                    ColgramUiKit.showNotice(ColgramFakeChatListActivity.this, R.drawable.msg_info,
                                            "Не удалось создать фейк-чат", true);
                                }
                            }, null, null);
                });
    }

    private void openCreateCustomSheet() {
        showContactEditorSheet(this, currentAccount, null, (threadId, cb) -> launchAvatarPicker(threadId, cb),
                (saved, isNew) -> {
                    if (saved != null) {
                        reloadThreadsAsync();
                        if (isNew) {
                            presentFragment(ColgramFakeChatActivity.openThread(saved.id));
                        }
                    }
                });
    }

    private void openImportJsonSheet() {
        Activity act = getParentActivity();
        if (act == null) return;
        ColgramUiKit.showInputSheet(
                act, resourceProvider, R.drawable.msg_download,
                "Импорт фейк-чата (JSON)",
                "Вставьте JSON-резервную копию фейк-чата, экспортированную ранее.",
                "{\"schema\":2,\"thread\":...}",
                "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                false, false, false, "Импортировать",
                val -> {
                    final String json = val == null ? "" : val.trim();
                    if (json.isEmpty() || destroyed || ioExec.isShutdown()) return;
                    final int acc = currentAccount;
                    ioExec.execute(() -> {
                        ColgramFakeChatStore.FakeThread imported = ColgramFakeChatStore.importThreadFromJson(act, acc, json);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (destroyed) return;
                            if (imported != null) {
                                ColgramUiKit.showNotice(this, R.drawable.msg_download, "Фейк-чат импортирован", false);
                                reloadThreadsAsync();
                                presentFragment(ColgramFakeChatActivity.openThread(imported.id));
                            } else {
                                ColgramUiKit.showNotice(this, R.drawable.msg_info, "Некорректный JSON фейк-чата", true);
                            }
                        });
                    });
                }, null, null);
    }

    private void showThreadContextMenu(View anchorView, final ColgramFakeChatStore.FakeThread thread) {
        if (thread == null || getParentActivity() == null) return;
        String editLabel = thread.isChannel()
                ? "Редактировать канал"
                : (thread.isGroup() ? "Редактировать группу" : "Профиль и статус собеседника");
        ItemOptions.makeOptions(this, anchorView)
                .add(R.drawable.msg_openprofile, "Открыть чат", () ->
                        presentFragment(ColgramFakeChatActivity.openThread(thread.id)))
                .add(R.drawable.msg_edit, editLabel, () -> {
                    if (thread.isChatDialog()) {
                        showGroupOrChannelEditorSheet(this, currentAccount, thread,
                                (tid, cb) -> launchAvatarPicker(tid, cb),
                                (saved, isNew) -> reloadThreadsAsync());
                    } else {
                        showContactEditorSheet(this, currentAccount, thread,
                                (tid, cb) -> launchAvatarPicker(tid, cb),
                                (saved, isNew) -> reloadThreadsAsync());
                    }
                })
                .add(thread.pinnedInList ? R.drawable.msg_unpin : R.drawable.msg_pin,
                        thread.pinnedInList ? "Открепить в списке" : "Закрепить сверху",
                        () -> togglePinInListAsync(thread))
                .add(R.drawable.msg_copy, "Дублировать чат", () -> duplicateThreadAsync(thread.id))
                .add(R.drawable.msg_share, "Экспорт JSON (в буфер)", () -> exportThreadJsonAsync(thread.id))
                .add(R.drawable.msg_clear, "Очистить сообщения", () -> confirmClearMessages(thread))
                .addGap()
                .add(R.drawable.msg_delete, "Удалить чат", true, () -> confirmDeleteThread(thread))
                .setGravity(Gravity.END)
                .show();
    }

    private void togglePinInListAsync(final ColgramFakeChatStore.FakeThread thread) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || thread == null || ioExec.isShutdown()) return;
        final boolean next = !thread.pinnedInList;
        ioExec.execute(() -> {
            ColgramFakeChatStore.setThreadPinnedInList(ctx, thread.id, next);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed) reloadThreadsAsync();
            });
        });
    }

    private void exportThreadJsonAsync(final long threadId) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        ioExec.execute(() -> {
            final String json = ColgramFakeChatStore.exportThreadToJson(ctx, threadId);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                if (!TextUtils.isEmpty(json)) {
                    AndroidUtilities.addToClipboard(json);
                    ColgramUiKit.showNotice(this, R.drawable.msg_copy, "JSON резервная копия скопирована в буфер", false);
                } else {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось экспортировать чат", true);
                }
            });
        });
    }

    private void duplicateThreadAsync(final long threadId) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        ioExec.execute(() -> {
            ColgramFakeChatStore.FakeThread copy = ColgramFakeChatStore.duplicateThread(ctx, threadId);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                if (copy != null) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_copy, "Чат дублирован", false);
                    reloadThreadsAsync();
                }
            });
        });
    }

    private void confirmClearMessages(final ColgramFakeChatStore.FakeThread thread) {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        ColgramUiKit.showConfirmSheet(
                act, resourceProvider, R.drawable.msg_clear,
                "Очистить сообщения?",
                "Все сообщения и локальные медиафайлы в чате «" + resolveThreadTitle(thread) + "» будут удалены.",
                "Очистить", true,
                () -> {
                    if (destroyed || ioExec.isShutdown()) return;
                    ioExec.execute(() -> {
                        ColgramFakeChatStore.clearMessages(act, thread.id);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!destroyed) {
                                ColgramUiKit.showNotice(this, R.drawable.msg_clear, "Сообщения очищены", false);
                                reloadThreadsAsync();
                            }
                        });
                    });
                },
                LocaleController.getString(R.string.Cancel), null);
    }

    private void confirmDeleteThread(final ColgramFakeChatStore.FakeThread thread) {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        ColgramUiKit.showConfirmSheet(
                act, resourceProvider, R.drawable.msg_delete,
                "Удалить фейк-чат?",
                "Чат «" + resolveThreadTitle(thread) + "» и все его локальные файлы будут удалены безвозвратно.",
                "Удалить", true,
                () -> {
                    if (destroyed || ioExec.isShutdown()) return;
                    ioExec.execute(() -> {
                        ColgramFakeChatStore.deleteThread(act, thread.id);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!destroyed) {
                                ColgramUiKit.showNotice(this, R.drawable.msg_delete, "Фейк-чат удалён", false);
                                reloadThreadsAsync();
                            }
                        });
                    });
                },
                LocaleController.getString(R.string.Cancel), null);
    }

    private void launchAvatarPicker(long threadId, AvatarPickedCallback callback) {
        pendingAvatarThreadId = threadId;
        pendingAvatarCallback = callback;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            startActivityForResult(intent, REQ_PICK_AVATAR);
        } catch (Throwable err) {
            FileLog.e(err);
            pendingAvatarCallback = null;
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось открыть выбор изображения", true);
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_AVATAR && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            final Activity act = getParentActivity();
            final AvatarPickedCallback cb = pendingAvatarCallback;
            final long tid = pendingAvatarThreadId;
            pendingAvatarCallback = null;
            if (destroyed || ioExec.isShutdown() || act == null || cb == null) return;
            final Context appCtx = act.getApplicationContext();
            try {
                ioExec.execute(() -> {
                    String savedPath = copyAvatarUriToIsolatedMedia(appCtx, tid, uri);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (!destroyed && !TextUtils.isEmpty(savedPath)) {
                            cb.onAvatarPicked(savedPath);
                        } else if (!destroyed) {
                            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось импортировать аватар", true);
                        }
                    });
                });
            } catch (RejectedExecutionException ignored) {}
        }
    }

    public static String copyAvatarUriToIsolatedMedia(Context ctx, long threadId, Uri uri) {
        if (ctx == null || uri == null) return "";
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return "";
            String ext = "jpg";
            String mime = ctx.getContentResolver().getType(uri);
            if (mime != null) {
                if (mime.contains("png")) ext = "png";
                else if (mime.contains("webp")) ext = "webp";
            }
            return ColgramFakeChatStore.copyStreamToThreadMedia(ctx, threadId, in, "avatar", ext);
        } catch (Throwable err) {
            FileLog.e(err);
            return "";
        }
    }

    public interface AvatarPickerLauncher {
        void launch(long threadId, AvatarPickedCallback callback);
    }

    /**
     * Opens Telegram's native EmojiView (with non-Premium custom emoji unlock) to pick ANY
     * animated Custom Emoji Status for a fake contact.
     */
    public static void showEmojiStatusPickerSheet(
            final BaseFragment fragment,
            final int account,
            final EmojiStatusPickedCallback callback) {
        if (fragment == null || callback == null) return;
        final Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing()) return;
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_premium_liststar, pal.accentPrimary,
                "Эмодзи-статус собеседника",
                "Выберите любой анимированный Telegram Premium эмодзи-статус",
                null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final BottomSheet sheet = new BottomSheet(act, false, rp);
        sheet.setApplyBottomPadding(false);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        final EmojiView pickerEmoji = new EmojiView(
                fragment, true, false, false, act, true, null, null, true, rp, false);
        pickerEmoji.allowEmojisForNonPremium(true);
        pickerEmoji.setAllow(true, false, false, false);
        pickerEmoji.emojiCacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
        try {
            MediaDataController mdc = MediaDataController.getInstance(account);
            mdc.checkStickers(MediaDataController.TYPE_EMOJIPACKS);
            mdc.checkFeaturedEmoji();
        } catch (Throwable ignored) {}

        final AtomicBoolean cleaned = new AtomicBoolean(false);
        final Runnable cleanup = () -> {
            if (cleaned.compareAndSet(false, true)) {
                try {
                    NotificationCenter nc = NotificationCenter.getInstance(account);
                    if (nc != null) {
                        nc.removeObserver(pickerEmoji, NotificationCenter.stickersDidLoad);
                        nc.removeObserver(pickerEmoji, NotificationCenter.recentDocumentsDidLoad);
                        nc.removeObserver(pickerEmoji, NotificationCenter.groupStickersDidLoad);
                    }
                } catch (Throwable ignored) {}
                try { pickerEmoji.onDestroy(); } catch (Throwable ignored) {}
            }
        };

        pickerEmoji.setDelegate(new EmojiView.EmojiViewDelegate() {
            @Override
            public void onCustomEmojiSelected(long documentId, TLRPC.Document document, String emoticon, boolean isRecent) {
                long docId = document != null ? document.id : documentId;
                if (docId == 0L) return;
                sheet.dismiss();
                callback.onEmojiPicked(docId);
            }
        });

        FrameLayout holder = new FrameLayout(act);
        holder.addView(pickerEmoji, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 330));
        root.addView(holder, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 330, 0, 0, 0, 8));

        TextView clearBtn = ColgramUiKit.makeCtaButton(
                act, "Убрать эмодзи-статус",
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        clearBtn.setOnClickListener(v -> {
            sheet.dismiss();
            callback.onEmojiPicked(0L);
        });
        root.addView(clearBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        pickerEmoji.setShowing(true);
        pickerEmoji.onOpen(true, false);

        sheet.setOnDismissListener(d -> cleanup.run());
        sheet.setCustomView(root);
        try {
            fragment.showDialog(sheet, true, d -> cleanup.run());
        } catch (Throwable err) {
            FileLog.e(err);
            cleanup.run();
        }
    }

    public static void showGroupOrChannelEditorSheet(
            final BaseFragment fragment,
            final int account,
            final ColgramFakeChatStore.FakeThread existing,
            final AvatarPickerLauncher avatarLauncher,
            final ContactEditorSavedCallback savedCallback) {
        if (fragment == null || existing == null) return;
        final Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing()) return;

        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final ColgramFakeChatStore.FakeThread draft = existing.copy();
        final boolean isChannel = draft.isChannel();

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal,
                isChannel ? R.drawable.msg_channel : R.drawable.msg_groups_create,
                pal.accentPrimary,
                isChannel ? "Редактировать канал" : "Редактировать группу",
                isChannel
                        ? "Название, описание, число подписчиков, аватар и значок"
                        : "Название, описание, число участников, аватар и значок",
                null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout avatarCard = ColgramUiKit.makeCard(act, pal, false);
        avatarCard.setOrientation(LinearLayout.HORIZONTAL);
        avatarCard.setGravity(Gravity.CENTER_VERTICAL);

        final BackupImageView avatarPreview = new BackupImageView(act);
        avatarPreview.setRoundRadius(AndroidUtilities.dp(26));
        final AvatarDrawable avatarDrawable = new AvatarDrawable(rp);
        avatarCard.addView(avatarPreview, LayoutHelper.createLinear(52, 52, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

        final Runnable refreshAvatarPreview = () -> {
            String title = TextUtils.isEmpty(draft.customName) ? (isChannel ? "Канал" : "Группа") : draft.customName;
            avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, draft.id), title, null);
            if (!TextUtils.isEmpty(draft.customAvatarPath) && new File(draft.customAvatarPath).isFile()) {
                avatarPreview.setImage(ImageLocation.getForPath(draft.customAvatarPath), "52_52", avatarDrawable, draft);
            } else if (draft.resolveRealChatId() > 0L) {
                TLRPC.Chat realChat = MessagesController.getInstance(account).getChat(draft.resolveRealChatId());
                if (realChat != null) {
                    avatarDrawable.setInfo(account, realChat);
                    avatarPreview.setForUserOrChat(realChat, avatarDrawable);
                } else {
                    avatarPreview.setImageDrawable(avatarDrawable);
                }
            } else {
                avatarPreview.setImageDrawable(avatarDrawable);
            }
        };
        refreshAvatarPreview.run();

        LinearLayout avatarBtns = new LinearLayout(act);
        avatarBtns.setOrientation(LinearLayout.VERTICAL);
        TextView pickAvBtn = new TextView(act);
        pickAvBtn.setText("Выбрать фото аватара");
        pickAvBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
        pickAvBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        pickAvBtn.setTypeface(AndroidUtilities.bold());
        pickAvBtn.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 8, 8));
        pickAvBtn.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(6), AndroidUtilities.dp(8), AndroidUtilities.dp(6));
        pickAvBtn.setOnClickListener(v -> {
            if (avatarLauncher != null) {
                avatarLauncher.launch(draft.id, localPath -> {
                    draft.customAvatarPath = localPath == null ? "" : localPath;
                    refreshAvatarPreview.run();
                });
            }
        });
        avatarBtns.addView(pickAvBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView clearAvBtn = new TextView(act);
        clearAvBtn.setText("Сбросить локальное фото");
        clearAvBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, rp));
        clearAvBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        clearAvBtn.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 8, 8));
        clearAvBtn.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4));
        clearAvBtn.setOnClickListener(v -> {
            draft.customAvatarPath = "";
            refreshAvatarPreview.run();
        });
        avatarBtns.addView(clearAvBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        avatarCard.addView(avatarBtns, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        body.addView(avatarCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final EditTextBoldCursor nameInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal, isChannel ? "Название канала" : "Название группы", draft.customName,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, nameInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor userInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal, "Ссылка / @username (необязательно)", draft.customUsername,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, userInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor membersInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal, isChannel ? "Количество подписчиков" : "Количество участников",
                String.valueOf(Math.max(0, draft.memberCount)),
                InputType.TYPE_CLASS_NUMBER, true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, membersInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor bioInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal, "Описание", draft.customBio,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, false);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, bioInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final TextCheckCell verifiedRow = new TextCheckCell(act, rp);
        verifiedRow.setTextAndCheck("Галочка Verified", draft.verified, true);
        verifiedRow.setOnClickListener(v -> {
            draft.verified = !draft.verified;
            verifiedRow.setChecked(draft.verified);
        });
        body.addView(verifiedRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final TextSettingsCell emojiStatusRow = new TextSettingsCell(act, rp);
        final Runnable refreshEmojiRow = () -> emojiStatusRow.setTextAndValue(
                "Эмодзи-статус",
                draft.emojiStatusDocId != 0L ? ("ID " + draft.emojiStatusDocId) : "Нет",
                false);
        refreshEmojiRow.run();
        emojiStatusRow.setOnClickListener(v -> showEmojiStatusPickerSheet(fragment, account, docId -> {
            draft.emojiStatusDocId = docId;
            refreshEmojiRow.run();
        }));
        body.addView(emojiStatusRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        int maxScrollH = Math.max(AndroidUtilities.dp(240), (int) (AndroidUtilities.displaySize.y * 0.56f));
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, Math.min(maxScrollH, AndroidUtilities.dp(420)), 0, 0, 0, 10));

        final BottomSheet sheet = new BottomSheet(act, true, rp);
        sheet.setApplyBottomPadding(false);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);
        sheet.setCustomView(root);

        TextView cancelBtn = ColgramUiKit.makeCtaButton(
                act, LocaleController.getString(R.string.Cancel),
                pal.cardSurface, pal.textPrimary, true, pal.borderSubtle);
        cancelBtn.setOnClickListener(v -> sheet.dismiss());

        TextView saveBtn = ColgramUiKit.makeCtaButton(
                act, "Сохранить",
                pal.accentPrimary, pal.onAccentPrimary, false, 0);
        saveBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(nameInput);
            String title = nameInput.getText() == null ? "" : nameInput.getText().toString().trim();
            if (TextUtils.isEmpty(title)) {
                title = isChannel ? "Канал" : "Группа";
            }
            draft.customName = title;
            draft.customUsername = userInput.getText() == null ? "" : userInput.getText().toString().trim();
            draft.customBio = bioInput.getText() == null ? "" : bioInput.getText().toString().trim();
            try {
                String rawMembers = membersInput.getText() == null ? "" : membersInput.getText().toString().trim();
                if (!rawMembers.isEmpty()) {
                    draft.memberCount = Math.max(0, Integer.parseInt(rawMembers));
                }
            } catch (NumberFormatException ignored) {}
            draft.profileCustomized = true;
            draft.updatedAt = System.currentTimeMillis();
            ColgramFakeChatStore.updateThread(act, draft);
            sheet.dismiss();
            if (savedCallback != null) {
                savedCallback.onSaved(draft, false);
            }
        });

        LinearLayout ctaRow = ColgramUiKit.buildAdaptiveActionButtons(act, cancelBtn, saveBtn, 1f, 1.3f);
        root.addView(ctaRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        try {
            fragment.showDialog(sheet);
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    /**
     * Reusable native Colgram BottomSheet for creating or editing a fake contact profile
     * (name, @username, bio, phone, birthday, channel, local avatar, Verified, Premium,
     * Custom Emoji Status, Bot/Scam/Fake badge, and all 10 Telegram status modes).
     */
    public static void showContactEditorSheet(
            final BaseFragment fragment,
            final int account,
            final ColgramFakeChatStore.FakeThread existing,
            final AvatarPickerLauncher avatarLauncher,
            final ContactEditorSavedCallback savedCallback) {
        if (fragment == null) return;
        if (existing != null && existing.isChatDialog()) {
            showGroupOrChannelEditorSheet(fragment, account, existing, avatarLauncher, savedCallback);
            return;
        }
        final Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing()) return;

        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final boolean isEdit = existing != null && existing.id > 0L;

        final ColgramFakeChatStore.FakeThread draft = isEdit
                ? existing.copy()
                : new ColgramFakeChatStore.FakeThread();
        if (!isEdit) {
            draft.account = account;
            draft.statusMode = ColgramFakeChatStore.STATUS_ONLINE;
            draft.profileCustomized = true;
        }

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal,
                isEdit ? R.drawable.msg_edit : R.drawable.msg_contact_add,
                pal.accentPrimary,
                isEdit ? "Профиль и статус собеседника" : "Новый собеседник",
                draft.isRealUser()
                        ? "Переопределите профиль, бейджи, эмодзи-статус и статус локально"
                        : "Полный локальный профиль Telegram 1:1",
                null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        // Avatar preview + pick/clear controls
        LinearLayout avatarCard = ColgramUiKit.makeCard(act, pal, false);
        avatarCard.setOrientation(LinearLayout.HORIZONTAL);
        avatarCard.setGravity(Gravity.CENTER_VERTICAL);

        final BackupImageView avatarPreview = new BackupImageView(act);
        avatarPreview.setRoundRadius(AndroidUtilities.dp(26));
        final AvatarDrawable avatarDrawable = new AvatarDrawable(rp);
        avatarCard.addView(avatarPreview, LayoutHelper.createLinear(52, 52, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

        final Runnable refreshAvatarPreview = () -> {
            String title = TextUtils.isEmpty(draft.customName) ? "Собеседник" : draft.customName;
            avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, draft.id), title, null);
            if (!TextUtils.isEmpty(draft.customAvatarPath) && new File(draft.customAvatarPath).isFile()) {
                avatarPreview.setImage(ImageLocation.getForPath(draft.customAvatarPath), "52_52", avatarDrawable, draft);
            } else if (draft.isRealUser()) {
                TLRPC.User u = MessagesController.getInstance(account).getUser(draft.realUserId);
                if (u != null) {
                    avatarDrawable.setInfo(account, u);
                    avatarPreview.setForUserOrChat(u, avatarDrawable);
                } else {
                    avatarPreview.setImageDrawable(avatarDrawable);
                }
            } else {
                avatarPreview.setImageDrawable(avatarDrawable);
            }
        };
        refreshAvatarPreview.run();

        LinearLayout avatarBtns = new LinearLayout(act);
        avatarBtns.setOrientation(LinearLayout.VERTICAL);
        TextView pickAvBtn = new TextView(act);
        pickAvBtn.setText("Выбрать фото аватара");
        pickAvBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
        pickAvBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        pickAvBtn.setTypeface(AndroidUtilities.bold());
        pickAvBtn.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 8, 8));
        pickAvBtn.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(6), AndroidUtilities.dp(8), AndroidUtilities.dp(6));
        pickAvBtn.setOnClickListener(v -> {
            if (avatarLauncher != null) {
                avatarLauncher.launch(draft.id, localPath -> {
                    draft.customAvatarPath = localPath == null ? "" : localPath;
                    refreshAvatarPreview.run();
                });
            }
        });
        avatarBtns.addView(pickAvBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView clearAvBtn = new TextView(act);
        clearAvBtn.setText("Сбросить локальное фото");
        clearAvBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, rp));
        clearAvBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        clearAvBtn.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 8, 8));
        clearAvBtn.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4));
        clearAvBtn.setOnClickListener(v -> {
            draft.customAvatarPath = "";
            refreshAvatarPreview.run();
        });
        avatarBtns.addView(clearAvBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        avatarCard.addView(avatarBtns, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        body.addView(avatarCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Core profile fields: Name, @username, Bio, Phone, Birthday, Channel
        final EditTextBoldCursor nameInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal,
                draft.isRealUser() ? "Имя (пусто = как в Telegram)" : "Имя собеседника",
                draft.customName,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, nameInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor userInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal,
                "@username (необязательно)",
                draft.customUsername,
                InputType.TYPE_CLASS_TEXT,
                true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, userInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor bioInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal,
                "О себе / Био (отображается в профиле)",
                draft.customBio,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                false);
        bioInput.setMaxLines(4);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, bioInput, true),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor phoneInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal,
                "Телефон (пусто = Скрыт)",
                draft.customPhone,
                InputType.TYPE_CLASS_PHONE,
                true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, phoneInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor birthdayInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal,
                "День рождения (например: 14 марта 1999)",
                draft.customBirthday,
                InputType.TYPE_CLASS_TEXT,
                true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, birthdayInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final EditTextBoldCursor channelInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal,
                "Личный канал (например: @durov)",
                draft.customChannel,
                InputType.TYPE_CLASS_TEXT,
                true);
        body.addView(ColgramUiKit.makeInputContainer(act, pal, channelInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Verified, Premium, Custom Emoji Status & Bot/Scam/Fake badge card
        LinearLayout togglesCard = ColgramUiKit.makeCard(act, pal, false);
        togglesCard.setPadding(0, AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4));

        final TextCheckCell verifiedCell = new TextCheckCell(act, rp);
        verifiedCell.setBackground(Theme.getSelectorDrawable(false));
        verifiedCell.setTextAndCheck("Галочка верификации (Verified)", draft.verified, true);
        verifiedCell.setOnClickListener(v -> {
            draft.verified = !draft.verified;
            verifiedCell.setChecked(draft.verified);
        });
        togglesCard.addView(verifiedCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final TextCheckCell premiumCell = new TextCheckCell(act, rp);
        premiumCell.setBackground(Theme.getSelectorDrawable(false));
        premiumCell.setTextAndCheck("Звезда Telegram Premium", draft.premium, true);
        premiumCell.setOnClickListener(v -> {
            draft.premium = !draft.premium;
            premiumCell.setChecked(draft.premium);
        });
        togglesCard.addView(premiumCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final TextSettingsCell emojiStatusCell = new TextSettingsCell(act, rp);
        emojiStatusCell.setBackground(Theme.getSelectorDrawable(false));
        final Runnable refreshEmojiStatusCell = () -> emojiStatusCell.setTextAndValue(
                "Эмодзи-статус (Premium)",
                draft.emojiStatusDocId != 0L ? "Выбран" : "Нет",
                true);
        refreshEmojiStatusCell.run();
        emojiStatusCell.setOnClickListener(v -> showEmojiStatusPickerSheet(fragment, account, docId -> {
            draft.emojiStatusDocId = docId;
            if (docId != 0L) {
                draft.premium = true;
                premiumCell.setChecked(true);
            }
            refreshEmojiStatusCell.run();
        }));
        togglesCard.addView(emojiStatusCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final String[] badgeTypes = new String[]{
                ColgramFakeChatStore.BADGE_NONE,
                ColgramFakeChatStore.BADGE_BOT,
                ColgramFakeChatStore.BADGE_SCAM,
                ColgramFakeChatStore.BADGE_FAKE
        };
        final String[] badgeLabels = new String[]{
                "Без метки",
                "Бот",
                "SCAM",
                "FAKE"
        };
        final TextSettingsCell badgeCell = new TextSettingsCell(act, rp);
        badgeCell.setBackground(Theme.getSelectorDrawable(false));
        final Runnable refreshBadgeCell = () -> badgeCell.setTextAndValue(
                "Спец. метка (Бот / SCAM / FAKE)",
                formatBadgeTypeLabel(draft.badgeType),
                false);
        refreshBadgeCell.run();
        badgeCell.setOnClickListener(v -> {
            int curIdx = 0;
            for (int i = 0; i < badgeTypes.length; i++) {
                if (badgeTypes[i].equals(draft.badgeType)) {
                    curIdx = i;
                    break;
                }
            }
            ColgramUiKit.showChoiceSheet(act, rp, R.drawable.msg_info,
                    "Спец. метка профиля", null, badgeLabels, curIdx, idx -> {
                        if (idx < 0 || idx >= badgeTypes.length) return;
                        draft.badgeType = badgeTypes[idx];
                        refreshBadgeCell.run();
                    });
        });
        togglesCard.addView(badgeCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        body.addView(togglesCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Status mode picker (all 10 native Telegram statuses) + custom status text
        final String[] statusModes = getAllStatusModes();
        final String[] statusLabels = getAllStatusLabels();

        LinearLayout statusCard = ColgramUiKit.makeCard(act, pal, false);
        statusCard.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(10));
        final TextView statusSummary = new TextView(act);
        statusSummary.setTextColor(pal.textPrimary);
        statusSummary.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        statusSummary.setTypeface(AndroidUtilities.bold());
        statusSummary.setText("Статус: " + formatStatusModeLabel(draft.statusMode));
        statusCard.addView(statusSummary, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView statusHint = new TextView(act);
        statusHint.setText("Нажмите, чтобы выбрать статус в шапке чата и профиле");
        statusHint.setTextColor(pal.textSecondary);
        statusHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        statusCard.addView(statusHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        final EditTextBoldCursor customStatusInput = ColgramUiKit.makeStyledEditText(
                act, rp, pal,
                "Например: был(а) сегодня в 14:20",
                draft.statusCustomText,
                InputType.TYPE_CLASS_TEXT,
                true);
        final LinearLayout customStatusBox = ColgramUiKit.makeInputContainer(act, pal, customStatusInput, false);
        customStatusBox.setVisibility(ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(draft.statusMode)
                ? View.VISIBLE : View.GONE);

        statusCard.setOnClickListener(v -> {
            int curIdx = 0;
            for (int i = 0; i < statusModes.length; i++) {
                if (statusModes[i].equals(draft.statusMode)) {
                    curIdx = i;
                    break;
                }
            }
            ColgramUiKit.showChoiceSheet(act, rp, R.drawable.msg_online,
                    "Статус собеседника", null, statusLabels, curIdx, idx -> {
                        if (idx < 0 || idx >= statusModes.length) return;
                        draft.statusMode = statusModes[idx];
                        statusSummary.setText("Статус: " + statusLabels[idx]);
                        customStatusBox.setVisibility(ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(draft.statusMode)
                                ? View.VISIBLE : View.GONE);
                    });
        });

        body.addView(statusCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        body.addView(customStatusBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f, 0, 0, 0, 10));

        final BottomSheet sheet = new BottomSheet(act, true, rp);
        sheet.setApplyBottomPadding(false);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);
        sheet.setCustomView(root);

        TextView cancelBtn = ColgramUiKit.makeCtaButton(
                act, LocaleController.getString(R.string.Cancel),
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        cancelBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(nameInput);
            sheet.dismiss();
        });

        TextView saveBtn = ColgramUiKit.makeCtaButton(
                act, isEdit ? "Сохранить" : "Создать чат",
                pal.accentPrimary, pal.onAccentPrimary, false, 0);
        saveBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(nameInput);
            String name = nameInput.getText() == null ? "" : nameInput.getText().toString().trim();
            String uname = userInput.getText() == null ? "" : userInput.getText().toString().trim();
            String bio = bioInput.getText() == null ? "" : bioInput.getText().toString().trim();
            String phone = phoneInput.getText() == null ? "" : phoneInput.getText().toString().trim();
            String birthday = birthdayInput.getText() == null ? "" : birthdayInput.getText().toString().trim();
            String channel = channelInput.getText() == null ? "" : channelInput.getText().toString().trim();
            String customStatus = customStatusInput.getText() == null ? "" : customStatusInput.getText().toString().trim();
            if (!draft.isRealUser() && TextUtils.isEmpty(name)) {
                name = "Собеседник";
            }
            draft.customName = name;
            draft.customUsername = uname;
            draft.customBio = bio;
            draft.customPhone = phone;
            draft.customBirthday = birthday;
            draft.customChannel = channel;
            draft.statusCustomText = customStatus;
            draft.profileCustomized = true;

            ColgramFakeChatStore.FakeThread result;
            if (isEdit) {
                draft.updatedAt = System.currentTimeMillis();
                ColgramFakeChatStore.updateThread(act, draft);
                result = draft;
            } else {
                result = ColgramFakeChatStore.createCustomThread(
                        act, account, draft.customName, draft.customUsername, draft.customAvatarPath,
                        draft.verified, draft.premium, draft.emojiStatusDocId,
                        draft.statusMode, draft.statusCustomText,
                        draft.customBio, draft.customPhone, draft.customBirthday, draft.customChannel, draft.badgeType);
                // Relocate staged avatar from t_0 into t_<newId> off UI thread for strict per-thread cleanup
                if (result != null && !TextUtils.isEmpty(draft.customAvatarPath)) {
                    final Context appCtx = act.getApplicationContext();
                    final ColgramFakeChatStore.FakeThread createdRef = result;
                    final String stagedPath = draft.customAvatarPath;
                    Utilities.globalQueue.postRunnable(() -> {
                        try {
                            File staged = new File(stagedPath);
                            if (staged.isFile()) {
                                String relocated = ColgramFakeChatStore.copyFileToThreadMedia(appCtx, createdRef.id, staged, "avatar");
                                if (!TextUtils.isEmpty(relocated)) {
                                    createdRef.customAvatarPath = relocated;
                                    ColgramFakeChatStore.updateThread(appCtx, createdRef);
                                    if (ColgramFakeChatStore.isPathInsideMediaRoot(appCtx, staged.getAbsolutePath())
                                            && !relocated.equals(staged.getAbsolutePath())) {
                                        try { staged.delete(); } catch (Throwable ignored) {}
                                    }
                                    if (savedCallback != null) {
                                        AndroidUtilities.runOnUIThread(() -> {
                                            if (!fragment.isFinishing() && fragment.getParentActivity() != null) {
                                                savedCallback.onSaved(createdRef, false);
                                            }
                                        });
                                    }
                                }
                            }
                        } catch (Throwable err) {
                            FileLog.e(err);
                        }
                    });
                }
            }
            sheet.dismiss();
            if (result == null) {
                ColgramUiKit.showNotice(fragment, R.drawable.msg_info, "Не удалось создать фейк-чат", true);
                return;
            }
            if (savedCallback != null) {
                savedCallback.onSaved(result, !isEdit);
            }
        });

        LinearLayout ctaRow = ColgramUiKit.buildAdaptiveActionButtons(act, cancelBtn, saveBtn, 1f, 1.3f);
        root.addView(ctaRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        try {
            fragment.showDialog(sheet);
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    public static String[] getAllStatusModes() {
        return new String[]{
                ColgramFakeChatStore.STATUS_ONLINE,
                ColgramFakeChatStore.STATUS_TYPING,
                ColgramFakeChatStore.STATUS_RECORDING_VOICE,
                ColgramFakeChatStore.STATUS_RECORDING_VIDEO,
                ColgramFakeChatStore.STATUS_UPLOADING_PHOTO,
                ColgramFakeChatStore.STATUS_CHOOSING_STICKER,
                ColgramFakeChatStore.STATUS_RECENTLY,
                ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM,
                ColgramFakeChatStore.STATUS_OFFLINE_HIDDEN,
                ColgramFakeChatStore.STATUS_REAL_SYNC
        };
    }

    public static String[] getAllStatusLabels() {
        return new String[]{
                "В сети",
                "Печатает...",
                "Записывает голосовое...",
                "Записывает видео...",
                "Отправляет фото...",
                "Выбирает стикер...",
                "Был(а) недавно",
                "Своё время / текст статуса",
                "Был(а) давно",
                "Реальный статус Telegram"
        };
    }

    public static String formatStatusModeLabel(String mode) {
        if (ColgramFakeChatStore.STATUS_ONLINE.equals(mode)) return "В сети";
        if (ColgramFakeChatStore.STATUS_TYPING.equals(mode)) return "Печатает...";
        if (ColgramFakeChatStore.STATUS_RECORDING_VOICE.equals(mode)) return "Записывает голосовое...";
        if (ColgramFakeChatStore.STATUS_RECORDING_VIDEO.equals(mode)) return "Записывает видео...";
        if (ColgramFakeChatStore.STATUS_UPLOADING_PHOTO.equals(mode)) return "Отправляет фото...";
        if (ColgramFakeChatStore.STATUS_CHOOSING_STICKER.equals(mode)) return "Выбирает стикер...";
        if (ColgramFakeChatStore.STATUS_RECENTLY.equals(mode)) return "Был(а) недавно";
        if (ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(mode)) return "Своё время";
        if (ColgramFakeChatStore.STATUS_OFFLINE_HIDDEN.equals(mode)) return "Был(а) давно";
        if (ColgramFakeChatStore.STATUS_REAL_SYNC.equals(mode)) return "Реальный статус Telegram";
        return "В сети";
    }

    public static String formatBadgeTypeLabel(String badgeType) {
        if (ColgramFakeChatStore.BADGE_BOT.equals(badgeType)) return "Бот";
        if (ColgramFakeChatStore.BADGE_SCAM.equals(badgeType)) return "SCAM";
        if (ColgramFakeChatStore.BADGE_FAKE.equals(badgeType)) return "FAKE";
        return "Без метки";
    }

    private String resolveThreadTitle(ColgramFakeChatStore.FakeThread t) {
        if (t == null) return "Собеседник";
        if (!TextUtils.isEmpty(t.customName) && !"Собеседник".equals(t.customName.trim())) {
            return t.customName.trim();
        }
        if (t.isChatDialog() && t.resolveRealChatId() > 0L) {
            TLRPC.Chat c = MessagesController.getInstance(currentAccount).getChat(t.resolveRealChatId());
            if (c != null && !TextUtils.isEmpty(c.title)) return c.title;
        }
        if (t.isRealUser()) {
            TLRPC.User u = MessagesController.getInstance(currentAccount).getUser(t.realUserId);
            if (u != null) {
                String n = UserObject.getUserName(u);
                if (!TextUtils.isEmpty(n)) return n;
            }
        }
        if (!TextUtils.isEmpty(t.customName)) return t.customName.trim();
        return t.displayName();
    }

    // -------------------------------------------------------------------------
    // DialogCell-proportioned FakeThreadCell
    // -------------------------------------------------------------------------

    private final class FakeThreadCell extends FrameLayout {
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable;
        private final SimpleTextView titleView;
        private final AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable emojiStatusDrawable;
        private final ImageView pinIcon;
        private final ImageView muteIcon;
        private final TextView timeView;
        private final TextView previewView;
        private final TextView countBadgeView;
        private final ImageView moreBtn;
        private final Paint dividerPaint;
        private boolean needDivider;
        private boolean hasAttachedEmojiStatus;
        private ColgramFakeChatStore.FakeThread boundThread;

        FakeThreadCell(Context context) {
            super(context);
            setWillNotDraw(false);
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
            setForeground(Theme.getSelectorDrawable(false));

            dividerPaint = new Paint();
            dividerPaint.setColor(Theme.getColor(Theme.key_divider, resourceProvider));

            avatarDrawable = new AvatarDrawable(resourceProvider);
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(24));
            addView(avatarView, LayoutHelper.createFrame(48, 48, Gravity.LEFT | Gravity.CENTER_VERTICAL, 14, 0, 0, 0));

            LinearLayout rightCol = new LinearLayout(context);
            rightCol.setOrientation(LinearLayout.VERTICAL);

            LinearLayout topRow = new LinearLayout(context);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            titleView = new SimpleTextView(context);
            titleView.setTextSize(16);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider));
            titleView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            titleView.setRightDrawableOutside(true);
            titleView.setDrawablePadding(AndroidUtilities.dp(4));
            topRow.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            emojiStatusDrawable = new AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable(titleView, AndroidUtilities.dp(18));

            muteIcon = new ImageView(context);
            muteIcon.setImageResource(R.drawable.msg_mute);
            muteIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            muteIcon.setVisibility(View.GONE);
            topRow.addView(muteIcon, LayoutHelper.createLinear(15, 15, Gravity.CENTER_VERTICAL, 4, 0, 4, 0));

            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            timeView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider));
            timeView.setSingleLine(true);
            topRow.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 4, 0, 0, 0));

            rightCol.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout bottomRow = new LinearLayout(context);
            bottomRow.setOrientation(LinearLayout.HORIZONTAL);
            bottomRow.setGravity(Gravity.CENTER_VERTICAL);

            previewView = new TextView(context);
            previewView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            previewView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider));
            previewView.setSingleLine(true);
            previewView.setEllipsize(TextUtils.TruncateAt.END);
            bottomRow.addView(previewView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            pinIcon = new ImageView(context);
            pinIcon.setImageResource(R.drawable.msg_pin);
            pinIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            pinIcon.setVisibility(View.GONE);
            bottomRow.addView(pinIcon, LayoutHelper.createLinear(15, 15, Gravity.CENTER_VERTICAL, 6, 0, 2, 0));

            countBadgeView = new TextView(context);
            countBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            countBadgeView.setTypeface(AndroidUtilities.bold());
            countBadgeView.setGravity(Gravity.CENTER);
            countBadgeView.setMinWidth(AndroidUtilities.dp(20));
            countBadgeView.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(1.5f), AndroidUtilities.dp(6), AndroidUtilities.dp(1.5f));
            countBadgeView.setVisibility(View.GONE);
            bottomRow.addView(countBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

            rightCol.addView(bottomRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            addView(rightCol, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 74, 0, 44, 0));

            moreBtn = new ImageView(context);
            moreBtn.setImageResource(R.drawable.ic_ab_other);
            moreBtn.setScaleType(ImageView.ScaleType.CENTER);
            moreBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
            moreBtn.setOnClickListener(v -> {
                if (boundThread != null) {
                    showThreadContextMenu(v, boundThread);
                }
            });
            addView(moreBtn, LayoutHelper.createFrame(38, 38, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 4, 0));
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (hasAttachedEmojiStatus) {
                emojiStatusDrawable.attach();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            emojiStatusDrawable.detach();
        }

        void bind(ColgramFakeChatStore.FakeThread t, boolean divider) {
            boundThread = t;
            needDivider = divider;
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider));
            timeView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider));
            previewView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider));
            dividerPaint.setColor(Theme.getColor(Theme.key_divider, resourceProvider));
            int mutedTint = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider);
            muteIcon.setColorFilter(mutedTint, PorterDuff.Mode.SRC_IN);
            pinIcon.setColorFilter(mutedTint, PorterDuff.Mode.SRC_IN);
            moreBtn.setColorFilter(mutedTint, PorterDuff.Mode.SRC_IN);

            TLRPC.Chat realChat = (t.isChatDialog() && t.resolveRealChatId() > 0L)
                    ? MessagesController.getInstance(currentAccount).getChat(t.resolveRealChatId())
                    : null;
            TLRPC.User realUser = (!t.isChatDialog() && t.isRealUser())
                    ? MessagesController.getInstance(currentAccount).getUser(t.realUserId)
                    : null;

            String title = resolveThreadTitle(t);
            titleView.setText(Emoji.replaceEmoji(
                    title, titleView.getPaint() != null ? titleView.getPaint().getFontMetricsInt() : null, false));

            boolean verified = t.verified || (realUser != null && realUser.verified) || (realChat != null && realChat.verified);
            boolean premium = t.premium || (realUser != null && realUser.premium);
            long emojiDocId = t.emojiStatusDocId != 0L
                    ? t.emojiStatusDocId
                    : (realUser != null
                            ? DialogObject.getEmojiStatusDocumentId(realUser.emoji_status)
                            : (realChat != null ? DialogObject.getEmojiStatusDocumentId(realChat.emoji_status) : 0L));

            if (hasAttachedEmojiStatus) {
                emojiStatusDrawable.detach();
                hasAttachedEmojiStatus = false;
            }
            if (ColgramFakeChatStore.BADGE_SCAM.equals(t.badgeType) || ColgramFakeChatStore.BADGE_FAKE.equals(t.badgeType)) {
                ScamDrawable sd = new ScamDrawable(11, ColgramFakeChatStore.BADGE_FAKE.equals(t.badgeType) ? 1 : 0);
                sd.checkText();
                sd.setColor(Theme.getColor(Theme.key_chats_sentError, resourceProvider));
                titleView.setRightDrawable(sd);
            } else if (verified) {
                Drawable area = ContextCompat.getDrawable(getContext(), R.drawable.verified_area);
                Drawable check = ContextCompat.getDrawable(getContext(), R.drawable.verified_check);
                if (area != null && check != null) {
                    area = area.mutate();
                    check = check.mutate();
                    area.setColorFilter(new PorterDuffColorFilter(
                            Theme.getColor(Theme.key_chats_verifiedBackground, resourceProvider), PorterDuff.Mode.MULTIPLY));
                    check.setColorFilter(new PorterDuffColorFilter(
                            Theme.getColor(Theme.key_chats_verifiedCheck, resourceProvider), PorterDuff.Mode.MULTIPLY));
                    titleView.setRightDrawable(new CombinedDrawable(area, check));
                } else {
                    titleView.setRightDrawable(null);
                }
            } else if (emojiDocId != 0L) {
                emojiStatusDrawable.set(emojiDocId, false);
                hasAttachedEmojiStatus = true;
                if (isAttachedToWindow()) {
                    emojiStatusDrawable.attach();
                }
                titleView.setRightDrawable(emojiStatusDrawable);
            } else if (premium) {
                Drawable star = ContextCompat.getDrawable(getContext(), R.drawable.msg_premium_liststar);
                if (star != null) {
                    star = star.mutate();
                    star.setColorFilter(new PorterDuffColorFilter(
                            Theme.getColor(Theme.key_chats_verifiedBackground, resourceProvider), PorterDuff.Mode.MULTIPLY));
                    titleView.setRightDrawable(star);
                } else {
                    titleView.setRightDrawable(null);
                }
            } else {
                titleView.setRightDrawable(null);
            }

            if (!TextUtils.isEmpty(t.customAvatarPath) && new File(t.customAvatarPath).isFile()) {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, t.id), title, null);
                avatarView.setImage(ImageLocation.getForPath(t.customAvatarPath), "48_48", avatarDrawable, t);
            } else if (realChat != null) {
                avatarDrawable.setInfo(currentAccount, realChat);
                avatarView.setForUserOrChat(realChat, avatarDrawable);
            } else if (realUser != null) {
                avatarDrawable.setInfo(currentAccount, realUser);
                avatarView.setForUserOrChat(realUser, avatarDrawable);
            } else {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, t.id), title, null);
                avatarView.setImageDrawable(avatarDrawable);
            }

            muteIcon.setVisibility(t.muted ? View.VISIBLE : View.GONE);
            pinIcon.setVisibility(t.pinnedInList ? View.VISIBLE : View.GONE);

            if (t.messageCount > 0) {
                countBadgeView.setVisibility(View.VISIBLE);
                countBadgeView.setText(String.valueOf(t.messageCount));
                countBadgeView.setTextColor(Theme.getColor(Theme.key_chats_unreadCounterText, resourceProvider));
                countBadgeView.setBackground(Theme.createRoundRectDrawable(
                        AndroidUtilities.dp(11),
                        Theme.getColor(Theme.key_chats_unreadCounterMuted, resourceProvider)));
            } else {
                countBadgeView.setVisibility(View.GONE);
            }

            int ts = t.lastMessageDateSec > 0 ? t.lastMessageDateSec : (int) (t.updatedAt / 1000L);
            timeView.setText(ts > 0 ? LocaleController.stringForMessageListDate(ts) : "");

            if (TextUtils.isEmpty(t.lastMessagePreview)) {
                String tag = t.isChannel() ? "Канал" : (t.isGroup() ? "Группа" : formatStatusModeLabel(t.statusMode));
                String emptyPreview = "Нет сообщений · " + tag;
                previewView.setText(Emoji.replaceEmoji(
                        emptyPreview,
                        previewView.getPaint() != null ? previewView.getPaint().getFontMetricsInt() : null,
                        false));
            } else {
                String prefix = t.isChannel() ? "Канал · " : (t.isGroup() ? "Группа · " : (t.lastMessageOut ? "Вы: " : ""));
                String fullPreview = prefix + t.lastMessagePreview;
                previewView.setText(Emoji.replaceEmoji(
                        fullPreview,
                        previewView.getPaint() != null ? previewView.getPaint().getFontMetricsInt() : null,
                        false));
            }
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(
                    MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(72), MeasureSpec.EXACTLY));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (needDivider) {
                canvas.drawLine(AndroidUtilities.dp(74), getMeasuredHeight() - 1,
                        getMeasuredWidth(), getMeasuredHeight() - 1, dividerPaint);
            }
        }
    }

    private final class EmptyCardCell extends FrameLayout {
        private final TextView titleView;
        private final TextView subView;

        EmptyCardCell(Context context) {
            super(context);
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
            LinearLayout col = new LinearLayout(context);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            col.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(24), AndroidUtilities.dp(24), AndroidUtilities.dp(24));

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setGravity(Gravity.CENTER);
            col.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subView = new TextView(context);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            subView.setGravity(Gravity.CENTER);
            subView.setLineSpacing(AndroidUtilities.dp(2), 1f);
            col.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

            addView(col, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        void bind(String title, String sub) {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
            titleView.setText(title == null ? "" : title);
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider));
            subView.setText(sub == null ? "" : sub);
            subView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider));
        }
    }

    private final class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ListAdapter(Context context) {
            this.mContext = context;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int type = holder.getItemViewType();
            return type == TYPE_ACTION || type == TYPE_THREAD || type == TYPE_CHECK;
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case TYPE_HEADER:
                    view = new HeaderCell(mContext, resourceProvider);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                    break;
                case TYPE_CHECK:
                    view = new TextCheckCell(mContext, resourceProvider);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                    break;
                case TYPE_ACTION:
                    view = new TextCell(mContext, resourceProvider);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                    break;
                case TYPE_THREAD:
                    view = new FakeThreadCell(mContext);
                    break;
                case TYPE_EMPTY:
                    view = new EmptyCardCell(mContext);
                    break;
                case TYPE_INFO:
                    view = new TextInfoPrivacyCell(mContext, resourceProvider);
                    break;
                case TYPE_SHADOW:
                default:
                    view = new ShadowSectionCell(mContext, resourceProvider);
                    break;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            RowItem row = rows.get(position);
            boolean divider = position + 1 < rows.size() && rows.get(position + 1).type == row.type;
            switch (row.type) {
                case TYPE_HEADER: {
                    HeaderCell hc = (HeaderCell) holder.itemView;
                    hc.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                    hc.setText(row.title);
                    hc.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, resourceProvider));
                    break;
                }
                case TYPE_CHECK: {
                    TextCheckCell tc = (TextCheckCell) holder.itemView;
                    tc.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                    tc.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY,
                            row.id == CHK_STEALTH_MODE ? "guide_fakechat_stealth" : null);
                    if (!TextUtils.isEmpty(row.value)) {
                        tc.setTextAndValueAndCheck(row.title, row.value, row.checked, true, divider);
                    } else {
                        tc.setTextAndCheck(row.title, row.checked, divider);
                    }
                    break;
                }
                case TYPE_ACTION: {
                    TextCell tc = (TextCell) holder.itemView;
                    tc.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                    tc.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY,
                            row.id == ACT_PICK_TELEGRAM_USER ? "guide_fakechat_create" : null);
                    tc.setColors(Theme.key_windowBackgroundWhiteGrayIcon, Theme.key_windowBackgroundWhiteBlackText);
                    tc.setTextAndValueAndIcon(row.title, row.value == null ? "" : row.value, row.iconRes, divider);
                    break;
                }
                case TYPE_THREAD: {
                    if (row.thread != null) {
                        FakeThreadCell ftc = (FakeThreadCell) holder.itemView;
                        ftc.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY,
                                (position > 0 && rows.get(position - 1).type != TYPE_THREAD) ? "guide_fakechat_list" : null);
                        ftc.bind(row.thread, divider);
                    }
                    break;
                }
                case TYPE_EMPTY: {
                    ((EmptyCardCell) holder.itemView).bind(row.title, row.value);
                    break;
                }
                case TYPE_INFO: {
                    ((TextInfoPrivacyCell) holder.itemView).setText(row.title);
                    break;
                }
                case TYPE_SHADOW:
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
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, null, Theme.key_actionBarDefault));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR,
                null, null, null, null, Theme.key_actionBarDefaultIcon));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR,
                null, null, null, null, Theme.key_actionBarDefaultTitle));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR,
                null, null, null, null, Theme.key_actionBarDefaultSelector));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{HeaderCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlueHeader));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteValueText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCell.class}, new String[]{"imageView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayIcon));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText2));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_BACKGROUNDFILTER,
                new Class[]{TextInfoPrivacyCell.class}, null, null, null, Theme.key_windowBackgroundGrayShadow));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextInfoPrivacyCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText4));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR,
                new Class[]{View.class}, Theme.dividerPaint, null, null, Theme.key_divider));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{FakeThreadCell.class, EmptyCardCell.class},
                null, null, () -> {
            if (listAdapter != null) {
                listAdapter.notifyDataSetChanged();
            }
            ColgramMenuChrome.styleActionBar(actionBar);
        }, Theme.key_windowBackgroundWhite));
        return list;
    }
}

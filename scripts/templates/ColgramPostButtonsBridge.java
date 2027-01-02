package org.telegram.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.webkit.MimeTypeMap;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.colgram.core.ColgramAccountManager;
import org.colgram.core.ColgramBotApiClient;
import org.colgram.core.ColgramBotApiPayload;
import org.colgram.core.ColgramBotChatIdPolicy;
import org.colgram.core.ColgramBotSync;
import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramPostButtonsModel;
import org.colgram.core.ColgramPostButtonsStore;
import org.colgram.core.ColgramThemePolicy;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.VideoEditedInfo;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.QuoteSpan;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bridge between ColgramPostButtonsModel/Store/BotApiClient and Telegram's native
 * TL_keyboard / TL_replyInlineMarkup, MediaDataController entities, Mode A MTProto,
 * Mode B direct Bot API (Channels/Groups), and Bot-DM -> 1-Tap Forward (drop_author=true)
 * across PMs, Saved Messages, and Groups on regular user accounts.
 *
 * Strictly zero Koliti imports so --koliti and --no-koliti builds share this identically.
 */
public final class ColgramPostButtonsBridge {

    private static final String TAG = "ColgramPostButtonsBridge";
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService NET_EXEC = createBoundedNetExecutor();

    private static ExecutorService createBoundedNetExecutor() {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                4,
                4,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, "colgram-post-buttons-net-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static void executeNetTask(Runnable task, Runnable onRejected) {
        try {
            NET_EXEC.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException rex) {
            android.util.Log.w(TAG, "NET_EXEC rejected task: " + rex.getMessage());
            if (onRejected != null) {
                onRejected.run();
            }
        }
    }

    private static final ConcurrentHashMap<String, ColgramPostButtonsModel.DraftState> DRAFTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, TLRPC.ReplyMarkup> PENDING_BOT_MEDIA_MARKUP =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> PENDING_BOT_MEDIA_PATHS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> IN_FLIGHT_MEDIA_PATHS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> PENDING_SENDING =
            new ConcurrentHashMap<>();

    private ColgramPostButtonsBridge() {}

    public enum DeliveryMode {
        BOT_ACCOUNT_NATIVE,
        DIRECT_CHANNEL,
        DIRECT_GROUP,
        BOT_DM_FORWARD
    }

    public static final class DiscoveredBot {
        public final String token;
        public final long botId;
        public final String username;
        public final String firstName;
        public final String sourceLabel;

        public DiscoveredBot(String token, long botId, String username, String firstName, String sourceLabel) {
            this.token = token == null ? "" : token.trim();
            this.botId = botId;
            this.username = ColgramPostButtonsStore.normalizeUsername(username);
            this.firstName = firstName == null ? "" : firstName.trim();
            this.sourceLabel = sourceLabel == null ? "" : sourceLabel.trim();
        }

        public String displayHandle() {
            if (!username.isEmpty()) return "@" + username;
            if (!firstName.isEmpty()) return firstName;
            return botId > 0L ? "Bot #" + botId : "Bot";
        }
    }

    public interface DispatchCallback {
        void onComplete(boolean success, boolean notModified, boolean needBotToken, String message);
    }

    public interface BotVerifyCallback {
        void onComplete(boolean ok, ColgramPostButtonsStore.BotRecord savedRecord,
                        String statusSummary, String errorMessage);
    }

    public static boolean isRuLocale() {
        try {
            LocaleController.LocaleInfo info = LocaleController.getInstance().getCurrentLocaleInfo();
            return info != null && "ru".equalsIgnoreCase(info.shortName);
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static String getAttachTabLabel() {
        return isRuLocale() ? "Кнопки" : "Buttons";
    }

    public static void openComposerBuilder(ChatActivity chat) {
        if (chat == null || chat.isFinishing() || chat.getParentActivity() == null) {
            return;
        }
        chat.colgramOpenPostButtonsSheet(null);
    }

    private static String missingBotTokenNotice(boolean ru) {
        return ru
                ? "Telegram API позволяет прикреплять инлайн-кнопки только через бота — привяжите своего @BotFather бота один раз, и посты будут уходить прямо из вашего обычного аккаунта."
                : "Telegram API only allows inline buttons via a bot — link your @BotFather bot once and posts will publish directly from your regular account.";
    }

    private static String formatCustomEmojiStrippedSuffix(boolean[] strippedFlags, boolean ru) {
        if (strippedFlags == null) return "";
        boolean icons = strippedFlags.length > 0 && strippedFlags[0];
        boolean textEmojis = strippedFlags.length > 1 && strippedFlags[1];
        if (icons && textEmojis) {
            return ru
                    ? " (Premium custom emoji в тексте и на кнопках заменены: бот без Premium)"
                    : " (Premium custom emoji in text and button icons skipped: non-Premium bot)";
        }
        if (icons) {
            return ru
                    ? " (иконки без Premium пропущены)"
                    : " (non-Premium button icons skipped)";
        }
        if (textEmojis) {
            return ru
                    ? " (Premium custom emoji в тексте заменены обычными: бот без Premium)"
                    : " (Premium custom emoji in text fell back to standard emoji: non-Premium bot)";
        }
        return "";
    }

    public static boolean isBotAccount(int currentAccount) {
        try {
            TLRPC.User self = UserConfig.getInstance(currentAccount).getCurrentUser();
            return self != null && self.bot;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static DeliveryMode resolveDeliveryMode(
            int currentAccount, long dialogId, TLRPC.Chat chat, TLRPC.User user) {
        if (isBotAccount(currentAccount)) {
            return DeliveryMode.BOT_ACCOUNT_NATIVE;
        }
        if (chat != null) {
            if (ChatObject.isChannel(chat) && !chat.megagroup) {
                return DeliveryMode.DIRECT_CHANNEL;
            }
            return DeliveryMode.DIRECT_GROUP;
        }
        return DeliveryMode.BOT_DM_FORWARD;
    }

    public static String deliveryModeLabel(
            DeliveryMode mode, int currentAccount, long dialogId, boolean ru) {
        if (mode == null) return "";
        switch (mode) {
            case BOT_ACCOUNT_NATIVE:
                return ru ? "Бот" : "Bot";
            case DIRECT_CHANNEL:
                return ru ? "Канал" : "Channel";
            case DIRECT_GROUP:
                return ru ? "Группа" : "Group";
            case BOT_DM_FORWARD:
                long myId = UserConfig.getInstance(currentAccount).getClientUserId();
                if (dialogId > 0L && dialogId == myId) {
                    return ru ? "Избранное" : "Saved";
                }
                return ru ? "Пересылка" : "Forward";
        }
        return "";
    }

    public static boolean canOpenComposerBuilder(
            int currentAccount,
            long dialogId,
            TLRPC.Chat chat,
            TLRPC.User user,
            TLRPC.EncryptedChat encryptedChat,
            int chatMode) {
        if (dialogId == 0L || encryptedChat != null) return false;
        if (chatMode == ChatActivity.MODE_SCHEDULED
                || chatMode == ChatActivity.MODE_PINNED
                || chatMode == ChatActivity.MODE_SEARCH) {
            return false;
        }
        long myUserId = UserConfig.getInstance(currentAccount).getClientUserId();
        if (chatMode == ChatActivity.MODE_SAVED) {
            return myUserId > 0L && dialogId == myUserId;
        }
        if (isBotAccount(currentAccount)) return true;
        if (chat != null) {
            if (ChatObject.isNotInChat(chat)) return false;
            if (ChatObject.isChannel(chat) && !chat.megagroup) {
                return ChatObject.canPost(chat) || ChatObject.hasAdminRights(chat) || chat.creator;
            }
            return ChatObject.canSendMessages(chat) || ChatObject.hasAdminRights(chat) || chat.creator;
        }
        if (user != null) {
            if (UserObject.isDeleted(user) || UserObject.isReplyUser(user) || user.id == UserObject.VERIFY) {
                return false;
            }
            return true;
        }
        return dialogId > 0L && dialogId == myUserId;
    }

    public static boolean canEditMessageButtons(
            int currentAccount,
            MessageObject message,
            TLRPC.Chat chat,
            TLRPC.EncryptedChat encryptedChat,
            int chatMode) {
        if (message == null || message.messageOwner == null || message.getId() <= 0) return false;
        if (encryptedChat != null) return false;
        if (chatMode == ChatActivity.MODE_SAVED
                || chatMode == ChatActivity.MODE_SCHEDULED
                || chatMode == ChatActivity.MODE_PINNED
                || chatMode == ChatActivity.MODE_SEARCH) {
            return false;
        }
        if (message.messageOwner instanceof TLRPC.TL_messageService) return false;
        if (message.isExpiredStory() || message.isSponsored()) return false;
        if (isBotAccount(currentAccount)) {
            return message.isOut() || message.messageOwner.post || message.canEditMessage(chat);
        }
        if (chat != null) {
            if (ChatObject.isChannel(chat) && !chat.megagroup) {
                return chat.creator
                        || (chat.admin_rights != null && (chat.admin_rights.edit_messages || chat.admin_rights.post_messages))
                        || message.canEditMessage(chat);
            }
            return ChatObject.hasAdminRights(chat) || chat.creator || message.canEditMessage(chat);
        }
        return false;
    }

    // --- Per-dialog draft, staged media & sending state management ---

    private static long resolveClientUserId(int currentAccount) {
        try {
            return UserConfig.getInstance(currentAccount).getClientUserId();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static String draftKey(int currentAccount, long dialogId) {
        return currentAccount + ":" + resolveClientUserId(currentAccount) + ":" + dialogId;
    }

    public static void clearAllForAccount(int account) {
        String prefix = account + ":";
        for (String key : new ArrayList<>(DRAFTS.keySet())) {
            if (key != null && key.startsWith(prefix)) {
                ColgramPostButtonsModel.DraftState prev = DRAFTS.remove(key);
                if (prev != null && prev.hasStagedMedia()) {
                    deleteStagedMediaPathQuietly(prev.stagedMediaPath);
                }
            }
        }
        for (String key : new ArrayList<>(PENDING_BOT_MEDIA_MARKUP.keySet())) {
            if (key != null && key.startsWith(prefix)) {
                PENDING_BOT_MEDIA_MARKUP.remove(key);
            }
        }
        for (String key : new ArrayList<>(PENDING_BOT_MEDIA_PATHS.keySet())) {
            if (key != null && key.startsWith(prefix)) {
                String path = PENDING_BOT_MEDIA_PATHS.remove(key);
                if (path != null) {
                    deleteStagedMediaPathQuietly(path);
                }
            }
        }
        for (String key : new ArrayList<>(PENDING_SENDING.keySet())) {
            if (key != null && key.startsWith(prefix)) {
                PENDING_SENDING.remove(key);
            }
        }
    }

    public static ColgramPostButtonsModel.DraftState getDraft(int currentAccount, long dialogId) {
        ColgramPostButtonsModel.DraftState state = DRAFTS.get(draftKey(currentAccount, dialogId));
        return state != null ? state : new ColgramPostButtonsModel.DraftState(
                ColgramPostButtonsModel.Grid.EMPTY, ColgramPostButtonsModel.PostOptions.DEFAULT);
    }

    public static void setDraft(int currentAccount, long dialogId, ColgramPostButtonsModel.DraftState state) {
        String key = draftKey(currentAccount, dialogId);
        if (state == null || state.grid.isEmpty()) {
            clearDraft(currentAccount, dialogId);
            return;
        }
        ColgramPostButtonsModel.DraftState prev = DRAFTS.put(key, state);
        if (prev != null && prev.hasStagedMedia()
                && !prev.stagedMediaPath.equals(state.stagedMediaPath)) {
            deleteStagedMediaPathQuietly(prev.stagedMediaPath);
        }
    }

    public static void clearDraft(int currentAccount, long dialogId) {
        String key = draftKey(currentAccount, dialogId);
        ColgramPostButtonsModel.DraftState prev = DRAFTS.remove(key);
        PENDING_BOT_MEDIA_MARKUP.remove(key);
        PENDING_SENDING.remove(key);
        if (prev != null && prev.hasStagedMedia()) {
            deleteStagedMediaPathQuietly(prev.stagedMediaPath);
        }
    }

    public static boolean hasPendingButtons(int currentAccount, long dialogId) {
        ColgramPostButtonsModel.DraftState st = DRAFTS.get(draftKey(currentAccount, dialogId));
        return st != null && !st.grid.isEmpty();
    }

    public static boolean hasPendingStagedMedia(int currentAccount, long dialogId) {
        ColgramPostButtonsModel.DraftState st = DRAFTS.get(draftKey(currentAccount, dialogId));
        if (st == null || st.grid.isEmpty() || !st.hasStagedMedia()) return false;
        File f = new File(st.stagedMediaPath);
        return f.isFile() && f.length() > 0L;
    }

    public static void markMediaUploadInFlight(File file) {
        if (file == null) return;
        String abs = file.getAbsolutePath();
        IN_FLIGHT_MEDIA_PATHS.computeIfAbsent(abs, k -> new java.util.concurrent.atomic.AtomicInteger(0))
                .incrementAndGet();
    }

    public static void unmarkMediaUploadInFlight(File file) {
        if (file == null) return;
        String abs = file.getAbsolutePath();
        java.util.concurrent.atomic.AtomicInteger count = IN_FLIGHT_MEDIA_PATHS.get(abs);
        if (count != null && count.decrementAndGet() <= 0) {
            IN_FLIGHT_MEDIA_PATHS.remove(abs, count);
        }
    }

    public static boolean isFileReferencedByAnyDraft(File file) {
        if (file == null) return false;
        String abs = file.getAbsolutePath();
        if (PENDING_BOT_MEDIA_PATHS.containsValue(abs)) {
            return true;
        }
        java.util.concurrent.atomic.AtomicInteger inFlight = IN_FLIGHT_MEDIA_PATHS.get(abs);
        if (inFlight != null && inFlight.get() > 0) {
            return true;
        }
        for (ColgramPostButtonsModel.DraftState st : DRAFTS.values()) {
            if (st != null && st.hasStagedMedia() && abs.equals(st.stagedMediaPath)) {
                return true;
            }
        }
        return false;
    }

    public static void deleteStagedMediaPathQuietly(String path) {
        if (TextUtils.isEmpty(path)) return;
        try {
            File f = new File(path);
            if (!isFileReferencedByAnyDraft(f)
                    && f.getParentFile() != null
                    && "colgram_post_media".equals(f.getParentFile().getName())) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {}
    }

    public static boolean isSending(int currentAccount, long dialogId) {
        return Boolean.TRUE.equals(PENDING_SENDING.get(draftKey(currentAccount, dialogId)));
    }

    public static void setSending(int currentAccount, long dialogId, boolean sending) {
        String key = draftKey(currentAccount, dialogId);
        if (sending) {
            PENDING_SENDING.put(key, Boolean.TRUE);
        } else {
            PENDING_SENDING.remove(key);
        }
    }

    public static String getDraftBadge(int currentAccount, long dialogId) {
        ColgramPostButtonsModel.DraftState st = DRAFTS.get(draftKey(currentAccount, dialogId));
        return (st == null || st.grid.isEmpty()) ? "" : st.grid.badgeText();
    }

    public static TLRPC.ReplyMarkup takeDraftMarkupForBot(int currentAccount, long dialogId) {
        if (!isBotAccount(currentAccount)) return null;
        ColgramPostButtonsModel.DraftState st = DRAFTS.remove(draftKey(currentAccount, dialogId));
        if (st == null || st.grid.isEmpty()) return null;
        if (st.hasStagedMedia()) {
            deleteStagedMediaPathQuietly(st.stagedMediaPath);
        }
        return toReplyMarkup(st.grid);
    }

    public static void armBotPendingMediaMarkup(int currentAccount, long dialogId, ColgramPostButtonsModel.Grid grid) {
        if (!isBotAccount(currentAccount) || grid == null || grid.isEmpty()) return;
        TLRPC.ReplyMarkup markup = toReplyMarkup(grid);
        if (markup != null) {
            PENDING_BOT_MEDIA_MARKUP.put(draftKey(currentAccount, dialogId), markup);
        }
    }

    public static TLRPC.ReplyMarkup consumeBotPendingMediaMarkup(int currentAccount, long dialogId) {
        if (!isBotAccount(currentAccount)) return null;
        String key = draftKey(currentAccount, dialogId);
        final String stagedPath = PENDING_BOT_MEDIA_PATHS.remove(key);
        if (stagedPath != null) {
            MAIN_HANDLER.postDelayed(() -> deleteStagedMediaPathQuietly(stagedPath), 60_000L);
        }
        TLRPC.ReplyMarkup armed = PENDING_BOT_MEDIA_MARKUP.remove(key);
        if (armed != null) return armed;
        ColgramPostButtonsModel.DraftState draft = DRAFTS.remove(key);
        if (draft != null && !draft.grid.isEmpty()) {
            return toReplyMarkup(draft.grid);
        }
        return null;
    }

    // --- Bot Discovery & @BotFather helper ---

    public static List<DiscoveredBot> discoverAvailableColgramBots(Context context, int currentAccount) {
        Map<String, DiscoveredBot> byToken = new LinkedHashMap<>();
        if (context == null) return new ArrayList<>();
        boolean ru = isRuLocale();
        try {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            for (int slot = 0; slot < UserConfig.MAX_ACCOUNT_COUNT; slot++) {
                String tok = ColgramBotSync.getBotToken(context, slot);
                if (!ColgramBotApiPayload.isValidBotToken(tok)) continue;
                long botId = parseBotIdFromToken(tok);
                String username = "";
                String firstName = "";
                try {
                    UserConfig uc = UserConfig.getInstance(slot);
                    TLRPC.User u = uc != null ? uc.getCurrentUser() : null;
                    if (u != null && u.bot) {
                        botId = u.id;
                        username = UserObject.getPublicUsername(u);
                        firstName = u.first_name != null ? u.first_name : "";
                    } else if (botId > 0L && mc != null) {
                        TLRPC.User cached = mc.getUser(botId);
                        if (cached != null) {
                            username = UserObject.getPublicUsername(cached);
                            firstName = cached.first_name != null ? cached.first_name : "";
                        }
                    }
                } catch (Throwable ignored) {}
                mergeDiscoveredBot(byToken, new DiscoveredBot(
                        tok, botId, username, firstName,
                        ru ? "Аккаунт Colgram" : "Colgram Account"));
            }

            List<ColgramAccountManager.VaultEntry> vaulted = ColgramAccountManager.listVaultedAccounts(context);
            if (vaulted != null) {
                for (ColgramAccountManager.VaultEntry entry : vaulted) {
                    if (entry == null || !entry.isBot) continue;
                    ColgramAccountManager.VaultBundle bundle = ColgramAccountManager.readVaultBundle(context, entry.vaultKey);
                    if (bundle == null || !ColgramBotApiPayload.isValidBotToken(bundle.botToken)) continue;
                    long botId = entry.userId > 0L ? entry.userId : parseBotIdFromToken(bundle.botToken);
                    mergeDiscoveredBot(byToken, new DiscoveredBot(
                            bundle.botToken, botId, entry.username, entry.name,
                            ru ? "Хранилище" : "Vault"));
                }
            }

            String helperTok = ColgramConfig.getHelperBotToken();
            if (ColgramBotApiPayload.isValidBotToken(helperTok)) {
                long botId = parseBotIdFromToken(helperTok);
                TLRPC.User cached = (botId > 0L && mc != null) ? mc.getUser(botId) : null;
                mergeDiscoveredBot(byToken, new DiscoveredBot(
                        helperTok,
                        botId,
                        cached != null ? UserObject.getPublicUsername(cached) : "",
                        cached != null && cached.first_name != null ? cached.first_name : "",
                        ru ? "Помощник Colgram" : "Colgram Helper"));
            }

            String prefillTok = ColgramConfig.getBotTokenPrefill();
            if (ColgramBotApiPayload.isValidBotToken(prefillTok)) {
                long botId = parseBotIdFromToken(prefillTok);
                TLRPC.User cached = (botId > 0L && mc != null) ? mc.getUser(botId) : null;
                mergeDiscoveredBot(byToken, new DiscoveredBot(
                        prefillTok,
                        botId,
                        cached != null ? UserObject.getPublicUsername(cached) : "",
                        cached != null && cached.first_name != null ? cached.first_name : "",
                        "Colgram"));
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return new ArrayList<>(byToken.values());
    }

    private static void mergeDiscoveredBot(Map<String, DiscoveredBot> map, DiscoveredBot candidate) {
        if (candidate == null || !ColgramBotApiPayload.isValidBotToken(candidate.token)) return;
        DiscoveredBot prev = map.get(candidate.token);
        if (prev == null || (prev.username.isEmpty() && !candidate.username.isEmpty())) {
            map.put(candidate.token, candidate);
        }
    }

    private static long parseBotIdFromToken(String token) {
        if (token == null) return 0L;
        int colon = token.indexOf(':');
        if (colon <= 0) return 0L;
        try {
            return Long.parseLong(token.substring(0, colon).trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    public static void openBotFather(BaseFragment fragment, int currentAccount) {
        if (fragment == null) return;
        try {
            MessagesController.getInstance(currentAccount).openByUserName("BotFather", fragment, 1);
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    // --- Live Colored Draft Buttons Bar Renderer ---

    public static void bindDraftPreviewBar(final ChatActivity chat, final FrameLayout barContainer) {
        if (chat == null || barContainer == null) return;
        final int currentAccount = chat.getCurrentAccount();
        final long dialogId = chat.getDialogId();
        final boolean ru = isRuLocale();
        final ColgramPostButtonsModel.DraftState draft = getDraft(currentAccount, dialogId);
        if (draft.grid.isEmpty()) {
            barContainer.removeAllViews();
            return;
        }
        final Context ctx = barContainer.getContext();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        final DeliveryMode mode = resolveDeliveryMode(
                currentAccount, dialogId, chat.getCurrentChat(), chat.getCurrentUser());
        final boolean sending = isSending(currentAccount, dialogId);
        final boolean forwardCompatWarn = (mode == DeliveryMode.BOT_DM_FORWARD)
                && draft.grid.hasForwardIncompatibleButtons();

        barContainer.removeAllViews();

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4));

        // Mode or sending pill
        if (sending) {
            LinearLayout spinWrap = new LinearLayout(ctx);
            spinWrap.setOrientation(LinearLayout.HORIZONTAL);
            spinWrap.setGravity(Gravity.CENTER_VERTICAL);
            spinWrap.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
            spinWrap.setBackground(ColgramUiKit.makeRoundedBg(
                    ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2A : 0x16),
                    ColgramUiKit.PILL_RADIUS_DP,
                    ColgramUiKit.withAlpha(pal.accentPrimary, 0x4A), 1f));
            ProgressBar pb = new ProgressBar(ctx, null, android.R.attr.progressBarStyleSmall);
            pb.setIndeterminate(true);
            spinWrap.addView(pb, LayoutHelper.createLinear(14, 14, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));
            TextView lbl = new TextView(ctx);
            lbl.setText(ru ? "Отправка…" : "Sending…");
            lbl.setTextColor(pal.accentPrimary);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            lbl.setTypeface(AndroidUtilities.bold());
            spinWrap.addView(lbl, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            row.addView(spinWrap, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        } else {
            int modeColor = forwardCompatWarn ? pal.semanticAmber : pal.accentPrimary;
            String modeTxt = deliveryModeLabel(mode, currentAccount, dialogId, ru)
                    + (forwardCompatWarn ? " (!)" : "");
            TextView modeBadge = ColgramUiKit.makePillChip(
                    ctx, modeTxt,
                    ColgramUiKit.withAlpha(modeColor, pal.dark ? 0x2A : 0x16),
                    modeColor,
                    0);
            modeBadge.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
            modeBadge.setOnClickListener(v -> chat.colgramOpenPostButtonsSheet(null));
            row.addView(modeBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        }

        // Staged media chip (if sheet staged media in draft)
        if (hasPendingStagedMedia(currentAccount, dialogId)) {
            ColgramBotApiPayload.MediaKind mk = ColgramBotApiPayload.detectMediaKind(
                    draft.stagedMediaName, draft.stagedMediaMime);
            String mediaLabel = shortMediaTag(mk, ru);
            TextView mediaChip = ColgramUiKit.makePillChip(
                    ctx, mediaLabel,
                    ColgramUiKit.withAlpha(pal.semanticEmerald, pal.dark ? 0x26 : 0x15),
                    pal.semanticEmerald,
                    0);
            mediaChip.setPadding(AndroidUtilities.dp(7), AndroidUtilities.dp(3), AndroidUtilities.dp(7), AndroidUtilities.dp(3));
            mediaChip.setOnClickListener(v -> chat.colgramOpenPostButtonsSheet(null));
            row.addView(mediaChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        }

        // Scrollable colored button pills preview
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout pillsRow = new LinearLayout(ctx);
        pillsRow.setOrientation(LinearLayout.HORIZONTAL);
        pillsRow.setGravity(Gravity.CENTER_VERTICAL);
        int shown = 0;
        int total = draft.grid.totalButtonCount();
        for (int r = 0; r < draft.grid.rowCount() && shown < 12; r++) {
            ColgramPostButtonsModel.RowSpec rowSpec = draft.grid.rows.get(r);
            for (int c = 0; c < rowSpec.size() && shown < 12; c++) {
                ColgramPostButtonsModel.ButtonSpec btn = rowSpec.buttons.get(c);
                int fill = (btn.style != null && btn.style.argb != 0)
                        ? btn.style.argb
                        : pal.chipSurface;
                int ink = (btn.style != null && btn.style.argb != 0)
                        ? ColgramThemePolicy.contrastInkOn(fill)
                        : pal.textPrimary;
                int stroke = (btn.style != null && btn.style.argb != 0) ? 0 : pal.borderSubtle;
                boolean incompat = (mode == DeliveryMode.BOT_DM_FORWARD)
                        && !ColgramPostButtonsModel.isForwardCompatibleButtonType(btn.type);
                if (incompat) {
                    stroke = pal.semanticAmber;
                }
                TextView pill = new TextView(ctx);
                String label = btn.text.trim().isEmpty() ? "…" : btn.text.trim();
                pill.setText((incompat ? "! " : "") + label);
                pill.setTextColor(ink);
                pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
                pill.setTypeface(AndroidUtilities.bold());
                pill.setSingleLine(true);
                pill.setMaxWidth(AndroidUtilities.dp(116));
                pill.setEllipsize(TextUtils.TruncateAt.END);
                pill.setGravity(Gravity.CENTER);
                pill.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4));
                GradientDrawable gd = ColgramUiKit.makeRoundedBg(fill, 8f, stroke, stroke != 0 ? 1f : 0f);
                pill.setBackground(gd);
                pill.setOnClickListener(v -> chat.colgramOpenPostButtonsSheet(null));
                pillsRow.addView(pill, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 4, 0));
                shown++;
            }
            if (r + 1 < draft.grid.rowCount() && shown < 12) {
                View sep = new View(ctx);
                sep.setBackgroundColor(pal.borderSubtle);
                pillsRow.addView(sep, LayoutHelper.createLinear(1, 14, Gravity.CENTER_VERTICAL, 2, 0, 6, 0));
            }
        }
        if (total > shown) {
            TextView more = ColgramUiKit.makePillChip(
                    ctx, "+" + (total - shown), pal.chipSurface, pal.textSecondary, pal.borderSubtle);
            more.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(3), AndroidUtilities.dp(6), AndroidUtilities.dp(3));
            more.setOnClickListener(v -> chat.colgramOpenPostButtonsSheet(null));
            pillsRow.addView(more, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 4, 0));
        }
        hsv.addView(pillsRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        row.addView(hsv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 4, 0));

        // 1-tap detach button
        if (!sending) {
            TextView detachBtn = new TextView(ctx);
            detachBtn.setText("×");
            detachBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            detachBtn.setTypeface(AndroidUtilities.bold());
            detachBtn.setTextColor(pal.textSecondary);
            detachBtn.setGravity(Gravity.CENTER);
            detachBtn.setBackground(ColgramUiKit.makeRoundedBg(pal.chipSurface, 999f, pal.borderSubtle, 1f));
            detachBtn.setOnClickListener(v -> {
                clearDraft(currentAccount, dialogId);
                if (chat.chatActivityEnterView != null) {
                    chat.chatActivityEnterView.colgramUpdatePostButtonsBadge();
                    chat.chatActivityEnterView.checkSendButton(true);
                }
            });
            row.addView(detachBtn, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL));
        }

        row.setOnClickListener(v -> chat.colgramOpenPostButtonsSheet(null));
        barContainer.addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        View bottomLine = new View(ctx);
        bottomLine.setBackgroundColor(ColgramUiKit.withAlpha(pal.borderSubtle, 0x80));
        barContainer.addView(bottomLine, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM, 10, 0, 10, 0));
    }

    private static String shortMediaTag(ColgramBotApiPayload.MediaKind k, boolean ru) {
        if (k == null) return ru ? "Файл" : "File";
        switch (k) {
            case PHOTO: return ru ? "Фото" : "Photo";
            case VIDEO: return ru ? "Видео" : "Video";
            case ANIMATION: return "GIF";
            case AUDIO: return ru ? "Аудио" : "Audio";
            default: return ru ? "Файл" : "File";
        }
    }

    // --- TL_replyInlineMarkup <-> ColgramPostButtonsModel.Grid conversion ---

    public static TLRPC.TL_replyInlineMarkup toReplyMarkup(ColgramPostButtonsModel.Grid grid) {
        if (grid == null || grid.isEmpty()) return null;
        TLRPC.TL_replyInlineMarkup markup = new TLRPC.TL_replyInlineMarkup();
        for (ColgramPostButtonsModel.RowSpec rowSpec : grid.rows) {
            if (rowSpec == null || rowSpec.isEmpty()) continue;
            TL_keyboard.TL_keyboardInlineButtonRow tlRow = new TL_keyboard.TL_keyboardInlineButtonRow();
            for (ColgramPostButtonsModel.ButtonSpec spec : rowSpec.buttons) {
                if (spec == null) continue;
                TL_keyboard.TL_keyboardInlineButton btn = new TL_keyboard.TL_keyboardInlineButton();
                btn.text = spec.text.trim();

                boolean hasColor = spec.style != null && spec.style != ColgramPostButtonsModel.ButtonStyle.DEFAULT;
                boolean hasIcon = spec.iconCustomEmojiId != 0L;
                if (hasColor || hasIcon) {
                    TL_keyboard.KeyboardButtonStyle style = new TL_keyboard.KeyboardButtonStyle();
                    style.bg_primary = spec.style == ColgramPostButtonsModel.ButtonStyle.PRIMARY;
                    style.bg_success = spec.style == ColgramPostButtonsModel.ButtonStyle.SUCCESS;
                    style.bg_danger = spec.style == ColgramPostButtonsModel.ButtonStyle.DANGER;
                    if (hasIcon) {
                        // Landmine #1 fix: KeyboardButtonStyle.serializeToStream does NOT auto-set FLAG_3!
                        // Populate flags + icon through readParams so it works with private tlgen flags (13.5.0+) and R8.
                        org.telegram.tgnet.SerializedData styleWrite = new org.telegram.tgnet.SerializedData(20);
                        styleWrite.writeInt32(
                                (style.bg_primary ? TLObject.FLAG_0 : 0)
                                | (style.bg_danger ? TLObject.FLAG_1 : 0)
                                | (style.bg_success ? TLObject.FLAG_2 : 0)
                                | TLObject.FLAG_3);
                        styleWrite.writeInt64(spec.iconCustomEmojiId);
                        org.telegram.tgnet.SerializedData styleRead = new org.telegram.tgnet.SerializedData(styleWrite.toByteArray());
                        style.readParams(styleRead, false);
                        styleRead.cleanup();
                        styleWrite.cleanup();
                    }
                    btn.style = style;
                    btn.flags |= TLObject.FLAG_10;
                }

                switch (spec.type) {
                    case URL: {
                        TL_keyboard.TL_inlineButtonTypeUrl t = new TL_keyboard.TL_inlineButtonTypeUrl();
                        t.url = ColgramPostButtonsModel.normalizeButtonUrl(spec.value);
                        btn.type = t;
                        break;
                    }
                    case COPY_TEXT: {
                        TL_keyboard.TL_inlineButtonTypeCopy t = new TL_keyboard.TL_inlineButtonTypeCopy();
                        t.copy_text = spec.value;
                        btn.type = t;
                        break;
                    }
                    case WEB_APP: {
                        TL_keyboard.TL_inlineButtonTypeWebView t = new TL_keyboard.TL_inlineButtonTypeWebView();
                        t.url = ColgramPostButtonsModel.normalizeWebAppUrl(spec.value);
                        btn.type = t;
                        break;
                    }
                    case CALLBACK: {
                        TL_keyboard.TL_inlineButtonTypeCallback t = new TL_keyboard.TL_inlineButtonTypeCallback();
                        t.data = spec.value.getBytes(StandardCharsets.UTF_8);
                        btn.type = t;
                        break;
                    }
                    case SWITCH_INLINE: {
                        TL_keyboard.TL_inlineButtonTypeSwitchInline t = new TL_keyboard.TL_inlineButtonTypeSwitchInline();
                        t.same_peer = false;
                        t.query = spec.value;
                        btn.type = t;
                        break;
                    }
                    case SWITCH_INLINE_CURRENT: {
                        TL_keyboard.TL_inlineButtonTypeSwitchInline t = new TL_keyboard.TL_inlineButtonTypeSwitchInline();
                        t.same_peer = true;
                        t.query = spec.value;
                        btn.type = t;
                        break;
                    }
                }
                tlRow.buttons.add(btn);
            }
            if (!tlRow.buttons.isEmpty()) {
                markup.rows.add(tlRow);
            }
        }
        return markup.rows.isEmpty() ? null : markup;
    }

    public static ColgramPostButtonsModel.Grid fromReplyMarkup(TLRPC.ReplyMarkup markup) {
        if (!(markup instanceof TLRPC.TL_replyInlineMarkup)) {
            return ColgramPostButtonsModel.Grid.EMPTY;
        }
        TLRPC.TL_replyInlineMarkup inline = (TLRPC.TL_replyInlineMarkup) markup;
        if (inline.rows == null || inline.rows.isEmpty()) {
            return ColgramPostButtonsModel.Grid.EMPTY;
        }
        List<ColgramPostButtonsModel.RowSpec> rows = new ArrayList<>();
        for (TL_keyboard.KeyboardInlineButtonRow tlRow : inline.rows) {
            if (tlRow == null || tlRow.buttons == null || tlRow.buttons.isEmpty()) continue;
            List<ColgramPostButtonsModel.ButtonSpec> btns = new ArrayList<>();
            for (TL_keyboard.KeyboardInlineButton tlBtn : tlRow.buttons) {
                if (tlBtn == null) continue;
                String text = tlBtn.text != null ? tlBtn.text : "";
                ColgramPostButtonsModel.ButtonStyle style = ColgramPostButtonsModel.ButtonStyle.DEFAULT;
                long iconId = 0L;
                if (tlBtn.style != null) {
                    if (tlBtn.style.bg_success) style = ColgramPostButtonsModel.ButtonStyle.SUCCESS;
                    else if (tlBtn.style.bg_danger) style = ColgramPostButtonsModel.ButtonStyle.DANGER;
                    else if (tlBtn.style.bg_primary) style = ColgramPostButtonsModel.ButtonStyle.PRIMARY;
                    if (tlBtn.style.icon != 0L) iconId = tlBtn.style.icon;
                }
                ColgramPostButtonsModel.ButtonType type = ColgramPostButtonsModel.ButtonType.URL;
                String value = "";
                TL_keyboard.InlineButtonType bt = tlBtn.type;
                if (bt instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                    type = ColgramPostButtonsModel.ButtonType.URL;
                    value = ((TL_keyboard.TL_inlineButtonTypeUrl) bt).url;
                } else if (bt instanceof TL_keyboard.TL_inlineButtonTypeUrlAuth) {
                    type = ColgramPostButtonsModel.ButtonType.URL;
                    value = ((TL_keyboard.TL_inlineButtonTypeUrlAuth) bt).url;
                } else if (bt instanceof TL_keyboard.TL_inlineButtonTypeWebView) {
                    type = ColgramPostButtonsModel.ButtonType.WEB_APP;
                    value = ((TL_keyboard.TL_inlineButtonTypeWebView) bt).url;
                } else if (bt instanceof TL_keyboard.TL_inlineButtonTypeCopy) {
                    type = ColgramPostButtonsModel.ButtonType.COPY_TEXT;
                    value = ((TL_keyboard.TL_inlineButtonTypeCopy) bt).copy_text;
                } else if (bt instanceof TL_keyboard.TL_inlineButtonTypeCallback) {
                    type = ColgramPostButtonsModel.ButtonType.CALLBACK;
                    byte[] data = ((TL_keyboard.TL_inlineButtonTypeCallback) bt).data;
                    value = data != null ? new String(data, StandardCharsets.UTF_8) : "";
                } else if (bt instanceof TL_keyboard.TL_inlineButtonTypeSwitchInline) {
                    TL_keyboard.TL_inlineButtonTypeSwitchInline sw = (TL_keyboard.TL_inlineButtonTypeSwitchInline) bt;
                    type = sw.same_peer
                            ? ColgramPostButtonsModel.ButtonType.SWITCH_INLINE_CURRENT
                            : ColgramPostButtonsModel.ButtonType.SWITCH_INLINE;
                    value = sw.query;
                } else {
                    String legacyUrl = tlBtn.getUrl();
                    byte[] legacyData = tlBtn.getData();
                    if (!TextUtils.isEmpty(legacyUrl)) {
                        type = ColgramPostButtonsModel.ButtonType.URL;
                        value = legacyUrl;
                    } else if (legacyData != null && legacyData.length > 0) {
                        type = ColgramPostButtonsModel.ButtonType.CALLBACK;
                        value = new String(legacyData, StandardCharsets.UTF_8);
                    }
                }
                btns.add(new ColgramPostButtonsModel.ButtonSpec(text, type, value, style, iconId));
            }
            if (!btns.isEmpty()) {
                rows.add(new ColgramPostButtonsModel.RowSpec(btns));
            }
        }
        return new ColgramPostButtonsModel.Grid(rows);
    }

    // --- Canonical Rich Text & Entity Extraction (TLRPC.MessageEntity -> ColgramBotApiPayload.EntitySpec) ---

    public static final class ExtractedRichText {
        public final String text;
        public final ArrayList<TLRPC.MessageEntity> tlEntities;
        public final List<ColgramBotApiPayload.EntitySpec> apiEntities;

        public ExtractedRichText(
                String text,
                ArrayList<TLRPC.MessageEntity> tlEntities,
                List<ColgramBotApiPayload.EntitySpec> apiEntities) {
            this.text = text == null ? "" : text;
            this.tlEntities = tlEntities == null ? new ArrayList<>() : tlEntities;
            this.apiEntities = apiEntities == null ? Collections.emptyList() : apiEntities;
        }
    }

    public static ExtractedRichText extractRichTextAndEntities(int currentAccount, CharSequence rawText) {
        if (rawText == null || rawText.length() == 0) {
            return new ExtractedRichText("", new ArrayList<>(), Collections.emptyList());
        }
        CharSequence stripped = QuoteSpan.stripNewlineHacks(rawText);
        // Copy into a fresh SpannableStringBuilder so MediaDataController.getEntities never mutates live Editable.
        SpannableStringBuilder copy = new SpannableStringBuilder(stripped == null ? "" : stripped);
        CharSequence[] textBox = new CharSequence[]{copy};
        ArrayList<TLRPC.MessageEntity> parsed = MediaDataController.getInstance(currentAccount)
                .getEntities(textBox, true);
        // Never .trim() finalText after getEntities: offsets are already aligned to box[0].
        String finalText = textBox[0] == null ? "" : textBox[0].toString();
        ArrayList<TLRPC.MessageEntity> sanitizedTl = sanitizeTlEntities(parsed, finalText.length());
        List<ColgramBotApiPayload.EntitySpec> apiEnts = toEntitySpecs(currentAccount, sanitizedTl, finalText.length());
        return new ExtractedRichText(finalText, sanitizedTl, apiEnts);
    }

    private static ArrayList<TLRPC.MessageEntity> sanitizeTlEntities(
            List<TLRPC.MessageEntity> raw, int textLen) {
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();
        if (raw == null || raw.isEmpty() || textLen <= 0) {
            return out;
        }
        for (TLRPC.MessageEntity e : raw) {
            if (e == null || e.length <= 0 || e.offset < 0 || e.offset >= textLen) {
                continue;
            }
            int clampedLen = Math.min(e.length, textLen - e.offset);
            if (clampedLen <= 0) {
                continue;
            }
            e.length = clampedLen;
            if (e instanceof TLRPC.TL_messageEntityTextUrl) {
                String normUrl = ColgramPostButtonsModel.normalizeButtonUrl(e.url);
                if (!ColgramPostButtonsModel.isValidButtonUrl(normUrl)) {
                    continue;
                }
                e.url = normUrl;
            }
            out.add(e);
        }
        return out;
    }

    public static List<ColgramBotApiPayload.EntitySpec> toEntitySpecs(
            int currentAccount, List<TLRPC.MessageEntity> entities) {
        return toEntitySpecs(currentAccount, entities, Integer.MAX_VALUE);
    }

    public static List<ColgramBotApiPayload.EntitySpec> toEntitySpecs(
            int currentAccount, List<TLRPC.MessageEntity> entities, int maxTextLength) {
        List<ColgramBotApiPayload.EntitySpec> out = new ArrayList<>();
        if (entities == null || entities.isEmpty() || maxTextLength <= 0) return out;
        for (TLRPC.MessageEntity e : entities) {
            if (e == null || e.length <= 0 || e.offset < 0 || e.offset >= maxTextLength) continue;
            int len = Math.min(e.length, maxTextLength - e.offset);
            if (len <= 0) continue;
            if (e instanceof TLRPC.TL_messageEntityBold) {
                out.add(ColgramBotApiPayload.EntitySpec.bold(e.offset, len));
            } else if (e instanceof TLRPC.TL_messageEntityItalic) {
                out.add(ColgramBotApiPayload.EntitySpec.italic(e.offset, len));
            } else if (e instanceof TLRPC.TL_messageEntityUnderline) {
                out.add(ColgramBotApiPayload.EntitySpec.underline(e.offset, len));
            } else if (e instanceof TLRPC.TL_messageEntityStrike) {
                out.add(ColgramBotApiPayload.EntitySpec.strikethrough(e.offset, len));
            } else if (e instanceof TLRPC.TL_messageEntityCode) {
                out.add(ColgramBotApiPayload.EntitySpec.code(e.offset, len));
            } else if (e instanceof TLRPC.TL_messageEntityPre) {
                out.add(ColgramBotApiPayload.EntitySpec.pre(e.offset, len, e.language));
            } else if (e instanceof TLRPC.TL_messageEntitySpoiler) {
                out.add(ColgramBotApiPayload.EntitySpec.spoiler(e.offset, len));
            } else if (e instanceof TLRPC.TL_messageEntityBlockquote) {
                out.add(ColgramBotApiPayload.EntitySpec.blockquote(e.offset, len, e.collapsed));
            } else if (e instanceof TLRPC.TL_messageEntityTextUrl) {
                String normUrl = ColgramPostButtonsModel.normalizeButtonUrl(e.url);
                if (ColgramPostButtonsModel.isValidButtonUrl(normUrl)) {
                    out.add(ColgramBotApiPayload.EntitySpec.textLink(e.offset, len, normUrl));
                }
            } else if (e instanceof TLRPC.TL_messageEntityCustomEmoji) {
                long docId = ((TLRPC.TL_messageEntityCustomEmoji) e).document_id;
                if (docId != 0L) {
                    out.add(ColgramBotApiPayload.EntitySpec.customEmoji(e.offset, len, docId));
                }
            } else if (e instanceof TLRPC.TL_inputMessageEntityMentionName) {
                TLRPC.TL_inputMessageEntityMentionName mn = (TLRPC.TL_inputMessageEntityMentionName) e;
                long uid = mn.user_id != null ? mn.user_id.user_id : 0L;
                if (uid != 0L) {
                    out.add(ColgramBotApiPayload.EntitySpec.textMention(
                            e.offset, len, uid, lookupFirstName(currentAccount, uid)));
                }
            } else if (e instanceof TLRPC.TL_messageEntityMentionName) {
                long uid = ((TLRPC.TL_messageEntityMentionName) e).user_id;
                if (uid != 0L) {
                    out.add(ColgramBotApiPayload.EntitySpec.textMention(
                            e.offset, len, uid, lookupFirstName(currentAccount, uid)));
                }
            }
        }
        return out;
    }

    private static String lookupFirstName(int currentAccount, long userId) {
        try {
            TLRPC.User u = MessagesController.getInstance(currentAccount).getUser(userId);
            if (u != null && !TextUtils.isEmpty(u.first_name)) return u.first_name;
        } catch (Throwable ignored) {}
        return "User";
    }

    // --- Poster Bot Verification (getMe + getChatMember) ---

    public static void verifyAndSavePosterBot(
            final Context context,
            final String rawToken,
            final long dialogId,
            final boolean savePerChannel,
            final Boolean isChannelHint,
            final BotVerifyCallback callback) {
        verifyAndSavePosterBot(context, UserConfig.selectedAccount, rawToken, dialogId, savePerChannel, isChannelHint, callback);
    }

    public static void verifyAndSavePosterBot(
            final Context context,
            final int currentAccount,
            final String rawToken,
            final long dialogId,
            final boolean savePerChannel,
            final Boolean isChannelHint,
            final BotVerifyCallback callback) {
        final long ownerUserId = resolveClientUserId(currentAccount);
        final boolean ru = isRuLocale();
        final String token = ColgramBotApiPayload.extractToken(rawToken);
        if (!ColgramBotApiPayload.isValidBotToken(token)) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, null, "",
                        ru ? "Неверный формат токена от @BotFather" : "Invalid @BotFather token format"));
            }
            return;
        }
        executeNetTask(() -> {
            try {
                ColgramBotApiPayload.ApiResponse me = ColgramBotApiClient.getMe(token, ru);
                if (!me.ok || me.botId <= 0L) {
                    String err = me.userMessage.isEmpty()
                            ? (ru ? "Не удалось проверить бота" : "Failed to verify bot")
                            : me.userMessage;
                    MAIN_HANDLER.post(() -> {
                        if (callback != null) callback.onComplete(false, null, "", err);
                    });
                    return;
                }

                ColgramPostButtonsStore.BotRecord rec = new ColgramPostButtonsStore.BotRecord(
                        token, me.botId, me.botUsername, me.botFirstName,
                        System.currentTimeMillis(), savePerChannel && dialogId != 0L);

                boolean saved = (savePerChannel && dialogId != 0L)
                        ? ColgramPostButtonsStore.saveChannelBot(context, ownerUserId, dialogId, rec)
                        : ColgramPostButtonsStore.saveGlobalBot(context, ownerUserId, rec);
                if (!saved) {
                    MAIN_HANDLER.post(() -> {
                        if (callback != null) {
                            callback.onComplete(false, null, "",
                                    ru ? "Ошибка сохранения токена в зашифрованное хранилище"
                                            : "Failed to save token into encrypted vault");
                        }
                    });
                    return;
                }

                String summary = rec.displayHandle() + " • OK";
                if (dialogId < 0L) {
                    boolean isChannel = Boolean.TRUE.equals(isChannelHint);
                    long[] candidates = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
                    ColgramBotApiPayload.ApiResponse member = null;
                    for (long cid : candidates) {
                        member = ColgramBotApiClient.getChatMember(token, cid, me.botId, ru);
                        if (member.ok) break;
                    }
                    if (member != null && member.ok) {
                        if (member.canPostInChat(isChannel)) {
                            summary = rec.displayHandle() + (isChannel
                                    ? (ru ? " • Админ ОК" : " • Admin OK")
                                    : (ru ? " • В группе ОК" : " • Group OK"));
                        } else if (isChannel && "administrator".equals(member.memberStatus)) {
                            summary = rec.displayHandle() + (ru ? " • Нет права постинга" : " • Missing post right");
                        } else if (isChannel) {
                            summary = rec.displayHandle() + (ru ? " • Не админ канала" : " • Not channel admin");
                        } else {
                            summary = rec.displayHandle() + (ru ? " • Пересылка из ЛС" : " • Bot-DM Forward");
                        }
                    } else if (!isChannel) {
                        summary = rec.displayHandle() + (ru ? " • Пересылка из ЛС" : " • Bot-DM Forward");
                    } else {
                        summary = rec.displayHandle() + " • " + (ru ? "проверьте права в канале" : "check channel rights");
                    }
                } else if (dialogId > 0L) {
                    summary = rec.displayHandle() + (ru ? " • ЛС/Пересылка ОК" : " • DM Forward OK");
                }
                final String finalSummary = summary;
                MAIN_HANDLER.post(() -> {
                    if (callback != null) callback.onComplete(true, rec, finalSummary, "");
                });
            } catch (Throwable t) {
                String msg = ColgramBotApiPayload.redactBotToken(
                        t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                MAIN_HANDLER.post(() -> {
                    if (callback != null) callback.onComplete(false, null, "", msg);
                });
            }
        }, () -> MAIN_HANDLER.post(() -> {
            if (callback != null) {
                callback.onComplete(false, null, "",
                        ru ? "Очередь проверки переполнена, попробуйте снова" : "Verification queue is full, please retry");
            }
        }));
    }

    // --- Mode A & Mode B Publish Post ---

    public static void publishPost(
            final ChatActivity chat,
            final CharSequence rawText,
            final File mediaFile,
            final String mediaDisplayName,
            final String mediaMimeType,
            final ColgramPostButtonsModel.Grid grid,
            final ColgramPostButtonsModel.PostOptions options,
            final DispatchCallback callback) {
        final boolean ru = isRuLocale();
        if (chat == null) {
            postDispatchError(callback, false, ru ? "Чат недоступен" : "Chat unavailable");
            return;
        }
        final int currentAccount = chat.getCurrentAccount();
        final long dialogId = chat.getDialogId();
        final Context ctx = ApplicationLoader.applicationContext;
        final ColgramPostButtonsModel.PostOptions opts =
                options == null ? ColgramPostButtonsModel.PostOptions.DEFAULT : options;

        boolean hasMedia = mediaFile != null && mediaFile.isFile() && mediaFile.length() > 0L;
        CharSequence safeText = rawText == null ? "" : rawText;
        if (!hasMedia && TextUtils.getTrimmedLength(safeText) == 0) {
            postDispatchError(callback, false,
                    ru ? "Введите текст поста или выберите медиа" : "Enter post text or attach media");
            return;
        }
        ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(grid, false, ru);
        if (!vr.valid) {
            postDispatchError(callback, false, vr.message);
            return;
        }

        ExtractedRichText extracted = extractRichTextAndEntities(currentAccount, safeText);
        String finalText = extracted.text;
        if (!hasMedia && finalText.trim().isEmpty()) {
            postDispatchError(callback, false,
                    ru ? "Введите текст поста или выберите медиа" : "Enter post text or attach media");
            return;
        }

        if (isBotAccount(currentAccount)) {
            publishModeA(chat, currentAccount, dialogId, finalText, extracted.tlEntities,
                    mediaFile, mediaMimeType, grid, opts, ru, callback);
            return;
        }

        if (chat.chatActivityEnterView != null && chat.chatActivityEnterView.isInScheduleMode()) {
            postDispatchError(callback, false, ru
                    ? "Отложенная отправка с кнопками не поддерживается Bot API. Отключите расписание или публикуйте сразу."
                    : "Scheduled posts with inline buttons are not supported by Bot API. Disable scheduling or publish immediately.");
            return;
        }

        ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.resolveEffectiveBot(
                ctx, resolveClientUserId(currentAccount), dialogId, currentAccount == 0);
        if (bot == null || !bot.hasValidToken()) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, false, true, missingBotTokenNotice(ru)));
            }
            return;
        }

        TLRPC.Chat currentChat = chat.getCurrentChat();
        TLRPC.User currentUser = chat.getCurrentUser();
        DeliveryMode deliveryMode = resolveDeliveryMode(currentAccount, dialogId, currentChat, currentUser);
        if (deliveryMode == DeliveryMode.BOT_DM_FORWARD && grid.hasForwardIncompatibleButtons()) {
            postDispatchError(callback, false, ru
                    ? "В ЛС и Избранном при пересылке Telegram сохраняет только кнопки URL и Inline (уберите Callback / Web App / Copy)."
                    : "In PMs and Saved Messages, Telegram forward only keeps URL and Inline buttons (remove Callback / Web App / Copy).");
            return;
        }

        Boolean isChannelHint = currentChat != null ? ChatObject.isChannel(currentChat) : null;
        long[] chatIds = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        long threadId = chat.isTopic ? chat.getTopicId() : 0L;
        int replyToMsgId = chat.getReplyMessage() != null ? chat.getReplyMessage().getId() : 0;
        List<ColgramBotApiPayload.EntitySpec> apiEntities = extracted.apiEntities;

        if (deliveryMode == DeliveryMode.BOT_DM_FORWARD) {
            publishViaBotDmForward(currentAccount, dialogId, bot, finalText, apiEntities,
                    mediaFile, mediaDisplayName, mediaMimeType, grid, opts, threadId, ru, callback);
        } else {
            publishModeBDirectOrFallback(currentAccount, dialogId, deliveryMode, bot, chatIds,
                    finalText, apiEntities, mediaFile, mediaDisplayName, mediaMimeType,
                    grid, opts, threadId, replyToMsgId, ru, callback);
        }
    }

    private static void publishModeA(
            ChatActivity chat,
            int currentAccount,
            long dialogId,
            String text,
            ArrayList<TLRPC.MessageEntity> tlEntities,
            File mediaFile,
            String mediaMimeType,
            ColgramPostButtonsModel.Grid grid,
            ColgramPostButtonsModel.PostOptions opts,
            boolean ru,
            DispatchCallback callback) {
        TLRPC.TL_replyInlineMarkup markup = toReplyMarkup(grid);
        if (markup == null) {
            postDispatchError(callback, false, ru ? "Добавьте хотя бы одну кнопку" : "Add at least one button");
            return;
        }
        boolean notify = !opts.silent;
        MessageObject replyTo = chat.getReplyMessage();
        MessageObject threadMsg = chat.getThreadMessage();

        boolean sentMedia = false;
        if (mediaFile != null && mediaFile.isFile() && mediaFile.length() > 0L) {
            sentMedia = true;
            String key = draftKey(currentAccount, dialogId);
            PENDING_BOT_MEDIA_PATHS.put(key, mediaFile.getAbsolutePath());
            armBotPendingMediaMarkup(currentAccount, dialogId, grid);
            try {
                ColgramBotApiPayload.MediaKind kind =
                        ColgramBotApiPayload.detectMediaKind(mediaFile.getName(), mediaMimeType);
                if (kind == ColgramBotApiPayload.MediaKind.PHOTO) {
                    SendMessagesHelper.prepareSendingPhoto(
                            AccountInstance.getInstance(currentAccount),
                            mediaFile.getAbsolutePath(),
                            null,
                            null,
                            dialogId,
                            replyTo,
                            threadMsg,
                            null,
                            null,
                            tlEntities,
                            null,
                            null,
                            0,
                            null,
                            null,
                            notify,
                            0,
                            0,
                            0,
                            false,
                            text,
                            chat.getMessageChatSendParams(),
                            0L,
                            0L,
                            chat.getSendMonoForumPeerId(),
                            chat.getSendMessageSuggestionParams());
                } else {
                    ArrayList<String> paths = new ArrayList<>(1);
                    paths.add(mediaFile.getAbsolutePath());
                    SendMessagesHelper.prepareSendingDocuments(
                            AccountInstance.getInstance(currentAccount),
                            paths,
                            paths,
                            null,
                            text,
                            tlEntities,
                            mediaMimeType,
                            dialogId,
                            replyTo,
                            threadMsg,
                            null,
                            null,
                            null,
                            notify,
                            0,
                            0,
                            null,
                            chat.getMessageChatSendParams(),
                            0L,
                            opts.showCaptionAboveMedia,
                            0L,
                            chat.getSendMonoForumPeerId(),
                            chat.getSendMessageSuggestionParams());
                }
            } catch (Throwable sendErr) {
                PENDING_BOT_MEDIA_MARKUP.remove(key);
                PENDING_BOT_MEDIA_PATHS.remove(key);
                PENDING_SENDING.remove(key);
                postDispatchError(callback, false,
                        ColgramBotApiPayload.redactBotToken(sendErr.getMessage() != null
                                ? sendErr.getMessage() : sendErr.getClass().getSimpleName()));
                return;
            }
        } else {
            SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(
                    text, dialogId, replyTo, threadMsg, null, !opts.disableWebPagePreview,
                    tlEntities, markup, new HashMap<>(), notify, 0, 0, null, false);
            params.sendMessageChatArguments = chat.getMessageChatSendParams();
            params.invert_media = opts.showCaptionAboveMedia;
            params.monoForumPeer = chat.getSendMonoForumPeerId();
            params.suggestionParams = chat.getSendMessageSuggestionParams();
            SendMessagesHelper.getInstance(currentAccount).sendMessage(params);
        }

        if (sentMedia) {
            // Keep PENDING_BOT_MEDIA_MARKUP and staged media alive until consumeBotPendingMediaMarkup() fires.
            String key = draftKey(currentAccount, dialogId);
            DRAFTS.remove(key);
            PENDING_SENDING.remove(key);
        } else {
            clearDraft(currentAccount, dialogId);
        }
        if (chat.chatActivityEnterView != null) {
            chat.chatActivityEnterView.colgramUpdatePostButtonsBadge();
            chat.chatActivityEnterView.checkSendButton(true);
        }
        postDispatchSuccess(callback, false, ru ? "Пост отправлен ботом" : "Post sent via bot account");
    }

    private static void publishModeBDirectOrFallback(
            final int currentAccount,
            final long dialogId,
            final DeliveryMode deliveryMode,
            final ColgramPostButtonsStore.BotRecord bot,
            final long[] chatIds,
            final String text,
            final List<ColgramBotApiPayload.EntitySpec> entities,
            final File mediaFile,
            final String mediaDisplayName,
            final String mediaMimeType,
            final ColgramPostButtonsModel.Grid grid,
            final ColgramPostButtonsModel.PostOptions opts,
            final long threadId,
            final int replyToMsgId,
            final boolean ru,
            final DispatchCallback callback) {
        executeNetTask(() -> {
            try {
                boolean hasMedia = mediaFile != null && mediaFile.isFile() && mediaFile.length() > 0L;
                boolean[] strippedFlags = new boolean[]{false, false};
                ColgramBotApiPayload.ApiResponse resp = null;
                for (int i = 0; i < chatIds.length; i++) {
                    long cid = chatIds[i];
                    if (hasMedia) {
                        ColgramBotApiPayload.MediaKind kind = ColgramBotApiPayload.detectMediaKind(
                                mediaDisplayName != null && !mediaDisplayName.isEmpty() ? mediaDisplayName : mediaFile.getName(),
                                mediaMimeType);
                        resp = ColgramBotApiClient.sendMediaWithGridFallback(
                                bot.token, cid, kind, text, entities, grid, opts, threadId, replyToMsgId,
                                mediaFile, mediaDisplayName, mediaMimeType, ru, strippedFlags);
                    } else {
                        resp = ColgramBotApiClient.sendMessageWithGridFallback(
                                bot.token, cid, text, entities, grid, opts, threadId, replyToMsgId,
                                ru, strippedFlags);
                    }
                    if (resp.ok) break;
                    boolean chatNotFound = resp.errorCode == 400
                            && resp.description.toLowerCase(Locale.US).contains("chat not found");
                    if (!chatNotFound) break;
                }
                if (resp != null && resp.ok) {
                    String msg = (ru ? "Пост опубликован через Poster Bot" : "Post published via Poster Bot")
                            + formatCustomEmojiStrippedSuffix(strippedFlags, ru);
                    postDispatchSuccess(callback, false, msg);
                    return;
                }

                // In Groups/Supergroups where user is a regular member and bot isn't added/allowed,
                // seamlessly fall back to Bot-DM -> 1-Tap Forward (drop_author=true).
                if (deliveryMode == DeliveryMode.DIRECT_GROUP
                        && ColgramBotApiPayload.isChatUnavailableForDirectBotError(resp)) {
                    if (grid.hasForwardIncompatibleButtons()) {
                        postDispatchError(callback, false, ru
                                ? "Бот " + bot.displayHandle() + " не состоит в группе, а при пересылке из ЛС Telegram удаляет Callback / Web App / Copy. Добавьте бота в группу или оставьте только кнопки URL / Inline."
                                : bot.displayHandle() + " is not in this group, and Telegram forward drops Callback / Web App / Copy buttons. Add the bot to the group or use URL / Inline buttons.");
                        return;
                    }
                    boolean[] fwdStripped = new boolean[]{false, false};
                    String fwdResult = executeBotDmForwardSync(
                            currentAccount, dialogId, bot, text, entities,
                            mediaFile, mediaDisplayName, mediaMimeType, grid, opts, threadId, ru, fwdStripped);
                    if (fwdResult == null) {
                        String okMsg = (ru
                                ? "Отправлено в группу с кнопками (пересылка без автора)"
                                : "Sent to group with buttons (authorless forward)")
                                + formatCustomEmojiStrippedSuffix(fwdStripped, ru);
                        postDispatchSuccess(callback, false, okMsg);
                    } else {
                        postDispatchError(callback, false, fwdResult);
                    }
                    return;
                }

                String err = ColgramBotApiPayload.formatErrorForBot(resp, bot.displayHandle(), ru);
                postDispatchError(callback, false, err);
            } catch (Throwable t) {
                postDispatchError(callback, false,
                        ColgramBotApiPayload.redactBotToken(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            }
        }, () -> postDispatchError(callback, false,
                ru ? "Очередь отправки переполнена, попробуйте снова" : "Send queue is full, please retry"));
    }

    private static void publishViaBotDmForward(
            final int currentAccount,
            final long targetDialogId,
            final ColgramPostButtonsStore.BotRecord bot,
            final String text,
            final List<ColgramBotApiPayload.EntitySpec> entities,
            final File mediaFile,
            final String mediaDisplayName,
            final String mediaMimeType,
            final ColgramPostButtonsModel.Grid grid,
            final ColgramPostButtonsModel.PostOptions opts,
            final long threadId,
            final boolean ru,
            final DispatchCallback callback) {
        executeNetTask(() -> {
            try {
                boolean[] fwdStripped = new boolean[]{false, false};
                String err = executeBotDmForwardSync(
                        currentAccount, targetDialogId, bot, text, entities,
                        mediaFile, mediaDisplayName, mediaMimeType, grid, opts, threadId, ru, fwdStripped);
                if (err == null) {
                    long myId = UserConfig.getInstance(currentAccount).getClientUserId();
                    String okMsg = ((targetDialogId == myId)
                            ? (ru ? "Сохранено в Избранное с кнопками" : "Saved with buttons")
                            : (ru ? "Отправлено с кнопками (пересылка без автора)" : "Sent with buttons (authorless forward)"))
                            + formatCustomEmojiStrippedSuffix(fwdStripped, ru);
                    postDispatchSuccess(callback, false, okMsg);
                } else {
                    postDispatchError(callback, false, err);
                }
            } catch (Throwable t) {
                postDispatchError(callback, false,
                        ColgramBotApiPayload.redactBotToken(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            }
        }, () -> postDispatchError(callback, false,
                ru ? "Очередь отправки переполнена, попробуйте снова" : "Send queue is full, please retry"));
    }

    /**
     * Executes Bot-DM -> user-scoped msg.id lookup -> TL_messages_forwardMessages(drop_author=true).
     * Returns null on success, or a user-facing error message on failure. Must run off main thread.
     */
    private static String executeBotDmForwardSync(
            int currentAccount,
            long targetDialogId,
            ColgramPostButtonsStore.BotRecord bot,
            String text,
            List<ColgramBotApiPayload.EntitySpec> entities,
            File mediaFile,
            String mediaDisplayName,
            String mediaMimeType,
            ColgramPostButtonsModel.Grid grid,
            ColgramPostButtonsModel.PostOptions opts,
            long threadId,
            boolean ru,
            boolean[] strippedFlagsOut) {
        long myUserId = UserConfig.getInstance(currentAccount).getClientUserId();
        if (myUserId <= 0L) {
            return ru ? "Не найден текущий аккаунт" : "Current user account unavailable";
        }
        if (grid.hasForwardIncompatibleButtons()) {
            return ru
                    ? "При пересылке Telegram сохраняет только кнопки URL и Inline (уберите Callback / Web App / Copy)."
                    : "Forwarding only keeps URL and Inline buttons (remove Callback / Web App / Copy).";
        }

        TLRPC.User botUser = resolveBotUserSync(currentAccount, bot);
        if (botUser == null) {
            return ru
                    ? "Не удалось найти бота " + bot.displayHandle() + " в Telegram"
                    : "Could not resolve bot " + bot.displayHandle() + " in Telegram";
        }

        TLRPC.TL_inputPeerUser botInputPeer = new TLRPC.TL_inputPeerUser();
        botInputPeer.user_id = botUser.id;
        botInputPeer.access_hash = botUser.access_hash;

        // Staging post in bot DM must remain forwardable and silent; final forward applies protectContent & silent.
        ColgramPostButtonsModel.PostOptions dmOpts = new ColgramPostButtonsModel.PostOptions(
                true,
                opts.disableWebPagePreview,
                false,
                opts.showCaptionAboveMedia,
                opts.hasSpoiler);

        boolean hasMedia = mediaFile != null && mediaFile.isFile() && mediaFile.length() > 0L;
        boolean[] strippedFlags = (strippedFlagsOut != null && strippedFlagsOut.length >= 2)
                ? strippedFlagsOut
                : new boolean[]{false, false};
        int prevMaxMsgId = fetchLatestBotDmMsgIdSync(currentAccount, botInputPeer);
        int sendEpochSec = ConnectionsManager.getInstance(currentAccount).getCurrentTime();
        ColgramBotApiPayload.ApiResponse resp;
        try {
            resp = sendToChatWithFallback(
                    bot.token, myUserId, text, entities, mediaFile, mediaDisplayName, mediaMimeType,
                    grid, dmOpts, 0L, 0, hasMedia, ru, strippedFlags);
            if (!resp.ok && ColgramBotApiPayload.isBotDmNotStartedError(resp)) {
                if (startBotDmSync(currentAccount, botUser, botInputPeer)) {
                    try { Thread.sleep(250L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    prevMaxMsgId = Math.max(prevMaxMsgId, fetchLatestBotDmMsgIdSync(currentAccount, botInputPeer));
                    sendEpochSec = ConnectionsManager.getInstance(currentAccount).getCurrentTime();
                    resp = sendToChatWithFallback(
                            bot.token, myUserId, text, entities, mediaFile, mediaDisplayName, mediaMimeType,
                            grid, dmOpts, 0L, 0, hasMedia, ru, strippedFlags);
                }
            }
        } catch (Throwable t) {
            return ColgramBotApiPayload.redactBotToken(
                    t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
        if (strippedFlagsOut != null && strippedFlagsOut != strippedFlags) {
            if (strippedFlagsOut.length > 0) strippedFlagsOut[0] = strippedFlags[0];
            if (strippedFlagsOut.length > 1) strippedFlagsOut[1] = strippedFlags[1];
        }

        if (resp == null || !resp.ok) {
            return ColgramBotApiPayload.formatErrorForBot(resp, bot.displayHandle(), ru);
        }

        int userScopedMsgId = resolveBotDmUserMsgIdSync(
                currentAccount, botInputPeer, prevMaxMsgId, sendEpochSec, text);
        if (userScopedMsgId <= 0) {
            return ru
                    ? "Бот отправил сообщение в ЛС " + bot.displayHandle() + ", но не удалось получить его ID для пересылки. Откройте ЛС с ботом и попробуйте снова."
                    : "Bot sent staging message in " + bot.displayHandle() + " DM, but user message ID was not found yet. Open the bot DM and retry.";
        }

        TLRPC.InputPeer targetPeer = MessagesController.getInstance(currentAccount).getInputPeer(targetDialogId);
        if (targetPeer == null) {
            return ru ? "Целевой чат недоступен" : "Target chat unavailable";
        }

        final String[] fwdError = new String[]{null};
        final CountDownLatch fwdLatch = new CountDownLatch(1);
        TLRPC.TL_messages_forwardMessages fwd = new TLRPC.TL_messages_forwardMessages();
        fwd.from_peer = botInputPeer;
        fwd.to_peer = targetPeer;
        fwd.id.add(userScopedMsgId);
        fwd.random_id.add(Utilities.random.nextLong());
        fwd.drop_author = true;
        fwd.silent = opts.silent;
        fwd.noforwards = opts.protectContent;
        if (threadId > 1L) {
            fwd.top_msg_id = (int) threadId;
            fwd.flags |= TLObject.FLAG_9;
        }
        ConnectionsManager.getInstance(currentAccount).sendRequest(fwd, (res, err) -> {
            if (err != null) {
                fwdError[0] = mapForwardMtprotoError(err.text, ru);
            } else if (res instanceof TLRPC.Updates) {
                MessagesController.getInstance(currentAccount).processUpdates((TLRPC.Updates) res, false);
            }
            fwdLatch.countDown();
        });
        try {
            if (!fwdLatch.await(12L, TimeUnit.SECONDS)) {
                return ru ? "Таймаут пересылки сообщения с кнопками" : "Timed out forwarding button message";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ru ? "Пересылка прервана" : "Forward interrupted";
        }
        return fwdError[0];
    }

    private static ColgramBotApiPayload.ApiResponse sendToChatWithFallback(
            String token,
            long chatId,
            String text,
            List<ColgramBotApiPayload.EntitySpec> entities,
            File mediaFile,
            String mediaDisplayName,
            String mediaMimeType,
            ColgramPostButtonsModel.Grid grid,
            ColgramPostButtonsModel.PostOptions opts,
            long threadId,
            int replyToMsgId,
            boolean hasMedia,
            boolean ru,
            boolean[] strippedIcons) throws java.io.IOException {
        if (hasMedia) {
            ColgramBotApiPayload.MediaKind kind = ColgramBotApiPayload.detectMediaKind(
                    mediaDisplayName != null && !mediaDisplayName.isEmpty() ? mediaDisplayName : mediaFile.getName(),
                    mediaMimeType);
            return ColgramBotApiClient.sendMediaWithGridFallback(
                    token, chatId, kind, text, entities, grid, opts, threadId, replyToMsgId,
                    mediaFile, mediaDisplayName, mediaMimeType, ru, strippedIcons);
        }
        return ColgramBotApiClient.sendMessageWithGridFallback(
                token, chatId, text, entities, grid, opts, threadId, replyToMsgId, ru, strippedIcons);
    }

    private static TLRPC.User resolveBotUserSync(int currentAccount, ColgramPostButtonsStore.BotRecord bot) {
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.User existing = bot.botId > 0L ? mc.getUser(bot.botId) : null;
        if (existing != null && existing.access_hash != 0L) {
            return existing;
        }
        if (TextUtils.isEmpty(bot.username)) {
            return existing;
        }
        final TLRPC.User[] resolved = new TLRPC.User[]{existing};
        final CountDownLatch latch = new CountDownLatch(1);
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = bot.username;
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {
            if (err == null && res instanceof TLRPC.TL_contacts_resolvedPeer) {
                TLRPC.TL_contacts_resolvedPeer rp = (TLRPC.TL_contacts_resolvedPeer) res;
                mc.putUsers(rp.users, false);
                mc.putChats(rp.chats, false);
                MessagesStorage.getInstance(currentAccount).putUsersAndChats(rp.users, rp.chats, true, true);
                if (rp.users != null) {
                    for (TLRPC.User u : rp.users) {
                        if (u != null && (bot.botId <= 0L || u.id == bot.botId || u.bot)) {
                            resolved[0] = u;
                            break;
                        }
                    }
                }
            }
            latch.countDown();
        }, ConnectionsManager.RequestFlagFailOnServerErrors);
        try {
            latch.await(8L, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return resolved[0];
    }

    private static boolean startBotDmSync(
            int currentAccount, TLRPC.User botUser, TLRPC.InputPeer botInputPeer) {
        final boolean[] ok = new boolean[]{false};
        final CountDownLatch latch = new CountDownLatch(1);
        TLRPC.TL_messages_startBot req = new TLRPC.TL_messages_startBot();
        req.bot = MessagesController.getInstance(currentAccount).getInputUser(botUser);
        req.peer = botInputPeer;
        req.start_param = "colgram";
        req.random_id = Utilities.random.nextLong();
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {
            if (err == null) {
                if (res instanceof TLRPC.Updates) {
                    MessagesController.getInstance(currentAccount).processUpdates((TLRPC.Updates) res, false);
                }
                ok[0] = true;
            }
            latch.countDown();
        });
        try {
            latch.await(8L, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ok[0];
    }

    private static int fetchLatestBotDmMsgIdSync(int currentAccount, TLRPC.InputPeer botInputPeer) {
        if (botInputPeer == null) return 0;
        final int[] latestId = new int[]{0};
        final CountDownLatch latch = new CountDownLatch(1);
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = botInputPeer;
        req.limit = 1;
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {
            if (err == null && res instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages msgs = (TLRPC.messages_Messages) res;
                if (msgs.messages != null) {
                    for (TLRPC.Message m : msgs.messages) {
                        if (m != null && m.id > latestId[0]) {
                            latestId[0] = m.id;
                        }
                    }
                }
            }
            latch.countDown();
        });
        try {
            latch.await(5L, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return latestId[0];
    }

    private static int resolveBotDmUserMsgIdSync(
            int currentAccount,
            TLRPC.InputPeer botInputPeer,
            int prevMaxMsgId,
            int sendEpochSec,
            String expectedText) {
        for (int attempt = 0; attempt < 6; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(250L); } catch (InterruptedException ignored) { break; }
            }
            final int[] foundId = new int[]{0};
            final CountDownLatch latch = new CountDownLatch(1);
            TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            req.peer = botInputPeer;
            req.limit = 5;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {
                if (err == null && res instanceof TLRPC.messages_Messages) {
                    TLRPC.messages_Messages msgs = (TLRPC.messages_Messages) res;
                    MessagesController mc = MessagesController.getInstance(currentAccount);
                    if (msgs.users != null) mc.putUsers(msgs.users, false);
                    if (msgs.chats != null) mc.putChats(msgs.chats, false);
                    int bestRecentId = 0;
                    int exactMatchId = 0;
                    if (msgs.messages != null) {
                        for (TLRPC.Message m : msgs.messages) {
                            if (m == null || m.id <= 0 || m.out || (m instanceof TLRPC.TL_messageService)) {
                                continue;
                            }
                            if (prevMaxMsgId > 0 && m.id <= prevMaxMsgId) {
                                continue;
                            }
                            if (m.reply_markup == null) {
                                continue;
                            }
                            if (prevMaxMsgId == 0 && m.date < sendEpochSec - 15) {
                                continue;
                            }
                            if (!TextUtils.isEmpty(expectedText) && expectedText.equals(m.message)
                                    && m.id > exactMatchId) {
                                exactMatchId = m.id;
                            }
                            if (m.id > bestRecentId) {
                                bestRecentId = m.id;
                            }
                        }
                    }
                    foundId[0] = exactMatchId > 0 ? exactMatchId : bestRecentId;
                }
                latch.countDown();
            });
            try {
                latch.await(6L, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
            if (foundId[0] > 0) {
                return foundId[0];
            }
        }
        return 0;
    }

    private static String mapForwardMtprotoError(String rawErr, boolean ru) {
        if (TextUtils.isEmpty(rawErr)) {
            return ru ? "Не удалось переслать сообщение с кнопками" : "Failed to forward message with buttons";
        }
        String up = rawErr.toUpperCase(Locale.US);
        if (up.contains("CHAT_FORWARDS_RESTRICTED")) {
            return ru ? "Пересылка запрещена настройками чата" : "Forwarding is restricted in this chat";
        }
        if (up.contains("CHAT_WRITE_FORBIDDEN") || up.contains("CHAT_SEND_")) {
            return ru ? "В этом чате нет прав на отправку/пересылку" : "No permission to send or forward in this chat";
        }
        if (up.contains("USER_IS_BLOCKED") || up.contains("YOU_BLOCKED_USER")) {
            return ru ? "Пользователь заблокирован" : "User is blocked";
        }
        return ru ? "Ошибка пересылки: " + rawErr : "Forward error: " + rawErr;
    }

    // --- Normal-Send Text + Paperclip Media Interception ---

    /**
     * Called synchronously from ChatActivityEnterView.processSendingText when composer draft
     * has attached buttons on a regular user account (Mode B). Returns true only on async handoff;
     * keeps draft AND composer text intact until async publish/forward succeeds.
     */
    public static boolean sendComposerTextWithPendingButtons(
            final ChatActivity chat,
            final CharSequence rawText,
            final boolean notify,
            final int scheduleDate,
            final Runnable badgeRefresh) {
        if (chat == null) return false;
        final int currentAccount = chat.getCurrentAccount();
        final long dialogId = chat.getDialogId();
        final boolean ru = isRuLocale();
        if (isBotAccount(currentAccount)) return false;

        final ColgramPostButtonsModel.DraftState draft = getDraft(currentAccount, dialogId);
        if (draft.grid.isEmpty()) return false;
        if (isSending(currentAccount, dialogId)) {
            ColgramUiKit.showNotice(chat, ru ? "Публикация уже выполняется…" : "Publish already in progress…", false);
            return true;
        }

        if (scheduleDate != 0 || (chat.chatActivityEnterView != null && chat.chatActivityEnterView.isInScheduleMode())) {
            ColgramUiKit.showNotice(chat, ru
                    ? "Отложенная отправка с кнопками не поддерживается Bot API. Отключите расписание или снимите кнопки."
                    : "Scheduled posts with inline buttons are not supported by Bot API.", true);
            return false;
        }

        ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(draft.grid, false, ru);
        if (!vr.valid) {
            ColgramUiKit.showNotice(chat, vr.message, true);
            return false;
        }

        final File stagedMedia = hasPendingStagedMedia(currentAccount, dialogId)
                ? new File(draft.stagedMediaPath)
                : null;
        CharSequence safeText = rawText == null ? "" : rawText;
        if (stagedMedia == null && TextUtils.getTrimmedLength(safeText) == 0) {
            return false;
        }

        final Context ctx = ApplicationLoader.applicationContext;
        final ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.resolveEffectiveBot(
                ctx, resolveClientUserId(currentAccount), dialogId, currentAccount == 0);
        if (bot == null || !bot.hasValidToken()) {
            ColgramUiKit.showNotice(chat, missingBotTokenNotice(ru), true);
            ColgramPostButtonsSheet.showForComposer(chat, null);
            return false;
        }

        final DeliveryMode deliveryMode = resolveDeliveryMode(
                currentAccount, dialogId, chat.getCurrentChat(), chat.getCurrentUser());
        if (deliveryMode == DeliveryMode.BOT_DM_FORWARD && draft.grid.hasForwardIncompatibleButtons()) {
            ColgramUiKit.showNotice(chat, ru
                    ? "В ЛС и Избранном при пересылке доступны только кнопки URL и Inline (измените или снимите кнопки)."
                    : "PMs and Saved Messages only keep URL and Inline buttons on forward.", true);
            return false;
        }

        ExtractedRichText extracted = extractRichTextAndEntities(currentAccount, safeText);
        final String finalText = extracted.text;
        if (stagedMedia == null && finalText.trim().isEmpty()) return false;

        TLRPC.Chat currentChat = chat.getCurrentChat();
        Boolean isChannelHint = currentChat != null ? ChatObject.isChannel(currentChat) : null;
        final long[] chatIds = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        final long threadId = chat.isTopic ? chat.getTopicId() : 0L;
        final int replyToMsgId = chat.getReplyMessage() != null ? chat.getReplyMessage().getId() : 0;
        final List<ColgramBotApiPayload.EntitySpec> apiEntities = extracted.apiEntities;

        ColgramPostButtonsModel.PostOptions opts = new ColgramPostButtonsModel.PostOptions(
                !notify || draft.options.silent,
                draft.options.disableWebPagePreview,
                draft.options.protectContent,
                draft.options.showCaptionAboveMedia,
                draft.options.hasSpoiler);

        setSending(currentAccount, dialogId, true);
        if (badgeRefresh != null) badgeRefresh.run();

        final DispatchCallback doneCb = (success, notModified, needBotToken, message) -> {
            setSending(currentAccount, dialogId, false);
            if (success) {
                clearDraft(currentAccount, dialogId);
            }
            if (chat.isFinishing() || chat.getParentActivity() == null) {
                return;
            }
            if (success) {
                chat.colgramClearComposerAfterExternalSend(rawText);
                ColgramUiKit.showNotice(chat, message, false);
            } else {
                chat.colgramRestoreDraftTextIfEmpty(rawText);
                if (badgeRefresh != null) badgeRefresh.run();
                ColgramUiKit.showNotice(chat, message, true);
            }
        };

        if (deliveryMode == DeliveryMode.BOT_DM_FORWARD) {
            publishViaBotDmForward(currentAccount, dialogId, bot, finalText, apiEntities,
                    stagedMedia, draft.stagedMediaName, draft.stagedMediaMime,
                    draft.grid, opts, threadId, ru, doneCb);
        } else {
            publishModeBDirectOrFallback(currentAccount, dialogId, deliveryMode, bot, chatIds,
                    finalText, apiEntities, stagedMedia, draft.stagedMediaName, draft.stagedMediaMime,
                    draft.grid, opts, threadId, replyToMsgId, ru, doneCb);
        }
        return true;
    }

    /** Sends staged draft media when logged in as a Bot Account with empty composer text. */
    public static boolean sendStagedBotMediaFromDraft(
            final ChatActivity chat, final CharSequence rawText, final boolean notify) {
        if (chat == null) return false;
        int currentAccount = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        if (!isBotAccount(currentAccount) || !hasPendingStagedMedia(currentAccount, dialogId)) {
            return false;
        }
        ColgramPostButtonsModel.DraftState draft = getDraft(currentAccount, dialogId);
        File f = new File(draft.stagedMediaPath);
        ColgramPostButtonsModel.PostOptions opts = new ColgramPostButtonsModel.PostOptions(
                !notify || draft.options.silent,
                draft.options.disableWebPagePreview,
                draft.options.protectContent,
                draft.options.showCaptionAboveMedia,
                draft.options.hasSpoiler);
        publishPost(chat, rawText == null ? "" : rawText, f, draft.stagedMediaName, draft.stagedMediaMime,
                draft.grid, opts, (success, notModified, needBotToken, message) -> {
                    if (chat.isFinishing() || chat.getParentActivity() == null) {
                        return;
                    }
                    if (success) {
                        chat.colgramClearComposerAfterExternalSend(rawText);
                    }
                    ColgramUiKit.showNotice(chat, message, !success);
                });
        return true;
    }

    /**
     * Intercepts paperclip photo/video selection from ChatAttachAlert inside ChatActivity.java
     * (ZERO edits to ChatAttachAlert.java).
     */
    public static boolean interceptComposerAttachPhotos(
            final ChatActivity chat,
            final HashMap<Object, Object> selectedPhotos,
            final ArrayList<Object> selectedPhotosOrder,
            final boolean forceDocument,
            final boolean notify,
            final int scheduleDate,
            final boolean invertMedia) {
        if (chat == null || selectedPhotos == null || selectedPhotos.isEmpty()) return false;
        int currentAccount = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        if (isBotAccount(currentAccount) || !hasPendingButtons(currentAccount, dialogId)) return false;

        boolean ru = isRuLocale();
        if (selectedPhotos.size() > 1) {
            ColgramUiKit.showNotice(chat, ru
                    ? "Альбомы (несколько медиа) не поддерживаются с кнопками: выберите 1 файл или снимите кнопки (×)."
                    : "Multi-media albums do not support inline buttons. Select 1 file or detach buttons (×).", true);
            return true;
        }

        MediaController.PhotoEntry entry = null;
        if (selectedPhotosOrder != null && !selectedPhotosOrder.isEmpty()) {
            Object firstKey = selectedPhotosOrder.get(0);
            Object v = selectedPhotos.get(firstKey);
            if (v instanceof MediaController.PhotoEntry) entry = (MediaController.PhotoEntry) v;
        }
        if (entry == null) {
            for (Object v : selectedPhotos.values()) {
                if (v instanceof MediaController.PhotoEntry) {
                    entry = (MediaController.PhotoEntry) v;
                    break;
                }
            }
        }
        if (entry == null) return false;
        return interceptComposerPhotoEntry(chat, entry, entry.editedInfo, forceDocument, notify, scheduleDate, invertMedia);
    }

    public static boolean interceptComposerPhotoEntry(
            final ChatActivity chat,
            final MediaController.PhotoEntry entry,
            final VideoEditedInfo videoEditedInfo,
            final boolean forceDocument,
            final boolean notify,
            final int scheduleDate) {
        return interceptComposerPhotoEntry(chat, entry, videoEditedInfo, forceDocument, notify, scheduleDate, false);
    }

    private static boolean interceptComposerPhotoEntry(
            final ChatActivity chat,
            final MediaController.PhotoEntry entry,
            final VideoEditedInfo videoEditedInfo,
            final boolean forceDocument,
            final boolean notify,
            final int scheduleDate,
            final boolean invertMedia) {
        if (chat == null || entry == null) return false;
        int currentAccount = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        if (isBotAccount(currentAccount) || !hasPendingButtons(currentAccount, dialogId)) return false;
        if (videoEditedInfo != null && videoEditedInfo.roundVideo) return false;

        String path = (!entry.isVideo && !TextUtils.isEmpty(entry.imagePath)) ? entry.imagePath : entry.path;
        return dispatchSingleComposerMedia(
                chat,
                path,
                null,
                entry.caption,
                entry.entities,
                forceDocument,
                entry.hasSpoiler,
                invertMedia,
                notify,
                scheduleDate);
    }

    /**
     * Intercepts file/gallery/search media picks inside ChatActivity.java (didSelectFiles,
     * didSelectPhotos, didSelectSearchPhotos).
     */
    public static boolean interceptComposerMediaSend(
            final ChatActivity chat,
            final ArrayList<String> files,
            final ArrayList<SendMessagesHelper.SendingMediaInfo> mediaInfos,
            final CharSequence captionOverride,
            final ArrayList<TLRPC.MessageEntity> captionEntitiesOverride,
            final boolean forceDocument,
            final boolean notify,
            final int scheduleDate,
            final boolean invertMedia) {
        if (chat == null) return false;
        int currentAccount = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        if (isBotAccount(currentAccount) || !hasPendingButtons(currentAccount, dialogId)) return false;

        boolean ru = isRuLocale();
        int count = files != null ? files.size() : (mediaInfos != null ? mediaInfos.size() : 0);
        if (count <= 0) return false;
        if (count > 1) {
            ColgramUiKit.showNotice(chat, ru
                    ? "Альбомы (несколько файлов) не поддерживаются с кнопками: выберите 1 файл или снимите кнопки (×)."
                    : "Multi-file albums do not support inline buttons. Select 1 file or detach buttons (×).", true);
            return true;
        }

        if (files != null) {
            return dispatchSingleComposerMedia(
                    chat, files.get(0), null, captionOverride, captionEntitiesOverride,
                    forceDocument, false, invertMedia, notify, scheduleDate);
        }

        SendMessagesHelper.SendingMediaInfo info = mediaInfos.get(0);
        if (info == null) return false;
        String path = !info.isVideo && !TextUtils.isEmpty(info.imagePath) ? info.imagePath : info.path;
        if (TextUtils.isEmpty(path) && info.searchImage != null) {
            if (!TextUtils.isEmpty(info.searchImage.imagePath)) {
                path = info.searchImage.imagePath;
            } else {
                String resolved = info.searchImage.getPath();
                if (!TextUtils.isEmpty(resolved)) {
                    File rf = new File(resolved);
                    if (rf.isFile() && rf.length() > 0L) {
                        path = resolved;
                    }
                }
            }
        }
        CharSequence cap = !TextUtils.isEmpty(info.caption) ? info.caption : captionOverride;
        ArrayList<TLRPC.MessageEntity> ents = (info.entities != null && !info.entities.isEmpty())
                ? info.entities : captionEntitiesOverride;
        return dispatchSingleComposerMedia(
                chat, path, null, cap, ents,
                forceDocument, info.hasMediaSpoilers, invertMedia, notify, scheduleDate);
    }

    private static boolean dispatchSingleComposerMedia(
            final ChatActivity chat,
            final String path,
            final String explicitMime,
            final CharSequence caption,
            final ArrayList<TLRPC.MessageEntity> explicitEntities,
            final boolean forceDocument,
            final boolean hasSpoiler,
            final boolean invertMedia,
            final boolean notify,
            final int scheduleDate) {
        final int currentAccount = chat.getCurrentAccount();
        final long dialogId = chat.getDialogId();
        final boolean ru = isRuLocale();
        final ColgramPostButtonsModel.DraftState draft = getDraft(currentAccount, dialogId);
        if (draft.grid.isEmpty()) return false;

        if (isSending(currentAccount, dialogId)) {
            ColgramUiKit.showNotice(chat, ru ? "Публикация уже выполняется…" : "Publish already in progress…", false);
            return true;
        }
        if (scheduleDate != 0 || (chat.chatActivityEnterView != null && chat.chatActivityEnterView.isInScheduleMode())) {
            ColgramUiKit.showNotice(chat, ru
                    ? "Отложенная отправка с кнопками не поддерживается Bot API. Отключите расписание или снимите кнопки."
                    : "Scheduled posts with inline buttons are not supported by Bot API.", true);
            return true;
        }
        ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(draft.grid, false, ru);
        if (!vr.valid) {
            ColgramUiKit.showNotice(chat, vr.message, true);
            return true;
        }

        final Context ctx = ApplicationLoader.applicationContext;
        final ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.resolveEffectiveBot(
                ctx, resolveClientUserId(currentAccount), dialogId, currentAccount == 0);
        if (bot == null || !bot.hasValidToken()) {
            ColgramUiKit.showNotice(chat, missingBotTokenNotice(ru), true);
            ColgramPostButtonsSheet.showForComposer(chat, path);
            return true;
        }

        final DeliveryMode deliveryMode = resolveDeliveryMode(
                currentAccount, dialogId, chat.getCurrentChat(), chat.getCurrentUser());
        if (deliveryMode == DeliveryMode.BOT_DM_FORWARD && draft.grid.hasForwardIncompatibleButtons()) {
            ColgramUiKit.showNotice(chat, ru
                    ? "В ЛС и Избранном при пересылке доступны только кнопки URL и Inline (измените или снимите кнопки)."
                    : "PMs and Saved Messages only keep URL and Inline buttons on forward.", true);
            return true;
        }

        if (TextUtils.isEmpty(path)) {
            ColgramUiKit.showNotice(chat, ru
                    ? "Локальный файл медиа недоступен для отправки с кнопками (снимите кнопки × или прикрепите файл)."
                    : "Local media file unavailable for button upload (detach buttons × or attach a local file).", true);
            return true;
        }
        File origFile = new File(path);
        if (!origFile.isFile() || origFile.length() <= 0L) {
            ColgramUiKit.showNotice(chat, ru ? "Файл медиа не найден" : "Media file not found", true);
            return true;
        }

        String origName = origFile.getName();
        String mime = !TextUtils.isEmpty(explicitMime) ? explicitMime : guessMimeType(ctx, null, origName);
        ColgramBotApiPayload.MediaKind kind = forceDocument
                ? ColgramBotApiPayload.MediaKind.DOCUMENT
                : ColgramBotApiPayload.detectMediaKind(origName, mime);

        File tempCompressed = null;
        File uploadFile = origFile;
        String uploadName = origName;
        String uploadMime = mime;

        if (!forceDocument && kind == ColgramBotApiPayload.MediaKind.PHOTO
                && origFile.length() > ColgramBotApiPayload.MAX_BOT_API_PHOTO_BYTES) {
            tempCompressed = compressPhotoUnderLimit(ctx, origFile, ColgramBotApiPayload.MAX_BOT_API_PHOTO_BYTES);
            if (tempCompressed != null) {
                uploadFile = tempCompressed;
                uploadName = tempCompressed.getName();
                uploadMime = "image/jpeg";
            }
        }

        if (uploadFile.length() > kind.maxSizeBytes) {
            if (tempCompressed != null) deleteStagedMediaPathQuietly(tempCompressed.getAbsolutePath());
            long maxMb = kind.maxSizeBytes / (1024L * 1024L);
            ColgramUiKit.showNotice(chat, ru
                    ? "Файл превышает лимит Bot API (" + maxMb + " МБ). Снимите кнопки (×) для обычной отправки."
                    : "File exceeds Bot API limit (" + maxMb + " MB). Detach buttons (×) for regular send.", true);
            return true;
        }

        CharSequence effectiveCaption = caption;
        boolean usedComposerText = false;
        if (TextUtils.isEmpty(effectiveCaption) && chat.chatActivityEnterView != null
                && chat.chatActivityEnterView.getEditField() != null) {
            CharSequence composerTxt = chat.chatActivityEnterView.getEditField().getTextToUse();
            if (!TextUtils.isEmpty(composerTxt)) {
                effectiveCaption = composerTxt;
                usedComposerText = true;
            }
        }

        final String finalCaption;
        final List<ColgramBotApiPayload.EntitySpec> apiEntities;
        if (!TextUtils.isEmpty(effectiveCaption)) {
            if (explicitEntities != null && !explicitEntities.isEmpty() && !usedComposerText) {
                CharSequence cleanCap = QuoteSpan.stripNewlineHacks(effectiveCaption);
                finalCaption = cleanCap == null ? "" : cleanCap.toString();
                apiEntities = toEntitySpecs(currentAccount, explicitEntities, finalCaption.length());
            } else {
                ExtractedRichText extracted = extractRichTextAndEntities(currentAccount, effectiveCaption);
                finalCaption = extracted.text;
                apiEntities = extracted.apiEntities;
            }
        } else {
            finalCaption = "";
            apiEntities = new ArrayList<>();
        }

        ColgramPostButtonsModel.PostOptions opts = new ColgramPostButtonsModel.PostOptions(
                !notify || draft.options.silent,
                draft.options.disableWebPagePreview,
                draft.options.protectContent,
                invertMedia || draft.options.showCaptionAboveMedia,
                hasSpoiler || draft.options.hasSpoiler);

        TLRPC.Chat currentChat = chat.getCurrentChat();
        Boolean isChannelHint = currentChat != null ? ChatObject.isChannel(currentChat) : null;
        final long[] chatIds = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        final long threadId = chat.isTopic ? chat.getTopicId() : 0L;
        final int replyToMsgId = chat.getReplyMessage() != null ? chat.getReplyMessage().getId() : 0;
        final File cleanupTemp = tempCompressed;
        final CharSequence clearTargetText = usedComposerText ? effectiveCaption : null;

        setSending(currentAccount, dialogId, true);
        if (chat.chatActivityEnterView != null) {
            chat.chatActivityEnterView.colgramUpdatePostButtonsBadge();
        }

        final DispatchCallback doneCb = (success, notModified, needBotToken, message) -> {
            setSending(currentAccount, dialogId, false);
            if (cleanupTemp != null) {
                deleteStagedMediaPathQuietly(cleanupTemp.getAbsolutePath());
            }
            if (success) {
                clearDraft(currentAccount, dialogId);
            }
            if (chat.isFinishing() || chat.getParentActivity() == null) {
                return;
            }
            if (success) {
                chat.colgramClearComposerAfterExternalSend(clearTargetText);
                ColgramUiKit.showNotice(chat, message, false);
            } else {
                if (chat.chatActivityEnterView != null) {
                    chat.chatActivityEnterView.colgramUpdatePostButtonsBadge();
                }
                ColgramUiKit.showNotice(chat, message, true);
            }
        };

        if (deliveryMode == DeliveryMode.BOT_DM_FORWARD) {
            publishViaBotDmForward(currentAccount, dialogId, bot, finalCaption, apiEntities,
                    uploadFile, uploadName, uploadMime, draft.grid, opts, threadId, ru, doneCb);
        } else {
            publishModeBDirectOrFallback(currentAccount, dialogId, deliveryMode, bot, chatIds,
                    finalCaption, apiEntities, uploadFile, uploadName, uploadMime,
                    draft.grid, opts, threadId, replyToMsgId, ru, doneCb);
        }
        return true;
    }

    private static File compressPhotoUnderLimit(Context ctx, File srcFile, long maxBytes) {
        if (ctx == null || srcFile == null || !srcFile.isFile()) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(srcFile.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxDim / sample > 2560) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(srcFile.getAbsolutePath(), opts);
            if (bmp == null) return null;
            try {
                File dir = new File(ctx.getCacheDir(), "colgram_post_media");
                if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                File out = new File(dir, "scaled_" + System.currentTimeMillis() + ".jpg");
                for (int quality : new int[]{88, 76, 64}) {
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        bmp.compress(Bitmap.CompressFormat.JPEG, quality, fos);
                    }
                    if (out.isFile() && out.length() > 0L && out.length() <= maxBytes) {
                        return out;
                    }
                }
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                return null;
            } finally {
                bmp.recycle();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    // --- Mode A & Mode B Edit Existing Post Buttons ---

    public static void editExistingMessageButtons(
            final ChatActivity chat,
            final MessageObject messageObject,
            final ColgramPostButtonsModel.Grid grid,
            final DispatchCallback callback) {
        final boolean ru = isRuLocale();
        if (chat == null || messageObject == null || messageObject.messageOwner == null) {
            postDispatchError(callback, false, ru ? "Сообщение недоступно" : "Message unavailable");
            return;
        }
        final int currentAccount = chat.getCurrentAccount();
        final long dialogId = messageObject.getDialogId();
        final int messageId = messageObject.getId();
        boolean clearing = (grid == null || grid.isEmpty());
        if (!clearing) {
            ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(grid, false, ru);
            if (!vr.valid) {
                postDispatchError(callback, false, vr.message);
                return;
            }
        }

        if (isBotAccount(currentAccount)) {
            TLRPC.TL_messages_editMessage req = new TLRPC.TL_messages_editMessage();
            req.peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);
            req.id = messageId;
            TLRPC.TL_replyInlineMarkup rm = clearing ? new TLRPC.TL_replyInlineMarkup() : toReplyMarkup(grid);
            req.reply_markup = rm;
            req.flags |= TLObject.FLAG_2;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {
                if (err != null) {
                    String errText = err.text != null ? err.text : "ERROR";
                    if ("MESSAGE_NOT_MODIFIED".equalsIgnoreCase(errText)) {
                        MAIN_HANDLER.post(() -> {
                            if (callback != null) {
                                callback.onComplete(true, true, false,
                                        ru ? "Кнопки уже актуальны" : "Buttons unchanged");
                            }
                        });
                        return;
                    }
                    postDispatchError(callback, false, errText);
                    return;
                }
                if (res instanceof TLRPC.Updates) {
                    MessagesController.getInstance(currentAccount).processUpdates((TLRPC.Updates) res, false);
                }
                MAIN_HANDLER.post(() -> {
                    applyLocalMarkupUpdate(currentAccount, dialogId, messageObject, clearing ? null : rm);
                    if (callback != null) {
                        callback.onComplete(true, false, false,
                                clearing ? (ru ? "Кнопки удалены" : "Buttons cleared")
                                        : (ru ? "Кнопки обновлены" : "Buttons updated"));
                    }
                });
            });
            return;
        }

        Context ctx = ApplicationLoader.applicationContext;
        ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.resolveEffectiveBot(
                ctx, resolveClientUserId(currentAccount), dialogId, currentAccount == 0);
        if (bot == null || !bot.hasValidToken()) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, false, true, missingBotTokenNotice(ru)));
            }
            return;
        }

        TLRPC.Chat currentChat = chat.getCurrentChat();
        Boolean isChannelHint = currentChat != null ? ChatObject.isChannel(currentChat) : null;
        final long[] chatIds = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        executeNetTask(() -> {
            try {
                boolean[] strippedIcons = new boolean[]{false};
                ColgramBotApiPayload.ApiResponse resp = null;
                for (long cid : chatIds) {
                    resp = ColgramBotApiClient.editReplyMarkupWithGridFallback(
                            bot.token, cid, messageId, grid, ru, strippedIcons);
                    if (resp.ok || resp.notModified) break;
                    boolean chatNotFound = resp.errorCode == 400
                            && resp.description.toLowerCase(Locale.US).contains("chat not found");
                    if (!chatNotFound) break;
                }
                if (resp != null && (resp.ok || resp.notModified)) {
                    final boolean notMod = resp.notModified;
                    final ColgramPostButtonsModel.Grid appliedGrid =
                            strippedIcons[0] ? grid.withoutIconCustomEmojiIds() : grid;
                    final TLRPC.TL_replyInlineMarkup localMarkup = clearing ? null : toReplyMarkup(appliedGrid);
                    MAIN_HANDLER.post(() -> {
                        applyLocalMarkupUpdate(currentAccount, dialogId, messageObject, localMarkup);
                        if (callback != null) {
                            String okMsg = notMod ? (ru ? "Кнопки уже актуальны" : "Buttons unchanged")
                                    : (clearing ? (ru ? "Кнопки удалены" : "Buttons cleared")
                                    : (ru ? "Кнопки обновлены" : "Buttons updated"));
                            if (!notMod && strippedIcons[0]) {
                                okMsg += ru ? " (иконки без Premium пропущены)" : " (non-Premium icons skipped)";
                            }
                            callback.onComplete(true, notMod, false, okMsg);
                        }
                    });
                } else {
                    String err = ColgramBotApiPayload.formatErrorForBot(resp, bot.displayHandle(), ru);
                    postDispatchError(callback, false, err);
                }
            } catch (Throwable t) {
                postDispatchError(callback, false,
                        ColgramBotApiPayload.redactBotToken(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            }
        }, () -> postDispatchError(callback, false,
                ru ? "Очередь редактирования переполнена, попробуйте снова" : "Edit queue is full, please retry"));
    }

    private static void applyLocalMarkupUpdate(
            int currentAccount,
            long dialogId,
            MessageObject existing,
            TLRPC.TL_replyInlineMarkup newMarkup) {
        try {
            if (existing == null || existing.messageOwner == null) return;
            existing.messageOwner.reply_markup = newMarkup;
            if (newMarkup != null) {
                existing.messageOwner.flags |= TLRPC.MESSAGE_FLAG_HAS_MARKUP;
            } else {
                existing.messageOwner.flags &= ~TLRPC.MESSAGE_FLAG_HAS_MARKUP;
            }
            MessageObject refreshed = new MessageObject(currentAccount, existing.messageOwner, true, true);
            ArrayList<MessageObject> list = new ArrayList<>(1);
            list.add(refreshed);
            NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.replaceMessagesObjects, dialogId, list, false);
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    public static String guessMimeType(Context ctx, android.net.Uri uri, String fileName) {
        try {
            if (ctx != null && uri != null) {
                String m = ctx.getContentResolver().getType(uri);
                if (!TextUtils.isEmpty(m)) return m;
            }
        } catch (Throwable ignored) {}
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < fileName.length()) {
                String ext = fileName.substring(dot + 1).toLowerCase(Locale.US);
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (!TextUtils.isEmpty(mime)) return mime;
            }
        }
        return "application/octet-stream";
    }

    private static void postDispatchSuccess(DispatchCallback cb, boolean notModified, String msg) {
        if (cb == null) return;
        MAIN_HANDLER.post(() -> cb.onComplete(true, notModified, false, msg));
    }

    private static void postDispatchError(DispatchCallback cb, boolean needBotToken, String msg) {
        if (cb == null) return;
        MAIN_HANDLER.post(() -> cb.onComplete(false, false, needBotToken, msg));
    }
}

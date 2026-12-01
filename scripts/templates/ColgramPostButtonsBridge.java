package org.telegram.ui;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.webkit.MimeTypeMap;

import org.colgram.core.ColgramBotApiClient;
import org.colgram.core.ColgramBotApiPayload;
import org.colgram.core.ColgramBotChatIdPolicy;
import org.colgram.core.ColgramPostButtonsModel;
import org.colgram.core.ColgramPostButtonsStore;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.BaseFragment;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bridge between ColgramPostButtonsModel/Store/BotApiClient and Telegram's native
 * TL_keyboard / TL_replyInlineMarkup, MediaDataController entities, Mode A MTProto,
 * and Mode B Channel Poster Bot API dispatch.
 *
 * Strictly zero Koliti imports so --koliti and --no-koliti builds share this identically.
 */
public final class ColgramPostButtonsBridge {

    private static final String TAG = "ColgramPostButtonsBridge";
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService NET_EXEC = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {}
            r.run();
        }, "colgram-post-buttons-net");
        t.setDaemon(true);
        return t;
    });

    private static final ConcurrentHashMap<String, ColgramPostButtonsModel.DraftState> DRAFTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, TLRPC.ReplyMarkup> PENDING_BOT_MEDIA_MARKUP =
            new ConcurrentHashMap<>();

    private ColgramPostButtonsBridge() {}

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

    public static boolean isBotAccount(int currentAccount) {
        try {
            TLRPC.User self = UserConfig.getInstance(currentAccount).getCurrentUser();
            return self != null && self.bot;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean canOpenComposerBuilder(
            int currentAccount,
            long dialogId,
            TLRPC.Chat chat,
            TLRPC.User user,
            TLRPC.EncryptedChat encryptedChat,
            int chatMode) {
        if (dialogId == 0L || encryptedChat != null) return false;
        if (chatMode == ChatActivity.MODE_SAVED || chatMode == ChatActivity.MODE_SCHEDULED) return false;
        if (isBotAccount(currentAccount)) return true;
        if (chat != null) {
            return ChatObject.canPost(chat) || ChatObject.hasAdminRights(chat) || chat.creator;
        }
        return false;
    }

    public static boolean canEditMessageButtons(
            int currentAccount,
            MessageObject message,
            TLRPC.Chat chat,
            TLRPC.EncryptedChat encryptedChat,
            int chatMode) {
        if (message == null || message.messageOwner == null || message.getId() <= 0) return false;
        if (encryptedChat != null) return false;
        if (chatMode == ChatActivity.MODE_SAVED || chatMode == ChatActivity.MODE_SCHEDULED) return false;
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

    // --- Per-dialog draft management ---

    private static String draftKey(int currentAccount, long dialogId) {
        return currentAccount + ":" + dialogId;
    }

    public static ColgramPostButtonsModel.DraftState getDraft(int currentAccount, long dialogId) {
        ColgramPostButtonsModel.DraftState state = DRAFTS.get(draftKey(currentAccount, dialogId));
        return state != null ? state : new ColgramPostButtonsModel.DraftState(
                ColgramPostButtonsModel.Grid.EMPTY, ColgramPostButtonsModel.PostOptions.DEFAULT);
    }

    public static void setDraft(int currentAccount, long dialogId, ColgramPostButtonsModel.DraftState state) {
        String key = draftKey(currentAccount, dialogId);
        if (state == null || state.grid.isEmpty()) {
            DRAFTS.remove(key);
        } else {
            DRAFTS.put(key, state);
        }
    }

    public static void clearDraft(int currentAccount, long dialogId) {
        String key = draftKey(currentAccount, dialogId);
        DRAFTS.remove(key);
        PENDING_BOT_MEDIA_MARKUP.remove(key);
    }

    public static boolean hasPendingButtons(int currentAccount, long dialogId) {
        ColgramPostButtonsModel.DraftState st = DRAFTS.get(draftKey(currentAccount, dialogId));
        return st != null && !st.grid.isEmpty();
    }

    public static String getDraftBadge(int currentAccount, long dialogId) {
        ColgramPostButtonsModel.DraftState st = DRAFTS.get(draftKey(currentAccount, dialogId));
        return (st == null || st.grid.isEmpty()) ? "" : st.grid.badgeText();
    }

    public static TLRPC.ReplyMarkup takeDraftMarkupForBot(int currentAccount, long dialogId) {
        if (!isBotAccount(currentAccount)) return null;
        ColgramPostButtonsModel.DraftState st = DRAFTS.remove(draftKey(currentAccount, dialogId));
        if (st == null || st.grid.isEmpty()) return null;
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
        TLRPC.ReplyMarkup armed = PENDING_BOT_MEDIA_MARKUP.remove(key);
        if (armed != null) return armed;
        ColgramPostButtonsModel.DraftState draft = DRAFTS.remove(key);
        if (draft != null && !draft.grid.isEmpty()) {
            return toReplyMarkup(draft.grid);
        }
        return null;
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
                        style.icon = spec.iconCustomEmojiId;
                        // Landmine #1 fix: KeyboardButtonStyle.serializeToStream does NOT auto-set FLAG_3!
                        style.flags |= TLObject.FLAG_3;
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

    // --- TLRPC.MessageEntity -> ColgramBotApiPayload.EntitySpec ---

    public static List<ColgramBotApiPayload.EntitySpec> toEntitySpecs(
            int currentAccount, List<TLRPC.MessageEntity> entities) {
        List<ColgramBotApiPayload.EntitySpec> out = new ArrayList<>();
        if (entities == null || entities.isEmpty()) return out;
        for (TLRPC.MessageEntity e : entities) {
            if (e == null || e.length <= 0) continue;
            if (e instanceof TLRPC.TL_messageEntityBold) {
                out.add(ColgramBotApiPayload.EntitySpec.bold(e.offset, e.length));
            } else if (e instanceof TLRPC.TL_messageEntityItalic) {
                out.add(ColgramBotApiPayload.EntitySpec.italic(e.offset, e.length));
            } else if (e instanceof TLRPC.TL_messageEntityUnderline) {
                out.add(ColgramBotApiPayload.EntitySpec.underline(e.offset, e.length));
            } else if (e instanceof TLRPC.TL_messageEntityStrike) {
                out.add(ColgramBotApiPayload.EntitySpec.strikethrough(e.offset, e.length));
            } else if (e instanceof TLRPC.TL_messageEntityCode) {
                out.add(ColgramBotApiPayload.EntitySpec.code(e.offset, e.length));
            } else if (e instanceof TLRPC.TL_messageEntityPre) {
                out.add(ColgramBotApiPayload.EntitySpec.pre(e.offset, e.length, e.language));
            } else if (e instanceof TLRPC.TL_messageEntitySpoiler) {
                out.add(ColgramBotApiPayload.EntitySpec.spoiler(e.offset, e.length));
            } else if (e instanceof TLRPC.TL_messageEntityBlockquote) {
                out.add(ColgramBotApiPayload.EntitySpec.blockquote(e.offset, e.length, e.collapsed));
            } else if (e instanceof TLRPC.TL_messageEntityTextUrl) {
                out.add(ColgramBotApiPayload.EntitySpec.textLink(e.offset, e.length, e.url));
            } else if (e instanceof TLRPC.TL_messageEntityCustomEmoji) {
                long docId = ((TLRPC.TL_messageEntityCustomEmoji) e).document_id;
                if (docId != 0L) {
                    out.add(ColgramBotApiPayload.EntitySpec.customEmoji(e.offset, e.length, docId));
                }
            } else if (e instanceof TLRPC.TL_inputMessageEntityMentionName) {
                TLRPC.TL_inputMessageEntityMentionName mn = (TLRPC.TL_inputMessageEntityMentionName) e;
                long uid = mn.user_id != null ? mn.user_id.user_id : 0L;
                if (uid != 0L) {
                    out.add(ColgramBotApiPayload.EntitySpec.textMention(
                            e.offset, e.length, uid, lookupFirstName(currentAccount, uid)));
                }
            } else if (e instanceof TLRPC.TL_messageEntityMentionName) {
                long uid = ((TLRPC.TL_messageEntityMentionName) e).user_id;
                if (uid != 0L) {
                    out.add(ColgramBotApiPayload.EntitySpec.textMention(
                            e.offset, e.length, uid, lookupFirstName(currentAccount, uid)));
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
        final boolean ru = isRuLocale();
        final String token = ColgramBotApiPayload.extractToken(rawToken);
        if (!ColgramBotApiPayload.isValidBotToken(token)) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, null, "",
                        ru ? "Неверный формат токена от @BotFather" : "Invalid @BotFather token format"));
            }
            return;
        }
        NET_EXEC.execute(() -> {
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
                        ? ColgramPostButtonsStore.saveChannelBot(context, dialogId, rec)
                        : ColgramPostButtonsStore.saveGlobalBot(context, rec);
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
                    long[] candidates = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
                    ColgramBotApiPayload.ApiResponse member = null;
                    for (long cid : candidates) {
                        member = ColgramBotApiClient.getChatMember(token, cid, me.botId, ru);
                        if (member.ok) break;
                    }
                    if (member != null && member.ok) {
                        if (member.hasChannelAdminRight()) {
                            summary = rec.displayHandle() + (ru ? " • Админ ОК" : " • Admin OK");
                        } else if ("administrator".equals(member.memberStatus)) {
                            summary = rec.displayHandle() + (ru ? " • Нет права постинга" : " • Missing post right");
                        } else {
                            summary = rec.displayHandle() + (ru ? " • Не админ канала" : " • Not channel admin");
                        }
                    } else if (member != null && !member.userMessage.isEmpty()) {
                        summary = rec.displayHandle() + " • " + (ru ? "проверьте права в канале" : "check channel rights");
                    }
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
        });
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

        CharSequence[] textBox = new CharSequence[]{safeText};
        ArrayList<TLRPC.MessageEntity> tlEntities = MediaDataController.getInstance(currentAccount)
                .getEntities(textBox, true);
        String finalText = textBox[0] == null ? "" : textBox[0].toString();

        if (isBotAccount(currentAccount)) {
            publishModeA(chat, currentAccount, dialogId, finalText, tlEntities,
                    mediaFile, mediaMimeType, grid, opts, ru, callback);
            return;
        }

        if (chat.chatActivityEnterView != null && chat.chatActivityEnterView.isInScheduleMode()) {
            postDispatchError(callback, false, ru
                    ? "Отложенная отправка через Poster Bot не поддерживается Bot API. Отключите расписание или публикуйте сразу."
                    : "Scheduled posts are not supported via Poster Bot API. Disable scheduling or publish immediately.");
            return;
        }

        ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.resolveEffectiveBot(ctx, dialogId);
        if (bot == null || !bot.hasValidToken()) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, false, true,
                        ru ? "Настройте токен Poster Bot от @BotFather" : "Configure a @BotFather Poster Bot token"));
            }
            return;
        }

        TLRPC.Chat currentChat = chat.getCurrentChat();
        Boolean isChannelHint = currentChat != null ? ChatObject.isChannel(currentChat) : null;
        long[] chatIds = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        long threadId = chat.isTopic ? chat.getTopicId() : 0L;
        int replyToMsgId = chat.getReplyMessage() != null ? chat.getReplyMessage().getId() : 0;
        List<ColgramBotApiPayload.EntitySpec> apiEntities = toEntitySpecs(currentAccount, tlEntities);

        publishModeB(bot.token, chatIds, finalText, apiEntities, mediaFile,
                mediaDisplayName, mediaMimeType, grid, opts, threadId, replyToMsgId, ru, callback);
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

        if (mediaFile != null && mediaFile.isFile() && mediaFile.length() > 0L) {
            armBotPendingMediaMarkup(currentAccount, dialogId, grid);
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

        clearDraft(currentAccount, dialogId);
        if (chat.chatActivityEnterView != null) {
            chat.chatActivityEnterView.colgramUpdatePostButtonsBadge();
        }
        postDispatchSuccess(callback, false, ru ? "Пост отправлен ботом" : "Post sent via bot account");
    }

    private static void publishModeB(
            final String token,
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
        NET_EXEC.execute(() -> {
            try {
                boolean hasMedia = mediaFile != null && mediaFile.isFile() && mediaFile.length() > 0L;
                ColgramBotApiPayload.ApiResponse resp = null;
                for (int i = 0; i < chatIds.length; i++) {
                    long cid = chatIds[i];
                    if (hasMedia) {
                        ColgramBotApiPayload.MediaKind kind = ColgramBotApiPayload.detectMediaKind(
                                mediaDisplayName != null && !mediaDisplayName.isEmpty() ? mediaDisplayName : mediaFile.getName(),
                                mediaMimeType);
                        Map<String, String> fields = ColgramBotApiPayload.buildMediaMultipartFields(
                                cid, kind, text, entities, grid, opts, threadId, replyToMsgId);
                        resp = ColgramBotApiClient.sendMediaMultipart(
                                token, kind, fields, mediaFile, mediaDisplayName, mediaMimeType, ru);
                    } else {
                        String json = ColgramBotApiPayload.buildSendMessageJson(
                                cid, text, entities, grid, opts, threadId, replyToMsgId);
                        resp = ColgramBotApiClient.sendMessageJson(token, json, ru);
                    }
                    if (resp.ok) break;
                    boolean chatNotFound = resp.errorCode == 400
                            && resp.description.toLowerCase(Locale.US).contains("chat not found");
                    if (!chatNotFound) break;
                }
                if (resp != null && resp.ok) {
                    postDispatchSuccess(callback, false, ru
                            ? "Пост опубликован через Poster Bot"
                            : "Post published via Poster Bot");
                } else {
                    String err = (resp != null && !resp.userMessage.isEmpty())
                            ? resp.userMessage
                            : (ru ? "Ошибка публикации" : "Publish failed");
                    postDispatchError(callback, false, err);
                }
            } catch (Throwable t) {
                postDispatchError(callback, false,
                        ColgramBotApiPayload.redactBotToken(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            }
        });
    }

    /**
     * Called synchronously from ChatActivityEnterView.processSendingText when composer draft
     * has attached buttons on a regular user account (Mode B). Returns true only on async handoff;
     * keeps draft intact on pre-flight error or if Bot API publish fails.
     */
    public static boolean sendComposerTextWithPendingButtons(
            final ChatActivity chat,
            final CharSequence rawText,
            final boolean notify,
            final int scheduleDate,
            final Runnable badgeRefresh) {
        if (chat == null || rawText == null) return false;
        final int currentAccount = chat.getCurrentAccount();
        final long dialogId = chat.getDialogId();
        final boolean ru = isRuLocale();
        if (isBotAccount(currentAccount)) return false;

        final ColgramPostButtonsModel.DraftState draft = getDraft(currentAccount, dialogId);
        if (draft.grid.isEmpty()) return false;

        if (scheduleDate != 0 || (chat.chatActivityEnterView != null && chat.chatActivityEnterView.isInScheduleMode())) {
            ColgramUiKit.showNotice(chat, ru
                    ? "Отложенная отправка с кнопками через Poster Bot не поддерживается Bot API. Отключите расписание или снимите кнопки."
                    : "Scheduled posts with Poster Bot buttons are not supported by Bot API.", true);
            return false;
        }

        ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(draft.grid, false, ru);
        if (!vr.valid) {
            ColgramUiKit.showNotice(chat, vr.message, true);
            return false;
        }

        final Context ctx = ApplicationLoader.applicationContext;
        final ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.resolveEffectiveBot(ctx, dialogId);
        if (bot == null || !bot.hasValidToken()) {
            ColgramUiKit.showNotice(chat, ru
                    ? "Настройте токен Poster Bot для отправки кнопок"
                    : "Configure a Poster Bot token first", true);
            ColgramPostButtonsSheet.showForComposer(chat, null);
            return false;
        }

        CharSequence[] textBox = new CharSequence[]{rawText};
        ArrayList<TLRPC.MessageEntity> tlEntities = MediaDataController.getInstance(currentAccount)
                .getEntities(textBox, true);
        final String finalText = textBox[0] == null ? "" : textBox[0].toString();
        if (finalText.trim().isEmpty()) return false;

        TLRPC.Chat currentChat = chat.getCurrentChat();
        Boolean isChannelHint = currentChat != null ? ChatObject.isChannel(currentChat) : null;
        final long[] chatIds = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        final long threadId = chat.isTopic ? chat.getTopicId() : 0L;
        final int replyToMsgId = chat.getReplyMessage() != null ? chat.getReplyMessage().getId() : 0;
        final List<ColgramBotApiPayload.EntitySpec> apiEntities = toEntitySpecs(currentAccount, tlEntities);

        ColgramPostButtonsModel.PostOptions opts = new ColgramPostButtonsModel.PostOptions(
                !notify || draft.options.silent,
                draft.options.disableWebPagePreview,
                draft.options.protectContent,
                draft.options.showCaptionAboveMedia,
                draft.options.hasSpoiler);

        publishModeB(bot.token, chatIds, finalText, apiEntities, null, null, null,
                draft.grid, opts, threadId, replyToMsgId, ru,
                (success, notModified, needBotToken, message) -> {
                    if (success) {
                        clearDraft(currentAccount, dialogId);
                        if (badgeRefresh != null) badgeRefresh.run();
                        ColgramUiKit.showNotice(chat, message, false);
                    } else {
                        // Keep draft grid intact and restore text if field is empty so nothing is lost.
                        chat.colgramRestoreDraftTextIfEmpty(rawText);
                        if (badgeRefresh != null) badgeRefresh.run();
                        ColgramUiKit.showNotice(chat, message, true);
                    }
                });
        return true;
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
        ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.resolveEffectiveBot(ctx, dialogId);
        if (bot == null || !bot.hasValidToken()) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, false, true,
                        ru ? "Настройте токен Poster Bot для редактирования кнопок"
                                : "Configure a Poster Bot token to edit buttons"));
            }
            return;
        }

        TLRPC.Chat currentChat = chat.getCurrentChat();
        Boolean isChannelHint = currentChat != null ? ChatObject.isChannel(currentChat) : null;
        final long[] chatIds = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        NET_EXEC.execute(() -> {
            try {
                ColgramBotApiPayload.ApiResponse resp = null;
                for (long cid : chatIds) {
                    String json = ColgramBotApiPayload.buildEditReplyMarkupJson(cid, messageId, grid);
                    resp = ColgramBotApiClient.editMessageReplyMarkup(bot.token, json, ru);
                    if (resp.ok || resp.notModified) break;
                    boolean chatNotFound = resp.errorCode == 400
                            && resp.description.toLowerCase(Locale.US).contains("chat not found");
                    if (!chatNotFound) break;
                }
                if (resp != null && (resp.ok || resp.notModified)) {
                    final boolean notMod = resp.notModified;
                    final TLRPC.TL_replyInlineMarkup localMarkup = clearing ? null : toReplyMarkup(grid);
                    MAIN_HANDLER.post(() -> {
                        applyLocalMarkupUpdate(currentAccount, dialogId, messageObject, localMarkup);
                        if (callback != null) {
                            callback.onComplete(true, notMod, false,
                                    notMod ? (ru ? "Кнопки уже актуальны" : "Buttons unchanged")
                                            : (clearing ? (ru ? "Кнопки удалены" : "Buttons cleared")
                                                    : (ru ? "Кнопки обновлены" : "Buttons updated")));
                        }
                    });
                } else {
                    String err = (resp != null && !resp.userMessage.isEmpty())
                            ? resp.userMessage
                            : (ru ? "Не удалось обновить кнопки" : "Failed to update buttons");
                    postDispatchError(callback, false, err);
                }
            } catch (Throwable t) {
                postDispatchError(callback, false,
                        ColgramBotApiPayload.redactBotToken(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            }
        });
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

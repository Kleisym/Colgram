package org.colgram.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM Telegram Bot API 9.4+ JSON & RFC 7578 multipart payload builder,
 * response/error mapper, token validator/extractor, and token redactor.
 *
 * Zero org.json and zero android.* dependencies.
 */
public final class ColgramBotApiPayload {

    public static final long MAX_BOT_API_PHOTO_BYTES = 10L * 1024L * 1024L;
    public static final long MAX_BOT_API_FILE_BYTES = 50L * 1024L * 1024L;
    public static final String API_ORIGIN = "https://api.telegram.org";

    private static final Pattern TOKEN_EXACT_PATTERN =
            Pattern.compile("^\\d{5,16}:[A-Za-z0-9_-]{20,80}$");
    private static final Pattern TOKEN_EXTRACT_PATTERN =
            Pattern.compile("(?:bot)?(\\d{5,16}:[A-Za-z0-9_-]{20,80})");
    private static final Pattern TOKEN_URL_REDACT_PATTERN =
            Pattern.compile("bot\\d+:[A-Za-z0-9_-]+");
    private static final Pattern TOKEN_BARE_REDACT_PATTERN =
            Pattern.compile("\\b\\d{5,16}:[A-Za-z0-9_-]{20,80}\\b");
    private static final Pattern METHOD_NAME_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]{1,64}$");
    private static final SecureRandom RNG = new SecureRandom();

    private ColgramBotApiPayload() {}

    public enum MediaKind {
        NONE("", "", 0L, false),
        PHOTO("sendPhoto", "photo", MAX_BOT_API_PHOTO_BYTES, true),
        VIDEO("sendVideo", "video", MAX_BOT_API_FILE_BYTES, true),
        ANIMATION("sendAnimation", "animation", MAX_BOT_API_FILE_BYTES, true),
        AUDIO("sendAudio", "audio", MAX_BOT_API_FILE_BYTES, false),
        DOCUMENT("sendDocument", "document", MAX_BOT_API_FILE_BYTES, false);

        public final String methodName;
        public final String fieldName;
        public final long maxSizeBytes;
        public final boolean supportsSpoiler;

        MediaKind(String methodName, String fieldName, long maxSizeBytes, boolean supportsSpoiler) {
            this.methodName = methodName;
            this.fieldName = fieldName;
            this.maxSizeBytes = maxSizeBytes;
            this.supportsSpoiler = supportsSpoiler;
        }
    }

    public static final class EntitySpec {
        public final String type;
        public final int offset;
        public final int length;
        public final String url;
        public final String language;
        public final String customEmojiId;
        public final long userId;
        public final String userFirstName;

        public EntitySpec(String type, int offset, int length,
                          String url, String language, String customEmojiId,
                          long userId, String userFirstName) {
            this.type = type == null ? "" : type;
            this.offset = Math.max(0, offset);
            this.length = Math.max(0, length);
            this.url = url;
            this.language = language;
            this.customEmojiId = customEmojiId;
            this.userId = userId;
            this.userFirstName = (userFirstName == null || userFirstName.isEmpty()) ? "User" : userFirstName;
        }

        public static EntitySpec bold(int offset, int length) {
            return new EntitySpec("bold", offset, length, null, null, null, 0L, null);
        }

        public static EntitySpec italic(int offset, int length) {
            return new EntitySpec("italic", offset, length, null, null, null, 0L, null);
        }

        public static EntitySpec underline(int offset, int length) {
            return new EntitySpec("underline", offset, length, null, null, null, 0L, null);
        }

        public static EntitySpec strikethrough(int offset, int length) {
            return new EntitySpec("strikethrough", offset, length, null, null, null, 0L, null);
        }

        public static EntitySpec code(int offset, int length) {
            return new EntitySpec("code", offset, length, null, null, null, 0L, null);
        }

        public static EntitySpec pre(int offset, int length, String language) {
            return new EntitySpec("pre", offset, length, null, language, null, 0L, null);
        }

        public static EntitySpec spoiler(int offset, int length) {
            return new EntitySpec("spoiler", offset, length, null, null, null, 0L, null);
        }

        public static EntitySpec blockquote(int offset, int length, boolean expandable) {
            return new EntitySpec(
                    expandable ? "expandable_blockquote" : "blockquote",
                    offset, length, null, null, null, 0L, null);
        }

        public static EntitySpec textLink(int offset, int length, String url) {
            return new EntitySpec("text_link", offset, length, url, null, null, 0L, null);
        }

        public static EntitySpec customEmoji(int offset, int length, long documentId) {
            return new EntitySpec("custom_emoji", offset, length, null, null,
                    Long.toString(documentId), 0L, null);
        }

        public static EntitySpec textMention(int offset, int length, long userId, String firstName) {
            return new EntitySpec("text_mention", offset, length, null, null, null, userId, firstName);
        }
    }

    public static final class ApiResponse {
        public final int httpCode;
        public final boolean ok;
        public final int errorCode;
        public final String description;
        public final int retryAfterSec;
        public final boolean notModified;
        public final String userMessage;
        public final int messageId;
        public final long botId;
        public final String botUsername;
        public final String botFirstName;
        public final String memberStatus;
        public final boolean canPostMessages;
        public final boolean canEditMessages;

        ApiResponse(int httpCode, boolean ok, int errorCode, String description,
                    int retryAfterSec, boolean notModified, String userMessage,
                    int messageId, long botId, String botUsername, String botFirstName,
                    String memberStatus, boolean canPostMessages, boolean canEditMessages) {
            this.httpCode = httpCode;
            this.ok = ok;
            this.errorCode = errorCode;
            this.description = description == null ? "" : description;
            this.retryAfterSec = retryAfterSec;
            this.notModified = notModified;
            this.userMessage = userMessage == null ? "" : userMessage;
            this.messageId = messageId;
            this.botId = botId;
            this.botUsername = botUsername == null ? "" : botUsername;
            this.botFirstName = botFirstName == null ? "" : botFirstName;
            this.memberStatus = memberStatus == null ? "" : memberStatus;
            this.canPostMessages = canPostMessages;
            this.canEditMessages = canEditMessages;
        }

        public boolean hasChannelAdminRight() {
            return "creator".equals(memberStatus)
                    || ("administrator".equals(memberStatus) && (canPostMessages || canEditMessages));
        }

        public boolean canPostInChat(boolean isBroadcastChannel) {
            if (isBroadcastChannel) {
                return "creator".equals(memberStatus)
                        || ("administrator".equals(memberStatus) && canPostMessages);
            }
            return "creator".equals(memberStatus)
                    || "administrator".equals(memberStatus)
                    || "member".equals(memberStatus);
        }

        public boolean canEditInChat(boolean isBroadcastChannel) {
            if (isBroadcastChannel) {
                return "creator".equals(memberStatus)
                        || ("administrator".equals(memberStatus) && canEditMessages);
            }
            return "creator".equals(memberStatus)
                    || "administrator".equals(memberStatus)
                    || "member".equals(memberStatus);
        }
    }

    // --- Token validation, extraction & redaction ---

    public static boolean isValidBotToken(String raw) {
        if (raw == null) return false;
        return TOKEN_EXACT_PATTERN.matcher(raw.trim()).matches();
    }

    public static String extractToken(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (TOKEN_EXACT_PATTERN.matcher(trimmed).matches()) {
            return trimmed;
        }
        Matcher m = TOKEN_EXTRACT_PATTERN.matcher(trimmed);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    public static String redactBotToken(String input) {
        if (input == null || input.isEmpty()) return "";
        String pass1 = TOKEN_URL_REDACT_PATTERN.matcher(input).replaceAll("bot<REDACTED>");
        return TOKEN_BARE_REDACT_PATTERN.matcher(pass1).replaceAll("<TOKEN_REDACTED>");
    }

    public static String buildMethodUrl(String token, String method) {
        String cleanToken = token == null ? "" : token.trim();
        if (!isValidBotToken(cleanToken)) {
            throw new IllegalArgumentException("Invalid Bot API token format");
        }
        if (method == null || !METHOD_NAME_PATTERN.matcher(method).matches()) {
            throw new IllegalArgumentException("Invalid Bot API method");
        }
        return API_ORIGIN + "/bot" + cleanToken + "/" + method;
    }

    // --- Bot API 9.4+ InlineKeyboardMarkup & entities JSON builders ---

    public static String buildReplyMarkupJson(ColgramPostButtonsModel.Grid grid) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"inline_keyboard\":");
        appendInlineKeyboardRowsJson(sb, grid);
        sb.append('}');
        return sb.toString();
    }

    private static void appendInlineKeyboardRowsJson(StringBuilder sb, ColgramPostButtonsModel.Grid grid) {
        sb.append('[');
        if (grid != null && !grid.isEmpty()) {
            for (int r = 0; r < grid.rows.size(); r++) {
                if (r > 0) sb.append(',');
                ColgramPostButtonsModel.RowSpec row = grid.rows.get(r);
                sb.append('[');
                for (int c = 0; c < row.buttons.size(); c++) {
                    if (c > 0) sb.append(',');
                    appendInlineButtonJson(sb, row.buttons.get(c));
                }
                sb.append(']');
            }
        }
        sb.append(']');
    }

    private static void appendInlineButtonJson(StringBuilder sb, ColgramPostButtonsModel.ButtonSpec btn) {
        sb.append("{\"text\":");
        ColgramPostButtonsModel.appendJsonString(sb, btn.text.trim());
        switch (btn.type) {
            case URL:
                sb.append(",\"url\":");
                ColgramPostButtonsModel.appendJsonString(sb, ColgramPostButtonsModel.normalizeButtonUrl(btn.value));
                break;
            case COPY_TEXT:
                sb.append(",\"copy_text\":{\"text\":");
                ColgramPostButtonsModel.appendJsonString(sb, btn.value);
                sb.append('}');
                break;
            case WEB_APP:
                sb.append(",\"web_app\":{\"url\":");
                ColgramPostButtonsModel.appendJsonString(sb, ColgramPostButtonsModel.normalizeWebAppUrl(btn.value));
                sb.append('}');
                break;
            case CALLBACK:
                sb.append(",\"callback_data\":");
                ColgramPostButtonsModel.appendJsonString(sb, btn.value);
                break;
            case SWITCH_INLINE:
                sb.append(",\"switch_inline_query\":");
                ColgramPostButtonsModel.appendJsonString(sb, btn.value);
                break;
            case SWITCH_INLINE_CURRENT:
                sb.append(",\"switch_inline_query_current_chat\":");
                ColgramPostButtonsModel.appendJsonString(sb, btn.value);
                break;
        }
        if (btn.style != null && btn.style != ColgramPostButtonsModel.ButtonStyle.DEFAULT) {
            sb.append(",\"style\":");
            ColgramPostButtonsModel.appendJsonString(sb, btn.style.jsonName);
        }
        if (btn.iconCustomEmojiId != 0L) {
            sb.append(",\"icon_custom_emoji_id\":");
            ColgramPostButtonsModel.appendJsonString(sb, Long.toString(btn.iconCustomEmojiId));
        }
        sb.append('}');
    }

    public static boolean hasCustomEmojiEntities(List<EntitySpec> entities) {
        if (entities == null || entities.isEmpty()) return false;
        for (EntitySpec e : entities) {
            if (e != null && e.length > 0 && "custom_emoji".equals(e.type)
                    && e.customEmojiId != null && !e.customEmojiId.trim().isEmpty()
                    && !"0".equals(e.customEmojiId.trim())) {
                return true;
            }
        }
        return false;
    }

    public static List<EntitySpec> withoutCustomEmojiEntities(List<EntitySpec> entities) {
        if (entities == null || entities.isEmpty()) {
            return Collections.emptyList();
        }
        List<EntitySpec> filtered = new ArrayList<>(entities.size());
        for (EntitySpec e : entities) {
            if (e == null || "custom_emoji".equals(e.type)) {
                continue;
            }
            filtered.add(e);
        }
        return Collections.unmodifiableList(filtered);
    }

    public static String buildEntitiesJson(List<EntitySpec> entities) {
        if (entities == null || entities.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder(entities.size() * 48);
        sb.append('[');
        boolean first = true;
        for (EntitySpec e : entities) {
            if (e == null || e.type.isEmpty() || e.offset < 0 || e.length <= 0) continue;
            if ("text_link".equals(e.type) && (e.url == null || e.url.trim().isEmpty())) continue;
            if ("custom_emoji".equals(e.type) && (e.customEmojiId == null || e.customEmojiId.trim().isEmpty() || "0".equals(e.customEmojiId.trim()))) continue;
            if ("text_mention".equals(e.type) && e.userId == 0L) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"type\":");
            ColgramPostButtonsModel.appendJsonString(sb, e.type);
            sb.append(",\"offset\":").append(e.offset);
            sb.append(",\"length\":").append(e.length);
            if ("text_link".equals(e.type)) {
                sb.append(",\"url\":");
                ColgramPostButtonsModel.appendJsonString(sb, e.url);
            } else if ("pre".equals(e.type) && e.language != null && !e.language.isEmpty()) {
                sb.append(",\"language\":");
                ColgramPostButtonsModel.appendJsonString(sb, e.language);
            } else if ("custom_emoji".equals(e.type)) {
                sb.append(",\"custom_emoji_id\":");
                ColgramPostButtonsModel.appendJsonString(sb, e.customEmojiId);
            } else if ("text_mention".equals(e.type)) {
                sb.append(",\"user\":{\"id\":").append(e.userId)
                        .append(",\"is_bot\":false,\"first_name\":");
                ColgramPostButtonsModel.appendJsonString(sb, e.userFirstName);
                sb.append('}');
            }
            sb.append('}');
        }
        sb.append(']');
        return first ? "[]" : sb.toString();
    }

    public static String buildSendMessageJson(
            long chatId,
            String text,
            List<EntitySpec> entities,
            ColgramPostButtonsModel.Grid grid,
            ColgramPostButtonsModel.PostOptions options,
            long messageThreadId,
            int replyToMessageId) {
        ColgramPostButtonsModel.PostOptions opts =
                options == null ? ColgramPostButtonsModel.PostOptions.DEFAULT : options;
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"chat_id\":").append(chatId);
        sb.append(",\"text\":");
        ColgramPostButtonsModel.appendJsonString(sb, text == null ? "" : text);
        String entitiesJson = buildEntitiesJson(entities);
        if (!"[]".equals(entitiesJson)) {
            sb.append(",\"entities\":").append(entitiesJson);
        }
        if (grid != null && !grid.isEmpty()) {
            sb.append(",\"reply_markup\":").append(buildReplyMarkupJson(grid));
        }
        if (opts.silent) {
            sb.append(",\"disable_notification\":true");
        }
        if (opts.disableWebPagePreview) {
            sb.append(",\"link_preview_options\":{\"is_disabled\":true}");
        }
        if (opts.protectContent) {
            sb.append(",\"protect_content\":true");
        }
        if (messageThreadId > 1L) {
            sb.append(",\"message_thread_id\":").append(messageThreadId);
        }
        if (replyToMessageId > 0) {
            sb.append(",\"reply_parameters\":{\"message_id\":").append(replyToMessageId)
                    .append(",\"allow_sending_without_reply\":true}");
        }
        sb.append('}');
        return sb.toString();
    }

    public static String buildEditReplyMarkupJson(long chatId, int messageId, ColgramPostButtonsModel.Grid grid) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"chat_id\":").append(chatId);
        sb.append(",\"message_id\":").append(messageId);
        sb.append(",\"reply_markup\":").append(buildReplyMarkupJson(grid));
        sb.append('}');
        return sb.toString();
    }

    public static String buildGetChatMemberJson(long chatId, long userId) {
        return "{\"chat_id\":" + chatId + ",\"user_id\":" + userId + "}";
    }

    public static MediaKind detectMediaKind(String fileName, String mimeType) {
        String mime = mimeType == null ? "" : mimeType.trim().toLowerCase(Locale.US);
        String name = fileName == null ? "" : fileName.trim().toLowerCase(Locale.US);
        if ("image/gif".equals(mime) || name.endsWith(".gif")) {
            return MediaKind.ANIMATION;
        }
        if (mime.startsWith("image/") || name.endsWith(".jpg") || name.endsWith(".jpeg")
                || name.endsWith(".png") || name.endsWith(".webp")) {
            return MediaKind.PHOTO;
        }
        if (mime.startsWith("video/") || name.endsWith(".mp4") || name.endsWith(".mov")
                || name.endsWith(".mkv") || name.endsWith(".webm") || name.endsWith(".m4v")) {
            return MediaKind.VIDEO;
        }
        if (mime.startsWith("audio/") || name.endsWith(".mp3") || name.endsWith(".m4a")
                || name.endsWith(".ogg") || name.endsWith(".oga") || name.endsWith(".flac")
                || name.endsWith(".wav") || name.endsWith(".opus")) {
            return MediaKind.AUDIO;
        }
        return MediaKind.DOCUMENT;
    }

    public static Map<String, String> buildMediaMultipartFields(
            long chatId,
            MediaKind kind,
            String caption,
            List<EntitySpec> captionEntities,
            ColgramPostButtonsModel.Grid grid,
            ColgramPostButtonsModel.PostOptions options,
            long messageThreadId,
            int replyToMessageId) {
        ColgramPostButtonsModel.PostOptions opts =
                options == null ? ColgramPostButtonsModel.PostOptions.DEFAULT : options;
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("chat_id", Long.toString(chatId));
        if (caption != null && !caption.isEmpty()) {
            fields.put("caption", caption);
            String ceJson = buildEntitiesJson(captionEntities);
            if (!"[]".equals(ceJson)) {
                fields.put("caption_entities", ceJson);
            }
        }
        if (grid != null && !grid.isEmpty()) {
            fields.put("reply_markup", buildReplyMarkupJson(grid));
        }
        if (opts.silent) {
            fields.put("disable_notification", "true");
        }
        if (opts.protectContent) {
            fields.put("protect_content", "true");
        }
        if (opts.showCaptionAboveMedia && caption != null && !caption.isEmpty()) {
            fields.put("show_caption_above_media", "true");
        }
        if (opts.hasSpoiler && kind != null && kind.supportsSpoiler) {
            fields.put("has_spoiler", "true");
        }
        if (messageThreadId > 1L) {
            fields.put("message_thread_id", Long.toString(messageThreadId));
        }
        if (replyToMessageId > 0) {
            fields.put("reply_parameters",
                    "{\"message_id\":" + replyToMessageId + ",\"allow_sending_without_reply\":true}");
        }
        return Collections.unmodifiableMap(fields);
    }

    // --- Streaming RFC 7578 multipart helpers ---

    public static String newMultipartBoundary() {
        byte[] rnd = new byte[12];
        RNG.nextBytes(rnd);
        StringBuilder sb = new StringBuilder(34);
        sb.append("----ColgramBot");
        for (byte b : rnd) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public static String sanitizeDispositionToken(String value, String fallback) {
        if (value == null || value.trim().isEmpty()) return fallback;
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '"' || c == '\\' || c < 0x20) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String res = sb.toString().trim();
        return res.isEmpty() ? fallback : res;
    }

    public static byte[] buildTextFieldPart(String boundary, String name, String value) {
        String safeName = sanitizeDispositionToken(name, "field");
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + safeName + "\"\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + (value == null ? "" : value) + "\r\n";
        return part.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] buildFilePartHeader(String boundary, String fieldName, String fileName, String contentType) {
        String safeField = sanitizeDispositionToken(fieldName, "document");
        String safeFile = sanitizeDispositionToken(fileName, "media.bin");
        String safeMime = sanitizeDispositionToken(contentType, "application/octet-stream");
        String hdr = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + safeField + "\"; filename=\"" + safeFile + "\"\r\n"
                + "Content-Type: " + safeMime + "\r\n\r\n";
        return hdr.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] buildMultipartFooter(String boundary) {
        return ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    public static void writeMultipartBody(
            OutputStream out,
            String boundary,
            Map<String, String> fields,
            String fileField,
            String fileName,
            String contentType,
            InputStream fileStream) throws IOException {
        if (fields != null) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                out.write(buildTextFieldPart(boundary, e.getKey(), e.getValue()));
            }
        }
        if (fileStream != null && fileField != null && !fileField.isEmpty()) {
            out.write(buildFilePartHeader(boundary, fileField, fileName, contentType));
            byte[] buf = new byte[65536];
            int n;
            while ((n = fileStream.read(buf)) != -1) {
                if (n > 0) out.write(buf, 0, n);
            }
            out.write(buildMultipartFooter(boundary));
        } else {
            out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.flush();
    }

    // --- Bot API response & error parser ---

    public static ApiResponse parseResponse(int httpCode, String rawBody, boolean ru) {
        String safeBody = redactBotToken(rawBody == null ? "" : rawBody.trim());
        boolean ok = false;
        int errorCode = httpCode;
        String desc = "";
        int retryAfter = 0;
        int messageId = 0;
        long botId = 0L;
        String botUsername = "";
        String botFirstName = "";
        String memberStatus = "";
        boolean canPost = false;
        boolean canEdit = false;

        try {
            Object parsed = ColgramPostButtonsModel.MiniJson.parse(safeBody);
            if (parsed instanceof Map) {
                Map<?, ?> root = (Map<?, ?>) parsed;
                ok = ColgramPostButtonsModel.asBool(root.get("ok"));
                errorCode = ColgramPostButtonsModel.asInt(root.get("error_code"), httpCode);
                desc = redactBotToken(ColgramPostButtonsModel.asString(root.get("description")));
                Object paramsObj = root.get("parameters");
                if (paramsObj instanceof Map) {
                    retryAfter = ColgramPostButtonsModel.asInt(((Map<?, ?>) paramsObj).get("retry_after"), 0);
                }
                Object resObj = root.get("result");
                if (resObj instanceof Map) {
                    Map<?, ?> res = (Map<?, ?>) resObj;
                    messageId = ColgramPostButtonsModel.asInt(res.get("message_id"), 0);
                    botId = ColgramPostButtonsModel.asLong(res.get("id"), 0L);
                    botUsername = ColgramPostButtonsModel.asString(res.get("username"));
                    botFirstName = ColgramPostButtonsModel.asString(res.get("first_name"));
                    memberStatus = ColgramPostButtonsModel.asString(res.get("status")).toLowerCase(Locale.US);
                    canPost = ColgramPostButtonsModel.asBool(res.get("can_post_messages"));
                    canEdit = ColgramPostButtonsModel.asBool(res.get("can_edit_messages"));
                }
            }
        } catch (Throwable ignored) {
            if (desc.isEmpty()) {
                desc = safeBody.length() > 160 ? safeBody.substring(0, 160) : safeBody;
            }
        }

        boolean notModified = !ok && errorCode == 400
                && desc.toLowerCase(Locale.US).contains("message is not modified");
        String userMessage = ok ? "" : mapUserError(httpCode, errorCode, desc, retryAfter, notModified, ru);
        return new ApiResponse(
                httpCode, ok, errorCode, desc, retryAfter, notModified, userMessage,
                messageId, botId, botUsername, botFirstName, memberStatus, canPost, canEdit);
    }

    private static boolean isCustomEmojiDesc(String lower) {
        if (lower == null || lower.isEmpty()) return false;
        return lower.contains("custom emoji")
                || lower.contains("custom_emoji_invalid")
                || lower.contains("custom_emoji")
                || lower.contains("icon_custom_emoji_id")
                || lower.contains("button_icon_invalid")
                || lower.contains("button_icon")
                || (lower.contains("emoji") && (lower.contains("not enough rights")
                        || lower.contains("premium")
                        || lower.contains("forbidden")));
    }

    public static boolean isButtonIconSpecificEmojiError(ApiResponse resp) {
        if (resp == null || resp.ok) return false;
        int code = resp.errorCode > 0 ? resp.errorCode : resp.httpCode;
        if (code != 400) return false;
        String lower = (resp.description == null ? "" : resp.description).toLowerCase(Locale.US);
        return lower.contains("icon_custom_emoji_id")
                || lower.contains("button_icon")
                || lower.contains("button_custom_emoji")
                || ((lower.contains("button") || lower.contains("inline keyboard")) && lower.contains("emoji"));
    }

    public static boolean isCustomEmojiRejectedError(ApiResponse resp) {
        if (resp == null || resp.ok) return false;
        int code = resp.errorCode > 0 ? resp.errorCode : resp.httpCode;
        if (code != 400) return false;
        String lower = (resp.description == null ? "" : resp.description).toLowerCase(Locale.US);
        return isCustomEmojiDesc(lower);
    }

    public static boolean isChatUnavailableForDirectBotError(ApiResponse resp) {
        if (resp == null || resp.ok) return false;
        int code = resp.errorCode > 0 ? resp.errorCode : resp.httpCode;
        String lower = (resp.description == null ? "" : resp.description).toLowerCase(Locale.US);
        if (code == 403) {
            return lower.contains("not a member")
                    || lower.contains("kicked")
                    || lower.contains("forbidden")
                    || lower.contains("rights");
        }
        if (code == 400) {
            return lower.contains("chat not found")
                    || lower.contains("not enough rights")
                    || lower.contains("need administrator rights")
                    || lower.contains("chat_write_forbidden")
                    || lower.contains("chat_admin_required")
                    || lower.contains("have no rights")
                    || lower.contains("not a member");
        }
        return false;
    }

    public static boolean isBotDmNotStartedError(ApiResponse resp) {
        if (resp == null || resp.ok) return false;
        int code = resp.errorCode > 0 ? resp.errorCode : resp.httpCode;
        String lower = (resp.description == null ? "" : resp.description).toLowerCase(Locale.US);
        if (code == 403) {
            return lower.contains("bot can't initiate")
                    || lower.contains("blocked by the user")
                    || lower.contains("forbidden");
        }
        if (code == 400) {
            return lower.contains("chat not found")
                    || lower.contains("peer_id_invalid")
                    || lower.contains("user not found");
        }
        return false;
    }

    public static String formatErrorForBot(ApiResponse resp, String botHandle, boolean ru) {
        if (resp == null) {
            return ru ? "Ошибка Bot API" : "Bot API error";
        }
        return mapUserError(resp.httpCode, resp.errorCode, resp.description,
                resp.retryAfterSec, resp.notModified, botHandle, ru);
    }

    public static String mapUserError(int httpCode, int errorCode, String desc,
                                      int retryAfterSec, boolean notModified, boolean ru) {
        return mapUserError(httpCode, errorCode, desc, retryAfterSec, notModified, null, ru);
    }

    public static String mapUserError(int httpCode, int errorCode, String desc,
                                      int retryAfterSec, boolean notModified,
                                      String botHandle, boolean ru) {
        String safeDesc = redactBotToken(desc == null ? "" : desc);
        String lower = safeDesc.toLowerCase(Locale.US);
        String cleanHandle = botHandle == null ? "" : botHandle.trim();
        if (!cleanHandle.isEmpty() && !cleanHandle.startsWith("@") && !cleanHandle.contains(" ")) {
            cleanHandle = "@" + cleanHandle;
        }
        String botSuffixRu = cleanHandle.isEmpty() ? "бота" : ("бота " + cleanHandle);
        String botSuffixEn = cleanHandle.isEmpty() ? "the bot" : cleanHandle;

        if (notModified) {
            return ru ? "Кнопки уже актуальны (изменений нет)" : "Buttons are already up to date";
        }
        int code = errorCode > 0 ? errorCode : httpCode;
        if (code == 401 || (code == 404 && lower.contains("not found"))) {
            return ru
                    ? "Неверный или отозванный токен бота. Проверьте токен от @BotFather."
                    : "Invalid or revoked bot token. Check your @BotFather token.";
        }
        if (code == 403) {
            if (lower.contains("initiate conversation") || lower.contains("blocked by the user")) {
                return ru
                        ? "Откройте ЛС с " + botSuffixRu + " и нажмите Start (или разблокируйте бота)."
                        : "Open PM with " + botSuffixEn + " and tap Start (or unblock the bot).";
            }
            if (lower.contains("not a member") || lower.contains("kicked") || lower.contains("rights")
                    || lower.contains("enough rights")) {
                return ru
                        ? "Добавьте " + botSuffixRu + " в администраторы канала/чата с правом публикации."
                        : "Add " + botSuffixEn + " as an administrator with post permissions.";
            }
            return ru
                    ? "Доступ запрещён (403): добавьте " + botSuffixRu + " в администраторы или нажмите Start в ЛС."
                    : "Forbidden (403): add " + botSuffixEn + " as administrator or tap Start in PM.";
        }
        if (code == 429 || retryAfterSec > 0) {
            int sec = Math.max(1, retryAfterSec);
            return ru
                    ? "Слишком много запросов (429). Повторите через " + sec + " сек."
                    : "Rate limited (429). Retry after " + sec + "s.";
        }
        if (code == 400) {
            if (lower.contains("message can't be edited")) {
                return ru
                        ? "Нельзя изменить кнопки: сообщение должно быть опубликовано этим же ботом (или прошло более 48 часов)."
                        : "Cannot edit buttons: message must have been posted by this same bot (or is older than 48h).";
            }
            if (isCustomEmojiDesc(lower)) {
                return ru
                        ? "Custom Emoji (в тексте или на кнопках) разрешён только для ботов с Fragment-аукционом или владельцев Premium."
                        : "Custom emoji (in text or buttons) requires a Fragment-upgraded bot or Premium owner.";
            }
            if (lower.contains("need administrator rights")
                    || lower.contains("not enough rights")
                    || lower.contains("chat_write_forbidden")
                    || lower.contains("chat_admin_required")
                    || lower.contains("have no rights")
                    || lower.contains("not a member")
                    || lower.contains("kicked")
                    || lower.contains("rights")) {
                return ru
                        ? "Недостаточно прав у " + botSuffixRu + ": добавьте бота администратором с правом отправки сообщений."
                        : "Missing permissions for " + botSuffixEn + ": grant administrator post rights.";
            }
            if (lower.contains("chat not found") || lower.contains("peer_id_invalid")) {
                return ru
                        ? "Чат не найден для " + botSuffixRu + ": добавьте бота в канал/группу или нажмите Start в ЛС."
                        : "Chat not found by " + botSuffixEn + ": add the bot to the channel/group or tap Start in PM.";
            }
            if (lower.contains("message thread not found")) {
                return ru
                        ? "Топик форума не найден ботом. Попробуйте отправить в основной чат или другой топик."
                        : "Forum topic not found by bot. Try posting in General or another topic.";
            }
            if (lower.contains("button_") || lower.contains("wrong http url") || lower.contains("inline keyboard")) {
                return ru
                        ? "Некорректные параметры кнопки: " + safeDesc
                        : "Invalid inline button parameters: " + safeDesc;
            }
        }
        if (safeDesc.isEmpty()) {
            return ru ? "Ошибка Bot API (HTTP " + code + ")" : "Bot API error (HTTP " + code + ")";
        }
        return ru
                ? "Ошибка Bot API (" + code + "): " + safeDesc
                : "Bot API error (" + code + "): " + safeDesc;
    }
}

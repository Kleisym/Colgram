package org.colgram.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM formatter for AyuGram-style replies to locally preserved deleted messages.
 *
 * Since Telegram's server silently strips {@code reply_to_msg_id} when the referenced message
 * has already been deleted remotely, this policy composes an outgoing message whose prefix is a
 * native {@code TL_messageEntityBlockquote} containing:
 *   1) Author display name styled bold and linked to their profile ({@code MentionName} when an
 *      {@code InputUser} with {@code access_hash} is available, otherwise {@code https://t.me/<username>}
 *      or {@code tg://user?id=<id>}).
 *   2) Original deleted message text (or localized media label + caption), safely truncated on
 *      UTF-16 surrogate boundaries so surrogate pairs / custom emoji never tear.
 *   3) Newline + the user's own reply text, with every user formatting/custom-emoji entity offset
 *      shifted by the exact UTF-16 code-unit length of the prepended quote prefix.
 *
 * Zero Android or Telegram imports so all UTF-16 / surrogate / entity math runs directly in host JVM tests.
 */
public final class ColgramDeletedReplyPolicy {

    public static final int ENTITY_BOLD = 1;
    public static final int ENTITY_BLOCKQUOTE = 2;
    public static final int ENTITY_MENTION_NAME = 3;
    public static final int ENTITY_TEXT_URL = 4;

    public static final int MAX_TEXT_UTF16_LEN = 4096;
    public static final int MAX_CAPTION_UTF16_LEN = 1024;
    public static final int COLLAPSE_QUOTE_CHAR_THRESHOLD = 240;
    public static final int COLLAPSE_QUOTE_LINE_THRESHOLD = 4;

    public static final String REPLY_BAR_DELETED_SUBTITLE = "Ответ на удалённое сообщение";
    public static final String FALLBACK_DELETED_AUTHOR = "Удалённый аккаунт";
    public static final String FALLBACK_DELETED_BODY = "[Удалённое сообщение]";

    private ColgramDeletedReplyPolicy() {}

    public static final class InputEntitySpan {
        public final int index;
        public final int offset;
        public final int length;

        public InputEntitySpan(int index, int offset, int length) {
            this.index = index;
            this.offset = offset;
            this.length = length;
        }
    }

    public static final class EntitySpec {
        public final int kind;
        public final int offset;
        public final int length;
        public final long userId;
        public final String url;
        public final boolean collapsed;
        public final int sourceUserEntityIndex;

        public EntitySpec(
                int kind,
                int offset,
                int length,
                long userId,
                String url,
                boolean collapsed,
                int sourceUserEntityIndex) {
            this.kind = kind;
            this.offset = offset;
            this.length = length;
            this.userId = userId;
            this.url = url;
            this.collapsed = collapsed;
            this.sourceUserEntityIndex = sourceUserEntityIndex;
        }
    }

    public static final class ComposedReply {
        public final String fullText;
        public final String quoteBlock;
        public final int prefixUtf16Length;
        public final List<EntitySpec> generatedEntities;
        public final List<InputEntitySpan> shiftedUserEntities;

        ComposedReply(
                String fullText,
                String quoteBlock,
                int prefixUtf16Length,
                List<EntitySpec> generatedEntities,
                List<InputEntitySpan> shiftedUserEntities) {
            this.fullText = fullText;
            this.quoteBlock = quoteBlock;
            this.prefixUtf16Length = prefixUtf16Length;
            this.generatedEntities = Collections.unmodifiableList(generatedEntities);
            this.shiftedUserEntities = Collections.unmodifiableList(shiftedUserEntities);
        }
    }

    public static String formatReplyBarTitle(String authorName) {
        String clean = authorName == null ? "" : authorName.trim();
        if (clean.isEmpty()) {
            return "\uD83D\uDDD1 " + REPLY_BAR_DELETED_SUBTITLE;
        }
        return "\uD83D\uDDD1 " + REPLY_BAR_DELETED_SUBTITLE + " · " + clean;
    }

    /**
     * Strips a leading blockquote prefix (e.g. from a prior Colgram deleted-message reply whose
     * {@code TL_messageEntityBlockquote} starts at offset 0 and spans {@code leadingBlockquoteEnd}
     * UTF-16 code units) followed by a newline separator, returning only the author's actual reply
     * text trimmed. Falls back to the original {@code text} when nothing meaningful follows.
     */
    public static String stripLeadingQuotePrefix(String text, int leadingBlockquoteEnd) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        if (leadingBlockquoteEnd <= 0 || leadingBlockquoteEnd >= text.length()) {
            return text;
        }
        char atEnd = text.charAt(leadingBlockquoteEnd);
        char prev = text.charAt(leadingBlockquoteEnd - 1);
        if (atEnd != '\n' && atEnd != '\r' && prev != '\n' && prev != '\r') {
            return text;
        }
        int start = leadingBlockquoteEnd;
        while (start < text.length() && (text.charAt(start) == '\n' || text.charAt(start) == '\r')) {
            start++;
        }
        if (start >= text.length()) {
            return text;
        }
        String remainder = text.substring(start).trim();
        return remainder.isEmpty() ? text : remainder;
    }

    public static String formatDeletedBodyWithMedia(String deletedText, String mediaLabel) {
        String txt = deletedText == null ? "" : deletedText.trim();
        String media = mediaLabel == null ? "" : mediaLabel.trim();
        if (!media.isEmpty() && !txt.isEmpty()) {
            return media + " " + txt;
        }
        if (!txt.isEmpty()) {
            return txt;
        }
        if (!media.isEmpty()) {
            return media;
        }
        return FALLBACK_DELETED_BODY;
    }

    public static String resolveFallbackAuthorUrl(long authorPeerId, String authorUsername) {
        String cleanUser = cleanUsername(authorUsername);
        if (!cleanUser.isEmpty()) {
            return "https://t.me/" + cleanUser;
        }
        if (authorPeerId > 0L) {
            return "tg://user?id=" + authorPeerId;
        }
        return null;
    }

    private static String cleanUsername(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        while (u.startsWith("@")) {
            u = u.substring(1).trim();
        }
        if (u.isEmpty()) return "";
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_';
            if (!ok) {
                return "";
            }
        }
        return u;
    }

    /**
     * Truncates {@code text} to at most {@code maxUtf16Units} UTF-16 code units without splitting
     * high/low surrogate pairs, appending {@code "…"} when truncated if budget permits.
     */
    public static String truncateUtf16Safe(String text, int maxUtf16Units) {
        if (text == null || maxUtf16Units <= 0) {
            return "";
        }
        if (text.length() <= maxUtf16Units) {
            return text;
        }
        if (maxUtf16Units == 1) {
            char c0 = text.charAt(0);
            return Character.isHighSurrogate(c0) ? "" : String.valueOf(c0);
        }
        int cut = maxUtf16Units - 1; // reserve 1 unit for '…'
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        if (cut <= 0) {
            return "…";
        }
        return text.substring(0, cut) + "…";
    }

    private static int countLines(String s) {
        if (s == null || s.isEmpty()) return 0;
        int lines = 1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                lines++;
            }
        }
        return lines;
    }

    public static ComposedReply composeDeletedReply(
            String authorDisplayName,
            long authorPeerId,
            boolean hasValidInputUser,
            String authorUsername,
            String deletedText,
            String mediaLabel,
            String userReplyText,
            List<InputEntitySpan> userEntities,
            int maxTotalUtf16Len) {
        int effectiveMax = maxTotalUtf16Len > 0 ? maxTotalUtf16Len : MAX_TEXT_UTF16_LEN;
        String safeReply = userReplyText == null ? "" : userReplyText;

        String cleanAuthor = authorDisplayName == null ? "" : authorDisplayName.replace('\n', ' ').trim();
        if (cleanAuthor.isEmpty()) {
            cleanAuthor = FALLBACK_DELETED_AUTHOR;
        }
        cleanAuthor = truncateUtf16Safe(cleanAuthor, Math.min(80, Math.max(8, effectiveMax / 4)));

        String rawBody = formatDeletedBodyWithMedia(deletedText, mediaLabel);
        int separatorLen = safeReply.isEmpty() ? 0 : 1; // '\n' between quoteBlock and userReplyText
        int minHeaderAndNewline = cleanAuthor.length() + 1;

        // Ensure the user's own reply text keeps priority up to effectiveMax; guarantee a compact quote budget.
        int minQuoteBodyBudget = Math.min(rawBody.length(), 48);
        int maxReplyAllowed = Math.max(0, effectiveMax - (minHeaderAndNewline + minQuoteBodyBudget + separatorLen));
        if (safeReply.length() > maxReplyAllowed) {
            safeReply = truncateUtf16Safe(safeReply, maxReplyAllowed);
        }

        int bodyBudget = Math.max(1, effectiveMax - cleanAuthor.length() - 1 - separatorLen - safeReply.length());
        String finalBody = truncateUtf16Safe(rawBody, bodyBudget);
        String quoteBlock = cleanAuthor + "\n" + finalBody;

        boolean collapsed = quoteBlock.length() > COLLAPSE_QUOTE_CHAR_THRESHOLD
                || countLines(quoteBlock) > COLLAPSE_QUOTE_LINE_THRESHOLD;

        List<EntitySpec> generated = new ArrayList<>(3);
        generated.add(new EntitySpec(ENTITY_BLOCKQUOTE, 0, quoteBlock.length(), 0L, null, collapsed, -1));
        generated.add(new EntitySpec(ENTITY_BOLD, 0, cleanAuthor.length(), 0L, null, false, -1));

        if (authorPeerId > 0L && hasValidInputUser) {
            generated.add(new EntitySpec(
                    ENTITY_MENTION_NAME, 0, cleanAuthor.length(), authorPeerId, null, false, -1));
        } else {
            String url = resolveFallbackAuthorUrl(authorPeerId, authorUsername);
            if (url != null && !url.isEmpty()) {
                generated.add(new EntitySpec(
                        ENTITY_TEXT_URL, 0, cleanAuthor.length(), 0L, url, false, -1));
            }
        }

        String fullText;
        int prefixLen;
        if (safeReply.isEmpty()) {
            fullText = quoteBlock;
            prefixLen = quoteBlock.length();
        } else {
            fullText = quoteBlock + "\n" + safeReply;
            prefixLen = quoteBlock.length() + 1;
        }

        List<InputEntitySpan> shifted = new ArrayList<>();
        if (userEntities != null && !safeReply.isEmpty()) {
            int replyLen = safeReply.length();
            for (InputEntitySpan span : userEntities) {
                if (span == null || span.offset < 0 || span.length <= 0) {
                    continue;
                }
                if (span.offset >= replyLen) {
                    continue;
                }
                int clampedEnd = Math.min(replyLen, span.offset + span.length);
                if (clampedEnd > span.offset && Character.isHighSurrogate(safeReply.charAt(clampedEnd - 1))) {
                    clampedEnd--;
                }
                int clampedLen = clampedEnd - span.offset;
                if (clampedLen > 0) {
                    shifted.add(new InputEntitySpan(span.index, span.offset + prefixLen, clampedLen));
                }
            }
        }

        return new ComposedReply(fullText, quoteBlock, prefixLen, generated, shifted);
    }
}

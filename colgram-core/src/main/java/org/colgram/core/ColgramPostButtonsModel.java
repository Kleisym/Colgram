package org.colgram.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM data model, URL normalizer, Bot API limit validator, built-in presets,
 * and zero-dependency JSON codec for multi-row colored inline post buttons.
 *
 * Strictly java.* only (no org.json, no android.*) so host_verify.py --jvm-tests
 * executes full verification against JDK 17 + android.jar stubs without Stub! failures.
 */
public final class ColgramPostButtonsModel {

    public static final int MAX_TOTAL_BUTTONS = 100;
    public static final int MAX_BUTTONS_PER_ROW = 8;
    public static final int MAX_ROWS = 100;
    public static final int MAX_CALLBACK_UTF8_BYTES = 64;
    public static final int MAX_COPY_TEXT_LENGTH = 256;
    public static final int MAX_SWITCH_INLINE_LENGTH = 256;
    public static final int MAX_BUTTON_TEXT_LENGTH = 128;

    public static final int COLOR_PRIMARY_ARGB = 0xFF229AF0;
    public static final int COLOR_SUCCESS_ARGB = 0xFF40B135;
    public static final int COLOR_DANGER_ARGB = 0xFFDB4646;

    private ColgramPostButtonsModel() {}

    public enum ButtonStyle {
        DEFAULT("", 0),
        PRIMARY("primary", COLOR_PRIMARY_ARGB),
        SUCCESS("success", COLOR_SUCCESS_ARGB),
        DANGER("danger", COLOR_DANGER_ARGB);

        public final String jsonName;
        public final int argb;

        ButtonStyle(String jsonName, int argb) {
            this.jsonName = jsonName;
            this.argb = argb;
        }

        public static ButtonStyle fromJsonName(String raw) {
            if (raw == null) return DEFAULT;
            String norm = raw.trim().toLowerCase(Locale.US);
            if ("primary".equals(norm)) return PRIMARY;
            if ("success".equals(norm)) return SUCCESS;
            if ("danger".equals(norm)) return DANGER;
            return DEFAULT;
        }
    }

    public enum ButtonType {
        URL("url"),
        COPY_TEXT("copy_text"),
        WEB_APP("web_app"),
        CALLBACK("callback"),
        SWITCH_INLINE("switch_inline"),
        SWITCH_INLINE_CURRENT("switch_inline_current");

        public final String key;

        ButtonType(String key) {
            this.key = key;
        }

        public static ButtonType fromKey(String raw) {
            if (raw == null) return URL;
            String norm = raw.trim().toLowerCase(Locale.US);
            for (ButtonType t : values()) {
                if (t.key.equals(norm)) return t;
            }
            return URL;
        }
    }

    public static final class ButtonSpec {
        public final String text;
        public final ButtonType type;
        public final String value;
        public final ButtonStyle style;
        public final long iconCustomEmojiId;

        public ButtonSpec(String text, ButtonType type, String value, ButtonStyle style, long iconCustomEmojiId) {
            this.text = text == null ? "" : text;
            this.type = type == null ? ButtonType.URL : type;
            this.value = value == null ? "" : value;
            this.style = style == null ? ButtonStyle.DEFAULT : style;
            this.iconCustomEmojiId = iconCustomEmojiId;
        }

        public static ButtonSpec url(String text, String url, ButtonStyle style) {
            return new ButtonSpec(text, ButtonType.URL, url, style, 0L);
        }

        public static ButtonSpec copyText(String text, String copyText, ButtonStyle style) {
            return new ButtonSpec(text, ButtonType.COPY_TEXT, copyText, style, 0L);
        }

        public static ButtonSpec webApp(String text, String url, ButtonStyle style) {
            return new ButtonSpec(text, ButtonType.WEB_APP, url, style, 0L);
        }

        public static ButtonSpec callback(String text, String callbackData, ButtonStyle style) {
            return new ButtonSpec(text, ButtonType.CALLBACK, callbackData, style, 0L);
        }

        public static ButtonSpec switchInline(String text, String query, boolean currentChat, ButtonStyle style) {
            return new ButtonSpec(
                    text,
                    currentChat ? ButtonType.SWITCH_INLINE_CURRENT : ButtonType.SWITCH_INLINE,
                    query,
                    style,
                    0L);
        }

        public ButtonSpec withText(String newText) {
            return new ButtonSpec(newText, type, value, style, iconCustomEmojiId);
        }

        public ButtonSpec withType(ButtonType newType) {
            return new ButtonSpec(text, newType, value, style, iconCustomEmojiId);
        }

        public ButtonSpec withValue(String newValue) {
            return new ButtonSpec(text, type, newValue, style, iconCustomEmojiId);
        }

        public ButtonSpec withStyle(ButtonStyle newStyle) {
            return new ButtonSpec(text, type, value, newStyle, iconCustomEmojiId);
        }

        public ButtonSpec withIconCustomEmojiId(long newIconId) {
            return new ButtonSpec(text, type, value, style, newIconId);
        }

        public String normalizedValue() {
            if (type == ButtonType.URL) {
                return normalizeButtonUrl(value);
            }
            if (type == ButtonType.WEB_APP) {
                return normalizeWebAppUrl(value);
            }
            return value;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ButtonSpec)) return false;
            ButtonSpec that = (ButtonSpec) o;
            return iconCustomEmojiId == that.iconCustomEmojiId
                    && text.equals(that.text)
                    && type == that.type
                    && value.equals(that.value)
                    && style == that.style;
        }

        @Override
        public int hashCode() {
            int h = text.hashCode();
            h = 31 * h + type.hashCode();
            h = 31 * h + value.hashCode();
            h = 31 * h + style.hashCode();
            h = 31 * h + (int) (iconCustomEmojiId ^ (iconCustomEmojiId >>> 32));
            return h;
        }
    }

    public static final class RowSpec {
        public final List<ButtonSpec> buttons;

        public RowSpec(List<ButtonSpec> buttons) {
            if (buttons == null || buttons.isEmpty()) {
                this.buttons = Collections.emptyList();
            } else {
                List<ButtonSpec> copy = new ArrayList<>(buttons.size());
                for (ButtonSpec b : buttons) {
                    if (b != null) copy.add(b);
                }
                this.buttons = Collections.unmodifiableList(copy);
            }
        }

        public static RowSpec of(ButtonSpec... items) {
            List<ButtonSpec> list = new ArrayList<>();
            if (items != null) {
                for (ButtonSpec item : items) {
                    if (item != null) list.add(item);
                }
            }
            return new RowSpec(list);
        }

        public int size() {
            return buttons.size();
        }

        public boolean isEmpty() {
            return buttons.isEmpty();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RowSpec)) return false;
            return buttons.equals(((RowSpec) o).buttons);
        }

        @Override
        public int hashCode() {
            return buttons.hashCode();
        }
    }

    public static final class Grid {
        public static final Grid EMPTY = new Grid(Collections.emptyList());

        public final List<RowSpec> rows;

        public Grid(List<RowSpec> rows) {
            if (rows == null || rows.isEmpty()) {
                this.rows = Collections.emptyList();
            } else {
                List<RowSpec> copy = new ArrayList<>(rows.size());
                for (RowSpec r : rows) {
                    if (r != null && !r.isEmpty()) {
                        copy.add(r);
                    }
                }
                this.rows = copy.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(copy);
            }
        }

        public static Grid of(RowSpec... rows) {
            List<RowSpec> list = new ArrayList<>();
            if (rows != null) {
                for (RowSpec r : rows) {
                    if (r != null && !r.isEmpty()) list.add(r);
                }
            }
            return new Grid(list);
        }

        public boolean isEmpty() {
            return rows.isEmpty();
        }

        public int rowCount() {
            return rows.size();
        }

        public int totalButtonCount() {
            int total = 0;
            for (RowSpec r : rows) {
                total += r.size();
            }
            return total;
        }

        public int maxColumns() {
            int max = 0;
            for (RowSpec r : rows) {
                if (r.size() > max) max = r.size();
            }
            return max;
        }

        /** Compact badge string like "3×2" for composer badge and menu summary. */
        public String badgeText() {
            if (rows.isEmpty()) return "";
            return rows.size() + "×" + maxColumns();
        }

        public String summaryText(boolean ru) {
            int rc = rowCount();
            int bc = totalButtonCount();
            if (rc == 0 || bc == 0) {
                return ru ? "Нет кнопок" : "No buttons";
            }
            if (ru) {
                return rc + " " + pluralRu(rc, "ряд", "ряда", "рядов")
                        + " · " + bc + " " + pluralRu(bc, "кнопка", "кнопки", "кнопок");
            }
            return rc + (rc == 1 ? " row · " : " rows · ") + bc + (bc == 1 ? " button" : " buttons");
        }

        public ButtonSpec getButton(int rowIdx, int colIdx) {
            if (rowIdx < 0 || rowIdx >= rows.size()) return null;
            RowSpec r = rows.get(rowIdx);
            if (colIdx < 0 || colIdx >= r.size()) return null;
            return r.buttons.get(colIdx);
        }

        public Grid addRow(ButtonSpec initialButton) {
            if (totalButtonCount() >= MAX_TOTAL_BUTTONS || rows.size() >= MAX_ROWS) {
                return this;
            }
            List<RowSpec> next = new ArrayList<>(rows);
            next.add(RowSpec.of(initialButton != null ? initialButton : defaultNewButton(rows.size() + 1, 1)));
            return new Grid(next);
        }

        public Grid removeRow(int rowIdx) {
            if (rowIdx < 0 || rowIdx >= rows.size()) return this;
            List<RowSpec> next = new ArrayList<>(rows);
            next.remove(rowIdx);
            return new Grid(next);
        }

        public Grid moveRow(int fromIdx, int toIdx) {
            if (fromIdx < 0 || fromIdx >= rows.size() || toIdx < 0 || toIdx >= rows.size() || fromIdx == toIdx) {
                return this;
            }
            List<RowSpec> next = new ArrayList<>(rows);
            RowSpec moved = next.remove(fromIdx);
            next.add(toIdx, moved);
            return new Grid(next);
        }

        public Grid addButtonToRow(int rowIdx, ButtonSpec btn) {
            if (rowIdx < 0 || rowIdx >= rows.size()) return this;
            if (totalButtonCount() >= MAX_TOTAL_BUTTONS) return this;
            RowSpec row = rows.get(rowIdx);
            if (row.size() >= MAX_BUTTONS_PER_ROW) return this;
            List<ButtonSpec> btns = new ArrayList<>(row.buttons);
            btns.add(btn != null ? btn : defaultNewButton(rowIdx + 1, btns.size() + 1));
            List<RowSpec> next = new ArrayList<>(rows);
            next.set(rowIdx, new RowSpec(btns));
            return new Grid(next);
        }

        public Grid updateButton(int rowIdx, int colIdx, ButtonSpec updated) {
            if (rowIdx < 0 || rowIdx >= rows.size() || updated == null) return this;
            RowSpec row = rows.get(rowIdx);
            if (colIdx < 0 || colIdx >= row.size()) return this;
            List<ButtonSpec> btns = new ArrayList<>(row.buttons);
            btns.set(colIdx, updated);
            List<RowSpec> next = new ArrayList<>(rows);
            next.set(rowIdx, new RowSpec(btns));
            return new Grid(next);
        }

        public Grid duplicateButton(int rowIdx, int colIdx) {
            ButtonSpec orig = getButton(rowIdx, colIdx);
            if (orig == null || totalButtonCount() >= MAX_TOTAL_BUTTONS) return this;
            RowSpec row = rows.get(rowIdx);
            if (row.size() < MAX_BUTTONS_PER_ROW) {
                List<ButtonSpec> btns = new ArrayList<>(row.buttons);
                btns.add(colIdx + 1, orig);
                List<RowSpec> next = new ArrayList<>(rows);
                next.set(rowIdx, new RowSpec(btns));
                return new Grid(next);
            }
            if (rows.size() >= MAX_ROWS) return this;
            List<RowSpec> next = new ArrayList<>(rows);
            next.add(rowIdx + 1, RowSpec.of(orig));
            return new Grid(next);
        }

        public Grid removeButton(int rowIdx, int colIdx) {
            if (rowIdx < 0 || rowIdx >= rows.size()) return this;
            RowSpec row = rows.get(rowIdx);
            if (colIdx < 0 || colIdx >= row.size()) return this;
            List<ButtonSpec> btns = new ArrayList<>(row.buttons);
            btns.remove(colIdx);
            List<RowSpec> next = new ArrayList<>(rows);
            if (btns.isEmpty()) {
                next.remove(rowIdx);
            } else {
                next.set(rowIdx, new RowSpec(btns));
            }
            return new Grid(next);
        }

        public Grid moveButtonInRow(int rowIdx, int fromCol, int toCol) {
            if (rowIdx < 0 || rowIdx >= rows.size()) return this;
            RowSpec row = rows.get(rowIdx);
            if (fromCol < 0 || fromCol >= row.size() || toCol < 0 || toCol >= row.size() || fromCol == toCol) {
                return this;
            }
            List<ButtonSpec> btns = new ArrayList<>(row.buttons);
            ButtonSpec moved = btns.remove(fromCol);
            btns.add(toCol, moved);
            List<RowSpec> next = new ArrayList<>(rows);
            next.set(rowIdx, new RowSpec(btns));
            return new Grid(next);
        }

        public boolean hasForwardIncompatibleButtons() {
            return countForwardIncompatibleButtons() > 0;
        }

        public int countForwardIncompatibleButtons() {
            int count = 0;
            for (RowSpec row : rows) {
                for (ButtonSpec btn : row.buttons) {
                    if (!isForwardCompatibleButtonType(btn.type)) {
                        count++;
                    }
                }
            }
            return count;
        }

        public Grid onlyForwardCompatibleButtons() {
            if (!hasForwardIncompatibleButtons()) return this;
            List<RowSpec> nextRows = new ArrayList<>(rows.size());
            for (RowSpec row : rows) {
                List<ButtonSpec> kept = new ArrayList<>(row.size());
                for (ButtonSpec btn : row.buttons) {
                    if (isForwardCompatibleButtonType(btn.type)) {
                        kept.add(btn);
                    }
                }
                if (!kept.isEmpty()) {
                    nextRows.add(new RowSpec(kept));
                }
            }
            return nextRows.isEmpty() ? EMPTY : new Grid(nextRows);
        }

        public boolean hasIconCustomEmojiIds() {
            for (RowSpec row : rows) {
                for (ButtonSpec btn : row.buttons) {
                    if (btn.iconCustomEmojiId != 0L) return true;
                }
            }
            return false;
        }

        public Grid withoutIconCustomEmojiIds() {
            if (!hasIconCustomEmojiIds()) return this;
            List<RowSpec> nextRows = new ArrayList<>(rows.size());
            for (RowSpec row : rows) {
                List<ButtonSpec> nextBtns = new ArrayList<>(row.size());
                for (ButtonSpec btn : row.buttons) {
                    nextBtns.add(btn.iconCustomEmojiId != 0L ? btn.withIconCustomEmojiId(0L) : btn);
                }
                nextRows.add(new RowSpec(nextBtns));
            }
            return new Grid(nextRows);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Grid)) return false;
            return rows.equals(((Grid) o).rows);
        }

        @Override
        public int hashCode() {
            return rows.hashCode();
        }
    }

    public static final class PostOptions {
        public static final PostOptions DEFAULT = new PostOptions(false, false, false, false, false);

        public final boolean silent;
        public final boolean disableWebPagePreview;
        public final boolean protectContent;
        public final boolean showCaptionAboveMedia;
        public final boolean hasSpoiler;

        public PostOptions(boolean silent, boolean disableWebPagePreview, boolean protectContent,
                           boolean showCaptionAboveMedia, boolean hasSpoiler) {
            this.silent = silent;
            this.disableWebPagePreview = disableWebPagePreview;
            this.protectContent = protectContent;
            this.showCaptionAboveMedia = showCaptionAboveMedia;
            this.hasSpoiler = hasSpoiler;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PostOptions)) return false;
            PostOptions that = (PostOptions) o;
            return silent == that.silent
                    && disableWebPagePreview == that.disableWebPagePreview
                    && protectContent == that.protectContent
                    && showCaptionAboveMedia == that.showCaptionAboveMedia
                    && hasSpoiler == that.hasSpoiler;
        }

        @Override
        public int hashCode() {
            int h = silent ? 1 : 0;
            h = 31 * h + (disableWebPagePreview ? 1 : 0);
            h = 31 * h + (protectContent ? 1 : 0);
            h = 31 * h + (showCaptionAboveMedia ? 1 : 0);
            h = 31 * h + (hasSpoiler ? 1 : 0);
            return h;
        }
    }

    public static final class DraftState {
        public final Grid grid;
        public final PostOptions options;
        public final String stagedMediaPath;
        public final String stagedMediaName;
        public final String stagedMediaMime;

        public DraftState(Grid grid, PostOptions options) {
            this(grid, options, "", "", "");
        }

        public DraftState(Grid grid, PostOptions options,
                          String stagedMediaPath, String stagedMediaName, String stagedMediaMime) {
            this.grid = grid == null ? Grid.EMPTY : grid;
            this.options = options == null ? PostOptions.DEFAULT : options;
            this.stagedMediaPath = stagedMediaPath == null ? "" : stagedMediaPath.trim();
            this.stagedMediaName = stagedMediaName == null ? "" : stagedMediaName.trim();
            this.stagedMediaMime = stagedMediaMime == null ? "" : stagedMediaMime.trim();
        }

        public boolean hasStagedMedia() {
            return !stagedMediaPath.isEmpty();
        }

        public DraftState withStagedMedia(String path, String name, String mime) {
            return new DraftState(grid, options, path, name, mime);
        }
    }

    /**
     * Per SendMessagesHelper.java forward validation, Telegram preserves inline reply_markup
     * during messages.forwardMessages only when every button is URL, URL Auth, Buy, or Switch Inline.
     */
    public static boolean isForwardCompatibleButtonType(ButtonType type) {
        return type == ButtonType.URL
                || type == ButtonType.SWITCH_INLINE
                || type == ButtonType.SWITCH_INLINE_CURRENT;
    }

    public static final class Preset {
        public final String id;
        public final String name;
        public final Grid grid;
        public final long updatedAtMs;
        public final boolean builtIn;

        public Preset(String id, String name, Grid grid, long updatedAtMs, boolean builtIn) {
            this.id = id == null ? "" : id;
            this.name = name == null ? "" : name;
            this.grid = grid == null ? Grid.EMPTY : grid;
            this.updatedAtMs = updatedAtMs;
            this.builtIn = builtIn;
        }
    }

    public static final class ValidationResult {
        public final boolean valid;
        public final int errorRow;
        public final int errorCol;
        public final String message;

        private ValidationResult(boolean valid, int errorRow, int errorCol, String message) {
            this.valid = valid;
            this.errorRow = errorRow;
            this.errorCol = errorCol;
            this.message = message == null ? "" : message;
        }

        public static ValidationResult ok() {
            return new ValidationResult(true, -1, -1, "");
        }

        public static ValidationResult error(int row, int col, String msg) {
            return new ValidationResult(false, row, col, msg);
        }
    }

    public static ButtonSpec defaultNewButton(int rowNumber, int colNumber) {
        boolean ru = false;
        try {
            String lang = Locale.getDefault().getLanguage();
            ru = "ru".equalsIgnoreCase(lang) || "be".equalsIgnoreCase(lang) || "uk".equalsIgnoreCase(lang);
        } catch (Throwable ignored) {}
        return defaultNewButton(rowNumber, colNumber, ru);
    }

    public static ButtonSpec defaultNewButton(int rowNumber, int colNumber, boolean ru) {
        return new ButtonSpec(
                (ru ? "Кнопка " : "Button ") + rowNumber + "." + colNumber,
                ButtonType.URL,
                "https://t.me/",
                ButtonStyle.PRIMARY,
                0L);
    }

    public static String normalizeButtonUrl(String raw) {
        if (raw == null) return "";
        String s = stripInvisible(raw).trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("@")) {
            String handle = s.substring(1).trim();
            return handle.isEmpty() ? "" : "https://t.me/" + handle;
        }
        String lower = s.toLowerCase(Locale.US);
        if (lower.startsWith("tg://")) {
            return "tg://" + s.substring(5);
        }
        if (lower.startsWith("https://")) {
            return "https://" + s.substring(8);
        }
        if (lower.startsWith("http://")) {
            return "http://" + s.substring(7);
        }
        if (lower.startsWith("t.me/") || lower.startsWith("telegram.me/") || lower.startsWith("telegram.dog/")) {
            return "https://" + s;
        }
        if (!s.contains("://") && !containsWhitespace(s) && s.indexOf('.') > 0) {
            return "https://" + s;
        }
        return s;
    }

    public static String normalizeWebAppUrl(String raw) {
        if (raw == null) return "";
        String s = stripInvisible(raw).trim();
        if (s.isEmpty()) return "";
        String lower = s.toLowerCase(Locale.US);
        if (lower.startsWith("https://")) {
            return "https://" + s.substring(8);
        }
        if (lower.startsWith("http://") || lower.startsWith("tg://")) {
            return s;
        }
        if (!s.contains("://") && !containsWhitespace(s) && s.indexOf('.') > 0) {
            return "https://" + s;
        }
        return s;
    }

    public static boolean isValidButtonUrl(String raw) {
        String norm = normalizeButtonUrl(raw);
        if (norm.isEmpty() || containsWhitespaceOrControl(norm)) return false;
        String lower = norm.toLowerCase(Locale.US);
        if (lower.startsWith("https://")) {
            return hasValidAuthority(norm.substring(8));
        }
        if (lower.startsWith("http://")) {
            return hasValidAuthority(norm.substring(7));
        }
        if (lower.startsWith("tg://")) {
            return norm.length() > 5;
        }
        return false;
    }

    public static boolean isValidWebAppUrl(String raw) {
        String norm = normalizeWebAppUrl(raw);
        if (norm.isEmpty() || containsWhitespaceOrControl(norm)) return false;
        String lower = norm.toLowerCase(Locale.US);
        if (!lower.startsWith("https://")) return false;
        return hasValidAuthority(norm.substring(8));
    }

    private static boolean hasValidAuthority(String rest) {
        if (rest == null || rest.isEmpty()) return false;
        int slash = rest.indexOf('/');
        int q = rest.indexOf('?');
        int hash = rest.indexOf('#');
        int end = rest.length();
        if (slash >= 0 && slash < end) end = slash;
        if (q >= 0 && q < end) end = q;
        if (hash >= 0 && hash < end) end = hash;
        String authority = rest.substring(0, end);
        if (authority.isEmpty() || authority.indexOf('@') >= 0) return false;
        if (authority.startsWith("[")) {
            int closeBracket = authority.indexOf(']');
            if (closeBracket <= 1) return false;
            String ipv6 = authority.substring(1, closeBracket);
            if (ipv6.indexOf(':') < 0) return false;
            for (int i = 0; i < ipv6.length(); i++) {
                char c = ipv6.charAt(i);
                boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
                if (!hex) return false;
            }
            String portPart = authority.substring(closeBracket + 1);
            if (portPart.isEmpty()) return true;
            return portPart.startsWith(":") && isValidPort(portPart.substring(1));
        }
        String host = authority;
        int colon = authority.indexOf(':');
        if (colon >= 0) {
            if (authority.indexOf(':', colon + 1) >= 0) return false;
            host = authority.substring(0, colon);
            if (!isValidPort(authority.substring(colon + 1))) return false;
        }
        if (host.isEmpty() || host.startsWith(".") || host.endsWith(".") || host.contains("..")) return false;
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2) return false;
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) return false;
            if (label.startsWith("-") || label.endsWith("-")) return false;
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) return false;
            }
        }
        String tld = labels[labels.length - 1];
        return tld.length() >= 2 && !allDigits(tld) || isValidIpv4(labels);
    }

    private static boolean isValidPort(String s) {
        if (s == null || s.isEmpty() || s.length() > 5) return false;
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
            val = val * 10 + (c - '0');
        }
        return val >= 1 && val <= 65535;
    }

    private static boolean allDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return !s.isEmpty();
    }

    private static boolean isValidIpv4(String[] labels) {
        if (labels.length != 4) return false;
        for (String label : labels) {
            if (!allDigits(label) || label.length() > 3) return false;
            if (Integer.parseInt(label) > 255) return false;
        }
        return true;
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return true;
        }
        return false;
    }

    private static boolean containsWhitespaceOrControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || Character.isWhitespace(c)) return true;
        }
        return false;
    }

    private static String stripInvisible(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\uFEFF') continue;
            sb.append(c);
        }
        return sb.toString();
    }

    public static ValidationResult validate(Grid grid, boolean allowEmpty, boolean ru) {
        if (grid == null || grid.isEmpty()) {
            if (allowEmpty) return ValidationResult.ok();
            return ValidationResult.error(-1, -1, ru
                    ? "Добавьте хотя бы одну кнопку"
                    : "Add at least one button");
        }
        if (grid.rowCount() > MAX_ROWS) {
            return ValidationResult.error(-1, -1, ru
                    ? "Слишком много рядов (максимум " + MAX_ROWS + ")"
                    : "Too many rows (max " + MAX_ROWS + ")");
        }
        int total = grid.totalButtonCount();
        if (total > MAX_TOTAL_BUTTONS) {
            return ValidationResult.error(-1, -1, ru
                    ? "Превышен лимит Telegram: " + total + "/" + MAX_TOTAL_BUTTONS + " кнопок"
                    : "Telegram limit exceeded: " + total + "/" + MAX_TOTAL_BUTTONS + " buttons");
        }
        for (int r = 0; r < grid.rowCount(); r++) {
            RowSpec row = grid.rows.get(r);
            if (row.size() > MAX_BUTTONS_PER_ROW) {
                return ValidationResult.error(r, -1, ru
                        ? "В ряду " + (r + 1) + " больше " + MAX_BUTTONS_PER_ROW + " кнопок"
                        : "Row " + (r + 1) + " exceeds " + MAX_BUTTONS_PER_ROW + " buttons");
            }
            for (int c = 0; c < row.size(); c++) {
                ButtonSpec btn = row.buttons.get(c);
                String pos = (r + 1) + "." + (c + 1);
                String label = btn.text == null ? "" : btn.text.trim();
                if (label.isEmpty()) {
                    return ValidationResult.error(r, c, ru
                            ? "Кнопка " + pos + ": введите текст"
                            : "Button " + pos + ": enter button text");
                }
                if (label.length() > MAX_BUTTON_TEXT_LENGTH) {
                    return ValidationResult.error(r, c, ru
                            ? "Кнопка " + pos + ": текст длиннее " + MAX_BUTTON_TEXT_LENGTH + " символов"
                            : "Button " + pos + ": text exceeds " + MAX_BUTTON_TEXT_LENGTH + " chars");
                }
                switch (btn.type) {
                    case URL:
                        if (!isValidButtonUrl(btn.value)) {
                            return ValidationResult.error(r, c, ru
                                    ? "Кнопка " + pos + ": некорректная ссылка (нужен https://, tg:// или @username)"
                                    : "Button " + pos + ": invalid URL (use https://, tg:// or @username)");
                        }
                        break;
                    case WEB_APP:
                        if (!isValidWebAppUrl(btn.value)) {
                            return ValidationResult.error(r, c, ru
                                    ? "Кнопка " + pos + ": Web App требует https:// ссылку"
                                    : "Button " + pos + ": Web App requires an https:// URL");
                        }
                        break;
                    case COPY_TEXT: {
                        String val = btn.value == null ? "" : btn.value;
                        if (val.trim().isEmpty() || val.length() > MAX_COPY_TEXT_LENGTH) {
                            return ValidationResult.error(r, c, ru
                                    ? "Кнопка " + pos + ": текст для копирования должен быть от 1 до " + MAX_COPY_TEXT_LENGTH + " символов"
                                    : "Button " + pos + ": copy text must be 1.." + MAX_COPY_TEXT_LENGTH + " chars");
                        }
                        break;
                    }
                    case CALLBACK: {
                        String val = btn.value == null ? "" : btn.value;
                        int bytes = val.getBytes(StandardCharsets.UTF_8).length;
                        if (bytes < 1 || bytes > MAX_CALLBACK_UTF8_BYTES) {
                            return ValidationResult.error(r, c, ru
                                    ? "Кнопка " + pos + ": callback_data должен быть 1.." + MAX_CALLBACK_UTF8_BYTES + " байт (сейчас " + bytes + ")"
                                    : "Button " + pos + ": callback_data must be 1.." + MAX_CALLBACK_UTF8_BYTES + " UTF-8 bytes (got " + bytes + ")");
                        }
                        break;
                    }
                    case SWITCH_INLINE:
                    case SWITCH_INLINE_CURRENT: {
                        String val = btn.value == null ? "" : btn.value;
                        if (val.length() > MAX_SWITCH_INLINE_LENGTH) {
                            return ValidationResult.error(r, c, ru
                                    ? "Кнопка " + pos + ": запрос длиннее " + MAX_SWITCH_INLINE_LENGTH + " символов"
                                    : "Button " + pos + ": inline query exceeds " + MAX_SWITCH_INLINE_LENGTH + " chars");
                        }
                        break;
                    }
                }
            }
        }
        return ValidationResult.ok();
    }

    public static List<Preset> builtInPresets(boolean ru) {
        List<Preset> list = new ArrayList<>(3);
        list.add(new Preset(
                "builtin_channel_hub",
                ru ? "Канал + Чат + Админ" : "Channel + Chat + Admin",
                Grid.of(
                        RowSpec.of(ButtonSpec.url(ru ? "Подписаться" : "Subscribe", "https://t.me/", ButtonStyle.PRIMARY)),
                        RowSpec.of(
                                ButtonSpec.url(ru ? "Чат" : "Chat", "https://t.me/", ButtonStyle.SUCCESS),
                                ButtonSpec.url(ru ? "Админ" : "Admin", "https://t.me/", ButtonStyle.DEFAULT)
                        )
                ),
                0L,
                true
        ));
        list.add(new Preset(
                "builtin_promo_shop",
                ru ? "Магазин / Промо" : "Shop / Promo",
                Grid.of(
                        RowSpec.of(ButtonSpec.url(ru ? "Купить сейчас" : "Buy now", "https://example.com", ButtonStyle.SUCCESS)),
                        RowSpec.of(
                                ButtonSpec.webApp(ru ? "Открыть каталог" : "Open App", "https://example.com/app", ButtonStyle.PRIMARY),
                                ButtonSpec.copyText(ru ? "Промокод" : "Copy Promo", "COLGRAM20", ButtonStyle.DEFAULT)
                        )
                ),
                0L,
                true
        ));
        list.add(new Preset(
                "builtin_support_feedback",
                ru ? "Поддержка / Действия" : "Support / Actions",
                Grid.of(
                        RowSpec.of(
                                ButtonSpec.url(ru ? "Поддержка" : "Support", "https://t.me/", ButtonStyle.PRIMARY),
                                ButtonSpec.callback(ru ? "Подтвердить" : "Confirm", "confirm_ok", ButtonStyle.SUCCESS)
                        ),
                        RowSpec.of(
                                ButtonSpec.switchInline(ru ? "Поделиться" : "Share", "", false, ButtonStyle.DANGER)
                        )
                ),
                0L,
                true
        ));
        return Collections.unmodifiableList(list);
    }

    // --- Pure-JVM JSON serialization for grids, drafts, and presets ---

    public static String gridToJson(Grid grid) {
        StringBuilder sb = new StringBuilder(128);
        appendGridJson(sb, grid == null ? Grid.EMPTY : grid);
        return sb.toString();
    }

    public static Grid gridFromJson(String json) {
        if (json == null || json.trim().isEmpty()) return Grid.EMPTY;
        try {
            Object parsed = MiniJson.parse(json);
            return gridFromParsed(parsed);
        } catch (Throwable ignored) {
            return Grid.EMPTY;
        }
    }

    public static String draftToJson(DraftState draft) {
        DraftState d = draft == null ? new DraftState(Grid.EMPTY, PostOptions.DEFAULT) : draft;
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"rows\":");
        appendRowsArrayJson(sb, d.grid);
        sb.append(",\"options\":{");
        sb.append("\"silent\":").append(d.options.silent);
        sb.append(",\"disable_preview\":").append(d.options.disableWebPagePreview);
        sb.append(",\"protect_content\":").append(d.options.protectContent);
        sb.append(",\"caption_above\":").append(d.options.showCaptionAboveMedia);
        sb.append(",\"has_spoiler\":").append(d.options.hasSpoiler);
        sb.append('}');
        if (d.hasStagedMedia()) {
            sb.append(",\"media_path\":");
            appendJsonString(sb, d.stagedMediaPath);
            if (!d.stagedMediaName.isEmpty()) {
                sb.append(",\"media_name\":");
                appendJsonString(sb, d.stagedMediaName);
            }
            if (!d.stagedMediaMime.isEmpty()) {
                sb.append(",\"media_mime\":");
                appendJsonString(sb, d.stagedMediaMime);
            }
        }
        sb.append('}');
        return sb.toString();
    }

    public static DraftState draftFromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return new DraftState(Grid.EMPTY, PostOptions.DEFAULT);
        }
        try {
            Object parsed = MiniJson.parse(json);
            if (!(parsed instanceof Map)) {
                return new DraftState(Grid.EMPTY, PostOptions.DEFAULT);
            }
            Map<?, ?> obj = (Map<?, ?>) parsed;
            Grid g = gridFromParsed(obj.containsKey("rows") ? obj.get("rows") : obj);
            Object optObj = obj.get("options");
            PostOptions opts = PostOptions.DEFAULT;
            if (optObj instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) optObj;
                opts = new PostOptions(
                        asBool(m.get("silent")),
                        asBool(m.get("disable_preview")),
                        asBool(m.get("protect_content")),
                        asBool(m.get("caption_above")),
                        asBool(m.get("has_spoiler"))
                );
            }
            String mediaPath = asString(obj.get("media_path"));
            String mediaName = asString(obj.get("media_name"));
            String mediaMime = asString(obj.get("media_mime"));
            return new DraftState(g, opts, mediaPath, mediaName, mediaMime);
        } catch (Throwable ignored) {
            return new DraftState(Grid.EMPTY, PostOptions.DEFAULT);
        }
    }

    public static String presetsToJson(List<Preset> presets) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('[');
        if (presets != null) {
            boolean first = true;
            for (Preset p : presets) {
                if (p == null || p.builtIn) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"id\":");
                appendJsonString(sb, p.id);
                sb.append(",\"name\":");
                appendJsonString(sb, p.name);
                sb.append(",\"updated_at\":").append(p.updatedAtMs);
                sb.append(",\"grid\":");
                appendGridJson(sb, p.grid);
                sb.append('}');
            }
        }
        sb.append(']');
        return sb.toString();
    }

    public static List<Preset> presetsFromJson(String json) {
        if (json == null || json.trim().isEmpty()) return new ArrayList<>();
        List<Preset> out = new ArrayList<>();
        try {
            Object parsed = MiniJson.parse(json);
            if (!(parsed instanceof List)) return out;
            for (Object item : (List<?>) parsed) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) item;
                String id = asString(m.get("id"));
                String name = asString(m.get("name"));
                long updatedAt = asLong(m.get("updated_at"), 0L);
                Grid g = gridFromParsed(m.get("grid"));
                if (!name.trim().isEmpty() && !g.isEmpty()) {
                    out.add(new Preset(id, name, g, updatedAt, false));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static void appendGridJson(StringBuilder sb, Grid grid) {
        sb.append("{\"rows\":");
        appendRowsArrayJson(sb, grid == null ? Grid.EMPTY : grid);
        sb.append('}');
    }

    private static void appendRowsArrayJson(StringBuilder sb, Grid grid) {
        sb.append('[');
        for (int r = 0; r < grid.rows.size(); r++) {
            if (r > 0) sb.append(',');
            RowSpec row = grid.rows.get(r);
            sb.append('[');
            for (int c = 0; c < row.buttons.size(); c++) {
                if (c > 0) sb.append(',');
                ButtonSpec b = row.buttons.get(c);
                sb.append("{\"text\":");
                appendJsonString(sb, b.text);
                sb.append(",\"type\":");
                appendJsonString(sb, b.type.key);
                sb.append(",\"value\":");
                appendJsonString(sb, b.value);
                if (b.style != ButtonStyle.DEFAULT) {
                    sb.append(",\"style\":");
                    appendJsonString(sb, b.style.jsonName);
                }
                if (b.iconCustomEmojiId != 0L) {
                    sb.append(",\"icon\":");
                    appendJsonString(sb, Long.toString(b.iconCustomEmojiId));
                }
                sb.append('}');
            }
            sb.append(']');
        }
        sb.append(']');
    }

    private static Grid gridFromParsed(Object parsed) {
        Object rowsObj = parsed;
        if (parsed instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) parsed;
            if (m.containsKey("rows")) {
                rowsObj = m.get("rows");
            } else if (m.containsKey("inline_keyboard")) {
                rowsObj = m.get("inline_keyboard");
            }
        }
        if (!(rowsObj instanceof List)) return Grid.EMPTY;
        List<RowSpec> rows = new ArrayList<>();
        for (Object rObj : (List<?>) rowsObj) {
            if (!(rObj instanceof List)) continue;
            List<ButtonSpec> btns = new ArrayList<>();
            for (Object bObj : (List<?>) rObj) {
                if (!(bObj instanceof Map)) continue;
                Map<?, ?> bm = (Map<?, ?>) bObj;
                String text = asString(bm.get("text"));
                ButtonType type = ButtonType.fromKey(asString(bm.get("type")));
                String value = asString(bm.get("value"));
                ButtonStyle style = ButtonStyle.fromJsonName(asString(bm.get("style")));
                long icon = asLong(bm.get("icon"), 0L);
                btns.add(new ButtonSpec(text, type, value, style, icon));
            }
            if (!btns.isEmpty()) {
                rows.add(new RowSpec(btns));
            }
        }
        return new Grid(rows);
    }

    private static String pluralRu(int n, String one, String few, String many) {
        int m100 = Math.abs(n) % 100;
        int m10 = m100 % 10;
        if (m100 >= 11 && m100 <= 19) return many;
        if (m10 == 1) return one;
        if (m10 >= 2 && m10 <= 4) return few;
        return many;
    }

    // --- Shared pure-JVM JSON & Base64 utilities (package-private) ---

    static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"':  sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
        }
        sb.append('"');
    }

    static String asString(Object o) {
        if (o == null) return "";
        if (o instanceof String) return (String) o;
        return String.valueOf(o);
    }

    static boolean asBool(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof String) return "true".equalsIgnoreCase((String) o);
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        return false;
    }

    static long asLong(Object o, long defVal) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o instanceof String) {
            String s = ((String) o).trim();
            if (s.isEmpty()) return defVal;
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {
                return defVal;
            }
        }
        return defVal;
    }

    static int asInt(Object o, int defVal) {
        return (int) asLong(o, defVal);
    }

    private static final char[] B64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] B64_INV = new int[128];
    static {
        for (int i = 0; i < B64_INV.length; i++) B64_INV[i] = -1;
        for (int i = 0; i < B64_ALPHABET.length; i++) B64_INV[B64_ALPHABET[i]] = i;
    }

    static String encodeBase64(byte[] data) {
        if (data == null || data.length == 0) return "";
        StringBuilder out = new StringBuilder(((data.length + 2) / 3) * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xFF;
            int b1 = (i + 1 < data.length) ? (data[i + 1] & 0xFF) : 0;
            int b2 = (i + 2 < data.length) ? (data[i + 2] & 0xFF) : 0;
            out.append(B64_ALPHABET[b0 >>> 2]);
            out.append(B64_ALPHABET[((b0 & 0x03) << 4) | (b1 >>> 4)]);
            out.append(i + 1 < data.length ? B64_ALPHABET[((b1 & 0x0F) << 2) | (b2 >>> 6)] : '=');
            out.append(i + 2 < data.length ? B64_ALPHABET[b2 & 0x3F] : '=');
        }
        return out.toString();
    }

    static byte[] decodeBase64(String raw) {
        if (raw == null || raw.isEmpty()) return new byte[0];
        StringBuilder clean = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (!Character.isWhitespace(c)) clean.append(c);
        }
        int len = clean.length();
        if (len == 0 || (len & 3) != 0) {
            throw new IllegalArgumentException("invalid base64 length");
        }
        int pad = 0;
        if (clean.charAt(len - 1) == '=') pad++;
        if (clean.charAt(len - 2) == '=') pad++;
        int outLen = (len / 4) * 3 - pad;
        byte[] out = new byte[outLen];
        int outIdx = 0;
        for (int i = 0; i < len; i += 4) {
            int c0 = b64Val(clean.charAt(i));
            int c1 = b64Val(clean.charAt(i + 1));
            char ch2 = clean.charAt(i + 2);
            char ch3 = clean.charAt(i + 3);
            int c2 = (ch2 == '=') ? 0 : b64Val(ch2);
            int c3 = (ch3 == '=') ? 0 : b64Val(ch3);
            int triple = (c0 << 18) | (c1 << 12) | (c2 << 6) | c3;
            if (outIdx < outLen) out[outIdx++] = (byte) ((triple >>> 16) & 0xFF);
            if (outIdx < outLen) out[outIdx++] = (byte) ((triple >>> 8) & 0xFF);
            if (outIdx < outLen) out[outIdx++] = (byte) (triple & 0xFF);
        }
        return out;
    }

    private static int b64Val(char c) {
        if (c >= 128 || B64_INV[c] < 0) {
            throw new IllegalArgumentException("invalid base64 char");
        }
        return B64_INV[c];
    }

    static final class MiniJson {
        private final String src;
        private int pos;

        private MiniJson(String src) {
            this.src = src;
        }

        static Object parse(String json) {
            if (json == null) throw new IllegalArgumentException("null json");
            MiniJson p = new MiniJson(json);
            p.skipWs();
            Object val = p.readValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException("trailing json chars at " + p.pos);
            }
            return val;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object readValue() {
            skipWs();
            if (pos >= src.length()) throw new IllegalArgumentException("unexpected eof");
            char c = src.charAt(pos);
            if (c == '{') return readObject();
            if (c == '[') return readArray();
            if (c == '"') return readString();
            if (c == 't' && src.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (c == 'f' && src.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (c == 'n' && src.startsWith("null", pos)) { pos += 4; return null; }
            if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
            throw new IllegalArgumentException("unexpected char '" + c + "' at " + pos);
        }

        private Map<String, Object> readObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("expected key at " + pos);
                }
                String key = readString();
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected ':' at " + pos);
                }
                pos++;
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("unterminated object");
                char next = src.charAt(pos++);
                if (next == '}') return map;
                if (next != ',') throw new IllegalArgumentException("expected ',' or '}' at " + (pos - 1));
            }
        }

        private List<Object> readArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("unterminated array");
                char next = src.charAt(pos++);
                if (next == ']') return list;
                if (next != ',') throw new IllegalArgumentException("expected ',' or ']' at " + (pos - 1));
            }
        }

        private String readString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= src.length()) throw new IllegalArgumentException("unterminated escape");
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"':  sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/'); break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > src.length()) throw new IllegalArgumentException("short unicode escape");
                            int cp = Integer.parseInt(src.substring(pos, pos + 4), 16);
                            sb.append((char) cp);
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Number readNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    if ((c == '+' || c == '-') && src.charAt(pos - 1) != 'e' && src.charAt(pos - 1) != 'E') {
                        break;
                    }
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String num = src.substring(start, pos);
            if (isFloat) return Double.parseDouble(num);
            return Long.parseLong(num);
        }
    }
}

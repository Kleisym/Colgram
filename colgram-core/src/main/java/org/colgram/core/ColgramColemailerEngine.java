package org.colgram.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Embedded Kleisym/Colemailer v3.4.19 pure-Java engine:
 *   - Inline button parser ([Text](url) || [Text](cb:data))
 *   - 3-mode broadcaster scheduler (interval / counter / hybrid without catch-up bursts)
 *   - Named per-chat template rotations
 *   - Whitelist, mute scopes/modes (silent/delete/warn/ban), and native PeerNotifySettings quiet snapshots
 *   - Gatekeeper / safe verify-button & link extraction for Auto-Sub
 *   - Recent read/ping RPC diagnostic ring for .пингдиаг
 */
public final class ColgramColemailerEngine {

    public static final int MODE_INTERVAL = 0;
    public static final int MODE_COUNTER = 1;
    public static final int MODE_HYBRID = 2;

    public static final String DEFAULT_CAMPAIGN_NAME = "main";

    public static final int FILTER_SKIP_MUTED = 1;
    public static final int FILTER_SKIP_BOTS = 1 << 1;
    public static final int FILTER_SKIP_ARCHIVED = 1 << 2;
    public static final int FILTER_SKIP_READONLY_CHANNELS = 1 << 3;
    public static final int FILTER_DMS_ONLY = 1 << 4;
    public static final int FILTER_GROUPS_ONLY = 1 << 5;
    public static final int DEFAULT_FILTER_FLAGS = FILTER_SKIP_BOTS | FILTER_SKIP_READONLY_CHANNELS;

    public static final String DELIVERY_SENT = "sent";
    public static final String DELIVERY_FLOOD_WAIT = "FloodWait";
    public static final String DELIVERY_FAILED = "failed";
    public static final String DELIVERY_SKIPPED = "skipped";

    public static final String MUTE_SILENT = "silent";
    public static final String MUTE_DELETE = "delete";
    public static final String MUTE_WARN = "warn";
    public static final String MUTE_BAN = "ban";

    public static final int MAX_BUTTON_TEXT = 64;
    public static final int MAX_BUTTON_URL = 2048;
    public static final int MAX_CALLBACK_BYTES = 64;
    public static final int MAX_BUTTONS_PER_ROW = 8;
    public static final int MAX_BUTTON_ROWS = 100;

    private static final long MIN_INTERVAL_SEC = 10L;
    private static final long HYBRID_STALE_MIN_SEC = 1800L;

    private static final Pattern BUTTON_TOKEN_RE = Pattern.compile(
            "\\[\\s*([^\\[\\]\\n]{1,64}?)\\s*]\\s*(?:\\(\\s*([^\\s()]+)\\s*\\)|(?:->|=>)\\s*([^\\s]+))");
    private static final Pattern BETWEEN_BUTTONS_RE = Pattern.compile("^[\\s|]*$");

    private static final Pattern GATEKEEPER_RE[] = {
            p("чтобы\\s+(?:писать|отправлять\\s+сообщения)\\s+в\\s+(?:чат|группу)"),
            p("необходимо\\s+подписаться"),
            p("нужно\\s+подписаться"),
            p("подпишитесь\\s+на\\s+(?:канал|наш)"),
            p("обязательная\\s+подписка"),
            p("для\\s+доступа\\s+к\\s+чату"),
            p("пройдите\\s+капчу"),
            p("подтвердите,?\\s*что\\s+вы\\s+не\\s+(?:бот|робот)"),
            p("you\\s+must\\s+(?:join|subscribe)")
    };

    private static final Pattern VERIFY_BUTTON_RE = p(
            "(?:подписался|я подписался|проверить|готово|подтвердить|вступил|продолжить|я не бот|\\bcheck\\b|\\bdone\\b|\\bverify\\b|subscribed|not a bot)");
    private static final Pattern SUBSCRIBE_BUTTON_RE = p("(?:подпис(?:аться|ывайся)|вступ(?:ить|ай)|\\bjoin\\b|\\bsubscribe\\b)");
    private static final Pattern UNSAFE_BUTTON_LABEL_RE = p(
            "(?:оплат\\w*|плат[её]ж\\w*|\\bpay(?:ment)?\\b|checkout|invoice|кошел\\w*|wallet|крипт\\w*|crypto|\\bton\\b|\\busdt\\b|\\bbtc\\b|\\beth\\b|stars?\\b|звезд\\w*|донат\\w*|donate|купить|\\bbuy\\b|обмен\\w*|exchange|\\bclaim\\b|airdrop|подар\\w*|\\bgift\\b|казино|casino)");
    private static final Pattern UNSAFE_BUTTON_URL_RE = p(
            "(?:tonkeeper|wallet|crypto|cryptobot|payment|invoice|checkout|fragment|donat|casino|airdrop)|[?&](?:start|startapp|invoice|pay)=");

    private static final Pattern T_ME_LINK_RE = Pattern.compile(
            "(?:https?://)?(?:t\\.me|telegram\\.me)/((?:joinchat/|\\+)?)([a-zA-Z0-9_+\\-]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TG_JOIN_RE = Pattern.compile(
            "tg://join\\?invite=([a-zA-Z0-9_+\\-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MENTION_LINK_RE = Pattern.compile("@([a-zA-Z0-9_]{4,32})");
    private static final Pattern TRAILING_WS_RE = Pattern.compile("\\s+$");
    private static final Pattern LINK_TRAILING_PUNCT_RE = Pattern.compile("[/.,;:!?)\\]}>]+$");
    private static final Pattern SCHEDULE_TIME_RE = Pattern.compile(
            "(\\d+)\\s*(?:сек\\w*|sec\\w*|s\\b|мин\\w*|min\\w*|m\\b|час\\w*|hour\\w*|h\\b|дн\\w*|сут\\w*|day\\w*|d\\b)");
    private static final Pattern SCHEDULE_COUNTER_RE = Pattern.compile(
            "(\\d+)\\s*(?:сообщ\\w*|смс|пост\\w*|msg\\w*|messages?)");
    private static final Pattern SCHEDULE_BARE_NUM_RE = Pattern.compile("^\\d+$");
    private static final Pattern FLOOD_WAIT_RE = Pattern.compile(
            "(?:FLOOD_WAIT_|SLOWMODE_WAIT_|retry_after[\"']?\\s*[:=]\\s*)(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TEMPLATE_PLACEHOLDER_RE = Pattern.compile(
            "\\{(name|first_name|username|time)\\}");
    private static final Pattern NON_DIGITS_RE = Pattern.compile("[^0-9]");
    private static final Pattern INTERVAL_BAD_UNIT_RE = Pattern.compile(
            ".*\\d+\\s*(м|мин|m|min|ч|час|h|hr|hour).*");
    private static final Pattern INTERVAL_SPLIT_RE = Pattern.compile("[-\\s,]+");
    private static final Pattern INTERVAL_SEC_SUFFIX_RE = Pattern.compile("(сек|sec|с|s)$");
    private static final Pattern DIGITS_ONLY_RE = Pattern.compile("\\d+");
    private static final Pattern BATCH_SPLIT_RE = Pattern.compile("[\\s,/-]+");

    public static final class TextEntity {
        public final String type;
        public final int offset;
        public final int length;
        public final long documentId;
        public final String url;
        public final String language;
        public final boolean collapsed;
        public final long userId;

        public TextEntity(String type, int offset, int length, long documentId,
                          String url, String language, boolean collapsed, long userId) {
            this.type = type == null ? "" : type;
            this.offset = offset;
            this.length = length;
            this.documentId = documentId;
            this.url = url == null ? "" : url;
            this.language = language == null ? "" : language;
            this.collapsed = collapsed;
            this.userId = userId;
        }
    }

    public static final class RenderedTemplate {
        public final String text;
        public final List<TextEntity> entities;

        public RenderedTemplate(String text, List<TextEntity> entities) {
            this.text = text == null ? "" : text;
            this.entities = entities == null || entities.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(entities));
        }
    }

    private static final class ReplacementSpan {
        final int origStart;
        final int origEnd;
        final int newStart;
        final int newEnd;

        ReplacementSpan(int origStart, int origEnd, int newStart, int newEnd) {
            this.origStart = origStart;
            this.origEnd = origEnd;
            this.newStart = newStart;
            this.newEnd = newEnd;
        }
    }

    public static final class ButtonSpec {
        public final String text;
        public final String type; // "url" or "callback"
        public final String value;

        public ButtonSpec(String text, String type, String value) {
            this.text = text;
            this.type = type;
            this.value = value;
        }
    }

    public static final class ParsedPost {
        public final String body;
        public final List<List<ButtonSpec>> buttons;

        public ParsedPost(String body, List<List<ButtonSpec>> buttons) {
            this.body = body;
            this.buttons = buttons;
        }
    }

    public static final class ScheduleSpec {
        public final int mode;
        public final long intervalSec;
        public final int counterThreshold;

        public ScheduleSpec(int mode, long intervalSec, int counterThreshold) {
            this.mode = mode;
            this.intervalSec = intervalSec;
            this.counterThreshold = counterThreshold;
        }
    }

    public static final class BroadcastCampaign {
        public final String name;
        public String text;
        public int mode;
        public long intervalSec;
        public int counterThreshold;
        public String folderName;
        public final LinkedHashSet<Long> targetChats = new LinkedHashSet<>();
        public final Map<Long, Integer> chatCounters = new ConcurrentHashMap<>();
        public final Map<Long, Long> chatCounterUpdatedAt = new ConcurrentHashMap<>();
        public final Map<Long, Long> chatLastSentAt = new ConcurrentHashMap<>();
        public final List<List<ButtonSpec>> buttons = new ArrayList<>();
        public volatile boolean disablePreview;
        public volatile boolean enabled = true;
        /** Account slot that owns this campaign (-1 = legacy/unassigned, >=0 = pinned to that account). */
        public volatile int ownerAccount = -1;
        public volatile int sentCount = 0;
        public volatile int failedCount = 0;
        public volatile String lastError = "";
        public final LinkedHashSet<Integer> folderIds = new LinkedHashSet<>();
        public final LinkedHashSet<String> folderNames = new LinkedHashSet<>();
        public final LinkedHashSet<Long> includeChatIds = new LinkedHashSet<>();
        public final LinkedHashSet<Long> excludeChatIds = new LinkedHashSet<>();
        public volatile int filterFlags = DEFAULT_FILTER_FLAGS;
        public volatile int minDelaySec = 2;
        public volatile int maxDelaySec = 5;
        public volatile int batchSize = 10;
        public volatile int batchPauseSec = 30;
        public volatile int repeatIntervalMin = 0;
        public volatile int autoDeleteSec = 0;
        public volatile String mediaPath = "";
        public final List<TextEntity> entities = new ArrayList<>();
        public volatile String entitiesJson = "";
        final Object counterLock = new Object();
        private volatile Set<Long> targetChatsSnapshot = Collections.emptySet();
        private volatile List<List<ButtonSpec>> buttonsSnapshot = Collections.emptyList();
        private volatile List<TextEntity> entitiesSnapshot = Collections.emptyList();

        public BroadcastCampaign(String name, String text, int mode, long intervalSec,
                                 int counterThreshold, String folderName) {
            this.name = name;
            this.text = text == null ? "" : text;
            this.mode = mode;
            this.intervalSec = intervalSec;
            this.counterThreshold = counterThreshold;
            this.folderName = folderName == null ? "" : folderName.trim();
            if (!this.folderName.isEmpty()) {
                this.folderNames.add(this.folderName);
            }
        }

        void refreshTargetSnapshot() {
            targetChatsSnapshot = targetChats.isEmpty()
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(targetChats));
            if (buttons.isEmpty()) {
                buttonsSnapshot = Collections.emptyList();
            } else {
                List<List<ButtonSpec>> copy = new ArrayList<>(buttons.size());
                for (List<ButtonSpec> row : buttons) {
                    copy.add(row == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(row)));
                }
                buttonsSnapshot = Collections.unmodifiableList(copy);
            }
            if (entities.isEmpty()) {
                entitiesSnapshot = Collections.emptyList();
                entitiesJson = "";
            } else {
                List<TextEntity> eCopy = new ArrayList<>(entities.size());
                for (TextEntity te : entities) {
                    if (te != null && !te.type.isEmpty() && te.offset >= 0 && te.length > 0) {
                        eCopy.add(te);
                    }
                }
                entitiesSnapshot = eCopy.isEmpty()
                        ? Collections.emptyList()
                        : Collections.unmodifiableList(eCopy);
                entitiesJson = serializeEntitiesJson(entitiesSnapshot);
            }
        }

        Set<Long> fastTargets() {
            return targetChatsSnapshot;
        }

        public Set<Long> getTargetChatsSnapshot() {
            return targetChatsSnapshot;
        }

        public List<List<ButtonSpec>> getButtonsSnapshot() {
            return buttonsSnapshot;
        }

        public List<TextEntity> getEntitiesSnapshot() {
            return entitiesSnapshot;
        }

        public void setEntities(List<TextEntity> list) {
            entities.clear();
            if (list != null) {
                for (TextEntity te : list) {
                    if (te != null && !te.type.isEmpty() && te.offset >= 0 && te.length > 0) {
                        entities.add(te);
                    }
                }
            }
            entitiesSnapshot = entities.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(entities));
            entitiesJson = serializeEntitiesJson(entitiesSnapshot);
        }
    }

    public static final class DialogCandidate {
        public final long dialogId;
        public final String title;
        public final String username;
        public final boolean muted;
        public final boolean bot;
        public final boolean archived;
        public final boolean readOnlyChannel;
        public final boolean isDm;
        public final boolean isGroup;

        public DialogCandidate(long dialogId, String title, String username,
                               boolean muted, boolean bot, boolean archived,
                               boolean readOnlyChannel, boolean isDm, boolean isGroup) {
            this.dialogId = dialogId;
            this.title = title == null ? "" : title;
            this.username = username == null ? "" : username;
            this.muted = muted;
            this.bot = bot;
            this.archived = archived;
            this.readOnlyChannel = readOnlyChannel;
            this.isDm = isDm;
            this.isGroup = isGroup;
        }
    }

    public static final class DeliveryEntry {
        public final long timestampMs;
        public final String campaignName;
        public final long dialogId;
        public final String chatTitle;
        public final String status;
        public final String detail;

        public DeliveryEntry(long timestampMs, String campaignName, long dialogId,
                             String chatTitle, String status, String detail) {
            this.timestampMs = timestampMs;
            this.campaignName = campaignName == null ? "" : campaignName;
            this.dialogId = dialogId;
            this.chatTitle = chatTitle == null ? "" : chatTitle;
            this.status = status == null ? DELIVERY_FAILED : status;
            this.detail = detail == null ? "" : detail;
        }
    }

    public static final class BangCommand {
        public final String action;
        public final String rawArg;
        public final int intA;
        public final int intB;
        public final boolean valid;
        public final String error;
        public final int bodyOffset;

        public BangCommand(String action, String rawArg, int intA, int intB, boolean valid, String error) {
            this(action, rawArg, intA, intB, valid, error, -1);
        }

        public BangCommand(String action, String rawArg, int intA, int intB, boolean valid, String error, int bodyOffset) {
            this.action = action;
            this.rawArg = rawArg == null ? "" : rawArg;
            this.intA = intA;
            this.intB = intB;
            this.valid = valid;
            this.error = error == null ? "" : error;
            this.bodyOffset = bodyOffset;
        }
    }

    public static final class BroadcastDueEvent {
        public final BroadcastCampaign campaign;
        public final long chatId;

        public BroadcastDueEvent(BroadcastCampaign campaign, long chatId) {
            this.campaign = campaign;
            this.chatId = chatId;
        }
    }

    public static final class MuteRule {
        public final long senderId;
        public final long scopeChatId; // 0 = global, negative/nonzero = scoped to chat
        public final boolean wholeChat;
        public final String mode; // silent / delete / warn / ban

        public MuteRule(long senderId, long scopeChatId, boolean wholeChat, String mode) {
            this.senderId = senderId;
            this.scopeChatId = scopeChatId;
            this.wholeChat = wholeChat;
            this.mode = normalizeMuteMode(mode);
        }
    }

    public static final class QuietSnapshot {
        public final long dialogId;
        public final int prevNotifyType;
        public final int prevMuteUntil;
        public final boolean prevSilent;
        public final boolean prevShowPreviews;
        public final String prevSoundTitle;
        public final String prevSoundPath;
        public final long prevSoundDocId;

        public QuietSnapshot(long dialogId, int prevNotifyType, int prevMuteUntil, boolean prevSilent,
                             boolean prevShowPreviews, String prevSoundTitle, String prevSoundPath, long prevSoundDocId) {
            this.dialogId = dialogId;
            this.prevNotifyType = prevNotifyType;
            this.prevMuteUntil = prevMuteUntil;
            this.prevSilent = prevSilent;
            this.prevShowPreviews = prevShowPreviews;
            this.prevSoundTitle = prevSoundTitle == null ? "" : prevSoundTitle;
            this.prevSoundPath = prevSoundPath == null ? "" : prevSoundPath;
            this.prevSoundDocId = prevSoundDocId;
        }
    }

    public static final class RotationRule {
        public final String name;
        public final List<String> campaignNames;
        public final Map<Long, Integer> chatCursor = new HashMap<>();

        public RotationRule(String name, List<String> campaignNames) {
            this.name = name;
            this.campaignNames = new ArrayList<>(campaignNames);
        }
    }

    private static final class PingRpcRecord {
        final long dialogId;
        final String stage;
        final boolean ok;
        final String detail;
        final long timestampSec;

        PingRpcRecord(long dialogId, String stage, boolean ok, String detail, long timestampSec) {
            this.dialogId = dialogId;
            this.stage = stage;
            this.ok = ok;
            this.detail = detail == null ? "" : detail;
            this.timestampSec = timestampSec;
        }
    }

    private static volatile ColgramColemailerEngine instance;

    private final Map<String, BroadcastCampaign> campaigns = new LinkedHashMap<>();
    private final Map<String, RotationRule> rotations = new LinkedHashMap<>();
    private final Set<Long> whitelist = new LinkedHashSet<>();
    private final Map<String, MuteRule> muteRules = new LinkedHashMap<>();
    private final Map<Long, QuietSnapshot> quietSnapshots = new LinkedHashMap<>();
    private final List<PingRpcRecord> rpcHistory = new ArrayList<>();
    private final List<DeliveryEntry> deliveryLog = new ArrayList<>();
    private static final int MAX_DELIVERY_LOG = 1024;
    public static final int MAX_FLOOD_BACKOFF_ENTRIES = 512;
    public static final int MAX_INFLIGHT_LEASE_ENTRIES = 512;
    public static final int MAX_FOLDER_TARGETS_CACHE = 128;
    public static final int MAX_QUIET_SNAPSHOTS = 512;
    public static final int MAX_ROTATION_CURSORS = 2048;
    public static final int MAX_CAMPAIGN_CHAT_TRACKING = 4096;
    private static final long PERSIST_DEBOUNCE_MS = 5_000L;
    private static final long PERSIST_DEBOUNCE_COOL_BG_MS = 15_000L;

    // Lazy idle-expiring single background thread for debounced state serialization (0 threads when idle).
    private static volatile ScheduledThreadPoolExecutor persistExecutor;
    private static volatile java.util.concurrent.ScheduledFuture<?> pendingPersistFuture;
    private final AtomicBoolean persistPending = new AtomicBoolean(false);

    // Lock-free hot-path caches (zero SharedPreferences I/O or lock contention per incoming message)
    private final Set<Long> whitelistFast = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, MuteRule> muteRulesFast = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> dmAutoDeleteMuted = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Long> selfUserIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Long>> folderTargetsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> floodWaitUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> inFlightLeaseUntilMs = new ConcurrentHashMap<>();
    private final AtomicInteger activeCampaignCount = new AtomicInteger(0);
    private final AtomicInteger activeCounterCampaignCount = new AtomicInteger(0);
    private volatile List<BroadcastCampaign> campaignsSnapshot = Collections.emptyList();

    private final boolean persistent;
    private boolean loadedFromConfig = false;

    private ColgramColemailerEngine(boolean persistent) {
        this.persistent = persistent;
    }

    public static ColgramColemailerEngine getInstance() {
        ColgramColemailerEngine local = instance;
        if (local != null) {
            return local;
        }
        synchronized (ColgramColemailerEngine.class) {
            local = instance;
            if (local == null) {
                local = new ColgramColemailerEngine(true);
                String raw = ColgramConfig.getColemailerState();
                local.loadedFromConfig = true;
                if (raw != null && !raw.isEmpty()) {
                    local.deserializeIntoSelf(raw);
                }
                instance = local;
            }
            return local;
        }
    }

    /** Creates an isolated instance for deterministic JVM unit tests without touching preferences. */
    public static ColgramColemailerEngine newStandaloneForTest() {
        ColgramColemailerEngine eng = new ColgramColemailerEngine(false);
        eng.loadedFromConfig = true;
        return eng;
    }

    private static Pattern p(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    public static String normalizeMuteMode(String mode) {
        if (mode == null) return MUTE_SILENT;
        String low = mode.trim().toLowerCase(Locale.ROOT);
        if (low.startsWith("удал") || low.equals("del") || low.equals(MUTE_DELETE)) return MUTE_DELETE;
        if (low.startsWith("варн") || low.equals(MUTE_WARN)) return MUTE_WARN;
        if (low.startsWith("бан") || low.equals(MUTE_BAN)) return MUTE_BAN;
        return MUTE_SILENT;
    }

    // --- Button layout parser ([Text](https://...) || [Text](cb:data)) ---

    public static List<ButtonSpec> parseButtonRow(String line) {
        if (line == null) return null;
        String stripped = line.trim();
        if (!stripped.startsWith("[")) return null;
        Matcher m = BUTTON_TOKEN_RE.matcher(stripped);
        List<ButtonSpec> row = new ArrayList<>();
        int pos = 0;
        while (m.find()) {
            if (!BETWEEN_BUTTONS_RE.matcher(stripped.substring(pos, m.start())).matches()) {
                return null;
            }
            pos = m.end();
            String label = m.group(1) != null ? m.group(1).trim() : "";
            String target = m.group(2) != null ? m.group(2).trim() : (m.group(3) != null ? m.group(3).trim() : "");
            if (label.isEmpty() || label.length() > MAX_BUTTON_TEXT) {
                throw new IllegalArgumentException("Неверная длина подписи кнопки: " + label);
            }
            ButtonSpec spec = classifyButton(label, target);
            row.add(spec);
            if (row.size() > MAX_BUTTONS_PER_ROW) {
                throw new IllegalArgumentException("В ряду не более " + MAX_BUTTONS_PER_ROW + " кнопок");
            }
        }
        if (row.isEmpty() || !BETWEEN_BUTTONS_RE.matcher(stripped.substring(pos)).matches()) {
            return null;
        }
        return row;
    }

    private static ButtonSpec classifyButton(String label, String target) {
        String low = target.toLowerCase(Locale.ROOT);
        if (low.startsWith("cb:") || low.startsWith("callback:") || low.startsWith("callback_data:")) {
            int idx = target.indexOf(':');
            String data = target.substring(idx + 1).trim();
            if (data.isEmpty() || data.getBytes(StandardCharsets.UTF_8).length > MAX_CALLBACK_BYTES) {
                throw new IllegalArgumentException("Неверные callback-данные кнопки");
            }
            return new ButtonSpec(label, "callback", data);
        }
        if (low.startsWith("http://") || low.startsWith("https://")
                || low.startsWith("tg://") || low.startsWith("mailto:") || low.startsWith("tel:")) {
            if (target.length() > MAX_BUTTON_URL) {
                throw new IllegalArgumentException("Слишком длинная ссылка кнопки");
            }
            return new ButtonSpec(label, "url", target);
        }
        throw new IllegalArgumentException("Неподдерживаемая цель кнопки: " + target);
    }

    public static List<List<ButtonSpec>> parseButtonLayout(String layoutText) {
        if (layoutText == null || layoutText.trim().isEmpty()) return Collections.emptyList();
        List<List<ButtonSpec>> rows = new ArrayList<>();
        for (String line : layoutText.split("\\r?\\n")) {
            if (line.trim().isEmpty()) continue;
            List<ButtonSpec> row = parseButtonRow(line);
            if (row == null) {
                throw new IllegalArgumentException("Ожидался формат [Текст](ссылка): " + line);
            }
            rows.add(row);
            if (rows.size() > MAX_BUTTON_ROWS) {
                throw new IllegalArgumentException("Максимум " + MAX_BUTTON_ROWS + " рядов кнопок");
            }
        }
        return rows;
    }

    /** Separates trailing button lines from post text while preserving body formatting. */
    public static ParsedPost extractButtonsFromPost(String payload) {
        if (payload == null || payload.isEmpty()) return new ParsedPost("", Collections.emptyList());
        String[] lines = payload.split("\\r?\\n", -1);
        List<List<ButtonSpec>> trailing = new ArrayList<>();
        int cut = lines.length;
        for (int i = lines.length - 1; i >= 0; i--) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty()) {
                if (!trailing.isEmpty()) break;
                cut = i;
                continue;
            }
            try {
                List<ButtonSpec> row = parseButtonRow(trimmed);
                if (row == null) break;
                trailing.add(0, row);
                cut = i;
            } catch (IllegalArgumentException ignored) {
                break;
            }
        }
        if (trailing.isEmpty()) return new ParsedPost(payload, Collections.emptyList());
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < cut; i++) {
            if (i > 0) body.append('\n');
            body.append(lines[i]);
        }
        return new ParsedPost(TRAILING_WS_RE.matcher(body.toString()).replaceAll(""), trailing);
    }

    public static String formatButtonsPreview(List<List<ButtonSpec>> rows) {
        if (rows == null || rows.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (List<ButtonSpec> row : rows) {
            if (row == null || row.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            for (int i = 0; i < row.size(); i++) {
                ButtonSpec b = row.get(i);
                if (i > 0) sb.append(" || ");
                sb.append('[').append(b.text).append("](");
                if ("callback".equals(b.type)) sb.append("cb:");
                sb.append(b.value).append(')');
            }
        }
        return sb.toString();
    }

    /** Converts button rows into Telegram Bot API InlineKeyboardMarkup JSON without org.json dependency. */
    public static String toBotApiReplyMarkupJson(List<List<ButtonSpec>> rows) {
        if (rows == null || rows.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("{\"inline_keyboard\":[");
        boolean firstRow = true;
        for (List<ButtonSpec> row : rows) {
            if (row == null || row.isEmpty()) continue;
            if (!firstRow) sb.append(',');
            firstRow = false;
            sb.append('[');
            boolean firstBtn = true;
            for (ButtonSpec b : row) {
                if (!firstBtn) sb.append(',');
                firstBtn = false;
                sb.append("{\"text\":\"").append(jsonEsc(b.text)).append("\",");
                if ("callback".equals(b.type)) {
                    sb.append("\"callback_data\":\"").append(jsonEsc(b.value)).append("\"}");
                } else {
                    sb.append("\"url\":\"").append(jsonEsc(b.value)).append("\"}");
                }
            }
            sb.append(']');
        }
        sb.append("]}");
        return sb.toString();
    }

    // --- Schedule parsing & scheduler ---

    private static long parseClampedLong(String s, long fallback, long maxVal) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            long v = Long.parseLong(s);
            if (v < 0L) return fallback;
            return Math.min(v, maxVal);
        } catch (NumberFormatException ignored) {
            return maxVal;
        }
    }

    private static int parseClampedInt(String s, int fallback, int minVal, int maxVal) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            long v = Long.parseLong(s);
            if (v < minVal) return minVal;
            if (v > maxVal) return maxVal;
            return (int) v;
        } catch (NumberFormatException ignored) {
            return maxVal;
        }
    }

    public static ScheduleSpec parseSchedule(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new ScheduleSpec(MODE_INTERVAL, 600L, 0);
        }
        String clean = raw.toLowerCase(Locale.ROOT).trim();
        long intervalSec = 0L;
        int counterThreshold = 0;
        final long MAX_INTERVAL_SEC = 365L * 86400L;

        Matcher timeM = SCHEDULE_TIME_RE.matcher(clean);
        while (timeM.find()) {
            long val = parseClampedLong(timeM.group(1), 0L, MAX_INTERVAL_SEC);
            String unit = timeM.group(0).toLowerCase(Locale.ROOT);
            long add = 0L;
            if (unit.contains("мин") || unit.contains("min")) add = Math.min(MAX_INTERVAL_SEC, val * 60L);
            else if (unit.contains("час") || unit.contains("hour")) add = Math.min(MAX_INTERVAL_SEC, val * 3600L);
            else if (unit.contains("дн") || unit.contains("сут") || unit.contains("day")) add = Math.min(MAX_INTERVAL_SEC, val * 86400L);
            else if (unit.contains("сек") || unit.contains("sec") || unit.endsWith("s")) add = val;
            else if (unit.endsWith("m")) add = Math.min(MAX_INTERVAL_SEC, val * 60L);
            else if (unit.endsWith("h")) add = Math.min(MAX_INTERVAL_SEC, val * 3600L);
            else if (unit.endsWith("d")) add = Math.min(MAX_INTERVAL_SEC, val * 86400L);
            intervalSec = Math.min(MAX_INTERVAL_SEC, intervalSec + add);
        }

        Matcher cntM = SCHEDULE_COUNTER_RE.matcher(clean);
        if (cntM.find()) {
            counterThreshold = parseClampedInt(cntM.group(1), 1, 1, 100_000);
        }

        if (intervalSec > 0 && counterThreshold > 0) {
            return new ScheduleSpec(MODE_HYBRID, Math.max(MIN_INTERVAL_SEC, intervalSec), counterThreshold);
        }
        if (counterThreshold > 0) {
            return new ScheduleSpec(MODE_COUNTER, 0L, counterThreshold);
        }
        if (intervalSec <= 0) {
            Matcher bare = SCHEDULE_BARE_NUM_RE.matcher(clean);
            intervalSec = bare.find()
                    ? Math.min(MAX_INTERVAL_SEC, parseClampedLong(clean, 10L, MAX_INTERVAL_SEC / 60L) * 60L)
                    : 600L;
        }
        return new ScheduleSpec(MODE_INTERVAL, Math.max(MIN_INTERVAL_SEC, intervalSec), 0);
    }

    private static boolean hasCampaignPayload(BroadcastCampaign c) {
        return c != null && (!c.text.isEmpty() || !c.mediaPath.isEmpty());
    }

    /**
     * Returns true for manual-only campaigns (MODE_INTERVAL with repeatIntervalMin == 0
     * and either intervalSec == 0 or the default "main" UI campaign) that must NEVER
     * auto-repeat on the background scheduler.
     */
    public static boolean isManualOnlyCampaign(BroadcastCampaign c) {
        if (c == null) return false;
        if (c.mode != MODE_INTERVAL) return false;
        if (c.repeatIntervalMin > 0) return false;
        return c.intervalSec <= 0L || DEFAULT_CAMPAIGN_NAME.equals(c.name);
    }

    private static void normalizeManualOnlyCampaign(BroadcastCampaign c) {
        if (c == null) return;
        if (isManualOnlyCampaign(c)) {
            c.intervalSec = 0L;
            c.enabled = false;
        }
    }

    private void recomputeActiveCampaignCountLocked() {
        int active = 0;
        int activeCounters = 0;
        for (BroadcastCampaign c : campaigns.values()) {
            if (c != null && c.enabled && !isManualOnlyCampaign(c) && hasCampaignPayload(c)) {
                active++;
                if (c.mode != MODE_INTERVAL) {
                    activeCounters++;
                }
            }
        }
        activeCampaignCount.set(active);
        activeCounterCampaignCount.set(activeCounters);
        campaignsSnapshot = campaigns.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(campaigns.values()));
    }

    /** Dispatches a Colemailer event to ColgramNotificationCenter when running on device. */
    public void notifyBroadcastEvent(String summary, boolean isError) {
        if (!persistent || summary == null || summary.trim().isEmpty()) return;
        try {
            ColgramNotificationCenter.notifyColemailerEvent("Рассыльщик Colgram", summary.trim(), isError);
        } catch (Throwable ignored) {}
    }

    public synchronized void recordCampaignDispatchOutcome(String campaignName, boolean success, String error) {
        if (campaignName == null || campaignName.isEmpty()) return;
        BroadcastCampaign c = campaigns.get(campaignName);
        if (c == null) return;
        if (success) {
            c.sentCount++;
            c.lastError = "";
        } else {
            c.failedCount++;
            c.lastError = error == null ? "" : error;
            notifyBroadcastEvent("Ошибка кампании «" + campaignName + "»: "
                    + (c.lastError.isEmpty() ? "сбой отправки" : c.lastError), true);
        }
        persistIfBound();
    }

    /** Rolls back a prematurely counted client send when MTProto asynchronously rejects it. */
    public synchronized void rollbackClientSendAndRecordFailure(String campaignName, long chatId,
                                                              long prevLastSentSec, String error) {
        if (campaignName == null || campaignName.isEmpty()) return;
        BroadcastCampaign c = campaigns.get(campaignName);
        if (c == null) return;
        if (c.sentCount > 0) c.sentCount--;
        c.failedCount++;
        c.lastError = error == null ? "" : error;
        synchronized (c.counterLock) {
            if (prevLastSentSec > 0L) {
                c.chatLastSentAt.put(chatId, prevLastSentSec);
            } else {
                c.chatLastSentAt.remove(chatId);
            }
        }
        persistIfBound();
    }

    public synchronized BroadcastCampaign getOrCreateDefaultCampaign(int account) {
        BroadcastCampaign existing = campaigns.get(DEFAULT_CAMPAIGN_NAME);
        if (existing != null) {
            if (account >= 0 && existing.ownerAccount < 0) {
                existing.ownerAccount = account;
            }
            normalizeManualOnlyCampaign(existing);
            return existing;
        }
        BroadcastCampaign created = new BroadcastCampaign(DEFAULT_CAMPAIGN_NAME, "", MODE_INTERVAL, 0L, 0, "");
        created.ownerAccount = account;
        created.repeatIntervalMin = 0;
        created.enabled = false;
        created.refreshTargetSnapshot();
        campaigns.put(DEFAULT_CAMPAIGN_NAME, created);
        recomputeActiveCampaignCountLocked();
        persistIfBound();
        return created;
    }

    public synchronized void resetCampaignSettings(String campaignName) {
        BroadcastCampaign c = getCampaign(campaignName);
        if (c == null) return;
        c.text = "";
        c.mode = MODE_INTERVAL;
        c.intervalSec = 0L;
        c.counterThreshold = 0;
        c.folderName = "";
        c.folderIds.clear();
        c.folderNames.clear();
        c.includeChatIds.clear();
        c.excludeChatIds.clear();
        c.targetChats.clear();
        c.buttons.clear();
        c.filterFlags = DEFAULT_FILTER_FLAGS;
        c.minDelaySec = 2;
        c.maxDelaySec = 5;
        c.batchSize = 10;
        c.batchPauseSec = 30;
        c.repeatIntervalMin = 0;
        c.autoDeleteSec = 0;
        c.mediaPath = "";
        c.entities.clear();
        c.entitiesJson = "";
        c.enabled = false;
        c.refreshTargetSnapshot();
        recomputeActiveCampaignCountLocked();
        persistIfBound();
    }

    public Set<String> collectNeededFolderNames(int account) {
        if (activeCampaignCount.get() == 0) {
            return Collections.emptySet();
        }
        List<BroadcastCampaign> snapshot = campaignsSnapshot;
        if (snapshot.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> folders = null;
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            BroadcastCampaign c = snapshot.get(i);
            if (c == null || !c.enabled || (c.text.isEmpty() && (c.mediaPath == null || c.mediaPath.isEmpty()))) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            if (c.folderName != null && !c.folderName.trim().isEmpty()) {
                if (folders == null) folders = new LinkedHashSet<>();
                folders.add(c.folderName.trim().toLowerCase(Locale.ROOT));
            }
            synchronized (this) {
                for (String fn : c.folderNames) {
                    if (fn != null && !fn.trim().isEmpty()) {
                        if (folders == null) folders = new LinkedHashSet<>();
                        folders.add(fn.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return folders != null ? folders : Collections.emptySet();
    }

    public synchronized Set<Integer> collectNeededFolderIds(int account) {
        if (activeCampaignCount.get() == 0) {
            return Collections.emptySet();
        }
        Set<Integer> ids = null;
        for (BroadcastCampaign c : campaigns.values()) {
            if (c == null || !c.enabled || (c.text.isEmpty() && (c.mediaPath == null || c.mediaPath.isEmpty()))) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            for (Integer fid : c.folderIds) {
                if (fid != null && fid > 0) {
                    if (ids == null) ids = new LinkedHashSet<>();
                    ids.add(fid);
                }
            }
        }
        return ids != null ? ids : Collections.emptySet();
    }

    public int getActiveCampaignCount() {
        return activeCampaignCount.get();
    }

    public int getActiveCounterCampaignCount() {
        return activeCounterCampaignCount.get();
    }

    public boolean hasActiveCampaigns() {
        return activeCampaignCount.get() > 0;
    }

    // --- CG43: authoritative background-broadcast predicate (pure Java, read by FGS / tgnet pause gate) ---

    private static final AtomicBoolean LIVE_RUN_ACTIVE = new AtomicBoolean(false);
    private static volatile java.lang.reflect.Method broadcasterEnabledMethod;
    private static volatile boolean broadcasterEnabledResolved;

    /** Mirrors the bridge's live manual run state (running && !paused) for colgram-core without reflection. */
    public static void setLiveRunActive(boolean active) {
        LIVE_RUN_ACTIVE.set(active);
        if (!active) {
            ColgramColemailerEngine inst = instance;
            if (inst != null) {
                inst.flushPersistNow();
            }
        }
    }

    public static boolean isLiveRunActive() {
        return LIVE_RUN_ACTIVE.get();
    }

    /** Pure decision kernel: live manual run, or broadcaster ON with at least one schedulable campaign. */
    public static boolean computeBackgroundBroadcastActive(boolean liveRunActive,
                                                           boolean broadcasterEnabled,
                                                           boolean hasActiveCampaigns) {
        return liveRunActive || (broadcasterEnabled && hasActiveCampaigns);
    }

    /**
     * ColgramConfig.isBroadcasterEnabled() resolved reflectively so standalone JVM probes that stub
     * ColgramConfig with only the state accessors keep compiling this engine unchanged.
     */
    private static boolean isBroadcasterEnabledSafe() {
        java.lang.reflect.Method m = broadcasterEnabledMethod;
        if (m == null && !broadcasterEnabledResolved) {
            try {
                m = ColgramConfig.class.getMethod("isBroadcasterEnabled");
                broadcasterEnabledMethod = m;
            } catch (Throwable ignored) {
                m = null;
            }
            broadcasterEnabledResolved = true;
        }
        if (m == null) return false;
        try {
            return Boolean.TRUE.equals(m.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * True while a manual run is live OR the broadcaster is ON with active scheduled campaigns.
     * hasActiveCampaigns() already excludes CG41 manual-only, paused/disabled and empty-payload campaigns.
     * The engine singleton is only touched once the broadcaster flag is ON (i.e. prefs are loaded).
     */
    public static boolean isBackgroundBroadcastActive() {
        if (LIVE_RUN_ACTIVE.get()) return true;
        if (!isBroadcasterEnabledSafe()) return false;
        try {
            return computeBackgroundBroadcastActive(false, true, getInstance().hasActiveCampaigns());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized int getActiveCampaignCount(int account) {
        if (activeCampaignCount.get() == 0) return 0;
        int active = 0;
        for (BroadcastCampaign c : campaigns.values()) {
            if (c == null || !c.enabled || isManualOnlyCampaign(c) || !hasCampaignPayload(c)) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            active++;
        }
        return active;
    }

    public boolean hasActiveCampaigns(int account) {
        return getActiveCampaignCount(account) > 0;
    }

    public synchronized void addOrUpdateCampaign(BroadcastCampaign campaign) {
        if (campaign == null || campaign.name.trim().isEmpty()) return;
        normalizeManualOnlyCampaign(campaign);
        campaign.refreshTargetSnapshot();
        campaigns.put(campaign.name.trim(), campaign);
        recomputeActiveCampaignCountLocked();
        persistIfBound();
    }

    public synchronized boolean removeCampaign(String name) {
        if (name == null) return false;
        String trimmed = name.trim();
        boolean removed = campaigns.remove(trimmed) != null;
        if (removed) {
            releaseCampaignInFlightLeases(trimmed);
            recomputeActiveCampaignCountLocked();
            persistIfBound();
        }
        return removed;
    }

    public synchronized BroadcastCampaign getCampaign(String name) {
        return name == null ? null : campaigns.get(name.trim());
    }

    public synchronized List<BroadcastCampaign> listCampaigns() {
        return new ArrayList<>(campaigns.values());
    }

    public static boolean isSavedBroadcastCampaign(BroadcastCampaign c) {
        if (c == null) return false;
        return !DEFAULT_CAMPAIGN_NAME.equals(c.name)
                || hasCampaignPayload(c)
                || !c.targetChats.isEmpty()
                || !c.includeChatIds.isEmpty()
                || !c.folderIds.isEmpty()
                || !c.folderNames.isEmpty()
                || (c.folderName != null && !c.folderName.isEmpty());
    }

    public synchronized List<BroadcastCampaign> listSavedCampaigns(int account) {
        List<BroadcastCampaign> out = new ArrayList<>();
        for (BroadcastCampaign c : campaigns.values()) {
            if (!isSavedBroadcastCampaign(c)) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            out.add(c);
        }
        return out;
    }

    public static boolean campaignTargetsDialog(BroadcastCampaign c, long dialogId) {
        if (c == null || dialogId == 0L) return false;
        if (c.excludeChatIds.contains(dialogId)) return false;
        return c.targetChats.contains(dialogId) || c.includeChatIds.contains(dialogId);
    }

    public synchronized List<BroadcastCampaign> getCampaignsForDialog(long dialogId) {
        return getCampaignsForDialog(-1, dialogId);
    }

    public synchronized List<BroadcastCampaign> getCampaignsForDialog(int account, long dialogId) {
        if (dialogId == 0L || campaigns.isEmpty()) return Collections.emptyList();
        List<BroadcastCampaign> out = new ArrayList<>();
        for (BroadcastCampaign c : campaigns.values()) {
            if (c == null) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            if (campaignTargetsDialog(c, dialogId)) {
                out.add(c);
            }
        }
        return out;
    }

    public synchronized List<BroadcastCampaign> getActiveCampaignsForDialog(long dialogId) {
        return getActiveCampaignsForDialog(-1, dialogId);
    }

    public synchronized List<BroadcastCampaign> getActiveCampaignsForDialog(int account, long dialogId) {
        if (dialogId == 0L || activeCampaignCount.get() == 0) return Collections.emptyList();
        List<BroadcastCampaign> out = new ArrayList<>();
        for (BroadcastCampaign c : campaigns.values()) {
            if (c == null || !c.enabled || isManualOnlyCampaign(c) || !hasCampaignPayload(c)) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            if (campaignTargetsDialog(c, dialogId)) {
                out.add(c);
            }
        }
        return out;
    }

    public synchronized boolean setCampaignEnabled(String name, boolean enabled) {
        BroadcastCampaign c = getCampaign(name);
        if (c == null) return false;
        if (enabled && isManualOnlyCampaign(c)) {
            normalizeManualOnlyCampaign(c);
            recomputeActiveCampaignCountLocked();
            persistIfBound();
            return false;
        }
        c.enabled = enabled;
        if (!enabled) {
            releaseCampaignInFlightLeases(c.name);
        }
        recomputeActiveCampaignCountLocked();
        persistIfBound();
        if (!enabled) {
            flushPersistNow();
        }
        return true;
    }

    public synchronized int setCampaignsEnabledByName(List<String> names, boolean enabled) {
        if (names == null || names.isEmpty()) return 0;
        int changed = 0;
        for (String name : names) {
            BroadcastCampaign c = getCampaign(name);
            if (c == null || c.enabled == enabled) continue;
            if (enabled && isManualOnlyCampaign(c)) {
                normalizeManualOnlyCampaign(c);
                continue;
            }
            c.enabled = enabled;
            if (!enabled) {
                releaseCampaignInFlightLeases(c.name);
            }
            changed++;
        }
        if (changed > 0) {
            recomputeActiveCampaignCountLocked();
            persistIfBound();
        }
        return changed;
    }

    /** Pauses all active campaigns targeting dialogId without deleting or resetting any saved fields. */
    public synchronized List<String> pauseCampaignsForDialogNames(int account, long dialogId) {
        if (dialogId == 0L || campaigns.isEmpty()) return Collections.emptyList();
        List<String> paused = new ArrayList<>();
        for (BroadcastCampaign c : campaigns.values()) {
            if (c == null || !c.enabled) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            if (campaignTargetsDialog(c, dialogId)) {
                c.enabled = false;
                releaseCampaignInFlightLeases(c.name);
                paused.add(c.name);
            }
        }
        if (!paused.isEmpty()) {
            recomputeActiveCampaignCountLocked();
            persistIfBound();
            flushPersistNow();
        }
        return paused;
    }

    public synchronized int pauseCampaignsForDialog(long dialogId) {
        return pauseCampaignsForDialogNames(-1, dialogId).size();
    }

    public synchronized int pauseCampaignsForDialog(int account, long dialogId) {
        return pauseCampaignsForDialogNames(account, dialogId).size();
    }

    /** Re-enables all paused saved campaigns targeting dialogId without altering their settings. */
    public synchronized List<String> resumeCampaignsForDialogNames(int account, long dialogId) {
        if (dialogId == 0L || campaigns.isEmpty()) return Collections.emptyList();
        List<String> resumed = new ArrayList<>();
        for (BroadcastCampaign c : campaigns.values()) {
            if (c == null || c.enabled || isManualOnlyCampaign(c) || !hasCampaignPayload(c)) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            if (campaignTargetsDialog(c, dialogId)) {
                c.enabled = true;
                resumed.add(c.name);
            }
        }
        if (!resumed.isEmpty()) {
            recomputeActiveCampaignCountLocked();
            persistIfBound();
        }
        return resumed;
    }

    public synchronized int resumeCampaignsForDialog(long dialogId) {
        return resumeCampaignsForDialogNames(-1, dialogId).size();
    }

    public synchronized int resumeCampaignsForDialog(int account, long dialogId) {
        return resumeCampaignsForDialogNames(account, dialogId).size();
    }

    /** Pauses every active campaign (keeping 100% of saved settings intact) and returns paused campaign names. */
    public synchronized List<String> pauseAllActiveCampaignNames(int account) {
        if (campaigns.isEmpty()) return Collections.emptyList();
        List<String> paused = new ArrayList<>();
        for (BroadcastCampaign c : campaigns.values()) {
            if (c == null || !c.enabled) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            c.enabled = false;
            releaseCampaignInFlightLeases(c.name);
            paused.add(c.name);
        }
        if (!paused.isEmpty()) {
            recomputeActiveCampaignCountLocked();
            persistIfBound();
            flushPersistNow();
        }
        return paused;
    }

    public synchronized int pauseAllActiveCampaigns() {
        return pauseAllActiveCampaignNames(-1).size();
    }

    public synchronized int pauseAllActiveCampaigns(int account) {
        return pauseAllActiveCampaignNames(account).size();
    }

    /** Excludes a single chat/group from a saved campaign while keeping the campaign intact for all other targets. */
    public synchronized boolean excludeDialogFromCampaign(String campaignName, long dialogId) {
        BroadcastCampaign c = getCampaign(campaignName);
        if (c == null || dialogId == 0L) return false;
        c.includeChatIds.remove(dialogId);
        c.targetChats.remove(dialogId);
        c.excludeChatIds.add(dialogId);
        releaseBroadcastInFlight(c.name, dialogId);
        synchronized (c.counterLock) {
            c.chatCounters.remove(dialogId);
            c.chatCounterUpdatedAt.remove(dialogId);
            c.chatLastSentAt.remove(dialogId);
        }
        pruneCampaignChatTracking(c);
        c.refreshTargetSnapshot();
        recomputeActiveCampaignCountLocked();
        persistIfBound();
        return true;
    }

    private void releaseCampaignInFlightLeases(String campaignName) {
        if (inFlightLeaseUntilMs.isEmpty() || campaignName == null) return;
        String prefix = campaignName + ":";
        inFlightLeaseUntilMs.keySet().removeIf(k -> k != null && k.startsWith(prefix));
    }

    public synchronized void setCampaignButtons(String name, List<List<ButtonSpec>> rows) {
        BroadcastCampaign c = getCampaign(name);
        if (c == null) return;
        c.buttons.clear();
        if (rows != null) c.buttons.addAll(rows);
        c.refreshTargetSnapshot();
        persistIfBound();
    }

    public synchronized void syncCampaignTargets(String campaignName, Set<Long> resolvedDialogIds) {
        BroadcastCampaign c = getCampaign(campaignName);
        if (c == null || resolvedDialogIds == null) return;
        LinkedHashSet<Long> merged = new LinkedHashSet<>();
        for (Long id : resolvedDialogIds) {
            if (id != null && !c.excludeChatIds.contains(id)
                    && !ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(id)
                    && !ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(id)) {
                merged.add(id);
            }
        }
        for (Long inc : c.includeChatIds) {
            if (inc != null && !c.excludeChatIds.contains(inc)
                    && !ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(inc)
                    && !ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(inc)) {
                merged.add(inc);
            }
        }
        if (!c.targetChats.equals(merged)) {
            c.targetChats.clear();
            c.targetChats.addAll(merged);
            pruneCampaignChatTracking(c);
            c.refreshTargetSnapshot();
            persistIfBound();
        }
    }

    private static void pruneCampaignChatTracking(BroadcastCampaign c) {
        if (c == null) return;
        synchronized (c.counterLock) {
            if (!c.targetChats.isEmpty()) {
                c.chatCounters.keySet().retainAll(c.targetChats);
                c.chatCounterUpdatedAt.keySet().retainAll(c.targetChats);
                c.chatLastSentAt.keySet().retainAll(c.targetChats);
            }
            enforceCampaignTrackingCapLocked(c);
        }
    }

    private static void enforceCampaignTrackingCapLocked(BroadcastCampaign c) {
        trimTrackingMap(c.chatCounters, MAX_CAMPAIGN_CHAT_TRACKING);
        trimTrackingMap(c.chatCounterUpdatedAt, MAX_CAMPAIGN_CHAT_TRACKING);
        trimTrackingMap(c.chatLastSentAt, MAX_CAMPAIGN_CHAT_TRACKING);
    }

    private static <V> void trimTrackingMap(Map<Long, V> map, int maxEntries) {
        if (map.size() <= maxEntries) return;
        int excess = map.size() - maxEntries;
        java.util.Iterator<Long> it = map.keySet().iterator();
        while (excess > 0 && it.hasNext()) {
            it.next();
            it.remove();
            excess--;
        }
    }

    private static void enforceTimedMapCap(ConcurrentHashMap<String, Long> map, int maxEntries, long nowMs) {
        if (map.size() <= maxEntries) return;
        map.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= nowMs);
        while (map.size() > maxEntries) {
            String oldestKey = null;
            long oldestUntil = Long.MAX_VALUE;
            for (Map.Entry<String, Long> e : map.entrySet()) {
                long v = e.getValue() == null ? 0L : e.getValue();
                if (v < oldestUntil) {
                    oldestUntil = v;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) break;
            map.remove(oldestKey);
        }
    }

    private void putFolderTargetsCached(String cacheKey, Set<Long> value) {
        if (folderTargetsCache.size() >= MAX_FOLDER_TARGETS_CACHE && !folderTargetsCache.containsKey(cacheKey)) {
            java.util.Iterator<String> it = folderTargetsCache.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        folderTargetsCache.put(cacheKey, value);
    }

    private static String folderCacheKey(int account, String folderName) {
        return account + ":" + folderName.trim().toLowerCase(Locale.ROOT);
    }

    public Set<Long> getCachedFolderTargets(int account, String folderName) {
        if (folderName == null || folderName.trim().isEmpty()) return Collections.emptySet();
        Set<Long> cached = folderTargetsCache.get(folderCacheKey(account, folderName));
        return cached != null ? cached : Collections.emptySet();
    }

    public synchronized void syncFolderTargets(String folderName, Set<Long> liveDialogIds) {
        syncFolderTargets(-1, folderName, liveDialogIds);
    }

    public synchronized void syncFolderTargets(int account, String folderName, Set<Long> liveDialogIds) {
        if (folderName == null || folderName.trim().isEmpty() || liveDialogIds == null) return;
        LinkedHashSet<Long> safeIds = new LinkedHashSet<>();
        for (Long id : liveDialogIds) {
            if (id != null && !ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(id)) {
                safeIds.add(id);
            }
        }
        String cacheKey = folderCacheKey(account, folderName);
        Set<Long> prevCached = folderTargetsCache.get(cacheKey);
        if (prevCached == null || !prevCached.equals(safeIds)) {
            putFolderTargetsCached(cacheKey, Collections.unmodifiableSet(new LinkedHashSet<>(safeIds)));
        }
        boolean changed = false;
        String normFolder = normalizeFolderQuery(folderName);
        for (BroadcastCampaign c : campaigns.values()) {
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            boolean matchesFolder = folderName.equalsIgnoreCase(c.folderName)
                    || (!normFolder.isEmpty() && normFolder.equals(normalizeFolderQuery(c.folderName)));
            if (!matchesFolder && !c.folderNames.isEmpty()) {
                for (String fn : c.folderNames) {
                    if (fn != null && (folderName.equalsIgnoreCase(fn)
                            || (!normFolder.isEmpty() && normFolder.equals(normalizeFolderQuery(fn))))) {
                        matchesFolder = true;
                        break;
                    }
                }
            }
            if (matchesFolder) {
                LinkedHashSet<Long> merged = new LinkedHashSet<>();
                if (c.folderNames.size() <= 1) {
                    for (Long id : safeIds) {
                        if (id != null && !c.excludeChatIds.contains(id)
                                && !ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(id)
                                && !ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(id)) {
                            merged.add(id);
                        }
                    }
                } else {
                    for (String fn : c.folderNames) {
                        Set<Long> cached = folderTargetsCache.get(folderCacheKey(account, fn));
                        if (cached == null && (folderName.equalsIgnoreCase(fn)
                                || (!normFolder.isEmpty() && normFolder.equals(normalizeFolderQuery(fn))))) {
                            cached = safeIds;
                        }
                        if (cached != null) {
                            for (Long id : cached) {
                                if (id != null && !c.excludeChatIds.contains(id)
                                        && !ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(id)
                                        && !ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(id)) {
                                    merged.add(id);
                                }
                            }
                        }
                    }
                }
                for (Long inc : c.includeChatIds) {
                    if (inc != null && !c.excludeChatIds.contains(inc)
                            && !ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(inc)
                            && !ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(inc)) {
                        merged.add(inc);
                    }
                }
                if (!c.targetChats.equals(merged)) {
                    c.targetChats.clear();
                    c.targetChats.addAll(merged);
                    pruneCampaignChatTracking(c);
                    c.refreshTargetSnapshot();
                    changed = true;
                }
            }
        }
        if (changed) persistIfBound();
    }

    // --- Per-(account, dialogId) FLOOD_WAIT_X backoff (zero busy-spin retries) ---

    private static String floodKey(int account, long dialogId) {
        return Math.max(0, account) + ":" + dialogId;
    }

    public static long parseFloodWaitSeconds(String errorText) {
        if (errorText == null || errorText.isEmpty()) return 0L;
        Matcher m = FLOOD_WAIT_RE.matcher(errorText);
        if (m.find()) {
            try {
                long sec = Long.parseLong(m.group(1));
                return Math.max(1L, Math.min(86_400L, sec));
            } catch (NumberFormatException ignored) {}
        }
        String upper = errorText.toUpperCase(Locale.ROOT);
        if (upper.contains("FLOOD_WAIT") || upper.contains("SLOWMODE_WAIT")
                || upper.contains("TOO MANY REQUESTS") || upper.contains("HTTP 429")) {
            return 60L;
        }
        return 0L;
    }

    // --- In-flight broadcast lease (eliminates UI-thread busy-spin while delayed batch drains) ---

    private static String inFlightKey(String campaignName, long chatId) {
        return (campaignName == null ? "" : campaignName) + ":" + chatId;
    }

    public void reserveBroadcastInFlight(BroadcastCampaign c, long chatId, long nowMs, long leaseMs) {
        if (c == null || chatId == 0L || leaseMs <= 0L) return;
        inFlightLeaseUntilMs.put(inFlightKey(c.name, chatId), nowMs + Math.max(1000L, leaseMs));
        enforceTimedMapCap(inFlightLeaseUntilMs, MAX_INFLIGHT_LEASE_ENTRIES, nowMs);
    }

    public void releaseBroadcastInFlight(String campaignName, long chatId) {
        if (campaignName == null || chatId == 0L) return;
        inFlightLeaseUntilMs.remove(inFlightKey(campaignName, chatId));
    }

    public void clearAllInFlightLeases() {
        inFlightLeaseUntilMs.clear();
    }

    public long getInFlightRemainingMs(String campaignName, long chatId, long nowMs) {
        if (inFlightLeaseUntilMs.isEmpty() || campaignName == null || chatId == 0L) return 0L;
        String k = inFlightKey(campaignName, chatId);
        Long until = inFlightLeaseUntilMs.get(k);
        if (until == null) return 0L;
        long rem = until - nowMs;
        if (rem <= 0L) {
            inFlightLeaseUntilMs.remove(k, until);
            return 0L;
        }
        return rem;
    }

    public void recordFloodWait(int account, long dialogId, long waitSeconds, long nowMs) {
        if (dialogId == 0L || waitSeconds <= 0L) return;
        long clampedSec = Math.max(1L, Math.min(86_400L, waitSeconds));
        long until = nowMs + clampedSec * 1000L;
        String key = floodKey(account, dialogId);
        floodWaitUntilMs.merge(key, until, Math::max);
        enforceTimedMapCap(floodWaitUntilMs, MAX_FLOOD_BACKOFF_ENTRIES, nowMs);
        if (clampedSec >= 10L) {
            notifyBroadcastEvent("Пауза FloodWait: ожидание " + clampedSec + "с для чата " + dialogId, true);
        }
    }

    /** Silent per-(account, dialog) failure backoff to prevent 0ms spin-retries on dead/blocked/unauthorized targets. */
    public void recordDeliveryFailureBackoff(int account, long dialogId, long backoffSeconds, long nowMs) {
        if (dialogId == 0L || backoffSeconds <= 0L) return;
        long clampedSec = Math.max(5L, Math.min(3600L, backoffSeconds));
        long until = nowMs + clampedSec * 1000L;
        String key = floodKey(account, dialogId);
        floodWaitUntilMs.merge(key, until, Math::max);
        enforceTimedMapCap(floodWaitUntilMs, MAX_FLOOD_BACKOFF_ENTRIES, nowMs);
    }

    private boolean isBlockedTargetForAccount(int account, long chatId) {
        if (chatId == 0L) return true;
        if (ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(chatId)) return true;
        if (ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(chatId)) return true;
        if (account >= 0 && account < 5) {
            Long selfId = selfUserIds.get(account);
            if (selfId != null && selfId > 0L && chatId == selfId) return true;
        }
        return false;
    }

    public long getFloodBackoffRemainingMs(int account, long dialogId, long nowMs) {
        if (floodWaitUntilMs.isEmpty() || dialogId == 0L) return 0L;
        String key = floodKey(account, dialogId);
        Long until = floodWaitUntilMs.get(key);
        if (until == null) return 0L;
        long rem = until - nowMs;
        if (rem <= 0L) {
            floodWaitUntilMs.remove(key, until);
            return 0L;
        }
        return rem;
    }

    public boolean isFloodBackedOff(int account, long dialogId, long nowMs) {
        return getFloodBackoffRemainingMs(account, dialogId, nowMs) > 0L;
    }

    public void clearFloodWait(int account, long dialogId) {
        if (dialogId == 0L) return;
        floodWaitUntilMs.remove(floodKey(account, dialogId));
    }

    public void onIncomingChatMessage(long chatId, long nowSec) {
        onIncomingChatMessageAndCheckDue(-1, chatId, nowSec);
    }

    public void onIncomingChatMessage(int account, long chatId, long nowSec) {
        onIncomingChatMessageAndCheckDue(account, chatId, nowSec);
    }

    /**
     * Increments counter/hybrid campaign counters on an incoming message without disk I/O.
     * Returns true if at least one counter/hybrid campaign reached its threshold and may now need scheduling.
     */
    public boolean onIncomingChatMessageAndCheckDue(int account, long chatId, long nowSec) {
        if (activeCounterCampaignCount.get() == 0) return false;
        if (ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(chatId)) return false;
        List<BroadcastCampaign> snapshot = campaignsSnapshot;
        if (snapshot.isEmpty()) return false;
        boolean thresholdReached = false;
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            BroadcastCampaign c = snapshot.get(i);
            if (c == null || !c.enabled || c.mode == MODE_INTERVAL) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            if (!c.fastTargets().contains(chatId)) continue;
            int nextCount;
            synchronized (c.counterLock) {
                if (c.mode == MODE_HYBRID) {
                    long staleWindow = Math.max(c.intervalSec * 3L, HYBRID_STALE_MIN_SEC);
                    Long updatedAt = c.chatCounterUpdatedAt.get(chatId);
                    if (updatedAt != null && (nowSec - updatedAt) > staleWindow) {
                        c.chatCounters.put(chatId, 0);
                    }
                }
                nextCount = c.chatCounters.getOrDefault(chatId, 0) + 1;
                c.chatCounters.put(chatId, nextCount);
                c.chatCounterUpdatedAt.put(chatId, nowSec);
                enforceCampaignTrackingCapLocked(c);
            }
            if (c.counterThreshold > 0 && nextCount >= c.counterThreshold) {
                thresholdReached = true;
            }
        }
        return thresholdReached;
    }

    /** Arms unarmed targets with current timestamp so newly enabled campaigns never fire an immediate catch-up burst. */
    public synchronized void armMissingBaselines(int account, long nowSec) {
        if (activeCampaignCount.get() == 0) return;
        for (BroadcastCampaign c : campaigns.values()) {
            if (!c.enabled || isManualOnlyCampaign(c) || !hasCampaignPayload(c) || c.targetChats.isEmpty()) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            for (Long chatId : c.targetChats) {
                if (chatId == null || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(chatId)) continue;
                Long lastSentObj = c.chatLastSentAt.get(chatId);
                if (lastSentObj == null || lastSentObj == 0L) {
                    c.chatLastSentAt.put(chatId, nowSec);
                }
            }
        }
    }

    /**
     * Computes exact delay (in ms) until the earliest enabled campaign target becomes due.
     * Returns -1L when idle (no active campaigns, or only counter/hybrid campaigns waiting for chat activity),
     * guaranteeing 0.0% idle CPU and zero periodic polling wakeups.
     */
    public long getNextDueCampaignDelayMs(long nowMs) {
        return getNextDueCampaignDelayMs(-1, nowMs, -1);
    }

    public long getNextDueCampaignDelayMs(int account, long nowMs) {
        return getNextDueCampaignDelayMs(account, nowMs, -1);
    }

    /**
     * Computes exact delay (in ms) until the earliest enabled campaign target becomes due,
     * optionally restricted by {@code activeAccountMask} (bitmask of activated accounts 0..4; -1 = all).
     * Skipping unactivated accounts and self/blocked targets eliminates 0ms UI-thread spin-loops.
     */
    public long getNextDueCampaignDelayMs(int account, long nowMs, int activeAccountMask) {
        if (activeCampaignCount.get() == 0) return -1L;
        if (activeAccountMask == 0) return -1L;
        List<BroadcastCampaign> snapshot = campaignsSnapshot;
        if (snapshot.isEmpty()) return -1L;
        long minDelay = Long.MAX_VALUE;
        long nowSec = nowMs / 1000L;
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            BroadcastCampaign c = snapshot.get(i);
            if (c == null || !c.enabled || isManualOnlyCampaign(c) || !hasCampaignPayload(c)) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            if (account < 0 && activeAccountMask > 0 && c.ownerAccount >= 0
                    && (c.ownerAccount >= 5 || ((activeAccountMask & (1 << c.ownerAccount)) == 0))) {
                continue;
            }
            Set<Long> targets = c.fastTargets();
            if (targets.isEmpty()) continue;
            long intervalMs = Math.max(MIN_INTERVAL_SEC, c.intervalSec) * 1000L;
            int effAccount = account >= 0 ? account : (c.ownerAccount >= 0 ? c.ownerAccount : firstActiveAccount(activeAccountMask));
            for (Long chatId : targets) {
                if (chatId == null || isBlockedTargetForAccount(effAccount, chatId)) continue;
                long floodRemMs = getFloodBackoffRemainingMs(effAccount, chatId, nowMs);
                long leaseRemMs = getInFlightRemainingMs(c.name, chatId, nowMs);
                long floorRemMs = Math.max(floodRemMs, leaseRemMs);
                Long lastSentObj = c.chatLastSentAt.get(chatId);
                long lastSent = lastSentObj == null ? 0L : lastSentObj;
                if (c.mode == MODE_INTERVAL) {
                    long rem = lastSent == 0L ? intervalMs : Math.max(0L, lastSent * 1000L + intervalMs - nowMs);
                    long dueIn = Math.max(rem, floorRemMs);
                    if (dueIn < minDelay) minDelay = dueIn;
                } else if (c.mode == MODE_COUNTER) {
                    int count = c.chatCounters.getOrDefault(chatId, 0);
                    if (c.counterThreshold > 0 && count >= c.counterThreshold) {
                        if (floorRemMs < minDelay) minDelay = floorRemMs;
                    }
                } else {
                    long staleWindow = Math.max(c.intervalSec * 3L, HYBRID_STALE_MIN_SEC);
                    Long cntAt = c.chatCounterUpdatedAt.get(chatId);
                    int count = (cntAt != null && (nowSec - cntAt) > staleWindow)
                            ? 0 : c.chatCounters.getOrDefault(chatId, 0);
                    if (c.counterThreshold > 0 && count >= c.counterThreshold) {
                        long rem = lastSent == 0L ? intervalMs : Math.max(0L, lastSent * 1000L + intervalMs - nowMs);
                        long dueIn = Math.max(rem, floorRemMs);
                        if (dueIn < minDelay) minDelay = dueIn;
                    }
                }
            }
        }
        return minDelay == Long.MAX_VALUE ? -1L : minDelay;
    }

    private static int firstActiveAccount(int activeAccountMask) {
        if (activeAccountMask <= 0) return 0;
        for (int a = 0; a < 5; a++) {
            if ((activeAccountMask & (1 << a)) != 0) return a;
        }
        return 0;
    }

    public synchronized List<BroadcastDueEvent> collectDueBroadcasts(long nowSec) {
        return collectDueBroadcasts(-1, nowSec);
    }

    public synchronized List<BroadcastDueEvent> collectDueBroadcasts(int account, long nowSec) {
        if (activeCampaignCount.get() == 0) return Collections.emptyList();
        List<BroadcastDueEvent> due = new ArrayList<>();
        long nowMs = nowSec * 1000L;
        for (BroadcastCampaign c : campaigns.values()) {
            if (!c.enabled || isManualOnlyCampaign(c) || !hasCampaignPayload(c) || c.targetChats.isEmpty()) continue;
            if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) continue;
            int effAccount = account >= 0 ? account : (c.ownerAccount >= 0 ? c.ownerAccount : 0);
            for (Long chatId : c.targetChats) {
                if (chatId == null || isBlockedTargetForAccount(effAccount, chatId)) continue;
                if (isFloodBackedOff(effAccount, chatId, nowMs)) continue;
                if (getInFlightRemainingMs(c.name, chatId, nowMs) > 0L) continue;
                Long lastSentObj = c.chatLastSentAt.get(chatId);
                long lastSent = lastSentObj == null ? 0L : lastSentObj;
                if (lastSent == 0L) {
                    // Arm initial timestamp without dumping catch-up bursts right on startup/creation.
                    c.chatLastSentAt.put(chatId, nowSec);
                    continue;
                }
                boolean ready;
                if (c.mode == MODE_INTERVAL) {
                    ready = (nowSec - lastSent) >= Math.max(MIN_INTERVAL_SEC, c.intervalSec);
                } else if (c.mode == MODE_COUNTER) {
                    int count = c.chatCounters.getOrDefault(chatId, 0);
                    ready = c.counterThreshold > 0 && count >= c.counterThreshold;
                } else {
                    long staleWindow = Math.max(c.intervalSec * 3L, HYBRID_STALE_MIN_SEC);
                    Long cntAt = c.chatCounterUpdatedAt.get(chatId);
                    if (cntAt != null && (nowSec - cntAt) > staleWindow) {
                        c.chatCounters.put(chatId, 0);
                    }
                    int count = c.chatCounters.getOrDefault(chatId, 0);
                    ready = (nowSec - lastSent) >= Math.max(MIN_INTERVAL_SEC, c.intervalSec)
                            && c.counterThreshold > 0 && count >= c.counterThreshold;
                }
                if (ready) {
                    due.add(new BroadcastDueEvent(c, chatId));
                }
            }
        }
        return due;
    }

    public void markBroadcastSent(BroadcastCampaign c, long chatId, long nowSec) {
        if (c == null) return;
        synchronized (c.counterLock) {
            c.chatLastSentAt.put(chatId, nowSec);
            c.chatCounters.put(chatId, 0);
            c.chatCounterUpdatedAt.put(chatId, nowSec);
            enforceCampaignTrackingCapLocked(c);
        }
        releaseBroadcastInFlight(c.name, chatId);
        persistIfBound();
    }

    /** Combines markBroadcastSent + recordCampaignDispatchOutcome(success) in a single persist cycle. */
    public synchronized void markBroadcastSentAndRecordSuccess(BroadcastCampaign c, long chatId, long nowSec) {
        if (c == null) return;
        synchronized (c.counterLock) {
            c.chatLastSentAt.put(chatId, nowSec);
            c.chatCounters.put(chatId, 0);
            c.chatCounterUpdatedAt.put(chatId, nowSec);
            enforceCampaignTrackingCapLocked(c);
        }
        c.sentCount++;
        c.lastError = "";
        releaseBroadcastInFlight(c.name, chatId);
        persistIfBound();
    }

    // --- Delivery log ring buffer, target filters, template rendering & !bang command parser ---

    public synchronized void recordDelivery(String campaignName, long dialogId, String chatTitle,
                                            String status, String detail) {
        deliveryLog.add(new DeliveryEntry(
                System.currentTimeMillis(), campaignName, dialogId, chatTitle, status, detail));
        while (deliveryLog.size() > MAX_DELIVERY_LOG) {
            deliveryLog.remove(0);
        }
    }

    public synchronized List<DeliveryEntry> listDeliveryLog(int limit) {
        if (deliveryLog.isEmpty()) return Collections.emptyList();
        int cap = limit <= 0 ? deliveryLog.size() : Math.min(limit, deliveryLog.size());
        List<DeliveryEntry> out = new ArrayList<>(cap);
        for (int i = deliveryLog.size() - 1; i >= deliveryLog.size() - cap; i--) {
            out.add(deliveryLog.get(i));
        }
        return out;
    }

    public synchronized void clearDeliveryLog() {
        deliveryLog.clear();
    }

    /** Filters folder/chat candidates applying privacy safety, include/exclude overrides, and filterFlags. */
    public static List<DialogCandidate> filterCandidates(
            List<DialogCandidate> candidates,
            long selfUserId,
            int filterFlags,
            Set<Long> includeChatIds,
            Set<Long> excludeChatIds) {
        if (candidates == null || candidates.isEmpty()) return Collections.emptyList();
        List<DialogCandidate> out = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        boolean skipMuted = (filterFlags & FILTER_SKIP_MUTED) != 0;
        boolean skipBots = (filterFlags & FILTER_SKIP_BOTS) != 0;
        boolean skipArchived = (filterFlags & FILTER_SKIP_ARCHIVED) != 0;
        boolean skipReadOnly = (filterFlags & FILTER_SKIP_READONLY_CHANNELS) != 0;
        boolean dmsOnly = (filterFlags & FILTER_DMS_ONLY) != 0;
        boolean groupsOnly = (filterFlags & FILTER_GROUPS_ONLY) != 0;
        for (DialogCandidate cand : candidates) {
            if (cand == null || cand.dialogId == 0L) continue;
            if (selfUserId > 0L && cand.dialogId == selfUserId) continue;
            if (ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(cand.dialogId)) continue;
            if (ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(cand.dialogId)) continue;
            if (excludeChatIds != null && excludeChatIds.contains(cand.dialogId)) continue;
            if (!seen.add(cand.dialogId)) continue;
            boolean explicitInclude = includeChatIds != null && includeChatIds.contains(cand.dialogId);
            if (!explicitInclude) {
                if (skipMuted && cand.muted) continue;
                if (skipBots && cand.bot) continue;
                if (skipArchived && cand.archived) continue;
                if (skipReadOnly && cand.readOnlyChannel) continue;
                if (dmsOnly && !groupsOnly && !cand.isDm) continue;
                if (groupsOnly && !dmsOnly && !cand.isGroup) continue;
            }
            out.add(cand);
        }
        return out;
    }

    /** Renders {name}, {first_name}, {username}, {time} placeholders for a target dialog. */
    public static String renderBroadcastTemplate(String template, String fullName, String username, int hour, int minute) {
        return ColgramAutoReplyPolicy.renderTemplate(template, fullName, username, hour, minute);
    }

    /**
     * Single-pass UTF-16 offset-safe renderer for rich formatted broadcast templates.
     * Substitutes {name}, {first_name}, {username}, {time} once left-to-right and adjusts every
     * TextEntity offset and length without corrupting surrogate-pair emojis or double-expanding user text.
     */
    public static RenderedTemplate renderBroadcastTemplateWithEntities(
            String template,
            List<TextEntity> srcEntities,
            String chatTitle,
            String firstName,
            String username,
            long nowMs) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        if (nowMs > 0L) {
            cal.setTimeInMillis(nowMs);
        }
        return renderBroadcastTemplateWithEntities(
                template,
                srcEntities,
                chatTitle,
                firstName,
                username,
                cal.get(java.util.Calendar.HOUR_OF_DAY),
                cal.get(java.util.Calendar.MINUTE));
    }

    public static RenderedTemplate renderBroadcastTemplateWithEntities(
            String template,
            List<TextEntity> srcEntities,
            String chatTitle,
            String firstName,
            String username,
            int hour,
            int minute) {
        if (template == null || template.isEmpty()) {
            return new RenderedTemplate("", Collections.emptyList());
        }
        String cleanName = (chatTitle != null && !chatTitle.trim().isEmpty()) ? chatTitle.trim() : "друг";
        String resolvedFirst;
        if (firstName != null && !firstName.trim().isEmpty()) {
            resolvedFirst = firstName.trim();
        } else {
            int sp = cleanName.indexOf(' ');
            resolvedFirst = sp > 0 ? cleanName.substring(0, sp) : cleanName;
        }
        String cleanUser;
        if (username != null && !username.trim().isEmpty()) {
            String trimmedUser = username.trim();
            cleanUser = trimmedUser.startsWith("@") ? trimmedUser : ("@" + trimmedUser);
        } else {
            cleanUser = cleanName;
        }
        String timeStr = String.format(Locale.US, "%02d:%02d",
                Math.floorMod(hour, 24), Math.floorMod(minute, 60));

        Matcher m = TEMPLATE_PLACEHOLDER_RE.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 32);
        List<ReplacementSpan> reps = new ArrayList<>();
        int cursor = 0;
        while (m.find()) {
            if (m.start() > cursor) {
                out.append(template, cursor, m.start());
            }
            String key = m.group(1);
            String val;
            if ("name".equals(key)) {
                val = cleanName;
            } else if ("first_name".equals(key)) {
                val = resolvedFirst;
            } else if ("username".equals(key)) {
                val = cleanUser;
            } else {
                val = timeStr;
            }
            int newStart = out.length();
            out.append(val);
            int newEnd = out.length();
            reps.add(new ReplacementSpan(m.start(), m.end(), newStart, newEnd));
            cursor = m.end();
        }
        if (cursor < template.length()) {
            out.append(template, cursor, template.length());
        }

        String renderedText = out.toString();
        if (srcEntities == null || srcEntities.isEmpty()) {
            return new RenderedTemplate(renderedText, Collections.emptyList());
        }

        int origLen = template.length();
        int outLen = renderedText.length();
        List<TextEntity> mapped = new ArrayList<>(srcEntities.size());
        for (int i = 0; i < srcEntities.size(); i++) {
            TextEntity e = srcEntities.get(i);
            if (e == null || e.type.isEmpty() || e.offset < 0 || e.length <= 0 || e.offset >= origLen) {
                continue;
            }
            int s0 = Math.max(0, Math.min(e.offset, origLen));
            int e0 = Math.max(s0, Math.min(e.offset + e.length, origLen));
            if (e0 <= s0) continue;

            if ("custom_emoji".equals(e.type)) {
                boolean overlapsReplacement = false;
                for (int rIdx = 0; rIdx < reps.size(); rIdx++) {
                    ReplacementSpan r = reps.get(rIdx);
                    if (r.origStart < e0 && r.origEnd > s0) {
                        overlapsReplacement = true;
                        break;
                    }
                }
                if (overlapsReplacement) {
                    continue;
                }
            }

            int s1 = mapTemplateOffset(s0, reps, false);
            int e1 = mapTemplateOffset(e0, reps, true);
            s1 = Math.max(0, Math.min(s1, outLen));
            e1 = Math.max(0, Math.min(e1, outLen));
            if (e1 > s1) {
                mapped.add(new TextEntity(
                        e.type, s1, e1 - s1, e.documentId, e.url, e.language, e.collapsed, e.userId));
            }
        }
        return new RenderedTemplate(renderedText, mapped);
    }

    private static int mapTemplateOffset(int pos, List<ReplacementSpan> reps, boolean isEnd) {
        int deltaSoFar = 0;
        for (int i = 0; i < reps.size(); i++) {
            ReplacementSpan r = reps.get(i);
            if (pos <= r.origStart) {
                return pos + deltaSoFar;
            }
            if (pos >= r.origEnd) {
                deltaSoFar += (r.newEnd - r.newStart) - (r.origEnd - r.origStart);
            } else {
                return isEnd ? r.newEnd : r.newStart;
            }
        }
        return pos + deltaSoFar;
    }

    /** Clips and shifts entities for a substring [sliceStart, sliceEnd) (e.g. stripping command prefix or trailing buttons). */
    public static List<TextEntity> sliceAndShiftEntities(List<TextEntity> src, int sliceStart, int sliceEnd) {
        if (src == null || src.isEmpty() || sliceEnd <= sliceStart) {
            return Collections.emptyList();
        }
        List<TextEntity> out = new ArrayList<>(src.size());
        for (int i = 0; i < src.size(); i++) {
            TextEntity e = src.get(i);
            if (e == null || e.type.isEmpty() || e.offset < 0 || e.length <= 0) continue;
            int es = e.offset;
            int ee = e.offset + e.length;
            if ("custom_emoji".equals(e.type)) {
                if (es < sliceStart || ee > sliceEnd) continue;
                out.add(new TextEntity(e.type, es - sliceStart, ee - es,
                        e.documentId, e.url, e.language, e.collapsed, e.userId));
            } else {
                int ns = Math.max(es, sliceStart);
                int ne = Math.min(ee, sliceEnd);
                if (ne > ns) {
                    out.add(new TextEntity(e.type, ns - sliceStart, ne - ns,
                            e.documentId, e.url, e.language, e.collapsed, e.userId));
                }
            }
        }
        return out;
    }

    /** Compact pure-Java JSON serializer for TextEntity lists stored in CAMPEX column 17. */
    public static String serializeEntitiesJson(List<TextEntity> entities) {
        if (entities == null || entities.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (int i = 0; i < entities.size(); i++) {
            TextEntity e = entities.get(i);
            if (e == null || e.type.isEmpty() || e.offset < 0 || e.length <= 0) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"t\":\"").append(jsonEsc(e.type))
                    .append("\",\"o\":").append(e.offset)
                    .append(",\"l\":").append(e.length);
            if (e.documentId != 0L) {
                sb.append(",\"d\":").append(e.documentId);
            }
            if (!e.url.isEmpty()) {
                sb.append(",\"u\":\"").append(jsonEsc(e.url)).append('"');
            }
            if (!e.language.isEmpty()) {
                sb.append(",\"lang\":\"").append(jsonEsc(e.language)).append('"');
            }
            if (e.collapsed) {
                sb.append(",\"c\":true");
            }
            if (e.userId != 0L) {
                sb.append(",\"uid\":").append(e.userId);
            }
            sb.append('}');
        }
        if (first) return "";
        sb.append(']');
        return sb.toString();
    }

    /** Pure-Java JSON deserializer for TextEntity arrays (handles escapes & unknown keys safely). */
    public static List<TextEntity> deserializeEntitiesJson(String json) {
        if (json == null || json.isEmpty()) return Collections.emptyList();
        EntityJsonReader reader = new EntityJsonReader(json);
        return reader.parseArray();
    }

    /** Converts TextEntity list into Telegram Bot API `entities` JSON array (pure Java, no org.json). */
    public static String toBotApiEntitiesJson(List<TextEntity> entities) {
        if (entities == null || entities.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (int i = 0; i < entities.size(); i++) {
            TextEntity e = entities.get(i);
            if (e == null || e.type.isEmpty() || e.offset < 0 || e.length <= 0) continue;
            String apiType;
            switch (e.type) {
                case "bold": apiType = "bold"; break;
                case "italic": apiType = "italic"; break;
                case "underline": apiType = "underline"; break;
                case "strike": apiType = "strikethrough"; break;
                case "code": apiType = "code"; break;
                case "pre": apiType = "pre"; break;
                case "spoiler": apiType = "spoiler"; break;
                case "blockquote":
                    apiType = e.collapsed ? "expandable_blockquote" : "blockquote";
                    break;
                case "text_url":
                    if (e.url.isEmpty()) continue;
                    apiType = "text_link";
                    break;
                case "url": apiType = "url"; break;
                case "custom_emoji":
                    if (e.documentId == 0L) continue;
                    apiType = "custom_emoji";
                    break;
                case "mention_name":
                    if (e.userId <= 0L) continue;
                    apiType = "text_mention";
                    break;
                default:
                    continue;
            }
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"type\":\"").append(apiType)
                    .append("\",\"offset\":").append(e.offset)
                    .append(",\"length\":").append(e.length);
            if ("text_link".equals(apiType)) {
                sb.append(",\"url\":\"").append(jsonEsc(e.url)).append('"');
            } else if ("pre".equals(apiType) && !e.language.isEmpty()) {
                sb.append(",\"language\":\"").append(jsonEsc(e.language)).append('"');
            } else if ("custom_emoji".equals(apiType)) {
                sb.append(",\"custom_emoji_id\":\"").append(e.documentId).append('"');
            } else if ("text_mention".equals(apiType)) {
                sb.append(",\"user\":{\"id\":").append(e.userId)
                        .append(",\"is_bot\":false,\"first_name\":\"user\"}");
            }
            sb.append('}');
        }
        if (first) return "";
        sb.append(']');
        return sb.toString();
    }

    private static final class EntityJsonReader {
        private final String s;
        private final int n;
        private int pos;

        EntityJsonReader(String s) {
            this.s = s;
            this.n = s.length();
        }

        List<TextEntity> parseArray() {
            List<TextEntity> out = new ArrayList<>();
            skipWs();
            if (pos >= n || s.charAt(pos) != '[') return Collections.emptyList();
            pos++;
            while (pos < n) {
                skipWs();
                if (pos >= n) break;
                char c = s.charAt(pos);
                if (c == ']') {
                    pos++;
                    break;
                }
                if (c == ',') {
                    pos++;
                    continue;
                }
                if (c == '{') {
                    TextEntity ent = parseObject();
                    if (ent != null) out.add(ent);
                } else {
                    skipValue();
                }
            }
            return out;
        }

        private TextEntity parseObject() {
            pos++; // consume '{'
            String type = "";
            int offset = -1;
            int length = -1;
            long docId = 0L;
            String url = "";
            String lang = "";
            boolean collapsed = false;
            long userId = 0L;

            while (pos < n) {
                skipWs();
                if (pos >= n) break;
                char c = s.charAt(pos);
                if (c == '}') {
                    pos++;
                    break;
                }
                if (c == ',') {
                    pos++;
                    continue;
                }
                if (c != '"') {
                    skipValue();
                    continue;
                }
                String key = readString();
                skipWs();
                if (pos < n && s.charAt(pos) == ':') pos++;
                skipWs();
                if ("t".equals(key) || "type".equals(key)) {
                    type = readStringOrSkip();
                } else if ("o".equals(key) || "offset".equals(key)) {
                    offset = (int) readLongOrSkip(-1L);
                } else if ("l".equals(key) || "length".equals(key)) {
                    length = (int) readLongOrSkip(-1L);
                } else if ("d".equals(key) || "document_id".equals(key) || "custom_emoji_id".equals(key)) {
                    docId = readLongOrStringLong(0L);
                } else if ("u".equals(key) || "url".equals(key)) {
                    url = readStringOrSkip();
                } else if ("lang".equals(key) || "language".equals(key)) {
                    lang = readStringOrSkip();
                } else if ("c".equals(key) || "collapsed".equals(key)) {
                    collapsed = readBoolOrSkip(false);
                } else if ("uid".equals(key) || "user_id".equals(key)) {
                    userId = readLongOrStringLong(0L);
                } else {
                    skipValue();
                }
            }
            if (!type.isEmpty() && offset >= 0 && length > 0) {
                return new TextEntity(type, offset, length, docId, url, lang, collapsed, userId);
            }
            return null;
        }

        private void skipWs() {
            while (pos < n) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        private String readStringOrSkip() {
            if (pos < n && s.charAt(pos) == '"') return readString();
            skipValue();
            return "";
        }

        private String readString() {
            if (pos >= n || s.charAt(pos) != '"') return "";
            pos++; // consume opening '"'
            StringBuilder sb = new StringBuilder();
            while (pos < n) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\' && pos < n) {
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 <= n) {
                                try {
                                    int cp = Integer.parseInt(s.substring(pos, pos + 4), 16);
                                    sb.append((char) cp);
                                    pos += 4;
                                } catch (NumberFormatException ignored) {
                                    sb.append('u');
                                }
                            }
                            break;
                        default:
                            sb.append(esc);
                            break;
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private long readLongOrStringLong(long fallback) {
            if (pos < n && s.charAt(pos) == '"') {
                String raw = readString();
                try {
                    return Long.parseLong(raw.trim());
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
            return readLongOrSkip(fallback);
        }

        private long readLongOrSkip(long fallback) {
            int start = pos;
            if (pos < n && (s.charAt(pos) == '-' || s.charAt(pos) == '+')) pos++;
            while (pos < n && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            if (pos == start) {
                skipValue();
                return fallback;
            }
            try {
                return Long.parseLong(s.substring(start, pos));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        private boolean readBoolOrSkip(boolean fallback) {
            if (s.startsWith("true", pos)) {
                pos += 4;
                return true;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return false;
            }
            skipValue();
            return fallback;
        }

        private void skipValue() {
            skipWs();
            if (pos >= n) return;
            char c = s.charAt(pos);
            if (c == '"') {
                readString();
            } else if (c == '{' || c == '[') {
                char open = c;
                char close = (c == '{') ? '}' : ']';
                int depth = 0;
                while (pos < n) {
                    char ch = s.charAt(pos);
                    if (ch == '"') {
                        readString();
                    } else {
                        pos++;
                        if (ch == open) depth++;
                        else if (ch == close && --depth <= 0) break;
                    }
                }
            } else {
                while (pos < n) {
                    char ch = s.charAt(pos);
                    if (ch == ',' || ch == '}' || ch == ']' || ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') {
                        break;
                    }
                    pos++;
                }
            }
        }
    }

    /** Formats active filter flags into a concise Russian summary. */
    public static String formatFilterSummary(int flags) {
        List<String> parts = new ArrayList<>();
        if ((flags & FILTER_SKIP_MUTED) != 0) parts.add("без мута");
        if ((flags & FILTER_SKIP_BOTS) != 0) parts.add("без ботов");
        if ((flags & FILTER_SKIP_ARCHIVED) != 0) parts.add("без архива");
        if ((flags & FILTER_SKIP_READONLY_CHANNELS) != 0) parts.add("без read-only каналов");
        if ((flags & FILTER_DMS_ONLY) != 0) parts.add("только ЛС");
        if ((flags & FILTER_GROUPS_ONLY) != 0) parts.add("только группы");
        return parts.isEmpty() ? "без фильтров" : String.join(", ", parts);
    }

    /** Normalizes folder queries for matching: lowercase, `ё`->`е`, strips emoji/symbols, collapses whitespace. */
    public static String normalizeFolderQuery(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String lower = raw.toLowerCase(Locale.ROOT).replace('ё', 'е');
        StringBuilder sb = new StringBuilder(lower.length());
        boolean prevSpace = true;
        for (int i = 0; i < lower.length(); ) {
            int cp = lower.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                sb.appendCodePoint(cp);
                prevSpace = false;
            } else if (Character.isWhitespace(cp) || cp == '-' || cp == '_') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            }
        }
        return sb.toString().trim();
    }

    /** Fast gate matching `!command` with optional leading whitespace, ignoring `!!` or bare `!`. */
    public static boolean startsWithBangCommand(String rawText) {
        if (rawText == null || rawText.length() < 2) return false;
        int idx = 0;
        int len = rawText.length();
        while (idx < len && Character.isWhitespace(rawText.charAt(idx))) idx++;
        if (idx + 1 >= len) return false;
        if (rawText.charAt(idx) != '!') return false;
        char next = rawText.charAt(idx + 1);
        return next != '!' && !Character.isWhitespace(next);
    }

    private static final Pattern COMPOUND_DURATION_RE =
            Pattern.compile("(\\d+)\\s*(дн[ейя]?|сут(?:ок|ки)?|days?|д|d|час(?:а|ов)?|hours?|hrs?|ч|h|мин(?:ут[ыа]?)?|mins?|м|m|сек(?:унд[ыа]?)?|secs?|с|s)?");

    private static int parseDurationMinutes(String arg) {
        if (arg == null) return -1;
        String t = arg.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return -1;
        if (t.equals("0") || t.equals("выкл") || t.equals("off") || t.equals("нет") || t.equals("убрать")) {
            return 0;
        }
        Matcher m = COMPOUND_DURATION_RE.matcher(t);
        long totalMin = 0L;
        boolean matched = false;
        while (m.find()) {
            matched = true;
            long val;
            try {
                val = Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {
                return -1;
            }
            if (val <= 0L) continue;
            String u = m.group(2);
            if (u == null || u.isEmpty() || u.startsWith("м") || u.startsWith("m")) {
                totalMin += val;
            } else if (u.startsWith("д") || u.startsWith("d") || u.startsWith("сут")) {
                totalMin += val * 1440L;
            } else if (u.startsWith("ч") || u.startsWith("h")) {
                totalMin += val * 60L;
            } else if (u.startsWith("с") || u.startsWith("s")) {
                totalMin += Math.max(1L, val / 60L);
            }
            if (totalMin >= 43200L) return 43200;
        }
        return matched ? (int) Math.min(43200L, totalMin) : -1;
    }

    private static int parseDurationSeconds(String arg) {
        if (arg == null) return -1;
        String t = arg.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return -1;
        if (t.equals("0") || t.equals("выкл") || t.equals("off") || t.equals("нет") || t.equals("убрать")) {
            return 0;
        }
        Matcher m = COMPOUND_DURATION_RE.matcher(t);
        long totalSec = 0L;
        boolean matched = false;
        while (m.find()) {
            matched = true;
            long val;
            try {
                val = Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {
                return -1;
            }
            if (val <= 0L) continue;
            String u = m.group(2);
            if (u == null || u.isEmpty() || u.startsWith("с") || u.startsWith("s")) {
                totalSec += val;
            } else if (u.startsWith("д") || u.startsWith("d") || u.startsWith("сут")) {
                totalSec += val * 86400L;
            } else if (u.startsWith("ч") || u.startsWith("h")) {
                totalSec += val * 3600L;
            } else if (u.startsWith("м") || u.startsWith("m")) {
                totalSec += val * 60L;
            }
            if (totalSec >= 86400L) return 86400;
        }
        return matched ? (int) Math.min(86400L, totalSec) : -1;
    }

    /**
     * Pure-Java parser for Saved-Messages Colemailer `!` commands.
     * Preserves exact verbatim body slice + UTF-16 `bodyOffset` for rich entities & Premium Emoji.
     * Returns null for non-command text so ordinary `!` messages send normally.
     */
    public static BangCommand parseBangCommand(String rawText) {
        if (!startsWithBangCommand(rawText)) return null;
        int len = rawText.length();
        int cmdStart = 0;
        while (cmdStart < len && Character.isWhitespace(rawText.charAt(cmdStart))) cmdStart++;
        int cmdEnd = cmdStart;
        while (cmdEnd < len && !Character.isWhitespace(rawText.charAt(cmdEnd))) cmdEnd++;
        String cmd = rawText.substring(cmdStart, cmdEnd).toLowerCase(Locale.ROOT);

        // Find exact UTF-16 start of verbatim body (skip spaces/tabs after command token, plus at most one newline)
        int bodyStart = cmdEnd;
        while (bodyStart < len && (rawText.charAt(bodyStart) == ' ' || rawText.charAt(bodyStart) == '\t')) {
            bodyStart++;
        }
        if (bodyStart < len && rawText.charAt(bodyStart) == '\r') {
            bodyStart++;
            if (bodyStart < len && rawText.charAt(bodyStart) == '\n') bodyStart++;
        } else if (bodyStart < len && rawText.charAt(bodyStart) == '\n') {
            bodyStart++;
        }
        int bodyEnd = len;
        while (bodyEnd > bodyStart && Character.isWhitespace(rawText.charAt(bodyEnd - 1))) {
            bodyEnd--;
        }
        String verbatimBody = bodyEnd > bodyStart ? rawText.substring(bodyStart, bodyEnd) : "";
        int effectiveBodyOffset = verbatimBody.isEmpty() ? -1 : bodyStart;

        int firstNl = rawText.indexOf('\n', cmdEnd);
        String lineArg = (firstNl >= 0
                ? rawText.substring(cmdEnd, firstNl)
                : rawText.substring(cmdEnd)).trim();

        switch (cmd) {
            case "!инструкция":
            case "!помощь":
            case "!help":
                return new BangCommand("help", "", 0, 0, true, "");
            case "!рассылка":
            case "!рассыл":
            case "!broadcast":
                return new BangCommand("broadcast", lineArg.toLowerCase(Locale.ROOT), 0, 0, true, "");
            case "!статус":
            case "!status":
                return new BangCommand("status", "", 0, 0, true, "");
            case "!папки":
            case "!folders":
                return new BangCommand("folders", "", 0, 0, true, "");
            case "!папка":
            case "!folder":
                if (lineArg.isEmpty()) {
                    return new BangCommand("folder", "", 0, 0, false, "Укажите имя или номер папки: !папка Работа");
                }
                return new BangCommand("folder", lineArg, 0, 0, true, "");
            case "!чаты":
            case "!список":
            case "!chats":
            case "!list":
                return new BangCommand("chats", lineArg, 0, 0, true, "");
            case "!добавить":
            case "!add":
                return new BangCommand("add_chat", lineArg, 0, 0, true, "");
            case "!удалить":
            case "!убрать":
            case "!remove":
            case "!del":
                return new BangCommand("remove_chat", lineArg, 0, 0, true, "");
            case "!текст":
            case "!text":
                if (verbatimBody.isEmpty()) {
                    return new BangCommand("text", "", 0, 0, false,
                            "Укажите текст рассылки или ответьте (reply) командой !текст на пост: !текст Привет, {first_name}!", -1);
                }
                return new BangCommand("text", verbatimBody, 0, 0, true, "", effectiveBodyOffset);
            case "!медиа":
            case "!media":
                return new BangCommand("media", lineArg.toLowerCase(Locale.ROOT), 0, 0, true, "");
            case "!интервал":
            case "!interval": {
                if (lineArg.isEmpty()) {
                    return new BangCommand("interval", "", 0, 0, false, "Формат: !интервал 2-6 (в секундах)");
                }
                String lowArg = lineArg.toLowerCase(Locale.ROOT);
                // Reject minute/hour units explicitly instead of silently stripping them to seconds
                if (INTERVAL_BAD_UNIT_RE.matcher(lowArg).matches()) {
                    return new BangCommand("interval", lineArg, 0, 0, false,
                            "Интервал между чатами задаётся в секундах (напр. !интервал 3-7). Для повтора рассылки используйте !автоповтор " + lineArg);
                }
                String[] nums = INTERVAL_SPLIT_RE.split(lineArg.replace("–", "-").replace("—", "-"));
                List<Integer> vals = new ArrayList<>(2);
                for (String tok : nums) {
                    if (tok.isEmpty()) continue;
                    String lowTok = tok.toLowerCase(Locale.ROOT);
                    String stripped = INTERVAL_SEC_SUFFIX_RE.matcher(lowTok).replaceAll("");
                    if (!DIGITS_ONLY_RE.matcher(stripped).matches()) {
                        return new BangCommand("interval", lineArg, 0, 0, false,
                                "Неверная единица «" + tok + "». Укажите секунды, напр. !интервал 2-6");
                    }
                    vals.add(parseClampedInt(stripped, 2, 1, 300));
                }
                if (vals.isEmpty()) {
                    return new BangCommand("interval", lineArg, 0, 0, false, "Неверный интервал. Пример: !интервал 2-6");
                }
                int minS = vals.get(0);
                int maxS = vals.size() > 1 ? vals.get(1) : minS;
                if (maxS < minS) {
                    int tmp = minS;
                    minS = maxS;
                    maxS = tmp;
                }
                return new BangCommand("interval", lineArg, minS, maxS, true, "");
            }
            case "!пачка":
            case "!batch": {
                if (lineArg.isEmpty()) {
                    return new BangCommand("batch", "", 0, 0, false, "Формат: !пачка 10 30 (10 чатов, пауза 30 сек)");
                }
                String[] toks = BATCH_SPLIT_RE.split(lineArg);
                List<Integer> vals = new ArrayList<>(2);
                for (String tok : toks) {
                    String digits = NON_DIGITS_RE.matcher(tok).replaceAll("");
                    if (!digits.isEmpty()) vals.add(parseClampedInt(digits, 10, 0, 3600));
                }
                if (vals.isEmpty()) {
                    return new BangCommand("batch", lineArg, 0, 0, false, "Формат: !пачка 10 30");
                }
                int batchN = Math.max(1, Math.min(200, vals.get(0)));
                int pauseS = vals.size() > 1 ? Math.max(0, Math.min(3600, vals.get(1))) : 30;
                return new BangCommand("batch", lineArg, batchN, pauseS, true, "");
            }
            case "!автоповтор":
            case "!расписание":
            case "!repeat": {
                if (lineArg.isEmpty()) {
                    return new BangCommand("repeat", "", -1, 0, true, "");
                }
                int mins = parseDurationMinutes(lineArg);
                if (mins < 0) {
                    return new BangCommand("repeat", lineArg, 0, 0, false,
                            "Формат: !автоповтор 30м, !автоповтор 2ч или !автоповтор выкл");
                }
                return new BangCommand("repeat", lineArg, mins, 0, true, "");
            }
            case "!автоудаление":
            case "!autodelete": {
                if (lineArg.isEmpty()) {
                    return new BangCommand("autodelete", "", -1, 0, true, "");
                }
                int secs = parseDurationSeconds(lineArg);
                if (secs < 0) {
                    return new BangCommand("autodelete", lineArg, 0, 0, false,
                            "Формат: !автоудаление 60с, !автоудаление 5м или !автоудаление выкл");
                }
                return new BangCommand("autodelete", lineArg, secs, 0, true, "");
            }
            case "!кнопки":
            case "!buttons":
                return new BangCommand("buttons", verbatimBody, 0, 0, true, "", effectiveBodyOffset);
            case "!лог":
            case "!log": {
                int limit = 10;
                if (!lineArg.isEmpty()) {
                    String low = lineArg.toLowerCase(Locale.ROOT);
                    if (low.equals("очистить") || low.equals("clear") || low.equals("сброс")) {
                        return new BangCommand("log", "clear", 0, 0, true, "");
                    }
                    String digits = low.replaceAll("[^0-9]", "");
                    if (!digits.isEmpty()) {
                        limit = parseClampedInt(digits, 10, 1, 50);
                    }
                }
                return new BangCommand("log", lineArg, limit, 0, true, "");
            }
            case "!фильтры":
            case "!filters":
                return new BangCommand("filters", lineArg.toLowerCase(Locale.ROOT), 0, 0, true, "");
            case "!тест":
            case "!test":
                return new BangCommand("dry_run", "", 0, 0, true, "");
            case "!старт":
            case "!start":
                return new BangCommand("start", "", 0, 0, true, "");
            case "!пауза":
            case "!pause":
                return new BangCommand("pause", "", 0, 0, true, "");
            case "!продолжить":
            case "!resume":
                return new BangCommand("resume", "", 0, 0, true, "");
            case "!стоп":
            case "!stop":
                return new BangCommand("stop", "", 0, 0, true, "");
            case "!сброс":
            case "!reset":
                return new BangCommand("reset", "", 0, 0, true, "");
            default:
                return null;
        }
    }

    /** Returns formatted Russian guide for Saved-Messages Colemailer `!` commands. */
    public static String formatBangInstructionText() {
        return "📨 Рассыльщик по папкам Colgram — инструкция\n\n"
                + "Безопасность: команды `!` работают ТОЛЬКО в вашем «Избранном» (Saved Messages) "
                + "и никогда не срабатывают от чужих сообщений.\n\n"
                + "Основные команды:\n"
                + "• !инструкция / !помощь — эта справка\n"
                + "• !рассылка [вкл|выкл] — состояние или переключение рассыльщика\n"
                + "• !статус — папки, чаты, текст, медиа, фильтры, задержка и прогресс\n"
                + "• !папки — список папок Telegram с номерами и числом чатов\n"
                + "• !папка <имя или номер> — добавить/убрать папку\n"
                + "• !чаты / !список — список выбранных и исключённых чатов\n"
                + "• !добавить <id/@user/имя> — добавить чат вручную\n"
                + "• !удалить <id/@user/имя> — убрать/исключить чат\n"
                + "• !текст <сообщение> (или reply !текст на пост) — шаблон с сохранением Premium-эмодзи, форматирования и тегов {name}, {first_name}, {username}, {time}\n"
                + "• !медиа [убрать] (или фото/видео/файл с подписью !медиа, либо reply) — прикрепить/снять медиа\n"
                + "• !кнопки <Текст | https://...> или !кнопки убрать — URL-кнопки поста\n"
                + "• !интервал <мин-макс> — пауза между чатами в сек (напр. !интервал 3-7)\n"
                + "• !пачка <N> <сек> — пауза после каждых N чатов (напр. !пачка 10 30)\n"
                + "• !автоповтор <30м|2ч|выкл> — периодический повтор рассылки\n"
                + "• !автоудаление <60с|5м|выкл> — автоудаление отправленных постов (по умолч. выкл)\n"
                + "• !фильтры [мут|боты|архив|каналы|лс|группы|сброс] — фильтры получателей\n"
                + "• !тест — пробный прогон без отправки\n"
                + "• !старт / !пауза / !продолжить / !стоп — управление отправкой\n"
                + "• !лог [N|очистить] — журнал последних отправок\n"
                + "• !сброс — сбросить настройки кампании";
    }

    // --- Rotations ---

    public synchronized void setRotation(String name, List<String> campaignNames) {
        if (name == null || name.trim().isEmpty() || campaignNames == null || campaignNames.isEmpty()) return;
        rotations.put(name.trim(), new RotationRule(name.trim(), campaignNames));
        persistIfBound();
    }

    public synchronized boolean removeRotation(String name) {
        if (name == null) return false;
        boolean ok = rotations.remove(name.trim()) != null;
        if (ok) persistIfBound();
        return ok;
    }

    public synchronized List<RotationRule> listRotations() {
        return new ArrayList<>(rotations.values());
    }

    public synchronized BroadcastCampaign nextRotationCampaign(String rotationName, long chatId) {
        RotationRule r = rotations.get(rotationName);
        if (r == null || r.campaignNames.isEmpty()) return null;
        int size = r.campaignNames.size();
        int startIdx = Math.floorMod(r.chatCursor.getOrDefault(chatId, 0), size);
        for (int step = 0; step < size; step++) {
            int idx = (startIdx + step) % size;
            BroadcastCampaign candidate = campaigns.get(r.campaignNames.get(idx));
            if (candidate != null && hasCampaignPayload(candidate) && candidate.enabled) {
                r.chatCursor.put(chatId, (idx + 1) % size);
                trimTrackingMap(r.chatCursor, MAX_ROTATION_CURSORS);
                persistIfBound();
                return candidate;
            }
        }
        return null;
    }

    /** Resolves any active RotationRule containing {@code baseCampaign}; falls back to {@code baseCampaign}. */
    public synchronized BroadcastCampaign resolveRotatedCampaign(BroadcastCampaign baseCampaign, long chatId) {
        if (baseCampaign == null || rotations.isEmpty()) return baseCampaign;
        for (RotationRule r : rotations.values()) {
            if (r == null || r.campaignNames.isEmpty()) continue;
            if (r.campaignNames.contains(baseCampaign.name)) {
                BroadcastCampaign next = nextRotationCampaign(r.name, chatId);
                if (next != null && hasCampaignPayload(next) && next.enabled) {
                    return next;
                }
            }
        }
        return baseCampaign;
    }

    // --- Whitelist & Mute rules (lock-free O(1) hot-path reads) ---

    public synchronized void addWhitelist(long userId) {
        if (userId == 0) return;
        whitelist.add(userId);
        whitelistFast.add(userId);
        persistIfBound();
    }

    public synchronized boolean removeWhitelist(long userId) {
        boolean ok = whitelist.remove(userId);
        whitelistFast.remove(userId);
        if (ok) persistIfBound();
        return ok;
    }

    public boolean isWhitelisted(long userId) {
        return userId != 0 && !whitelistFast.isEmpty() && whitelistFast.contains(userId);
    }

    public synchronized List<Long> listWhitelist() {
        return new ArrayList<>(whitelist);
    }

    public synchronized void setMuteRule(long senderId, long scopeChatId, boolean wholeChat, String mode) {
        if (senderId == 0 && !wholeChat) return;
        String key = muteKey(senderId, scopeChatId, wholeChat);
        MuteRule rule = new MuteRule(senderId, scopeChatId, wholeChat, mode);
        muteRules.put(key, rule);
        muteRulesFast.put(key, rule);
        persistIfBound();
    }

    public synchronized boolean removeMuteRule(long senderId, long scopeChatId, boolean wholeChat) {
        String key = muteKey(senderId, scopeChatId, wholeChat);
        boolean removed = muteRules.remove(key) != null;
        muteRulesFast.remove(key);
        if (removed) persistIfBound();
        return removed;
    }

    public String getMuteActionFor(long senderId, long chatId) {
        if (muteRulesFast.isEmpty()) return null;
        if (senderId != 0 && isWhitelisted(senderId)) return null;
        if (senderId != 0 && chatId != 0) {
            MuteRule scoped = muteRulesFast.get(muteKey(senderId, chatId, false));
            if (scoped != null) return scoped.mode;
        }
        if (senderId != 0) {
            MuteRule global = muteRulesFast.get(muteKey(senderId, 0L, false));
            if (global != null) return global.mode;
        }
        if (chatId != 0) {
            MuteRule chatRule = muteRulesFast.get(muteKey(0L, chatId, true));
            if (chatRule != null) return chatRule.mode;
        }
        return null;
    }

    public synchronized List<MuteRule> listMuteRules() {
        return new ArrayList<>(muteRules.values());
    }

    private static String muteKey(long senderId, long scopeChatId, boolean wholeChat) {
        return wholeChat ? ("chat:" + scopeChatId)
                : (scopeChatId != 0 ? ("cu:" + scopeChatId + ":" + senderId) : ("u:" + senderId));
    }

    // --- 1-on-1 DM Instant Auto-Delete Mute Mode (per-account, O(1) lock-free reads) ---

    private static String dmMuteKey(int account, long dialogId) {
        return account + ":" + dialogId;
    }

    public void setSelfUserId(int account, long selfUserId) {
        if (account < 0 || account >= 5 || selfUserId <= 0L) return;
        selfUserIds.put(account, selfUserId);
        // Defensive invariant: if selfUserId was somehow present, immediately evict it.
        dmAutoDeleteMuted.remove(dmMuteKey(account, selfUserId));
    }

    private long resolveSelfUserId(int account) {
        if (account < 0 || account >= 5) return 0L;
        Long cached = selfUserIds.get(account);
        if (cached != null && cached > 0L) return cached;
        if (!persistent) return 0L;
        try {
            Class<?> ucClass = Class.forName("org.telegram.messenger.UserConfig");
            Object uc = ucClass.getMethod("getInstance", int.class).invoke(null, account);
            if (uc != null) {
                Object id = ucClass.getMethod("getClientUserId").invoke(uc);
                if (id instanceof Long) {
                    long val = ((Long) id).longValue();
                    if (val > 0L) {
                        selfUserIds.put(account, val);
                        return val;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    /**
     * Strictly allows ONLY real 1-on-1 private user chats:
     * NEVER Saved Messages, NEVER groups/channels (<= 0), NEVER Secret Chats, NEVER Folders,
     * NEVER official Telegram service IDs (777000, 42777, 333000, etc.).
     */
    public static boolean isEligibleDmAutoDeleteDialog(long dialogId, long selfUserId) {
        if (dialogId <= 0L) return false;
        if (selfUserId > 0L && dialogId == selfUserId) return false;
        return !ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId);
    }

    public boolean hasAnyDmAutoDeleteMutes() {
        return !dmAutoDeleteMuted.isEmpty();
    }

    public boolean isDmAutoDeleteMuted(int account, long dialogId) {
        if (dmAutoDeleteMuted.isEmpty()) return false;
        if (account < 0 || account >= 5 || dialogId <= 0L) return false;
        if (ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)) return false;
        Long selfId = selfUserIds.get(account);
        if (selfId != null && selfId > 0L && dialogId == selfId) return false;
        return Boolean.TRUE.equals(dmAutoDeleteMuted.get(dmMuteKey(account, dialogId)));
    }

    public boolean setDmAutoDeleteMuted(int account, long dialogId, boolean muted) {
        return setDmAutoDeleteMuted(account, dialogId, resolveSelfUserId(account), muted);
    }

    public synchronized boolean setDmAutoDeleteMuted(int account, long dialogId, long selfUserId, boolean muted) {
        if (account < 0 || account >= 5) return false;
        if (selfUserId > 0L) {
            selfUserIds.put(account, selfUserId);
        }
        long effectiveSelf = selfUserId > 0L ? selfUserId : resolveSelfUserId(account);
        String key = dmMuteKey(account, dialogId);
        if (muted) {
            if (!isEligibleDmAutoDeleteDialog(dialogId, effectiveSelf)) {
                return false;
            }
            Boolean prev = dmAutoDeleteMuted.put(key, Boolean.TRUE);
            if (!Boolean.TRUE.equals(prev)) {
                persistIfBound();
            }
            return true;
        } else {
            Boolean removed = dmAutoDeleteMuted.remove(key);
            if (Boolean.TRUE.equals(removed)) {
                persistIfBound();
            }
            return isEligibleDmAutoDeleteDialog(dialogId, effectiveSelf);
        }
    }

    public boolean toggleDmAutoDeleteMuted(int account, long dialogId) {
        return toggleDmAutoDeleteMuted(account, dialogId, resolveSelfUserId(account));
    }

    public synchronized boolean toggleDmAutoDeleteMuted(int account, long dialogId, long selfUserId) {
        if (account < 0 || account >= 5) return false;
        if (selfUserId > 0L) {
            selfUserIds.put(account, selfUserId);
        }
        long effectiveSelf = selfUserId > 0L ? selfUserId : resolveSelfUserId(account);
        if (!isEligibleDmAutoDeleteDialog(dialogId, effectiveSelf)) {
            return false;
        }
        boolean next = !isDmAutoDeleteMuted(account, dialogId);
        setDmAutoDeleteMuted(account, dialogId, effectiveSelf, next);
        return next;
    }

    public Set<Long> getDmAutoDeleteMutedDialogs(int account) {
        if (account < 0 || account >= 5 || dmAutoDeleteMuted.isEmpty()) {
            return Collections.emptySet();
        }
        String prefix = account + ":";
        Long selfId = selfUserIds.get(account);
        Set<Long> out = new LinkedHashSet<>();
        for (Map.Entry<String, Boolean> e : dmAutoDeleteMuted.entrySet()) {
            if (!Boolean.TRUE.equals(e.getValue())) continue;
            String k = e.getKey();
            if (!k.startsWith(prefix)) continue;
            try {
                long did = Long.parseLong(k.substring(prefix.length()));
                if (isEligibleDmAutoDeleteDialog(did, selfId == null ? 0L : selfId)) {
                    out.add(did);
                }
            } catch (NumberFormatException ignored) {}
        }
        return Collections.unmodifiableSet(out);
    }

    // --- Native Telegram quiet snapshots (.тишина / .тишина выкл) ---

    public synchronized void saveQuietSnapshot(QuietSnapshot snap) {
        if (snap == null || snap.dialogId == 0) return;
        quietSnapshots.put(snap.dialogId, snap);
        while (quietSnapshots.size() > MAX_QUIET_SNAPSHOTS) {
            java.util.Iterator<Long> it = quietSnapshots.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        persistIfBound();
    }

    public synchronized QuietSnapshot getQuietSnapshot(long dialogId) {
        return quietSnapshots.get(dialogId);
    }

    public synchronized QuietSnapshot removeQuietSnapshot(long dialogId) {
        QuietSnapshot removed = quietSnapshots.remove(dialogId);
        if (removed != null) persistIfBound();
        return removed;
    }

    public synchronized List<QuietSnapshot> listQuietSnapshots() {
        return new ArrayList<>(quietSnapshots.values());
    }

    // --- Gatekeeper & Auto-Sub safety ---

    public static boolean isGatekeeperText(String text) {
        if (text == null || text.isEmpty()) return false;
        String low = text.toLowerCase(Locale.ROOT);
        for (Pattern pat : GATEKEEPER_RE) {
            if (pat.matcher(low).find()) return true;
        }
        return false;
    }

    public static boolean isVerifyButton(String label) {
        return label != null && VERIFY_BUTTON_RE.matcher(label.trim().toLowerCase(Locale.ROOT)).find();
    }

    public static boolean isSubscribeButton(String label) {
        return label != null && SUBSCRIBE_BUTTON_RE.matcher(label.trim().toLowerCase(Locale.ROOT)).find();
    }

    public static boolean isUnsafeButton(String label, String url, String callbackData) {
        if (label != null && UNSAFE_BUTTON_LABEL_RE.matcher(label).find()) return true;
        if (url != null && UNSAFE_BUTTON_URL_RE.matcher(url).find()) return true;
        return callbackData != null && UNSAFE_BUTTON_LABEL_RE.matcher(callbackData).find();
    }

    public static List<String> extractChannelLinks(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyList();
        Set<String> targets = new LinkedHashSet<>();
        Matcher tm = T_ME_LINK_RE.matcher(text);
        while (tm.find()) {
            String target = LINK_TRAILING_PUNCT_RE.matcher(tm.group(1) + tm.group(2)).replaceAll("");
            if (!target.isEmpty()) targets.add(target);
        }
        Matcher jg = TG_JOIN_RE.matcher(text);
        while (jg.find()) {
            String invite = LINK_TRAILING_PUNCT_RE.matcher(jg.group(1)).replaceAll("");
            if (!invite.isEmpty()) targets.add("+" + invite);
        }
        Matcher mm = MENTION_LINK_RE.matcher(text);
        while (mm.find()) {
            targets.add(mm.group(1));
        }
        return new ArrayList<>(targets);
    }

    // --- Recent RPC diagnostic ring ---

    public synchronized void recordPingRpc(long dialogId, String stage, boolean ok, String detail) {
        rpcHistory.add(new PingRpcRecord(dialogId, stage, ok, detail, System.currentTimeMillis() / 1000L));
        while (rpcHistory.size() > 64) {
            rpcHistory.remove(0);
        }
    }

    public synchronized String formatRecentRpcForDialog(long dialogId) {
        long now = System.currentTimeMillis() / 1000L;
        StringBuilder sb = new StringBuilder();
        for (int i = rpcHistory.size() - 1; i >= 0; i--) {
            PingRpcRecord r = rpcHistory.get(i);
            if (r.dialogId == dialogId) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(r.stage).append(": ").append(r.ok ? "ok" : r.detail)
                        .append(" (").append(Math.max(0L, now - r.timestampSec)).append("с назад)");
            }
        }
        return sb.length() == 0 ? "нет запросов в этой сессии" : sb.toString();
    }

    // --- Pure-Java lossless serialization (no org.json needed for host JVM tests) ---

    public synchronized String serializeState() {
        StringBuilder sb = new StringBuilder();
        for (Long wl : whitelist) {
            sb.append("WL\t").append(wl).append('\n');
        }
        for (MuteRule mr : muteRules.values()) {
            sb.append("MUTE\t").append(mr.senderId).append('\t').append(mr.scopeChatId)
                    .append('\t').append(mr.wholeChat ? '1' : '0')
                    .append('\t').append(esc(mr.mode)).append('\n');
        }
        for (int acc = 0; acc < 5; acc++) {
            for (Long dmDid : getDmAutoDeleteMutedDialogs(acc)) {
                sb.append("DMMUTE\t").append(acc).append('\t').append(dmDid).append('\n');
            }
        }
        for (QuietSnapshot qs : quietSnapshots.values()) {
            sb.append("QUIET\t").append(qs.dialogId).append('\t').append(qs.prevNotifyType)
                    .append('\t').append(qs.prevMuteUntil).append('\t').append(qs.prevSilent ? '1' : '0')
                    .append('\t').append(qs.prevShowPreviews ? '1' : '0')
                    .append('\t').append(esc(qs.prevSoundTitle))
                    .append('\t').append(esc(qs.prevSoundPath))
                    .append('\t').append(qs.prevSoundDocId).append('\n');
        }
        for (BroadcastCampaign c : campaigns.values()) {
            sb.append("CAMP\t").append(esc(c.name)).append('\t').append(esc(c.text))
                    .append('\t').append(c.mode).append('\t').append(c.intervalSec)
                    .append('\t').append(c.counterThreshold).append('\t').append(esc(c.folderName))
                    .append('\t').append(c.disablePreview ? '1' : '0')
                    .append('\t').append(c.enabled ? '1' : '0')
                    .append('\t').append(joinLongs(c.targetChats))
                    .append('\t').append(esc(formatButtonsPreview(c.buttons)))
                    .append('\t').append(c.ownerAccount).append('\n');
            sb.append("CAMPEX\t").append(esc(c.name))
                    .append('\t').append(joinInts(c.folderIds))
                    .append('\t').append(esc(joinStrings(c.folderNames)))
                    .append('\t').append(joinLongs(c.includeChatIds))
                    .append('\t').append(joinLongs(c.excludeChatIds))
                    .append('\t').append(c.filterFlags)
                    .append('\t').append(c.minDelaySec)
                    .append('\t').append(c.maxDelaySec)
                    .append('\t').append(c.batchSize)
                    .append('\t').append(c.batchPauseSec)
                    .append('\t').append(c.repeatIntervalMin)
                    .append('\t').append(esc(c.mediaPath))
                    .append('\t').append(c.sentCount)
                    .append('\t').append(c.failedCount)
                    .append('\t').append(esc(c.lastError))
                    .append('\t').append(esc(serializeEntitiesJson(c.getEntitiesSnapshot())))
                    .append('\t').append(Math.max(0, c.autoDeleteSec)).append('\n');
            for (Map.Entry<Long, Long> tsEntry : c.chatLastSentAt.entrySet()) {
                Long cid = tsEntry.getKey();
                Long ts = tsEntry.getValue();
                if (cid != null && ts != null && ts > 0L) {
                    sb.append("TS\t").append(esc(c.name)).append('\t').append(cid).append('\t').append(ts).append('\n');
                }
            }
            for (Map.Entry<Long, Integer> cntEntry : c.chatCounters.entrySet()) {
                Long cid = cntEntry.getKey();
                Integer cnt = cntEntry.getValue();
                if (cid != null && cnt != null && cnt > 0) {
                    long updatedAt = c.chatCounterUpdatedAt.getOrDefault(cid, 0L);
                    sb.append("CNT\t").append(esc(c.name)).append('\t').append(cid).append('\t')
                            .append(cnt).append('\t').append(updatedAt).append('\n');
                }
            }
        }
        for (RotationRule rot : rotations.values()) {
            sb.append("ROT\t").append(esc(rot.name)).append('\t')
                    .append(esc(String.join("\u001F", rot.campaignNames))).append('\n');
        }
        return sb.toString();
    }

    public synchronized void loadFromSerializedState(String raw) {
        campaigns.clear();
        rotations.clear();
        whitelist.clear();
        whitelistFast.clear();
        muteRules.clear();
        muteRulesFast.clear();
        dmAutoDeleteMuted.clear();
        folderTargetsCache.clear();
        floodWaitUntilMs.clear();
        inFlightLeaseUntilMs.clear();
        quietSnapshots.clear();
        activeCampaignCount.set(0);
        activeCounterCampaignCount.set(0);
        loadedFromConfig = true;
        deserializeIntoSelf(raw);
    }

    private void deserializeIntoSelf(String raw) {
        if (raw == null || raw.isEmpty()) return;
        for (String line : raw.split("\\r?\\n")) {
            if (line.isEmpty()) continue;
            String[] p = line.split("\t", -1);
            try {
                if ("WL".equals(p[0]) && p.length >= 2) {
                    long uid = Long.parseLong(p[1]);
                    whitelist.add(uid);
                    whitelistFast.add(uid);
                } else if ("MUTE".equals(p[0]) && p.length >= 5) {
                    long sid = Long.parseLong(p[1]);
                    long cid = Long.parseLong(p[2]);
                    boolean wc = "1".equals(p[3]);
                    String mode = unesc(p[4]);
                    String k = muteKey(sid, cid, wc);
                    MuteRule mr = new MuteRule(sid, cid, wc, mode);
                    muteRules.put(k, mr);
                    muteRulesFast.put(k, mr);
                } else if ("DMMUTE".equals(p[0]) && p.length >= 3) {
                    int acc = Integer.parseInt(p[1]);
                    long did = Long.parseLong(p[2]);
                    if (acc >= 0 && acc < 5 && isEligibleDmAutoDeleteDialog(did, resolveSelfUserId(acc))) {
                        dmAutoDeleteMuted.put(dmMuteKey(acc, did), Boolean.TRUE);
                    }
                } else if ("QUIET".equals(p[0]) && p.length >= 9) {
                    long did = Long.parseLong(p[1]);
                    quietSnapshots.put(did, new QuietSnapshot(
                            did, Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                            "1".equals(p[4]), "1".equals(p[5]),
                            unesc(p[6]), unesc(p[7]), Long.parseLong(p[8])));
                } else if ("CAMP".equals(p[0]) && p.length >= 11) {
                    BroadcastCampaign c = new BroadcastCampaign(
                            unesc(p[1]), unesc(p[2]), Integer.parseInt(p[3]),
                            Long.parseLong(p[4]), Integer.parseInt(p[5]), unesc(p[6]));
                    c.disablePreview = "1".equals(p[7]);
                    c.enabled = "1".equals(p[8]);
                    if (!p[9].isEmpty()) {
                        for (String cidStr : p[9].split(",")) {
                            if (!cidStr.trim().isEmpty()) c.targetChats.add(Long.parseLong(cidStr.trim()));
                        }
                    }
                    String btnLayout = unesc(p[10]);
                    if (!btnLayout.isEmpty()) {
                        try {
                            c.buttons.addAll(parseButtonLayout(btnLayout));
                        } catch (IllegalArgumentException ignored) {
                            // Drop corrupt button layout without discarding the whole campaign record.
                        }
                    }
                    if (p.length >= 12 && !p[11].trim().isEmpty()) {
                        try {
                            c.ownerAccount = Integer.parseInt(p[11].trim());
                        } catch (NumberFormatException ignored) {
                            c.ownerAccount = -1;
                        }
                    }
                    c.refreshTargetSnapshot();
                    campaigns.put(c.name, c);
                } else if ("CAMPEX".equals(p[0]) && p.length >= 13) {
                    BroadcastCampaign c = campaigns.get(unesc(p[1]));
                    if (c != null) {
                        c.folderIds.clear();
                        if (!p[2].isEmpty()) {
                            for (String fid : p[2].split(",")) {
                                if (!fid.trim().isEmpty()) c.folderIds.add(Integer.parseInt(fid.trim()));
                            }
                        }
                        c.folderNames.clear();
                        String fNamesRaw = unesc(p[3]);
                        if (!fNamesRaw.isEmpty()) {
                            for (String fn : fNamesRaw.split("\u001F")) {
                                if (!fn.trim().isEmpty()) c.folderNames.add(fn.trim());
                            }
                        } else if (!c.folderName.isEmpty()) {
                            c.folderNames.add(c.folderName);
                        }
                        c.includeChatIds.clear();
                        if (!p[4].isEmpty()) {
                            for (String cid : p[4].split(",")) {
                                if (!cid.trim().isEmpty()) c.includeChatIds.add(Long.parseLong(cid.trim()));
                            }
                        }
                        c.excludeChatIds.clear();
                        if (!p[5].isEmpty()) {
                            for (String cid : p[5].split(",")) {
                                if (!cid.trim().isEmpty()) c.excludeChatIds.add(Long.parseLong(cid.trim()));
                            }
                        }
                        c.filterFlags = Integer.parseInt(p[6]);
                        c.minDelaySec = Math.max(1, Integer.parseInt(p[7]));
                        c.maxDelaySec = Math.max(c.minDelaySec, Integer.parseInt(p[8]));
                        c.batchSize = Math.max(1, Integer.parseInt(p[9]));
                        c.batchPauseSec = Math.max(0, Integer.parseInt(p[10]));
                        c.repeatIntervalMin = Math.max(0, Integer.parseInt(p[11]));
                        c.mediaPath = unesc(p[12]);
                        if (p.length >= 16) {
                            c.sentCount = Math.max(0, Integer.parseInt(p[13]));
                            c.failedCount = Math.max(0, Integer.parseInt(p[14]));
                            c.lastError = unesc(p[15]);
                        }
                        if (p.length >= 17 && !p[16].isEmpty()) {
                            c.setEntities(deserializeEntitiesJson(unesc(p[16])));
                        } else {
                            c.setEntities(Collections.emptyList());
                        }
                        if (p.length >= 18 && !p[17].trim().isEmpty()) {
                            try {
                                c.autoDeleteSec = Math.max(0, Math.min(86400, Integer.parseInt(p[17].trim())));
                            } catch (NumberFormatException ignored) {
                                c.autoDeleteSec = 0;
                            }
                        } else {
                            c.autoDeleteSec = 0;
                        }
                        c.refreshTargetSnapshot();
                    }
                } else if ("TS".equals(p[0]) && p.length >= 4) {
                    BroadcastCampaign c = campaigns.get(unesc(p[1]));
                    if (c != null) {
                        long cid = Long.parseLong(p[2]);
                        long ts = Long.parseLong(p[3]);
                        if (ts > 0L) c.chatLastSentAt.put(cid, ts);
                    }
                } else if ("CNT".equals(p[0]) && p.length >= 5) {
                    BroadcastCampaign c = campaigns.get(unesc(p[1]));
                    if (c != null) {
                        long cid = Long.parseLong(p[2]);
                        int cnt = Integer.parseInt(p[3]);
                        long upd = Long.parseLong(p[4]);
                        if (cnt > 0) c.chatCounters.put(cid, cnt);
                        if (upd > 0L) c.chatCounterUpdatedAt.put(cid, upd);
                    }
                } else if ("ROT".equals(p[0]) && p.length >= 3) {
                    String name = unesc(p[1]);
                    String joined = unesc(p[2]);
                    List<String> names = new ArrayList<>();
                    String delim = joined.indexOf('\u001F') >= 0 ? "\u001F" : ",";
                    for (String item : joined.split(delim)) {
                        if (!item.trim().isEmpty()) names.add(item.trim());
                    }
                    if (!names.isEmpty()) rotations.put(name, new RotationRule(name, names));
                }
            } catch (Throwable ignored) {}
        }
        for (BroadcastCampaign c : campaigns.values()) {
            normalizeManualOnlyCampaign(c);
        }
        recomputeActiveCampaignCountLocked();
    }

    private static ScheduledThreadPoolExecutor getPersistExecutor() {
        ScheduledThreadPoolExecutor exec = persistExecutor;
        if (exec != null) return exec;
        synchronized (ColgramColemailerEngine.class) {
            exec = persistExecutor;
            if (exec == null) {
                ScheduledThreadPoolExecutor created = new ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(r, "colgram-colemailer-persist");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 2);
                    return t;
                });
                created.setKeepAliveTime(15, TimeUnit.SECONDS);
                created.allowCoreThreadTimeOut(true);
                created.setRemoveOnCancelPolicy(true);
                persistExecutor = created;
                exec = created;
            }
            return exec;
        }
    }

    private static long effectivePersistDebounceMs() {
        try {
            ColgramCryoPulse.CryoSnapshot snap = ColgramCryoPulse.snapshot();
            if (snap != null && (snap.coolLock || !snap.appForeground || !snap.screenInteractive)) {
                return PERSIST_DEBOUNCE_COOL_BG_MS;
            }
        } catch (Throwable ignored) {}
        return PERSIST_DEBOUNCE_MS;
    }

    /** Immediately flushes any pending debounced state serialization (call on background/stop/pause). */
    public void flushPersistNow() {
        if (!persistent) return;
        java.util.concurrent.ScheduledFuture<?> fut = pendingPersistFuture;
        if (fut != null) {
            fut.cancel(false);
            pendingPersistFuture = null;
        }
        if (persistPending.compareAndSet(true, false)) {
            try {
                ColgramConfig.setColemailerState(serializeState());
            } catch (Throwable ignored) {}
        }
    }

    private void persistIfBound() {
        if (!persistent) return;
        if (!persistPending.compareAndSet(false, true)) return;
        long delayMs = effectivePersistDebounceMs();
        try {
            pendingPersistFuture = getPersistExecutor().schedule(() -> {
                pendingPersistFuture = null;
                if (persistPending.compareAndSet(true, false)) {
                    try {
                        ColgramConfig.setColemailerState(serializeState());
                    } catch (Throwable ignored) {}
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            pendingPersistFuture = null;
            if (persistPending.compareAndSet(true, false)) {
                try {
                    ColgramConfig.setColemailerState(serializeState());
                } catch (Throwable ignored2) {}
            }
        }
    }

    /** Diagnostics for bounded-cache stability tests. */
    public int getFloodBackoffCacheSize() {
        return floodWaitUntilMs.size();
    }

    public int getInFlightLeaseCacheSize() {
        return inFlightLeaseUntilMs.size();
    }

    public int getFolderTargetsCacheSize() {
        return folderTargetsCache.size();
    }

    public synchronized int getQuietSnapshotsCount() {
        return quietSnapshots.size();
    }

    public synchronized int getDeliveryLogSize() {
        return deliveryLog.size();
    }

    public synchronized int getRpcHistorySize() {
        return rpcHistory.size();
    }

    private static String joinLongs(Set<Long> ids) {
        StringBuilder sb = new StringBuilder();
        for (Long id : ids) {
            if (sb.length() > 0) sb.append(',');
            sb.append(id);
        }
        return sb.toString();
    }

    private static String joinInts(Set<Integer> ids) {
        StringBuilder sb = new StringBuilder();
        for (Integer id : ids) {
            if (sb.length() > 0) sb.append(',');
            sb.append(id);
        }
        return sb.toString();
    }

    private static String joinStrings(Set<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            if (item == null || item.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append('\u001F');
            sb.append(item.trim());
        }
        return sb.toString();
    }

    private static String esc(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        return raw.replace("\\", "\\\\")
                .replace("\t", "\\t")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private static String unesc(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char nxt = raw.charAt(++i);
                if (nxt == 't') sb.append('\t');
                else if (nxt == 'n') sb.append('\n');
                else if (nxt == 'r') sb.append('\r');
                else sb.append(nxt);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String jsonEsc(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (ch < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                    break;
            }
        }
        return sb.toString();
    }
}

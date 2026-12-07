package org.colgram.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM policy for native bottom-bar tab discovery, dynamic toggle persistence,
 * ViewPager position projection, and adaptive dock width calculations.
 */
public final class ColgramBottomBarPolicy {

    public static final String KEY_CHATS = "chats";
    public static final String KEY_NEWS = "news";
    public static final String KEY_CONTACTS = "contacts";
    public static final String KEY_CALLS = "calls";
    public static final String KEY_SETTINGS = "settings";
    public static final String KEY_PROFILE = "profile";
    public static final String UNKNOWN_PREFIX = "native_";
    /** By default, Contacts and Calls are hidden at the bottom (clean 4-tab bar: Chats, News, Settings, Profile). */
    public static final String DEFAULT_DISABLED_NATIVE_KEYS_SERIALIZED = KEY_CONTACTS + "," + KEY_CALLS;
    public static final Set<String> DEFAULT_DISABLED_NATIVE_KEYS;

    public static final class NativeTabDescriptor {
        public final String key;
        public final String defaultTitle;
        public final String defaultSubtitle;
        public final boolean lockedOn;
        public final boolean preExposed;

        public NativeTabDescriptor(String key, String defaultTitle, String defaultSubtitle,
                boolean lockedOn, boolean preExposed) {
            this.key = key;
            this.defaultTitle = defaultTitle;
            this.defaultSubtitle = defaultSubtitle;
            this.lockedOn = lockedOn;
            this.preExposed = preExposed;
        }
    }

    public static final class DiscoveredTabRecord {
        public final String key;
        public final String observedLabel;
        public final int originalPagerPos;
        public final boolean lockedOn;

        public DiscoveredTabRecord(String key, String observedLabel, int originalPagerPos, boolean lockedOn) {
            this.key = key == null ? "" : key.trim();
            this.observedLabel = observedLabel == null ? "" : observedLabel.trim();
            this.originalPagerPos = originalPagerPos;
            this.lockedOn = lockedOn;
        }
    }

    public static final class LiveTabSlot {
        public final String key;
        public final String label;
        public final int tabIndex;
        public final int originalPagerPos;

        public LiveTabSlot(String key, String label, int tabIndex, int originalPagerPos) {
            this.key = key == null ? "" : key.trim();
            this.label = label == null ? "" : label.trim();
            this.tabIndex = tabIndex;
            this.originalPagerPos = originalPagerPos;
        }
    }

    public static final class SettingsTabEntry {
        public final String key;
        public final String title;
        public final String subtitle;
        public final boolean lockedOn;
        public final boolean enabled;
        public final boolean liveDetected;

        public SettingsTabEntry(String key, String title, String subtitle,
                boolean lockedOn, boolean enabled, boolean liveDetected) {
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
            this.lockedOn = lockedOn;
            this.enabled = enabled;
            this.liveDetected = liveDetected;
        }
    }

    public static final class TabProjection {
        public final int totalRawCount;
        public final int activeCount;
        public final int[] activeToOriginalPagerPos;
        public final int[] originalPagerToActivePos;
        public final boolean[] visibleByTabIndex;
        public final String[] keysByTabIndex;
        public final String[] activeKeys;

        public TabProjection(int totalRawCount,
                int activeCount,
                int[] activeToOriginalPagerPos,
                int[] originalPagerToActivePos,
                boolean[] visibleByTabIndex,
                String[] keysByTabIndex,
                String[] activeKeys) {
            this.totalRawCount = totalRawCount;
            this.activeCount = activeCount;
            this.activeToOriginalPagerPos = activeToOriginalPagerPos;
            this.originalPagerToActivePos = originalPagerToActivePos;
            this.visibleByTabIndex = visibleByTabIndex;
            this.keysByTabIndex = keysByTabIndex;
            this.activeKeys = activeKeys;
        }

        public int resolveActivePosFromOriginalPagerPos(int originalPagerPos) {
            if (originalPagerPos < 0 || originalPagerPos >= originalPagerToActivePos.length) {
                return -1;
            }
            return originalPagerToActivePos[originalPagerPos];
        }

        public int resolveOriginalPagerPosFromActivePos(int activePos) {
            if (activeToOriginalPagerPos.length == 0) {
                return 0;
            }
            if (activePos < 0) {
                return activeToOriginalPagerPos[0];
            }
            if (activePos >= activeToOriginalPagerPos.length) {
                return activeToOriginalPagerPos[activeToOriginalPagerPos.length - 1];
            }
            return activeToOriginalPagerPos[activePos];
        }

        public int clampActivePos(int activePos) {
            if (activeCount <= 0) {
                return 0;
            }
            if (activePos < 0) {
                return 0;
            }
            if (activePos >= activeCount) {
                return activeCount - 1;
            }
            return activePos;
        }

        public int findActivePosByKey(String key) {
            if (key == null) {
                return -1;
            }
            for (int i = 0; i < activeKeys.length; i++) {
                if (key.equals(activeKeys[i])) {
                    return i;
                }
            }
            return -1;
        }

        public boolean isPagerPositionVisible(int originalPagerPos) {
            return resolveActivePosFromOriginalPagerPos(originalPagerPos) >= 0;
        }
    }

    private static final List<NativeTabDescriptor> KNOWN_DESCRIPTORS;
    private static final Map<String, NativeTabDescriptor> KNOWN_BY_KEY;

    static {
        List<NativeTabDescriptor> list = new ArrayList<>();
        list.add(new NativeTabDescriptor(
                KEY_CHATS,
                "Чаты",
                "Основной список чатов (всегда включён)",
                true,
                true));
        list.add(new NativeTabDescriptor(
                KEY_NEWS,
                "Новости",
                "Лента публикаций подписанных каналов Telegram",
                false,
                true));
        list.add(new NativeTabDescriptor(
                KEY_CONTACTS,
                "Контакты",
                "Вкладка контактов Telegram",
                false,
                true));
        list.add(new NativeTabDescriptor(
                KEY_CALLS,
                "Звонки",
                "Вкладка недавних звонков",
                false,
                true));
        list.add(new NativeTabDescriptor(
                KEY_SETTINGS,
                "Настройки",
                "Вкладка системных настроек (при скрытии доступна в меню сверху)",
                false,
                true));
        list.add(new NativeTabDescriptor(
                KEY_PROFILE,
                "Профиль",
                "Вкладка профиля аккаунта",
                false,
                true));
        KNOWN_DESCRIPTORS = Collections.unmodifiableList(list);

        Map<String, NativeTabDescriptor> map = new LinkedHashMap<>();
        for (NativeTabDescriptor d : KNOWN_DESCRIPTORS) {
            map.put(d.key, d);
        }
        KNOWN_BY_KEY = Collections.unmodifiableMap(map);

        Set<String> defaultDisabled = new LinkedHashSet<>();
        defaultDisabled.add(KEY_CONTACTS);
        defaultDisabled.add(KEY_CALLS);
        DEFAULT_DISABLED_NATIVE_KEYS = Collections.unmodifiableSet(defaultDisabled);
    }

    public static boolean isDefaultDisabled(String key) {
        if (key == null) {
            return false;
        }
        return DEFAULT_DISABLED_NATIVE_KEYS.contains(key.trim().toLowerCase(Locale.ROOT));
    }

    private ColgramBottomBarPolicy() {
    }

    public static List<NativeTabDescriptor> getKnownDescriptors() {
        return KNOWN_DESCRIPTORS;
    }

    public static NativeTabDescriptor findKnownDescriptor(String key) {
        if (key == null) {
            return null;
        }
        return KNOWN_BY_KEY.get(key.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isToggleLocked(String key) {
        if (key == null) {
            return false;
        }
        String norm = key.trim().toLowerCase(Locale.ROOT);
        NativeTabDescriptor desc = KNOWN_BY_KEY.get(norm);
        return desc != null && desc.lockedOn;
    }

    public static boolean isNativeTabEnabled(String key, Set<String> disabledKeys) {
        if (key == null || key.trim().isEmpty()) {
            return true;
        }
        String norm = key.trim().toLowerCase(Locale.ROOT);
        if (isToggleLocked(norm)) {
            return true;
        }
        return disabledKeys == null || !disabledKeys.contains(norm);
    }

    public static String stableHash(String input) {
        String source = input == null ? "" : input.trim().toLowerCase(Locale.ROOT);
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        int hash = 0x811c9dc5;
        for (byte b : bytes) {
            hash ^= (b & 0xff);
            hash *= 0x01000193;
        }
        return String.format(Locale.US, "%08x", hash);
    }

    public static String classifyNativeTab(String rawLabel, int tabIndex, int originalPagerPos,
            int totalTabCount, boolean isAvatarTab, boolean showCallsTabHint) {
        return classifyNativeTab(
                rawLabel, tabIndex, originalPagerPos, totalTabCount, -1, isAvatarTab, showCallsTabHint);
    }

    public static String classifyNativeTab(String rawLabel, int tabIndex, int originalPagerPos,
            int totalTabCount, int maxOriginalPagerPos, boolean isAvatarTab, boolean showCallsTabHint) {
        String norm = rawLabel == null ? "" : rawLabel.trim().toLowerCase(Locale.ROOT);

        if (isAvatarTab) {
            return KEY_PROFILE;
        }

        String byLabel = classifyByLabel(norm);
        if (byLabel != null) {
            return byLabel;
        }

        if (tabIndex == 0 && originalPagerPos == 0) {
            return KEY_CHATS;
        }

        boolean standard4Pager = (maxOriginalPagerPos == 3)
                || (maxOriginalPagerPos < 0 && totalTabCount == 4);
        if (totalTabCount == 4 && standard4Pager && originalPagerPos >= 0 && originalPagerPos <= 3) {
            if (originalPagerPos == 1) {
                return KEY_CONTACTS;
            }
            if (originalPagerPos == 2) {
                return showCallsTabHint ? KEY_CALLS : KEY_SETTINGS;
            }
            if (originalPagerPos == 3) {
                return KEY_PROFILE;
            }
        }

        // Standard 12.10.6 MainTabsActivity holds 5 GlassTabViews sharing originalPagerPos == 2
        // for Settings (index 2) and Calls (index 3), with Profile (index 4) at originalPagerPos == 3.
        if (totalTabCount == 5 && (maxOriginalPagerPos == 3 || maxOriginalPagerPos < 0)) {
            if (tabIndex == 1 && originalPagerPos == 1) {
                return KEY_CONTACTS;
            }
            if (tabIndex == 2 && originalPagerPos == 2) {
                return KEY_SETTINGS;
            }
            if (tabIndex == 3 && originalPagerPos == 2) {
                return KEY_CALLS;
            }
            if (tabIndex == 4 && originalPagerPos == 3) {
                return KEY_PROFILE;
            }
        }

        // CG27 decoupled 6-tab MainTabsActivity (Chats=0, News=1, Contacts=2, Settings=3, Calls=4, Profile=5)
        // and legacy 6-view/5-pager layout (maxOriginalPagerPos == 4).
        if (totalTabCount == 6 && (maxOriginalPagerPos == 5 || maxOriginalPagerPos == 4)) {
            if (maxOriginalPagerPos == 5 && tabIndex == 1 && originalPagerPos == 1) {
                return KEY_NEWS;
            }
            if (tabIndex == 2 && originalPagerPos == 2) {
                return KEY_CONTACTS;
            }
            if (tabIndex == 3 && originalPagerPos == 3) {
                return KEY_SETTINGS;
            }
            if (tabIndex == 4 && (originalPagerPos == 4 || (maxOriginalPagerPos == 4 && originalPagerPos == 3))) {
                return KEY_CALLS;
            }
            if (tabIndex == 5 && (originalPagerPos == 5 || (maxOriginalPagerPos == 4 && originalPagerPos == 4))) {
                return KEY_PROFILE;
            }
        }

        String seed = norm.isEmpty() ? ("slot_" + originalPagerPos + "_" + tabIndex) : norm;
        return UNKNOWN_PREFIX + stableHash(seed);
    }

    private static String classifyByLabel(String norm) {
        if (norm.isEmpty()) {
            return null;
        }
        if ("chats".equals(norm) || "чаты".equals(norm)
                || "dialogs".equals(norm) || "диалоги".equals(norm)
                || "all chats".equals(norm) || "все чаты".equals(norm)) {
            return KEY_CHATS;
        }
        if ("news".equals(norm) || "новости".equals(norm)
                || "channels".equals(norm) || "каналы".equals(norm)
                || "channel".equals(norm) || "канал".equals(norm)
                || "feed".equals(norm) || "лента".equals(norm)
                || norm.contains("news") || norm.contains("новост")) {
            return KEY_NEWS;
        }
        if ("contacts".equals(norm) || "контакты".equals(norm)) {
            return KEY_CONTACTS;
        }
        if ("calls".equals(norm) || "звонки".equals(norm) || "recent calls".equals(norm)) {
            return KEY_CALLS;
        }
        if ("settings".equals(norm) || "настройки".equals(norm)) {
            return KEY_SETTINGS;
        }
        if ("profile".equals(norm) || "профиль".equals(norm)
                || "my profile".equals(norm) || "мой профиль".equals(norm)) {
            return KEY_PROFILE;
        }
        return null;
    }

    public static Set<String> parseDisabledKeys(String serialized) {
        Set<String> out = new LinkedHashSet<>();
        if (serialized == null || serialized.trim().isEmpty()) {
            return out;
        }
        String[] parts = serialized.split("[,;\\s]+");
        for (String p : parts) {
            String clean = p == null ? "" : p.trim().toLowerCase(Locale.ROOT);
            if (!clean.isEmpty() && !isToggleLocked(clean)) {
                out.add(clean);
            }
        }
        return out;
    }

    public static String serializeDisabledKeys(Set<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            String clean = k == null ? "" : k.trim().toLowerCase(Locale.ROOT);
            if (clean.isEmpty() || isToggleLocked(clean)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(clean);
        }
        return sb.toString();
    }

    public static List<DiscoveredTabRecord> parseDiscoveredTabs(String raw) {
        List<DiscoveredTabRecord> list = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return list;
        }
        String[] lines = raw.split("\n");
        Set<String> seen = new LinkedHashSet<>();
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            if (fields.length < 3) {
                continue;
            }
            String key = unescapeField(fields[0]).trim().toLowerCase(Locale.ROOT);
            if (key.isEmpty() || !seen.add(key)) {
                continue;
            }
            String label = unescapeField(fields[1]).trim();
            int pos = -1;
            try {
                pos = Integer.parseInt(fields[2].trim());
            } catch (NumberFormatException ignored) {
                pos = -1;
            }
            boolean locked = (fields.length >= 4 && "1".equals(fields[3].trim())) || isToggleLocked(key);
            list.add(new DiscoveredTabRecord(key, label, pos, locked));
        }
        return list;
    }

    public static String serializeDiscoveredTabs(List<DiscoveredTabRecord> records) {
        if (records == null || records.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new LinkedHashSet<>();
        for (DiscoveredTabRecord rec : records) {
            if (rec == null || rec.key.isEmpty()) {
                continue;
            }
            String normKey = rec.key.trim().toLowerCase(Locale.ROOT);
            if (!seen.add(normKey)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(escapeField(normKey))
                    .append('\t')
                    .append(escapeField(rec.observedLabel))
                    .append('\t')
                    .append(rec.originalPagerPos)
                    .append('\t')
                    .append((rec.lockedOn || isToggleLocked(normKey)) ? '1' : '0');
        }
        return sb.toString();
    }

    public static List<DiscoveredTabRecord> mergeDiscoveredTabs(
            List<DiscoveredTabRecord> existing, List<DiscoveredTabRecord> observed) {
        Map<String, DiscoveredTabRecord> merged = new LinkedHashMap<>();
        if (existing != null) {
            for (DiscoveredTabRecord rec : existing) {
                if (rec != null && !rec.key.isEmpty()) {
                    String k = rec.key.toLowerCase(Locale.ROOT);
                    merged.put(k, new DiscoveredTabRecord(
                            k, rec.observedLabel, rec.originalPagerPos, rec.lockedOn || isToggleLocked(k)));
                }
            }
        }
        if (observed != null) {
            for (DiscoveredTabRecord rec : observed) {
                if (rec == null || rec.key.isEmpty()) {
                    continue;
                }
                String k = rec.key.toLowerCase(Locale.ROOT);
                DiscoveredTabRecord prev = merged.get(k);
                String label = !rec.observedLabel.isEmpty() ? rec.observedLabel
                        : (prev != null ? prev.observedLabel : "");
                int pos = rec.originalPagerPos >= 0 ? rec.originalPagerPos
                        : (prev != null ? prev.originalPagerPos : -1);
                boolean locked = rec.lockedOn || isToggleLocked(k) || (prev != null && prev.lockedOn);
                merged.put(k, new DiscoveredTabRecord(k, label, pos, locked));
            }
        }
        return new ArrayList<>(merged.values());
    }

    public static List<SettingsTabEntry> buildSettingsEntries(
            Set<String> disabledKeys, List<DiscoveredTabRecord> discovered) {
        Map<String, DiscoveredTabRecord> byKey = new LinkedHashMap<>();
        if (discovered != null) {
            for (DiscoveredTabRecord rec : discovered) {
                if (rec != null && !rec.key.isEmpty()) {
                    byKey.put(rec.key.toLowerCase(Locale.ROOT), rec);
                }
            }
        }

        List<SettingsTabEntry> entries = new ArrayList<>();
        Set<String> added = new LinkedHashSet<>();

        for (NativeTabDescriptor desc : KNOWN_DESCRIPTORS) {
            added.add(desc.key);
            DiscoveredTabRecord live = byKey.get(desc.key);
            boolean enabled = isNativeTabEnabled(desc.key, disabledKeys);
            String subtitle = desc.defaultSubtitle;
            if (live != null && !live.observedLabel.isEmpty() && KEY_NEWS.equals(desc.key)) {
                subtitle = "Обнаружена в клиенте: " + live.observedLabel;
            }
            entries.add(new SettingsTabEntry(
                    desc.key,
                    desc.defaultTitle,
                    subtitle,
                    desc.lockedOn,
                    enabled,
                    live != null));
        }

        if (discovered != null) {
            for (DiscoveredTabRecord rec : discovered) {
                if (rec == null || rec.key.isEmpty()) {
                    continue;
                }
                String k = rec.key.toLowerCase(Locale.ROOT);
                if (!added.add(k)) {
                    continue;
                }
                String title = !rec.observedLabel.isEmpty() ? rec.observedLabel : ("Вкладка " + k);
                String subtitle = "Обнаружена автоматически (" + k
                        + (rec.originalPagerPos >= 0 ? ", позиция " + rec.originalPagerPos : "") + ")";
                boolean locked = rec.lockedOn || isToggleLocked(k);
                boolean enabled = locked || isNativeTabEnabled(k, disabledKeys);
                entries.add(new SettingsTabEntry(k, title, subtitle, locked, enabled, true));
            }
        }
        return entries;
    }

    /**
     * Resolves active slots when multiple native GlassTabViews share the same originalPagerPos
     * (e.g. Settings + Calls both mapped to POSITION_CALLS_OR_SETTINGS across 5-view, 6-view, or
     * future upstream layouts) without hardcoding child count or raw child indices.
     */
    public static List<LiveTabSlot> resolveActiveSlotsForDuplicatePositions(
            List<LiveTabSlot> rawSlots, boolean showCallsTab) {
        return resolveActiveSlotsForDuplicatePositions(rawSlots, null, showCallsTab);
    }

    public static List<LiveTabSlot> resolveActiveSlotsForDuplicatePositions(
            List<LiveTabSlot> rawSlots, boolean[] initiallyVisible, boolean showCallsTab) {
        return resolveActiveSlotsForDuplicatePositions(rawSlots, initiallyVisible, showCallsTab, null);
    }

    public static List<LiveTabSlot> resolveActiveSlotsForDuplicatePositions(
            List<LiveTabSlot> rawSlots, boolean[] initiallyVisible, boolean showCallsTab, Set<String> disabledKeys) {
        List<LiveTabSlot> out = new ArrayList<>();
        if (rawSlots == null || rawSlots.isEmpty()) {
            return out;
        }
        Map<Integer, List<Integer>> byOrigPos = new LinkedHashMap<>();
        for (int i = 0; i < rawSlots.size(); i++) {
            LiveTabSlot slot = rawSlots.get(i);
            if (slot == null) {
                continue;
            }
            List<Integer> group = byOrigPos.get(slot.originalPagerPos);
            if (group == null) {
                group = new ArrayList<>();
                byOrigPos.put(slot.originalPagerPos, group);
            }
            group.add(i);
        }
        for (List<Integer> group : byOrigPos.values()) {
            if (group.size() == 1) {
                out.add(rawSlots.get(group.get(0)));
                continue;
            }
            int chosenIdx = -1;
            int settingsIdx = -1;
            int callsIdx = -1;
            for (int idx : group) {
                String k = rawSlots.get(idx).key.trim().toLowerCase(Locale.ROOT);
                if (KEY_SETTINGS.equals(k)) {
                    settingsIdx = idx;
                } else if (KEY_CALLS.equals(k)) {
                    callsIdx = idx;
                }
            }
            if (settingsIdx >= 0 && callsIdx >= 0) {
                if (disabledKeys != null) {
                    boolean settingsEn = isNativeTabEnabled(KEY_SETTINGS, disabledKeys);
                    boolean callsEn = isNativeTabEnabled(KEY_CALLS, disabledKeys);
                    if (callsEn && !settingsEn) {
                        chosenIdx = callsIdx;
                    } else if (settingsEn && !callsEn) {
                        chosenIdx = settingsIdx;
                    } else {
                        chosenIdx = showCallsTab ? callsIdx : settingsIdx;
                    }
                } else {
                    chosenIdx = showCallsTab ? callsIdx : settingsIdx;
                }
            } else if (initiallyVisible != null) {
                for (int idx : group) {
                    if (idx >= 0 && idx < initiallyVisible.length && initiallyVisible[idx]) {
                        chosenIdx = idx;
                        break;
                    }
                }
            }
            if (chosenIdx < 0) {
                chosenIdx = group.get(0);
            }
            out.add(rawSlots.get(chosenIdx));
        }
        return out;
    }

    public static TabProjection computeProjection(List<LiveTabSlot> slots, Set<String> disabledKeys) {
        if (slots == null || slots.isEmpty()) {
            return new TabProjection(0, 0, new int[0], new int[0], new boolean[0], new String[0], new String[0]);
        }

        int n = slots.size();
        int maxOrigPos = -1;
        boolean[] visible = new boolean[n];
        String[] keys = new String[n];
        int visibleCount = 0;

        for (int i = 0; i < n; i++) {
            LiveTabSlot slot = slots.get(i);
            String key = slot != null ? slot.key.trim().toLowerCase(Locale.ROOT) : "";
            int origPos = slot != null ? slot.originalPagerPos : i;
            if (origPos > maxOrigPos) {
                maxOrigPos = origPos;
            }
            keys[i] = key;
            boolean en = isNativeTabEnabled(key, disabledKeys);
            visible[i] = en;
            if (en) {
                visibleCount++;
            }
        }

        // Guardrail: never allow 0 visible tabs when slots are present.
        if (visibleCount == 0) {
            int fallbackIdx = 0;
            for (int i = 0; i < n; i++) {
                if (KEY_CHATS.equals(keys[i])) {
                    fallbackIdx = i;
                    break;
                }
            }
            visible[fallbackIdx] = true;
            visibleCount = 1;
        }

        int[] origToActive = new int[Math.max(maxOrigPos + 1, n)];
        for (int i = 0; i < origToActive.length; i++) {
            origToActive[i] = -1;
        }

        // Preserve ascending originalPagerPos ordering for ViewPagerFixed fragment indexing.
        List<LiveTabSlot> enabledOrdered = new ArrayList<>(visibleCount);
        for (int i = 0; i < n; i++) {
            if (visible[i]) {
                LiveTabSlot s = slots.get(i);
                int origPos = s != null ? s.originalPagerPos : i;
                enabledOrdered.add(new LiveTabSlot(keys[i], s != null ? s.label : "", i, origPos));
            }
        }
        enabledOrdered.sort((a, b) -> {
            int cmp = Integer.compare(a.originalPagerPos, b.originalPagerPos);
            return cmp != 0 ? cmp : Integer.compare(a.tabIndex, b.tabIndex);
        });

        int[] activeToOrig = new int[enabledOrdered.size()];
        String[] activeKeys = new String[enabledOrdered.size()];
        for (int activePos = 0; activePos < enabledOrdered.size(); activePos++) {
            LiveTabSlot item = enabledOrdered.get(activePos);
            activeToOrig[activePos] = item.originalPagerPos;
            activeKeys[activePos] = item.key;
            if (item.originalPagerPos >= 0 && item.originalPagerPos < origToActive.length) {
                origToActive[item.originalPagerPos] = activePos;
            }
        }

        return new TabProjection(
                n,
                enabledOrdered.size(),
                activeToOrig,
                origToActive,
                visible,
                keys,
                activeKeys);
    }

    public static int computeAdaptiveDockWidthPx(
            int screenWidthPx, int horizontalMarginsPx, int tabsPaddingHorizontalPx,
            int visibleTabCount, float density) {
        float safeDensity = density > 0f ? density : 1f;
        int count = Math.max(1, visibleTabCount);
        int innerDp = count <= 4 ? 328 : (328 + (count - 4) * 68);
        int desired = Math.round(innerDp * safeDensity) + Math.max(0, tabsPaddingHorizontalPx);
        int maxAllowed = Math.max(0, screenWidthPx - Math.max(0, horizontalMarginsPx));
        if (maxAllowed <= 0) {
            return desired;
        }
        return Math.min(desired, maxAllowed);
    }

    public static int computeMinTotalWidthForTabsPx(
            int visibleTabCount, int maxTotalWidthForTabsPx, float density) {
        if (visibleTabCount <= 0 || maxTotalWidthForTabsPx <= 0) {
            return 0;
        }
        float safeDensity = density > 0f ? density : 1f;
        int targetDp;
        if (visibleTabCount == 1) {
            targetDp = 104;
        } else if (visibleTabCount == 2) {
            targetDp = 184;
        } else if (visibleTabCount == 3) {
            targetDp = 256;
        } else {
            targetDp = 320;
        }
        return Math.min(Math.round(targetDp * safeDensity), maxTotalWidthForTabsPx);
    }

    public static int computeExtraSlotsPerPage(int availableWidthPx, int minSlotPx, int maxSlotsPerPage) {
        if (availableWidthPx <= 0 || minSlotPx <= 0) {
            return Math.max(1, maxSlotsPerPage);
        }
        int fit = availableWidthPx / minSlotPx;
        int maxAllowed = Math.max(1, maxSlotsPerPage);
        return Math.max(1, Math.min(maxAllowed, fit));
    }

    public static int computePageCount(int enabledExtraCount, int slotsPerPage) {
        if (enabledExtraCount <= 0) {
            return 1;
        }
        int perPage = Math.max(1, slotsPerPage);
        return 1 + (enabledExtraCount + perPage - 1) / perPage;
    }

    private static String escapeField(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("%", "%25").replace("\t", "%09").replace("\n", "%0A").replace("\r", "");
    }

    private static String unescapeField(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                String hex = s.substring(i + 1, i + 3);
                if ("25".equals(hex)) {
                    out.append('%');
                    i += 2;
                    continue;
                }
                if ("09".equals(hex)) {
                    out.append('\t');
                    i += 2;
                    continue;
                }
                if ("0A".equalsIgnoreCase(hex)) {
                    out.append('\n');
                    i += 2;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }
}

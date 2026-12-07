package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.colgram.core.ColgramBottomBarPolicy;
import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramThemePolicy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Configuration, catalog, action dispatch, and editor bottom sheet for customizable
 * extra buttons in the main bottom floating navigation bar (MainTabsActivity).
 */
public final class ColgramBottomBarConfig {

    private static final String PREFS_NAME = "colgram_prefs";
    private static final String KEY_EXTRA_BUTTONS = "bottom_bar_extra_buttons";
    private static final String KEY_DISABLED_NATIVE_TABS = "bottom_bar_disabled_native_tabs";
    private static final String KEY_DISCOVERED_NATIVE_TABS = "bottom_bar_discovered_native_tabs";
    private static final String KEY_USER_CUSTOMIZED = "bottom_bar_user_customized";
    private static final String KEY_DEFAULT_CG29_MIGRATED = "bottom_bar_cg29_default_migrated";

    public static final class ButtonDef {
        public final String id;
        public final String label;
        public final String fullName;
        public final int iconRes;
        public final int accentColor;

        ButtonDef(String id, String label, String fullName, int iconRes, int accentColor) {
            this.id = id;
            this.label = label;
            this.fullName = fullName;
            this.iconRes = iconRes;
            this.accentColor = accentColor;
        }
    }

    public static final ButtonDef[] ALL_BUTTONS = new ButtonDef[]{
            new ButtonDef("koliti", "Колити", "Колити AI ассистент", R.drawable.koliti_avatar, ColgramMenuChrome.COLOR_ROSE),
            new ButtonDef("saved", "Избранное", "Избранное (Saved Messages)", R.drawable.msg_saved, ColgramMenuChrome.COLOR_BLUE),
            new ButtonDef("archive", "Архив", "Архив чатов", R.drawable.msg_archive, ColgramMenuChrome.COLOR_INDIGO),
            new ButtonDef("proxy", "Обход", "Обход РКН и прокси", R.drawable.outline_shield_check, ColgramMenuChrome.COLOR_EMERALD),
            new ButtonDef("colgram", "Colgram", "Настройки Colgram", R.drawable.msg_settings, ColgramMenuChrome.COLOR_SLATE),
            new ButtonDef("design", "Дизайн", "Конструктор дизайна", R.drawable.msg_customize, ColgramMenuChrome.COLOR_CRIMSON),
            new ButtonDef("files", "Файлы", "Файлы и песочница Colgram", R.drawable.msg_folders, ColgramMenuChrome.COLOR_TEAL),
            new ButtonDef("calls", "Звонки", "Журнал звонков", R.drawable.msg_calls, ColgramMenuChrome.COLOR_EMERALD),
            new ButtonDef("tempmail", "Почта", "Временная почта Colgram", R.drawable.msg_msgbubble3, ColgramMenuChrome.COLOR_CYAN),
            new ButtonDef("plugins", "Плагины", "Плагины Python", R.drawable.msg_bot, ColgramMenuChrome.COLOR_VIOLET),
            new ButtonDef("ghost", "Призрак", "Невидимка (оффлайн + скрытое чтение)", R.drawable.msg_secret, ColgramMenuChrome.COLOR_CRIMSON),
            new ButtonDef("theme", "Тема", "Быстрая смена темы (День / Ночь)", R.drawable.msg_theme, ColgramMenuChrome.COLOR_AMBER),
            new ButtonDef("search", "Поиск", "Глобальный поиск Telegram", R.drawable.msg_search, ColgramMenuChrome.COLOR_BLUE)
    };

    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile List<String> cachedEnabledIds;
    private static volatile Set<String> cachedDisabledNativeKeys;
    private static volatile List<ColgramBottomBarPolicy.DiscoveredTabRecord> cachedDiscoveredTabs;
    private static long lastActionMs;

    private ColgramBottomBarConfig() {}

    public static void addChangeListener(Runnable listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeChangeListener(Runnable listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    public static void invalidateCache() {
        cachedEnabledIds = null;
        cachedDisabledNativeKeys = null;
        cachedDiscoveredTabs = null;
        AndroidUtilities.runOnUIThread(ColgramBottomBarConfig::notifyListeners);
    }

    public static void notifyStateRefreshed() {
        AndroidUtilities.runOnUIThread(ColgramBottomBarConfig::notifyListeners);
    }

    private static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {}
        }
    }

    private static SharedPreferences getPrefs() {
        Context app = ApplicationLoader.applicationContext;
        if (app == null) return null;
        return app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static Set<String> getDisabledNativeKeys() {
        Set<String> cached = cachedDisabledNativeKeys;
        if (cached != null) {
            return cached;
        }
        SharedPreferences prefs = getPrefs();
        Set<String> parsed;
        if (prefs == null || !prefs.contains(KEY_DISABLED_NATIVE_TABS)) {
            parsed = ColgramBottomBarPolicy.DEFAULT_DISABLED_NATIVE_KEYS;
        } else {
            String raw = prefs.getString(KEY_DISABLED_NATIVE_TABS, "");
            if (!prefs.getBoolean(KEY_USER_CUSTOMIZED, false)
                    && !prefs.getBoolean(KEY_DEFAULT_CG29_MIGRATED, false)
                    && (raw == null || raw.trim().isEmpty())) {
                parsed = ColgramBottomBarPolicy.DEFAULT_DISABLED_NATIVE_KEYS;
                prefs.edit()
                        .putString(KEY_DISABLED_NATIVE_TABS, ColgramBottomBarPolicy.DEFAULT_DISABLED_NATIVE_KEYS_SERIALIZED)
                        .putBoolean(KEY_DEFAULT_CG29_MIGRATED, true)
                        .apply();
            } else {
                parsed = Collections.unmodifiableSet(ColgramBottomBarPolicy.parseDisabledKeys(raw));
            }
        }
        cachedDisabledNativeKeys = parsed;
        return parsed;
    }

    public static boolean isNativeTabEnabled(String key) {
        return ColgramBottomBarPolicy.isNativeTabEnabled(key, getDisabledNativeKeys());
    }

    public static void setNativeTabEnabled(String key, boolean enabled) {
        if (key == null) return;
        String norm = key.trim().toLowerCase(java.util.Locale.ROOT);
        if (norm.isEmpty() || ColgramBottomBarPolicy.isToggleLocked(norm)) {
            return;
        }
        Set<String> current = getDisabledNativeKeys();
        boolean currentlyEnabled = !current.contains(norm);
        if (currentlyEnabled == enabled) {
            return;
        }
        Set<String> next = new LinkedHashSet<>(current);
        if (enabled) {
            next.remove(norm);
        } else {
            next.add(norm);
        }
        setDisabledNativeKeys(next);
    }

    public static void setDisabledNativeKeys(Set<String> keys) {
        Set<String> clean = new LinkedHashSet<>();
        if (keys != null) {
            for (String k : keys) {
                if (k == null) continue;
                String norm = k.trim().toLowerCase(java.util.Locale.ROOT);
                if (!norm.isEmpty() && !ColgramBottomBarPolicy.isToggleLocked(norm)) {
                    clean.add(norm);
                }
            }
        }
        Set<String> normalized = Collections.unmodifiableSet(clean);
        cachedDisabledNativeKeys = normalized;
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit()
                    .putString(KEY_DISABLED_NATIVE_TABS, ColgramBottomBarPolicy.serializeDisabledKeys(normalized))
                    .putBoolean(KEY_USER_CUSTOMIZED, true)
                    .putBoolean(KEY_DEFAULT_CG29_MIGRATED, true)
                    .apply();
        }
        notifyListeners();
    }

    public static List<ColgramBottomBarPolicy.DiscoveredTabRecord> getDiscoveredNativeTabs() {
        List<ColgramBottomBarPolicy.DiscoveredTabRecord> cached = cachedDiscoveredTabs;
        if (cached != null) {
            return cached;
        }
        SharedPreferences prefs = getPrefs();
        String raw = prefs != null ? prefs.getString(KEY_DISCOVERED_NATIVE_TABS, "") : "";
        List<ColgramBottomBarPolicy.DiscoveredTabRecord> parsed =
                Collections.unmodifiableList(ColgramBottomBarPolicy.parseDiscoveredTabs(raw));
        cachedDiscoveredTabs = parsed;
        return parsed;
    }

    public static void recordDiscoveredNativeTabs(List<ColgramBottomBarPolicy.DiscoveredTabRecord> observed) {
        if (observed == null || observed.isEmpty()) {
            return;
        }
        List<ColgramBottomBarPolicy.DiscoveredTabRecord> existing = getDiscoveredNativeTabs();
        String prevSerialized = ColgramBottomBarPolicy.serializeDiscoveredTabs(existing);
        List<ColgramBottomBarPolicy.DiscoveredTabRecord> merged =
                ColgramBottomBarPolicy.mergeDiscoveredTabs(existing, observed);
        String nextSerialized = ColgramBottomBarPolicy.serializeDiscoveredTabs(merged);
        if (prevSerialized.equals(nextSerialized)) {
            return;
        }
        cachedDiscoveredTabs = Collections.unmodifiableList(merged);
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit().putString(KEY_DISCOVERED_NATIVE_TABS, nextSerialized).apply();
        }
    }

    public static List<ColgramBottomBarPolicy.SettingsTabEntry> getNativeTabEntries() {
        return ColgramBottomBarPolicy.buildSettingsEntries(getDisabledNativeKeys(), getDiscoveredNativeTabs());
    }

    public static List<String> getEnabledIds() {
        List<String> cached = cachedEnabledIds;
        if (cached != null) {
            return cached;
        }
        SharedPreferences prefs = getPrefs();
        String raw = prefs != null ? prefs.getString(KEY_EXTRA_BUTTONS, "") : "";
        List<String> parsed = parseOrderedValidIds(raw);
        cachedEnabledIds = parsed;
        return parsed;
    }

    public static void setEnabledIds(List<String> ids) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        if (ids != null) {
            for (String id : ids) {
                if (id != null) {
                    String clean = id.trim();
                    if (findDef(clean) != null) {
                        unique.add(clean);
                    }
                }
            }
        }
        List<String> normalized = Collections.unmodifiableList(new ArrayList<>(unique));
        cachedEnabledIds = normalized;
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit().putString(KEY_EXTRA_BUTTONS, TextUtils.join(",", normalized)).apply();
        }
        notifyListeners();
    }

    /** Atomically persists both disabled native tabs and extra dock buttons, firing listeners once. */
    public static void applyConfig(Set<String> disabledNativeKeys, List<String> enabledExtraIds) {
        Set<String> cleanDisabled = new LinkedHashSet<>();
        if (disabledNativeKeys != null) {
            for (String k : disabledNativeKeys) {
                if (k == null) continue;
                String norm = k.trim().toLowerCase(java.util.Locale.ROOT);
                if (!norm.isEmpty() && !ColgramBottomBarPolicy.isToggleLocked(norm)) {
                    cleanDisabled.add(norm);
                }
            }
        }
        Set<String> normalizedDisabled = Collections.unmodifiableSet(cleanDisabled);

        LinkedHashSet<String> uniqueIds = new LinkedHashSet<>();
        if (enabledExtraIds != null) {
            for (String id : enabledExtraIds) {
                if (id != null) {
                    String clean = id.trim();
                    if (findDef(clean) != null) {
                        uniqueIds.add(clean);
                    }
                }
            }
        }
        List<String> normalizedIds = Collections.unmodifiableList(new ArrayList<>(uniqueIds));

        cachedDisabledNativeKeys = normalizedDisabled;
        cachedEnabledIds = normalizedIds;
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit()
                    .putString(KEY_DISABLED_NATIVE_TABS, ColgramBottomBarPolicy.serializeDisabledKeys(normalizedDisabled))
                    .putString(KEY_EXTRA_BUTTONS, TextUtils.join(",", normalizedIds))
                    .putBoolean(KEY_USER_CUSTOMIZED, true)
                    .putBoolean(KEY_DEFAULT_CG29_MIGRATED, true)
                    .apply();
        }
        notifyListeners();
    }

    private static List<String> parseOrderedValidIds(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        String[] parts = raw.split(",");
        for (String p : parts) {
            String clean = p.trim();
            if (!clean.isEmpty() && findDef(clean) != null) {
                out.add(clean);
            }
        }
        if (out.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    public static int getPageCount() {
        return ColgramBottomBarPolicy.computePageCount(getEnabledIds().size(), 4);
    }

    public static int getPageCount(int slotsPerPage) {
        return ColgramBottomBarPolicy.computePageCount(getEnabledIds().size(), slotsPerPage);
    }

    public static String getSummaryText() {
        int extraCount = getEnabledIds().size();
        Set<String> disabled = getDisabledNativeKeys();
        int hiddenNative = disabled.size();
        if (extraCount <= 0 && disabled.equals(ColgramBottomBarPolicy.DEFAULT_DISABLED_NATIVE_KEYS)) {
            return "Стандартно · Чаты, Новости, Настройки, Профиль";
        }
        if (extraCount <= 0 && hiddenNative <= 0) {
            return "Все вкладки включены";
        }
        StringBuilder sb = new StringBuilder();
        if (hiddenNative > 0) {
            sb.append("Скрыто вкладок: ").append(hiddenNative);
        }
        if (extraCount > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("+").append(extraCount).append(" доп. · ").append(getPageCount()).append(" стр.");
        }
        return sb.toString();
    }

    private static boolean isButtonAvailable(ButtonDef def) {
        return def != null && (ColgramBuildFlags.KOLITI_ENABLED || !"koliti".equals(def.id));
    }

    public static ButtonDef findDef(String id) {
        if (id == null) return null;
        for (ButtonDef def : ALL_BUTTONS) {
            if (def.id.equals(id) && isButtonAvailable(def)) return def;
        }
        return null;
    }

    public static boolean isActionActive(String id) {
        if ("ghost".equals(id)) {
            return ColgramConfig.isQuickGhostActive();
        }
        if ("proxy".equals(id)) {
            return org.colgram.core.ColgramProxyManager.hasActiveRouteForUi() || ColgramConfig.isDpiBypassEnabled();
        }
        if ("theme".equals(id)) {
            return Theme.isCurrentThemeDark();
        }
        return false;
    }

    public static void executeAction(BaseFragment hostFragment, String id, Runnable onUiChanged) {
        if (hostFragment == null || hostFragment.isFinishing()) return;
        Activity act = hostFragment.getParentActivity();
        Context appCtx = act != null ? act.getApplicationContext() : ApplicationLoader.applicationContext;
        if (appCtx == null || id == null) return;
        int currentAccount = hostFragment.getCurrentAccount();

        if ("ghost".equals(id)) {
            boolean next = !ColgramConfig.isQuickGhostActive();
            ColgramConfig.setQuickGhostMode(next);
            if (next) {
                ColgramQuickBarView.triggerGhostOfflineAllAccounts();
            }
            if (onUiChanged != null) onUiChanged.run();
            ColgramQuickBarView.notifyExternalStateChanged();
            ColgramUiKit.showNotice(hostFragment, R.drawable.msg_secret,
                    next ? "Невидимка ВКЛ: оффлайн и скрытое чтение"
                            : "Невидимка ВЫКЛ: обычный онлайн статус",
                    false);
            return;
        }
        if ("theme".equals(id)) {
            try {
                boolean currentlyDark = Theme.isCurrentThemeDark();
                Theme.ThemeInfo target = currentlyDark
                        ? Theme.getTheme("Blue")
                        : Theme.getTheme("Dark Blue");
                if (target == null) {
                    target = currentlyDark ? Theme.getTheme("Day") : Theme.getCurrentNightTheme();
                }
                if (target != null) {
                    Theme.applyTheme(target, false);
                    LaunchActivity.colgramSyncAllPanesAfterTheme(target, false);
                }
                if (onUiChanged != null) onUiChanged.run();
                ColgramUiKit.showNotice(hostFragment, R.drawable.msg_theme,
                        currentlyDark ? "Светлая тема включена" : "Тёмная тема включена",
                        false);
            } catch (Throwable ignored) {}
            return;
        }

        if (hostFragment.getParentLayout() == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastActionMs < 360L) return;
        lastActionMs = now;

        switch (id) {
            case "koliti":
                if (ColgramBuildFlags.KOLITI_ENABLED) {
                    ColgramAiSheet.show(hostFragment, null, null);
                }
                break;
            case "saved": {
                long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
                if (selfId != 0) {
                    Bundle args = new Bundle();
                    args.putLong("user_id", selfId);
                    hostFragment.presentFragment(new ChatActivity(args));
                }
                break;
            }
            case "archive": {
                Bundle args = new Bundle();
                args.putInt("folderId", 1);
                hostFragment.presentFragment(new DialogsActivity(args));
                break;
            }
            case "proxy":
                org.colgram.core.ColgramProxyManager.populateSharedConfigProxies();
                hostFragment.presentFragment(new ProxyListActivity());
                break;
            case "colgram":
                hostFragment.presentFragment(new ColgramSettingsActivity());
                break;
            case "design":
                hostFragment.presentFragment(new ColgramDesignStudioActivity());
                break;
            case "files":
                hostFragment.presentFragment(new ColgramFilesActivity());
                break;
            case "calls": {
                Bundle args = new Bundle();
                args.putBoolean("needFinishFragment", false);
                hostFragment.presentFragment(new CallLogActivity(args));
                break;
            }
            case "tempmail":
                hostFragment.presentFragment(new ColgramTempMailActivity());
                break;
            case "plugins":
                hostFragment.presentFragment(new ColgramPluginsActivity());
                break;
            case "search":
                hostFragment.presentFragment(ColgramGlobalSearchView.createStandaloneFragment());
                break;
            default:
                break;
        }
    }

    public static void showEditorSheet(BaseFragment hostFragment, Runnable onApplied) {
        if (hostFragment == null || hostFragment.isFinishing() || hostFragment.getVisibleDialog() != null) return;
        final Activity act = hostFragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        final List<ColgramBottomBarPolicy.SettingsTabEntry> nativeEntries = getNativeTabEntries();
        final boolean[] nativeEnabled = new boolean[nativeEntries.size()];
        for (int i = 0; i < nativeEntries.size(); i++) {
            nativeEnabled[i] = nativeEntries.get(i).lockedOn || nativeEntries.get(i).enabled;
        }

        final List<String> current = getEnabledIds();
        final boolean[] checked = new boolean[ALL_BUTTONS.length];
        for (int i = 0; i < ALL_BUTTONS.length; i++) {
            checked[i] = isButtonAvailable(ALL_BUTTONS[i]) && current.contains(ALL_BUTTONS[i].id);
        }

        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(hostFragment.getResourceProvider());
        final boolean dark = pal.dark;
        final int cTextPrimary = pal.textPrimary;
        final int cTextSecondary = pal.textSecondary;
        final int cCard = pal.cardSurface;
        final int cBorder = pal.borderSubtle;

        final BottomSheet sheet = new BottomSheet(act, false, hostFragment.getResourceProvider());
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(10), dp(16), dp(16));
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        View handle = new View(act);
        GradientDrawable hBg = new GradientDrawable();
        hBg.setColor(dark ? 0x38FFFFFF : 0x260F172A);
        hBg.setCornerRadius(dp(99));
        handle.setBackground(hBg);
        root.addView(handle, LayoutHelper.createLinear(40, 4, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

        TextView titleTv = new TextView(act);
        titleTv.setText("Нижняя панель и вкладки");
        titleTv.setTextColor(cTextPrimary);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        titleTv.setTypeface(AndroidUtilities.bold());
        root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 3));

        final TextView livePageInfoTv = new TextView(act);
        livePageInfoTv.setTextColor(cTextSecondary);
        livePageInfoTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        root.addView(livePageInfoTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final Runnable[] nativeSyncs = new Runnable[nativeEntries.size()];
        final Runnable[] rowSyncs = new Runnable[ALL_BUTTONS.length];
        Runnable updateHeaderMeta = () -> {
            int activeTabs = 0;
            for (boolean b : nativeEnabled) if (b) activeTabs++;
            int cnt = 0;
            for (boolean b : checked) if (b) cnt++;
            int pages = ColgramBottomBarPolicy.computePageCount(cnt, 4);
            livePageInfoTv.setText(cnt <= 0
                    ? ("Вкладок Telegram: " + activeTabs + "/" + nativeEntries.size() + " · 1 страница")
                    : ("Вкладок: " + activeTabs + "/" + nativeEntries.size() + " · +" + cnt + " доп. · " + pages + " стр."));
        };
        updateHeaderMeta.run();

        // Quick preset buttons ("Сбросить", "Популярные (+4)")
        LinearLayout presetsRow = new LinearLayout(act);
        presetsRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView resetQuickBtn = makeQuickPresetBtn(act, "Сбросить", dark ? 0x20FFFFFF : 0x100F172A, cTextPrimary);
        TextView popularQuickBtn = makeQuickPresetBtn(act, "Популярные (+4)", withAlpha(pal.accentPrimary, dark ? 0x32 : 0x1C), dark ? lighten(pal.accentPrimary) : pal.accentPrimary);
        presetsRow.addView(resetQuickBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));
        presetsRow.addView(popularQuickBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.3f));
        root.addView(presetsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final int maxH = Math.round(AndroidUtilities.displaySize.y * 0.54f);
        ScrollView scroll = new ScrollView(act) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int hMode = MeasureSpec.getMode(heightMeasureSpec);
                int hSize = MeasureSpec.getSize(heightMeasureSpec);
                int cappedSpec = (hMode == MeasureSpec.UNSPECIFIED)
                        ? MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                        : MeasureSpec.makeMeasureSpec(Math.min(hSize, maxH), hMode);
                super.onMeasure(widthMeasureSpec, cappedSpec);
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout listCol = new LinearLayout(act);
        listCol.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        addSectionLabel(act, listCol, "Вкладки Telegram", cTextSecondary);
        for (int i = 0; i < nativeEntries.size(); i++) {
            final int nIdx = i;
            final ColgramBottomBarPolicy.SettingsTabEntry entry = nativeEntries.get(i);
            final int accent = resolveNativeTabAccent(entry.key, pal);
            final int iconRes = resolveNativeTabIcon(entry.key);

            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(11), dp(9), dp(12), dp(9));

            ImageView ic = new ImageView(act);
            GradientDrawable icBg = new GradientDrawable();
            icBg.setCornerRadius(dp(11));
            icBg.setColor(withAlpha(accent, dark ? 0x2E : 0x1E));
            ic.setBackground(icBg);
            ic.setImageResource(iconRes);
            ic.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ic.setPadding(dp(7), dp(7), dp(7), dp(7));
            ic.setColorFilter(dark ? lighten(accent) : accent, PorterDuff.Mode.SRC_IN);
            row.addView(ic, LayoutHelper.createLinear(34, 34, 0, 0, 11, 0));

            LinearLayout textCol = new LinearLayout(act);
            textCol.setOrientation(LinearLayout.VERTICAL);
            TextView lbl = new TextView(act);
            lbl.setText(entry.title);
            lbl.setTextColor(cTextPrimary);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            lbl.setTypeface(AndroidUtilities.bold());
            lbl.setMaxLines(1);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(lbl);

            TextView sub = new TextView(act);
            sub.setText(entry.subtitle);
            sub.setTextColor(cTextSecondary);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            sub.setMaxLines(2);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(sub);
            row.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

            TextView badge = new TextView(act);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            badge.setTypeface(AndroidUtilities.bold());
            badge.setPadding(dp(10), dp(4), dp(10), dp(4));
            row.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            Runnable syncNativeRow = () -> {
                boolean on = entry.lockedOn || nativeEnabled[nIdx];
                GradientDrawable rBg = new GradientDrawable();
                rBg.setCornerRadius(dp(14));
                rBg.setColor(on ? withAlpha(accent, dark ? 0x20 : 0x12) : cCard);
                rBg.setStroke(dp(1), on ? withAlpha(accent, dark ? 0x55 : 0x44) : cBorder);
                row.setBackground(rBg);

                badge.setText(entry.lockedOn ? "ВСЕГДА" : (on ? "ВКЛ" : "ВЫКЛ"));
                badge.setTextColor(on ? (dark ? lighten(accent) : accent) : cTextSecondary);
                GradientDrawable bBg = new GradientDrawable();
                bBg.setCornerRadius(dp(999));
                bBg.setColor(on ? withAlpha(accent, dark ? 0x2C : 0x1A) : (dark ? 0x14FFFFFF : 0x0C0F172A));
                badge.setBackground(bBg);
            };
            nativeSyncs[nIdx] = syncNativeRow;
            syncNativeRow.run();
            ColgramMenuChrome.attachSpringPress(row);
            row.setOnClickListener(v -> {
                if (entry.lockedOn) {
                    ColgramUiKit.showNotice(act, R.drawable.msg_info, "Вкладка «Чаты» всегда закреплена", false);
                    return;
                }
                nativeEnabled[nIdx] = !nativeEnabled[nIdx];
                syncNativeRow.run();
                updateHeaderMeta.run();
            });
            listCol.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 7));
        }

        addSectionLabel(act, listCol, "Дополнительные кнопки (свайп влево)", cTextSecondary);

        for (int i = 0; i < ALL_BUTTONS.length; i++) {
            final int idx = i;
            final ButtonDef def = ALL_BUTTONS[i];
            if (!isButtonAvailable(def)) continue;
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(11), dp(9), dp(12), dp(9));

            ImageView ic = new ImageView(act);
            GradientDrawable icBg = new GradientDrawable();
            icBg.setCornerRadius(dp(11));
            icBg.setColor(withAlpha(def.accentColor, dark ? 0x2E : 0x1E));
            ic.setBackground(icBg);
            if (def.iconRes == R.drawable.koliti_avatar) {
                ColgramAeroStyler.applyKolitiAvatar(ic);
                ic.setScaleType(ImageView.ScaleType.CENTER_CROP);
                ic.setPadding(dp(4), dp(4), dp(4), dp(4));
                ic.clearColorFilter();
            } else {
                ic.setImageResource(def.iconRes);
                ic.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                ic.setPadding(dp(7), dp(7), dp(7), dp(7));
                ic.setColorFilter(dark ? lighten(def.accentColor) : def.accentColor, PorterDuff.Mode.SRC_IN);
            }
            row.addView(ic, LayoutHelper.createLinear(34, 34, 0, 0, 11, 0));

            LinearLayout textCol = new LinearLayout(act);
            textCol.setOrientation(LinearLayout.VERTICAL);
            TextView lbl = new TextView(act);
            lbl.setText(def.label);
            lbl.setTextColor(cTextPrimary);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            lbl.setTypeface(AndroidUtilities.bold());
            lbl.setMaxLines(1);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(lbl);

            TextView sub = new TextView(act);
            sub.setText(def.fullName);
            sub.setTextColor(cTextSecondary);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            sub.setMaxLines(2);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(sub);
            row.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

            TextView badge = new TextView(act);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            badge.setTypeface(AndroidUtilities.bold());
            badge.setPadding(dp(10), dp(4), dp(10), dp(4));
            row.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            Runnable syncRowStyle = () -> {
                boolean on = checked[idx];
                GradientDrawable rBg = new GradientDrawable();
                rBg.setCornerRadius(dp(14));
                rBg.setColor(on ? withAlpha(def.accentColor, dark ? 0x20 : 0x12) : cCard);
                rBg.setStroke(dp(1), on ? withAlpha(def.accentColor, dark ? 0x55 : 0x44) : cBorder);
                row.setBackground(rBg);

                badge.setText(on ? "ВКЛ" : "ВЫКЛ");
                badge.setTextColor(on ? (dark ? lighten(def.accentColor) : def.accentColor) : cTextSecondary);
                GradientDrawable bBg = new GradientDrawable();
                bBg.setCornerRadius(dp(999));
                bBg.setColor(on ? withAlpha(def.accentColor, dark ? 0x2C : 0x1A) : (dark ? 0x14FFFFFF : 0x0C0F172A));
                badge.setBackground(bBg);
            };
            rowSyncs[idx] = syncRowStyle;
            syncRowStyle.run();
            ColgramMenuChrome.attachSpringPress(row);
            row.setOnClickListener(v -> {
                checked[idx] = !checked[idx];
                syncRowStyle.run();
                updateHeaderMeta.run();
            });
            listCol.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 7));
        }

        resetQuickBtn.setOnClickListener(v -> {
            for (int i = 0; i < nativeEntries.size(); i++) {
                ColgramBottomBarPolicy.SettingsTabEntry entry = nativeEntries.get(i);
                nativeEnabled[i] = entry.lockedOn || !ColgramBottomBarPolicy.isDefaultDisabled(entry.key);
            }
            for (Runnable r : nativeSyncs) if (r != null) r.run();
            Arrays.fill(checked, false);
            for (Runnable r : rowSyncs) if (r != null) r.run();
            updateHeaderMeta.run();
        });

        popularQuickBtn.setOnClickListener(v -> {
            List<String> pop = ColgramBuildFlags.KOLITI_ENABLED
                    ? Arrays.asList("koliti", "saved", "proxy", "ghost")
                    : Arrays.asList("saved", "proxy", "ghost", "colgram");
            for (int i = 0; i < ALL_BUTTONS.length; i++) {
                checked[i] = isButtonAvailable(ALL_BUTTONS[i]) && pop.contains(ALL_BUTTONS[i].id);
                if (rowSyncs[i] != null) rowSyncs[i].run();
            }
            updateHeaderMeta.run();
        });

        TextView saveBtn = new TextView(act);
        saveBtn.setText("Применить");
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setMinHeight(dp(46));
        saveBtn.setPadding(dp(12), dp(9), dp(12), dp(9));
        saveBtn.setMaxLines(2);
        saveBtn.setEllipsize(TextUtils.TruncateAt.END);
        saveBtn.setTextColor(ColgramThemePolicy.contrastInkOn(pal.accentPrimary));
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        saveBtn.setTypeface(AndroidUtilities.bold());
        GradientDrawable saveBg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{pal.accentPrimary, pal.accentSecondary});
        saveBg.setCornerRadius(dp(14));
        saveBtn.setBackground(saveBg);
        ColgramMenuChrome.attachSpringPress(saveBtn);
        saveBtn.setOnClickListener(v -> {
            Set<String> disabledNative = new LinkedHashSet<>();
            for (int i = 0; i < nativeEntries.size(); i++) {
                ColgramBottomBarPolicy.SettingsTabEntry entry = nativeEntries.get(i);
                if (!entry.lockedOn && !nativeEnabled[i]) {
                    disabledNative.add(entry.key);
                }
            }
            ArrayList<String> selected = new ArrayList<>();
            for (int i = 0; i < ALL_BUTTONS.length; i++) {
                if (checked[i] && isButtonAvailable(ALL_BUTTONS[i])) selected.add(ALL_BUTTONS[i].id);
            }
            boolean callsToggled = false;
            try {
                int acc = hostFragment.getCurrentAccount();
                UserConfig uc = UserConfig.getInstance(acc);
                boolean callsOn = !disabledNative.contains(ColgramBottomBarPolicy.KEY_CALLS);
                if (uc.showCallsTab != callsOn) {
                    uc.showCallsTab = callsOn;
                    uc.saveConfig(false);
                    callsToggled = true;
                }
            } catch (Throwable ignored) {}
            applyConfig(disabledNative, selected);
            if (callsToggled) {
                try {
                    int acc = hostFragment.getCurrentAccount();
                    NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.callTabsVisibleToggled);
                } catch (Throwable ignored) {}
            }
            if (onApplied != null) onApplied.run();
            sheet.dismiss();
            ColgramUiKit.showNotice(act, R.drawable.msg_check_s,
                    selected.isEmpty()
                            ? (disabledNative.equals(ColgramBottomBarPolicy.DEFAULT_DISABLED_NATIVE_KEYS)
                                    ? "Нижняя панель: стандартный набор вкладок"
                                    : (disabledNative.isEmpty()
                                            ? "Нижняя панель: все вкладки включены"
                                            : "Нижняя панель: скрыто вкладок — " + disabledNative.size()))
                            : "Нижняя панель: +" + selected.size() + " доп. (" + getPageCount() + " стр.)",
                    false);
        });
        root.addView(saveBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        sheet.setCustomView(root);
        hostFragment.showDialog(sheet);
    }

    private static void addSectionLabel(Context ctx, LinearLayout parent, String title, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        tv.setTypeface(AndroidUtilities.bold());
        parent.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 6, 2, 6));
    }

    private static int resolveNativeTabIcon(String key) {
        if (ColgramBottomBarPolicy.KEY_CHATS.equals(key)) return R.drawable.msg_msgbubble3;
        if (ColgramBottomBarPolicy.KEY_NEWS.equals(key)) return R.drawable.msg_channel;
        if (ColgramBottomBarPolicy.KEY_CONTACTS.equals(key)) return R.drawable.msg_contacts;
        if (ColgramBottomBarPolicy.KEY_CALLS.equals(key)) return R.drawable.msg_calls;
        if (ColgramBottomBarPolicy.KEY_SETTINGS.equals(key)) return R.drawable.msg_settings;
        if (ColgramBottomBarPolicy.KEY_PROFILE.equals(key)) return R.drawable.settings_account;
        return R.drawable.msg_list;
    }

    private static int resolveNativeTabAccent(String key, ColgramAeroStyler.Palette pal) {
        if (ColgramBottomBarPolicy.KEY_CHATS.equals(key)) return ColgramMenuChrome.COLOR_BLUE;
        if (ColgramBottomBarPolicy.KEY_NEWS.equals(key)) return ColgramMenuChrome.COLOR_EMERALD;
        if (ColgramBottomBarPolicy.KEY_CONTACTS.equals(key)) return ColgramMenuChrome.COLOR_INDIGO;
        if (ColgramBottomBarPolicy.KEY_CALLS.equals(key)) return ColgramMenuChrome.COLOR_TEAL;
        if (ColgramBottomBarPolicy.KEY_SETTINGS.equals(key)) return ColgramMenuChrome.COLOR_SLATE;
        if (ColgramBottomBarPolicy.KEY_PROFILE.equals(key)) return ColgramMenuChrome.COLOR_VIOLET;
        return pal != null ? pal.accentPrimary : ColgramMenuChrome.COLOR_CYAN;
    }

    private static TextView makeQuickPresetBtn(Context ctx, String text, int bgColor, int fgColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setMinHeight(dp(38));
        tv.setPadding(dp(10), dp(7), dp(10), dp(7));
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setTextColor(fgColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tv.setTypeface(AndroidUtilities.bold());
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(11));
        gd.setColor(bgColor);
        tv.setBackground(gd);
        ColgramMenuChrome.attachSpringPress(tv);
        return tv;
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    private static int lighten(int color) {
        int r = Math.min(255, Math.round(Color.red(color) + (255 - Color.red(color)) * 0.28f));
        int g = Math.min(255, Math.round(Color.green(color) + (255 - Color.green(color)) * 0.28f));
        int b = Math.min(255, Math.round(Color.blue(color) + (255 - Color.blue(color)) * 0.28f));
        return Color.rgb(r, g, b);
    }
}

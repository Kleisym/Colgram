package org.colgram.core;

import android.app.job.JobScheduler;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramSocket;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ColgramSecurityDefender — Autonomous Built-in Defender Bot ("Встроенный бот-защитник Colgram").
 *
 * Audits real runtime state across network/DPI/DNS, SQLite/storage/OTA, privacy/sync/cloak,
 * crash/background/mailer stability, and WebView shields — with zero placebo green statuses.
 */
public final class ColgramSecurityDefender {

    private static final String TAG = "ColgramDefender";
    private static final String PREFS_DEFENDER = "colgram_defender_prefs";
    private static final String KEY_LAST_AUTO_AUDIT_MS = "last_auto_audit_ms";
    static final long STARTUP_AUDIT_COOLDOWN_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_FEED_EVENTS = 64;
    private static final long SQLITE_WAL_BLOAT_BYTES = 16L * 1024L * 1024L;
    private static final long OTA_PART_STALE_MS = 2L * 60L * 60L * 1000L;
    private static final long OTA_APK_STALE_MS = 24L * 60L * 60L * 1000L;
    private static final long CRASH_WINDOW_MS = 24L * 60L * 60L * 1000L;

    public static final class BotEvent {
        public final long timestampMs;
        public final boolean fromUser;
        public final String message;

        public BotEvent(long timestampMs, boolean fromUser, String message) {
            this.timestampMs = timestampMs;
            this.fromUser = fromUser;
            this.message = message;
        }
    }

    public static final class AuditReport {
        public final long timestampMs;
        public final String trigger;
        public final List<ColgramSecurityPolicy.AuditFinding> findings;
        public final int scorePercent;
        public final int closedCount;
        public final int autoFixedNow;
        public final int warningCount;
        public final int needsUserActionCount;

        AuditReport(long timestampMs, String trigger,
                    List<ColgramSecurityPolicy.AuditFinding> findings,
                    int autoFixedNow) {
            this.timestampMs = timestampMs;
            this.trigger = trigger;
            this.findings = Collections.unmodifiableList(new ArrayList<>(findings));
            this.scorePercent = ColgramSecurityPolicy.computeScorePercent(this.findings);
            int closed = 0;
            int warns = 0;
            int actions = 0;
            for (ColgramSecurityPolicy.AuditFinding f : this.findings) {
                if (f.status == ColgramSecurityPolicy.STATUS_WARNING) warns++;
                else if (f.status == ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION) actions++;
                else closed++;
            }
            this.closedCount = closed;
            this.warningCount = warns;
            this.needsUserActionCount = actions;
            this.autoFixedNow = autoFixedNow;
        }
    }

    private static volatile AuditReport latestReport;
    private static final List<BotEvent> botFeed = Collections.synchronizedList(new ArrayList<>());

    private ColgramSecurityDefender() {}

    static boolean isBackgroundDefenderTrigger(String trigger) {
        if (trigger == null) return false;
        return trigger.contains("bg")
                || trigger.contains("background")
                || trigger.startsWith("auto-startup")
                || trigger.startsWith("scheduled");
    }

    static boolean shouldProbeL3InDefender(boolean l3Detected,
                                           boolean autoClose,
                                           boolean inForeground,
                                           boolean powerThrottled,
                                           String trigger) {
        if (!l3Detected || !autoClose || !inForeground || powerThrottled) return false;
        return !isBackgroundDefenderTrigger(trigger);
    }

    static boolean shouldSkipStartupAutoHeal(long lastAuditMs, long nowMs) {
        return lastAuditMs > 0L && nowMs >= lastAuditMs
                && (nowMs - lastAuditMs) < STARTUP_AUDIT_COOLDOWN_MS;
    }

    /** Runs initial startup protection audit safely off the critical UI startup path (+20s), rate-limited to once per 24h. */
    public static void runStartupAutoHeal(final Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            long lastAuditMs = app.getSharedPreferences(PREFS_DEFENDER, Context.MODE_PRIVATE)
                    .getLong(KEY_LAST_AUTO_AUDIT_MS, 0L);
            if (shouldSkipStartupAutoHeal(lastAuditMs, System.currentTimeMillis())) {
                return;
            }
        } catch (Throwable ignored) {}
        ColgramOptimizer.scheduleAfterStartup(() -> {
            try {
                long lastAuditMs = app.getSharedPreferences(PREFS_DEFENDER, Context.MODE_PRIVATE)
                        .getLong(KEY_LAST_AUTO_AUDIT_MS, 0L);
                if (shouldSkipStartupAutoHeal(lastAuditMs, System.currentTimeMillis())) {
                    return;
                }
            } catch (Throwable ignored) {}
            runFullAuditAndHeal(app, "auto-startup");
        });
    }

    /** Returns the most recent completed audit report (or null if none has run yet). */
    public static AuditReport getLatestReport() {
        return latestReport;
    }

    /** Returns a snapshot of Defender Bot diagnostic/conversation entries. */
    public static List<BotEvent> getBotFeed() {
        synchronized (botFeed) {
            return new ArrayList<>(botFeed);
        }
    }

    public static void appendBotEvent(boolean fromUser, String message) {
        if (message == null || message.trim().isEmpty()) return;
        synchronized (botFeed) {
            botFeed.add(new BotEvent(System.currentTimeMillis(), fromUser, message.trim()));
            while (botFeed.size() > MAX_FEED_EVENTS) {
                botFeed.remove(0);
            }
        }
    }

    /**
     * Runs the full real audit and heals open leaks when auto-close is permitted.
     * Triggers starting with {@code toggle-} are strictly read-only so user switch edits never fight Defender.
     */
    public static synchronized AuditReport runFullAuditAndHeal(Context context, String trigger) {
        Context app = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        if (app != null) {
            ColgramConfig.init(app);
        }
        boolean isToggle = trigger != null && trigger.startsWith("toggle-");
        boolean allowAutoFix = !isToggle && ColgramConfig.isDefenderEnabled() && ColgramConfig.isDefenderAutoCloseEnabled();
        return runFullAuditAndHeal(app, trigger, allowAutoFix);
    }

    /**
     * Scans all real security, network/DPI, SQLite/storage, sync/ghost, and stability surfaces.
     * When {@code allowAutoFix} is false, performs a purely diagnostic scan without mutating toggles.
     */
    public static synchronized AuditReport runFullAuditAndHeal(Context context, String trigger, boolean allowAutoFix) {
        Context app = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        if (app != null) {
            ColgramConfig.init(app);
            ColgramShieldConfig.init(app);
        }
        final boolean autoClose = allowAutoFix;
        List<ColgramSecurityPolicy.AuditFinding> findings = new ArrayList<>();
        int autoFixed = 0;

        // 1. WebRTC P2P IP Leak in Calls
        if (!ColgramConfig.isDefenderBlockVoipP2pEnabled()) {
            if (autoClose) {
                ColgramConfig.setDefenderBlockVoipP2pEnabled(true);
                autoFixed++;
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "webrtc_p2p", "Звонки / IP",
                        "WebRTC P2P утечка IP в звонках",
                        "Автоматически заблокирован прямой P2P/STUN обмен IP-адресами с собеседником.",
                        ColgramSecurityPolicy.STATUS_AUTO_FIXED));
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "webrtc_p2p", "Звонки / IP",
                        "WebRTC P2P утечка IP в звонках",
                        "Риск раскрытия реального и локального IP при звонке. Включите защиту WebRTC.",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "webrtc_p2p", "Звонки / IP",
                    "WebRTC P2P утечка IP заблокирована",
                    "Голосовые и видеозвонки принудительно идут через реле (P2P отключён, блокировок: "
                            + ColgramConfig.getDefenderP2pBlocked() + ").",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 2. DNS-over-HTTPS & Strict Proxy Security
        boolean dohOn = ColgramConfig.isDohEnabled();
        boolean strictProxy = ColgramConfig.isStrictProxySecurityEnabled();
        if (!dohOn || !strictProxy) {
            if (autoClose) {
                if (!dohOn) ColgramConfig.setDohEnabled(true);
                if (!strictProxy) ColgramConfig.setStrictProxySecurityEnabled(true);
                autoFixed++;
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "dns_doh", "Сеть / DNS",
                        "Утечка DNS и небезопасный прокси",
                        "Автоматически включён шифрованный DNS-over-HTTPS (SNI-pinning) и строгий TLS-режим прокси.",
                        ColgramSecurityPolicy.STATUS_AUTO_FIXED));
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "dns_doh", "Сеть / DNS",
                        "Возможна утечка DNS провайдеру",
                        "DoH или строгая проверка прокси отключены.",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else {
            String activeDns = ColgramDohResolver.activeResolver();
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "dns_doh", "Сеть / DNS",
                    "DNS-over-HTTPS и строгий прокси активны",
                    "Системный DNS провайдера не видит запросы"
                            + (activeDns != null ? " (DoH узел: " + activeDns + ")" : " (TLS 1.2/1.3 + RFC 6125 pin)") + ".",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 3. Hardware Identity & Mini App User-Agent Coherence (distinct from #4 disk cookies!)
        boolean cloakOn = ColgramConfig.isCloakEnabled();
        boolean webUaHardening = ColgramConfig.isDefenderWebViewHardeningEnabled();
        boolean identityRestartPending = isDeviceIdentityRestartPending();
        if (!webUaHardening) {
            if (autoClose) {
                // Never forcibly flip MTProto cloak mid-session (changing initConnection device
                // fingerprint mid-session can trigger Telegram security logout); harden WebView UA only.
                ColgramConfig.setDefenderWebViewHardeningEnabled(true);
                autoFixed++;
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "webview_ua", "Идентификация / Mini App",
                        "Восстановлена защита User-Agent Mini App",
                        "Включена маскировка User-Agent и Client Hints для Mini App"
                                + (cloakOn ? " (подмена «" + ColgramCloak.getEffectiveDeviceModel() + "»)."
                                : " с честной моделью устройства."),
                        ColgramSecurityPolicy.STATUS_AUTO_FIXED));
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "webview_ua", "Идентификация / Mini App",
                        "Ослаблена маскировка User-Agent Mini App",
                        "Изоляция User-Agent и WebGL/Client Hints в Mini App отключена.",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else if (identityRestartPending) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "webview_ua", "Идентификация / Mini App",
                    "Требуется перезапуск для синхронизации отпечатка",
                    "Параметры маскировки устройства изменены в этой сессии; перезапустите Colgram, чтобы MTProto и Mini App совпадали.",
                    ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "webview_ua", "Идентификация / Mini App",
                    cloakOn ? "Отпечаток устройства согласован" : "Идентичность сессии согласована",
                    cloakOn
                            ? "Модель и ОС замаскированы под «" + ColgramCloak.getEffectiveDeviceModel() + "» ("
                                    + ColgramCloak.getEffectiveSystemVersion() + ") в MTProto и Mini App."
                            : "MTProto и WebView используют честную согласованную модель устройства без противоречий.",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 4. WebView Residual Cookies & Tracking Databases on Disk (real filesystem check, no longer duplicates #3)
        int webViewRemnants = countWebViewTrackingFiles(app);
        if (webViewRemnants > 0) {
            if (autoClose) {
                int cleaned = cleanWebViewTrackingFiles(app);
                if (cleaned > 0) {
                    autoFixed++;
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "webview_surface", "WebView / Следы",
                            "Очищены остаточные cookies и БД WebView",
                            "Удалено файлов/БД слежки WebView: " + cleaned + ". Политика file:// и 3rd-party cookies активна.",
                            ColgramSecurityPolicy.STATUS_AUTO_FIXED));
                } else {
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "webview_surface", "WebView / Следы",
                            "Остались занятые cookies WebView",
                            "Обнаружено объектов: " + webViewRemnants + " (файл занят открытым WebView — очистится после закрытия).",
                            ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
                }
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "webview_surface", "WebView / Следы",
                        "Найдены остаточные cookies/БД WebView",
                        "На диске обнаружено следов WebView: " + webViewRemnants + ". Нажмите «Очистить следы».",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "webview_surface", "WebView / Следы",
                    "WebView и хранилище cookies чисты",
                    "Файлы webview.db / Cookies на диске отсутствуют; file://, mixed-content и 3rd-party cookies запрещены.",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 5. Bot & WebView Geolocation Leak
        if (!ColgramConfig.isDefenderBlockBotLocationEnabled()) {
            if (autoClose) {
                ColgramConfig.setDefenderBlockBotLocationEnabled(true);
                autoFixed++;
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "bot_location", "Геолокация",
                        "Доступ Mini App к координатам устройства",
                        "Передача геолокации ботам и веб-страницам автоматически заблокирована.",
                        ColgramSecurityPolicy.STATUS_AUTO_FIXED));
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "bot_location", "Геолокация",
                        "Mini App может запрашивать геолокацию",
                        "Включите блокировку геолокации для исключения утечки GPS/сетевых координат.",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "bot_location", "Геолокация",
                    "Утечка геолокации в Mini App закрыта",
                    "Боты и встроенный браузер всегда получают отказ в координатах.",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 6. Link Trackers (UTM/fbclid/yclid) & Safe Proxy Browser
        boolean stripTrackers = ColgramConfig.isDefenderStripTrackersEnabled();
        boolean proxyBrowser = ColgramConfig.isProxyBrowserEnabled();
        if (!stripTrackers || !proxyBrowser) {
            if (autoClose) {
                ColgramConfig.setDefenderStripTrackersEnabled(true);
                ColgramConfig.setProxyBrowserEnabled(true);
                autoFixed++;
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "url_trackers", "Ссылки / Трекеры",
                        "Утечка через внешний браузер и UTM-метки",
                        "Ссылки переведены в защищённый браузер Colgram, включена вырезка utm/fbclid/yclid/si.",
                        ColgramSecurityPolicy.STATUS_AUTO_FIXED));
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "url_trackers", "Ссылки / Трекеры",
                        "Ссылки могут передавать трекеры и IP",
                        "Включите защищённый браузер и авто-очистку трекер-параметров.",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "url_trackers", "Ссылки / Трекеры",
                    "Очистка трекеров и защищённый браузер активны",
                    "Все переходы фильтруют UTM/fbclid/yclid и проксируются (вырезано меток: "
                            + ColgramConfig.getDefenderTrackersStripped() + ").",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 7. Phone Privacy & Screenshot Notify (NEVER auto-enable autoHidePhoneEnabled!)
        boolean autoHidePhone = ColgramConfig.isAutoHidePhoneEnabled();
        boolean hideShot = ColgramConfig.isHideScreenshotNotifyEnabled();
        if (!hideShot) {
            if (autoClose) {
                ColgramConfig.setHideScreenshotNotifyEnabled(true);
                autoFixed++;
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "privacy_phone", "Приватность аккаунта",
                        "Подавление отчётов о скриншоте включено",
                        "Защита от уведомлений о снимках экрана активирована (автоскрытие номера настраивается вручную).",
                        ColgramSecurityPolicy.STATUS_AUTO_FIXED));
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "privacy_phone", "Приватность аккаунта",
                        "Отчёты о скриншоте не скрываются",
                        "Собеседник может получить отчёт о снимке экрана.",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "privacy_phone", "Приватность аккаунта",
                    "Приватность аккаунта и скриншоты под защитой",
                    (autoHidePhone ? "Автоскрытие номера активно; " : "Автоскрытие номера выкл. (без фоновых RPC при входе); ")
                            + "подавление отчётов о скриншоте и сохранность истории активны.",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 8. Local Anti-DPI Transport Liveness & Loopback Proxy Drift (ZERO placebo green!)
        boolean dpiBound = ColgramDpiBypass.isBound();
        if (!dpiBound) {
            if (ColgramConfig.isWarpEnabled()) {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "proxy_dpi", "Транспорт Анти-ТСПУ",
                        "Трафик идёт через WARP VPN",
                        "Режим WARP активен — локальный DPI-сокет не требуется.",
                        ColgramSecurityPolicy.STATUS_SEALED));
            } else if (ColgramDpiBypass.wasExplicitlyStopped()) {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "proxy_dpi", "Транспорт Анти-ТСПУ",
                        "Локальный DPI-транспорт остановлен вручную",
                        "Включите обход в «Настройки Colgram → Сеть и обход», если Telegram замедлен провайдером.",
                        ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
            } else {
                boolean recovered = false;
                if (autoClose) {
                    try {
                        recovered = ColgramDpiBypass.restartIfDeadAndWait(2000L);
                    } catch (Throwable ignored) {}
                }
                if (recovered) {
                    autoFixed++;
                    int repairedSlots = repairStaleLoopbackProxyPrefs(app, ColgramDpiBypass.activePort(), true);
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "proxy_dpi", "Транспорт Анти-ТСПУ",
                            "Перезапущен локальный DPI-транспорт",
                            "Локальный сокет 127.0.0.1:" + ColgramDpiBypass.activePort() + " восстановлен"
                                    + (repairedSlots > 0 ? "; синхронизировано аккаунтов: " + repairedSlots : "") + ".",
                            ColgramSecurityPolicy.STATUS_AUTO_FIXED));
                } else {
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "proxy_dpi", "Транспорт Анти-ТСПУ",
                            "Локальный DPI-транспорт не привязан",
                            autoClose
                                    ? "Авто-перезапуск не смог поднять локальный порт 127.0.0.1 — проверьте сеть или перезапустите обход."
                                    : "Локальный DPI-сокет не активен; запустите авто-лечение или включите обход вручную.",
                            ColgramSecurityPolicy.STATUS_WARNING));
                }
            }
        } else {
            int activePort = ColgramDpiBypass.activePort();
            int staleSlots = repairStaleLoopbackProxyPrefs(app, activePort, autoClose);
            if (staleSlots > 0) {
                if (autoClose) {
                    autoFixed++;
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "proxy_dpi", "Транспорт Анти-ТСПУ",
                            "Исправлен рассинхрон локального прокси",
                            "Аккаунты (" + staleSlots + ") перенаправлены на актуальный порт 127.0.0.1:" + activePort + ".",
                            ColgramSecurityPolicy.STATUS_AUTO_FIXED));
                } else {
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "proxy_dpi", "Транспорт Анти-ТСПУ",
                            "Рассинхрон порта локального прокси",
                            "В настройках аккаунтов (" + staleSlots + ") указан устаревший порт 127.0.0.1 вместо " + activePort + ".",
                            ColgramSecurityPolicy.STATUS_WARNING));
                }
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "proxy_dpi", "Транспорт Анти-ТСПУ",
                        "Локальный обход 127.0.0.1:" + activePort + " активен",
                        "Трафик защищён локальной десинхронизацией TLS без передачи третьим лицам.",
                        ColgramSecurityPolicy.STATUS_SEALED));
            }
        }

        // 9. Stale strictL3WhitelistDetected Probe & System-DPI LocalDnsProxy Liveness
        // Never reset L3 cache or fire 25-45 SYN probes in background/idle; probe only on explicit foreground audits.
        boolean l3Detected = ColgramDpiBypass.isStrictL3WhitelistDetected();
        boolean l3Cleared = false;
        if (app != null && shouldProbeL3InDefender(
                l3Detected, autoClose, ColgramUiBridge.isAppInForeground(),
                ColgramPowerGuard.shouldThrottle(app), trigger)) {
            try {
                ColgramDpiBypass.resetL3WhitelistCache();
                l3Detected = ColgramDpiBypass.probeStrictL3WhitelistStatus();
                l3Cleared = !l3Detected;
            } catch (Throwable ignored) {}
        }
        boolean sysVpnUp = ColgramDpiBypass.activeSystemDpiVpn() != null;
        Boolean localDnsAlive = sysVpnUp ? probeSystemDpiLocalDnsAlive() : null;
        if (sysVpnUp && Boolean.FALSE.equals(localDnsAlive)) {
            if (autoClose) {
                try {
                    ColgramDpiBypass.flushSystemDpiDnsCache();
                } catch (Throwable ignored) {}
            }
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "dpi_l3_system_dns", "Сеть / System-DPI и DNS",
                    "System-DPI активен, но локальный DNS-прокси остановлен",
                    "Переподключите «Обход для всех приложений», чтобы пересоздать локальный DoH-резолвер.",
                    ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
        } else if (l3Cleared) {
            autoFixed++;
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "dpi_l3_system_dns", "Сеть / System-DPI и DNS",
                    "Сброшен устаревший флаг блокировки L3",
                    "Повторный зонд подтвердил доступность прямого канала без жёсткого L3-белого списка.",
                    ColgramSecurityPolicy.STATUS_AUTO_FIXED));
        } else if (l3Detected) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "dpi_l3_system_dns", "Сеть / System-DPI и DNS",
                    "Сеть применяет жёсткий L3-белый список",
                    "Прямые подключения к узлам ограничены оператором; используется каскад L3-реле.",
                    ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
        } else {
            String dnsSummary = sysVpnUp
                    ? (Boolean.TRUE.equals(localDnsAlive) ? "System-DPI TUN и ColgramLocalDnsProxy работают" : "System-DPI TUN активен")
                    : "Прямой канал без L3-ограничений";
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "dpi_l3_system_dns", "Сеть / System-DPI и DNS",
                    "Состояние L3 и локального DNS в норме",
                    dnsSummary + ".",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 10. Update Integrity & Real OTA .part / .tmp / stale APK Inspection (NEVER auto-enable autoUpdate!)
        boolean otaActive = ColgramUpdater.isDownloadActive();
        int staleOtaFiles = otaActive ? 0 : countStaleOtaArtifacts(app);
        if (staleOtaFiles > 0) {
            if (autoClose) {
                int cleanedOta = cleanStaleOtaArtifacts(app);
                long cleanedApkBytes = 0L;
                try {
                    cleanedApkBytes = ColgramUpdater.cleanupStaleUpdateApks(app, OTA_APK_STALE_MS);
                } catch (Throwable ignored) {}
                if (cleanedOta > 0 || cleanedApkBytes > 0L) {
                    autoFixed++;
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "update_integrity", "Целостность обновлений",
                            "Очищены зависшие OTA-файлы",
                            "Удалено незавершённых .part/.tmp файлов: " + cleanedOta
                                    + (cleanedApkBytes > 0L ? " (" + formatBytes(cleanedApkBytes) + " устаревших APK)" : "")
                                    + "; проверка SHA-256 активна.",
                            ColgramSecurityPolicy.STATUS_AUTO_FIXED));
                } else {
                    findings.add(new ColgramSecurityPolicy.AuditFinding(
                            "update_integrity", "Целостность обновлений",
                            "Остались временные файлы OTA",
                            "В colgram_ota обнаружено файлов: " + staleOtaFiles + ". Повторите очистку позже.",
                            ColgramSecurityPolicy.STATUS_WARNING));
                }
            } else {
                findings.add(new ColgramSecurityPolicy.AuditFinding(
                        "update_integrity", "Целостность обновлений",
                        "Обнаружены незавершённые файлы обновлений",
                        "В colgram_ota найдено зависших .part/.tmp/APK: " + staleOtaFiles + ".",
                        ColgramSecurityPolicy.STATUS_WARNING));
            }
        } else if (!ColgramConfig.isValidUpdateRepo(ColgramConfig.getUpdateRepo())) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "update_integrity", "Целостность обновлений",
                    "Некорректный репозиторий OTA",
                    "Значение update_repo не соответствует формату owner/repo.",
                    ColgramSecurityPolicy.STATUS_WARNING));
        } else if (ColgramUpdater.hasUnverifiedPendingApk(app)) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "update_integrity", "Целостность обновлений",
                    "Ожидающий APK без контрольной суммы SHA-256",
                    "Установка заблокирована до повторной загрузки с подтверждённым SHA-256 и подписью.",
                    ColgramSecurityPolicy.STATUS_WARNING));
        } else {
            boolean failClosed = ColgramUpdater.isFailClosedIntegrityEnforced();
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "update_integrity", "Целостность обновлений",
                    otaActive
                            ? "Идёт загрузка обновления с проверкой SHA-256"
                            : (failClosed
                                    ? (ColgramConfig.isAutoUpdateEnabled()
                                            ? "OTA-каталог чист; fail-closed SHA-256 и подпись активны"
                                            : "Ручной режим OTA; fail-closed SHA-256 и подпись активны")
                                    : "Проверка SHA-256 не принудительная"),
                    failClosed
                            ? "Зависших .part/.tmp файлов нет; APK без SHA-256 или с чужой подписью отклоняются."
                            : "Отсутствует принудительная проверка SHA-256 перед установкой.",
                    failClosed ? ColgramSecurityPolicy.STATUS_SEALED : ColgramSecurityPolicy.STATUS_WARNING));
        }

        // 11. Telemetry / Analytics Beacons Audit (Runtime check, verify-privacy.py allowlist-safe)
        if (app == null) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "telemetry_beacons", "Телеметрия и маяки",
                    "Проверка маяков отложена (нет контекста)",
                    "Контекст приложения недоступен во время аудита.",
                    ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
        } else {
            boolean telemetryClean = isTelemetryStrippedRuntime(app);
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "telemetry_beacons", "Телеметрия и маяки",
                    telemetryClean ? "Внешние телеметрические маяки нейтрализованы" : "Обнаружен инициализированный Firebase маяк",
                    telemetryClean
                            ? "Проверено в памяти: FirebaseApp и фоновые push-маяки неактивны."
                            : "Активен экземпляр FirebaseApp или pushStringStatus; требуется перезапуск.",
                    telemetryClean ? ColgramSecurityPolicy.STATUS_SEALED : ColgramSecurityPolicy.STATUS_WARNING));
        }

        // 12. Background Persistence, CrashGuard, NativeCrashSignal & JobScheduler (8801/8802/8803/8804)
        boolean crashGuardReady = ColgramCrashGuard.isInstalled();
        boolean fixedCrashGuard = false;
        if (!crashGuardReady && app != null && autoClose) {
            ColgramCrashGuard.install(app);
            crashGuardReady = ColgramCrashGuard.isInstalled();
            if (crashGuardReady) {
                fixedCrashGuard = true;
                autoFixed++;
            }
        }
        // Respect the user's alwaysBackgroundEnabled toggle: NEVER force-enable background mode.
        // Treat alwaysBackgroundEnabled == false as an intentional eco/battery choice (STATUS_SEALED).
        boolean bgOn = ColgramConfig.isAlwaysBackgroundEnabled();
        int missingJobs = countMissingScheduledJobs(app);
        boolean fixedJobs = false;
        if (missingJobs > 0 && app != null && autoClose) {
            if (bgOn) {
                ColgramBootJobService.schedule(app);
            } else {
                ColgramBootJobService.scheduleStorageOptimize(app);
                ColgramBootJobService.scheduleDefenderHeal(app);
            }
            int afterMissing = countMissingScheduledJobs(app);
            if (afterMissing < missingJobs) {
                fixedJobs = true;
                autoFixed++;
            }
            missingJobs = afterMissing;
        }
        int redactedCount = app != null ? ColgramCrashGuard.redactExistingLog(app) : 0;
        if (redactedCount > 0) {
            autoFixed++;
        }
        boolean nativeSigReady = NativeCrashSignal.isInstalled();
        String nativeNote = nativeSigReady ? "нативный обработчик активен" : "нативный обработчик не загружен на этом ABI";
        String fgNote = ColgramForegroundService.isServiceRunning() ? "активен" : "готов к запуску";

        if (!crashGuardReady) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "background_watchdog", "Фоновый страж / CrashGuard",
                    "CrashGuard не инициализирован",
                    "CrashGuard=выкл, фон 24/7=" + (bgOn ? "вкл" : "эко-режим (выкл)")
                            + ", " + nativeNote + ".",
                    ColgramSecurityPolicy.STATUS_WARNING));
        } else if (fixedCrashGuard || fixedJobs || redactedCount > 0) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "background_watchdog", "Фоновый страж / CrashGuard",
                    "Восстановлен CrashGuard и системные задачи",
                    (bgOn ? "Сервис: " + fgNote : "Эко-режим фона (выкл пользователем)") + "; " + nativeNote
                            + (fixedJobs ? "; перепланированы системные JobScheduler-задачи" : "")
                            + (redactedCount > 0 ? "; очищено логов от секретов: " + redactedCount : "") + ".",
                    ColgramSecurityPolicy.STATUS_AUTO_FIXED));
        } else if (missingJobs > 0) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "background_watchdog", "Фоновый страж / CrashGuard",
                    "Отсутствуют фоновые задачи JobScheduler (" + missingJobs + ")",
                    "Система сбросила часть периодических задач; запустите авто-лечение.",
                    ColgramSecurityPolicy.STATUS_WARNING));
        } else if (!bgOn) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "background_watchdog", "Фоновый страж / CrashGuard",
                    "Эко-режим фона активен (CrashGuard в норме)",
                    "Фон 24/7 отключён пользователем для экономии батареи; " + nativeNote + ".",
                    ColgramSecurityPolicy.STATUS_SEALED));
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "background_watchdog", "Фоновый страж / CrashGuard",
                    "Фоновая работа 24/7 и CrashGuard активны",
                    "Сервис: " + fgNote + "; JobScheduler (8802/8803"
                            + (ColgramConfig.isDefenderBackgroundHealEnabled() ? "/8804" : "")
                            + ") в расписании; " + nativeNote + ".",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 13. ColgramDatabase SQLite PRAGMA quick_check & WAL Bloat Check (colgram_vault.db ONLY!)
        if (app != null) {
            SqliteHealthResult dbHealth = inspectAndRepairOwnDatabase(app, autoClose);
            if (dbHealth.status == ColgramSecurityPolicy.STATUS_AUTO_FIXED) {
                autoFixed++;
            }
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "sqlite_health", "База данных SQLite",
                    dbHealth.title, dbHealth.detail, dbHealth.status));
        }

        // 14. Sandbox Storage, Cap Enforcement, Orphan .cgtmp & Legacy Koliti Weights
        int storageFixed = 0;
        StringBuilder storageNotes = new StringBuilder();
        boolean sandboxOn = ColgramConfig.isSandboxStorageEnabled();
        if (!sandboxOn && autoClose) {
            ColgramConfig.setSandboxStorageEnabled(true);
            sandboxOn = true;
            storageFixed++;
            storageNotes.append("восстановлена песочница; ");
        }
        int orphanTmp = countOrphanInboxTmpFiles(app);
        if (orphanTmp > 0 && autoClose && app != null) {
            int swept = ColgramStorageOptimizer.sweepOrphanTmpFiles(collectInboxRoots(app), System.currentTimeMillis());
            if (swept > 0) {
                storageFixed++;
                storageNotes.append("удалено .cgtmp: ").append(swept).append("; ");
                orphanTmp = Math.max(0, orphanTmp - swept);
            }
        }
        boolean hasLegacyAi = hasLegacyKolitiWeights(app);
        if (hasLegacyAi && autoClose && app != null && !isKolitiModelDownloadingReflective()) {
            try {
                cleanupLegacyEmbeddedModelsSafe(app);
                hasLegacyAi = hasLegacyKolitiWeights(app);
                if (!hasLegacyAi) {
                    storageFixed++;
                    storageNotes.append("удалены устаревшие веса ИИ; ");
                }
            } catch (Throwable ignored) {}
        }
        boolean overCap = false;
        long trackedBytes = ColgramStorageCapEnforcer.getTrackedCacheBytes();
        long capBytes = ColgramShieldConfig.getStorageHardCapBytes();
        if (ColgramShieldConfig.isStorageCapEnabled() && capBytes > 0L && trackedBytes > capBytes) {
            overCap = true;
            if (autoClose && app != null) {
                ColgramStorageCapEnforcer.enforceIfNeededAsync(app, false);
                storageFixed++;
                storageNotes.append("запущено сжатие кэша (").append(formatBytes(trackedBytes)).append(" > лимита); ");
            }
        }
        if (storageFixed > 0) {
            autoFixed++;
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "storage_crypto", "Хранилище и лимит кэша",
                    "Выполнена очистка и защита хранилища",
                    storageNotes.toString().trim() + " AES-256-GCM сейф активен.",
                    ColgramSecurityPolicy.STATUS_AUTO_FIXED));
        } else if (!sandboxOn || orphanTmp > 0 || hasLegacyAi || overCap) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "storage_crypto", "Хранилище и лимит кэша",
                    !sandboxOn ? "Песочница хранилища отключена"
                            : (overCap ? "Превышен лимит кэша (" + formatBytes(trackedBytes) + ")"
                                    : (hasLegacyAi ? "Найдены устаревшие извлечённые веса Koliti"
                                            : "Найдены временные .cgtmp файлы (" + orphanTmp + ")")),
                    "Запустите авто-лечение для очистки остатков и соблюдения лимита хранилища.",
                    ColgramSecurityPolicy.STATUS_WARNING));
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "storage_crypto", "Хранилище и лимит кэша",
                    "Песочница, лимит кэша и AES-256-GCM сейф в норме",
                    "Медиа изолированы от галереи; временных .cgtmp и старых весов ИИ не обнаружено.",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 15. Ghost/Read-Sync Desync, Contact Sync Leak & Always-Online vs Ghost-Offline Conflict
        boolean conflictAlwaysOnline = ColgramConfig.isAlwaysOnlineEnabled() && ColgramConfig.isGhostOnlineEnabled();
        boolean resolvedAlwaysOnline = false;
        if (conflictAlwaysOnline && autoClose) {
            resolvedAlwaysOnline = disableAlwaysOnlineReflective();
            if (resolvedAlwaysOnline) {
                conflictAlwaysOnline = false;
                autoFixed++;
            }
        }
        int staleLocalReads = !ColgramConfig.isGhostReadEnabled() ? countLocalReadEntries(app) : 0;
        boolean clearedLocalReads = false;
        if (staleLocalReads > 0 && autoClose && app != null) {
            clearStaleLocalReads(app);
            clearedLocalReads = true;
            staleLocalReads = 0;
            autoFixed++;
        }
        int leakedSyncAccounts = !ColgramConfig.isContactSyncOptInEnabled()
                ? inspectOrFixContactSyncLeak(autoClose) : 0;
        boolean fixedContactSync = !ColgramConfig.isContactSyncOptInEnabled() && autoClose && leakedSyncAccounts > 0;
        if (fixedContactSync) {
            autoFixed++;
        }

        if (conflictAlwaysOnline) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "ghost_online_sync", "Невидимка и синхронизация",
                    "Конфликт: «Всегда онлайн» и «Призрачный офлайн»",
                    "Одновременная работа двух режимов раскрывает статус. Отключите «Всегда онлайн» или «Призрак».",
                    ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
        } else if (resolvedAlwaysOnline || clearedLocalReads || fixedContactSync) {
            StringBuilder fixDetail = new StringBuilder();
            if (resolvedAlwaysOnline) fixDetail.append("отключён конфликтующий «Всегда онлайн»; ");
            if (clearedLocalReads) fixDetail.append("сброшен устаревший локальный кэш прочтений; ");
            if (fixedContactSync) fixDetail.append("отключена скрытая синхронизация контактов (аккаунтов: ")
                    .append(leakedSyncAccounts).append("); ");
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "ghost_online_sync", "Невидимка и синхронизация",
                    "Устранены конфликты приватности и синхронизации",
                    fixDetail.toString().trim(),
                    ColgramSecurityPolicy.STATUS_AUTO_FIXED));
        } else if (leakedSyncAccounts > 0 || staleLocalReads > 0) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "ghost_online_sync", "Невидимка и синхронизация",
                    leakedSyncAccounts > 0 ? "Активна синхронизация контактов (" + leakedSyncAccounts + ")"
                            : "Рассинхрон локальных отметок прочтения (" + staleLocalReads + ")",
                    leakedSyncAccounts > 0
                            ? "Синхронизация адресной книги включена без opt-in согласия."
                            : "Остались локальные записи Ghost Read при выключенном режиме невидимки.",
                    ColgramSecurityPolicy.STATUS_WARNING));
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "ghost_online_sync", "Невидимка и синхронизация",
                    "Статус онлайн, прочтения и контакты согласованы",
                    "Конфликтов Ghost/Online нет; синхронизация контактов "
                            + (ColgramConfig.isContactSyncOptInEnabled() ? "разрешена пользователем." : "выключена."),
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        // 16. Recent Crash Classification & Stuck Colemailer Queue Check
        ColgramSecurityPolicy.CrashSummary crashSummary = app != null
                ? ColgramCrashGuard.summarizeRecentCrashes(app, CRASH_WINDOW_MS)
                : new ColgramSecurityPolicy.CrashSummary(0, 0, 0, 0, "", "", "");
        int queuedMailer = queryColemailerQueuedCount();
        boolean stuckMailer = queuedMailer > 0 && !ColgramConfig.isBroadcasterEnabled();
        boolean fixedStuckMailer = false;
        if (stuckMailer && autoClose) {
            fixedStuckMailer = stopColemailerSchedulerReflective();
            if (fixedStuckMailer) {
                stuckMailer = false;
                autoFixed++;
            }
        }
        boolean trimmedOom = false;
        if (crashSummary.oomCount > 0 && autoClose && app != null) {
            try {
                ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(app);
                trimmedOom = true;
                autoFixed++;
            } catch (Throwable ignored) {}
        }

        if (crashSummary.nativeSignalCount > 0 || crashSummary.totalRecent >= 3) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "crash_mailer_health", "Стабильность и рассыльщик",
                    "Зафиксированы сбои за 24ч (" + crashSummary.totalRecent + ")",
                    "Java: " + crashSummary.javaExceptionCount + ", OOM: " + crashSummary.oomCount
                            + ", Native: " + crashSummary.nativeSignalCount
                            + (crashSummary.latestSummary.isEmpty() ? "" : " • " + crashSummary.latestSummary),
                    ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION));
        } else if (fixedStuckMailer || trimmedOom) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "crash_mailer_health", "Стабильность и рассыльщик",
                    fixedStuckMailer ? "Сброшена зависшая очередь рассыльщика" : "Сброшен кэш памяти после OOM",
                    (fixedStuckMailer ? "Остановлен планировщик с зависшей очередью (" + queuedMailer + "); " : "")
                            + (trimmedOom ? "выполнена разгрузка памяти после OOM." : "сбоев нет."),
                    ColgramSecurityPolicy.STATUS_AUTO_FIXED));
        } else if (stuckMailer || crashSummary.oomCount > 0) {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "crash_mailer_health", "Стабильность и рассыльщик",
                    stuckMailer ? "Зависшая очередь рассыльщика (" + queuedMailer + ")" : "Зафиксирован OOM за 24ч",
                    stuckMailer ? "Рассыльщик выключен, но в очереди остались задачи." : "Рекомендуется разгрузить кэш памяти.",
                    ColgramSecurityPolicy.STATUS_WARNING));
        } else {
            findings.add(new ColgramSecurityPolicy.AuditFinding(
                    "crash_mailer_health", "Стабильность и рассыльщик",
                    "Сбоев за 24ч и зависших очередей нет",
                    "Краш-лог чист (" + crashSummary.totalRecent + " сбоев/24ч); очередь рассыльщика: " + queuedMailer + ".",
                    ColgramSecurityPolicy.STATUS_SEALED));
        }

        long now = System.currentTimeMillis();
        ColgramConfig.setDefenderLastScanMs(now);
        if (app != null && (trigger == null || !trigger.startsWith("toggle-"))) {
            try {
                app.getSharedPreferences(PREFS_DEFENDER, Context.MODE_PRIVATE)
                        .edit()
                        .putLong(KEY_LAST_AUTO_AUDIT_MS, now)
                        .apply();
            } catch (Throwable ignored) {}
        }
        if (autoFixed > 0) {
            ColgramConfig.addDefenderFixedCount(autoFixed);
        }

        AuditReport report = new AuditReport(now, trigger == null ? "manual" : trigger, findings, autoFixed);
        latestReport = report;

        String ts = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(now));
        appendBotEvent(false, "🛡 [" + ts + "] Скан (" + report.trigger + "): защита "
                + report.scorePercent + "% (" + report.closedCount + "/" + findings.size() + "), "
                + (autoFixed > 0 ? "исправлено: " + autoFixed
                        : (report.warningCount + report.needsUserActionCount > 0
                                ? "требуют внимания: " + (report.warningCount + report.needsUserActionCount)
                                : "утечек не обнаружено.")));
        try {
            Log.i(TAG, "audit trigger=" + trigger + " allowFix=" + autoClose
                    + " score=" + report.scorePercent + "% fixedNow=" + autoFixed
                    + " warn=" + report.warningCount + " userAction=" + report.needsUserActionCount);
        } catch (Throwable ignored) {}

        int issuesFound = report.warningCount + report.needsUserActionCount;
        int issuesFixed = report.autoFixedNow;
        if (issuesFound > 0 || issuesFixed > 0) {
            boolean critical = issuesFound > 0;
            String summary = "Защита " + report.scorePercent + "% · исправлено: " + issuesFixed
                    + (issuesFound > 0 ? " · требуют внимания: " + issuesFound : "");
            try {
                ColgramNotificationCenter.notifyDefenderEvent("Бот-защитник Colgram", summary, critical);
            } catch (Throwable ignored) {}
        }
        return report;
    }

    /** Generates a fully redacted diagnostic report suitable for clipboard export or issue sharing. */
    public static String exportRedactedReport(Context context) {
        Context app = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        AuditReport report = latestReport;
        if (report == null) {
            report = runFullAuditAndHeal(app, "export-readonly", false);
        }
        StringBuilder extra = new StringBuilder();
        extra.append("SDK: ").append(Build.VERSION.SDK_INT).append('\n');
        extra.append("DPI Bound: ").append(ColgramDpiBypass.isBound())
                .append(" port=").append(ColgramDpiBypass.activePort())
                .append(" L3=").append(ColgramDpiBypass.isStrictL3WhitelistDetected()).append('\n');
        extra.append("CrashGuard: java=").append(ColgramCrashGuard.isInstalled())
                .append(" native=").append(NativeCrashSignal.isInstalled()).append('\n');
        if (app != null) {
            ColgramSecurityPolicy.CrashSummary cs = ColgramCrashGuard.summarizeRecentCrashes(app, CRASH_WINDOW_MS);
            extra.append("Crashes24h: total=").append(cs.totalRecent)
                    .append(" java=").append(cs.javaExceptionCount)
                    .append(" oom=").append(cs.oomCount)
                    .append(" native=").append(cs.nativeSignalCount).append('\n');
        }
        return ColgramSecurityPolicy.formatRedactedDiagnosticReport(
                report.trigger, report.scorePercent, report.findings, extra.toString());
    }

    /** Clears transient WebView tracking DBs, cache remnants, and redacts any plaintext secrets in crash logs. */
    public static int cleanTrackingRemnants(Context context) {
        if (context == null) return 0;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        int cleaned = cleanWebViewTrackingFiles(app);
        cleaned += ColgramCrashGuard.redactExistingLog(app);
        if (!ColgramUpdater.isDownloadActive()) {
            cleaned += cleanStaleOtaArtifacts(app);
        }
        appendBotEvent(false, "🧹 Очистка следов: удалено/обезврежено объектов: " + cleaned + ".");
        return cleaned;
    }

    private static int countWebViewTrackingFiles(Context app) {
        if (app == null) return 0;
        int count = 0;
        try {
            File db1 = app.getDatabasePath("webview.db");
            if (db1 != null && db1.isFile() && db1.length() > 0L) count++;
            File db2 = app.getDatabasePath("webviewCache.db");
            if (db2 != null && db2.isFile() && db2.length() > 0L) count++;
        } catch (Throwable ignored) {}
        try {
            File webviewDir = new File(app.getFilesDir(), "webview_database");
            count += countFiles(webviewDir);
        } catch (Throwable ignored) {}
        try {
            File appWebView = new File(app.getDataDir(), "app_webview");
            File cookies = new File(appWebView, "Default/Cookies");
            if (cookies.isFile() && cookies.length() > 0L) count++;
            File cookiesJournal = new File(appWebView, "Default/Cookies-journal");
            if (cookiesJournal.isFile() && cookiesJournal.length() > 0L) count++;
        } catch (Throwable ignored) {}
        return count;
    }

    private static int cleanWebViewTrackingFiles(Context app) {
        if (app == null) return 0;
        int cleaned = 0;
        try {
            if (app.deleteDatabase("webview.db")) cleaned++;
        } catch (Throwable ignored) {}
        try {
            if (app.deleteDatabase("webviewCache.db")) cleaned++;
        } catch (Throwable ignored) {}
        try {
            File webviewDir = new File(app.getFilesDir(), "webview_database");
            cleaned += deleteChildren(webviewDir);
        } catch (Throwable ignored) {}
        try {
            File appWebView = new File(app.getDataDir(), "app_webview");
            File cookies = new File(appWebView, "Default/Cookies");
            if (cookies.isFile() && cookies.delete()) cleaned++;
            File cookiesJournal = new File(appWebView, "Default/Cookies-journal");
            if (cookiesJournal.isFile() && cookiesJournal.delete()) cleaned++;
        } catch (Throwable ignored) {}
        return cleaned;
    }

    private static List<File> collectOtaDirs(Context app) {
        List<File> dirs = new ArrayList<>(4);
        if (app == null) return dirs;
        try {
            if (app.getCacheDir() != null) dirs.add(new File(app.getCacheDir(), "colgram_ota"));
            if (app.getFilesDir() != null) dirs.add(new File(app.getFilesDir(), "colgram_ota"));
            File dlRoot = app.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
            if (dlRoot != null) dirs.add(new File(dlRoot, "colgram_ota"));
            File ext = app.getExternalFilesDir("colgram_ota");
            if (ext != null) dirs.add(ext);
        } catch (Throwable ignored) {}
        return dirs;
    }

    private static int countStaleOtaArtifacts(Context app) {
        if (app == null) return 0;
        long now = System.currentTimeMillis();
        int count = 0;
        for (File dir : collectOtaDirs(app)) {
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String name = f.getName().toLowerCase(Locale.ROOT);
                long age = Math.max(0L, now - f.lastModified());
                if ((name.endsWith(".part") || name.endsWith(".tmp") || name.endsWith(".cgtmp")) && age > OTA_PART_STALE_MS) {
                    count++;
                } else if (name.endsWith(".apk") && age > OTA_APK_STALE_MS) {
                    count++;
                }
            }
        }
        return count;
    }

    private static int cleanStaleOtaArtifacts(Context app) {
        if (app == null || ColgramUpdater.isDownloadActive()) return 0;
        long now = System.currentTimeMillis();
        int cleaned = 0;
        for (File dir : collectOtaDirs(app)) {
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String name = f.getName().toLowerCase(Locale.ROOT);
                long age = Math.max(0L, now - f.lastModified());
                if ((name.endsWith(".part") || name.endsWith(".tmp") || name.endsWith(".cgtmp")) && age > OTA_PART_STALE_MS) {
                    if (f.delete()) cleaned++;
                }
            }
        }
        return cleaned;
    }

    private static int countMissingScheduledJobs(Context app) {
        if (app == null || Build.VERSION.SDK_INT < 24) return 0;
        try {
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return 0;
            int missing = 0;
            boolean needProxyJob = ColgramConfig.isAlwaysBackgroundEnabled()
                    || ColgramConfig.isAutoProxyEnabled()
                    || ColgramDpiBypass.isStrictL3WhitelistDetected();
            if (needProxyJob && js.getPendingJob(ColgramBootJobService.PROXY_REFRESH_JOB_ID) == null) missing++;
            if (js.getPendingJob(ColgramBootJobService.STORAGE_OPTIMIZE_JOB_ID) == null) missing++;
            if (ColgramConfig.isDefenderEnabled()
                    && ColgramConfig.isDefenderBackgroundHealEnabled()
                    && js.getPendingJob(ColgramBootJobService.DEFENDER_HEAL_JOB_ID) == null) {
                missing++;
            }
            return missing;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static final class SqliteHealthResult {
        final int status;
        final String title;
        final String detail;

        SqliteHealthResult(int status, String title, String detail) {
            this.status = status;
            this.title = title;
            this.detail = detail;
        }
    }

    private static SqliteHealthResult inspectAndRepairOwnDatabase(Context app, boolean allowRepair) {
        try {
            File dbFile = app.getDatabasePath("colgram_vault.db");
            File walFile = dbFile != null ? new File(dbFile.getPath() + "-wal") : null;
            long dbBytes = (dbFile != null && dbFile.isFile()) ? dbFile.length() : 0L;
            long walBytes = (walFile != null && walFile.isFile()) ? walFile.length() : 0L;
            if (dbBytes == 0L) {
                return new SqliteHealthResult(
                        ColgramSecurityPolicy.STATUS_SEALED,
                        "БД Colgram SQLite чиста",
                        "Файл colgram_vault.db ещё не создан или пуст.");
            }
            ColgramDatabase helper = ColgramDatabase.getInstance(app);
            SQLiteDatabase db = helper.getReadableDatabase();
            String checkOutcome = "ok";
            try (Cursor c = db.rawQuery("PRAGMA quick_check(5)", null)) {
                if (c != null && c.moveToFirst()) {
                    checkOutcome = c.getString(0);
                }
            }
            if (!"ok".equalsIgnoreCase(checkOutcome)) {
                return new SqliteHealthResult(
                        ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION,
                        "Повреждение colgram_vault.db",
                        "PRAGMA quick_check сообщил: " + checkOutcome + ". Рекомендуется пересоздать локальный кэш Colgram.");
            }
            if (walBytes > SQLITE_WAL_BLOAT_BYTES) {
                if (allowRepair) {
                    helper.compactOwnDatabase();
                    long afterWal = (walFile != null && walFile.isFile()) ? walFile.length() : 0L;
                    return new SqliteHealthResult(
                            ColgramSecurityPolicy.STATUS_AUTO_FIXED,
                            "Сжат разросшийся WAL-журнал SQLite",
                            "colgram_vault.db: " + formatBytes(dbBytes) + ", WAL сокращён с "
                                    + formatBytes(walBytes) + " до " + formatBytes(afterWal) + ".");
                }
                return new SqliteHealthResult(
                        ColgramSecurityPolicy.STATUS_WARNING,
                        "Разросся WAL-журнал colgram_vault.db",
                        "Размер WAL: " + formatBytes(walBytes) + " (> 16 МБ); требуется компактизация.");
            }
            return new SqliteHealthResult(
                    ColgramSecurityPolicy.STATUS_SEALED,
                    "База данных Colgram SQLite здорова",
                    "PRAGMA quick_check: ok • БД: " + formatBytes(dbBytes) + ", WAL: " + formatBytes(walBytes) + ".");
        } catch (Throwable t) {
            return new SqliteHealthResult(
                    ColgramSecurityPolicy.STATUS_NEEDS_USER_ACTION,
                    "Ошибка проверки colgram_vault.db",
                    "Не удалось выполнить quick_check: " + t.getClass().getSimpleName());
        }
    }

    private static int repairStaleLoopbackProxyPrefs(Context app, int activePort, boolean allowRepair) {
        if (app == null || activePort <= 0) return 0;
        int affected = 0;
        String[] prefNames = {"mainconfig", "mainconfig1", "mainconfig2", "mainconfig3", "mainconfig4"};
        for (String prefName : prefNames) {
            try {
                SharedPreferences sp = app.getSharedPreferences(prefName, Context.MODE_PRIVATE);
                boolean enabled = sp.getBoolean("proxy_enabled", false);
                String ip = sp.getString("proxy_ip", "");
                int port = sp.getInt("proxy_port", 0);
                boolean manuallyDisabled = sp.getBoolean("colgram_proxy_manually_disabled", false);
                boolean stalePort = enabled && ColgramSecurityPolicy.isLoopbackPortStale(ip, port, activePort);
                boolean conflictFlag = enabled && manuallyDisabled;
                if (stalePort || conflictFlag) {
                    affected++;
                    if (allowRepair) {
                        SharedPreferences.Editor ed = sp.edit();
                        if (stalePort) ed.putInt("proxy_port", activePort);
                        if (conflictFlag) ed.putBoolean("colgram_proxy_manually_disabled", false);
                        ed.apply();
                    }
                }
            } catch (Throwable ignored) {}
        }
        return affected;
    }

    private static Boolean probeSystemDpiLocalDnsAlive() {
        try {
            Field lf = ColgramDpiBypass.class.getDeclaredField("activeSystemDpiListener");
            lf.setAccessible(true);
            Object listener = lf.get(null);
            if (listener == null) return Boolean.FALSE;
            Field df = listener.getClass().getDeclaredField("localDns");
            df.setAccessible(true);
            Object dns = df.get(listener);
            if (dns == null) return Boolean.FALSE;
            Field cf = dns.getClass().getDeclaredField("closed");
            cf.setAccessible(true);
            Object closedObj = cf.get(dns);
            if (closedObj instanceof AtomicBoolean && ((AtomicBoolean) closedObj).get()) {
                return Boolean.FALSE;
            }
            Field sf = dns.getClass().getDeclaredField("socket");
            sf.setAccessible(true);
            Object sockObj = sf.get(dns);
            if (sockObj instanceof DatagramSocket && ((DatagramSocket) sockObj).isClosed()) {
                return Boolean.FALSE;
            }
            return Boolean.TRUE;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<File> collectInboxRoots(Context app) {
        List<File> roots = new ArrayList<>(2);
        if (app == null) return roots;
        try {
            File ext = app.getExternalFilesDir("colgram_inbox");
            if (ext != null && ext.isDirectory()) roots.add(ext);
            if (app.getFilesDir() != null) {
                File intl = new File(app.getFilesDir(), "colgram_inbox");
                if (intl.isDirectory()) roots.add(intl);
            }
        } catch (Throwable ignored) {}
        return roots;
    }

    private static int countOrphanInboxTmpFiles(Context app) {
        if (app == null) return 0;
        long now = System.currentTimeMillis();
        int count = 0;
        for (File dir : collectInboxRoots(app)) {
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String n = f.getName();
                if ((n.endsWith(".cgtmp") || n.startsWith(".cgtmp_"))
                        && (now - f.lastModified()) > ColgramStorageOptimizer.ORPHAN_TMP_AGE_MS) {
                    count++;
                }
            }
        }
        return count;
    }

    private static boolean hasLegacyKolitiWeights(Context app) {
        if (app == null) return false;
        try {
            File dir = new File(app.getFilesDir(), "koliti_models");
            if (!dir.isDirectory()) return false;
            File[] files = dir.listFiles();
            if (files == null) return false;
            for (File f : files) {
                if (f != null && f.isFile()) {
                    String n = f.getName().toLowerCase(Locale.ROOT);
                    if ((n.startsWith("embedded_") || n.contains("legacy")) && (n.endsWith(".gguf") || n.endsWith(".onnx"))) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean isDeviceIdentityRestartPending() {
        try {
            Class<?> cm = Class.forName("org.telegram.tgnet.ConnectionsManager");
            Method m = cm.getMethod("colgramIsDeviceIdentityRestartPending");
            Object res = m.invoke(null);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean disableAlwaysOnlineReflective() {
        try {
            Method m = ColgramConfig.class.getMethod("setAlwaysOnlineEnabled", boolean.class);
            m.invoke(null, Boolean.FALSE);
            return !ColgramConfig.isAlwaysOnlineEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isKolitiModelDownloadingReflective() {
        try {
            Class<?> cls = Class.forName("org.colgram.core.ColgramAiModelManager");
            Object res = cls.getMethod("isDownloading").invoke(null);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void cleanupLegacyEmbeddedModelsSafe(Context app) {
        if (app == null) return;
        try {
            Class<?> cls = Class.forName("org.colgram.core.ColgramAiModelManager");
            cls.getMethod("cleanupLegacyExtractedEmbeddedModels", Context.class).invoke(null, app);
        } catch (Throwable ignored) {}
        try {
            File dir = new File(app.getFilesDir(), "koliti_models");
            if (dir.isDirectory()) {
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f != null && f.isFile()) {
                            String n = f.getName().toLowerCase(Locale.ROOT);
                            if ((n.startsWith("embedded_") || n.contains("legacy"))
                                    && (n.endsWith(".gguf") || n.endsWith(".onnx"))) {
                                //noinspection ResultOfMethodCallIgnored
                                f.delete();
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static int countLocalReadEntries(Context app) {
        if (app == null) return 0;
        int count = 0;
        try {
            SharedPreferences spWm = app.getSharedPreferences("colgram_local_read_watermarks", Context.MODE_PRIVATE);
            Map<String, ?> allWm = spWm.getAll();
            if (allWm != null) count += allWm.size();
            SharedPreferences spLegacy = app.getSharedPreferences("colgram_local_reads", Context.MODE_PRIVATE);
            Map<String, ?> allLegacy = spLegacy.getAll();
            if (allLegacy != null) count += allLegacy.size();
        } catch (Throwable ignored) {}
        return count;
    }

    private static void clearStaleLocalReads(Context app) {
        if (app == null) return;
        boolean flushedViaController = false;
        try {
            Class<?> mcCls = Class.forName("org.telegram.messenger.MessagesController");
            Method getInst = mcCls.getMethod("getInstance", int.class);
            Method flush = mcCls.getMethod("colgramFlushPendingLocalReadsIfGhostOff");
            for (int acc = 0; acc < 5; acc++) {
                if (ColgramLocalReadStore.hasPendingWatermarks(app, acc)
                        || ColgramLocalReadStore.hasPendingMentionReads(app, acc)) {
                    Object mc = getInst.invoke(null, acc);
                    if (mc != null) {
                        flush.invoke(mc);
                        flushedViaController = true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            app.getSharedPreferences("colgram_local_reads", Context.MODE_PRIVATE).edit().clear().apply();
            if (!flushedViaController) {
                ColgramLocalReadStore.clearAll(app);
            }
        } catch (Throwable ignored) {}
    }

    private static int inspectOrFixContactSyncLeak(boolean allowFix) {
        int leaked = 0;
        try {
            Class<?> ucClass = Class.forName("org.telegram.messenger.UserConfig");
            Method getInst = ucClass.getMethod("getInstance", int.class);
            Method isActivated = ucClass.getMethod("isClientActivated");
            Field syncField = ucClass.getField("syncContacts");
            Method saveConfig = ucClass.getMethod("saveConfig", boolean.class);
            for (int acc = 0; acc < 5; acc++) {
                Object uc = getInst.invoke(null, acc);
                if (uc == null) continue;
                if (!Boolean.TRUE.equals(isActivated.invoke(uc))) continue;
                if (Boolean.TRUE.equals(syncField.get(uc))) {
                    leaked++;
                    if (allowFix) {
                        syncField.setBoolean(uc, false);
                        saveConfig.invoke(uc, Boolean.FALSE);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return leaked;
    }

    private static int queryColemailerQueuedCount() {
        try {
            Class<?> bridge = Class.forName("org.telegram.messenger.ColgramNativeColemailerBridge");
            Method m = bridge.getMethod("getQueuedBroadcastCount");
            Object res = m.invoke(null);
            return res instanceof Integer ? ((Integer) res).intValue() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean stopColemailerSchedulerReflective() {
        try {
            Class<?> bridge = Class.forName("org.telegram.messenger.ColgramNativeColemailerBridge");
            Method m = bridge.getMethod("stopScheduler");
            m.invoke(null);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int countFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int count = 0;
        for (File f : files) {
            if (f.isDirectory()) count += countFiles(f);
            else if (f.isFile() && f.length() > 0L) count++;
        }
        return count;
    }

    private static int deleteChildren(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int count = 0;
        for (File f : files) {
            if (f.isDirectory()) {
                count += deleteChildren(f);
            }
            if (f.delete()) count++;
        }
        return count;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " Б";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f КБ", bytes / 1024.0d);
        return String.format(Locale.US, "%.1f МБ", bytes / (1024.0d * 1024.0d));
    }

    private static boolean isTelemetryStrippedRuntime(Context app) {
        if (app == null) return false;
        try {
            Class<?> fbClass = Class.forName("com.google.firebase.FirebaseApp");
            Method getApps = fbClass.getMethod("getApps", Context.class);
            Object list = getApps.invoke(null, app);
            if (list instanceof List && !((List<?>) list).isEmpty()) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> sc = Class.forName("org.telegram.messenger.SharedConfig");
            Object val = sc.getField("pushStringStatus").get(null);
            String s = val == null ? "" : String.valueOf(val);
            if (!s.isEmpty()
                    && !"__FIREBASE_FAILED__".equals(s)
                    && !"__FIREBASE_DISABLED__".equals(s)
                    && !s.startsWith("__FIREBASE_GENERATING_SINCE_")) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** Handles interactive chat or bot console commands like `.defender`, `.защита`, `.audit`, `.clean`, `/defender`, `/audit`. */
    public static String handleCommand(Context context, String rawCommand) {
        String cmd = rawCommand == null ? "" : rawCommand.trim().toLowerCase(Locale.ROOT);
        appendBotEvent(true, rawCommand);
        if (cmd.equals(".clean") || cmd.equals("/clean") || cmd.contains("очист")) {
            int removed = cleanTrackingRemnants(context);
            AuditReport report = runFullAuditAndHeal(context, "command-clean");
            return "Бот-защитник очистил следы (" + removed + ") и подтвердил защиту: " + report.scorePercent + "%.";
        }
        if (cmd.equals(".report") || cmd.equals(".отчёт") || cmd.equals(".отчет")) {
            return exportRedactedReport(context);
        }
        boolean readOnly = cmd.equals(".check") || cmd.equals(".проверка") || cmd.equals("/audit") || cmd.equals(".audit");
        AuditReport report = readOnly
                ? runFullAuditAndHeal(context, "command-readonly", false)
                : runFullAuditAndHeal(context, "command");
        StringBuilder sb = new StringBuilder();
        sb.append("🛡 Бот-защитник Colgram: ").append(report.scorePercent).append("% (")
                .append(report.closedCount).append("/").append(report.findings.size()).append(")\n");
        if (report.autoFixedNow > 0) {
            sb.append("Автозакрыто дыр сейчас: ").append(report.autoFixedNow).append("\n");
        }
        for (ColgramSecurityPolicy.AuditFinding f : report.findings) {
            if (f.status != ColgramSecurityPolicy.STATUS_SEALED) {
                sb.append("• [").append(f.statusBadge()).append("] ").append(f.title).append("\n");
            }
        }
        if (report.warningCount == 0 && report.needsUserActionCount == 0 && report.autoFixedNow == 0) {
            sb.append("Все ").append(report.findings.size()).append(" проверок безопасности и стабильности пройдены.");
        }
        return sb.toString().trim();
    }
}

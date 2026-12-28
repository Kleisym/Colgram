package org.colgram.core;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.util.Calendar;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ColgramNotificationCenter — Pure-local Android notification engine for Colgram events.
 *
 * Manages 3 base Android 8+ NotificationChannels ({@code colgram_smart_high},
 * {@code colgram_smart_default}, {@code colgram_smart_silent}) plus on-demand sound/vibration
 * profile channels under one channel group so style, sound, and vibration changes take effect
 * immediately on Android 8–16 without hitting channel immutability limits.
 *
 * Every public dispatch entrypoint is fail-safe and never throws (graceful no-op on JVM or
 * before {@link #init(Context)}).
 */
public final class ColgramNotificationCenter {

    public static final String CHANNEL_GROUP_ID = "colgram_smart_group";
    public static final String CHANNEL_HIGH = "colgram_smart_high";
    public static final String CHANNEL_DEFAULT = "colgram_smart_default";
    public static final String CHANNEL_SILENT = "colgram_smart_silent";
    public static final String GROUP_KEY = "org.colgram.SMART_EVENTS";
    public static final String EXTRA_OPEN_KOLITI = "colgram_open_koliti";
    public static final String EXTRA_KOLITI_SESSION_ID = "colgram_koliti_session_id";
    public static final String EXTRA_KOLITI_DIALOG_ID = "colgram_koliti_dialog_id";
    public static final int KOLITI_REPLY_NOTIFY_ID = 772901;

    private static final int SUMMARY_NOTIFICATION_ID = 77200;
    private static final int EVENT_NOTIFICATION_ID_BASE = 77201;
    private static final int EVENT_NOTIFICATION_ID_SPAN = 64;
    private static final int TEST_NOTIFICATION_ID = 77299;

    private static volatile Context appContext;
    private static volatile long activeDialogId = 0L;
    private static volatile int activeAccount = -1;
    private static volatile Boolean testAppLockedOverride = null;
    private static volatile Integer testSelectedAccountOverride = null;
    private static volatile boolean sharedConfigInitAttempted = false;
    private static volatile java.lang.reflect.Field cachedAppLockedField = null;
    private static volatile boolean userConfigReflectAttempted = false;
    private static volatile java.lang.reflect.Field cachedUcSelectedAccountField = null;
    private static volatile java.lang.reflect.Method cachedUcGetInstanceMethod = null;
    private static volatile java.lang.reflect.Method cachedUcGetClientUserIdMethod = null;
    private static final Object REFLECT_LOCK = new Object();

    static final String REDACTED_TITLE = "Colgram";
    static final String REDACTED_BODY = "Содержимое скрыто";

    private static final ConcurrentHashMap<Integer, Long> LAST_POST_MS_BY_CATEGORY = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Integer> POSTED_ACCOUNT_BY_NOTIF_ID = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Long> TEST_ACCOUNT_USER_IDS = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT_ID_SEQ = new AtomicInteger(0);

    private ColgramNotificationCenter() {
    }

    public static void init(Context context) {
        if (context == null) return;
        try {
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            appContext = app;
            ColgramNotificationPrefs.init(app);
            ensureBaseChannels(app);
        } catch (Throwable ignored) {
        }
    }

    public static void setActiveDialogId(long dialogId) {
        activeDialogId = dialogId;
        activeAccount = dialogId != 0L ? resolveSelectedAccount() : -1;
    }

    public static void setActiveDialog(int account, long dialogId) {
        activeDialogId = dialogId;
        activeAccount = dialogId != 0L ? normalizeAccount(account) : -1;
    }

    public static long getActiveDialogId() {
        return activeDialogId;
    }

    public static int getActiveAccount() {
        return activeAccount;
    }

    static int normalizeAccount(int account) {
        return account >= 0 && account < 16 ? account : resolveSelectedAccount();
    }

    static boolean isActiveDialogMatch(int eventAccount, long eventDialogId) {
        if (activeDialogId == 0L || eventDialogId == 0L || eventDialogId != activeDialogId) {
            return false;
        }
        int curAcc = activeAccount;
        return curAcc < 0 || curAcc == normalizeAccount(eventAccount);
    }

    /** Exact Telegram Android DialogObject.isEncryptedDialog(long) bit layout check (pure-JVM safe). */
    public static boolean isEncryptedDialog(long dialogId) {
        return (dialogId & 0x4000000000000000L) != 0 && (dialogId & 0x8000000000000000L) == 0;
    }

    /** Returns true when Telegram Passcode Lock (SharedConfig.appLocked) is currently engaged. */
    public static boolean isAppPasscodeLocked() {
        Boolean override = testAppLockedOverride;
        if (override != null) {
            return override.booleanValue();
        }
        try {
            if (!sharedConfigInitAttempted) {
                synchronized (REFLECT_LOCK) {
                    if (!sharedConfigInitAttempted) {
                        try {
                            Class<?> sc = Class.forName("org.telegram.messenger.SharedConfig");
                            cachedAppLockedField = sc.getField("appLocked");
                        } catch (Throwable ignored) {
                        } finally {
                            sharedConfigInitAttempted = true;
                        }
                    }
                }
            }
            if (cachedAppLockedField != null) {
                return cachedAppLockedField.getBoolean(null);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Pure-JVM privacy redaction helper: strips contact title and message text whenever
     * Telegram Passcode Lock is active or the dialog is an E2E Secret Chat.
     */
    static String[] redactForPrivacy(long dialogId, String title, String body, boolean appLocked) {
        if (appLocked || isEncryptedDialog(dialogId)) {
            return new String[]{REDACTED_TITLE, REDACTED_BODY};
        }
        return new String[]{title, body};
    }

    static String resolvePublicLockscreenTitle() {
        return REDACTED_TITLE;
    }

    public static boolean areAndroidNotificationsEnabled(Context context) {
        Context ctx = resolveContext(context);
        if (ctx == null) return false;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            if (Build.VERSION.SDK_INT >= 24) {
                return nm.areNotificationsEnabled();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean hasPostNotificationsPermission(Context context) {
        if (Build.VERSION.SDK_INT < 33) {
            return true;
        }
        Context ctx = resolveContext(context);
        if (ctx == null) return false;
        try {
            return ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean openSystemNotificationSettings(Context context) {
        Context ctx = resolveContext(context);
        if (ctx == null) return false;
        try {
            Intent intent;
            if (Build.VERSION.SDK_INT >= 26) {
                intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
            } else {
                intent = new Intent("android.settings.APP_NOTIFICATION_SETTINGS")
                        .putExtra("app_package", ctx.getPackageName())
                        .putExtra("app_uid", ctx.getApplicationInfo().uid);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (Throwable firstErr) {
            try {
                Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + ctx.getPackageName()));
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(fallback);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /**
     * Pure-JVM helper resolving the exact Android 8+ NotificationChannel ID for a delivery profile.
     * Base defaults map directly to the 3 primary channels; customized sound/vibration combos map
     * to deterministic profile channel IDs to bypass Android 8+ channel immutability.
     */
    public static String resolveChannelId(int effectiveStyle, boolean effectiveSound, int effectiveVibrationMode) {
        if (effectiveStyle == ColgramNotificationPrefs.STYLE_SILENT) {
            return CHANNEL_SILENT;
        }
        String base = effectiveStyle == ColgramNotificationPrefs.STYLE_HEADS_UP
                ? CHANNEL_HIGH
                : CHANNEL_DEFAULT;
        if (effectiveSound && effectiveVibrationMode == ColgramNotificationPrefs.VIBRATION_SHORT) {
            return base;
        }
        return base + "_s" + (effectiveSound ? "1" : "0") + "_v" + effectiveVibrationMode;
    }

    public static void notifyDeletedMessage(
            long dialogId,
            int count,
            boolean isMuted,
            boolean isChannel,
            boolean isSelfAction,
            String chatTitle,
            String preview) {
        notifyDeletedMessage(resolveSelectedAccount(), dialogId, count, isMuted, isChannel, isSelfAction, chatTitle, preview);
    }

    public static void notifyDeletedMessage(
            int account,
            long dialogId,
            int count,
            boolean isMuted,
            boolean isChannel,
            boolean isSelfAction,
            String chatTitle,
            String preview) {
        try {
            int safeCount = Math.max(1, count);
            String cleanChat = cleanText(chatTitle);
            String title;
            if (!cleanChat.isEmpty()) {
                title = safeCount > 1
                        ? ("Удалено " + safeCount + " сообщ. · " + cleanChat)
                        : ("Удалено в " + cleanChat);
            } else {
                title = safeCount > 1
                        ? ("Удалены сообщения (" + safeCount + ")")
                        : "Удалённое сообщение";
            }
            String cleanPreview = cleanText(preview);
            String rawBody;
            if (!cleanPreview.isEmpty()) {
                rawBody = safeCount > 1
                        ? ("Сохранено " + safeCount + " сообщ.: " + cleanPreview)
                        : cleanPreview;
            } else {
                rawBody = safeCount > 1
                        ? ("Сохранено в анти-удалении Colgram: " + safeCount + " сообщ.")
                        : "Сообщение сохранено в анти-удалении Colgram";
            }
            dispatchInternal(
                    account,
                    ColgramNotificationPrefs.CAT_DELETED,
                    false,
                    dialogId,
                    isMuted,
                    isChannel,
                    isSelfAction,
                    title,
                    rawBody);
        } catch (Throwable ignored) {
        }
    }

    public static void notifyEditedMessage(
            long dialogId,
            boolean isMuted,
            boolean isChannel,
            boolean isSelfAction,
            String chatTitle,
            String oldPreview,
            String newPreview) {
        notifyEditedMessage(resolveSelectedAccount(), dialogId, isMuted, isChannel, isSelfAction, chatTitle, oldPreview, newPreview);
    }

    public static void notifyEditedMessage(
            int account,
            long dialogId,
            boolean isMuted,
            boolean isChannel,
            boolean isSelfAction,
            String chatTitle,
            String oldPreview,
            String newPreview) {
        try {
            String cleanChat = cleanText(chatTitle);
            String title = !cleanChat.isEmpty()
                    ? ("Изменено в " + cleanChat)
                    : "Сообщение изменено";
            String oldText = clipSingleLine(oldPreview, 110);
            String newText = clipSingleLine(newPreview, 110);
            String rawBody;
            if (!oldText.isEmpty() && !newText.isEmpty()) {
                rawBody = "Было: " + oldText + "\nСтало: " + newText;
            } else if (!oldText.isEmpty()) {
                rawBody = "Было: " + oldText;
            } else if (!newText.isEmpty()) {
                rawBody = "Стало: " + newText;
            } else {
                rawBody = "История правок сохранена в Colgram";
            }
            dispatchInternal(
                    account,
                    ColgramNotificationPrefs.CAT_EDITED,
                    false,
                    dialogId,
                    isMuted,
                    isChannel,
                    isSelfAction,
                    title,
                    rawBody);
        } catch (Throwable ignored) {
        }
    }

    public static void notifyDefenderEvent(String title, String details, boolean critical) {
        try {
            String safeTitle = cleanText(title);
            if (safeTitle.isEmpty()) safeTitle = "Бот-защитник Colgram";
            String safeDetails = cleanText(details);
            if (safeDetails.isEmpty()) {
                safeDetails = critical ? "Обнаружена критичная проблема безопасности" : "Аудит безопасности завершён";
            }
            dispatchInternal(
                    resolveSelectedAccount(),
                    ColgramNotificationPrefs.CAT_DEFENDER,
                    critical,
                    0L,
                    false,
                    false,
                    false,
                    safeTitle,
                    safeDetails);
        } catch (Throwable ignored) {
        }
    }

    public static void notifyBypassEvent(String title, String details, boolean critical) {
        try {
            String safeTitle = cleanText(title);
            if (safeTitle.isEmpty()) safeTitle = "Обход сети Colgram";
            String safeDetails = cleanText(details);
            if (safeDetails.isEmpty()) {
                safeDetails = "Изменение состояния сетевого маршрута Colgram";
            }
            dispatchInternal(
                    resolveSelectedAccount(),
                    ColgramNotificationPrefs.CAT_BYPASS,
                    critical,
                    0L,
                    false,
                    false,
                    false,
                    safeTitle,
                    safeDetails);
        } catch (Throwable ignored) {
        }
    }

    public static void notifyColemailerEvent(String title, String details, boolean critical) {
        try {
            String safeTitle = cleanText(title);
            if (safeTitle.isEmpty()) safeTitle = "Рассыльщик Colgram";
            String safeDetails = cleanText(details);
            if (safeDetails.isEmpty()) {
                safeDetails = critical ? "Кампания приостановлена из-за ограничения" : "Событие рассыльщика Colemailer";
            }
            dispatchInternal(
                    resolveSelectedAccount(),
                    ColgramNotificationPrefs.CAT_COLEMAILER,
                    critical,
                    0L,
                    false,
                    false,
                    false,
                    safeTitle,
                    safeDetails);
        } catch (Throwable ignored) {
        }
    }

    public static void notifyStorageEvent(String title, String details) {
        try {
            String safeTitle = cleanText(title);
            if (safeTitle.isEmpty()) safeTitle = "Хранилище Colgram";
            String safeDetails = cleanText(details);
            if (safeDetails.isEmpty()) {
                safeDetails = "Автоочистка кэша Colgram выполнена";
            }
            dispatchInternal(
                    resolveSelectedAccount(),
                    ColgramNotificationPrefs.CAT_STORAGE,
                    false,
                    0L,
                    false,
                    false,
                    false,
                    safeTitle,
                    safeDetails);
        } catch (Throwable ignored) {
        }
    }

    public static void notifyOtaEvent(String title, String details) {
        try {
            String safeTitle = cleanText(title);
            if (safeTitle.isEmpty()) safeTitle = "Обновление Colgram";
            String safeDetails = cleanText(details);
            if (safeDetails.isEmpty()) {
                safeDetails = "Проверьте раздел обновлений в настройках Colgram";
            }
            dispatchInternal(
                    resolveSelectedAccount(),
                    ColgramNotificationPrefs.CAT_OTA,
                    false,
                    0L,
                    false,
                    false,
                    false,
                    safeTitle,
                    safeDetails);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Posts a per-user VIP presence alert. Bypasses global {@code masterEnabled == false} because
     * the user explicitly opted in per person inside their profile, while still honoring active-chat
     * suppression, quiet hours, passcode/secret redaction, and Android notification permissions.
     */
    public static void notifyVipPresence(
            int account,
            long userId,
            String userName,
            byte source,
            int eventSec,
            int durationSec) {
        try {
            if (userId <= 0L) return;
            Context ctx = appContext;
            if (ctx == null) return;
            int resolvedAccount = normalizeAccount(account);
            if (isActiveDialogMatch(resolvedAccount, userId)) {
                return;
            }
            if (!areAndroidNotificationsEnabled(ctx) || !hasPostNotificationsPermission(ctx)) {
                return;
            }
            int hourOfDay = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            boolean inQuiet = ColgramNotificationPrefs.isInQuietHours(
                    hourOfDay,
                    ColgramNotificationPrefs.isQuietHoursEnabled(),
                    ColgramNotificationPrefs.getQuietStartHour(),
                    ColgramNotificationPrefs.getQuietEndHour());
            if (inQuiet && ColgramNotificationPrefs.isQuietSuppressCompletely()) {
                return;
            }
            int effectiveStyle = inQuiet
                    ? ColgramNotificationPrefs.STYLE_SILENT
                    : ColgramNotificationPrefs.getDisplayStyle();
            boolean effectiveSound = !inQuiet
                    && effectiveStyle != ColgramNotificationPrefs.STYLE_SILENT
                    && ColgramNotificationPrefs.isSoundEnabled();
            int effectiveVib = (!inQuiet && effectiveStyle != ColgramNotificationPrefs.STYLE_SILENT)
                    ? ColgramNotificationPrefs.getVibrationMode()
                    : ColgramNotificationPrefs.VIBRATION_OFF;

            String cleanName = cleanText(userName);
            String title = cleanName.isEmpty() ? "Контакт в сети" : cleanName;
            String body = ColgramPresenceWatchlistStore.labelForSource(source, durationSec, true);
            boolean appLocked = isAppPasscodeLocked();
            String[] safePair = redactForPrivacy(userId, title, body, appLocked);

            int notificationId = EVENT_NOTIFICATION_ID_BASE
                    + Math.floorMod(NEXT_ID_SEQ.getAndIncrement(), EVENT_NOTIFICATION_ID_SPAN);
            postNotification(
                    ctx,
                    notificationId,
                    resolvedAccount,
                    userId,
                    safePair[0],
                    safePair[1],
                    effectiveStyle,
                    effectiveSound,
                    effectiveVib,
                    appLocked);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Posts a local notification when Koliti completes a background reply. Mirrors
     * {@link #notifyVipPresence} by bypassing {@code masterEnabled == false} while honoring
     * OS notification permission, quiet hours, and passcode/secret-chat redaction.
     */
    public static void notifyKolitiReply(
            Context ctx,
            String sessionId,
            long boundDialogId,
            String title,
            String preview) {
        try {
            Context resolved = resolveContext(ctx);
            if (resolved == null) return;
            try {
                ColgramNotificationPrefs.init(resolved);
            } catch (Throwable ignored) {}
            if (!areAndroidNotificationsEnabled(resolved) || !hasPostNotificationsPermission(resolved)) {
                return;
            }
            int hourOfDay = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            boolean inQuiet = ColgramNotificationPrefs.isInQuietHours(
                    hourOfDay,
                    ColgramNotificationPrefs.isQuietHoursEnabled(),
                    ColgramNotificationPrefs.getQuietStartHour(),
                    ColgramNotificationPrefs.getQuietEndHour());
            if (inQuiet && ColgramNotificationPrefs.isQuietSuppressCompletely()) {
                return;
            }
            int effectiveStyle = inQuiet
                    ? ColgramNotificationPrefs.STYLE_SILENT
                    : ColgramNotificationPrefs.STYLE_DEFAULT;
            boolean effectiveSound = !inQuiet && ColgramNotificationPrefs.isSoundEnabled();
            int effectiveVib = !inQuiet
                    ? ColgramNotificationPrefs.getVibrationMode()
                    : ColgramNotificationPrefs.VIBRATION_OFF;

            boolean appLocked = isAppPasscodeLocked();
            boolean encrypted = isEncryptedDialog(boundDialogId);
            String cleanTitle = cleanText(title);
            if (cleanTitle.isEmpty()) cleanTitle = "Колити";
            String cleanPreview = cleanText(preview);
            if (cleanPreview.isEmpty()) cleanPreview = "Ответ готов";
            String[] safePair = redactForPrivacy(boundDialogId, cleanTitle, cleanPreview, appLocked);
            String finalTitle = (appLocked || encrypted) ? "Колити" : safePair[0];
            String finalBody = (appLocked || encrypted) ? "Ответ готов" : safePair[1];

            NotificationManager nm = (NotificationManager) resolved.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                ensureBaseChannels(resolved);
            }

            Intent open = new Intent();
            open.setClassName(resolved.getPackageName(), "org.telegram.ui.LaunchActivity");
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.putExtra(EXTRA_OPEN_KOLITI, true);
            if (sessionId != null && !sessionId.isEmpty()) {
                open.putExtra(EXTRA_KOLITI_SESSION_ID, sessionId);
            }
            open.putExtra(EXTRA_KOLITI_DIALOG_ID, boundDialogId);

            PendingIntent contentIntent = null;
            try {
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    piFlags |= PendingIntent.FLAG_IMMUTABLE;
                }
                contentIntent = PendingIntent.getActivity(resolved, KOLITI_REPLY_NOTIFY_ID, open, piFlags);
            } catch (Throwable ignored) {}

            int smallIcon = resolveSmallIcon(resolved);
            Notification.Builder builder = createBuilder(resolved, CHANNEL_DEFAULT);
            builder.setSmallIcon(smallIcon)
                    .setContentTitle(finalTitle)
                    .setContentText(finalBody)
                    .setAutoCancel(true)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setStyle(new Notification.BigTextStyle().bigText(finalBody));
            if (contentIntent != null) {
                builder.setContentIntent(contentIntent);
            }
            applyLegacyAlerting(builder, effectiveStyle, effectiveSound, effectiveVib);
            int lockscreenMode = (appLocked || encrypted)
                    ? ColgramNotificationPrefs.LOCKSCREEN_HIDDEN
                    : ColgramNotificationPrefs.getLockscreenMode();
            applyLockscreenPrivacy(resolved, builder, CHANNEL_DEFAULT, smallIcon, finalTitle, finalBody, lockscreenMode);
            nm.notify(KOLITI_REPLY_NOTIFY_ID, builder.build());
        } catch (Throwable ignored) {
        }
    }

    /** Dismisses any active Koliti completed-reply notification safely. */
    public static void cancelKolitiReplyNotification(Context ctx) {
        try {
            Context resolved = resolveContext(ctx);
            if (resolved == null) return;
            NotificationManager nm = (NotificationManager) resolved.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(KOLITI_REPLY_NOTIFY_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Immediately posts a preview notification using the user's current style, sound, vibration,
     * lockscreen privacy, preview, and grouping settings (bypassing master, quiet hours, and cooldown).
     * Returns {@code true} if delivered to Android's NotificationManager.
     */
    public static boolean sendTestNotification(Context context) {
        try {
            if (context != null) {
                init(context);
            }
            Context ctx = resolveContext(context);
            if (ctx == null) return false;
            if (!areAndroidNotificationsEnabled(ctx) || !hasPostNotificationsPermission(ctx)) {
                return false;
            }
            int style = ColgramNotificationPrefs.getDisplayStyle();
            boolean sound = style != ColgramNotificationPrefs.STYLE_SILENT
                    && ColgramNotificationPrefs.isSoundEnabled();
            int vib = style != ColgramNotificationPrefs.STYLE_SILENT
                    ? ColgramNotificationPrefs.getVibrationMode()
                    : ColgramNotificationPrefs.VIBRATION_OFF;
            String rawBody = "Стиль: " + ColgramNotificationPrefs.getDisplayStyleLabel(style)
                    + " · Звук: " + (sound ? "вкл" : "выкл")
                    + " · Вибрация: " + ColgramNotificationPrefs.getVibrationLabel(vib)
                    + " · Блокировка: " + ColgramNotificationPrefs.getLockscreenLabel(
                            ColgramNotificationPrefs.getLockscreenMode());
            String body = ColgramNotificationPrefs.redactBodyForPreview(
                    ColgramNotificationPrefs.CAT_DEFENDER,
                    rawBody,
                    ColgramNotificationPrefs.isShowContentPreview());
            return postNotification(
                    ctx,
                    TEST_NOTIFICATION_ID,
                    resolveSelectedAccount(),
                    0L,
                    "Тестовое уведомление Colgram",
                    body,
                    style,
                    sound,
                    vib,
                    false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void dispatchInternal(
            int account,
            int category,
            boolean critical,
            long dialogId,
            boolean isMuted,
            boolean isChannel,
            boolean isSelfAction,
            String title,
            String rawBody) {
        // CryoPulse [P2-9]: Check master & category prefs BEFORE any Binder IPCs or Calendar allocation.
        if (!ColgramNotificationPrefs.isMasterEnabled()
                || !ColgramNotificationPrefs.isCategoryEnabled(category)) {
            return;
        }
        Context ctx = appContext;
        if (ctx == null) {
            return;
        }
        if (!areAndroidNotificationsEnabled(ctx) || !hasPostNotificationsPermission(ctx)) {
            return;
        }
        final int resolvedAccount = normalizeAccount(account);
        if (!isCategoryAllowedForAccount(category, resolvedAccount)) {
            return;
        }
        final long nowMs = System.currentTimeMillis();
        final int hourOfDay = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        final long currentActive = isActiveDialogMatch(resolvedAccount, dialogId) ? dialogId : 0L;

        final ColgramNotificationPrefs.Decision[] holder = new ColgramNotificationPrefs.Decision[1];
        LAST_POST_MS_BY_CATEGORY.compute(category, (k, prevMs) -> {
            long lastMs = prevMs == null ? 0L : prevMs;
            ColgramNotificationPrefs.Decision d = ColgramNotificationPrefs.evaluate(
                    category,
                    critical,
                    dialogId,
                    isMuted,
                    isChannel,
                    isSelfAction,
                    currentActive,
                    hourOfDay,
                    nowMs,
                    lastMs);
            holder[0] = d;
            return d.allowed ? nowMs : prevMs;
        });

        ColgramNotificationPrefs.Decision decision = holder[0];
        if (decision == null || !decision.allowed) {
            return;
        }

        boolean appLocked = isAppPasscodeLocked();
        boolean encrypted = isEncryptedDialog(dialogId);
        String previewBody = ColgramNotificationPrefs.redactBodyForPreview(
                category, rawBody, ColgramNotificationPrefs.isShowContentPreview());
        String[] safePair = redactForPrivacy(dialogId, title, previewBody, appLocked);
        String finalTitle = safePair[0];
        String finalBody = safePair[1];
        boolean forcePrivateLockscreen = appLocked || encrypted;

        int notificationId = EVENT_NOTIFICATION_ID_BASE
                + Math.floorMod(NEXT_ID_SEQ.getAndIncrement(), EVENT_NOTIFICATION_ID_SPAN);
        postNotification(
                ctx,
                notificationId,
                resolvedAccount,
                dialogId,
                finalTitle,
                finalBody,
                decision.effectiveStyle,
                decision.effectiveSound,
                decision.effectiveVibrationMode,
                forcePrivateLockscreen);
    }

    private static boolean postNotification(
            Context ctx,
            int notificationId,
            int account,
            long dialogId,
            String title,
            String body,
            int effectiveStyle,
            boolean effectiveSound,
            int effectiveVibrationMode,
            boolean forcePrivateLockscreen) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return false;

        String channelId = resolveChannelId(effectiveStyle, effectiveSound, effectiveVibrationMode);
        if (Build.VERSION.SDK_INT >= 26) {
            ensureBaseChannels(ctx);
            ensureChannelForProfile(nm, channelId, effectiveStyle, effectiveSound, effectiveVibrationMode);
        }

        int smallIcon = resolveSmallIcon(ctx);
        PendingIntent contentIntent = buildLaunchPendingIntent(ctx, notificationId, account, dialogId);
        int lockscreenMode = forcePrivateLockscreen
                ? ColgramNotificationPrefs.LOCKSCREEN_HIDDEN
                : ColgramNotificationPrefs.getLockscreenMode();
        boolean groupEnabled = ColgramNotificationPrefs.isGroupNotifications();

        Notification.Builder builder = createBuilder(ctx, channelId);
        builder.setSmallIcon(smallIcon)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_STATUS);
        if (contentIntent != null) {
            builder.setContentIntent(contentIntent);
        }
        if (body != null && (body.length() > 44 || body.indexOf('\n') >= 0)) {
            builder.setStyle(new Notification.BigTextStyle().bigText(body));
        }

        applyLegacyAlerting(builder, effectiveStyle, effectiveSound, effectiveVibrationMode);
        applyLockscreenPrivacy(ctx, builder, channelId, smallIcon, title, body, lockscreenMode);

        if (Build.VERSION.SDK_INT >= 20 && groupEnabled) {
            builder.setGroup(GROUP_KEY);
            if (Build.VERSION.SDK_INT >= 26) {
                builder.setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN);
            }
        }

        nm.notify(notificationId, builder.build());
        if (notificationId != TEST_NOTIFICATION_ID) {
            POSTED_ACCOUNT_BY_NOTIF_ID.put(notificationId, account);
        }

        if (Build.VERSION.SDK_INT >= 20) {
            if (groupEnabled) {
                postGroupSummary(ctx, nm, smallIcon, contentIntent);
            } else {
                nm.cancel(SUMMARY_NOTIFICATION_ID);
            }
        }
        return true;
    }

    /**
     * Cancels all active ColgramNotificationCenter notifications previously posted for {@code account},
     * and cancels the summary notification if no tracked notifications remain active.
     */
    public static void cancelNotificationsForAccount(Context ctx, int account) {
        if (account < 0) return;
        try {
            Context resolved = resolveContext(ctx);
            NotificationManager nm = resolved != null
                    ? (NotificationManager) resolved.getSystemService(Context.NOTIFICATION_SERVICE)
                    : null;
            boolean removedAny = false;
            for (Iterator<Map.Entry<Integer, Integer>> it = POSTED_ACCOUNT_BY_NOTIF_ID.entrySet().iterator();
                 it.hasNext(); ) {
                Map.Entry<Integer, Integer> entry = it.next();
                Integer acct = entry.getValue();
                if (acct != null && acct.intValue() == account) {
                    int notifId = entry.getKey().intValue();
                    it.remove();
                    removedAny = true;
                    if (nm != null) {
                        try {
                            nm.cancel(notifId);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            if (removedAny && nm != null && POSTED_ACCOUNT_BY_NOTIF_ID.isEmpty()) {
                try {
                    nm.cancel(SUMMARY_NOTIFICATION_ID);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static Notification.Builder createBuilder(Context ctx, String channelId) {
        if (Build.VERSION.SDK_INT >= 26) {
            return new Notification.Builder(ctx, channelId);
        }
        return new Notification.Builder(ctx);
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacyAlerting(
            Notification.Builder builder,
            int effectiveStyle,
            boolean effectiveSound,
            int effectiveVibrationMode) {
        if (Build.VERSION.SDK_INT >= 26) {
            return;
        }
        if (effectiveStyle == ColgramNotificationPrefs.STYLE_HEADS_UP) {
            builder.setPriority(Notification.PRIORITY_HIGH);
        } else if (effectiveStyle == ColgramNotificationPrefs.STYLE_SILENT) {
            builder.setPriority(Notification.PRIORITY_LOW);
        } else {
            builder.setPriority(Notification.PRIORITY_DEFAULT);
        }
        if (effectiveStyle == ColgramNotificationPrefs.STYLE_SILENT) {
            builder.setSound(null);
            builder.setVibrate(new long[0]);
            return;
        }
        if (effectiveSound) {
            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            builder.setSound(soundUri);
        } else {
            builder.setSound(null);
        }
        long[] pattern = ColgramNotificationPrefs.getVibrationPattern(effectiveVibrationMode);
        builder.setVibrate(pattern);
    }

    private static void applyLockscreenPrivacy(
            Context ctx,
            Notification.Builder builder,
            String channelId,
            int smallIcon,
            String title,
            String body,
            int lockscreenMode) {
        if (Build.VERSION.SDK_INT < 21) {
            return;
        }
        if (lockscreenMode == ColgramNotificationPrefs.LOCKSCREEN_FULL) {
            builder.setVisibility(Notification.VISIBILITY_PUBLIC);
        } else if (lockscreenMode == ColgramNotificationPrefs.LOCKSCREEN_HIDDEN) {
            builder.setVisibility(Notification.VISIBILITY_SECRET);
        } else {
            builder.setVisibility(Notification.VISIBILITY_PRIVATE);
            Notification.Builder pub = createBuilder(ctx, channelId);
            pub.setSmallIcon(smallIcon)
                    .setContentTitle(resolvePublicLockscreenTitle())
                    .setContentText(ColgramNotificationPrefs.resolvePublicLockscreenText(lockscreenMode, body))
                    .setAutoCancel(true);
            builder.setPublicVersion(pub.build());
        }
    }

    private static void postGroupSummary(
            Context ctx,
            NotificationManager nm,
            int smallIcon,
            PendingIntent contentIntent) {
        if (Build.VERSION.SDK_INT < 20) return;
        Notification.Builder summary = createBuilder(ctx, CHANNEL_SILENT);
        summary.setSmallIcon(smallIcon)
                .setContentTitle("События Colgram")
                .setContentText("Локальные уведомления Colgram")
                .setAutoCancel(true)
                .setGroup(GROUP_KEY)
                .setGroupSummary(true);
        if (Build.VERSION.SDK_INT >= 26) {
            summary.setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN);
        }
        if (contentIntent != null) {
            summary.setContentIntent(contentIntent);
        }
        nm.notify(SUMMARY_NOTIFICATION_ID, summary.build());
    }

    private static void ensureBaseChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < 26 || ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannelGroup group = new NotificationChannelGroup(CHANNEL_GROUP_ID, "Уведомления Colgram");
            nm.createNotificationChannelGroup(group);

            ensureChannelForProfile(nm, CHANNEL_HIGH,
                    ColgramNotificationPrefs.STYLE_HEADS_UP, true, ColgramNotificationPrefs.VIBRATION_SHORT);
            ensureChannelForProfile(nm, CHANNEL_DEFAULT,
                    ColgramNotificationPrefs.STYLE_DEFAULT, true, ColgramNotificationPrefs.VIBRATION_SHORT);
            ensureChannelForProfile(nm, CHANNEL_SILENT,
                    ColgramNotificationPrefs.STYLE_SILENT, false, ColgramNotificationPrefs.VIBRATION_OFF);
        } catch (Throwable ignored) {
        }
    }

    private static void ensureChannelForProfile(
            NotificationManager nm,
            String channelId,
            int effectiveStyle,
            boolean effectiveSound,
            int effectiveVibrationMode) {
        if (Build.VERSION.SDK_INT < 26 || nm == null) return;
        if (nm.getNotificationChannel(channelId) != null) {
            return;
        }
        int importance;
        String name;
        if (effectiveStyle == ColgramNotificationPrefs.STYLE_HEADS_UP) {
            importance = NotificationManager.IMPORTANCE_HIGH;
            name = CHANNEL_HIGH.equals(channelId)
                    ? "Colgram — Всплывающие"
                    : ("Colgram — Всплывающие (" + (effectiveSound ? "звук" : "без звука")
                            + ", " + ColgramNotificationPrefs.getVibrationLabel(effectiveVibrationMode) + ")");
        } else if (effectiveStyle == ColgramNotificationPrefs.STYLE_SILENT) {
            importance = NotificationManager.IMPORTANCE_LOW;
            name = "Colgram — Тихие";
        } else {
            importance = NotificationManager.IMPORTANCE_DEFAULT;
            name = CHANNEL_DEFAULT.equals(channelId)
                    ? "Colgram — Обычные"
                    : ("Colgram — Обычные (" + (effectiveSound ? "звук" : "без звука")
                            + ", " + ColgramNotificationPrefs.getVibrationLabel(effectiveVibrationMode) + ")");
        }

        NotificationChannel ch = new NotificationChannel(channelId, name, importance);
        ch.setGroup(CHANNEL_GROUP_ID);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);

        if (effectiveStyle == ColgramNotificationPrefs.STYLE_SILENT || !effectiveSound) {
            ch.setSound(null, null);
        } else {
            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            ch.setSound(soundUri, attrs);
        }

        long[] pattern = effectiveStyle == ColgramNotificationPrefs.STYLE_SILENT
                ? new long[0]
                : ColgramNotificationPrefs.getVibrationPattern(effectiveVibrationMode);
        if (pattern != null && pattern.length > 0) {
            ch.enableVibration(true);
            ch.setVibrationPattern(pattern);
        } else {
            ch.enableVibration(false);
        }
        nm.createNotificationChannel(ch);
    }

    private static void initUserConfigReflect() {
        if (userConfigReflectAttempted) return;
        synchronized (REFLECT_LOCK) {
            if (userConfigReflectAttempted) return;
            try {
                Class<?> uc = Class.forName("org.telegram.messenger.UserConfig");
                cachedUcSelectedAccountField = uc.getField("selectedAccount");
                cachedUcGetInstanceMethod = uc.getMethod("getInstance", int.class);
                cachedUcGetClientUserIdMethod = uc.getMethod("getClientUserId");
            } catch (Throwable ignored) {
            } finally {
                userConfigReflectAttempted = true;
            }
        }
    }

    static int resolveSelectedAccount() {
        Integer override = testSelectedAccountOverride;
        if (override != null) {
            int acc = override.intValue();
            return acc >= 0 && acc < 16 ? acc : 0;
        }
        try {
            initUserConfigReflect();
            if (cachedUcSelectedAccountField != null) {
                int acc = cachedUcSelectedAccountField.getInt(null);
                if (acc >= 0 && acc < 16) {
                    return acc;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    static long resolveAccountUserId(int account) {
        if (account < 0 || account >= 16) {
            return 0L;
        }
        Long testUid = TEST_ACCOUNT_USER_IDS.get(account);
        if (testUid != null) {
            return testUid.longValue();
        }
        try {
            initUserConfigReflect();
            if (cachedUcGetInstanceMethod != null && cachedUcGetClientUserIdMethod != null) {
                Object uc = cachedUcGetInstanceMethod.invoke(null, account);
                if (uc != null) {
                    Object id = cachedUcGetClientUserIdMethod.invoke(uc);
                    if (id instanceof Long) {
                        return ((Long) id).longValue();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    static boolean isCategoryAllowedForAccount(int category, int account) {
        if (!ColgramNotificationPrefs.isChatCategory(category)) {
            return true;
        }
        int resolvedAcc = normalizeAccount(account);
        return ColgramNotificationPrefs.shouldAllowAccountNotifications(
                resolvedAcc,
                resolveSelectedAccount(),
                resolveAccountUserId(resolvedAcc));
    }

    static Intent buildLaunchIntent(Context ctx, int account, long dialogId) {
        Intent open = new Intent();
        if (ctx != null) {
            open.setClassName(ctx.getPackageName(), "org.telegram.ui.LaunchActivity");
        }
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (dialogId != 0L) {
            open.putExtra("colgram_dialog_id", dialogId);
            open.putExtra("currentAccount", normalizeAccount(account));
        }
        return open;
    }

    private static PendingIntent buildLaunchPendingIntent(Context ctx, int requestCode, int account, long dialogId) {
        try {
            Intent open = buildLaunchIntent(ctx, account, dialogId);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            return PendingIntent.getActivity(ctx, requestCode, open, flags);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int resolveSmallIcon(Context ctx) {
        try {
            int res = ctx.getResources().getIdentifier("notification", "drawable", ctx.getPackageName());
            if (res != 0) return res;
        } catch (Throwable ignored) {
        }
        return android.R.drawable.ic_dialog_info;
    }

    private static Context resolveContext(Context explicit) {
        if (explicit != null) {
            return explicit.getApplicationContext() != null ? explicit.getApplicationContext() : explicit;
        }
        return appContext;
    }

    private static String cleanText(String s) {
        return s == null ? "" : s.trim();
    }

    private static String clipSingleLine(String s, int maxLen) {
        if (s == null) return "";
        String cleaned = s.replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.length() <= maxLen) return cleaned;
        return cleaned.substring(0, Math.max(1, maxLen - 1)).trim() + "…";
    }

    /** Test-only helper to simulate Telegram Passcode Lock state cleanly. */
    static void setAppLockedForTest(Boolean locked) {
        testAppLockedOverride = locked;
    }

    /** Test-only helper to simulate selected account without Android UserConfig. */
    static void setSelectedAccountForTest(Integer account) {
        testSelectedAccountOverride = account;
    }

    /** Test-only helper to map an account slot to a stable userId. */
    static void setAccountUserIdForTest(int account, long userId) {
        if (userId <= 0L) {
            TEST_ACCOUNT_USER_IDS.remove(account);
        } else {
            TEST_ACCOUNT_USER_IDS.put(account, userId);
        }
    }

    /** Test-only helpers to inspect and seed tracked OS notification IDs per account. */
    static void recordPostedNotificationForTest(int notificationId, int account) {
        POSTED_ACCOUNT_BY_NOTIF_ID.put(notificationId, account);
    }

    static int getTrackedPostedCountForTest() {
        return POSTED_ACCOUNT_BY_NOTIF_ID.size();
    }

    static boolean isNotificationTrackedForTest(int notificationId) {
        return POSTED_ACCOUNT_BY_NOTIF_ID.containsKey(notificationId);
    }

    /** Test-only helper to clear active dialog & cooldown timestamps cleanly. */
    static void resetForTest() {
        appContext = null;
        activeDialogId = 0L;
        activeAccount = -1;
        testAppLockedOverride = null;
        testSelectedAccountOverride = null;
        LAST_POST_MS_BY_CATEGORY.clear();
        POSTED_ACCOUNT_BY_NOTIF_ID.clear();
        TEST_ACCOUNT_USER_IDS.clear();
    }
}

package org.colgram.core;

import java.util.Arrays;

/**
 * Pure-JVM unit tests for CG24 WS-4 Colgram Notification Center:
 *   - Defaults & category toggles
 *   - Quiet hours (midnight wraparound, same-day, 24h equal bounds, disabled)
 *   - Quiet downgrade-to-silent vs full suppression
 *   - Per-category cooldown boundary & clock-rollback safety
 *   - Chat scope filtering (DM vs group vs channel) & system-category exemption
 *   - Muted chat, active dialog suppression, self-action filtering, Defender criticalOnly
 *   - Display style / sound / vibration patterns & Android 8+ profile channel ID resolution
 *   - Content preview redaction & lockscreen privacy text
 *   - Summary formatting, resetToDefaults, and fail-safe JVM dispatch smoke checks
 */
public final class ColgramCg24NotificationsTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg24NotificationsTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg24NotificationsTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void testDefaultsAndSummary() {
        ColgramNotificationPrefs.resetForTest();
        check(!ColgramNotificationPrefs.isMasterEnabled(), "master must default to OFF");
        check(ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_DELETED), "deleted default ON");
        check(!ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_EDITED), "edited default OFF");
        check(ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_DEFENDER), "defender default ON");
        check(ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_BYPASS), "bypass default ON");
        check(ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_COLEMAILER), "colemailer default ON");
        check(ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_STORAGE), "storage default ON");
        check(ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_OTA), "ota default ON");
        check(!ColgramNotificationPrefs.isCategoryEnabled(999), "unknown category must be false");
        checkEq(6, ColgramNotificationPrefs.getEnabledCategoryCount(), "6 of 7 categories enabled by default");

        checkEq(ColgramNotificationPrefs.STYLE_DEFAULT, ColgramNotificationPrefs.getDisplayStyle(), "default display style");
        check(ColgramNotificationPrefs.isSoundEnabled(), "sound default ON");
        checkEq(ColgramNotificationPrefs.VIBRATION_SHORT, ColgramNotificationPrefs.getVibrationMode(), "vibration default SHORT");
        checkEq(ColgramNotificationPrefs.LOCKSCREEN_TITLE_ONLY, ColgramNotificationPrefs.getLockscreenMode(), "lockscreen default TITLE_ONLY");
        check(ColgramNotificationPrefs.isShowContentPreview(), "preview default ON");
        checkEq(ColgramNotificationPrefs.CHAT_SCOPE_DM_AND_GROUPS, ColgramNotificationPrefs.getChatScope(), "chat scope default DM+groups");
        check(ColgramNotificationPrefs.isIgnoreMutedChats(), "ignoreMuted default ON");
        check(ColgramNotificationPrefs.isSuppressInActiveChat(), "suppressActive default ON");
        check(ColgramNotificationPrefs.isIgnoreSelfActions(), "ignoreSelf default ON");
        check(!ColgramNotificationPrefs.isDefenderCriticalOnly(), "defenderCriticalOnly default OFF");
        check(ColgramNotificationPrefs.isGroupNotifications(), "groupNotifications default ON");
        checkEq(10, ColgramNotificationPrefs.getCooldownSeconds(), "cooldown default 10s");
        check(!ColgramNotificationPrefs.isQuietHoursEnabled(), "quietHours default OFF");
        checkEq(23, ColgramNotificationPrefs.getQuietStartHour(), "quietStart default 23");
        checkEq(8, ColgramNotificationPrefs.getQuietEndHour(), "quietEnd default 8");
        check(!ColgramNotificationPrefs.isQuietSuppressCompletely(), "quietSuppress default false");

        checkEq("Выкл", ColgramNotificationPrefs.formatSummary(), "summary when master OFF");

        ColgramNotificationPrefs.setMasterEnabled(true);
        checkEq("Вкл · 6/7 · Обычные", ColgramNotificationPrefs.formatSummary(), "summary when master ON with defaults");

        ColgramNotificationPrefs.setCategoryEnabled(ColgramNotificationPrefs.CAT_EDITED, true);
        ColgramNotificationPrefs.setDisplayStyle(ColgramNotificationPrefs.STYLE_HEADS_UP);
        checkEq("Вкл · 7/7 · Всплывающие", ColgramNotificationPrefs.formatSummary(), "summary after edited ON + heads-up");
    }

    private static void testQuietHoursMathAndBehavior() {
        // Disabled -> always false
        check(!ColgramNotificationPrefs.isInQuietHours(23, false, 23, 8), "disabled quiet hours must be false");
        check(!ColgramNotificationPrefs.isInQuietHours(3, false, 23, 8), "disabled quiet hours midnight must be false");

        // Midnight wraparound: 23:00 -> 08:00
        check(!ColgramNotificationPrefs.isInQuietHours(22, true, 23, 8), "22 not in [23, 8)");
        check(ColgramNotificationPrefs.isInQuietHours(23, true, 23, 8), "23 in [23, 8)");
        check(ColgramNotificationPrefs.isInQuietHours(0, true, 23, 8), "00 in [23, 8)");
        check(ColgramNotificationPrefs.isInQuietHours(4, true, 23, 8), "04 in [23, 8)");
        check(ColgramNotificationPrefs.isInQuietHours(7, true, 23, 8), "07 in [23, 8)");
        check(!ColgramNotificationPrefs.isInQuietHours(8, true, 23, 8), "08 end boundary exclusive [23, 8)");
        check(!ColgramNotificationPrefs.isInQuietHours(15, true, 23, 8), "15 not in [23, 8)");

        // Same-day window: 09:00 -> 17:00
        check(!ColgramNotificationPrefs.isInQuietHours(8, true, 9, 17), "08 not in [9, 17)");
        check(ColgramNotificationPrefs.isInQuietHours(9, true, 9, 17), "09 in [9, 17)");
        check(ColgramNotificationPrefs.isInQuietHours(13, true, 9, 17), "13 in [9, 17)");
        check(ColgramNotificationPrefs.isInQuietHours(16, true, 9, 17), "16 in [9, 17)");
        check(!ColgramNotificationPrefs.isInQuietHours(17, true, 9, 17), "17 end boundary exclusive [9, 17)");

        // Equal start == end -> 24h quiet window
        for (int h = 0; h < 24; h++) {
            check(ColgramNotificationPrefs.isInQuietHours(h, true, 12, 12), "start==end must cover hour " + h);
        }

        // Quiet downgrade vs suppress in evaluate()
        ColgramNotificationPrefs.resetForTest();
        ColgramNotificationPrefs.setMasterEnabled(true);
        ColgramNotificationPrefs.setDisplayStyle(ColgramNotificationPrefs.STYLE_HEADS_UP);
        ColgramNotificationPrefs.setSoundEnabled(true);
        ColgramNotificationPrefs.setVibrationMode(ColgramNotificationPrefs.VIBRATION_LONG);
        ColgramNotificationPrefs.setQuietHoursEnabled(true);
        ColgramNotificationPrefs.setQuietStartHour(23);
        ColgramNotificationPrefs.setQuietEndHour(8);
        ColgramNotificationPrefs.setQuietSuppressCompletely(false);

        ColgramNotificationPrefs.Decision quietSilent = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, 1001L, false, false, false, 0L, 2, 100_000L, 0L);
        check(quietSilent.allowed, "quiet hours downgrade must still allow notification");
        checkEq(ColgramNotificationPrefs.STYLE_SILENT, quietSilent.effectiveStyle, "downgraded style must be SILENT");
        check(!quietSilent.effectiveSound, "downgraded sound must be OFF");
        checkEq(ColgramNotificationPrefs.VIBRATION_OFF, quietSilent.effectiveVibrationMode, "downgraded vibration must be OFF");
        checkEq("quiet_hours_silent", quietSilent.reason, "quiet downgrade reason");

        ColgramNotificationPrefs.setQuietSuppressCompletely(true);
        ColgramNotificationPrefs.Decision quietSuppressed = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, 1001L, false, false, false, 0L, 2, 100_000L, 0L);
        check(!quietSuppressed.allowed, "quietSuppressCompletely must block during quiet hours");
        checkEq("quiet_hours_suppressed", quietSuppressed.reason, "quiet suppress reason");

        // Outside quiet hours -> full heads-up + sound + long vibration restored
        ColgramNotificationPrefs.Decision daytime = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, 1001L, false, false, false, 0L, 14, 100_000L, 0L);
        check(daytime.allowed, "daytime outside quiet hours must allow");
        checkEq(ColgramNotificationPrefs.STYLE_HEADS_UP, daytime.effectiveStyle, "daytime restores HEADS_UP");
        check(daytime.effectiveSound, "daytime restores sound");
        checkEq(ColgramNotificationPrefs.VIBRATION_LONG, daytime.effectiveVibrationMode, "daytime restores LONG vibration");
    }

    private static void testCooldownAndMasterCategoryGates() {
        ColgramNotificationPrefs.resetForTest();
        // Master OFF blocks everything
        ColgramNotificationPrefs.Decision off = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_OTA, false, 0L, false, false, false, 0L, 12, 50_000L, 0L);
        check(!off.allowed, "master OFF blocks OTA");
        checkEq("master_disabled", off.reason, "master OFF reason");

        ColgramNotificationPrefs.setMasterEnabled(true);
        // Edited category defaults to OFF
        ColgramNotificationPrefs.Decision editedOff = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_EDITED, false, 1001L, false, false, false, 0L, 12, 50_000L, 0L);
        check(!editedOff.allowed, "edited disabled by default");
        checkEq("category_disabled", editedOff.reason, "category disabled reason");

        // Cooldown: default 10s
        ColgramNotificationPrefs.setCooldownSeconds(10);
        ColgramNotificationPrefs.Decision withinCd = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, 1001L, false, false, false, 0L, 12, 109_999L, 100_000L);
        check(!withinCd.allowed, "9.999s delta must be blocked by 10s cooldown");
        checkEq("cooldown", withinCd.reason, "cooldown reason");

        ColgramNotificationPrefs.Decision exactCd = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, 1001L, false, false, false, 0L, 12, 110_000L, 100_000L);
        check(exactCd.allowed, "exact 10s delta must be allowed");

        // Clock rollback (nowMs < lastMs) must not permanently lock notifications
        ColgramNotificationPrefs.Decision rollback = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, 1001L, false, false, false, 0L, 12, 50_000L, 100_000L);
        check(rollback.allowed, "clock rollback must not deadlock cooldown");

        // Cooldown = 0 allows back-to-back
        ColgramNotificationPrefs.setCooldownSeconds(0);
        ColgramNotificationPrefs.Decision noCd = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, 1001L, false, false, false, 0L, 12, 100_000L, 100_000L);
        check(noCd.allowed, "0s cooldown allows immediate repeat");
    }

    private static void testChatScopesMutedActiveSelfAndDefenderCritical() {
        ColgramNotificationPrefs.resetForTest();
        ColgramNotificationPrefs.setMasterEnabled(true);
        ColgramNotificationPrefs.setCooldownSeconds(0);

        long dmId = 424242L;
        long groupId = -555111L;
        long channelId = -1001234567890L;

        // Scope: DM ONLY
        ColgramNotificationPrefs.setChatScope(ColgramNotificationPrefs.CHAT_SCOPE_DM_ONLY);
        check(ColgramNotificationPrefs.evaluate(ColgramNotificationPrefs.CAT_DELETED, false, dmId, false, false, false, 0L, 12, 1000L, 0L).allowed,
                "DM allowed in DM_ONLY");
        check(!ColgramNotificationPrefs.evaluate(ColgramNotificationPrefs.CAT_DELETED, false, groupId, false, false, false, 0L, 12, 1000L, 0L).allowed,
                "Group blocked in DM_ONLY");
        check(!ColgramNotificationPrefs.evaluate(ColgramNotificationPrefs.CAT_DELETED, false, channelId, false, true, false, 0L, 12, 1000L, 0L).allowed,
                "Channel blocked in DM_ONLY");

        // Scope: DM AND GROUPS
        ColgramNotificationPrefs.setChatScope(ColgramNotificationPrefs.CHAT_SCOPE_DM_AND_GROUPS);
        check(ColgramNotificationPrefs.evaluate(ColgramNotificationPrefs.CAT_DELETED, false, dmId, false, false, false, 0L, 12, 1000L, 0L).allowed,
                "DM allowed in DM_AND_GROUPS");
        check(ColgramNotificationPrefs.evaluate(ColgramNotificationPrefs.CAT_DELETED, false, groupId, false, false, false, 0L, 12, 1000L, 0L).allowed,
                "Group allowed in DM_AND_GROUPS");
        check(!ColgramNotificationPrefs.evaluate(ColgramNotificationPrefs.CAT_DELETED, false, channelId, false, true, false, 0L, 12, 1000L, 0L).allowed,
                "Channel blocked in DM_AND_GROUPS");

        // Scope: ALL
        ColgramNotificationPrefs.setChatScope(ColgramNotificationPrefs.CHAT_SCOPE_ALL);
        check(ColgramNotificationPrefs.evaluate(ColgramNotificationPrefs.CAT_DELETED, false, channelId, false, true, false, 0L, 12, 1000L, 0L).allowed,
                "Channel allowed in CHAT_SCOPE_ALL");

        // Muted chat filter
        ColgramNotificationPrefs.setIgnoreMutedChats(true);
        checkEq("muted_chat", ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, dmId, true, false, false, 0L, 12, 1000L, 0L).reason,
                "muted chat blocked when ignoreMuted=true");
        ColgramNotificationPrefs.setIgnoreMutedChats(false);
        check(ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, dmId, true, false, false, 0L, 12, 1000L, 0L).allowed,
                "muted chat allowed when ignoreMuted=false");

        // Suppress in active chat
        ColgramNotificationPrefs.setSuppressInActiveChat(true);
        checkEq("active_chat", ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, dmId, false, false, false, dmId, 12, 1000L, 0L).reason,
                "active chat suppressed");
        check(ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, dmId, false, false, false, 999999L, 12, 1000L, 0L).allowed,
                "different active dialog not suppressed");
        ColgramNotificationPrefs.setSuppressInActiveChat(false);
        check(ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, dmId, false, false, false, dmId, 12, 1000L, 0L).allowed,
                "active chat allowed when suppressInActiveChat=false");

        // Ignore self actions
        ColgramNotificationPrefs.setIgnoreSelfActions(true);
        checkEq("self_action", ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, dmId, false, false, true, 0L, 12, 1000L, 0L).reason,
                "self action ignored");
        ColgramNotificationPrefs.setIgnoreSelfActions(false);
        check(ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DELETED, false, dmId, false, false, true, 0L, 12, 1000L, 0L).allowed,
                "self action allowed when ignoreSelfActions=false");

        // Defender critical-only threshold
        ColgramNotificationPrefs.setDefenderCriticalOnly(true);
        checkEq("defender_non_critical", ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DEFENDER, false, 0L, false, false, false, 0L, 12, 1000L, 0L).reason,
                "non-critical defender event blocked when criticalOnly=true");
        check(ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_DEFENDER, true, 0L, false, false, false, 0L, 12, 1000L, 0L).allowed,
                "critical defender event allowed when criticalOnly=true");
        // Non-defender system events stay exempt from defenderCriticalOnly and chat filters
        ColgramNotificationPrefs.setChatScope(ColgramNotificationPrefs.CHAT_SCOPE_DM_ONLY);
        check(ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_BYPASS, false, 0L, true, true, true, 0L, 12, 1000L, 0L).allowed,
                "system bypass event unaffected by chat filters or defenderCriticalOnly");
    }

    private static void testStylesChannelsVibrationAndPrivacyRedaction() {
        ColgramNotificationPrefs.resetForTest();
        ColgramNotificationPrefs.setMasterEnabled(true);

        // STYLE_SILENT forces sound=false and vibration=OFF
        ColgramNotificationPrefs.setDisplayStyle(ColgramNotificationPrefs.STYLE_SILENT);
        ColgramNotificationPrefs.setSoundEnabled(true);
        ColgramNotificationPrefs.setVibrationMode(ColgramNotificationPrefs.VIBRATION_DOUBLE);
        ColgramNotificationPrefs.Decision silentDec = ColgramNotificationPrefs.evaluate(
                ColgramNotificationPrefs.CAT_STORAGE, false, 0L, false, false, false, 0L, 12, 1000L, 0L);
        check(silentDec.allowed, "STYLE_SILENT allows delivery");
        checkEq(ColgramNotificationPrefs.STYLE_SILENT, silentDec.effectiveStyle, "STYLE_SILENT effectiveStyle");
        check(!silentDec.effectiveSound, "STYLE_SILENT forces sound OFF");
        checkEq(ColgramNotificationPrefs.VIBRATION_OFF, silentDec.effectiveVibrationMode, "STYLE_SILENT forces vibration OFF");

        // Channel ID resolution avoids Android 8+ channel immutability bugs
        checkEq(ColgramNotificationCenter.CHANNEL_HIGH,
                ColgramNotificationCenter.resolveChannelId(ColgramNotificationPrefs.STYLE_HEADS_UP, true, ColgramNotificationPrefs.VIBRATION_SHORT),
                "default heads-up maps to colgram_smart_high");
        checkEq(ColgramNotificationCenter.CHANNEL_DEFAULT,
                ColgramNotificationCenter.resolveChannelId(ColgramNotificationPrefs.STYLE_DEFAULT, true, ColgramNotificationPrefs.VIBRATION_SHORT),
                "default normal maps to colgram_smart_default");
        checkEq(ColgramNotificationCenter.CHANNEL_SILENT,
                ColgramNotificationCenter.resolveChannelId(ColgramNotificationPrefs.STYLE_SILENT, false, ColgramNotificationPrefs.VIBRATION_OFF),
                "silent maps to colgram_smart_silent");
        String customCh = ColgramNotificationCenter.resolveChannelId(
                ColgramNotificationPrefs.STYLE_HEADS_UP, false, ColgramNotificationPrefs.VIBRATION_DOUBLE);
        checkEq("colgram_smart_high_s0_v2", customCh, "custom heads-up profile maps to dedicated variant channel");

        // Vibration patterns
        checkEq(0, ColgramNotificationPrefs.getVibrationPattern(ColgramNotificationPrefs.VIBRATION_OFF).length, "OFF pattern empty");
        long[] shortPat = ColgramNotificationPrefs.getVibrationPattern(ColgramNotificationPrefs.VIBRATION_SHORT);
        check(Arrays.equals(new long[]{0L, 120L}, shortPat), "SHORT pattern");
        shortPat[1] = 9999L; // Mutating caller array must not affect subsequent calls
        check(Arrays.equals(new long[]{0L, 120L}, ColgramNotificationPrefs.getVibrationPattern(ColgramNotificationPrefs.VIBRATION_SHORT)),
                "vibration pattern returns defensive copy");
        checkEq(4, ColgramNotificationPrefs.getVibrationPattern(ColgramNotificationPrefs.VIBRATION_DOUBLE).length, "DOUBLE pattern len 4");
        check(ColgramNotificationPrefs.getVibrationPattern(ColgramNotificationPrefs.VIBRATION_LONG)[1] >= 300L, "LONG pattern >= 300ms");

        // Content preview redaction
        checkEq("Секретный код 1234",
                ColgramNotificationPrefs.redactBodyForPreview(ColgramNotificationPrefs.CAT_DELETED, "Секретный код 1234", true),
                "preview ON keeps body");
        String redactedDel = ColgramNotificationPrefs.redactBodyForPreview(
                ColgramNotificationPrefs.CAT_DELETED, "Секретный код 1234", false);
        check(!redactedDel.contains("1234") && !redactedDel.isEmpty(), "preview OFF redacts deleted body");
        String redactedEdit = ColgramNotificationPrefs.redactBodyForPreview(
                ColgramNotificationPrefs.CAT_EDITED, "Было: foo -> Стало: bar", false);
        check(!redactedEdit.contains("foo") && !redactedEdit.contains("bar"), "preview OFF redacts edited body");

        // Lockscreen visibility text
        checkEq("Приватный текст",
                ColgramNotificationPrefs.resolvePublicLockscreenText(ColgramNotificationPrefs.LOCKSCREEN_FULL, "Приватный текст"),
                "LOCKSCREEN_FULL exposes body");
        String titleOnly = ColgramNotificationPrefs.resolvePublicLockscreenText(
                ColgramNotificationPrefs.LOCKSCREEN_TITLE_ONLY, "Приватный текст");
        check(!titleOnly.contains("Приватный") && !titleOnly.isEmpty(), "LOCKSCREEN_TITLE_ONLY redacts body");
        checkEq("", ColgramNotificationPrefs.resolvePublicLockscreenText(
                ColgramNotificationPrefs.LOCKSCREEN_HIDDEN, "Приватный текст"), "LOCKSCREEN_HIDDEN hides body");
    }

    private static void testResetAndSafeJvmDispatchSmoke() {
        ColgramNotificationPrefs.resetForTest();
        ColgramNotificationCenter.resetForTest();

        ColgramNotificationPrefs.setMasterEnabled(true);
        ColgramNotificationPrefs.setCategoryEnabled(ColgramNotificationPrefs.CAT_EDITED, true);
        ColgramNotificationPrefs.setDisplayStyle(ColgramNotificationPrefs.STYLE_HEADS_UP);
        ColgramNotificationPrefs.setQuietHoursEnabled(true);
        ColgramNotificationPrefs.setQuietStartHour(21);
        ColgramNotificationPrefs.setQuietEndHour(7);
        ColgramNotificationPrefs.setCooldownSeconds(300);

        ColgramNotificationCenter.setActiveDialogId(777L);
        checkEq(777L, ColgramNotificationCenter.getActiveDialogId(), "activeDialogId round-trip");

        // Must never throw on JVM (uninitialized context)
        ColgramNotificationCenter.notifyDeletedMessage(1001L, 2, false, false, false, "Чат", "Привет");
        ColgramNotificationCenter.notifyEditedMessage(1001L, false, false, false, "Чат", "старое", "новое");
        ColgramNotificationCenter.notifyDefenderEvent("Защитник", "Всё чисто", false);
        ColgramNotificationCenter.notifyBypassEvent("Обход", "DPI ok", true);
        ColgramNotificationCenter.notifyColemailerEvent("Рассыльщик", "Готово", false);
        ColgramNotificationCenter.notifyStorageEvent("Хранилище", "Освобождено 42 МБ");
        ColgramNotificationCenter.notifyOtaEvent("Обновление", "12.11.0");
        check(!ColgramNotificationCenter.sendTestNotification(null), "sendTestNotification(null) returns false safely");
        ColgramBypassNotice.showBlocked(null, "DPI test");
        check(!ColgramBypassNotice.isShowingForTest(), "ColgramBypassNotice stays non-legacy-showing");

        ColgramNotificationPrefs.resetToDefaults();
        check(!ColgramNotificationPrefs.isMasterEnabled(), "resetToDefaults restores master OFF");
        checkEq("Выкл", ColgramNotificationPrefs.formatSummary(), "resetToDefaults restores summary");
        checkEq(6, ColgramNotificationPrefs.getEnabledCategoryCount(), "resetToDefaults restores 6/7 categories");
        checkEq(ColgramNotificationPrefs.STYLE_DEFAULT, ColgramNotificationPrefs.getDisplayStyle(), "resetToDefaults restores STYLE_DEFAULT");
        checkEq(10, ColgramNotificationPrefs.getCooldownSeconds(), "resetToDefaults restores 10s cooldown");
        check(!ColgramNotificationPrefs.isQuietHoursEnabled(), "resetToDefaults restores quiet OFF");
        checkEq(23, ColgramNotificationPrefs.getQuietStartHour(), "resetToDefaults restores quietStart=23");
        checkEq(8, ColgramNotificationPrefs.getQuietEndHour(), "resetToDefaults restores quietEnd=8");

        ColgramNotificationPrefs.resetForTest();
        ColgramNotificationCenter.resetForTest();
    }

    private static void testNotificationFilterAndAccountResolution() {
        // #876 #1 + #10: beta package supported + API 23-33 safe spaced-prose normalizer (no API 34 Matcher.replaceAll(Function))
        check(ColgramNotificationFilter.supportsPackage("org.colgram.messenger.beta"),
                "org.colgram.messenger.beta must be supported");
        check(ColgramNotificationFilter.supportsPackage("org.colgram.messenger"),
                "org.colgram.messenger must be supported");
        check(ColgramNotificationFilter.isAd("п.р.о.д.а.м аккаунт @shopbot писать в лс 500₽"),
                "dot-spaced ad obfuscation must be detected via API-23-safe Matcher loop");
        check(ColgramNotificationFilter.isAd("п р о д а м аккаунт @shopbot писать в лс 500₽"),
                "space-separated ad obfuscation must be detected via API-23-safe Matcher loop");
        check(!ColgramNotificationFilter.isAd("Привет, созвонимся в 19:00?"),
                "normal message must never be classified as ad");
        // MessagingStyle mixed bundle: 1 real or media-only message + 1 trailing ad must NEVER dismiss
        check(!ColgramNotificationFilter.shouldDismiss(
                "org.colgram.messenger.beta", true, false, false, true,
                new String[]{"Привет, как дела?", "#реклама Купить @shopbot 100$"}),
                "mixed real+ad bundle must not be dismissed");
        check(!ColgramNotificationFilter.shouldDismiss(
                "org.colgram.messenger.beta", true, false, false, true,
                new String[]{"", "#реклама Купить @shopbot 100$"}),
                "media-only empty-text message + trailing ad must not be dismissed");
        check(ColgramNotificationFilter.shouldDismiss(
                "org.colgram.messenger.beta", true, false, false, true,
                new String[]{"#реклама @shopbot", "продам прайс @sellerbot 100$"}),
                "all-ad bundle on beta package should dismiss");
        // #876 #11 / #878 #9: resolveSelectedAccount defaults safely to 0 on host JVM
        checkEq(0, ColgramNotificationCenter.resolveSelectedAccount(), "resolveSelectedAccount JVM fallback");
    }

    public static void main(String[] args) {
        testDefaultsAndSummary();
        testQuietHoursMathAndBehavior();
        testCooldownAndMasterCategoryGates();
        testChatScopesMutedActiveSelfAndDefenderCritical();
        testStylesChannelsVibrationAndPrivacyRedaction();
        testResetAndSafeJvmDispatchSmoke();
        testNotificationFilterAndAccountResolution();
        System.out.println("ColgramCg24NotificationsTest: " + checks + " checks PASS");
    }
}

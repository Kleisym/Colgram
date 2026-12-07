package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM unit tests for CG30 Multi-Account Notifications:
 *   - Complete truth table for ColgramNotificationPrefs.isAccountAllowedToNotify
 *     and shouldAllowAccountNotifications
 *   - Stable uid_<userId> persistence across slot swaps + slot_<slot> fallback
 *   - Sorted CSV serialization, unmodifiable getMutedAccountKeys(), getMutedAccountsCount()
 *   - One-time syncAllAccountsFromLegacy(boolean) migration immunity against legacy overwrite
 *   - reloadFromDisk(null) restoring persisted AllAccounts + muted account keys
 *   - resetToDefaults() preserving account notification policy vs resetForTest() wiping all
 *   - ColgramNotificationCenter chat-category gating (CAT_DELETED/CAT_EDITED vs system categories)
 *     and cancelNotificationsForAccount tracking/removal
 *   - ColgramHookHandler.shouldDispatchKeywordAlert suppression for muted/non-selected accounts
 */
public final class ColgramCg30AccountNotifsTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg30AccountNotifsTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg30AccountNotifsTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static SharedPreferences createInMemoryPrefs(final Map<String, Object> store) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("putBoolean".equals(name) || "putInt".equals(name)
                            || "putLong".equals(name) || "putFloat".equals(name)
                            || "putString".equals(name) || "putStringSet".equals(name)) {
                        store.put((String) args[0], args[1]);
                        return proxy;
                    }
                    if ("remove".equals(name)) {
                        store.remove(args[0]);
                        return proxy;
                    }
                    if ("clear".equals(name)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(name)) {
                        return Boolean.TRUE;
                    }
                    return null;
                });

        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getAll".equals(name)) return new HashMap<>(store);
                    if ("contains".equals(name)) return store.containsKey(args[0]);
                    if ("edit".equals(name)) return editor;
                    if ("getBoolean".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    if ("getFloat".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).floatValue() : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    return null;
                });
    }

    private static void testTruthTable() {
        // Complete 8-row truth table (allAccountsEnabled x isSelected x accountIndividuallyEnabled)
        check(ColgramNotificationPrefs.isAccountAllowedToNotify(true, true, true),
                "All=ON, selected=Y, indiv=ON -> ALLOWED");
        check(ColgramNotificationPrefs.isAccountAllowedToNotify(true, false, true),
                "All=ON, selected=N, indiv=ON -> ALLOWED");
        check(!ColgramNotificationPrefs.isAccountAllowedToNotify(true, true, false),
                "All=ON, selected=Y, indiv=OFF -> BLOCKED (strict mute)");
        check(!ColgramNotificationPrefs.isAccountAllowedToNotify(true, false, false),
                "All=ON, selected=N, indiv=OFF -> BLOCKED (strict mute)");
        check(ColgramNotificationPrefs.isAccountAllowedToNotify(false, true, true),
                "All=OFF, selected=Y, indiv=ON -> ALLOWED (active account)");
        check(!ColgramNotificationPrefs.isAccountAllowedToNotify(false, false, true),
                "All=OFF, selected=N, indiv=ON -> BLOCKED (background silenced)");
        check(!ColgramNotificationPrefs.isAccountAllowedToNotify(false, true, false),
                "All=OFF, selected=Y, indiv=OFF -> BLOCKED (strict mute)");
        check(!ColgramNotificationPrefs.isAccountAllowedToNotify(false, false, false),
                "All=OFF, selected=N, indiv=OFF -> BLOCKED (strict mute)");
    }

    private static void testStableUidAcrossSlotSwapsAndSummary() {
        ColgramNotificationPrefs.resetForTest();
        Map<String, Object> store = new HashMap<>();
        SharedPreferences sp = createInMemoryPrefs(store);
        ColgramNotificationPrefs.initForTest(sp);

        check(ColgramNotificationPrefs.isAllAccountsNotificationsEnabled(), "AllAccounts defaults to true");
        checkEq(0, ColgramNotificationPrefs.getMutedAccountsCount(), "0 muted accounts by default");
        checkEq("Все аккаунты", ColgramNotificationPrefs.formatAccountsSummary(), "default accounts summary");

        long uidAlice = 1001001L;
        long uidBob = 2002002L;
        long uidBot = 9009009L;

        // Mute Alice while in slot 1, mute Bot while in slot 2
        ColgramNotificationPrefs.setAccountNotificationsEnabled(uidAlice, 1, false);
        ColgramNotificationPrefs.setAccountNotificationsEnabled(uidBot, 2, false);
        checkEq(2, ColgramNotificationPrefs.getMutedAccountsCount(), "2 muted accounts");
        checkEq("Откл: 2", ColgramNotificationPrefs.formatAccountsSummary(), "summary with AllAccounts ON and 2 muted");
        checkEq("uid_1001001,uid_9009009", store.get(ColgramNotificationPrefs.KEY_MUTED_ACCOUNT_KEYS),
                "muted keys stored as sorted CSV");

        // Slot swap: Alice moves from slot 1 -> slot 3, Bob moves into slot 1!
        check(!ColgramNotificationPrefs.isAccountNotificationsEnabled(uidAlice, 3),
                "Alice stays muted after moving to slot 3");
        check(ColgramNotificationPrefs.isAccountNotificationsEnabled(uidBob, 1),
                "Bob taking slot 1 must NOT inherit Alice's mute");

        // Verify shouldAllowAccountNotifications respects both AllAccounts and stable uid
        check(!ColgramNotificationPrefs.shouldAllowAccountNotifications(3, 3, uidAlice),
                "Muted Alice blocked even when selected");
        check(ColgramNotificationPrefs.shouldAllowAccountNotifications(1, 0, uidBob),
                "Unmuted Bob allowed in background when AllAccounts=ON");

        // Turn AllAccounts OFF
        ColgramNotificationPrefs.setAllAccountsNotificationsEnabled(false);
        check(!ColgramNotificationPrefs.shouldAllowAccountNotifications(1, 0, uidBob),
                "Unmuted Bob blocked in background when AllAccounts=OFF");
        check(ColgramNotificationPrefs.shouldAllowAccountNotifications(1, 1, uidBob),
                "Unmuted Bob allowed when selected and AllAccounts=OFF");
        check(!ColgramNotificationPrefs.shouldAllowAccountNotifications(3, 3, uidAlice),
                "Muted Alice stays blocked when selected and AllAccounts=OFF");
        check(ColgramNotificationPrefs.formatAccountsSummary().startsWith("Только текущий"),
                "summary starts with Только текущий when AllAccounts=OFF");

        // Fallback slot_<slot> key when userId <= 0
        ColgramNotificationPrefs.setAccountNotificationsEnabled(0L, 4, false);
        check(!ColgramNotificationPrefs.isAccountNotificationsEnabled(0L, 4),
                "slot_4 fallback mutes unknown userId in slot 4");
        check(ColgramNotificationPrefs.getMutedAccountKeys().contains("slot_4"),
                "muted set contains slot_4");

        // Unmuting Alice restores her
        ColgramNotificationPrefs.setAccountNotificationsEnabled(uidAlice, 3, true);
        check(ColgramNotificationPrefs.isAccountNotificationsEnabled(uidAlice, 3),
                "Alice re-enabled cleanly");

        // Unmodifiable set contract
        boolean threw = false;
        try {
            Set<String> keys = ColgramNotificationPrefs.getMutedAccountKeys();
            keys.add("uid_999");
        } catch (UnsupportedOperationException expected) {
            threw = true;
        }
        check(threw, "getMutedAccountKeys() must return unmodifiable set");
    }

    private static void testLegacyMigrationReloadAndResetPreservation() {
        ColgramNotificationPrefs.resetForTest();
        Map<String, Object> store = new HashMap<>();
        SharedPreferences sp = createInMemoryPrefs(store);
        ColgramNotificationPrefs.initForTest(sp);

        // 1. Key absent -> legacy false is imported once
        ColgramNotificationPrefs.syncAllAccountsFromLegacy(false);
        check(!ColgramNotificationPrefs.isAllAccountsNotificationsEnabled(),
                "legacy false imported when key absent");
        checkEq(Boolean.FALSE, store.get(ColgramNotificationPrefs.KEY_ALL_ACCOUNTS_NOTIFICATIONS),
                "legacy import persisted to SharedPreferences");

        // 2. Subsequent call with legacy=true (e.g. after slot-0 Notifications.xml wipe) MUST NOT overwrite!
        ColgramNotificationPrefs.syncAllAccountsFromLegacy(true);
        check(!ColgramNotificationPrefs.isAllAccountsNotificationsEnabled(),
                "persisted AllAccounts=false must not be overwritten by legacy true");

        // 3. Mute account and enable smart notifications, then call resetToDefaults()
        ColgramNotificationPrefs.setMasterEnabled(true);
        ColgramNotificationPrefs.setCategoryEnabled(ColgramNotificationPrefs.CAT_EDITED, true);
        ColgramNotificationPrefs.setDisplayStyle(ColgramNotificationPrefs.STYLE_HEADS_UP);
        ColgramNotificationPrefs.setAccountNotificationsEnabled(555001L, 1, false);
        checkEq("Только текущий · откл: 1", ColgramNotificationPrefs.formatAccountsSummary(),
                "summary reflects both AllAccounts=OFF and 1 muted account");

        ColgramNotificationPrefs.resetToDefaults();
        check(!ColgramNotificationPrefs.isMasterEnabled(), "resetToDefaults resets masterEnabled");
        check(!ColgramNotificationPrefs.isCategoryEnabled(ColgramNotificationPrefs.CAT_EDITED),
                "resetToDefaults resets catEdited");
        check(!ColgramNotificationPrefs.isAllAccountsNotificationsEnabled(),
                "resetToDefaults preserves AllAccounts=false");
        check(!ColgramNotificationPrefs.isAccountNotificationsEnabled(555001L, 1),
                "resetToDefaults preserves muted uid_555001");
        checkEq(Boolean.FALSE, store.get(ColgramNotificationPrefs.KEY_ALL_ACCOUNTS_NOTIFICATIONS),
                "SharedPreferences still contains AllAccounts=false after resetToDefaults");
        checkEq("uid_555001", store.get(ColgramNotificationPrefs.KEY_MUTED_ACCOUNT_KEYS),
                "SharedPreferences still contains muted_account_keys after resetToDefaults");

        // 4. Simulate backup restore mutating disk prefs + reloadFromDisk(null)
        store.put(ColgramNotificationPrefs.KEY_ALL_ACCOUNTS_NOTIFICATIONS, Boolean.TRUE);
        store.put(ColgramNotificationPrefs.KEY_MUTED_ACCOUNT_KEYS, "uid_777001, uid_888002");
        ColgramNotificationPrefs.reloadFromDisk(null);
        check(ColgramNotificationPrefs.isAllAccountsNotificationsEnabled(),
                "reloadFromDisk picks up AllAccounts=true");
        check(!ColgramNotificationPrefs.isAccountNotificationsEnabled(777001L, 0),
                "reloadFromDisk picks up uid_777001");
        check(!ColgramNotificationPrefs.isAccountNotificationsEnabled(888002L, 2),
                "reloadFromDisk picks up uid_888002");
        check(ColgramNotificationPrefs.isAccountNotificationsEnabled(555001L, 1),
                "reloadFromDisk clears unbacked-up uid_555001");

        // 5. resetForTest() wipes everything including account policy
        ColgramNotificationPrefs.resetForTest();
        check(ColgramNotificationPrefs.isAllAccountsNotificationsEnabled(), "resetForTest restores AllAccounts=true");
        checkEq(0, ColgramNotificationPrefs.getMutedAccountsCount(), "resetForTest clears muted accounts");
    }

    private static void testNotificationCenterFilteringAndCancel() {
        ColgramNotificationPrefs.resetForTest();
        ColgramNotificationCenter.resetForTest();

        ColgramNotificationCenter.setSelectedAccountForTest(0);
        ColgramNotificationCenter.setAccountUserIdForTest(0, 1001L);
        ColgramNotificationCenter.setAccountUserIdForTest(1, 2002L);
        ColgramNotificationCenter.setAccountUserIdForTest(2, 3003L);

        // Default: AllAccounts=ON, none muted -> chat categories allowed on all accounts
        check(ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_DELETED, 0),
                "CAT_DELETED allowed on selected acc 0");
        check(ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_DELETED, 1),
                "CAT_DELETED allowed on bg acc 1 when AllAccounts=ON");
        check(ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_EDITED, 2),
                "CAT_EDITED allowed on bg acc 2 when AllAccounts=ON");

        // AllAccounts=OFF -> bg chat categories blocked, selected allowed, system categories unaffected
        ColgramNotificationPrefs.setAllAccountsNotificationsEnabled(false);
        check(ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_DELETED, 0),
                "CAT_DELETED allowed on selected acc 0 when AllAccounts=OFF");
        check(!ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_DELETED, 1),
                "CAT_DELETED blocked on bg acc 1 when AllAccounts=OFF");
        check(!ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_EDITED, 2),
                "CAT_EDITED blocked on bg acc 2 when AllAccounts=OFF");
        check(ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_DEFENDER, 1),
                "System CAT_DEFENDER stays allowed regardless of account mute");
        check(ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_BYPASS, 1),
                "System CAT_BYPASS stays allowed");
        check(ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_OTA, 1),
                "System CAT_OTA stays allowed");

        // Individual mute on selected acc 0 blocks CAT_DELETED/CAT_EDITED even when selected
        ColgramNotificationPrefs.setAccountNotificationsEnabled(1001L, 0, false);
        check(!ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_DELETED, 0),
                "CAT_DELETED blocked on individually muted selected acc 0");
        check(!ColgramNotificationCenter.isCategoryAllowedForAccount(ColgramNotificationPrefs.CAT_EDITED, 0),
                "CAT_EDITED blocked on individually muted selected acc 0");

        // Tracked OS notification cancellation per account
        ColgramNotificationCenter.recordPostedNotificationForTest(77201, 0);
        ColgramNotificationCenter.recordPostedNotificationForTest(77202, 1);
        ColgramNotificationCenter.recordPostedNotificationForTest(77203, 1);
        ColgramNotificationCenter.recordPostedNotificationForTest(77204, 2);
        checkEq(4, ColgramNotificationCenter.getTrackedPostedCountForTest(), "4 tracked notifications");

        ColgramNotificationCenter.cancelNotificationsForAccount(null, 1);
        checkEq(2, ColgramNotificationCenter.getTrackedPostedCountForTest(), "2 remaining after cancelling acc 1");
        check(ColgramNotificationCenter.isNotificationTrackedForTest(77201), "acc 0 notif intact");
        check(!ColgramNotificationCenter.isNotificationTrackedForTest(77202), "acc 1 notif #1 cancelled");
        check(!ColgramNotificationCenter.isNotificationTrackedForTest(77203), "acc 1 notif #2 cancelled");
        check(ColgramNotificationCenter.isNotificationTrackedForTest(77204), "acc 2 notif intact");

        ColgramNotificationCenter.cancelNotificationsForAccount(null, 0);
        ColgramNotificationCenter.cancelNotificationsForAccount(null, 2);
        checkEq(0, ColgramNotificationCenter.getTrackedPostedCountForTest(), "all tracked notifications cleared");

        ColgramNotificationCenter.resetForTest();
        ColgramNotificationPrefs.resetForTest();
    }

    private static void testKeywordAlertSuppression() {
        ColgramNotificationPrefs.resetForTest();
        ColgramConfig.setKeywordAlertsEnabled(true);
        ColgramConfig.setKeywordAlertsList("urgent,alert");
        ColgramHookHandler.setSelectedAccountForTest(0);

        long uid0 = 11111L;
        long uid1 = 22222L;

        // AllAccounts=ON, neither muted -> both fire
        check(ColgramHookHandler.shouldDispatchKeywordAlert(0, uid0, "urgent ping", false),
                "keyword alert allowed on selected acc 0");
        check(ColgramHookHandler.shouldDispatchKeywordAlert(1, uid1, "urgent ping", false),
                "keyword alert allowed on bg acc 1 when AllAccounts=ON");
        check(!ColgramHookHandler.shouldDispatchKeywordAlert(0, uid0, "urgent ping", true),
                "outgoing message never triggers keyword alert");

        // AllAccounts=OFF -> bg account (human or bot) MUST NOT leak keyword toast
        ColgramNotificationPrefs.setAllAccountsNotificationsEnabled(false);
        check(ColgramHookHandler.shouldDispatchKeywordAlert(0, uid0, "urgent ping", false),
                "selected acc 0 still allowed when AllAccounts=OFF");
        check(!ColgramHookHandler.shouldDispatchKeywordAlert(1, uid1, "urgent ping", false),
                "bg acc 1 keyword alert suppressed when AllAccounts=OFF");

        // AllAccounts=ON, individual mute on acc 1 -> suppressed
        ColgramNotificationPrefs.setAllAccountsNotificationsEnabled(true);
        ColgramNotificationPrefs.setAccountNotificationsEnabled(uid1, 1, false);
        check(!ColgramHookHandler.shouldDispatchKeywordAlert(1, uid1, "alert here", false),
                "individually muted acc 1 keyword alert suppressed even when AllAccounts=ON");
        check(ColgramHookHandler.shouldDispatchKeywordAlert(0, uid0, "alert here", false),
                "unmuted acc 0 still allowed");

        // Cleanup
        ColgramHookHandler.setSelectedAccountForTest(-1);
        ColgramConfig.setKeywordAlertsEnabled(false);
        ColgramConfig.setKeywordAlertsList("");
        ColgramNotificationPrefs.resetForTest();
    }

    public static void main(String[] args) {
        testTruthTable();
        testStableUidAcrossSlotSwapsAndSummary();
        testLegacyMigrationReloadAndResetPreservation();
        testNotificationCenterFilteringAndCancel();
        testKeywordAlertSuppression();
        System.out.println("ColgramCg30AccountNotifsTest: " + checks + " checks PASS");
    }
}

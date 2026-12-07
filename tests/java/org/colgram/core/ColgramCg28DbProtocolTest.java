package org.colgram.core;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-JVM regression tests for CG28 Track 2:
 *  - Account-scoped ColgramHookHandler caches & removal of "0:" + messageId wildcard purge key
 *  - WebView spoof JS blocking WebRTC even when Device Cloak is OFF
 *  - ColgramNotificationCenter activeAccount isolation, encrypted/passcode redaction, lockscreen title redaction
 *  - ColgramConfig isFakeChatEnabled default false + volatile cache update + ColgramBase64 AES-GCM sealing + fail-closed KeyStore
 *  - ColgramDatabase v9 per-account cache isolation & RAM-only getBlockedNotifyUsers(account)
 */
public final class ColgramCg28DbProtocolTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg28DbProtocolTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg28DbProtocolTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void testHookHandlerAccountIsolationAndNoWildcardPurge() {
        ColgramHookHandler.clearLiveCachesForTest();
        try {
            long dmA = 100001L;
            long dmB = 200002L;
            int msgId = 42;

            // 1. Live text snapshots isolated across accounts
            ColgramHookHandler.recordLiveMessageSnapshot(0, dmA, msgId, "acc0 private text", null);
            ColgramHookHandler.recordLiveMessageSnapshot(1, dmA, msgId, "acc1 private text", null);
            check(ColgramHookHandler.hasLiveMessageSnapshot(0, dmA, msgId), "acc0 text snapshot present");
            check(ColgramHookHandler.hasLiveMessageSnapshot(1, dmA, msgId), "acc1 text snapshot present");
            check(!ColgramHookHandler.hasLiveMessageSnapshot(2, dmA, msgId), "acc2 must not see acc0/acc1 text snapshot");

            // 2. Live media snapshots isolated across accounts
            ColgramHookHandler.recordLiveMediaSnapshot(0, dmA, msgId, 1, "/tmp/acc0.jpg", "a0.jpg", 100L, "image/jpeg", 9001L, null);
            checkEq("/tmp/acc0.jpg", ColgramHookHandler.getLiveMediaPath(0, dmA, msgId), "acc0 media path");
            checkEq(null, ColgramHookHandler.getLiveMediaPath(1, dmA, msgId), "acc1 must not see acc0 media snapshot");
            check(!ColgramHookHandler.hasLiveMediaSnapshot(1, dmA, msgId), "acc1 hasLiveMediaSnapshot must be false");

            // 3. Outgoing flags isolated across accounts
            ColgramHookHandler.recordLiveOutgoingMessage(0, dmA, msgId, true);
            check(ColgramHookHandler.isRecordedOutgoingMessage(0, dmA, msgId), "acc0 outgoing recorded");
            check(!ColgramHookHandler.isRecordedOutgoingMessage(1, dmA, msgId), "acc1 must not see acc0 outgoing flag");

            // 4. Force purge MUST NOT set "0:" + messageId wildcard or leak across dialogs/accounts
            ColgramHookHandler.markForcePurged(0, dmA, msgId);
            check(ColgramHookHandler.isForcePurged(0, dmA, msgId), "exact (acc0, dmA, msgId) is force-purged");
            check(!ColgramHookHandler.isForcePurged(0, dmB, msgId), "unrelated dialog dmB MUST NOT be force-purged (no 0:msgId wildcard)");
            check(!ColgramHookHandler.isForcePurged(0, 0L, msgId), "dialogId=0 wildcard lookup must be false");
            check(!ColgramHookHandler.isForcePurged(1, dmA, msgId), "acc1 same (dmA, msgId) MUST NOT be force-purged");

            // 5. Legacy overloads route to current active account
            ColgramHookHandler.setSelectedAccountForTest(1);
            check(!ColgramHookHandler.isForcePurged(dmA, msgId), "legacy isForcePurged uses selectedAccount=1 (not acc0)");
            ColgramHookHandler.markForcePurged(dmB, 77);
            check(ColgramHookHandler.isForcePurged(1, dmB, 77), "legacy markForcePurged stored under acc1");
            check(!ColgramHookHandler.isForcePurged(0, dmB, 77), "legacy markForcePurged did not leak to acc0");

            // 6. Expanded spam session keys isolated across accounts
            ColgramHookHandler.toggleExpandCollapsedSpam(0, -100555L, 99);
            check(ColgramHookHandler.isSpamExpandedInSessionForTest(0, -100555L, 99), "acc0 spam expanded");
            check(!ColgramHookHandler.isSpamExpandedInSessionForTest(1, -100555L, 99), "acc1 spam must not be expanded");
        } finally {
            ColgramHookHandler.clearLiveCachesForTest();
        }
    }

    private static void testWebViewSpoofJsBlocksWebRtcWhenCloakOff() {
        ColgramConfig.resetForTest();
        try {
            ColgramConfig.setCloakEnabled(false);
            ColgramConfig.setMaxAnonymityEnabled(false);
            ColgramConfig.setDefenderWebViewHardeningEnabled(true);
            String js = ColgramHookHandler.buildWebViewSpoofJs();
            check(js != null && js.contains("RTCPeerConnection"),
                    "buildWebViewSpoofJs must block RTCPeerConnection even when Device Cloak is OFF");
        } finally {
            ColgramConfig.resetForTest();
        }
    }

    private static void testNotificationCenterAccountAndPrivacyRedaction() {
        ColgramNotificationCenter.resetForTest();
        try {
            // 1. Active dialog + activeAccount isolation
            ColgramNotificationCenter.setActiveDialog(1, 555001L);
            checkEq(555001L, ColgramNotificationCenter.getActiveDialogId(), "activeDialogId tracked");
            checkEq(1, ColgramNotificationCenter.getActiveAccount(), "activeAccount tracked");
            check(ColgramNotificationCenter.isActiveDialogMatch(1, 555001L), "same account + same dialog matches active");
            check(!ColgramNotificationCenter.isActiveDialogMatch(0, 555001L), "different account + same dialog must NOT match active");
            check(!ColgramNotificationCenter.isActiveDialogMatch(1, 999999L), "same account + different dialog must NOT match active");

            // 2. Encrypted dialog bitmask detection matches Telegram DialogObject.isEncryptedDialog
            long secretDid = 0x400000000000002AL;
            long normalDm = 123456789L;
            long channelDid = -100123456789L;
            check(ColgramNotificationCenter.isEncryptedDialog(secretDid), "secret chat bit detected");
            check(!ColgramNotificationCenter.isEncryptedDialog(normalDm), "normal DM is not encrypted");
            check(!ColgramNotificationCenter.isEncryptedDialog(channelDid), "channel is not encrypted");

            // 3. Normal unlocked non-secret notification preserves title/body
            String[] unlockedNormal = ColgramNotificationCenter.redactForPrivacy(
                    normalDm, "Изменено в Alice", "Было: hi\nСтало: hello", false);
            checkEq("Изменено в Alice", unlockedNormal[0], "unlocked normal title preserved");
            checkEq("Было: hi\nСтало: hello", unlockedNormal[1], "unlocked normal body preserved");

            // 4. Passcode Lock active -> redacts BOTH contact title and message text
            String[] locked = ColgramNotificationCenter.redactForPrivacy(
                    normalDm, "Изменено в Alice", "Было: secret\nСтало: edited", true);
            checkEq(ColgramNotificationCenter.REDACTED_TITLE, locked[0], "appLocked redacts contact title");
            checkEq(ColgramNotificationCenter.REDACTED_BODY, locked[1], "appLocked redacts message body");
            check(!locked[0].contains("Alice") && !locked[1].contains("secret"), "appLocked leaks zero private text");

            // 5. Secret Chat dialog -> redacts BOTH contact title and message text even when unlocked
            String[] secret = ColgramNotificationCenter.redactForPrivacy(
                    secretDid, "Удалено в SecretBob", "Top secret note", false);
            checkEq(ColgramNotificationCenter.REDACTED_TITLE, secret[0], "encrypted dialog redacts contact title");
            checkEq(ColgramNotificationCenter.REDACTED_BODY, secret[1], "encrypted dialog redacts message body");
            check(!secret[0].contains("SecretBob") && !secret[1].contains("Top secret"), "encrypted dialog leaks zero private text");

            // 6. Lockscreen publicVersion title is redacted
            checkEq(ColgramNotificationCenter.REDACTED_TITLE,
                    ColgramNotificationCenter.resolvePublicLockscreenTitle(),
                    "publicVersion lockscreen title redacted");

            // 7. Passcode override test helper
            ColgramNotificationCenter.setAppLockedForTest(Boolean.TRUE);
            check(ColgramNotificationCenter.isAppPasscodeLocked(), "appLocked override true");
            ColgramNotificationCenter.setAppLockedForTest(Boolean.FALSE);
            check(!ColgramNotificationCenter.isAppPasscodeLocked(), "appLocked override false");

            // 8. Account normalization for tap Intent extra
            checkEq(2, ColgramNotificationCenter.normalizeAccount(2), "valid account preserved");
            checkEq(0, ColgramNotificationCenter.normalizeAccount(-1), "negative account falls back to selectedAccount=0");
        } finally {
            ColgramNotificationCenter.resetForTest();
        }
    }

    private static void testConfigFakeChatAndFailClosedBotSecret() throws Exception {
        ColgramConfig.resetForTest();
        try {
            // 1. Fake chat default false & updates volatile cache even before prefs != null
            check(!ColgramConfig.isFakeChatEnabled(), "isFakeChatEnabled must default to false");
            ColgramConfig.setFakeChatEnabled(true);
            check(ColgramConfig.isFakeChatEnabled(), "setFakeChatEnabled(true) updates volatile cache before prefs");
            ColgramConfig.setFakeChatEnabled(false);
            check(!ColgramConfig.isFakeChatEnabled(), "setFakeChatEnabled(false) updates volatile cache");

            // 2. Fail closed when KeyStore is unavailable (host JVM has no AndroidKeyStore)
            String rawToken = "123456789:AAH_super_secret_bot_token_xyz";
            String failedSeal = ColgramConfig.sealBotSecret(rawToken);
            checkEq("", failedSeal, "sealBotSecret MUST fail closed (empty string) on KeyStore failure, never plaintext");
            check(!failedSeal.contains(rawToken), "sealBotSecret must never leak raw token on failure");

            // 3. AES-GCM + ColgramBase64 round-trip with valid SecretKey
            KeyGenerator kg = KeyGenerator.getInstance("AES");
            kg.init(256);
            SecretKey aesKey = kg.generateKey();
            String sealed = ColgramConfig.sealBotSecretWithKey(rawToken, aesKey);
            check(sealed.startsWith("enc_v1:"), "sealed secret must carry enc_v1: prefix");
            check(!sealed.contains(rawToken), "sealed secret must not contain plaintext");
            String unsealed = ColgramConfig.unsealBotSecretWithKey(sealed, aesKey);
            checkEq(rawToken, unsealed, "AES-GCM + ColgramBase64 round-trip must recover exact token");
            checkEq("", ColgramConfig.unsealBotSecretWithKey(sealed, null), "unseal with null key fails closed");

            // 4. Legacy plaintext migration read preserved
            checkEq("legacy_plain_123", ColgramConfig.unsealBotSecret("legacy_plain_123"),
                    "legacy plaintext still readable for migration");
        } finally {
            ColgramConfig.resetForTest();
        }
    }

    private static void setField(Object target, String name, Object val) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private static void testDatabaseV9PerAccountCacheIsolationAndRamBlockedUsers() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field uf = unsafeClass.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        Object unsafe = uf.get(null);
        ColgramDatabase db = (ColgramDatabase) unsafeClass
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, ColgramDatabase.class);
        setField(db, "deletedMessagesByDialog", new ConcurrentHashMap<>());
        setField(db, "collapsedSpamByDialog", new ConcurrentHashMap<>());
        setField(db, "shadowPreviewCache", new ConcurrentHashMap<>());
        setField(db, "deletedDialogsCache", ConcurrentHashMap.newKeySet());
        setField(db, "blockedUsersCache", ConcurrentHashMap.newKeySet());
        setField(db, "blockedUsersAddedAt", new ConcurrentHashMap<>());
        setField(db, "pendingPurgesDuringLoad", ConcurrentHashMap.newKeySet());
        setField(db, "cacheLoadLock", new Object());
        setField(db, "blockedCacheLock", new Object());
        setField(db, "deletedCachesLoaded", Boolean.TRUE);
        setField(db, "deletedCacheLoadStarted", Boolean.TRUE);
        setField(db, "blockedUsersLoaded", Boolean.TRUE);

        long sharedDm = 424242L;

        // 1. Deleted messages cache isolated by account (markMessageDeleted catches SQLite NPE gracefully after RAM insert)
        db.markMessagesDeleted(0, sharedDm, Arrays.asList(10, 11));
        check(db.isMessageDeleted(0, sharedDm, 10), "acc0 msg 10 marked deleted");
        check(!db.isMessageDeleted(1, sharedDm, 10), "acc1 msg 10 MUST NOT collide with acc0");
        checkEq(Collections.emptyList(), db.getDeletedMessageIdsForDialog(1, sharedDm), "acc1 deleted IDs empty");

        // 2. Deleted dialogs cache isolated by account
        db.markDialogDeleted(0, sharedDm, "Alice");
        check(db.isDialogDeleted(0, sharedDm), "acc0 dialog marked deleted");
        check(!db.isDialogDeleted(1, sharedDm), "acc1 dialog MUST NOT collide with acc0");

        // 3. Collapsed spam cache isolated by account
        db.recordCollapsedSpamMemoryOnly(0, -1001L, 55, "crypto_ad");
        check(db.isCollapsedSpam(0, -1001L, 55), "acc0 collapsed spam present");
        check(!db.isCollapsedSpam(1, -1001L, 55), "acc1 collapsed spam isolated");
        checkEq("crypto_ad", db.getCollapsedSpamReason(0, -1001L, 55), "acc0 reason");
        checkEq(null, db.getCollapsedSpamReason(1, -1001L, 55), "acc1 reason null");

        // 4. getBlockedNotifyUsers served strictly from RAM cache per account (zero SQLite!)
        db.blockNotificationsFromMemoryOnly(0, 7001L);
        db.blockNotificationsFromMemoryOnly(0, 7002L);
        db.blockNotificationsFromMemoryOnly(1, 8001L);
        List<Long> acc0Blocked = db.getBlockedNotifyUsers(0);
        List<Long> acc1Blocked = db.getBlockedNotifyUsers(1);
        checkEq(2, acc0Blocked.size(), "acc0 has 2 blocked users in RAM");
        check(acc0Blocked.contains(7001L) && acc0Blocked.contains(7002L), "acc0 blocked user IDs match");
        checkEq(Collections.singletonList(8001L), acc1Blocked, "acc1 blocked users isolated in RAM");
        check(db.isNotificationsBlockedFrom(0, 7001L), "acc0 7001 blocked");
        check(!db.isNotificationsBlockedFrom(1, 7001L), "acc1 7001 NOT blocked");
        db.unblockNotificationsFromMemoryOnly(0, 7001L);
        check(!db.isNotificationsBlockedFrom(0, 7001L), "acc0 7001 unblocked in RAM");
        checkEq(Collections.singletonList(7002L), db.getBlockedNotifyUsers(0), "acc0 remaining blocked user in RAM");
    }

    public static void main(String[] args) throws Exception {
        testHookHandlerAccountIsolationAndNoWildcardPurge();
        testWebViewSpoofJsBlocksWebRtcWhenCloakOff();
        testNotificationCenterAccountAndPrivacyRedaction();
        testConfigFakeChatAndFailClosedBotSecret();
        testDatabaseV9PerAccountCacheIsolationAndRamBlockedUsers();
        System.out.println("ColgramCg28DbProtocolTest: PASS (" + checks + " checks)");
    }
}

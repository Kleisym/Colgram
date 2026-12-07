package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM unit tests for CG24 Workstream 1:
 *  1) Ghost Mode / QuickBar (||) / MaxAnonymity disable restore / Always Online mutual exclusion
 *  2) Contact Sync opt-in default false + Colemailer commands & Defender BG heal defaults
 *  3) ColgramLocalReadStore pending watermarks snapshot & ColgramSessionHygiene retry delay
 *  4) Encrypted single-account (.colgram-acc) archive + native tgnet.dat v5/v13 + Telethon v1 StringSession
 *  5) ColgramDeletedReplyPolicy UTF-16 & surrogate-pair / custom-emoji entity offset shifting
 *  6) Per-user muted DM keep-deleted policy & Defender /scan /fix /clean command routing
 */
public final class ColgramCg24SyncAuthTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        testConfigGhostAlwaysOnlineAndMaxAnonymityRestore();
        testLocalReadStorePendingSnapshotAndReceiptRetryDelay();
        testSingleAccountEncryptedExportTgnetAndStringSession();
        testDeletedReplyPolicyUtf16AndSurrogates();
        testMutedDmKeepDeletedAndDefenderSlashCommands();
        testRapidMediaEditSnapshotsAndRevisionModel();
        testObservedPresenceStoreAndFormatting();
        testAutoReplyCooldownPruning();
        System.out.println("ColgramCg24SyncAuthTest: ALL PASSED");
    }

    private static void testConfigGhostAlwaysOnlineAndMaxAnonymityRestore() {
        ColgramConfig.resetForTest();

        // Works cleanly even when prefs == null (pre-init calls never dropped)
        check(!ColgramConfig.isAlwaysOnlineEnabled(), "Always Online default false");
        check(!ColgramConfig.isContactSyncOptInEnabled(), "Contact sync opt-in default false");
        check(ColgramConfig.isColemailerCommandsEnabled(), "Colemailer commands default true");
        check(!ColgramConfig.isBroadcasterEnabled(), "Colemailer broadcaster default false");
        check(ColgramConfig.isDefenderBackgroundHealEnabled(), "Defender BG heal default true");

        ColgramConfig.setGhostReadEnabled(true);
        ColgramConfig.setGhostOnlineEnabled(false);
        check(ColgramConfig.isGhostReadEnabled(), "setGhostReadEnabled works before init");
        check(ColgramConfig.isQuickGhostActive(),
                "QuickGhost must be active (||) when ghostReadEnabled=true even if ghostOnlineEnabled=false");

        // Mutual exclusion: Always Online <-> Ghost Offline
        ColgramConfig.setGhostOnlineEnabled(true);
        check(ColgramConfig.isGhostOnlineEnabled() && !ColgramConfig.isAlwaysOnlineEnabled(), "Ghost Online ON");
        ColgramConfig.setAlwaysOnlineEnabled(true);
        check(ColgramConfig.isAlwaysOnlineEnabled(), "Always Online ON");
        check(!ColgramConfig.isGhostOnlineEnabled(), "Enabling Always Online must auto-disable Ghost Online");
        check(ColgramGhostMode.shouldStayAlwaysOnline() && ColgramHookHandler.shouldStayAlwaysOnline(),
                "Hook/GhostMode reports Always Online");

        ColgramConfig.setGhostOnlineEnabled(true);
        check(!ColgramConfig.isAlwaysOnlineEnabled(), "Enabling Ghost Online must auto-disable Always Online");
        check(!ColgramGhostMode.shouldStayAlwaysOnline(), "GhostMode clears Always Online when Ghost Online ON");

        // Test with SharedPreferences double for full persistence & Max Anonymity 16-setting snapshot restore
        Map<String, Object> backing = new HashMap<>();
        SharedPreferences sp = createInMemoryPrefs(backing);
        ColgramConfig.resetForTest();
        ColgramConfig.migrateAndLoadForTest(sp);

        check(ColgramConfig.isObservedLastSeenEnabled(), "Observed last seen default true");
        ColgramConfig.setObservedLastSeenEnabled(false);
        check(!ColgramConfig.isObservedLastSeenEnabled(), "Observed last seen disabled");
        ColgramConfig.setObservedLastSeenEnabled(true);
        check(ColgramConfig.isObservedLastSeenEnabled(), "Observed last seen re-enabled");

        ColgramConfig.setGhostReadEnabled(false);
        ColgramConfig.setGhostOnlineEnabled(false);
        ColgramConfig.setAlwaysOnlineEnabled(true);
        ColgramConfig.setBypassFlagSecureEnabled(false);
        ColgramConfig.setHideScreenshotNotifyEnabled(false);
        ColgramConfig.setCloakEnabled(false);
        ColgramConfig.setAutoHidePhoneEnabled(false);
        ColgramConfig.setHidePhoneLocalEnabled(false);
        ColgramConfig.setStrictProxySecurityEnabled(false);
        ColgramConfig.setDohEnabled(false);
        ColgramConfig.setAutoProxyEnabled(true);
        ColgramConfig.setForwardNoQuoteEnabled(false);
        ColgramConfig.setConfirmCallsEnabled(false);
        ColgramConfig.setConfirmLinksEnabled(false);
        int bumpBeforeMax = ColgramConfig.getCloakInitVersionBump();
        check(ColgramConfig.isAlwaysOnlineEnabled(), "Always Online persisted");

        ColgramConfig.setMaxAnonymityEnabled(true);
        check(ColgramConfig.isMaxAnonymityEnabled(), "Max Anonymity ON");
        check(ColgramConfig.isGhostReadEnabled() && ColgramConfig.isGhostOnlineEnabled()
                && ColgramConfig.isGhostTypingEnabled() && ColgramConfig.isStealthStoriesEnabled(),
                "Max Anonymity enables all ghost/stealth flags");
        check(!ColgramConfig.isAlwaysOnlineEnabled(), "Max Anonymity disables Always Online");
        check(ColgramConfig.isBypassFlagSecureEnabled() && ColgramConfig.isHideScreenshotNotifyEnabled()
                && ColgramConfig.isCloakEnabled() && ColgramConfig.isAutoHidePhoneEnabled()
                && ColgramConfig.isHidePhoneLocalEnabled() && ColgramConfig.isStrictProxySecurityEnabled()
                && ColgramConfig.isDohEnabled() && !ColgramConfig.isAutoProxyEnabled()
                && ColgramConfig.isForwardNoQuoteEnabled() && ColgramConfig.isConfirmCallsEnabled()
                && ColgramConfig.isConfirmLinksEnabled(),
                "Max Anonymity sets all 16 privacy/security flags");
        int bumpDuringMax = ColgramConfig.getCloakInitVersionBump();
        check(bumpDuringMax > bumpBeforeMax, "Max Anonymity bumps cloak init version when cloak was false");

        // Turning Max Anonymity OFF must restore ALL 16 prior flags cleanly!
        ColgramConfig.setMaxAnonymityEnabled(false);
        check(!ColgramConfig.isMaxAnonymityEnabled(), "Max Anonymity OFF");
        check(!ColgramConfig.isGhostReadEnabled(), "ghostReadEnabled restored to false (no leak!)");
        check(!ColgramConfig.isGhostOnlineEnabled(), "ghostOnlineEnabled restored to false");
        check(!ColgramConfig.isGhostTypingEnabled(), "ghostTypingEnabled restored to false");
        check(!ColgramConfig.isStealthStoriesEnabled(), "stealthStoriesEnabled restored to false");
        check(ColgramConfig.isAlwaysOnlineEnabled(), "Prior Always Online restored on Max Anonymity OFF");
        check(!ColgramConfig.isBypassFlagSecureEnabled(), "bypassFlagSecure restored to false");
        check(!ColgramConfig.isHideScreenshotNotifyEnabled(), "hideScreenshotNotify restored to false");
        check(!ColgramConfig.isCloakEnabled(), "cloakEnabled restored to false");
        check(!ColgramConfig.isAutoHidePhoneEnabled(), "autoHidePhone restored to false");
        check(!ColgramConfig.isHidePhoneLocalEnabled(), "hidePhoneLocal restored to false");
        check(!ColgramConfig.isStrictProxySecurityEnabled(), "strictProxySecurity restored to false");
        check(!ColgramConfig.isDohEnabled(), "dohEnabled restored to false");
        check(ColgramConfig.isAutoProxyEnabled(), "autoProxy restored to true");
        check(!ColgramConfig.isForwardNoQuoteEnabled(), "forwardNoQuote restored to false");
        check(!ColgramConfig.isConfirmCallsEnabled(), "confirmCalls restored to false");
        check(!ColgramConfig.isConfirmLinksEnabled(), "confirmLinks restored to false");
        check(ColgramConfig.getCloakInitVersionBump() > bumpDuringMax,
                "Restoring cloakEnabled=false bumps cloak init version");

        // Contact sync opt-in persistence
        ColgramConfig.setContactSyncOptInEnabled(true);
        check(ColgramConfig.isContactSyncOptInEnabled(), "Contact sync opt-in enabled");
        ColgramConfig.setContactSyncOptInEnabled(false);
        check(!ColgramConfig.isContactSyncOptInEnabled(), "Contact sync opt-in disabled");

        ColgramConfig.resetForTest();
    }

    private static void testLocalReadStorePendingSnapshotAndReceiptRetryDelay() {
        ColgramLocalReadStore.resetForTests();
        check(!ColgramLocalReadStore.hasPendingWatermarks(null, 0), "Initially no pending watermarks");
        check(ColgramLocalReadStore.getAccountWatermarksSnapshot(null, 0).isEmpty(), "Empty snapshot");

        ColgramLocalReadStore.recordLocalRead(null, 0, 1001L, 350);
        ColgramLocalReadStore.recordLocalRead(null, 0, -100555L, 920);
        ColgramLocalReadStore.recordLocalRead(null, 1, 2002L, 88);

        check(ColgramLocalReadStore.hasPendingWatermarks(null, 0), "Account 0 has pending watermarks");
        Map<Long, Integer> snap0 = ColgramLocalReadStore.getAccountWatermarksSnapshot(null, 0);
        checkEq(2, snap0.size(), "Account 0 snapshot has 2 dialogs");
        checkEq(350, snap0.get(1001L), "DM watermark 350");
        checkEq(920, snap0.get(-100555L), "Channel watermark 920");

        // Only cleared after server catch-up
        ColgramLocalReadStore.clearIfCaughtUp(null, 0, 1001L, 350);
        ColgramLocalReadStore.clearIfCaughtUp(null, 0, -100555L, 920);
        check(!ColgramLocalReadStore.hasPendingWatermarks(null, 0), "Account 0 cleared after flush success");
        check(ColgramLocalReadStore.hasPendingWatermarks(null, 1), "Account 1 still isolated");
        ColgramLocalReadStore.resetForTests();

        // Read-receipt pacing retry delay
        ColgramSessionHygiene.resetReadReceiptPacingForTest();
        checkEq(0L, ColgramSessionHygiene.getReadReceiptRetryDelayMs(0, 50_000L), "Initially unpaced");
        check(ColgramSessionHygiene.allowReadReceiptRpc(0, 50_000L), "First viewer RPC allowed");
        check(!ColgramSessionHygiene.allowReadReceiptRpc(0, 50_600L), "Second viewer RPC within 600ms paced");
        long retryDelay = ColgramSessionHygiene.getReadReceiptRetryDelayMs(0, 50_600L);
        check(retryDelay >= 1400L && retryDelay <= 1500L,
                "Retry delay schedules exact remaining window (~1425ms), got " + retryDelay);
        checkEq(0L, ColgramSessionHygiene.getReadReceiptRetryDelayMs(0, 52_000L), "Unpaced after 2000ms");
        ColgramSessionHygiene.resetReadReceiptPacingForTest();
    }

    private static void testSingleAccountEncryptedExportTgnetAndStringSession() throws Exception {
        byte[] authKey = new byte[256];
        for (int i = 0; i < 256; i++) {
            authKey[i] = (byte) ((i * 37 + 19) & 0xFF);
        }
        long expectedKeyId = ColgramBackupCodec.computeAuthKeyIdLe(authKey);
        check(expectedKeyId != 0L, "SHA-1 LE authKeyId non-zero");

        ColgramBackupCodec.TgnetSessionInfo origInfo = new ColgramBackupCodec.TgnetSessionInfo(
                2, false, "149.154.167.51", 443, authKey, expectedKeyId);
        byte[] tgnetDat = ColgramBackupCodec.buildTgnetDat(origInfo);
        check(tgnetDat != null && tgnetDat.length > 300, "Synthesized tgnet.dat valid length");

        ColgramBackupCodec.TgnetSessionInfo parsedTgnet = ColgramBackupCodec.parseTgnetDat(tgnetDat);
        check(parsedTgnet != null, "parseTgnetDat must parse synthesized v5/v13 tgnet.dat");
        checkEq(2, parsedTgnet.dcId, "DC ID round-trip");
        checkEq("149.154.167.51", parsedTgnet.dcAddress, "DC IPv4 round-trip");
        checkEq(443, parsedTgnet.dcPort, "DC port round-trip");
        checkEq(expectedKeyId, parsedTgnet.authKeyPermId, "authKeyPermId round-trip");
        check(Arrays.equals(authKey, parsedTgnet.authKeyPerm), "256-byte auth_key exact round-trip");

        // Telethon v1 StringSession bidirectional round-trip
        String telethonSession = ColgramBackupCodec.toTelethonStringSession(parsedTgnet);
        check(telethonSession != null && telethonSession.startsWith("1"), "Telethon v1 starts with '1'");
        ColgramBackupCodec.TgnetSessionInfo fromStringSession =
                ColgramBackupCodec.parseTelethonStringSession(telethonSession);
        check(fromStringSession != null, "parseTelethonStringSession parses v1 string");
        checkEq(2, fromStringSession.dcId, "StringSession DC ID");
        checkEq(443, fromStringSession.dcPort, "StringSession port");
        check(Arrays.equals(authKey, fromStringSession.authKeyPerm), "StringSession 256B auth_key exact");

        // Single-account .colgram-acc encrypted archive round-trip + tamper/short-passphrase rejection
        byte[] xml = ColgramBackupCodec.buildMinimalUserConfigXml(
                777000111L, "MiniDrop", "minidrop", "79990001122", false, 0);
        check(new String(xml, StandardCharsets.UTF_8).contains("name=\"syncContacts\" value=\"false\""),
                "Generated userconfing.xml must keep syncContacts=false");

        Map<String, byte[]> tgFiles = new LinkedHashMap<>();
        tgFiles.put("tgnet.dat", tgnetDat);

        boolean shortRejected = false;
        try {
            ColgramBackupCodec.encodeSingleAccountArchive(
                    777000111L, "MiniDrop", "minidrop", "", false, "", 2, xml, tgFiles, "123".toCharArray());
        } catch (GeneralSecurityException expected) {
            shortRejected = true;
        }
        check(shortRejected, "Passphrase < 4 chars must be rejected");

        byte[] accBlob = ColgramBackupCodec.encodeSingleAccountArchive(
                777000111L, "MiniDrop", "minidrop", "79990001122", false, "", 2,
                xml, tgFiles, "StrongPass!2026".toCharArray());
        check(ColgramBackupCodec.isPassphraseProtected(accBlob), ".colgram-acc is passphrase protected");

        boolean wrongPassRejected = false;
        try {
            ColgramBackupCodec.decodeSingleAccountArchive(accBlob, "WrongPass!".toCharArray());
        } catch (GeneralSecurityException expected) {
            wrongPassRejected = true;
        }
        check(wrongPassRejected, "Wrong passphrase rejected by AES-GCM");

        ColgramBackupCodec.SingleAccountArchive restored =
                ColgramBackupCodec.decodeSingleAccountArchive(accBlob, "StrongPass!2026".toCharArray());
        checkEq(777000111L, restored.userId, "Restored userId");
        checkEq("MiniDrop", restored.name, "Restored name");
        checkEq("minidrop", restored.username, "Restored username");
        checkEq(2, restored.dcId, "Restored dcId");
        check(Arrays.equals(xml, restored.userConfigXml), "Restored userconfing.xml");
        check(Arrays.equals(tgnetDat, restored.tgnetFiles.get("tgnet.dat")), "Restored tgnet.dat");

        checkEq("colgram_minidrop.colgram-acc",
                ColgramAccountVaultPolicy.buildExportFileName("@minidrop", 777000111L),
                "Export filename uses clean username");
        check(ColgramAccountVaultPolicy.SANDBOX_ISOLATION_NOTICE_RU.contains("/data/data/org.telegram.messenger"),
                "Honest Android sandbox notice present");
        check(ColgramAccountVaultPolicy.DUPLICATE_AUTH_KEY_WARNING_RU.contains("AUTH_KEY_DUPLICATED"),
                "Duplicate auth_key warning present");
    }

    private static void testDeletedReplyPolicyUtf16AndSurrogates() {
        // Author with InputUser + deleted text containing surrogate pair emoji + user reply containing bold & emoji
        String author = "Алиса \uD83E\uDD8A"; // fox emoji = 2 UTF-16 units
        String deletedBody = "Секрет \uD83D\uDD25 удалён"; // fire emoji = 2 UTF-16 units
        String userReply = "Вижу \uD83D\uDE80 всё!"; // rocket = 2 UTF-16 units ("Вижу " = 5, rocket = 2, " всё!" = 5 -> "всё!" at offset 8, len 4)

        List<ColgramDeletedReplyPolicy.InputEntitySpan> userSpans = Arrays.asList(
                new ColgramDeletedReplyPolicy.InputEntitySpan(0, 5, 2), // custom emoji on rocket
                new ColgramDeletedReplyPolicy.InputEntitySpan(1, 8, 4)  // bold on "всё!"
        );

        ColgramDeletedReplyPolicy.ComposedReply comp = ColgramDeletedReplyPolicy.composeDeletedReply(
                author,
                424242L,
                true,
                "alice_fox",
                deletedBody,
                "[Фото]",
                userReply,
                userSpans,
                ColgramDeletedReplyPolicy.MAX_TEXT_UTF16_LEN);

        checkEq(author + "\n[Фото] " + deletedBody, comp.quoteBlock, "Quote block combines author + media + text");
        checkEq(comp.quoteBlock + "\n" + userReply, comp.fullText, "Full text has newline before user reply");
        checkEq(comp.quoteBlock.length() + 1, comp.prefixUtf16Length, "UTF-16 prefix length exact");

        // Verify generated entities: Blockquote, Bold, MentionName
        checkEq(3, comp.generatedEntities.size(), "3 generated entities");
        ColgramDeletedReplyPolicy.EntitySpec bq = comp.generatedEntities.get(0);
        checkEq(ColgramDeletedReplyPolicy.ENTITY_BLOCKQUOTE, bq.kind, "First is Blockquote");
        checkEq(0, bq.offset, "Blockquote offset 0");
        checkEq(comp.quoteBlock.length(), bq.length, "Blockquote covers entire quote block");
        check(!bq.collapsed, "Short quote is not collapsed");

        ColgramDeletedReplyPolicy.EntitySpec mn = comp.generatedEntities.get(2);
        checkEq(ColgramDeletedReplyPolicy.ENTITY_MENTION_NAME, mn.kind, "Third is MentionName when InputUser valid");
        checkEq(424242L, mn.userId, "MentionName carries userId");
        checkEq(author.length(), mn.length, "MentionName covers UTF-16 author length incl. surrogate emoji");

        // Verify shifted user entities slice exact substrings out of fullText!
        checkEq(2, comp.shiftedUserEntities.size(), "2 shifted user entities");
        ColgramDeletedReplyPolicy.InputEntitySpan shEmoji = comp.shiftedUserEntities.get(0);
        ColgramDeletedReplyPolicy.InputEntitySpan shBold = comp.shiftedUserEntities.get(1);
        checkEq("\uD83D\uDE80", comp.fullText.substring(shEmoji.offset, shEmoji.offset + shEmoji.length),
                "Shifted rocket surrogate span slices exact emoji");
        checkEq("всё!", comp.fullText.substring(shBold.offset, shBold.offset + shBold.length),
                "Shifted bold span slices exact word after emoji");

        // Fallback URL when hasValidInputUser == false: username -> https://t.me/<username>, no username -> tg://user?id=<id>
        ColgramDeletedReplyPolicy.ComposedReply fallbackTme = ColgramDeletedReplyPolicy.composeDeletedReply(
                "Bob", 999L, false, "@bob_tg", "hi", "", "ok", Collections.emptyList(), 4096);
        checkEq("https://t.me/bob_tg", fallbackTme.generatedEntities.get(2).url, "Username fallback URL");

        ColgramDeletedReplyPolicy.ComposedReply fallbackTgUri = ColgramDeletedReplyPolicy.composeDeletedReply(
                "NoNick", 888777L, false, "", "hi", "", "ok", Collections.emptyList(), 4096);
        checkEq("tg://user?id=888777", fallbackTgUri.generatedEntities.get(2).url, "tg://user fallback URL");

        // Surrogate-safe truncation never leaves trailing high surrogate
        String boundaryEmoji = "ABCD\uD83D\uDE80EFGH"; // index 4 is high surrogate, 5 is low surrogate
        String trunc6 = ColgramDeletedReplyPolicy.truncateUtf16Safe(boundaryEmoji, 6); // cut=5 hits high surrogate at index 4 -> backs up to 4 + '…'
        checkEq("ABCD…", trunc6, "truncateUtf16Safe must never split surrogate pair");
        for (int i = 0; i < trunc6.length(); i++) {
            char c = trunc6.charAt(i);
            if (Character.isHighSurrogate(c)) {
                check(i + 1 < trunc6.length() && Character.isLowSurrogate(trunc6.charAt(i + 1)), "Valid pair");
            }
        }

        // Long quote auto-collapses and respects caption 1024-char cap
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 400; i++) huge.append("слово ");
        ColgramDeletedReplyPolicy.ComposedReply capped = ColgramDeletedReplyPolicy.composeDeletedReply(
                "Автор", 10L, true, "", huge.toString(), "", "Мой ответ", Collections.emptyList(),
                ColgramDeletedReplyPolicy.MAX_CAPTION_UTF16_LEN);
        check(capped.fullText.length() <= ColgramDeletedReplyPolicy.MAX_CAPTION_UTF16_LEN,
                "Caption reply stays <= 1024 UTF-16 units");
        check(capped.generatedEntities.get(0).collapsed, "Long quote marks collapsed=true");
        check(ColgramDeletedReplyPolicy.formatReplyBarTitle("Алиса").contains(
                ColgramDeletedReplyPolicy.REPLY_BAR_DELETED_SUBTITLE), "Reply bar subtitle present");

        // CG25 BUG 4C: stripLeadingQuotePrefix prevents recursive blockquote snowballing on deleted-replies
        checkEq("Как дела?",
                ColgramDeletedReplyPolicy.stripLeadingQuotePrefix("Alice\nПривет\nКак дела?", "Alice\nПривет".length()),
                "Strips leading blockquote + newline cleanly");
        checkEq("Как дела?",
                ColgramDeletedReplyPolicy.stripLeadingQuotePrefix("Alice\nПривет\nКак дела?", "Alice\nПривет\n".length()),
                "Handles blockquote length that includes trailing newline");
        checkEq("Ответ",
                ColgramDeletedReplyPolicy.stripLeadingQuotePrefix("Alice\nПривет\r\n\r\n  Ответ  ", "Alice\nПривет".length()),
                "Trims CRLF and extra whitespace after leading blockquote");
        String surrogateNested = "Алиса \uD83E\uDD8A\nПривет \uD83D\uDD25\nОтвет \uD83D\uDE80";
        int surrogateBqLen = "Алиса \uD83E\uDD8A\nПривет \uD83D\uDD25".length();
        checkEq("Ответ \uD83D\uDE80",
                ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(surrogateNested, surrogateBqLen),
                "Preserves surrogate emoji in author/body/reply when stripping leading quote");
        checkEq("Alice\nПривет",
                ColgramDeletedReplyPolicy.stripLeadingQuotePrefix("Alice\nПривет", "Alice\nПривет".length()),
                "Falls back to original when blockquote covers entire text");
        checkEq("Alice\nПривет\n   ",
                ColgramDeletedReplyPolicy.stripLeadingQuotePrefix("Alice\nПривет\n   ", "Alice\nПривет".length()),
                "Falls back to original when remainder after blockquote is blank");
        checkEq("", ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(null, 5), "Null safe");
        checkEq("plain text", ColgramDeletedReplyPolicy.stripLeadingQuotePrefix("plain text", 0), "Zero end unchanged");
        checkEq("plain text", ColgramDeletedReplyPolicy.stripLeadingQuotePrefix("plain text", 5), "Non-newline mid-line end unchanged");

        // Multi-level depth-3 nested deleted-reply simulation: Alice -> Bob -> Charlie -> User
        ColgramDeletedReplyPolicy.ComposedReply bobReply = ColgramDeletedReplyPolicy.composeDeletedReply(
                "Alice", 100L, true, "alice", "Привет", "", "Как дела?", Collections.emptyList(), 4096);
        int bobBqEnd = bobReply.generatedEntities.get(0).length;
        String strippedBob = ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(bobReply.fullText, bobBqEnd);
        checkEq("Как дела?", strippedBob, "Depth-2 strips Alice quote leaving Bob reply");

        ColgramDeletedReplyPolicy.ComposedReply charlieReply = ColgramDeletedReplyPolicy.composeDeletedReply(
                "Bob", 200L, true, "bob", strippedBob, "", "Хорошо!", Collections.emptyList(), 4096);
        checkEq("Bob\nКак дела?", charlieReply.quoteBlock, "Depth-2 quotes Bob without snowballing Alice");
        int charlieBqEnd = charlieReply.generatedEntities.get(0).length;
        String strippedCharlie = ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(charlieReply.fullText, charlieBqEnd);
        checkEq("Хорошо!", strippedCharlie, "Depth-3 strips Bob quote leaving Charlie reply");
    }

    private static void testMutedDmKeepDeletedAndDefenderSlashCommands() {
        ColgramConfig.resetForTest();
        ColgramConfig.setAntiDeleteEnabled(true);

        long dmUser = 555666777L;
        long groupChat = -1001234567890L;

        // Default: keep deleted = true even when DM is muted
        check(ColgramConfig.isKeepDeletedForMutedDm(dmUser), "Default keepDeletedForMutedDm is true");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(dmUser, true), "Muted DM preserved by default");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(dmUser, false), "Unmuted DM preserved");

        // Turn OFF keep-deleted for this user when muted
        ColgramConfig.setKeepDeletedForMutedDm(dmUser, false);
        check(!ColgramConfig.isKeepDeletedForMutedDm(dmUser), "Per-user flag false");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(dmUser, false),
                "Unmuted DM STILL preserves deleted messages when toggle only disables in mute");
        check(!ColgramHookHandler.shouldPreserveDeletedForDialog(dmUser, true),
                "Muted DM with toggle OFF must NOT preserve deleted messages");
        check(!ColgramHookHandler.hookShouldPreventDelete(dmUser, 101, true),
                "hookShouldPreventDelete returns false for muted DM when disabled");
        Set<Integer> batchPrevented = ColgramHookHandler.hookShouldPreventDeleteBatch(
                dmUser, Arrays.asList(101, 102, 103), true);
        check(batchPrevented.isEmpty(), "hookShouldPreventDeleteBatch returns empty for muted DM when disabled");
        check(!ColgramHookHandler.hookShouldPreventDialogDelete(dmUser, "DM", true),
                "hookShouldPreventDialogDelete returns false for muted DM when disabled");

        // Group/channel chats are unaffected by DM-only per-user flag
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(groupChat, true),
                "Muted group/channel still preserves deleted messages");

        // Defender slash commands (/scan, /fix, /clean, /defender, /audit) intercepted, /start passes through
        check(ColgramHookHandler.hookOnSendMessage(0, dmUser, 0, "/defender", 0L), "/defender handled");
        check(ColgramHookHandler.hookOnSendMessage(0, dmUser, 0, "/audit", 0L), "/audit handled");
        check(ColgramHookHandler.hookOnSendMessage(0, dmUser, 0, "/scan", 0L), "/scan handled");
        check(ColgramHookHandler.hookOnSendMessage(0, dmUser, 0, "/fix", 0L), "/fix handled");
        check(ColgramHookHandler.hookOnSendMessage(0, dmUser, 0, "/clean", 0L), "/clean handled");
        check(!ColgramHookHandler.hookOnSendMessage(0, dmUser, 0, "/start", 0L), "/start must pass through to bots");

        ColgramConfig.resetForTest();
    }

    private static void testRapidMediaEditSnapshotsAndRevisionModel() throws Exception {
        long did = -100777888999L;
        int mid = 4201;

        // M2: LiveMediaSnapshot stores mediaTlB64 and merges non-null localPath / mediaTlB64 on same remoteId
        ColgramHookHandler.recordLiveMediaSnapshot(
                did, mid, ColgramDatabase.MediaRevision.TYPE_PHOTO,
                "/sandbox/media_history/photo_111.jpg", "photo_111.jpg", 4096L, "image/jpeg", 111L, "QUJDRA==");
        ColgramHookHandler.LiveMediaSnapshot snapA = ColgramHookHandler.peekLiveMediaSnapshot(did, mid);
        check(snapA != null, "LiveMediaSnapshot A recorded");
        checkEq(111L, snapA.remoteId, "Snapshot A remoteId");
        checkEq("QUJDRA==", snapA.mediaTlB64, "Snapshot A mediaTlB64");
        checkEq("/sandbox/media_history/photo_111.jpg", snapA.localPath, "Snapshot A localPath");

        // Partial update with same remoteId=111L and null path/tl preserves previously captured path & tl!
        ColgramHookHandler.recordLiveMediaSnapshot(
                did, mid, ColgramDatabase.MediaRevision.TYPE_PHOTO,
                null, "photo_111.jpg", 0L, "image/jpeg", 111L, null);
        ColgramHookHandler.LiveMediaSnapshot snapMerged = ColgramHookHandler.peekLiveMediaSnapshot(did, mid);
        checkEq("/sandbox/media_history/photo_111.jpg", snapMerged.localPath, "Same-remoteId merge preserves localPath");
        checkEq("QUJDRA==", snapMerged.mediaTlB64, "Same-remoteId merge preserves mediaTlB64");
        checkEq(4096L, snapMerged.fileSize, "Same-remoteId merge preserves fileSize");

        // Rapid <1s swap A(111L) -> B(222L) updates snapshot cleanly to B
        ColgramHookHandler.recordLiveMediaSnapshot(
                did, mid, ColgramDatabase.MediaRevision.TYPE_VIDEO,
                null, "clip_222.mp4", 99_000L, "video/mp4", 222L, "VkklERU8=");
        ColgramHookHandler.LiveMediaSnapshot snapB = ColgramHookHandler.peekLiveMediaSnapshot(did, mid);
        checkEq(222L, snapB.remoteId, "Rapid swap updates snapshot to B");
        checkEq("VkklERU8=", snapB.mediaTlB64, "Snapshot B carries new mediaTlB64");
        check(snapB.localPath == null, "Distinct remoteId does not leak A's localPath onto B");

        // M4: MediaRevision model exposes remoteId, mediaTlB64, canDownloadFromTelegram, isPreviewThumbOnly
        ColgramDatabase.MediaRevision uncachedWithTl = new ColgramDatabase.MediaRevision(
                1700000000000L, ColgramDatabase.MediaRevision.TYPE_PHOTO,
                null, "photo_222.jpg", 12345L, "image/jpeg", 222L, "VkklERU8=");
        check(!uncachedWithTl.isRetrievable(), "Null localPath is not locally retrievable yet");
        check(uncachedWithTl.canDownloadFromTelegram(), "mediaTlB64 enables on-demand Telegram download");
        checkEq(222L, uncachedWithTl.remoteId, "MediaRevision exposes remoteId");

        java.io.File tmpThumb = java.io.File.createTempFile("1700_thumb_photo_", ".jpg");
        try {
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmpThumb)) {
                fos.write(new byte[]{1, 2, 3, 4});
            }
            ColgramDatabase.MediaRevision thumbRev = new ColgramDatabase.MediaRevision(
                    1700000001000L, ColgramDatabase.MediaRevision.TYPE_PHOTO,
                    tmpThumb.getAbsolutePath(), "photo_333.jpg", 4L, "image/jpeg", 333L, "VEhVTUI=");
            check(thumbRev.isRetrievable(), "Existing thumb preview file is immediately retrievable");
            check(thumbRev.isPreviewThumbOnly(), "_thumb_ marker recognized for HD upgrade button");
            check(thumbRev.canDownloadFromTelegram(), "Thumb revision can still fetch full HD from Telegram");
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmpThumb.delete();
        }
    }

    private static void testObservedPresenceStoreAndFormatting() {
        ColgramObservedPresenceStore.resetForTest();

        // Hidden status sentinels
        for (int s : new int[]{0, -100, -101, -102, -1000, -1001, -1002}) {
            check(ColgramObservedPresenceStore.isHiddenStatus(s), "Sentinel " + s + " must be hidden");
        }
        check(!ColgramObservedPresenceStore.isHiddenStatus(1_700_000_000), "Real timestamp is not hidden");
        check(!ColgramObservedPresenceStore.isHiddenStatus(-1), "-1 Invisible is not hidden sentinel");

        // Monotonic max, invalid input guards & +120s future skew guard
        ColgramObservedPresenceStore.recordObservedActivity(null, 0L, 1000, 1000);
        ColgramObservedPresenceStore.recordObservedActivity(null, -55L, 1000, 1000);
        ColgramObservedPresenceStore.recordObservedActivity(null, 101L, 0, 1000);
        ColgramObservedPresenceStore.recordObservedActivity(null, 101L, 1121, 1000);
        checkEq(0, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 101L), "Future skew >120s rejected");

        ColgramObservedPresenceStore.recordObservedActivity(null, 101L, 1120, 1000);
        checkEq(1120, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 101L), "Skew ==120s accepted");
        ColgramObservedPresenceStore.recordObservedActivity(null, 101L, 1050, 1200);
        checkEq(1120, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 101L), "Monotonic max rejects older timestamp");
        ColgramObservedPresenceStore.recordObservedActivity(null, 101L, 1250, 1250);
        checkEq(1250, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 101L), "Monotonic max advances");

        // SharedPreferences persistence & reload
        final Map<String, Object> spMap = new HashMap<>();
        final SharedPreferences sp = createInMemoryPrefs(spMap);
        ColgramObservedPresenceStore.resetForTest();
        ColgramObservedPresenceStore.setPrefsForTest(sp);
        ColgramObservedPresenceStore.recordObservedActivity(null, 777L, 5000, 5010);
        ColgramObservedPresenceStore.recordObservedActivity(null, 888L, 5020, 5025);
        ColgramObservedPresenceStore.flushNow(null);
        ColgramObservedPresenceStore.resetForTest();
        ColgramObservedPresenceStore.setPrefsForTest(sp);
        checkEq(5000, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 777L), "Reloaded 777L from prefs");
        checkEq(5020, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 888L), "Reloaded 888L from prefs");

        // Bounded LRU cap (MAX_ENTRIES = 2000)
        ColgramObservedPresenceStore.resetForTest();
        for (int i = 1; i <= ColgramObservedPresenceStore.MAX_ENTRIES + 5; i++) {
            ColgramObservedPresenceStore.recordObservedActivity(null, i, 10_000 + i, 20_000);
        }
        checkEq(ColgramObservedPresenceStore.MAX_ENTRIES, ColgramObservedPresenceStore.sizeForTest(),
                "Bounded to MAX_ENTRIES=2000");
        checkEq(0, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 1L), "Eldest entry evicted");
        checkEq(12_005, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 2005L), "Newest entry retained");

        // Honest RU/EN formatting without duplicate prefix
        checkEq(null, ColgramObservedPresenceStore.formatObservedSuffix(0, 2000, "был(а) сегодня в 12:00", true),
                "Unobserved user returns null so Telegram keeps был(а) недавно");
        checkEq("замечен(а) только что",
                ColgramObservedPresenceStore.formatObservedSuffix(1950, 2000, "был(а) сегодня в 12:00", true),
                "RU <90s observed just now");
        checkEq("seen just now (observed)",
                ColgramObservedPresenceStore.formatObservedSuffix(1950, 2000, "last seen today at 12:00", false),
                "EN <90s observed just now");
        checkEq("был(а) сегодня в 14:32 (замечен)",
                ColgramObservedPresenceStore.formatObservedSuffix(1000, 2000, "был(а) сегодня в 14:32", true),
                "RU formatDateOnline with prefix does not double был(а)");
        checkEq("был(а) вчера в 14:32 (замечен)",
                ColgramObservedPresenceStore.formatObservedSuffix(1000, 2000, "вчера в 14:32", true),
                "RU bare date gets был(а) prefix + (замечен)");
        checkEq("last seen today at 2:32 PM (observed)",
                ColgramObservedPresenceStore.formatObservedSuffix(1000, 2000, "last seen today at 2:32 PM", false),
                "EN formatDateOnline with prefix does not double last seen");
        checkEq("last seen yesterday at 2:32 PM (observed)",
                ColgramObservedPresenceStore.formatObservedSuffix(1000, 2000, "yesterday at 2:32 PM", false),
                "EN bare date gets last seen prefix + (observed)");

        ColgramObservedPresenceStore.resetForTest();
    }

    @SuppressWarnings("unchecked")
    private static void testAutoReplyCooldownPruning() throws Exception {
        java.lang.reflect.Field f = ColgramHookHandler.class.getDeclaredField("colgramAutoReplyAt");
        f.setAccessible(true);
        Map<String, Long> map = (Map<String, Long>) f.get(null);
        synchronized (map) {
            map.clear();
            long now = 1_000_000L;
            long cooldownMs = 300_000L;
            // Insert 10 expired entries and 250 fresh active entries (260 > 256)
            for (int i = 0; i < 10; i++) {
                map.put("0:exp_" + i, now - 400_000L);
            }
            for (int i = 0; i < 250; i++) {
                map.put("0:act_" + i, now - 10_000L);
            }
            ColgramHookHandler.pruneAutoReplyCooldownMapLocked(now, cooldownMs);
            check(map.size() <= 256, "Pruned map bounded <= 256");
            check(map.size() >= 250, "Active cooldowns MUST NOT be wiped by .clear()!");
            check(map.containsKey("0:act_0") && map.containsKey("0:act_249"), "Active cooldown entries preserved");
            map.clear();
        }
    }

    @SuppressWarnings("unchecked")
    private static SharedPreferences createInMemoryPrefs(final Map<String, Object> store) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("putBoolean".equals(m) || "putInt".equals(m) || "putLong".equals(m)
                            || "putFloat".equals(m) || "putString".equals(m)) {
                        if (args[1] == null) {
                            store.remove((String) args[0]);
                        } else {
                            store.put((String) args[0], args[1]);
                        }
                        return proxy;
                    }
                    if ("remove".equals(m)) {
                        store.remove((String) args[0]);
                        return proxy;
                    }
                    if ("clear".equals(m)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(m)) {
                        return Boolean.TRUE;
                    }
                    return null;
                });

        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("edit".equals(m)) return editor;
                    if ("contains".equals(m)) return store.containsKey(args[0]);
                    if ("getAll".equals(m)) return new HashMap<>(store);
                    if ("getBoolean".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    if ("getString".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    return null;
                });
    }
}

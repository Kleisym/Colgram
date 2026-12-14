package org.colgram.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CG30 pure-JVM unit & contract tests for 1:1 Authentic Stealth Fake Chats:
 * 1. Stealth Mode defaults (ON by default!), sounds default, director menu default, & toggle persistence
 * 2. All 10 native Telegram statuses & all 4 profile badge types (none / bot / scam / fake)
 * 3. Synthetic profile fields (bio, phone, birthday, channel, verified, premium, emojiStatus, profileCustomized)
 * 4. AutoReplySpec text/voice factories, delay clamping, and activity normalization
 * 5. Schema v1 -> v2 safe idempotent migration SQL generation
 * 6. Unread messages divider kind + preview + message copy isolation
 * 7. Full pure-Java JSON backup export / parse round-trip (zero org.json!)
 * 8. Source-level stealth, 1:1 profile, isolation, and zero-giveaway contracts
 */
public final class ColgramCg30FakeChatTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg30FakeChatTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg30FakeChatTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void testStealthAndStudioPrefDefaults() {
        ColgramFakeChatStore.resetPrefsForTest();
        checkEq(Boolean.TRUE, ColgramFakeChatStore.isStealthModeEnabled(null), "Stealth mode MUST be ON by default");
        checkEq(Boolean.TRUE, ColgramFakeChatStore.isSoundsEnabled(null), "Sounds enabled by default");
        checkEq(Boolean.TRUE, ColgramFakeChatStore.isDirectorMenuItemEnabled(null), "Stealth 3-dot overflow tools ON by default");

        ColgramFakeChatStore.setStealthModeEnabled(null, false);
        checkEq(Boolean.FALSE, ColgramFakeChatStore.isStealthModeEnabled(null), "Stealth mode toggled OFF");

        ColgramFakeChatStore.setSoundsEnabled(null, false);
        checkEq(Boolean.FALSE, ColgramFakeChatStore.isSoundsEnabled(null), "Sounds toggled OFF");

        ColgramFakeChatStore.setDirectorMenuItemEnabled(null, false);
        checkEq(Boolean.FALSE, ColgramFakeChatStore.isDirectorMenuItemEnabled(null), "Stealth 3-dot tools toggled OFF");
        ColgramFakeChatStore.setDirectorMenuItemEnabled(null, true);
        checkEq(Boolean.TRUE, ColgramFakeChatStore.isDirectorMenuItemEnabled(null), "Stealth 3-dot tools toggled ON");

        ColgramFakeChatStore.resetPrefsForTest();
        checkEq(Boolean.TRUE, ColgramFakeChatStore.isStealthModeEnabled(null), "Reset restores Stealth ON");
        checkEq(Boolean.TRUE, ColgramFakeChatStore.isDirectorMenuItemEnabled(null), "Reset restores Stealth 3-dot tools ON");
    }

    private static void testAll10StatusesAndBadges() {
        checkEq(10, ColgramFakeChatStore.SUPPORTED_STATUS_MODES.size(), "must support all 10 Telegram status modes");
        for (String mode : Arrays.asList(
                ColgramFakeChatStore.STATUS_ONLINE,
                ColgramFakeChatStore.STATUS_TYPING,
                ColgramFakeChatStore.STATUS_RECORDING_VOICE,
                ColgramFakeChatStore.STATUS_RECORDING_VIDEO,
                ColgramFakeChatStore.STATUS_UPLOADING_PHOTO,
                ColgramFakeChatStore.STATUS_CHOOSING_STICKER,
                ColgramFakeChatStore.STATUS_RECENTLY,
                ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM,
                ColgramFakeChatStore.STATUS_OFFLINE_HIDDEN,
                ColgramFakeChatStore.STATUS_REAL_SYNC)) {
            checkEq(mode, ColgramFakeChatStore.normalizeStatusMode(mode), "status mode normalized: " + mode);
        }
        checkEq(ColgramFakeChatStore.STATUS_ONLINE, ColgramFakeChatStore.normalizeStatusMode("bogus"), "unknown status falls back to online");

        checkEq(4, ColgramFakeChatStore.SUPPORTED_BADGE_TYPES.size(), "4 badge types supported");
        checkEq(ColgramFakeChatStore.BADGE_BOT, ColgramFakeChatStore.normalizeBadgeType("BOT"), "bot badge normalized");
        checkEq(ColgramFakeChatStore.BADGE_SCAM, ColgramFakeChatStore.normalizeBadgeType("scam"), "scam badge normalized");
        checkEq(ColgramFakeChatStore.BADGE_FAKE, ColgramFakeChatStore.normalizeBadgeType("fake"), "fake badge normalized");
        checkEq(ColgramFakeChatStore.BADGE_NONE, ColgramFakeChatStore.normalizeBadgeType("invalid"), "unknown badge -> none");
    }

    private static void testSyntheticProfileFieldsAndRouting() {
        // Real user untouched -> opens native ProfileActivity (shouldUseSyntheticProfile == false)
        ColgramFakeChatStore.FakeThread realUntouched = new ColgramFakeChatStore.FakeThread();
        realUntouched.id = 1L;
        realUntouched.realUserId = 555001L;
        realUntouched.profileCustomized = false;
        checkEq(Boolean.FALSE, realUntouched.shouldUseSyntheticProfile(), "untouched real user uses native ProfileActivity");

        // Real user with local profile edits -> opens synthetic FakeProfileFragment
        ColgramFakeChatStore.FakeThread realCustom = realUntouched.copy();
        realCustom.profileCustomized = true;
        realCustom.customBio = "Product Lead @ Telegram";
        realCustom.customPhone = "+7 999 123-45-67";
        realCustom.customBirthday = "14 марта 1998";
        realCustom.customChannel = "@durov";
        realCustom.badgeType = ColgramFakeChatStore.BADGE_NONE;
        realCustom.verified = true;
        realCustom.premium = true;
        realCustom.emojiStatusDocId = 5368324170671202286L;
        realCustom.pinnedMsgId = 12L;
        realCustom.muted = true;
        realCustom.pinnedInList = true;
        checkEq(Boolean.TRUE, realCustom.shouldUseSyntheticProfile(), "customized real user uses FakeProfileFragment");
        check(realCustom.hasCustomBio(), "hasCustomBio true");
        check(realCustom.hasCustomPhone(), "hasCustomPhone true");
        check(realCustom.hasCustomBirthday(), "hasCustomBirthday true");
        check(realCustom.hasCustomChannel(), "hasCustomChannel true");

        // Copy preserves all new fields
        ColgramFakeChatStore.FakeThread cloned = realCustom.copy();
        checkEq("Product Lead @ Telegram", cloned.customBio, "copy customBio");
        checkEq("+7 999 123-45-67", cloned.customPhone, "copy customPhone");
        checkEq("14 марта 1998", cloned.customBirthday, "copy customBirthday");
        checkEq("@durov", cloned.customChannel, "copy customChannel");
        checkEq(5368324170671202286L, cloned.emojiStatusDocId, "copy emojiStatusDocId");
        checkEq(12L, cloned.pinnedMsgId, "copy pinnedMsgId");
        checkEq(Boolean.TRUE, cloned.muted, "copy muted");
        checkEq(Boolean.TRUE, cloned.pinnedInList, "copy pinnedInList");
        checkEq(Boolean.TRUE, cloned.profileCustomized, "copy profileCustomized");

        // Custom synthetic contact (realUserId == 0) always uses synthetic profile
        ColgramFakeChatStore.FakeThread synth = new ColgramFakeChatStore.FakeThread();
        synth.id = 2L;
        synth.realUserId = 0L;
        synth.profileCustomized = false;
        checkEq(Boolean.TRUE, synth.shouldUseSyntheticProfile(), "synthetic contact always uses FakeProfileFragment");
    }

    private static void testAutoReplySpecAndUnreadKind() {
        ColgramFakeChatStore.AutoReplySpec textSpec = ColgramFakeChatStore.AutoReplySpec.ofText(5, "Привет, уже выхожу!");
        checkEq(5, textSpec.delaySec, "text auto-reply delay");
        checkEq(ColgramFakeChatStore.STATUS_TYPING, textSpec.activityMode, "text auto-reply typing mode");
        check(!textSpec.isVoice(), "text auto-reply not voice");
        check(textSpec.isValid(), "text auto-reply valid");
        check(textSpec.playSound, "text auto-reply plays sound");

        ColgramFakeChatStore.AutoReplySpec clampedLow = ColgramFakeChatStore.AutoReplySpec.ofText(-4, "ok");
        checkEq(1, clampedLow.delaySec, "delay clamped to min 1s");
        ColgramFakeChatStore.AutoReplySpec clampedHigh = ColgramFakeChatStore.AutoReplySpec.ofText(999, "ok");
        checkEq(60, clampedHigh.delaySec, "delay clamped to max 60s");

        ColgramFakeChatStore.AutoReplySpec emptyText = ColgramFakeChatStore.AutoReplySpec.ofText(3, "   ");
        check(!emptyText.isValid(), "blank text auto-reply invalid");

        ColgramFakeChatStore.AutoReplySpec voiceSpec = ColgramFakeChatStore.AutoReplySpec.ofVoice(10, 14);
        checkEq(10, voiceSpec.delaySec, "voice auto-reply delay");
        checkEq(ColgramFakeChatStore.STATUS_RECORDING_VOICE, voiceSpec.activityMode, "voice recording mode");
        check(voiceSpec.isVoice(), "voice auto-reply isVoice");
        check(voiceSpec.isValid(), "voice auto-reply valid");
        checkEq(14, voiceSpec.voiceDurationSec, "voice duration");

        checkEq(ColgramFakeChatStore.STATUS_TYPING,
                ColgramFakeChatStore.AutoReplySpec.normalizeActivityMode("other"),
                "unknown activity falls back to typing");

        // Unread divider kind
        checkEq(ColgramFakeChatStore.KIND_UNREAD_DIVIDER,
                ColgramFakeChatStore.normalizeMsgKind("unread_divider"),
                "unread_divider normalized");
        ColgramFakeChatStore.FakeMessage unreadMsg = new ColgramFakeChatStore.FakeMessage();
        unreadMsg.msgKind = ColgramFakeChatStore.KIND_UNREAD_DIVIDER;
        unreadMsg.text = "";
        checkEq("Непрочитанные сообщения",
                ColgramFakeChatStore.formatMessagePreview(unreadMsg),
                "unread divider default preview");
    }

    private static void testSchemaMigrationSql() {
        checkEq(3, ColgramFakeChatStore.DB_VERSION, "DB_VERSION bumped to 3");

        // Simulating a v1 database with only original 13 columns
        Set<String> v1Cols = new HashSet<>(Arrays.asList(
                "id", "account", "real_user_id", "custom_name", "custom_username", "custom_avatar_path",
                "verified", "premium", "emoji_status_doc_id", "status_mode", "status_custom_text",
                "draft_text", "updated_at"
        ));
        List<String> alters = ColgramFakeChatStore.getSchemaUpgradeStatements(v1Cols);
        checkEq(13, alters.size(), "v1 -> v3 emits exactly 13 ALTER TABLE statements");

        // Simulating a v2 database without peer_type, real_dialog_id, member_count (fake_threads)
        // and without sender_user_id, sender_name, views_count (fake_messages)
        Set<String> v2Cols = new HashSet<>(v1Cols);
        v2Cols.addAll(Arrays.asList(
                "custom_bio", "custom_phone", "pinned_msg_id", "muted",
                "pinned_in_list", "unread_count", "profile_customized",
                "custom_birthday", "custom_channel", "badge_type"
        ));
        checkEq(3, ColgramFakeChatStore.getSchemaUpgradeStatements(v2Cols).size(),
                "v2 -> v3 emits exactly 3 thread ALTER TABLE statements");

        // Applying all v3 thread columns -> 0 ALTER TABLE statements (strictly idempotent!)
        Set<String> v3Cols = new HashSet<>(v2Cols);
        v3Cols.addAll(Arrays.asList("peer_type", "real_dialog_id", "member_count"));
        checkEq(0, ColgramFakeChatStore.getSchemaUpgradeStatements(v3Cols).size(),
                "v3 thread schema requires 0 ALTER TABLE statements");

        // Simulating v2 fake_messages without v3 group/channel columns
        Set<String> v2MsgCols = new HashSet<>(Arrays.asList("id", "thread_id", "text", "date_sec"));
        checkEq(3, ColgramFakeChatStore.getMessageSchemaUpgradeStatements(v2MsgCols).size(),
                "v2 -> v3 fake_messages emits exactly 3 ALTER TABLE statements");
        v2MsgCols.addAll(Arrays.asList("sender_user_id", "sender_name", "views_count"));
        checkEq(0, ColgramFakeChatStore.getMessageSchemaUpgradeStatements(v2MsgCols).size(),
                "v3 fake_messages schema requires 0 ALTER TABLE statements");

        // Verify DbHelper table/index separation and strict upgrade ordering (v1 -> v3 AND v2 -> v3):
        // CREATE TABLE -> ALTER TABLE missing columns -> backfill/drop -> CREATE INDEX AFTER columns exist!
        List<String> createTables = ColgramFakeChatStore.getCreateTableStatements();
        checkEq(3, createTables.size(), "3 CREATE TABLE statements");
        for (String sql : createTables) {
            check(sql.startsWith("CREATE TABLE IF NOT EXISTS "), "createTables must only create tables: " + sql);
            check(!sql.contains("CREATE INDEX"), "createTables must not create indexes");
        }
        List<String> createIndexes = ColgramFakeChatStore.getCreateIndexStatements();
        checkEq(4, createIndexes.size(), "4 CREATE INDEX statements");
        for (String sql : createIndexes) {
            check(sql.startsWith("CREATE INDEX IF NOT EXISTS "), "createIndexes must only create indexes: " + sql);
        }

        verifyUpgradePlanOrder("v1->v3", v1Cols, new HashSet<>(Arrays.asList("id", "thread_id", "sort_order", "text", "date_sec")));
        verifyUpgradePlanOrder("v2->v3", v2Cols, new HashSet<>(Arrays.asList("id", "thread_id", "sort_order", "text", "date_sec")));

        // Group / Channel dialog routing helpers
        ColgramFakeChatStore.FakeThread grp = new ColgramFakeChatStore.FakeThread();
        grp.peerType = ColgramFakeChatStore.PEER_TYPE_GROUP;
        grp.realDialogId = -100123456L;
        grp.memberCount = 85;
        check(grp.isGroup() && grp.isChatDialog() && !grp.isChannel(), "group flags");
        checkEq(100123456L, grp.resolveRealChatId(), "resolveRealChatId for negative dialog");

        ColgramFakeChatStore.FakeThread ch = new ColgramFakeChatStore.FakeThread();
        ch.peerType = ColgramFakeChatStore.PEER_TYPE_CHANNEL;
        ch.realDialogId = -100999888L;
        check(ch.isChannel() && ch.isChatDialog() && !ch.isGroup(), "channel flags");

        // CG32 DPI bypass cold-start acceleration contracts
        checkEq(1800, ColgramDpiBypass.L3_CELLULAR_SYN_PROBE_TIMEOUT_MS,
                "cellular SYN probe timeout raised to 1800ms to prevent 4G/4.5G RRC false positives");
        long nowWall = 1_700_000_000_000L;
        ColgramDpiBypass.setCellularStrictL3HintAtForTest(nowWall - 10_000L);
        check(ColgramDpiBypass.hasRecentPersistedStrictL3HintAt(nowWall), "recent L3 hint active within 2h");
        check(!ColgramDpiBypass.hasRecentPersistedStrictL3HintAt(nowWall + ColgramDpiBypass.L3_PERSISTED_HINT_TTL_MS + 1L),
                "stale L3 hint expires after 2h");
        ColgramDpiBypass.onDirectLayer1Success();
        check(!ColgramDpiBypass.hasRecentPersistedStrictL3HintAt(nowWall), "direct Layer-1 success clears L3 hint");
    }

    private static void testBackupJsonExportAndParseRoundTrip() {
        ColgramFakeChatStore.FakeThread t = new ColgramFakeChatStore.FakeThread();
        t.id = 7L;
        t.realUserId = 0L;
        t.customName = "Павел Дуров";
        t.customUsername = "durov";
        t.customBio = "Founder of Telegram\nLine 2 \"quoted\"";
        t.customPhone = "+888 0123 4567";
        t.customBirthday = "10 октября 1984";
        t.customChannel = "@durov";
        t.badgeType = ColgramFakeChatStore.BADGE_NONE;
        t.verified = true;
        t.premium = true;
        t.emojiStatusDocId = 5440621591387980068L;
        t.statusMode = ColgramFakeChatStore.STATUS_RECORDING_VIDEO;
        t.statusCustomText = "был(а) сегодня в 12:00";
        t.pinnedMsgId = 101L;
        t.muted = true;
        t.pinnedInList = true;
        t.profileCustomized = true;

        List<ColgramFakeChatStore.FakeMessage> msgs = new ArrayList<>();

        ColgramFakeChatStore.FakeMessage m1 = new ColgramFakeChatStore.FakeMessage();
        m1.id = 101L;
        m1.threadId = 7L;
        m1.isOut = true;
        m1.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        m1.text = "Привет! Смотри ссылку";
        m1.dateSec = 1730000100;
        m1.editDateSec = 1730000120;
        m1.readState = ColgramFakeChatStore.READ_SENT;
        m1.fwdFromName = "Alex";
        m1.setEntities(Arrays.asList(
                new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_BOLD, 0, 7),
                ColgramFakeChatStore.FakeEntity.textUrl(14, 6, "https://telegram.org")
        ));
        m1.setReactions(Arrays.asList(
                ColgramFakeChatStore.FakeReaction.unicode("\u2764\uFE0F", 2, true),
                ColgramFakeChatStore.FakeReaction.customEmoji(5368324170671202286L, 1, true)
        ));
        msgs.add(m1);

        ColgramFakeChatStore.FakeMessage m2 = new ColgramFakeChatStore.FakeMessage();
        m2.id = 102L;
        m2.threadId = 7L;
        m2.isOut = false;
        m2.msgKind = ColgramFakeChatStore.KIND_SERVICE_CALL;
        m2.serviceType = ColgramFakeChatStore.SERVICE_CALL_INCOMING;
        m2.mediaDuration = 245;
        m2.dateSec = 1730000200;
        Map<String, String> sm = new LinkedHashMap<>();
        sm.put("kind", "video");
        m2.setServiceMeta(sm);
        msgs.add(m2);

        ColgramFakeChatStore.FakeMessage m3 = new ColgramFakeChatStore.FakeMessage();
        m3.id = 103L;
        m3.threadId = 7L;
        m3.isOut = false;
        m3.msgKind = ColgramFakeChatStore.KIND_UNREAD_DIVIDER;
        m3.serviceType = ColgramFakeChatStore.SERVICE_UNREAD;
        m3.text = "Непрочитанные сообщения";
        m3.dateSec = 1730000250;
        msgs.add(m3);

        ColgramFakeChatStore.FakeMessage m4 = new ColgramFakeChatStore.FakeMessage();
        m4.id = 104L;
        m4.threadId = 7L;
        m4.isOut = false;
        m4.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        m4.replyToMsgId = 101L;
        m4.mediaType = ColgramFakeChatStore.MEDIA_STICKER;
        m4.tlDocBlob = new byte[]{10, 20, 30, 40, 50};
        m4.dateSec = 1730000300;
        msgs.add(m4);

        String json = ColgramFakeChatStore.exportThreadToJson(t, msgs);
        check(json.startsWith("{\"schema\":3,"), "export JSON starts with schema 3");

        ColgramFakeChatStore.ThreadBackupBundle restored = ColgramFakeChatStore.parseThreadBackupJson(json);
        check(restored != null && restored.thread != null, "backup JSON parsed cleanly");
        checkEq(3, restored.schemaVersion, "schemaVersion round-trip");
        checkEq("Павел Дуров", restored.thread.customName, "thread name round-trip");
        checkEq("durov", restored.thread.customUsername, "thread username round-trip");
        checkEq("Founder of Telegram\nLine 2 \"quoted\"", restored.thread.customBio, "thread bio round-trip");
        checkEq("+888 0123 4567", restored.thread.customPhone, "thread phone round-trip");
        checkEq("10 октября 1984", restored.thread.customBirthday, "thread birthday round-trip");
        checkEq("@durov", restored.thread.customChannel, "thread channel round-trip");
        checkEq(Boolean.TRUE, restored.thread.verified, "thread verified round-trip");
        checkEq(Boolean.TRUE, restored.thread.premium, "thread premium round-trip");
        checkEq(5440621591387980068L, restored.thread.emojiStatusDocId, "thread emojiStatus round-trip");
        checkEq(ColgramFakeChatStore.STATUS_RECORDING_VIDEO, restored.thread.statusMode, "thread statusMode round-trip");
        checkEq(101L, restored.thread.pinnedMsgId, "thread pinnedMsgId round-trip");
        checkEq(Boolean.TRUE, restored.thread.muted, "thread muted round-trip");
        checkEq(Boolean.TRUE, restored.thread.pinnedInList, "thread pinnedInList round-trip");

        checkEq(4, restored.messages.size(), "all 4 messages round-tripped");
        ColgramFakeChatStore.FakeMessage rm1 = restored.messages.get(0);
        checkEq("Привет! Смотри ссылку", rm1.text, "m1 text");
        checkEq(1730000120, rm1.editDateSec, "m1 editDateSec");
        checkEq(ColgramFakeChatStore.READ_SENT, rm1.readState, "m1 readState");
        checkEq("Alex", rm1.fwdFromName, "m1 fwdFromName");
        checkEq(2, rm1.getEntities().size(), "m1 entities count");
        checkEq("https://telegram.org", rm1.getEntities().get(1).url, "m1 text_url");
        checkEq(2, rm1.getReactions().size(), "m1 reactions count");
        checkEq(5368324170671202286L, rm1.getReactions().get(1).documentId, "m1 custom emoji reaction");

        ColgramFakeChatStore.FakeMessage rm2 = restored.messages.get(1);
        checkEq(ColgramFakeChatStore.KIND_SERVICE_CALL, rm2.msgKind, "m2 call kind");
        checkEq(245, rm2.mediaDuration, "m2 call duration");
        checkEq("video", rm2.getServiceMeta().get("kind"), "m2 serviceMeta");

        ColgramFakeChatStore.FakeMessage rm3 = restored.messages.get(2);
        checkEq(ColgramFakeChatStore.KIND_UNREAD_DIVIDER, rm3.msgKind, "m3 unread divider kind");

        ColgramFakeChatStore.FakeMessage rm4 = restored.messages.get(3);
        checkEq(101L, rm4.replyToMsgId, "m4 replyToMsgId");
        check(Arrays.equals(new byte[]{10, 20, 30, 40, 50}, rm4.tlDocBlob), "m4 tlDocBlob base64 round-trip");

        // Malformed JSON safely returns null
        check(ColgramFakeChatStore.parseThreadBackupJson("{broken") == null, "broken json returns null");
        check(ColgramFakeChatStore.parseThreadBackupJson("{}") == null, "missing thread returns null");
    }

    private static void testChronologicalSortOrderAndReplyQuoteMeta() {
        ColgramFakeChatStore.FakeMessage mLate = new ColgramFakeChatStore.FakeMessage();
        mLate.id = 10L;
        mLate.dateSec = 1730002000;
        mLate.sortOrder = 1L;
        mLate.text = "Later message";

        ColgramFakeChatStore.FakeMessage mBackdated = new ColgramFakeChatStore.FakeMessage();
        mBackdated.id = 11L;
        mBackdated.dateSec = 1730001000;
        mBackdated.sortOrder = 2L;
        mBackdated.text = "Backdated earlier message";

        ColgramFakeChatStore.FakeMessage mSameSec = new ColgramFakeChatStore.FakeMessage();
        mSameSec.id = 12L;
        mSameSec.dateSec = 1730002000;
        mSameSec.sortOrder = 3L;
        mSameSec.replyToMsgId = 11L;
        mSameSec.setReplyQuoteText("earlier message");
        mSameSec.setReplyDeletedFallbackName("Алиса");

        List<ColgramFakeChatStore.FakeMessage> list = new ArrayList<>(Arrays.asList(mLate, mBackdated, mSameSec));
        check(ColgramFakeChatStore.normalizeChronologicalSortOrders(list), "backdated list requires resequencing");
        checkEq(11L, list.get(0).id, "backdated message sorted first");
        checkEq(1L, list.get(0).sortOrder, "first sortOrder normalized to 1");
        checkEq(10L, list.get(1).id, "earlier sortOrder within same second kept before tie");
        checkEq(2L, list.get(1).sortOrder, "second sortOrder normalized to 2");
        checkEq(12L, list.get(2).id, "third message last");
        checkEq(3L, list.get(2).sortOrder, "third sortOrder normalized to 3");
        check(!ColgramFakeChatStore.normalizeChronologicalSortOrders(list), "second pass is idempotent");

        // Quote & deleted-target fallback metadata survive copy + JSON export/import cleanly with DB_VERSION=3
        checkEq("earlier message", mSameSec.getReplyQuoteText(), "reply quote stored in serviceMeta");
        checkEq("Алиса", mSameSec.getReplyDeletedFallbackName(), "deleted fallback author stored in serviceMeta");
        ColgramFakeChatStore.FakeMessage copied = mSameSec.copy();
        checkEq("earlier message", copied.getReplyQuoteText(), "reply quote preserved across copy()");
        checkEq("Алиса", copied.getReplyDeletedFallbackName(), "deleted fallback preserved across copy()");

        ColgramFakeChatStore.FakeThread t = new ColgramFakeChatStore.FakeThread();
        t.id = 9L;
        t.customName = "Group Test";
        String json = ColgramFakeChatStore.exportThreadToJson(t, list);
        ColgramFakeChatStore.ThreadBackupBundle restored = ColgramFakeChatStore.parseThreadBackupJson(json);
        check(restored != null && restored.messages.size() == 3, "chronological + quote bundle parsed");
        checkEq("earlier message", restored.messages.get(2).getReplyQuoteText(), "reply quote JSON round-trip");
        checkEq("Алиса", restored.messages.get(2).getReplyDeletedFallbackName(), "deleted fallback JSON round-trip");

        mSameSec.setReplyQuoteText("");
        checkEq("", mSameSec.getReplyQuoteText(), "blank quote clears metadata");
    }

    private static void verifyUpgradePlanOrder(String label, Set<String> startThreadCols, Set<String> startMsgCols) {
        Set<String> simThreads = new HashSet<>(startThreadCols);
        Set<String> simMsgs = new HashSet<>(startMsgCols);
        List<String> plan = ColgramFakeChatStore.buildSchemaUpgradePlan(simThreads, simMsgs);
        boolean seenIndex = false;
        int indexesVerified = 0;
        for (String stmt : plan) {
            if (stmt.startsWith("ALTER TABLE fake_threads ADD COLUMN ")) {
                check(!seenIndex, label + ": thread ALTER TABLE must run BEFORE CREATE INDEX");
                String rest = stmt.substring("ALTER TABLE fake_threads ADD COLUMN ".length());
                String col = rest.split("\\s+")[0].toLowerCase(java.util.Locale.US);
                simThreads.add(col);
            } else if (stmt.startsWith("ALTER TABLE fake_messages ADD COLUMN ")) {
                check(!seenIndex, label + ": message ALTER TABLE must run BEFORE CREATE INDEX");
                String rest = stmt.substring("ALTER TABLE fake_messages ADD COLUMN ".length());
                String col = rest.split("\\s+")[0].toLowerCase(java.util.Locale.US);
                simMsgs.add(col);
            } else if (stmt.startsWith("UPDATE fake_threads SET real_dialog_id")) {
                check(!seenIndex, label + ": backfill UPDATE must run BEFORE CREATE INDEX");
                check(simThreads.contains("real_dialog_id"), label + ": real_dialog_id must exist before backfill");
                check(simThreads.contains("real_user_id"), label + ": real_user_id must exist before backfill");
            } else if (stmt.startsWith("CREATE INDEX IF NOT EXISTS ")) {
                seenIndex = true;
                indexesVerified++;
                if (stmt.contains("idx_fake_threads_acc_updated")) {
                    check(simThreads.contains("account")
                            && simThreads.contains("pinned_in_list")
                            && simThreads.contains("updated_at"),
                            label + ": pinned_in_list/updated_at must exist BEFORE idx_fake_threads_acc_updated");
                } else if (stmt.contains("idx_fake_threads_acc_dialog")) {
                    check(simThreads.contains("account")
                            && simThreads.contains("real_dialog_id"),
                            label + ": real_dialog_id must exist BEFORE idx_fake_threads_acc_dialog");
                } else if (stmt.contains("idx_fake_threads_acc_real")) {
                    check(simThreads.contains("account")
                            && simThreads.contains("real_user_id"),
                            label + ": real_user_id must exist BEFORE idx_fake_threads_acc_real");
                } else if (stmt.contains("idx_fake_messages_thread_order")) {
                    check(simMsgs.contains("thread_id")
                            && simMsgs.contains("sort_order")
                            && simMsgs.contains("id"),
                            label + ": fake_messages columns must exist BEFORE idx_fake_messages_thread_order");
                }
            }
        }
        checkEq(4, indexesVerified, label + ": all 4 indexes verified after column migrations");
    }

    private static String readUtf8(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        }
    }

    private static void testCg30SourceContracts() throws IOException {
        File repoRoot = new File(".").getCanonicalFile();
        String storeSrc = readUtf8(new File(repoRoot, "colgram-core/src/main/java/org/colgram/core/ColgramFakeChatStore.java"));
        String chatSrc = readUtf8(new File(repoRoot, "scripts/templates/ColgramFakeChatActivity.java"));
        String listSrc = readUtf8(new File(repoRoot, "scripts/templates/ColgramFakeChatListActivity.java"));
        String patchSrc = readUtf8(new File(repoRoot, "scripts/cg28_fake_chat_patches.py"));

        // DbHelper safe upgrade order & crash guards
        int upgIdx = storeSrc.indexOf("public void onUpgrade(SQLiteDatabase db");
        check(upgIdx > 0, "DbHelper.onUpgrade present");
        String upgBody = storeSrc.substring(upgIdx, storeSrc.indexOf("@Override", upgIdx + 20));
        int tPos = upgBody.indexOf("ensureTablesCreated(db)");
        int cPos = upgBody.indexOf("ensureAllColumnsPresent(db)");
        int iPos = upgBody.indexOf("ensureIndexesCreated(db)");
        check(tPos >= 0 && cPos > tPos && iPos > cPos, "onUpgrade runs ensureTablesCreated -> ensureAllColumnsPresent -> ensureIndexesCreated");
        check(!upgBody.contains("onCreate(db)"), "onUpgrade must NEVER call onCreate(db) before ALTER TABLE");
        check(storeSrc.contains("public void onDowngrade(SQLiteDatabase db"), "DbHelper overrides onDowngrade safely");
        check(storeSrc.contains("public void onOpen(SQLiteDatabase db)"), "DbHelper overrides onOpen for self-healing");

        // Stealth UI + Native Call + Native Pinned Banner + Unread Divider + Swipe-to-Reply + Auto-Reply + FakeProfileFragment
        check(chatSrc.contains("directorBarVisible = false;"), "Chat permanently locks zero-canvas-bar stealth");
        check(!chatSrc.contains("directorBarScroll"), "Chat has zero on-canvas directorBarScroll");
        check(!chatSrc.contains("dirKolitiTipPill"), "Chat has zero on-canvas dirKolitiTipPill");
        check(chatSrc.contains("R.drawable.msg_calls"), "Chat has native Call button in ActionBar");
        check(chatSrc.contains("R.drawable.input_mic"), "Chat composer switches to native Mic icon when empty");
        check(chatSrc.contains("R.drawable.send_plane_24"), "Chat composer uses native Send icon");
        check(chatSrc.contains("showStealthDirectorPopup("), "Long-press Send opens Stealth Director popup");
        check(chatSrc.contains("showAutoReplySchedulerSheet("), "Auto-reply scheduler present");
        check(chatSrc.contains("showFakeCallPreviewSheet("), "Local Fake Call preview sheet present");
        check(chatSrc.contains("class FakeProfileFragment extends BaseFragment"), "1:1 FakeProfileFragment present");
        check(chatSrc.contains("ChatUnreadCell"), "Native ChatUnreadCell unread divider supported");
        check(!chatSrc.contains("ItemTouchHelper"), "AndroidX ItemTouchHelper removed in favor of bounded FakeChatListView");
        check(chatSrc.contains("class FakeChatListView extends RecyclerListView"), "Bounded FakeChatListView swipe-to-reply + gradient draw present");
        check(chatSrc.contains("SpringAnimation"), "SpringAnimation snap-back present");
        check(chatSrc.contains("cell.setSlidingOffset(0f);") && chatSrc.contains("cell.setTranslationX(0f);"), "Defensive swipe offset reset in onBindViewHolder");
        check(chatSrc.contains("buildDeletedReplyStub("), "Deleted-target reply stub present");
        check(chatSrc.contains("resolveReplyAuthorTitle("), "Group reply banner sender resolution present");
        check(chatSrc.contains("BlurredBackgroundSourceRenderNode"), "Liquid glass RenderNode blur present");
        check(chatSrc.contains("chatAdapter.setHasStableIds(true)"), "ChatAdapter enables stable IDs");
        check(chatSrc.contains("cell.replyImageReceiver.setImage("), "Local reply photo thumbnail bound to replyImageReceiver");
        check(chatSrc.contains("RoundStatusDrawable"), "Recording video status drawable supported");
        check(chatSrc.contains("SendingFileDrawable"), "Uploading photo status drawable supported");
        check(chatSrc.contains("ChoosingStickerStatusDrawable"), "Choosing sticker status drawable supported");
        check(chatSrc.contains("R.raw.sound_in"), "Authentic incoming pop sound supported");
        // CG33 crash & isolation & rendering fixes
        check(chatSrc.contains("mo.viewsReloaded = true"), "Chat sets mo.viewsReloaded = true");
        check(chatSrc.contains("protected Drawable getNewDrawable()"), "Chat overrides getNewDrawable()");
        check(chatSrc.contains("protected boolean getNewDrawableMotion()"), "Chat overrides getNewDrawableMotion()");
        check(chatSrc.contains("cell.isChat"), "Chat sets cell.isChat for groups/channels");
        check(chatSrc.contains("getStorageQueue()"), "Chat queries MessagesStorage via storageQueue");
        check(chatSrc.contains("src.media instanceof TLRPC.TL_messageMediaPhoto && src.media.photo != null"), "Chat null-checks src.media.photo");
        check(chatSrc.contains("SELECT data, mid, date, read_state, send_state FROM messages_v2"), "Chat imports read_state/send_state/mid/date");
        check(chatSrc.contains("MessageObject.setUnreadFlags("), "Chat applies MessageObject.setUnreadFlags");
        check(chatSrc.contains("ChatObject.isMegagroup(realChat)"), "Chat supports TL_peerChannel for real megagroups");
        check(chatSrc.contains("mo.customAvatarDrawable"), "Chat sets customAvatarDrawable for synthetic group senders");

        // ListActivity hub features
        check(listSrc.contains("CHK_STEALTH_MODE"), "ListActivity exposes Stealth Mode toggle");
        check(listSrc.contains("showEmojiStatusPickerSheet("), "Custom Emoji Status picker present");
        check(listSrc.contains("exportThreadJsonAsync("), "JSON export present");
        check(listSrc.contains("openImportJsonSheet("), "JSON import present");
        check(listSrc.contains("false, false, false, \"Импортировать\""), "Import JSON sheet uses multiline clear text");
        check(listSrc.contains("DialogObject.isEncryptedDialog("), "ListActivity handles encrypted dialogs cleanly");

        // ProfileActivity patch hooks
        check(patchSrc.contains("colgram_open_fake_chat = 199"), "ProfileActivity menu constant 199 present");
        check(patchSrc.contains("// colgram-fake-chat-profile-menu"), "ProfileActivity 3-dot stealth-gated shortcut present");
        check(patchSrc.contains("// colgram-fake-chat-profile-chat-menu"), "ProfileActivity group/channel 3-dot shortcut present");
        check(patchSrc.contains("// colgram-fake-chat-profile-return"), "ProfileActivity seamless return to FakeChat present");
        check(patchSrc.contains("colgramFromFakeChat"), "ProfileActivity hides FakeChat item when entered from FakeChat");
    }

    public static void main(String[] args) throws Exception {
        testStealthAndStudioPrefDefaults();
        testAll10StatusesAndBadges();
        testSyntheticProfileFieldsAndRouting();
        testAutoReplySpecAndUnreadKind();
        testSchemaMigrationSql();
        testBackupJsonExportAndParseRoundTrip();
        testChronologicalSortOrderAndReplyQuoteMeta();
        testCg30SourceContracts();
        System.out.println("ColgramCg30FakeChatTest PASSED (" + checks + " checks)");
    }
}

package org.colgram.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CG28 Track 5 pure-JVM unit & contract tests for Local Fake Chat / Sandbox Dialogue Studio:
 * 1. All 12 FakeEntity types JSON serialization/deserialization round-trip (zero org.json)
 * 2. FakeReaction (Unicode + TG Premium custom emoji) JSON round-trip
 * 3. Service metadata JSON round-trip with Unicode & JSON escape edge cases
 * 4. FakeThread / FakeMessage model contracts, deep copy, status normalization & previews
 * 5. Trap #1: Negative synthetic message ID & outgoing checkmark states (sending/1-tick/2-ticks/error)
 * 6. Trap #2: Synthetic peer ID avoids self-DM Saved Messages collision
 * 7. Waveform ColgramBase64 round-trip & 63-byte synthetic waveform generator
 * 8. Source-level isolation & Telegram 12.10.6 invariant checks across Store + both UI templates
 */
public final class ColgramCg28FakeChatTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg28FakeChatTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg28FakeChatTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void testAll12EntityTypesRoundTrip() {
        checkEq(12, ColgramFakeChatStore.SUPPORTED_ENTITY_TYPES.size(), "must support all 12 entity types");

        List<ColgramFakeChatStore.FakeEntity> input = new ArrayList<>();
        input.add(new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_BOLD, 0, 4));
        input.add(new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_ITALIC, 5, 6));
        input.add(new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_UNDERLINE, 12, 3));
        input.add(new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_STRIKE, 16, 4));
        input.add(new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_SPOILER, 21, 7));
        input.add(new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_CODE, 29, 5));
        input.add(ColgramFakeChatStore.FakeEntity.pre(35, 18, "java"));
        input.add(ColgramFakeChatStore.FakeEntity.blockquote(54, 22, true));
        input.add(ColgramFakeChatStore.FakeEntity.textUrl(77, 9, "https://example.org/?a=1&b=\"q\"\\x"));
        input.add(new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_MENTION, 87, 8));
        input.add(ColgramFakeChatStore.FakeEntity.mentionName(96, 6, 777000123L));
        input.add(ColgramFakeChatStore.FakeEntity.customEmoji(103, 2, 5368324170671202286L));

        String json = ColgramFakeChatStore.serializeEntities(input);
        check(json.startsWith("[") && json.endsWith("]"), "entities json must be array");
        check(json.contains("5368324170671202286"), "custom_emoji documentId must serialize");

        List<ColgramFakeChatStore.FakeEntity> restored = ColgramFakeChatStore.deserializeEntities(json);
        checkEq(12, restored.size(), "all 12 entities must round-trip");

        checkEq(ColgramFakeChatStore.ENT_BOLD, restored.get(0).type, "ent 0 type");
        checkEq(0, restored.get(0).offset, "ent 0 offset");
        checkEq(4, restored.get(0).length, "ent 0 length");

        checkEq(ColgramFakeChatStore.ENT_PRE, restored.get(6).type, "pre type");
        checkEq("java", restored.get(6).language, "pre language");

        checkEq(ColgramFakeChatStore.ENT_BLOCKQUOTE, restored.get(7).type, "blockquote type");
        checkEq(Boolean.TRUE, restored.get(7).collapsed, "blockquote collapsed");

        checkEq(ColgramFakeChatStore.ENT_TEXT_URL, restored.get(8).type, "text_url type");
        checkEq("https://example.org/?a=1&b=\"q\"\\x", restored.get(8).url, "text_url escaped url");

        checkEq(ColgramFakeChatStore.ENT_MENTION_NAME, restored.get(10).type, "mention_name type");
        checkEq(777000123L, restored.get(10).userId, "mention_name userId");

        checkEq(ColgramFakeChatStore.ENT_CUSTOM_EMOJI, restored.get(11).type, "custom_emoji type");
        checkEq(5368324170671202286L, restored.get(11).documentId, "custom_emoji docId");

        // Malformed / unknown types must be filtered gracefully without throwing
        List<ColgramFakeChatStore.FakeEntity> bad = ColgramFakeChatStore.deserializeEntities(
                "[{\"t\":\"unknown\",\"o\":0,\"l\":5},{\"t\":\"bold\",\"o\":-1,\"l\":2},{\"t\":\"italic\",\"o\":1,\"l\":3}]");
        checkEq(1, bad.size(), "only valid supported entity kept");
        checkEq(ColgramFakeChatStore.ENT_ITALIC, bad.get(0).type, "valid entity kept");
        checkEq(0, ColgramFakeChatStore.deserializeEntities("{broken").size(), "broken json returns empty list");
    }

    private static void testReactionsAndServiceMetaRoundTrip() {
        List<ColgramFakeChatStore.FakeReaction> input = new ArrayList<>();
        ColgramFakeChatStore.FakeReaction r1 = ColgramFakeChatStore.FakeReaction.unicode("\u2764\uFE0F", 3, true);
        r1.chosenOrder = 0;
        ColgramFakeChatStore.FakeReaction r2 = ColgramFakeChatStore.FakeReaction.customEmoji(5440621591387980068L, 1, true);
        r2.chosenOrder = 1;
        ColgramFakeChatStore.FakeReaction r3 = ColgramFakeChatStore.FakeReaction.unicode("\uD83D\uDD25", 2, false);
        input.add(r1);
        input.add(r2);
        input.add(r3);

        String json = ColgramFakeChatStore.serializeReactions(input);
        List<ColgramFakeChatStore.FakeReaction> restored = ColgramFakeChatStore.deserializeReactions(json);
        checkEq(3, restored.size(), "3 reactions round-trip");
        checkEq("\u2764\uFE0F", restored.get(0).emoticon, "unicode reaction emoji");
        checkEq(3, restored.get(0).count, "unicode reaction count");
        checkEq(Boolean.TRUE, restored.get(0).chosen, "unicode reaction chosen");
        check(!restored.get(0).isCustom(), "unicode reaction isCustom=false");

        check(restored.get(1).isCustom(), "custom emoji reaction isCustom=true");
        checkEq(5440621591387980068L, restored.get(1).documentId, "custom emoji reaction docId");
        checkEq(1, restored.get(1).chosenOrder, "custom emoji reaction chosenOrder");

        checkEq(Boolean.FALSE, restored.get(2).chosen, "unchosen reaction");
        checkEq(2, restored.get(2).count, "unchosen count");

        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("reason", "missed");
        meta.put("note", "Линия 1\n\"Цитата\" \\ тест");
        String metaJson = ColgramFakeChatStore.serializeServiceMeta(meta);
        Map<String, String> metaOut = ColgramFakeChatStore.deserializeServiceMeta(metaJson);
        checkEq("missed", metaOut.get("reason"), "meta reason");
        checkEq("Линия 1\n\"Цитата\" \\ тест", metaOut.get("note"), "meta unicode + escapes");
    }

    private static void testNegativeIdAndCheckmarksContract() {
        checkEq(-1, ColgramFakeChatStore.toSyntheticMessageId(1L), "rowId 1 -> -1");
        checkEq(-42, ColgramFakeChatStore.toSyntheticMessageId(42L), "rowId 42 -> -42");
        checkEq(42L, ColgramFakeChatStore.fromSyntheticMessageId(-42), "-42 -> 42L");
        checkEq(0L, ColgramFakeChatStore.fromSyntheticMessageId(15), "positive id -> 0L");
        check(ColgramFakeChatStore.toSyntheticMessageId(0L) < 0, "zero rowId stays negative");
        check(ColgramFakeChatStore.toSyntheticMessageId(Long.MAX_VALUE) < 0, "huge rowId stays negative");

        ColgramFakeChatStore.FakeMessage m = new ColgramFakeChatStore.FakeMessage();
        m.id = 7L;
        m.isOut = true;
        checkEq(-7, m.getSyntheticMsgId(), "synthetic msg id is negative");

        // Sending -> clock (send_state = 1, unread = true)
        m.readState = ColgramFakeChatStore.READ_SENDING;
        checkEq(1, m.getTelegramSendState(), "READ_SENDING -> send_state=1");
        checkEq(Boolean.TRUE, m.isTelegramUnread(), "READ_SENDING -> unread=true");

        // Sent -> 1 tick (send_state = 0, unread = true + id <= 0 short-circuits isOutboxMessageRead!)
        m.readState = ColgramFakeChatStore.READ_SENT;
        checkEq(0, m.getTelegramSendState(), "READ_SENT -> send_state=0");
        checkEq(Boolean.TRUE, m.isTelegramUnread(), "READ_SENT -> unread=true (1 tick)");

        // Read -> 2 ticks (send_state = 0, unread = false)
        m.readState = ColgramFakeChatStore.READ_READ;
        checkEq(0, m.getTelegramSendState(), "READ_READ -> send_state=0");
        checkEq(Boolean.FALSE, m.isTelegramUnread(), "READ_READ -> unread=false (2 ticks)");

        // Error -> red '!' (send_state = 2, unread = true)
        m.readState = ColgramFakeChatStore.READ_ERROR;
        checkEq(2, m.getTelegramSendState(), "READ_ERROR -> send_state=2");
        checkEq(Boolean.TRUE, m.isTelegramUnread(), "READ_ERROR -> unread=true");

        // Incoming message never renders outgoing unread state
        m.isOut = false;
        m.readState = ColgramFakeChatStore.READ_SENT;
        checkEq(Boolean.FALSE, m.isTelegramUnread(), "incoming unread=false");
    }

    private static void testSyntheticPeerAndModels() {
        long selfId = 123456789L;

        // Custom contact -> SYNTHETIC_PEER_BASE + id
        ColgramFakeChatStore.FakeThread custom = new ColgramFakeChatStore.FakeThread();
        custom.id = 5L;
        custom.realUserId = 0L;
        custom.customName = "Анна";
        checkEq(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + 5L,
                custom.resolveSyntheticPeerId(selfId), "custom contact synthetic peer id");
        checkEq("Анна", custom.displayName(), "custom display name");

        // Self-DM -> MUST NOT equal selfId (Trap #2 Saved Messages prevention)
        ColgramFakeChatStore.FakeThread selfThread = new ColgramFakeChatStore.FakeThread();
        selfThread.id = 9L;
        selfThread.realUserId = selfId;
        long resolvedSelf = selfThread.resolveSyntheticPeerId(selfId);
        check(resolvedSelf != selfId, "self-DM must not collide with selfUserId");
        checkEq(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + 9L, resolvedSelf, "self-DM uses synthetic peer");

        // Real peer -> preserves realUserId
        ColgramFakeChatStore.FakeThread realPeer = new ColgramFakeChatStore.FakeThread();
        realPeer.id = 11L;
        realPeer.realUserId = 987654321L;
        checkEq(987654321L, realPeer.resolveSyntheticPeerId(selfId), "real peer keeps realUserId");

        // Deep copy isolation of FakeMessage.tlDocBlob
        ColgramFakeChatStore.FakeMessage orig = new ColgramFakeChatStore.FakeMessage();
        orig.id = 3L;
        orig.tlDocBlob = new byte[]{1, 2, 3, 4};
        ColgramFakeChatStore.FakeMessage cloned = orig.copy();
        cloned.tlDocBlob[0] = 99;
        checkEq((byte) 1, orig.tlDocBlob[0], "tlDocBlob copy must be deep");

        // Waveform ColgramBase64 round-trip + synthetic 63-byte waveform
        byte[] wf = ColgramFakeChatStore.generateSyntheticWaveform(15, 42L);
        checkEq(63, wf.length, "synthetic waveform must be 63 bytes");
        String b64 = ColgramFakeChatStore.encodeWaveform(wf);
        check(!b64.isEmpty(), "encoded waveform non-empty");
        byte[] decoded = ColgramFakeChatStore.decodeWaveform(b64);
        check(Arrays.equals(wf, decoded), "waveform base64 round-trip matches byte-for-byte");

        // Previews
        ColgramFakeChatStore.FakeMessage voice = new ColgramFakeChatStore.FakeMessage();
        voice.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
        voice.mediaDuration = 65;
        checkEq("Голосовое (1:05)", ColgramFakeChatStore.formatMessagePreview(voice), "voice preview");

        ColgramFakeChatStore.FakeMessage call = new ColgramFakeChatStore.FakeMessage();
        call.msgKind = ColgramFakeChatStore.KIND_SERVICE_CALL;
        call.serviceType = ColgramFakeChatStore.SERVICE_CALL_MISSED;
        checkEq("Пропущенный звонок", ColgramFakeChatStore.formatMessagePreview(call), "missed call preview");

        // Thread count without Android Context is safe and returns 0
        checkEq(0, ColgramFakeChatStore.getThreadCount(null, 0), "null context thread count returns 0");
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

    private static String stripComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        for (int i = 0; i < n; ) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                i += 2;
                while (i < n && src.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) i++;
                i = Math.min(n, i + 2);
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static void testSourceIsolationAndInvariants() throws IOException {
        File repoRoot = new File(".").getCanonicalFile();
        File storeFile = new File(repoRoot, "colgram-core/src/main/java/org/colgram/core/ColgramFakeChatStore.java");
        File listFile = new File(repoRoot, "scripts/templates/ColgramFakeChatListActivity.java");
        File chatFile = new File(repoRoot, "scripts/templates/ColgramFakeChatActivity.java");
        File patchFile = new File(repoRoot, "scripts/cg28_fake_chat_patches.py");

        check(storeFile.isFile(), "ColgramFakeChatStore.java exists");
        check(listFile.isFile(), "ColgramFakeChatListActivity.java exists");
        check(chatFile.isFile(), "ColgramFakeChatActivity.java exists");
        check(patchFile.isFile(), "cg28_fake_chat_patches.py exists");

        String storeCode = stripComments(readUtf8(storeFile));
        check(!storeCode.contains("org.json"), "Store must have zero org.json refs");
        check(!storeCode.contains("java.util.Base64"), "Store must not use java.util.Base64");
        check(!storeCode.contains("android.util.Base64"), "Store must not use android.util.Base64");
        check(!storeCode.contains("java.net."), "Store must have zero java.net refs");
        check(!storeCode.contains("org.telegram."), "Store must have zero Telegram imports");
        check(!storeCode.contains("cache4.db"), "Store must never reference cache4.db");
        check(storeCode.contains("ColgramBase64.encodeToString"), "Store uses ColgramBase64.encodeToString");
        check(storeCode.contains("ColgramBase64.decode"), "Store uses ColgramBase64.decode");
        check(storeCode.contains("public static int getThreadCount(Context ctx, int account)"), "getThreadCount contract");

        String listCode = stripComments(readUtf8(listFile));
        check(!listCode.contains("AlertDialog.Builder"), "ListActivity must not use AlertDialog.Builder");
        check(!listCode.contains("Toast.makeText"), "ListActivity must not use Toast.makeText");
        check(listCode.contains("DIALOGS_TYPE_DEFAULT"), "ListActivity uses DIALOGS_TYPE_DEFAULT (DM + groups + channels)");
        check(listCode.contains("public ColgramFakeChatListActivity()"), "ListActivity has public no-arg ctor");
        check(listCode.contains("ColgramMenuChrome.styleActionBar(actionBar)"), "ListActivity styles ActionBar");

        String chatCode = stripComments(readUtf8(chatFile));
        check(!chatCode.contains("AlertDialog.Builder"), "ChatActivity must not use AlertDialog.Builder");
        check(!chatCode.contains("Toast.makeText"), "ChatActivity must not use Toast.makeText");
        check(!chatCode.contains("ChatAvatarContainer"), "ChatActivity must NOT instantiate ChatAvatarContainer");
        check(!chatCode.contains("ConnectionsManager"), "ChatActivity must have zero ConnectionsManager refs");
        check(!chatCode.contains("SendMessagesHelper"), "ChatActivity must have zero SendMessagesHelper refs");
        check(!chatCode.contains("markMessageContentAsRead"), "ChatActivity must never call markMessageContentAsRead");
        check(!chatCode.contains("cache4.db"), "ChatActivity must never reference cache4.db");
        check(chatCode.contains("allowEmojisForNonPremium(true)"), "ChatActivity unlocks TG Premium emojis locally");
        check(chatCode.contains("msg.media_unread = false"), "ChatActivity sets media_unread = false (Trap #7)");
        check(chatCode.contains("Integer.MIN_VALUE"), "ChatActivity sets Integer.MIN_VALUE dc_id/volume_id (Trap #6)");
        check(chatCode.contains("mo.customReplyName"), "ChatActivity sets customReplyName (Trap #4)");
        check(chatCode.contains("mo.sendPreviewEntry"), "ChatActivity sets sendPreviewEntry (Trap #6)");
        check(chatCode.contains("new ProfileActivity("), "ChatActivity taps real header into ProfileActivity");
        check(chatCode.contains("new ChatMessageCell(mContext, currentAccount, false,"), "ChatMessageCell canDrawBackgroundInParent=false");
        check(chatCode.contains("new ChatActionCell(mContext, false,"), "ChatActionCell canDrawInParent=false");

        String patchSrc = readUtf8(patchFile);
        check(patchSrc.contains("def apply(repo_path"), "cg28_fake_chat_patches exports apply()");
        check(patchSrc.contains("colgram_open_fake_chat = 197"), "patches menu id 197");
        check(patchSrc.contains("ColgramConfig.isFakeChatEnabled()"), "gates item on ColgramConfig.isFakeChatEnabled()");
        check(patchSrc.contains("ColgramFakeChatActivity.showImportOrOpenSheet("), "opens fake chat import/create sheet for DM/group/channel");
    }

    public static void main(String[] args) throws Exception {
        testAll12EntityTypesRoundTrip();
        testReactionsAndServiceMetaRoundTrip();
        testNegativeIdAndCheckmarksContract();
        testSyntheticPeerAndModels();
        testSourceIsolationAndInvariants();
        System.out.println("ColgramCg28FakeChatTest PASSED (" + checks + " checks)");
    }
}

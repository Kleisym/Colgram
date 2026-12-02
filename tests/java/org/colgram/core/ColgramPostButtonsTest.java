package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class ColgramPostButtonsTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testGridOperationsAndBadge();
        testUrlNormalizationAndValidation();
        testLimitsAndUtf8CallbackValidation();
        testBotApiPayloadJsonAndEntities();
        testMultipartFramingAndInjectionSafety();
        testTokenExtractionRedactionAndErrorMapping();
        testPresetsDraftRoundtrip();
        testEncryptedVaultRecordAadIsolation();
        testDraftStagedMediaAndForwardFilters();
        testBotPayloadThreadAndErrorMapping();
        testCustomEmojiEntitiesAndErrorPrecedence();
        testProgressiveCustomEmojiFallbackFlags();
        System.out.println("ColgramPostButtonsTest: PASS");
    }

    private static void testGridOperationsAndBadge() {
        ColgramPostButtonsModel.Grid g = ColgramPostButtonsModel.Grid.EMPTY;
        check(g.isEmpty(), "empty grid");
        check("".equals(g.badgeText()), "empty badge must be blank");

        ColgramPostButtonsModel.ButtonSpec b1 = ColgramPostButtonsModel.ButtonSpec.url(
                "Channel", "@colgram_dev", ColgramPostButtonsModel.ButtonStyle.PRIMARY);
        ColgramPostButtonsModel.ButtonSpec b2 = ColgramPostButtonsModel.ButtonSpec.copyText(
                "Code", "PROMO50", ColgramPostButtonsModel.ButtonStyle.SUCCESS);
        ColgramPostButtonsModel.ButtonSpec b3 = ColgramPostButtonsModel.ButtonSpec.webApp(
                "App", "colgram.org/app", ColgramPostButtonsModel.ButtonStyle.DANGER);

        g = g.addRow(b1).addButtonToRow(0, b2).addRow(b3).addButtonToRow(1, b1).addRow(b2).addButtonToRow(2, b3);
        check(g.rowCount() == 3, "expected 3 rows");
        check(g.totalButtonCount() == 6, "expected 6 buttons");
        check("3×2".equals(g.badgeText()), "3 rows x 2 cols badge must be 3×2, got " + g.badgeText());

        ColgramPostButtonsModel.Grid moved = g.moveRow(0, 2);
        check(moved.getButton(2, 0).equals(b1), "moveRow must shift row 0 to row 2");
        ColgramPostButtonsModel.Grid swapped = moved.moveButtonInRow(2, 0, 1);
        check(swapped.getButton(2, 1).equals(b1), "moveButtonInRow must shift col 0 to col 1");

        ColgramPostButtonsModel.Grid duped = swapped.duplicateButton(0, 0);
        check(duped.rows.get(0).size() == 3, "duplicateButton must add copy in same row");

        // Deleting last button in a single-button row removes the empty row
        ColgramPostButtonsModel.Grid singleRow = ColgramPostButtonsModel.Grid.of(
                ColgramPostButtonsModel.RowSpec.of(b1),
                ColgramPostButtonsModel.RowSpec.of(b2));
        ColgramPostButtonsModel.Grid afterDel = singleRow.removeButton(0, 0);
        check(afterDel.rowCount() == 1 && afterDel.getButton(0, 0).equals(b2),
                "removing last button in row must drop empty row");
    }

    private static void testUrlNormalizationAndValidation() {
        check("https://t.me/durov".equals(ColgramPostButtonsModel.normalizeButtonUrl("  @durov  ")),
                "@username normalization");
        check("https://t.me/colgram/123".equals(ColgramPostButtonsModel.normalizeButtonUrl("t.me/colgram/123")),
                "t.me normalization");
        check("https://example.org/path".equals(ColgramPostButtonsModel.normalizeButtonUrl("example.org/path")),
                "bare domain normalization");
        check("tg://resolve?domain=durov".equals(ColgramPostButtonsModel.normalizeButtonUrl("tg://resolve?domain=durov")),
                "tg:// scheme preserved");
        check("https://t.me/clean".equals(ColgramPostButtonsModel.normalizeButtonUrl("\u200B@clean")),
                "invisible zero-width chars stripped");

        check(ColgramPostButtonsModel.isValidButtonUrl("@colgram"), "normalized @username valid");
        check(ColgramPostButtonsModel.isValidButtonUrl("tg://user?id=123"), "tg:// valid");
        check(!ColgramPostButtonsModel.isValidButtonUrl("not a url"), "spaces invalid");
        check(!ColgramPostButtonsModel.isValidButtonUrl("javascript:alert(1)"), "javascript scheme rejected");

        check(ColgramPostButtonsModel.isValidWebAppUrl("https://app.example.com/start"), "https web_app valid");
        check(!ColgramPostButtonsModel.isValidWebAppUrl("http://app.example.com"), "http web_app rejected");
        check(!ColgramPostButtonsModel.isValidWebAppUrl("tg://resolve?domain=bot"), "tg:// web_app rejected");
    }

    private static void testLimitsAndUtf8CallbackValidation() {
        // Cyrillic callback exceeding 64 UTF-8 bytes (33 Cyrillic chars = 66 bytes)
        String tooLongCyr = "АБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯЯ";
        check(tooLongCyr.getBytes(StandardCharsets.UTF_8).length == 66, "sanity 66 bytes");
        ColgramPostButtonsModel.Grid badCb = ColgramPostButtonsModel.Grid.of(
                ColgramPostButtonsModel.RowSpec.of(
                        ColgramPostButtonsModel.ButtonSpec.callback("OK", tooLongCyr, ColgramPostButtonsModel.ButtonStyle.PRIMARY)));
        check(!ColgramPostButtonsModel.validate(badCb, false, true).valid, "callback > 64 UTF-8 bytes must fail");

        ColgramPostButtonsModel.Grid goodSwitchEmpty = ColgramPostButtonsModel.Grid.of(
                ColgramPostButtonsModel.RowSpec.of(
                        ColgramPostButtonsModel.ButtonSpec.switchInline("Share", "", false, ColgramPostButtonsModel.ButtonStyle.DEFAULT)));
        check(ColgramPostButtonsModel.validate(goodSwitchEmpty, false, false).valid,
                "switch_inline with empty query must be valid");

        // > 100 total buttons limit
        ColgramPostButtonsModel.Grid g101 = ColgramPostButtonsModel.Grid.EMPTY;
        for (int r = 0; r < 20; r++) {
            ColgramPostButtonsModel.ButtonSpec[] row = new ColgramPostButtonsModel.ButtonSpec[5];
            for (int c = 0; c < 5; c++) {
                row[c] = ColgramPostButtonsModel.ButtonSpec.callback("B", "cb_" + r + "_" + c, ColgramPostButtonsModel.ButtonStyle.DEFAULT);
            }
            g101 = g101.addRow(row[0]);
            for (int c = 1; c < 5; c++) g101 = g101.addButtonToRow(r, row[c]);
        }
        check(g101.totalButtonCount() == 100, "100 buttons allowed");
        check(ColgramPostButtonsModel.validate(g101, false, false).valid, "100 buttons valid");

        // Construct 101 manually via Grid.of
        ColgramPostButtonsModel.RowSpec[] rows101 = new ColgramPostButtonsModel.RowSpec[21];
        for (int r = 0; r < 20; r++) rows101[r] = g101.rows.get(r);
        rows101[20] = ColgramPostButtonsModel.RowSpec.of(
                ColgramPostButtonsModel.ButtonSpec.callback("Extra", "x", ColgramPostButtonsModel.ButtonStyle.DEFAULT));
        check(!ColgramPostButtonsModel.validate(new ColgramPostButtonsModel.Grid(Arrays.asList(rows101)), false, false).valid,
                "101 buttons must fail validation");
    }

    private static void testBotApiPayloadJsonAndEntities() {
        ColgramPostButtonsModel.ButtonSpec iconPrimary = new ColgramPostButtonsModel.ButtonSpec(
                "Go", ColgramPostButtonsModel.ButtonType.URL, "@mychannel",
                ColgramPostButtonsModel.ButtonStyle.PRIMARY, 5368324170671202286L);
        ColgramPostButtonsModel.ButtonSpec copySuccess = ColgramPostButtonsModel.ButtonSpec.copyText(
                "Copy", "SALE-2026", ColgramPostButtonsModel.ButtonStyle.SUCCESS);
        ColgramPostButtonsModel.ButtonSpec webDanger = ColgramPostButtonsModel.ButtonSpec.webApp(
                "Mini", "app.colgram.org", ColgramPostButtonsModel.ButtonStyle.DANGER);
        ColgramPostButtonsModel.ButtonSpec cbDefault = ColgramPostButtonsModel.ButtonSpec.callback(
                "Vote", "vote_1", ColgramPostButtonsModel.ButtonStyle.DEFAULT);
        ColgramPostButtonsModel.ButtonSpec swInline = ColgramPostButtonsModel.ButtonSpec.switchInline(
                "Inline", "q", false, ColgramPostButtonsModel.ButtonStyle.DEFAULT);
        ColgramPostButtonsModel.ButtonSpec swHere = ColgramPostButtonsModel.ButtonSpec.switchInline(
                "Here", "h", true, ColgramPostButtonsModel.ButtonStyle.DEFAULT);

        ColgramPostButtonsModel.Grid grid = ColgramPostButtonsModel.Grid.of(
                ColgramPostButtonsModel.RowSpec.of(iconPrimary, copySuccess),
                ColgramPostButtonsModel.RowSpec.of(webDanger, cbDefault),
                ColgramPostButtonsModel.RowSpec.of(swInline, swHere));

        List<ColgramBotApiPayload.EntitySpec> entities = Arrays.asList(
                ColgramBotApiPayload.EntitySpec.bold(0, 2),
                ColgramBotApiPayload.EntitySpec.italic(3, 2),
                ColgramBotApiPayload.EntitySpec.underline(6, 2),
                ColgramBotApiPayload.EntitySpec.strikethrough(9, 2),
                ColgramBotApiPayload.EntitySpec.code(12, 2),
                ColgramBotApiPayload.EntitySpec.pre(15, 4, "java"),
                ColgramBotApiPayload.EntitySpec.spoiler(20, 2),
                ColgramBotApiPayload.EntitySpec.blockquote(23, 3, false),
                ColgramBotApiPayload.EntitySpec.blockquote(27, 3, true),
                ColgramBotApiPayload.EntitySpec.textLink(31, 4, "https://colgram.org"),
                ColgramBotApiPayload.EntitySpec.customEmoji(36, 2, 999888777L),
                ColgramBotApiPayload.EntitySpec.textMention(39, 4, 424242L, "Alex"));

        ColgramPostButtonsModel.PostOptions opts = new ColgramPostButtonsModel.PostOptions(
                true, true, true, true, true);
        String json = ColgramBotApiPayload.buildSendMessageJson(
                -1001234567890L, "Hello world", entities, grid, opts, 77L, 55);

        check(json.contains("\"url\":\"https://t.me/mychannel\""), "normalized URL in JSON");
        check(json.contains("\"style\":\"primary\""), "primary style");
        check(json.contains("\"style\":\"success\""), "success style");
        check(json.contains("\"style\":\"danger\""), "danger style");
        check(json.contains("\"icon_custom_emoji_id\":\"5368324170671202286\""), "icon_custom_emoji_id string");
        check(json.contains("\"copy_text\":{\"text\":\"SALE-2026\"}"), "copy_text object");
        check(json.contains("\"web_app\":{\"url\":\"https://app.colgram.org\"}"), "web_app object");
        check(json.contains("\"callback_data\":\"vote_1\""), "callback_data");
        check(json.contains("\"switch_inline_query\":\"q\""), "switch_inline_query");
        check(json.contains("\"switch_inline_query_current_chat\":\"h\""), "switch_inline_query_current_chat");
        check(json.contains("\"disable_notification\":true"), "silent option");
        check(json.contains("\"link_preview_options\":{\"is_disabled\":true}"), "disable link preview");
        check(json.contains("\"protect_content\":true"), "protect_content");
        check(json.contains("\"message_thread_id\":77"), "thread id");
        check(json.contains("\"reply_parameters\":{\"message_id\":55"), "reply_parameters");

        // All 11 entity types (12 specs w/ blockquote + expandable_blockquote) present & valid JSON
        Object parsed = ColgramPostButtonsModel.MiniJson.parse(json);
        check(parsed instanceof Map, "sendMessage payload must parse as valid JSON object");
        List<?> parsedEnts = (List<?>) ((Map<?, ?>) parsed).get("entities");
        check(parsedEnts.size() == 12, "all 12 entity specs serialized, got " + parsedEnts.size());
        check(json.contains("\"expandable_blockquote\""), "expandable_blockquote present");
        check(json.contains("\"text_mention\"") && json.contains("\"id\":424242"), "text_mention user.id present");

        // Clearing markup JSON
        String clearJson = ColgramBotApiPayload.buildEditReplyMarkupJson(-100123L, 99, ColgramPostButtonsModel.Grid.EMPTY);
        check(clearJson.contains("\"inline_keyboard\":[]"), "clear edit markup uses empty inline_keyboard");
    }

    private static void testMultipartFramingAndInjectionSafety() throws Exception {
        ColgramPostButtonsModel.PostOptions opts = new ColgramPostButtonsModel.PostOptions(
                true, true, true, true, true);
        Map<String, String> photoFields = ColgramBotApiPayload.buildMediaMultipartFields(
                -100999L, ColgramBotApiPayload.MediaKind.PHOTO, "Caption", null,
                ColgramPostButtonsModel.Grid.EMPTY, opts, 0L, 0);
        check("true".equals(photoFields.get("has_spoiler")), "photo must allow has_spoiler");
        check("true".equals(photoFields.get("show_caption_above_media")), "show_caption_above_media");

        Map<String, String> docFields = ColgramBotApiPayload.buildMediaMultipartFields(
                -100999L, ColgramBotApiPayload.MediaKind.DOCUMENT, "Caption", null,
                ColgramPostButtonsModel.Grid.EMPTY, opts, 0L, 0);
        check(!docFields.containsKey("has_spoiler"), "document must NEVER emit has_spoiler");

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] fakeBytes = "IMGDATA".getBytes(StandardCharsets.UTF_8);
        ColgramBotApiPayload.writeMultipartBody(
                baos, "----TestBoundary", photoFields, "photo", "evil\"\r\nX-Inject: 1.jpg",
                "image/jpeg", new ByteArrayInputStream(fakeBytes));
        String wire = baos.toString(StandardCharsets.UTF_8.name());
        check(!wire.contains("\r\nX-Inject:") && !wire.contains("evil\""), "disposition injection must be neutralized");
        check(wire.contains("filename=\"evil___X-Inject: 1.jpg\""), "sanitized filename preserved");
        check(wire.contains("IMGDATA"), "binary body written");
        check(wire.endsWith("------TestBoundary--\r\n"), "multipart footer intact");
    }

    private static void testTokenExtractionRedactionAndErrorMapping() {
        String pasted = "Done! Congratulations on your new bot.\nUse this token to access the HTTP API:\n"
                + "771234567:AAH_9xYzAbCdEfGhIjKlMnOpQrStUvWxYz12\nKeep your token secure.";
        String token = ColgramBotApiPayload.extractToken(pasted);
        check("771234567:AAH_9xYzAbCdEfGhIjKlMnOpQrStUvWxYz12".equals(token), "BotFather token extracted");
        check(ColgramBotApiPayload.isValidBotToken(token), "token valid");

        String url = ColgramBotApiPayload.buildMethodUrl(token, "sendMessage");
        String leaked = "ConnectException calling " + url + " with " + token;
        String redacted = ColgramBotApiPayload.redactBotToken(leaked);
        check(!redacted.contains("AAH_9xYz"), "secret must be completely scrubbed");
        check(redacted.contains("bot<REDACTED>"), "URL token replaced with bot<REDACTED>");

        ColgramBotApiPayload.ApiResponse notMod = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: message is not modified\"}", true);
        check(!notMod.ok && notMod.notModified, "notModified flagged cleanly");

        ColgramBotApiPayload.ApiResponse rateLimit = ColgramBotApiPayload.parseResponse(
                429, "{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests\",\"parameters\":{\"retry_after\":17}}", true);
        check(rateLimit.retryAfterSec == 17 && rateLimit.userMessage.contains("17"), "retry_after mapped cleanly");

        ColgramBotApiPayload.ApiResponse adminOk = ColgramBotApiPayload.parseResponse(
                200, "{\"ok\":true,\"result\":{\"status\":\"administrator\",\"can_post_messages\":true}}", false);
        check(adminOk.ok && adminOk.hasChannelAdminRight(), "admin post permission detected");
    }

    private static void testPresetsDraftRoundtrip() {
        List<ColgramPostButtonsModel.Preset> builtIns = ColgramPostButtonsModel.builtInPresets(true);
        check(builtIns.size() == 3, "3 built-in starter presets required");
        for (ColgramPostButtonsModel.Preset p : builtIns) {
            check(ColgramPostButtonsModel.validate(p.grid, false, true).valid,
                    "built-in preset must pass validation: " + p.id);
        }

        ColgramPostButtonsModel.Grid g = builtIns.get(1).grid;
        ColgramPostButtonsModel.PostOptions opts = new ColgramPostButtonsModel.PostOptions(true, false, true, false, true);
        String draftJson = ColgramPostButtonsModel.draftToJson(new ColgramPostButtonsModel.DraftState(g, opts));
        ColgramPostButtonsModel.DraftState decoded = ColgramPostButtonsModel.draftFromJson(draftJson);
        check(decoded.grid.equals(g), "draft grid roundtrip");
        check(decoded.options.equals(opts), "draft options roundtrip");

        ColgramPostButtonsModel.Preset custom = new ColgramPostButtonsModel.Preset(
                "user_1", "Quotes \"Test\" \\ 1", g, 1700000000L, false);
        String pJson = ColgramPostButtonsModel.presetsToJson(Arrays.asList(custom));
        List<ColgramPostButtonsModel.Preset> pList = ColgramPostButtonsModel.presetsFromJson(pJson);
        check(pList.size() == 1 && pList.get(0).name.equals(custom.name) && pList.get(0).grid.equals(g),
                "preset JSON roundtrip with quotes/backslashes");
    }

    private static void testEncryptedVaultRecordAadIsolation() throws Exception {
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) key[i] = (byte) (i + 1);
        String token = "771234567:AAH_9xYzAbCdEfGhIjKlMnOpQrStUvWxYz12";
        ColgramPostButtonsStore.BotRecord rec = new ColgramPostButtonsStore.BotRecord(
                token, 771234567L, "@my_poster_bot", "Poster", 12345L, true);
        check("my_poster_bot".equals(rec.username), "@ stripped cleanly");

        byte[] aad100 = ColgramPostButtonsStore.aadForChannelBot(-100111L);
        String enc = ColgramPostButtonsStore.encryptBotRecord(key, rec, aad100);
        check(!enc.contains(token) && !enc.contains("AAH_9xYz"), "ciphertext must never contain plaintext token");

        ColgramPostButtonsStore.BotRecord dec = ColgramPostButtonsStore.decryptBotRecord(key, enc, aad100, true);
        check(dec != null && token.equals(dec.token) && dec.botId == 771234567L && dec.channelOverride,
                "decrypted bot record must match");

        boolean aadFailed = false;
        try {
            ColgramPostButtonsStore.decryptBotRecord(key, enc, ColgramPostButtonsStore.aadForChannelBot(-100222L), true);
        } catch (GeneralSecurityException expected) {
            aadFailed = true;
        }
        check(aadFailed, "cross-channel AAD tamper must fail GCM verification");
        check(!ColgramPostButtonsStore.maskTokenForDisplay(token).contains("AAH_9xYz"), "masked token hides secret");
    }

    private static void testDraftStagedMediaAndForwardFilters() {
        ColgramPostButtonsModel.ButtonSpec urlBtn = ColgramPostButtonsModel.ButtonSpec.url(
                "Site", "https://colgram.org", ColgramPostButtonsModel.ButtonStyle.PRIMARY)
                .withIconCustomEmojiId(5432109876543210L);
        ColgramPostButtonsModel.ButtonSpec copyBtn = ColgramPostButtonsModel.ButtonSpec.copyText(
                "Promo", "COLGRAM", ColgramPostButtonsModel.ButtonStyle.SUCCESS);
        ColgramPostButtonsModel.ButtonSpec cbBtn = ColgramPostButtonsModel.ButtonSpec.callback(
                "Act", "ping", ColgramPostButtonsModel.ButtonStyle.DANGER);
        ColgramPostButtonsModel.ButtonSpec inlBtn = ColgramPostButtonsModel.ButtonSpec.switchInline(
                "Share", "q", false, ColgramPostButtonsModel.ButtonStyle.DEFAULT);

        ColgramPostButtonsModel.Grid mixed = ColgramPostButtonsModel.Grid.of(
                ColgramPostButtonsModel.RowSpec.of(urlBtn, copyBtn),
                ColgramPostButtonsModel.RowSpec.of(cbBtn),
                ColgramPostButtonsModel.RowSpec.of(inlBtn));

        check(ColgramPostButtonsModel.isForwardCompatibleButtonType(ColgramPostButtonsModel.ButtonType.URL),
                "URL forward compatible");
        check(ColgramPostButtonsModel.isForwardCompatibleButtonType(ColgramPostButtonsModel.ButtonType.SWITCH_INLINE),
                "SWITCH_INLINE forward compatible");
        check(ColgramPostButtonsModel.isForwardCompatibleButtonType(ColgramPostButtonsModel.ButtonType.SWITCH_INLINE_CURRENT),
                "SWITCH_INLINE_CURRENT forward compatible");
        check(!ColgramPostButtonsModel.isForwardCompatibleButtonType(ColgramPostButtonsModel.ButtonType.COPY_TEXT),
                "COPY_TEXT stripped on forward");
        check(!ColgramPostButtonsModel.isForwardCompatibleButtonType(ColgramPostButtonsModel.ButtonType.WEB_APP),
                "WEB_APP stripped on forward");
        check(!ColgramPostButtonsModel.isForwardCompatibleButtonType(ColgramPostButtonsModel.ButtonType.CALLBACK),
                "CALLBACK stripped on forward");

        check(mixed.hasForwardIncompatibleButtons(), "mixed grid must detect incompatible buttons");
        check(mixed.countForwardIncompatibleButtons() == 2, "mixed grid has 2 incompatible buttons");

        ColgramPostButtonsModel.Grid fwdOnly = mixed.onlyForwardCompatibleButtons();
        check(!fwdOnly.hasForwardIncompatibleButtons(), "filtered grid has no incompatible buttons");
        check(fwdOnly.rowCount() == 2 && fwdOnly.totalButtonCount() == 2,
                "filtered grid drops empty cb-only row cleanly");

        check(mixed.hasIconCustomEmojiIds(), "grid detects custom emoji id");
        ColgramPostButtonsModel.Grid noEmoji = mixed.withoutIconCustomEmojiIds();
        check(!noEmoji.hasIconCustomEmojiIds(), "withoutIconCustomEmojiIds clears iconCustomEmojiId");
        check(noEmoji.totalButtonCount() == 4
                && noEmoji.getButton(0, 0).style == ColgramPostButtonsModel.ButtonStyle.PRIMARY
                && "https://colgram.org".equals(noEmoji.getButton(0, 0).value),
                "withoutIconCustomEmojiIds preserves button style and payload");

        ColgramPostButtonsModel.DraftState legacy = new ColgramPostButtonsModel.DraftState(
                mixed, ColgramPostButtonsModel.PostOptions.DEFAULT);
        check(!legacy.hasStagedMedia() && "".equals(legacy.stagedMediaPath), "2-arg DraftState has no staged media");

        ColgramPostButtonsModel.DraftState withMedia = legacy.withStagedMedia(
                "/data/cache/colgram_post_media/photo_1.jpg", "photo_1.jpg", "image/jpeg");
        check(withMedia.hasStagedMedia(), "withStagedMedia marks media present");
        String mediaJson = ColgramPostButtonsModel.draftToJson(withMedia);
        ColgramPostButtonsModel.DraftState decoded = ColgramPostButtonsModel.draftFromJson(mediaJson);
        check(decoded.hasStagedMedia()
                && "/data/cache/colgram_post_media/photo_1.jpg".equals(decoded.stagedMediaPath)
                && "photo_1.jpg".equals(decoded.stagedMediaName)
                && "image/jpeg".equals(decoded.stagedMediaMime),
                "DraftState staged media JSON roundtrip");
    }

    private static void testBotPayloadThreadAndErrorMapping() {
        ColgramPostButtonsModel.Grid g = ColgramPostButtonsModel.Grid.of(
                ColgramPostButtonsModel.RowSpec.of(
                        ColgramPostButtonsModel.ButtonSpec.url("Go", "https://t.me/test", ColgramPostButtonsModel.ButtonStyle.PRIMARY)));

        // General topic (threadId == 1) and threadId == 0 must omit message_thread_id
        String jsonGeneral = ColgramBotApiPayload.buildSendMessageJson(
                -100123456L, "hi", null, g, ColgramPostButtonsModel.PostOptions.DEFAULT, 1L, 0);
        check(!jsonGeneral.contains("\"message_thread_id\""), "General topic 1 must omit message_thread_id");

        String jsonTopic = ColgramBotApiPayload.buildSendMessageJson(
                -100123456L, "hi", null, g, ColgramPostButtonsModel.PostOptions.DEFAULT, 42L, 0);
        check(jsonTopic.contains("\"message_thread_id\":42"), "Non-general topic > 1 preserves message_thread_id");

        Map<String, String> fieldsGen = ColgramBotApiPayload.buildMediaMultipartFields(
                -100123456L, ColgramBotApiPayload.MediaKind.PHOTO, "cap", null, g,
                ColgramPostButtonsModel.PostOptions.DEFAULT, 1L, 0);
        check(!fieldsGen.containsKey("message_thread_id"), "multipart General topic 1 omits message_thread_id");

        Map<String, String> fieldsTopic = ColgramBotApiPayload.buildMediaMultipartFields(
                -100123456L, ColgramBotApiPayload.MediaKind.PHOTO, "cap", null, g,
                ColgramPostButtonsModel.PostOptions.DEFAULT, 99L, 0);
        check("99".equals(fieldsTopic.get("message_thread_id")), "multipart topic 99 keeps message_thread_id");

        // ApiResponse admin/member right checks + error predicates
        ColgramBotApiPayload.ApiResponse chAdminRestricted = ColgramBotApiPayload.parseResponse(
                200,
                "{\"ok\":true,\"result\":{\"status\":\"administrator\",\"can_post_messages\":false,\"can_edit_messages\":true}}",
                false);
        check(!chAdminRestricted.canPostInChat(true), "channel admin without can_post_messages cannot post");
        check(chAdminRestricted.canEditInChat(true), "channel admin with can_edit_messages can edit");

        ColgramBotApiPayload.ApiResponse grpMember = ColgramBotApiPayload.parseResponse(
                200, "{\"ok\":true,\"result\":{\"status\":\"member\"}}", false);
        check(grpMember.canPostInChat(false), "group member can post");
        check(!grpMember.canPostInChat(true), "channel member cannot post");

        ColgramBotApiPayload.ApiResponse emojiErr = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: BUTTON_CUSTOM_EMOJI_INVALID\"}", false);
        check(ColgramBotApiPayload.isCustomEmojiRejectedError(emojiErr), "detects custom emoji rejection");

        ColgramBotApiPayload.ApiResponse chatErr = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: chat not found\"}", false);
        check(ColgramBotApiPayload.isChatUnavailableForDirectBotError(chatErr), "detects unavailable direct chat");

        ColgramBotApiPayload.ApiResponse dmBlocked = ColgramBotApiPayload.parseResponse(
                403, "{\"ok\":false,\"error_code\":403,\"description\":\"Forbidden: bot was blocked by the user\"}", false);
        check(ColgramBotApiPayload.isBotDmNotStartedError(dmBlocked), "detects blocked DM");

        String mappedRights = ColgramBotApiPayload.mapUserError(
                400, 400, "Bad Request: not enough rights to send messages to the chat", 0, false, "poster_bot", false);
        check(mappedRights.contains("@poster_bot"), "error mapping includes @botHandle");
        String formatted = ColgramBotApiPayload.formatErrorForBot(chatErr, "helper_bot", true);
        check(formatted.contains("@helper_bot"), "formatErrorForBot propagates @botHandle");
    }

    private static void testCustomEmojiEntitiesAndErrorPrecedence() {
        // 1. hasCustomEmojiEntities & offset-invariant withoutCustomEmojiEntities
        check(!ColgramBotApiPayload.hasCustomEmojiEntities(null), "null entities has no custom emoji");
        check(!ColgramBotApiPayload.hasCustomEmojiEntities(Collections.emptyList()), "empty entities has no custom emoji");
        check(!ColgramBotApiPayload.hasCustomEmojiEntities(
                Collections.singletonList(new ColgramBotApiPayload.EntitySpec("custom_emoji", 0, 0, null, null, "123", 0L, null))),
                "zero-length custom_emoji ignored");
        check(!ColgramBotApiPayload.hasCustomEmojiEntities(
                Collections.singletonList(ColgramBotApiPayload.EntitySpec.customEmoji(0, 2, 0L))),
                "zero-id custom_emoji ignored");

        List<ColgramBotApiPayload.EntitySpec> mixed = Arrays.asList(
                ColgramBotApiPayload.EntitySpec.bold(0, 5),
                ColgramBotApiPayload.EntitySpec.customEmoji(6, 2, 5368324170671202286L),
                ColgramBotApiPayload.EntitySpec.blockquote(9, 10, true),
                ColgramBotApiPayload.EntitySpec.textLink(20, 4, "https://colgram.org"),
                ColgramBotApiPayload.EntitySpec.customEmoji(25, 2, 5368324170671202287L),
                ColgramBotApiPayload.EntitySpec.pre(28, 6, "java"),
                ColgramBotApiPayload.EntitySpec.spoiler(35, 3));
        check(ColgramBotApiPayload.hasCustomEmojiEntities(mixed), "mixed list has custom emoji");

        List<ColgramBotApiPayload.EntitySpec> stripped = ColgramBotApiPayload.withoutCustomEmojiEntities(mixed);
        check(!ColgramBotApiPayload.hasCustomEmojiEntities(stripped), "stripped list has zero custom emojis");
        check(stripped.size() == 5, "only 2 custom_emoji entries removed, got " + stripped.size());
        check("bold".equals(stripped.get(0).type) && stripped.get(0).offset == 0 && stripped.get(0).length == 5,
                "bold offset/length preserved");
        check("expandable_blockquote".equals(stripped.get(1).type) && stripped.get(1).offset == 9 && stripped.get(1).length == 10,
                "expandable_blockquote offset/length preserved");
        check("text_link".equals(stripped.get(2).type) && stripped.get(2).offset == 20 && stripped.get(2).length == 4
                && "https://colgram.org".equals(stripped.get(2).url),
                "text_link offset/length/url preserved");
        check("pre".equals(stripped.get(3).type) && stripped.get(3).offset == 28 && stripped.get(3).length == 6
                && "java".equals(stripped.get(3).language),
                "pre offset/length/language preserved");
        check("spoiler".equals(stripped.get(4).type) && stripped.get(4).offset == 35 && stripped.get(4).length == 3,
                "spoiler offset/length preserved");

        // Invalid entities must be skipped cleanly by buildEntitiesJson
        List<ColgramBotApiPayload.EntitySpec> withInvalid = Arrays.asList(
                ColgramBotApiPayload.EntitySpec.bold(0, 0),
                ColgramBotApiPayload.EntitySpec.textLink(0, 4, ""),
                ColgramBotApiPayload.EntitySpec.customEmoji(0, 2, 0L),
                ColgramBotApiPayload.EntitySpec.textMention(0, 3, 0L, "Nobody"),
                ColgramBotApiPayload.EntitySpec.blockquote(1, 5, true));
        String cleanedJson = ColgramBotApiPayload.buildEntitiesJson(withInvalid);
        check("[{\"type\":\"expandable_blockquote\",\"offset\":1,\"length\":5}]".equals(cleanedJson),
                "invalid entities omitted cleanly, got: " + cleanedJson);

        // 2. Broadened isCustomEmojiRejectedError & negative guards + isButtonIconSpecificEmojiError
        String[] customEmojiErrors = {
                "Bad Request: BUTTON_CUSTOM_EMOJI_INVALID",
                "Bad Request: CUSTOM_EMOJI_INVALID",
                "Bad Request: not enough rights to use custom emoji",
                "Bad Request: not enough rights to use emoji in the message",
                "Bad Request: emoji requires Telegram Premium",
                "Bad Request: emoji forbidden for this bot",
                "Bad Request: icon_custom_emoji_id is invalid",
                "Bad Request: BUTTON_ICON_INVALID"
        };
        for (String desc : customEmojiErrors) {
            ColgramBotApiPayload.ApiResponse r = ColgramBotApiPayload.parseResponse(
                    400, "{\"ok\":false,\"error_code\":400,\"description\":\"" + desc + "\"}", false);
            check(ColgramBotApiPayload.isCustomEmojiRejectedError(r), "should match custom emoji error: " + desc);
        }

        ColgramBotApiPayload.ApiResponse genericRights = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: not enough rights to send text messages\"}", false);
        check(!ColgramBotApiPayload.isCustomEmojiRejectedError(genericRights),
                "generic send rights must NOT match isCustomEmojiRejectedError");

        ColgramBotApiPayload.ApiResponse photoRights = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: not enough rights to send photos to the chat\"}", false);
        check(!ColgramBotApiPayload.isCustomEmojiRejectedError(photoRights),
                "photo send rights must NOT match isCustomEmojiRejectedError");

        ColgramBotApiPayload.ApiResponse iconOnly = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: BUTTON_ICON_INVALID\"}", false);
        ColgramBotApiPayload.ApiResponse textEmojiOnly = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: CUSTOM_EMOJI_INVALID\"}", false);
        check(ColgramBotApiPayload.isButtonIconSpecificEmojiError(iconOnly), "BUTTON_ICON_INVALID is button-icon specific");
        check(!ColgramBotApiPayload.isButtonIconSpecificEmojiError(textEmojiOnly), "CUSTOM_EMOJI_INVALID is not button-icon specific");

        // 3. mapUserError precedence: custom emoji BEFORE generic not enough rights
        String mappedEmojiRightsEn = ColgramBotApiPayload.mapUserError(
                400, 400, "Bad Request: not enough rights to use custom emoji", 0, false, "poster_bot", false);
        check(mappedEmojiRightsEn.contains("Custom emoji") && !mappedEmojiRightsEn.contains("grant administrator"),
                "custom emoji rights error must map to custom emoji notice (EN), got: " + mappedEmojiRightsEn);

        String mappedEmojiRightsRu = ColgramBotApiPayload.mapUserError(
                400, 400, "Bad Request: not enough rights to use custom emoji", 0, false, "poster_bot", true);
        check(mappedEmojiRightsRu.contains("Custom Emoji") && !mappedEmojiRightsRu.contains("администратором"),
                "custom emoji rights error must map to custom emoji notice (RU), got: " + mappedEmojiRightsRu);

        String mappedTextRightsEn = ColgramBotApiPayload.mapUserError(
                400, 400, "Bad Request: not enough rights to send text messages", 0, false, "poster_bot", false);
        check(mappedTextRightsEn.contains("@poster_bot") && mappedTextRightsEn.contains("administrator"),
                "generic text rights must still map to admin permissions, got: " + mappedTextRightsEn);
    }

    private static void testProgressiveCustomEmojiFallbackFlags() throws Exception {
        ColgramPostButtonsModel.Grid iconGrid = ColgramPostButtonsModel.Grid.of(
                ColgramPostButtonsModel.RowSpec.of(
                        ColgramPostButtonsModel.ButtonSpec.url("Go", "https://t.me/test", ColgramPostButtonsModel.ButtonStyle.PRIMARY)
                                .withIconCustomEmojiId(5368324170671202286L)));
        ColgramPostButtonsModel.Grid plainGrid = iconGrid.withoutIconCustomEmojiIds();
        List<ColgramBotApiPayload.EntitySpec> entities = Arrays.asList(
                ColgramBotApiPayload.EntitySpec.bold(0, 4),
                ColgramBotApiPayload.EntitySpec.blockquote(5, 8, true),
                ColgramBotApiPayload.EntitySpec.customEmoji(14, 2, 5368324170671202287L));

        ColgramBotApiPayload.ApiResponse okResp = ColgramBotApiPayload.parseResponse(
                200, "{\"ok\":true,\"result\":{\"message_id\":101}}", false);
        ColgramBotApiPayload.ApiResponse iconErr = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: BUTTON_ICON_INVALID\"}", false);
        ColgramBotApiPayload.ApiResponse genericEmojiErr = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: not enough rights to use custom emoji\"}", false);
        ColgramBotApiPayload.ApiResponse chatErr = ColgramBotApiPayload.parseResponse(
                400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: chat not found\"}", false);

        // Case A: Only button icons rejected -> strips icons ONLY, preserves text custom_emoji + formatting
        boolean[] flagsA = new boolean[]{true, true}; // verify pre-populated array is reset cleanly
        AtomicInteger callsA = new AtomicInteger(0);
        ColgramBotApiPayload.ApiResponse resA = ColgramBotApiClient.executeWithProgressiveCustomEmojiFallback(
                iconGrid, entities, flagsA, (g, e) -> {
                    int n = callsA.incrementAndGet();
                    if (n == 1) return iconErr;
                    check(!g.hasIconCustomEmojiIds(), "Case A retry must strip button icons");
                    check(ColgramBotApiPayload.hasCustomEmojiEntities(e), "Case A retry must keep text custom_emoji");
                    check(e.size() == 3, "Case A retry keeps all 3 text entities");
                    return okResp;
                });
        check(resA.ok && callsA.get() == 2 && flagsA[0] && !flagsA[1],
                "Case A expected flags=[true, false], calls=2");

        // Case B: Only text custom_emoji present, rejected -> strips text custom_emoji, preserves bold & expandable_blockquote
        boolean[] flagsB = new boolean[]{false, false};
        AtomicInteger callsB = new AtomicInteger(0);
        ColgramBotApiPayload.ApiResponse resB = ColgramBotApiClient.executeWithProgressiveCustomEmojiFallback(
                plainGrid, entities, flagsB, (g, e) -> {
                    int n = callsB.incrementAndGet();
                    if (n == 1) return genericEmojiErr;
                    check(!ColgramBotApiPayload.hasCustomEmojiEntities(e), "Case B retry must strip text custom_emoji");
                    check(e.size() == 2 && "bold".equals(e.get(0).type) && "expandable_blockquote".equals(e.get(1).type),
                            "Case B retry preserves bold and expandable_blockquote");
                    return okResp;
                });
        check(resB.ok && callsB.get() == 2 && !flagsB[0] && flagsB[1],
                "Case B expected flags=[false, true], calls=2");

        // Case C: Both rejected progressively (generic emoji err -> strip text first -> icon err -> strip icons too)
        boolean[] flagsC = new boolean[]{false, false};
        List<String> stagesC = new ArrayList<>();
        ColgramBotApiPayload.ApiResponse resC = ColgramBotApiClient.executeWithProgressiveCustomEmojiFallback(
                iconGrid, entities, flagsC, (g, e) -> {
                    boolean hasIcon = g != null && g.hasIconCustomEmojiIds();
                    boolean hasTxt = ColgramBotApiPayload.hasCustomEmojiEntities(e);
                    stagesC.add(hasIcon + ":" + hasTxt);
                    if (hasTxt) return genericEmojiErr;
                    if (hasIcon) return iconErr;
                    check(e.size() == 2 && g.getButton(0, 0).style == ColgramPostButtonsModel.ButtonStyle.PRIMARY,
                            "Case C final payload keeps button style and non-emoji entities");
                    return okResp;
                });
        check(resC.ok && flagsC[0] && flagsC[1], "Case C expected flags=[true, true]");
        check(Arrays.asList("true:true", "true:false", "false:false").equals(stagesC),
                "Case C expected 3-stage progression, got " + stagesC);

        // Case D: Legacy length-1 boolean[] buffer does not throw ArrayIndexOutOfBoundsException
        boolean[] legacyLen1 = new boolean[]{false};
        ColgramBotApiPayload.ApiResponse resD = ColgramBotApiClient.executeWithProgressiveCustomEmojiFallback(
                iconGrid, entities, legacyLen1, (g, e) -> {
                    if (g.hasIconCustomEmojiIds() || ColgramBotApiPayload.hasCustomEmojiEntities(e)) {
                        return genericEmojiErr;
                    }
                    return okResp;
                });
        check(resD.ok && legacyLen1[0], "Case D legacy length-1 array safe and sets [0]=true");

        // Case E: Non-emoji 400 error never triggers retry
        boolean[] flagsE = new boolean[]{false, false};
        AtomicInteger callsE = new AtomicInteger(0);
        ColgramBotApiPayload.ApiResponse resE = ColgramBotApiClient.executeWithProgressiveCustomEmojiFallback(
                iconGrid, entities, flagsE, (g, e) -> {
                    callsE.incrementAndGet();
                    return chatErr;
                });
        check(!resE.ok && callsE.get() == 1 && !flagsE[0] && !flagsE[1],
                "Case E non-emoji error must not retry");
    }
}

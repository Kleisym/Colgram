package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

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
}

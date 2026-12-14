package org.colgram.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * CG35 pure-JVM unit tests for FakeChat Overhaul:
 * 1. Zero-levitation IME & navigation-bar composer bottom offset math
 * 2. Active Telegram theme accent selection color guard (NEVER legacy green!)
 * 3. Multi-selection state machine (enter, toggle, auto-exit, retainExisting, capabilities)
 * 4. Bulk formatted message copy (single, multi-select, group sender names, media previews)
 */
public final class ColgramCg35FakeChatTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg35FakeChatTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg35FakeChatTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void testZeroLevitationComposerOffset() {
        final int threshold = 60;

        // Keyboard hidden + gesture nav bar -> flush directly on nav bar (zero extra offset)
        checkEq(72,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(0, 72, false, 0, true, threshold),
                "IME hidden gesture nav");

        // Keyboard hidden + 3-button nav bar -> flush directly on 3-button nav bar
        checkEq(144,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(0, 144, false, 0, true, threshold),
                "IME hidden 3-button nav");

        // Keyboard hidden + immersive mode (nav == 0) -> exact 0px bottom offset
        checkEq(0,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(0, 0, false, 0, true, threshold),
                "IME hidden immersive");

        // Keyboard hidden AFTER dismiss even if stale fallback keyboardHeight was cached -> ZERO levitation!
        checkEq(72,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(0, 72, false, 840, true, threshold),
                "IME dismissed must ignore stale fallback keyboard height when WindowInsets present");

        // Keyboard open -> sits flush on top of keyboard (max(ime, nav))
        checkEq(840,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(840, 72, false, 840, true, threshold),
                "IME open sits flush on keyboard top");

        // IME smaller than nav bar (mid-close tail) -> never dips below nav bar
        checkEq(72,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(30, 72, false, 0, true, threshold),
                "IME mid-close tail clamped to nav bar");

        // Emoji drawer open -> composerRoot stays docked at translationY 0 (emoji container owns nav inset)
        checkEq(0,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(840, 72, true, 840, true, threshold),
                "Emoji drawer open zeroes composerRoot translation offset");

        // Pre-WindowInsets legacy fallback: keyboard open above threshold
        checkEq(780,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(0, 72, false, 780, false, threshold),
                "Legacy fallback keyboard open");

        // Pre-WindowInsets legacy fallback: jitter below threshold ignored -> flush on nav bar
        checkEq(72,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(0, 72, false, 24, false, threshold),
                "Legacy fallback sub-threshold jitter ignored");

        // Negative values safely clamped to 0
        checkEq(0,
                ColgramFakeChatStore.computeComposerBottomOffsetPx(-50, -20, false, -10, true, threshold),
                "Negative insets clamped to zero");
    }

    private static void testNonGreenSelectionAccentGuard() {
        final int tgBlue = 0xFF2AABEE;
        final int tgNightBlue = 0xFF5288C1;
        final int tgPurple = 0xFF7B61FF;
        final int legacyDayGreen = 0xFF5EC245;
        final int materialGreen = 0xFF4CAF50;
        final int darkGreen = 0xFF2E7D32;

        check(ColgramFakeChatStore.isLegacyGreenCheckboxColor(legacyDayGreen), "stock Telegram Day green detected");
        check(ColgramFakeChatStore.isLegacyGreenCheckboxColor(materialGreen), "material green detected");
        check(ColgramFakeChatStore.isLegacyGreenCheckboxColor(darkGreen), "dark green detected");
        check(!ColgramFakeChatStore.isLegacyGreenCheckboxColor(tgBlue), "Telegram blue is not green");
        check(!ColgramFakeChatStore.isLegacyGreenCheckboxColor(tgNightBlue), "Telegram night blue is not green");
        check(!ColgramFakeChatStore.isLegacyGreenCheckboxColor(tgPurple), "Telegram purple is not green");

        // Legacy green checkbox MUST remap to active theme accent
        checkEq(tgBlue,
                ColgramFakeChatStore.resolveSelectionAccentColor(legacyDayGreen, tgBlue),
                "Day green remaps to active Telegram blue accent");
        checkEq(tgPurple,
                ColgramFakeChatStore.resolveSelectionAccentColor(materialGreen, tgPurple),
                "Material green remaps to custom purple accent");

        // Non-green theme checkbox keeps its theme color
        checkEq(tgNightBlue,
                ColgramFakeChatStore.resolveSelectionAccentColor(tgNightBlue, tgBlue),
                "Non-green theme checkbox color preserved");

        // Transparent/unset checkbox falls back to active theme accent
        checkEq(tgBlue,
                ColgramFakeChatStore.resolveSelectionAccentColor(0, tgBlue),
                "Zero checkbox falls back to theme accent");
        checkEq(tgBlue,
                ColgramFakeChatStore.resolveSelectionAccentColor(0x005EC245, tgBlue),
                "Transparent checkbox falls back to theme accent");
    }

    private static ColgramFakeChatStore.FakeMessage makeMsg(long id, boolean isOut, String kind, String text, String senderName) {
        ColgramFakeChatStore.FakeMessage m = new ColgramFakeChatStore.FakeMessage();
        m.id = id;
        m.isOut = isOut;
        m.msgKind = kind;
        m.text = text;
        m.senderName = senderName;
        m.dateSec = 1_700_000_000 + (int) (id * 60);
        return m;
    }

    private static void testMultiSelectionStateMachine() {
        ColgramFakeChatStore.FakeMessage m1 = makeMsg(10L, true, ColgramFakeChatStore.KIND_MESSAGE, "Привет!", "");
        ColgramFakeChatStore.FakeMessage m2 = makeMsg(20L, false, ColgramFakeChatStore.KIND_MESSAGE, "Как дела?", "Алиса");
        ColgramFakeChatStore.FakeMessage m3 = makeMsg(30L, true, ColgramFakeChatStore.KIND_UNREAD_DIVIDER, "Непрочитанные", "");
        ColgramFakeChatStore.FakeMessage m4 = makeMsg(40L, false, ColgramFakeChatStore.KIND_MESSAGE, "", "Боб");
        m4.mediaType = ColgramFakeChatStore.MEDIA_PHOTO;
        List<ColgramFakeChatStore.FakeMessage> all = Arrays.asList(m1, m2, m3, m4);

        ColgramFakeChatStore.SelectionState st = new ColgramFakeChatStore.SelectionState();
        check(!st.isActive(), "initial inactive");
        checkEq(0, st.count(), "initial count 0");
        check(!st.enterWith(0L), "invalid id 0 rejected");
        check(!st.enterWith(-5L), "negative id rejected");

        // Enter selection with m1
        check(st.enterWith(10L), "enterWith 10L active");
        check(st.isActive(), "active after enterWith");
        checkEq(1, st.count(), "count 1");
        check(st.isSelected(10L), "10L selected");
        check(st.canReplySingle(all), "1 message can reply");
        check(st.canEditSingle(all), "1 KIND_MESSAGE can edit");
        check(st.canSwitchSide(all), "1 message can switch side");
        check(st.canCopy(all), "1 text message can copy");

        // Toggle m2 -> multi-select (2 items)
        check(st.toggle(20L), "toggle 20L selects it");
        checkEq(2, st.count(), "count 2");
        check(!st.canReplySingle(all), "2 messages cannot single-reply");
        check(!st.canEditSingle(all), "2 messages cannot single-edit");
        check(st.canSwitchSide(all), "2 messages can bulk switch side");
        check(st.canCopy(all), "2 messages can bulk copy");

        // Ordered selection preserves list order
        List<ColgramFakeChatStore.FakeMessage> ordered = st.getOrderedSelectedMessages(all);
        checkEq(2, ordered.size(), "ordered size 2");
        checkEq(10L, ordered.get(0).id, "first ordered id 10");
        checkEq(20L, ordered.get(1).id, "second ordered id 20");

        // Toggle off m1 -> back to 1 item (m2)
        check(!st.toggle(10L), "toggle 10L deselects it");
        checkEq(1, st.count(), "count back to 1");
        check(st.canReplySingle(all), "1 item can reply again");

        // RetainExisting removes deleted IDs and exits cleanly when empty
        Set<Long> surviving = new HashSet<>(Collections.singletonList(40L));
        checkEq(0, st.retainExisting(surviving), "retainExisting prunes missing id 20");
        check(!st.isActive(), "empty after retainExisting");

        // Unread divider cannot be replied, edited, or side-switched
        st.enterWith(30L);
        check(!st.canReplySingle(all), "unread divider cannot reply");
        check(!st.canEditSingle(all), "unread divider cannot edit");
        check(!st.canSwitchSide(all), "unread divider cannot switch side");

        // Media-only message is still copyable (preview fallback), editable (caption), & side-switchable
        st.enterWith(40L);
        check(st.canCopy(all), "media-only message copyable via preview label");
        check(st.canEditSingle(all), "media message can edit caption");
        check(st.canSwitchSide(all), "media message can switch side");

        // Clear exits cleanly
        st.clear();
        check(!st.isActive(), "inactive after clear");
        checkEq(0, st.count(), "count 0 after clear");
    }

    private static void testFormattedBulkCopy() {
        ColgramFakeChatStore.FakeMessage m1 = makeMsg(1L, true, ColgramFakeChatStore.KIND_MESSAGE, "Первое сообщение", "");
        ColgramFakeChatStore.FakeMessage m2 = makeMsg(2L, false, ColgramFakeChatStore.KIND_MESSAGE, "Ответ собеседника", "Анна");
        ColgramFakeChatStore.FakeMessage m3 = makeMsg(3L, false, ColgramFakeChatStore.KIND_MESSAGE, "", "Иван");
        m3.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
        m3.mediaDuration = 12;

        // Empty list
        checkEq("", ColgramFakeChatStore.formatSelectedMessagesForCopy(Collections.emptyList(), "Я", "Павел", false),
                "empty copy returns empty string");

        // Single text message -> exact raw text without author header
        checkEq("Первое сообщение",
                ColgramFakeChatStore.formatSelectedMessagesForCopy(Collections.singletonList(m1), "Я", "Павел", false),
                "single message copies clean text");

        // Multi-select DM -> author headers using self/peer names
        String dmMulti = ColgramFakeChatStore.formatSelectedMessagesForCopy(
                Arrays.asList(m1, m2), "Вы", "Павел", false);
        checkEq("Вы:\nПервое сообщение\n\nПавел:\nОтвет собеседника", dmMulti, "multi-select DM formatted copy");

        // Multi-select Group -> uses per-message senderName + media preview fallback
        String groupMulti = ColgramFakeChatStore.formatSelectedMessagesForCopy(
                Arrays.asList(m1, m2, m3), "Вы", "Команда", true);
        check(groupMulti.contains("Вы:\nПервое сообщение"), "group copy contains self");
        check(groupMulti.contains("Анна:\nОтвет собеседника"), "group copy contains group member senderName");
        check(groupMulti.contains("Иван:\n"), "group copy contains media fallback with senderName");
    }

    private static void testLeftSwipeToReplyStateMachine() {
        // Density = 3px/dp: touchSlop=8dp (24px), trigger=48dp (144px), softLimit=52dp (156px), maxDrag=72dp (216px)
        final float dp = 3f;
        final ColgramFakeChatStore.SwipeReplyTracker t = new ColgramFakeChatStore.SwipeReplyTracker(
                8f * dp, 48f * dp, 52f * dp, 72f * dp);

        // 1. Left-swipe dx = -60dp activates, fires haptic at -48dp, and triggers reply on ACTION_UP
        check(t.onDown(0, 101L, 300f * dp, 500f * dp), "onDown accepts valid message id");
        check(t.isTracking() && !t.isActive(), "tracking active before drag crosses slop");
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_NONE,
                t.onMove(0, 296f * dp, 500f * dp, true), "sub-slop move stays idle");
        check(!t.isActive(), "still not active below touchSlop");
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_ACTIVATED,
                t.onMove(0, 286f * dp, 502f * dp, true), "left drag past slop activates swipe");
        check(t.isActive(), "swipe active after activation");
        check(t.getCurrentOffsetPx() < 0f, "offset is negative during left drag");
        check(!t.consumeHapticIfCrossed(), "no haptic yet before -48dp");

        // Drag to dx = -60dp
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_MOVED,
                t.onMove(0, 240f * dp, 504f * dp, true), "continued left drag moves bubble");
        check(Math.abs(t.getCurrentOffsetPx()) >= 48f * dp, "dx=-60dp exceeds 48dp trigger threshold");
        check(Math.abs(t.getCurrentOffsetPx()) <= 72f * dp, "dx=-60dp stays within 72dp max drag");
        check(t.consumeHapticIfCrossed(), "haptic fires once when crossing -48dp");
        check(!t.consumeHapticIfCrossed(), "haptic does not repeat on same crossing");
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_TRIGGER_REPLY,
                t.onUpOrCancel(false), "ACTION_UP after dx=-60dp triggers reply");

        // 2. Extreme left overshoot (-300dp) is strictly bounded to -72dp (zero vanishing bubble)
        t.onDown(0, 102L, 400f * dp, 500f * dp);
        t.onMove(0, 100f * dp, 500f * dp, true);
        checkEq(-72f * dp, t.getCurrentOffsetPx(), "overshoot strictly clamped to -72dp");
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_TRIGGER_REPLY,
                t.onUpOrCancel(false), "overshoot release triggers reply");

        // 3. Short left swipe (-30dp) snaps back WITHOUT triggering reply
        t.onDown(0, 103L, 300f * dp, 500f * dp);
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_ACTIVATED,
                t.onMove(0, 270f * dp, 501f * dp, true), "short left drag activates");
        check(!t.consumeHapticIfCrossed(), "short left drag below -48dp does not trigger haptic");
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_SNAP_BACK,
                t.onUpOrCancel(false), "short left drag snaps back without triggering reply");

        // 4. Right-swipe (+60dp) MUST NOT trigger reply and MUST yield immediately for edge swipe-back
        t.onDown(0, 104L, 100f * dp, 500f * dp);
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_CANCELLED,
                t.onMove(0, 160f * dp, 502f * dp, true), "right swipe cancels tracking immediately");
        check(!t.isActive() && !t.isTracking(), "right swipe leaves tracker inactive");
        checkEq(0f, t.getCurrentOffsetPx(), "right swipe keeps offset strictly 0f");
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_NONE,
                t.onUpOrCancel(false), "right swipe release never triggers reply");

        // 5. Vertical scroll yields cleanly without horizontal offset
        t.onDown(0, 105L, 200f * dp, 500f * dp);
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_CANCELLED,
                t.onMove(0, 196f * dp, 525f * dp, true), "vertical drag yields to list scroll");
        checkEq(0f, t.getCurrentOffsetPx(), "vertical drag leaves offset 0f");

        // 6. ACTION_CANCEL mid-swipe at dx = -60dp ALWAYS resets offset to 0f and NEVER triggers reply
        t.onDown(0, 106L, 300f * dp, 500f * dp);
        t.onMove(0, 240f * dp, 500f * dp, true);
        check(t.isActive() && t.getCurrentOffsetPx() <= -48f * dp, "mid-swipe offset past threshold before cancel");
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_CANCELLED,
                t.onUpOrCancel(true), "ACTION_CANCEL returns CANCELLED, not TRIGGER_REPLY");
        check(!t.isActive() && !t.isTracking(), "tracker reset after ACTION_CANCEL");
        checkEq(0f, t.getCurrentOffsetPx(), "ACTION_CANCEL strictly resets offset to 0f");

        // 7. Non-idle scroll state rejects activation
        t.onDown(0, 107L, 300f * dp, 500f * dp);
        checkEq(ColgramFakeChatStore.SwipeReplyTracker.ACTION_CANCELLED,
                t.onMove(0, 240f * dp, 500f * dp, false), "non-idle scroll cancels swipe tracking");
        checkEq(0f, t.getCurrentOffsetPx(), "non-idle scroll leaves offset 0f");
    }

    private static void testVoipCallHelpers() {
        String[] def = ColgramFakeChatStore.defaultVoipKeyEmojis();
        checkEq(4, def.length, "default VoIP key has 4 emojis");
        for (int i = 0; i < 4; i++) {
            check(def[i] != null && !def[i].isEmpty(), "default emoji slot " + i + " non-empty");
        }

        String[] spaced = ColgramFakeChatStore.parseVoipKeyEmojis("\uD83D\uDD25 \uD83C\uDFAF \uD83C\uDF0A \uD83C\uDFB5");
        checkEq(4, spaced.length, "spaced emoji parse len 4");
        checkEq("\uD83D\uDD25", spaced[0], "slot 0");
        checkEq("\uD83C\uDFB5", spaced[3], "slot 3");

        String[] compact = ColgramFakeChatStore.parseVoipKeyEmojis("\uD83D\uDC31\uD83D\uDC36");
        checkEq(4, compact.length, "compact 2 emojis padded to 4");
        checkEq("\uD83D\uDC31", compact[0], "compact slot 0");
        checkEq("\uD83D\uDC36", compact[1], "compact slot 1");
        checkEq(def[2], compact[2], "padded slot 2");
        checkEq(def[3], compact[3], "padded slot 3");

        checkEq("00:00", ColgramFakeChatStore.formatVoipTimer(-5), "negative timer clamped to 00:00");
        checkEq("00:01", ColgramFakeChatStore.formatVoipTimer(1), "1s formatted as 00:01");
        checkEq("05:24", ColgramFakeChatStore.formatVoipTimer(324), "324s formatted as 05:24");
        checkEq("1:05:24", ColgramFakeChatStore.formatVoipTimer(3924), "3924s formatted as 1:05:24");

        checkEq(95, ColgramFakeChatStore.parseVoipStartDurationSec("95"), "raw seconds parse");
        checkEq(324, ColgramFakeChatStore.parseVoipStartDurationSec("05:24"), "MM:SS parse");
        checkEq(3924, ColgramFakeChatStore.parseVoipStartDurationSec("1:05:24"), "H:MM:SS parse");
        checkEq(0, ColgramFakeChatStore.parseVoipStartDurationSec("bad"), "invalid duration -> 0");

        checkEq(1, ColgramFakeChatStore.clampVoipSignalBars(0), "signal bars min clamp 1");
        checkEq(3, ColgramFakeChatStore.clampVoipSignalBars(3), "signal bars valid 3");
        checkEq(4, ColgramFakeChatStore.clampVoipSignalBars(9), "signal bars max clamp 4");
    }

    private static void testStickerAndGifPersistenceAndSerialization() {
        // 1. MIME normalization for static WebP, animated TGS, video WEBM stickers & MP4/GIF animations
        checkEq("image/webp",
                ColgramFakeChatStore.normalizeStickerOrGifMime(ColgramFakeChatStore.MEDIA_STICKER, "", "/tmp/s1.webp"),
                "webp sticker mime fallback");
        checkEq("application/x-tgsticker",
                ColgramFakeChatStore.normalizeStickerOrGifMime(ColgramFakeChatStore.MEDIA_STICKER, "", "/tmp/s2.tgs"),
                "tgs sticker mime fallback");
        checkEq("video/webm",
                ColgramFakeChatStore.normalizeStickerOrGifMime(ColgramFakeChatStore.MEDIA_STICKER, "video/webm", ""),
                "webm video sticker mime");
        checkEq("video/mp4",
                ColgramFakeChatStore.normalizeStickerOrGifMime(ColgramFakeChatStore.MEDIA_GIF, "", "/tmp/g1.mp4"),
                "mp4 gif mime fallback");
        checkEq("image/gif",
                ColgramFakeChatStore.normalizeStickerOrGifMime(ColgramFakeChatStore.MEDIA_GIF, "", "/tmp/g2.gif"),
                "image/gif mime fallback");

        // 2. GIF dimension clamp preserves aspect ratio and respects Telegram <= 1280 contract
        int[] clamped = ColgramFakeChatStore.clampGifDimensions(1920, 1080, 1280);
        checkEq(1280, clamped[0], "clamped GIF width 1280");
        checkEq(720, clamped[1], "clamped GIF height 720");
        int[] defDims = ColgramFakeChatStore.clampGifDimensions(0, -10, 1280);
        checkEq(320, defDims[0], "default GIF width 320");
        checkEq(320, defDims[1], "default GIF height 320");

        // 3. Sticker FakeMessage applyDocumentMetadata + copy + serviceMeta hydration + JSON round-trip
        byte[] refBytes = new byte[]{0x01, 0x2A, (byte) 0xFF, 0x10, 0x7E};
        ColgramFakeChatStore.FakeMessage sticker = new ColgramFakeChatStore.FakeMessage();
        sticker.id = 101L;
        sticker.isOut = true;
        sticker.dateSec = 1_710_000_100;
        sticker.tlDocBlob = new byte[]{0x11, 0x22, 0x33, 0x44};
        sticker.applyDocumentMetadata(
                ColgramFakeChatStore.MEDIA_STICKER,
                543210987654321L,
                -987654321012345L,
                refBytes,
                2,
                "application/x-tgsticker",
                512, 512, 0, 18432,
                "\uD83D\uDD25",
                "/data/fake/t_1/sticker_1.tgs");

        check(sticker.isStickerOrGif(), "sticker isStickerOrGif");
        check(sticker.hasDocumentMetadata(), "sticker hasDocumentMetadata");
        checkEq("\uD83D\uDD25 Стикер", ColgramFakeChatStore.formatMessagePreview(sticker), "sticker alt preview");
        check(Arrays.equals(refBytes, sticker.getFileReferenceBytes()), "sticker file_reference round-trip");

        ColgramFakeChatStore.FakeMessage stickerCopy = sticker.copy();
        checkEq(sticker.documentId, stickerCopy.documentId, "copy preserves documentId");
        checkEq(sticker.accessHash, stickerCopy.accessHash, "copy preserves accessHash");
        checkEq(sticker.fileReferenceB64, stickerCopy.fileReferenceB64, "copy preserves fileReferenceB64");
        checkEq(sticker.dcId, stickerCopy.dcId, "copy preserves dcId");
        checkEq(sticker.mimeType, stickerCopy.mimeType, "copy preserves mimeType");
        checkEq(sticker.stickerAlt, stickerCopy.stickerAlt, "copy preserves stickerAlt");
        checkEq("/data/fake/t_1/sticker_1.tgs", stickerCopy.getLocalMediaPath(), "copy preserves localMediaPath");

        // Hydrate from serviceMetaJson alone (simulates SQLite readMessageRow on reopen)
        ColgramFakeChatStore.FakeMessage reopened = new ColgramFakeChatStore.FakeMessage();
        reopened.mediaType = ColgramFakeChatStore.MEDIA_STICKER;
        reopened.serviceMetaJson = sticker.serviceMetaJson;
        reopened.hydrateDocumentMetaFromServiceMeta();
        checkEq(543210987654321L, reopened.documentId, "hydrated documentId from serviceMeta");
        checkEq(-987654321012345L, reopened.accessHash, "hydrated accessHash from serviceMeta");
        checkEq(2, reopened.dcId, "hydrated dcId from serviceMeta");
        checkEq("application/x-tgsticker", reopened.mimeType, "hydrated mimeType from serviceMeta");
        checkEq("\uD83D\uDD25", reopened.stickerAlt, "hydrated stickerAlt from serviceMeta");
        check(Arrays.equals(refBytes, reopened.getFileReferenceBytes()), "hydrated fileReference bytes");

        // 4. GIF FakeMessage + full JSON export/import round-trip (both Sticker and GIF)
        ColgramFakeChatStore.FakeMessage gif = new ColgramFakeChatStore.FakeMessage();
        gif.id = 102L;
        gif.isOut = false;
        gif.dateSec = 1_710_000_200;
        gif.applyDocumentMetadata(
                ColgramFakeChatStore.MEDIA_GIF,
                777888999L,
                111222333L,
                new byte[]{0x05, 0x06, 0x07},
                4,
                "video/mp4",
                1920, 1080, 4, 245000,
                "",
                "/data/fake/t_1/gif_2.mp4");
        checkEq(1280, gif.getMediaWidth(), "GIF width clamped to 1280");
        checkEq(720, gif.getMediaHeight(), "GIF height clamped to 720");
        checkEq("GIF", ColgramFakeChatStore.formatMessagePreview(gif), "GIF preview label");

        ColgramFakeChatStore.FakeThread thread = new ColgramFakeChatStore.FakeThread();
        thread.id = 1L;
        thread.customName = "StickerGifTest";
        String exportedJson = ColgramFakeChatStore.exportThreadToJson(thread, Arrays.asList(sticker, gif));
        ColgramFakeChatStore.ThreadBackupBundle parsed = ColgramFakeChatStore.parseThreadBackupJson(exportedJson);
        check(parsed != null && parsed.messages.size() == 2, "JSON backup parsed both sticker and GIF");

        ColgramFakeChatStore.FakeMessage parsedSticker = parsed.messages.get(0);
        checkEq(ColgramFakeChatStore.MEDIA_STICKER, parsedSticker.mediaType, "JSON round-trip sticker mediaType");
        checkEq(543210987654321L, parsedSticker.documentId, "JSON round-trip sticker documentId");
        checkEq(-987654321012345L, parsedSticker.accessHash, "JSON round-trip sticker accessHash");
        checkEq(2, parsedSticker.dcId, "JSON round-trip sticker dcId");
        checkEq("application/x-tgsticker", parsedSticker.mimeType, "JSON round-trip sticker mimeType");
        checkEq("\uD83D\uDD25", parsedSticker.stickerAlt, "JSON round-trip stickerAlt");
        checkEq("/data/fake/t_1/sticker_1.tgs", parsedSticker.getLocalMediaPath(), "JSON round-trip sticker localMediaPath");
        check(Arrays.equals(refBytes, parsedSticker.getFileReferenceBytes()), "JSON round-trip sticker fileRef");
        check(Arrays.equals(sticker.tlDocBlob, parsedSticker.tlDocBlob), "JSON round-trip sticker tlDocBlob");

        ColgramFakeChatStore.FakeMessage parsedGif = parsed.messages.get(1);
        checkEq(ColgramFakeChatStore.MEDIA_GIF, parsedGif.mediaType, "JSON round-trip GIF mediaType");
        checkEq(777888999L, parsedGif.documentId, "JSON round-trip GIF documentId");
        checkEq(111222333L, parsedGif.accessHash, "JSON round-trip GIF accessHash");
        checkEq(4, parsedGif.dcId, "JSON round-trip GIF dcId");
        checkEq("video/mp4", parsedGif.mimeType, "JSON round-trip GIF mimeType");
        checkEq(1280, parsedGif.mediaW, "JSON round-trip GIF mediaW");
        checkEq(720, parsedGif.mediaH, "JSON round-trip GIF mediaH");
        checkEq("/data/fake/t_1/gif_2.mp4", parsedGif.getLocalMediaPath(), "JSON round-trip GIF localMediaPath");
    }

    private static void testCg37ReactionTogglePersistenceAndMediaModels() {
        // 1. Reaction add / multi-add / toggle-off / custom emoji / invalid rejection
        ColgramFakeChatStore.FakeMessage m = makeMsg(501L, false, ColgramFakeChatStore.KIND_MESSAGE, "Привет 👋", "Иван");
        check(!ColgramFakeChatStore.toggleReaction(m, "", 0L), "empty reaction rejected");
        checkEq(0, m.getReactions().size(), "no reactions after invalid toggle");

        check(ColgramFakeChatStore.toggleReaction(m, "\u2764\uFE0F", 0L), "heart reaction added");
        checkEq(1, m.getReactions().size(), "1 reaction present");
        checkEq("\u2764\uFE0F", m.getReactions().get(0).emoticon, "heart emoticon persisted");
        check(m.getReactions().get(0).chosen, "heart marked chosen");
        checkEq(0, m.getReactions().get(0).chosenOrder, "heart chosenOrder 0");

        check(ColgramFakeChatStore.toggleReaction(m, "", 5440621591387980068L), "custom emoji reaction added");
        checkEq(2, m.getReactions().size(), "2 reactions present");
        checkEq(5440621591387980068L, m.getReactions().get(1).documentId, "custom emoji documentId persisted");
        checkEq(1, m.getReactions().get(1).chosenOrder, "custom emoji chosenOrder 1");

        // Toggle off first reaction -> remaining custom emoji re-indexed to chosenOrder 0
        check(!ColgramFakeChatStore.toggleReaction(m, "\u2764\uFE0F", 0L), "heart reaction toggled off");
        checkEq(1, m.getReactions().size(), "1 reaction remaining after toggle off");
        checkEq(5440621591387980068L, m.getReactions().get(0).documentId, "custom emoji kept");
        checkEq(0, m.getReactions().get(0).chosenOrder, "remaining reaction chosenOrder re-indexed to 0");

        // Toggle off custom emoji -> empty reactions list
        check(!ColgramFakeChatStore.toggleReaction(m, "", 5440621591387980068L), "custom emoji toggled off");
        checkEq(0, m.getReactions().size(), "reactions empty after toggling all off");

        // Re-add both for JSON round-trip check
        check(ColgramFakeChatStore.toggleReaction(m, "\uD83D\uDD25", 0L), "fire reaction added");
        check(ColgramFakeChatStore.toggleReaction(m, "", 999000111222333L), "second custom reaction added");

        // 2. Double-tap reaction setting parser (standard emoji, animated_<docId>, blank fallback)
        checkEq(0L, ColgramFakeChatStore.parseAnimatedReactionDocId("\u2764\uFE0F"), "unicode emoji has docId 0");
        checkEq(5440621591387980068L, ColgramFakeChatStore.parseAnimatedReactionDocId("animated_5440621591387980068"), "animated_ prefix parsed");
        checkEq(0L, ColgramFakeChatStore.parseAnimatedReactionDocId("animated_invalid"), "malformed animated_ returns 0");
        checkEq("\uD83D\uDC4D", ColgramFakeChatStore.resolveDoubleTapReactionEmoji("\uD83D\uDC4D"), "thumbs-up resolved");
        checkEq("", ColgramFakeChatStore.resolveDoubleTapReactionEmoji("animated_5440621591387980068"), "animated custom emoji yields empty emoticon");
        checkEq(ColgramFakeChatStore.DEFAULT_DOUBLE_TAP_REACTION, ColgramFakeChatStore.resolveDoubleTapReactionEmoji(""), "blank defaults to heart");
        checkEq(ColgramFakeChatStore.DEFAULT_DOUBLE_TAP_REACTION, ColgramFakeChatStore.resolveDoubleTapReactionEmoji(null), "null defaults to heart");

        // 3. Clean reply author helper (zero AI-slop prefixes)
        checkEq("Иван", ColgramFakeChatStore.formatCleanReplyAuthor("  Иван  ", "Fallback"), "clean primary reply author");
        checkEq("Алексей", ColgramFakeChatStore.formatCleanReplyAuthor("", "Алексей"), "clean fallback reply author");

        // 4. New ChatAttachAlert local media types (MEDIA_FILE, MEDIA_AUDIO, MEDIA_LOCATION) + JSON round-trip
        ColgramFakeChatStore.FakeMessage fileMsg = makeMsg(502L, true, ColgramFakeChatStore.KIND_MESSAGE, "", "");
        fileMsg.mediaType = ColgramFakeChatStore.MEDIA_FILE;
        fileMsg.mediaPath = "/data/fake/t_1/report.pdf";
        fileMsg.mimeType = "application/pdf";
        fileMsg.mediaSize = 102400;
        fileMsg.setFileName("report.pdf");
        checkEq("report.pdf", ColgramFakeChatStore.formatMessagePreview(fileMsg), "file message preview uses file name");

        ColgramFakeChatStore.FakeMessage audioMsg = makeMsg(503L, false, ColgramFakeChatStore.KIND_MESSAGE, "", "");
        audioMsg.mediaType = ColgramFakeChatStore.MEDIA_AUDIO;
        audioMsg.mediaPath = "/data/fake/t_1/track.mp3";
        audioMsg.mediaDuration = 215;
        audioMsg.setAudioMetadata("Starlight", "Muse");
        checkEq("Muse — Starlight", ColgramFakeChatStore.formatMessagePreview(audioMsg), "audio preview shows performer and title");

        ColgramFakeChatStore.FakeMessage locMsg = makeMsg(504L, true, ColgramFakeChatStore.KIND_MESSAGE, "", "");
        locMsg.mediaType = ColgramFakeChatStore.MEDIA_LOCATION;
        locMsg.setGeoCoords(55.7558, 37.6173);
        checkEq("Геопозиция", ColgramFakeChatStore.formatMessagePreview(locMsg), "location preview label");

        ColgramFakeChatStore.FakeThread thread = new ColgramFakeChatStore.FakeThread();
        thread.id = 77L;
        thread.customName = "Иван";
        String exported = ColgramFakeChatStore.exportThreadToJson(thread, Arrays.asList(m, fileMsg, audioMsg, locMsg));
        ColgramFakeChatStore.ThreadBackupBundle bundle = ColgramFakeChatStore.parseThreadBackupJson(exported);
        check(bundle != null && bundle.messages.size() == 4, "JSON round-trip parsed all 4 CG37 messages");

        List<ColgramFakeChatStore.FakeReaction> restoredReacts = bundle.messages.get(0).getReactions();
        checkEq(2, restoredReacts.size(), "JSON round-trip preserved 2 reactions");
        checkEq("\uD83D\uDD25", restoredReacts.get(0).emoticon, "JSON round-trip fire reaction");
        checkEq(999000111222333L, restoredReacts.get(1).documentId, "JSON round-trip custom emoji reaction");
        checkEq("report.pdf", bundle.messages.get(1).getFileName(), "JSON round-trip fileName");
        checkEq("Starlight", bundle.messages.get(2).getAudioTitle(), "JSON round-trip audioTitle");
        checkEq("Muse", bundle.messages.get(2).getAudioPerformer(), "JSON round-trip audioPerformer");
        check(Math.abs(bundle.messages.get(3).getGeoLat() - 55.7558) < 1e-4, "JSON round-trip geoLat");
        check(Math.abs(bundle.messages.get(3).getGeoLng() - 37.6173) < 1e-4, "JSON round-trip geoLng");
    }

    public static void main(String[] args) {
        testZeroLevitationComposerOffset();
        testNonGreenSelectionAccentGuard();
        testMultiSelectionStateMachine();
        testFormattedBulkCopy();
        testLeftSwipeToReplyStateMachine();
        testVoipCallHelpers();
        testStickerAndGifPersistenceAndSerialization();
        testCg37ReactionTogglePersistenceAndMediaModels();
        System.out.println("ColgramCg35FakeChatTest: PASS (" + checks + " checks)");
    }
}

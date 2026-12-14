#!/usr/bin/env python3
"""
CG35 FakeChat Overhaul contract & Telegram-Src symbol verification suite.

Verifies:
1. Pure LF line endings on all FakeChat sources, templates, and tests.
2. Zero-levitation IME / Edge-to-Edge composer inset architecture (1:1 real ChatActivity).
3. Full real-chat Multi-Selection mode (ActionMode count + Reply/Edit/Switch Side/Copy/Forward/Delete),
   active theme accent checkbox circles (NEVER green), MessageBackgroundDrawable row tint,
   and drag multi-select.
4. Rich single-tap Telegram popup menu & bounded swipe-to-reply snap-back invariants.
5. 1-to-1 visual parity (42dp header avatar, native composer with quick sender switch & animated send/mic,
   overflow actions including Wallpaper / Import / Export JSON / Add Member / Guide).
6. Every R.drawable.*, R.raw.*, R.string.*, and Theme.key_* referenced in FakeChat templates exists in Telegram-Src.
"""
from __future__ import annotations

import pathlib
import re
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
TEMPLATES_DIR = SCRIPTS_DIR / "templates"
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JAVA_TESTS_DIR = REPO_ROOT / "tests" / "java" / "org" / "colgram" / "core"
TG_SRC = REPO_ROOT / "Telegram-Src"


class TestCg35FakeChatContracts(unittest.TestCase):
    def test_01_pure_lf_eol_on_all_fakechat_files(self):
        files = [
            CORE_DIR / "ColgramFakeChatStore.java",
            TEMPLATES_DIR / "ColgramFakeChatActivity.java",
            TEMPLATES_DIR / "ColgramFakeChatListActivity.java",
            SCRIPTS_DIR / "cg28_fake_chat_patches.py",
            SCRIPTS_DIR / "test_cg35_fakechat_contracts.py",
            JAVA_TESTS_DIR / "ColgramCg35FakeChatTest.java",
        ]
        for f in files:
            self.assertTrue(f.is_file(), f"missing {f}")
            raw = f.read_bytes()
            crlf = raw.count(b"\r\n")
            self.assertEqual(crlf, 0, f"expected pure LF in {f.name}, found {crlf} CRLF")

    def test_02_zero_levitation_ime_and_edge_to_edge_invariants(self):
        act_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")
        store_txt = (CORE_DIR / "ColgramFakeChatStore.java").read_text(encoding="utf-8")

        for sym in (
            "public boolean isSupportEdgeToEdge()",
            "EdgeToEdgeSupportMode.FULL",
            "public boolean drawEdgeNavigationBar()",
            "new WindowInsetsStateHolder(this::applyComposerBottomInset)",
            "windowInsetsStateHolder.setupAnimatedInsetsProvider(",
            "ViewCompat.setOnApplyWindowInsetsListener(contentView, this::onApplyFakeChatWindowInsets)",
            "return WindowInsetsCompat.CONSUMED;",
            "WindowInsetsCompat.Type.navigationBars()",
            "WindowInsetsCompat.Type.ime()",
            "insets.isVisible(WindowInsetsCompat.Type.ime())",
            "ColgramFakeChatStore.computeComposerBottomOffsetPx(",
            "composerRoot.setPadding(insetSystemLeft, 0, insetSystemRight, 0)",
            "composerRoot.setTranslationY(targetTranslationY)",
            "AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid)",
            "AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid)",
            "syncRootWindowInsetsOnResume()",
            "windowInsetsStateHolder.setInsets(null)",
        ):
            self.assertIn(sym, act_txt, f"missing IME/edge-to-edge symbol: {sym}")

        # Must NOT use deprecated raw android.view.WindowInsets or getSystemWindowInsetBottom
        self.assertNotIn("import android.view.WindowInsets;", act_txt)
        self.assertNotIn("getSystemWindowInsetBottom()", act_txt)
        self.assertNotIn("composerRoot.setPadding(0, 0, 0, padBottom)", act_txt)

        # Store pure-JVM helper present
        self.assertIn("public static int computeComposerBottomOffsetPx(", store_txt)

    def test_03_multi_selection_action_mode_and_non_green_accent(self):
        act_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")
        store_txt = (CORE_DIR / "ColgramFakeChatStore.java").read_text(encoding="utf-8")

        for sym in (
            "public static final class SelectionState",
            "public static int deleteMessagesBulk(",
            "public static int switchSideBulk(",
            "public static int forwardMessagesToThread(",
            "public static String formatSelectedMessagesForCopy(",
            "public static boolean isLegacyGreenCheckboxColor(",
            "public static int resolveSelectionAccentColor(",
        ):
            self.assertIn(sym, store_txt, f"missing store helper: {sym}")

        for sym in (
            "ACTION_MODE_REPLY",
            "ACTION_MODE_EDIT",
            "ACTION_MODE_SWITCH_SIDE",
            "ACTION_MODE_COPY",
            "ACTION_MODE_FORWARD",
            "ACTION_MODE_DELETE",
            "actionBar.createActionMode()",
            "new AnimatedTextView(selectionActionMode.getContext(), true, true, true)",
            "actionBar.showActionMode(",
            "actionBar.hideActionMode()",
            "enterSelectionMode(",
            "toggleMessageSelection(",
            "exitSelectionMode(",
            "startDragMultiSelect(",
            "copySelectedMessages()",
            "switchSideSelectedMessages()",
            "confirmDeleteSelectedMessages()",
            "showForwardSelectedToFakeChatSheet(",
            "cell.drawCheckBox(canvas);",
            "MessageBackgroundDrawable bgDrawable = cell.getBackgroundDrawable();",
            "cell.setCheckBoxVisible(",
            "cell.setDrawSelectionBackground(",
            "cell.setChecked(",
            "cell.setCheckPressed(",
            ".setLastTouchCoords(",
            "public boolean hasSelectedMessages()",
            "return !isSelectionModeActive();",
            "ColgramFakeChatStore.resolveSelectionAccentColor(cb, accent)",
            "Theme.key_featuredStickers_addButton",
            "new ChatMessageCell(mContext, currentAccount, false, sharedResources, fakeChatThemeProvider)",
        ):
            self.assertIn(sym, act_txt, f"missing multi-selection symbol: {sym}")

        # Zero legacy green checkbox or emerald pill anywhere in ColgramFakeChatActivity
        self.assertNotIn("COLOR_EMERALD", act_txt)
        self.assertNotIn("cb.setColor(Theme.key_checkbox,", act_txt)
        self.assertIn("cb.setColor(Theme.key_featuredStickers_addButton,", act_txt)

    def test_04_popup_menu_swipe_snapback_and_visual_parity(self):
        act_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")

        # Stock Telegram top-level popup actions + single collapsible FakeChat settings sub-page
        for sym in (
            "LocaleController.getString(R.string.Reply)",
            "LocaleController.getString(R.string.Copy)",
            "LocaleController.getString(R.string.Forward)",
            "R.string.PinMessage",
            "R.string.UnpinMessage",
            "LocaleController.getString(R.string.Edit)",
            "LocaleController.getString(R.string.Select)",
            "LocaleController.getString(R.string.Delete)",
            '"Настройки сообщения"',
            '"Сменить сторону"',
            '"Изменить время"',
            '"Статус доставки (✓ / ✓✓)"',
            '"Дублировать"',
        ):
            self.assertIn(sym, act_txt, f"missing popup menu action symbol: {sym}")

        # Swipe-to-reply snap-back & zero vanishing bubbles guards
        for sym in (
            "resetSwipeIfIdle()",
            "resetAllSwipesImmediately()",
            "protected void onDetachedFromWindow()",
            "if (!cell.isAttachedToWindow())",
            "if (!isSelectionModeActive() && voiceRecorder == null && !syntheticVoiceRecording)",
            "cell.setAlpha(1f);",
            "cell.setScaleX(1f);",
            "cell.setScaleY(1f);",
        ):
            self.assertIn(sym, act_txt, f"missing swipe-to-reply guard: {sym}")

        # 1:1 visual parity: 42dp header avatar, zero alien composer switch button, overflow extras
        for sym in (
            "avatarView.setRoundRadius(AndroidUtilities.dp(21));",
            "int avatarSize = AndroidUtilities.dp(42);",
            '"42_42"',
            "SUB_ADD_MEMBER",
            "SUB_WALLPAPER",
            "SUB_EXPORT_JSON",
            "SUB_GUIDE",
            "new WallpapersListActivity(WallpapersListActivity.TYPE_ALL)",
            "ColgramGuideSheet.GUIDE_FAKECHAT",
            "exportCurrentThreadJsonAsync()",
        ):
            self.assertIn(sym, act_txt, f"missing visual parity symbol: {sym}")
        self.assertTrue(
            "ColgramGuideSheet.show(ColgramFakeChatActivity.this, ColgramGuideSheet.GUIDE_FAKECHAT)" in act_txt
            or "ColgramGuideSheet.showGuide(ColgramFakeChatActivity.this, ColgramGuideSheet.GUIDE_FAKECHAT)" in act_txt,
            "missing FakeChat contextual ColgramGuideSheet launcher",
        )

        # Alien input-bar switch button MUST NOT exist in FakeChat composer
        self.assertNotIn("senderQuickSwitchBtn", act_txt)

        # Native composer hint count strictly == 1
        self.assertEqual(act_txt.count("editText.setHint("), 1)
        self.assertNotIn("ItemTouchHelper", act_txt)
        self.assertNotIn("AlertDialog.Builder", act_txt)
        self.assertNotIn("Toast.makeText", act_txt)

    def test_05_all_telegram_src_symbols_exist(self):
        tg_res = TG_SRC / "TMessagesProj" / "src" / "main" / "res"
        theme_file = TG_SRC / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "ui" / "ActionBar" / "Theme.java"
        if not tg_res.is_dir() or not theme_file.is_file():
            self.skipTest("Telegram-Src checkout not present")

        drawables = set()
        for d in tg_res.glob("drawable*"):
            if d.is_dir():
                for f in d.iterdir():
                    name = f.name
                    drawables.add(name[:-6] if name.endswith(".9.png") else f.stem)

        raws = {f.stem for f in (tg_res / "raw").iterdir()} if (tg_res / "raw").is_dir() else set()
        strings = set()
        styles = set()
        for f in (tg_res / "values").glob("*.xml"):
            xml_txt = f.read_text(encoding="utf-8", errors="replace")
            strings.update(re.findall(r'<string\s+name="([^"]+)"', xml_txt))
            styles.update(re.findall(r'<style\s+name="([^"]+)"', xml_txt))

        theme_txt = theme_file.read_text(encoding="utf-8", errors="replace")
        theme_keys = set(re.findall(r"public\s+static\s+final\s+(?:int|String)\s+(key_[A-Za-z0-9_]+)\s*=", theme_txt))

        for tpl_name in ("ColgramFakeChatActivity.java", "ColgramFakeChatListActivity.java"):
            txt = (TEMPLATES_DIR / tpl_name).read_text(encoding="utf-8")
            missing_d = sorted(set(re.findall(r"R\.drawable\.([A-Za-z0-9_]+)", txt)) - drawables)
            missing_r = sorted(set(re.findall(r"R\.raw\.([A-Za-z0-9_]+)", txt)) - raws)
            missing_s = sorted(set(re.findall(r"R\.string\.([A-Za-z0-9_]+)", txt)) - strings)
            missing_st = sorted(set(re.findall(r"(?<!android\.)R\.style\.([A-Za-z0-9_]+)", txt)) - styles)
            missing_k = sorted(set(re.findall(r"Theme\.(key_[A-Za-z0-9_]+)", txt)) - theme_keys)
            self.assertEqual(missing_d, [], f"{tpl_name} missing drawables in Telegram-Src: {missing_d}")
            self.assertEqual(missing_r, [], f"{tpl_name} missing raw resources in Telegram-Src: {missing_r}")
            self.assertEqual(missing_s, [], f"{tpl_name} missing strings in Telegram-Src: {missing_s}")
            self.assertEqual(missing_st, [], f"{tpl_name} missing styles in Telegram-Src: {missing_st}")
            self.assertEqual(missing_k, [], f"{tpl_name} missing Theme.key_* in Telegram-Src: {missing_k}")

    def test_06_left_swipe_to_reply_both_intercept_and_touch_event(self):
        act_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")
        store_txt = (CORE_DIR / "ColgramFakeChatStore.java").read_text(encoding="utf-8")

        for sym in (
            "public static final class SwipeReplyTracker",
            "ACTION_ACTIVATED",
            "ACTION_TRIGGER_REPLY",
            "computeRubberBandOffsetPx(",
            "consumeHapticIfCrossed()",
            "onUpOrCancel(boolean cancelled)",
        ):
            self.assertIn(sym, store_txt, f"missing SwipeReplyTracker symbol in Store: {sym}")

        for sym in (
            "new ColgramFakeChatStore.SwipeReplyTracker(",
            "R.drawable.menu_reply",
            "allowListVerticalScroll && super.canScrollVertically()",
            "handleSwipeMove(e, true)",
            "handleSwipeMove(e, false)",
            "handleSwipeEnd(e)",
            "cancelClickRunnables(true)",
            "getParent().requestDisallowInterceptTouchEvent(true)",
            "HapticFeedbackConstants.KEYBOARD_TAP",
            "beginReplyTo(target)",
        ):
            self.assertIn(sym, act_txt, f"missing 1:1 left-swipe-to-reply symbol: {sym}")

    def test_07_one_to_one_telegram_voip_call_and_zero_ai_slop(self):
        act_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")
        list_txt = (TEMPLATES_DIR / "ColgramFakeChatListActivity.java").read_text(encoding="utf-8")
        store_txt = (CORE_DIR / "ColgramFakeChatStore.java").read_text(encoding="utf-8")

        for sym in (
            "VOIP_MODE_OUTGOING",
            "VOIP_MODE_INCOMING",
            "VOIP_MODE_ACTIVE",
            "defaultVoipKeyEmojis()",
            "parseVoipKeyEmojis(",
            "formatVoipTimer(",
            "parseVoipStartDurationSec(",
            "clampVoipSignalBars(",
        ):
            self.assertIn(sym, store_txt, f"missing VoIP helper in Store: {sym}")

        for sym in (
            "class FakeVoipTimerView extends View",
            "showFakeCallModePickerSheet()",
            "new VoIPBackgroundProvider()",
            "new VoIpGradientLayout(act, false, backgroundProvider)",
            "new ImageWithWavesView(act)",
            "new AcceptDeclineView(act)",
            "new EmojiRationalLayout(act, backgroundProvider)",
            "new HideEmojiTextView(act, backgroundProvider)",
            "new VoIPButtonsLayout(act)",
            "new VoIPToggleButton(act, 56f)",
            "R.drawable.msg_call_minimize_shadow",
            "R.drawable.calls_speaker",
            "R.drawable.calls_video",
            "R.drawable.calls_unmute",
            "R.drawable.calls_decline",
            "R.drawable.calls_mute_mini",
            "R.drawable.calls_camera_mini",
            "R.string.VoipRinging",
            "R.string.VoipConnecting",
            "R.string.VoipExchangingKeys",
            "R.string.VoipInCallBranding",
            "R.string.VoipCallEncryptionEndToEnd",
            "R.string.CallEmojiKeyTooltip",
            "R.string.VoipEndCall2",
            "switchToCallConnected(",
            "WindowInsetsCompat.Type.systemBars()",
        ):
            self.assertIn(sym, act_txt, f"missing 1:1 VoIP call symbol: {sym}")

        # Zero old flat boxy fake-call slop in ColgramFakeChatActivity
        for forbidden in (
            "0xFF101826",
            '"Динамик ✓"',
            '"Микр. выкл"',
            '"Скрыть \\u2715"',
        ):
            self.assertNotIn(forbidden, act_txt, f"AI-slop artifact still present in FakeChatActivity: {forbidden}")

        # Native Telegram FakeChatListActivity — zero HeroBannerCell / hardcoded rainbow slop
        for sym in (
            "new TextCell(mContext, resourceProvider)",
            "Theme.key_windowBackgroundWhiteBlueHeader",
            "Theme.key_windowBackgroundWhiteGrayIcon",
            "Theme.key_chats_unreadCounterMuted",
            "Theme.key_chats_unreadCounterText",
            "Theme.key_actionBarDefault",
        ):
            self.assertIn(sym, list_txt, f"missing native Telegram styling in FakeChatListActivity: {sym}")
        for forbidden in (
            "HeroBannerCell",
            "COLOR_VIOLET",
            "COLOR_EMERALD",
            "COLOR_AMBER",
            "COLOR_BLUE",
            "0xFFA78BFA",
        ):
            self.assertNotIn(forbidden, list_txt, f"AI-slop artifact still present in FakeChatListActivity: {forbidden}")

    def test_08_cg36_clean_composer_and_real_sticker_gif_sending(self):
        act_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")
        store_txt = (CORE_DIR / "ColgramFakeChatStore.java").read_text(encoding="utf-8")

        # 1. Clean 1:1 Telegram composer bar: ZERO senderQuickSwitchBtn / msg_replace button inside buildComposer
        self.assertNotIn("senderQuickSwitchBtn", act_txt, "senderQuickSwitchBtn must be completely removed")
        comp_start = act_txt.index("private void buildComposer(")
        comp_end = act_txt.index("private boolean hasComposerText()", comp_start)
        comp_body = act_txt[comp_start:comp_end]
        self.assertNotIn("msg_replace", comp_body, "msg_replace button must NOT exist inside FakeChat composer bar")
        self.assertEqual(
            comp_body.count("inputRow.addView("),
            3,
            "inputRow must contain strictly 3 Telegram views: [emojiToggleBtn, editText, attachBtn]",
        )
        for sym in (
            "inputRow.addView(emojiToggleBtn,",
            "inputRow.addView(editText,",
            "inputRow.addView(attachBtn,",
            "toggleActiveSenderStealthily();",
        ):
            self.assertIn(sym, comp_body, f"missing clean composer symbol in buildComposer: {sym}")

        # Stealth sender switch gives haptic + brief BulletinFactory feedback
        for sym in (
            "BulletinFactory.of(this).createSimpleBulletin(",
            "Bulletin.DURATION_SHORT",
            "HapticFeedbackConstants.KEYBOARD_TAP",
        ):
            self.assertIn(sym, act_txt, f"missing stealth sender feedback symbol: {sym}")

        # 2. Full Sticker & GIF structured persistence/serialization in ColgramFakeChatStore
        for sym in (
            "public long documentId;",
            "public long accessHash;",
            'public String fileReferenceB64 = "";',
            "public int dcId;",
            'public String mimeType = "";',
            'public String stickerAlt = "";',
            "public byte[] getFileReferenceBytes()",
            "public void setFileReferenceBytes(",
            "public void applyDocumentMetadata(",
            "public void syncDocumentMetaToServiceMeta()",
            "public void hydrateDocumentMetaFromServiceMeta()",
            "public static int[] clampGifDimensions(",
            "public static String normalizeStickerOrGifMime(",
            "buildPersistedServiceMetaJson(",
            '"documentId"',
            '"accessHash"',
            '"fileReferenceB64"',
            '"dcId"',
            '"mimeType"',
            '"stickerAlt"',
            '"localMediaPath"',
        ):
            self.assertIn(sym, store_txt, f"missing Sticker/GIF store persistence symbol: {sym}")

        # 3. Full 3-tab EmojiView + Sticker/GIF Quick Picker + TL_messageMediaDocument rendering in FakeChatActivity
        for sym in (
            "ev.fixBottomTabContainerTranslation = false;",
            "ev.setAllow(true, true, true, false);",
            "ev.setStickersBanned(false, false, 0L);",
            "emojiView.setBottomInset(",
            "emojiView.switchToGifRecent()",
            "handlePickedGifObject(",
            "downloadAndSendRemoteGif(",
            "showStickerGifPickerSheet(",
            "importLocalStickerOrGif(",
            "populateFakeMessageFromDocument(",
            "buildStickerOrGifDocument(",
            "new TLRPC.TL_messageMediaDocument()",
            "new TLRPC.TL_documentAttributeSticker()",
            "new TLRPC.TL_documentAttributeAnimated()",
            "new TLRPC.TL_documentAttributeImageSize()",
            "new TLRPC.TL_documentAttributeVideo()",
            "new TLRPC.TL_inputStickerSetEmpty()",
            "MessageObject.isAnimatedStickerDocument(doc, true)",
            "MessageObject.isVideoStickerDocument(doc)",
            "ImageLoader.AUTOPLAY_FILTER",
            "mdc.getStickerSets(MediaDataController.TYPE_IMAGE)",
            "mdc.getRecentStickers(MediaDataController.TYPE_FAVE)",
            "mdc.getRecentGifs()",
            "R.drawable.msg_sticker",
            "R.drawable.msg_gif",
        ):
            self.assertIn(sym, act_txt, f"missing Sticker/GIF picker or rendering symbol: {sym}")

    def test_09_cg37_original_telegram_components_zero_ai_slop_and_reactions(self):
        act_txt = (TEMPLATES_DIR / "ColgramFakeChatActivity.java").read_text(encoding="utf-8")
        list_txt = (TEMPLATES_DIR / "ColgramFakeChatListActivity.java").read_text(encoding="utf-8")
        store_txt = (CORE_DIR / "ColgramFakeChatStore.java").read_text(encoding="utf-8")

        # 1. Zero AI-slop / giveaway strings in live FakeChat view
        for forbidden in (
            '"Цитата"',
            "Цитата · ",
            "Ответ · ",
            "Ответить с цитатой",
            "Изменить цитату",
            "contextBannerQuoteChip",
            "Вложение / опция отправки",
            "buildQuickReactionStrip",
            "QUICK_REACTIONS",
            "showAttachSheet(",
        ):
            self.assertNotIn(forbidden, act_txt, f"AI-slop artifact must NOT exist in ColgramFakeChatActivity: {forbidden}")

        # 2. Real Original Telegram ChatAttachAlert wiring (Gallery + Camera + File + Music + Location)
        for sym in (
            "new ChatAttachAlert(act, this, false, false, true, resourceProvider)",
            "ChatAttachAlert.ChatAttachViewDelegate",
            "ChatAttachAlertDocumentLayout.DocumentSelectActivityDelegate",
            "attachBtn.setOnClickListener(v -> openNativeChatAttachAlert())",
            "chatAttachAlert.getPhotoLayout().loadGalleryPhotos()",
            "chatAttachAlert.enableDefaultMode()",
            "chatAttachAlert.init()",
            "chatAttachAlert.setDocumentsDelegate(this)",
            "chatAttachAlert.setAudioSelectDelegate(",
            "chatAttachAlert.setLocationActivityDelegate(",
            "chatAttachAlert.onResume()",
            "chatAttachAlert.onPause()",
            "chatAttachAlert.onDestroy()",
            "public void didSelectFiles(",
            "public void startDocumentSelectActivity()",
            "importLocalAudioMessages(",
            "importLocalGeoLocation(",
            "new TLRPC.TL_documentAttributeFilename()",
            "new TLRPC.TL_messageMediaGeo()",
        ):
            self.assertIn(sym, act_txt, f"missing real ChatAttachAlert wiring: {sym}")

        for sym in (
            'MEDIA_FILE = "file"',
            'MEDIA_AUDIO = "audio"',
            'MEDIA_LOCATION = "location"',
            "public static boolean toggleReaction(",
            "public static long parseAnimatedReactionDocId(",
            "public static String resolveDoubleTapReactionEmoji(",
            "public static String formatCleanReplyAuthor(",
        ):
            self.assertIn(sym, store_txt, f"missing CG37 FakeChatStore helper: {sym}")

        # 3. Real Telegram Scrim + ReactionsContainerLayout + ActionBarPopupWindow + PopupSwipeBackLayout
        for sym in (
            "new ReactionsContainerLayout(",
            "ReactionsContainerLayout.TYPE_DEFAULT",
            "ReactionsContainerLayout.ReactionsContainerDelegate",
            "public void onReactionClicked(",
            "ReactionsLayoutInBubble.VisibleReaction",
            "reactionsLayout.setMessage(targetMo, null, true)",
            "finalReactionsLayout.startEnterAnimation(true)",
            "new ChatScrimPopupContainerLayout(act)",
            "new ActionBarPopupWindow.ActionBarPopupWindowLayout(",
            "ActionBarPopupWindow.ActionBarPopupWindowLayout.FLAG_USE_SWIPEBACK",
            "new ActionBarPopupWindow(",
            "new ActionBarMenuSubItem(",
            "popupLayout.addViewToSwipeBack(",
            "popupLayout.getSwipeBack().openForeground(",
            "popupLayout.getSwipeBack().closeForeground()",
            "ScrimOptions.makeGlobalBlurBitmaps(",
            "Blur3Utils.checkBitmapSourceMatrixScale(",
            "BlurredBackgroundProviderImpl.messageMenuBackground(resourceProvider)",
            "BlurredBackgroundProviderImpl.messageMenuReactionsBackground(resourceProvider)",
            "R.drawable.popup_fixed_alert4",
            "R.drawable.msg_arrowright",
            "R.drawable.msg_arrow_back",
            "R.style.PopupContextAnimation",
        ):
            self.assertIn(sym, act_txt, f"missing real Telegram scrim/menu/reaction component: {sym}")

        # 4. Working reactions: MESSAGE_FLAG_REACTIONS bit, reactionsChanged=true, instant cell refresh, double-tap
        for sym in (
            "msg.flags |= 1048576;",
            "mo.reactionsChanged = true;",
            "row.messageObject.reactionsChanged = true;",
            "forceRefreshVisibleReactionCell(",
            "ColgramFakeChatStore.toggleReaction(upd, emoticon, docId)",
            "public boolean hasDoubleTap(View view, int position)",
            "public void onDoubleTap(View view, int position, float x, float y)",
            "getDoubleTapReaction()",
        ):
            self.assertIn(sym, act_txt, f"missing working reaction invariant: {sym}")

        # 5. Real Telegram Apple Emojis via Emoji.replaceEmoji across FakeChatActivity & FakeChatListActivity
        self.assertGreaterEqual(
            act_txt.count("Emoji.replaceEmoji("),
            12,
            "ColgramFakeChatActivity must render Telegram Apple emojis via Emoji.replaceEmoji across all text views",
        )
        self.assertGreaterEqual(
            list_txt.count("Emoji.replaceEmoji("),
            3,
            "ColgramFakeChatListActivity must render Telegram Apple emojis via Emoji.replaceEmoji",
        )


if __name__ == "__main__":
    unittest.main()

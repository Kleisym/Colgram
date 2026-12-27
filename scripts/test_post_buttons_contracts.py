# -*- coding: utf-8 -*-
"""Contract & 2-pass idempotency tests for CG13 Workstream C (Multi-Row Colored Inline Post Buttons)."""

import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"
sys.path.insert(0, str(SCRIPTS))


def _eol_patch_fn(filepath: str, target: str, replacement: str, description: str = "") -> bool:
    p = Path(filepath)
    if not p.is_file():
        raise AssertionError(f"Missing target file for {description}: {filepath}")
    raw = p.read_bytes().decode("utf-8", errors="ignore")
    eol = "\r\n" if "\r\n" in raw else "\n"
    norm = raw.replace("\r\n", "\n")
    t_norm = target.replace("\r\n", "\n")
    r_norm = replacement.replace("\r\n", "\n")
    if r_norm in norm:
        return True
    if t_norm not in norm:
        raise AssertionError(f"Anchor not found for [{description}] in {filepath}")
    updated = norm.replace(t_norm, r_norm, 1).replace("\n", eol)
    p.write_bytes(updated.encode("utf-8"))
    return True


def _noop_patch_fn(*_args, **_kwargs):
    return True


def _strip_java_comments(src: str) -> str:
    no_block = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
    return re.sub(r"//[^\n]*", "", no_block)


def _strip_python_comments_and_docstrings(src: str) -> str:
    no_doc = re.sub(r'""".*?"""', "", src, flags=re.S)
    return re.sub(r"#[^\n]*", "", no_doc)


class PostButtonsContractsTests(unittest.TestCase):
    def test_pure_jvm_core_classes_have_no_org_json_or_android_deps(self):
        for name in ("ColgramPostButtonsModel.java", "ColgramBotApiPayload.java"):
            src = _strip_java_comments((CORE / name).read_text(encoding="utf-8"))
            self.assertNotIn("org.json", src, f"{name} must NOT depend on org.json")
            self.assertNotIn("android.", src, f"{name} must NOT depend on android.*")
            self.assertNotIn("java.util.Base64", src, f"{name} must stay Android API 24 compatible")

    def test_security_and_koliti_split_contracts(self):
        client = _strip_java_comments((CORE / "ColgramBotApiClient.java").read_text(encoding="utf-8"))
        for forbidden in ("viaConfiguredRelay", "pickRelayProxy", "getVerifiedPool", "getReachableRelays"):
            self.assertNotIn(forbidden, client, f"BotApiClient must never route tokens via {forbidden}")
        for required in (
            "ColgramDpiBypass.isBound()",
            "ColgramProxyManager.getCurrentActiveProxy()",
            "ColgramEndpoints.frontProxy()",
            "ColgramDohResolver.resolveOrNull(",
            "ColgramPinnedConnection.create(",
            "ColgramConfig.isMaxAnonymityEnabled()",
            "ColgramConfig.isStrictProxySecurityEnabled()",
            "setInstanceFollowRedirects(false)",
            "setChunkedStreamingMode(",
            "redactBotToken(",
        ):
            self.assertIn(required, client)

        store = _strip_java_comments((CORE / "ColgramPostButtonsStore.java").read_text(encoding="utf-8"))
        self.assertIn("AndroidKeyStore", store)
        self.assertIn("ColgramCryptoVault.encryptWithAad", store)
        self.assertIn("colgram_post_bot_vault_key", store)
        self.assertNotIn("java.util.Base64", store)

        bridge = _strip_java_comments((TEMPLATES / "ColgramPostButtonsBridge.java").read_text(encoding="utf-8"))
        self.assertIn("style.flags |= TLObject.FLAG_3;", bridge)
        self.assertIn("btn.flags |= TLObject.FLAG_10;", bridge)
        self.assertIn("TL_replyInlineMarkup", bridge)
        self.assertIn("TL_keyboard.TL_keyboardInlineButtonRow", bridge)
        self.assertIn("TL_keyboard.TL_keyboardInlineButton", bridge)
        self.assertIn("TL_messages_editMessage", bridge)
        self.assertIn("ColgramBotChatIdPolicy.resolveChatIds", bridge)
        for koliti_sym in ("ColgramAi", "ColgramKoliti", "ColgramNativeLlama"):
            self.assertNotIn(koliti_sym, bridge)

        sheet = _strip_java_comments((TEMPLATES / "ColgramPostButtonsSheet.java").read_text(encoding="utf-8"))
        self.assertIn("if (ColgramBuildFlags.KOLITI_ENABLED)", sheet)
        self.assertIn("ColgramGlobalOrbController.pushModalSuppression()", sheet)
        self.assertIn("ColgramGlobalOrbController.popModalSuppression()", sheet)
        self.assertIn("ColgramAeroStyler.Palette", sheet)
        self.assertIn("ColgramThemePolicy.contrastInkOn", sheet)
        self.assertNotIn("Toast.makeText(", sheet)
        for koliti_sym in ("ColgramAiActivity", "ColgramAiSheet", "ColgramAiOrbView", "ColgramAiEngine", "ColgramKoliti"):
            self.assertNotIn(koliti_sym, sheet)

    def test_patcher_scopes_five_files_and_preserves_attach_alert_safety(self):
        patcher_src = _strip_python_comments_and_docstrings((SCRIPTS / "post_buttons_patches.py").read_text(encoding="utf-8"))
        for fname in (
            "SendMessagesHelper.java",
            "ChatActivityEnterView.java",
            "ChatActivity.java",
            "GlassTabView.java",
            "ChatAttachAlert.java",
        ):
            self.assertIn(fname, patcher_src)
        self.assertIn("num == 17", patcher_src)
        self.assertIn("COLGRAM_BUTTONS", patcher_src)
        self.assertIn("openComposerBuilder(colgramChat)", patcher_src)
        for forbidden in ("colgramImportHud", "dismissInternal", "ChatAttachAlertPhotoLayout", "onDestroy()"):
            self.assertNotIn(forbidden, patcher_src)

    def test_two_pass_idempotency_on_temp_copy_of_real_telegram_src(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not present")
        import post_buttons_patches as pbp

        rel_targets = (
            "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/glass/GlassTabView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java",
        )
        with tempfile.TemporaryDirectory(prefix="colgram-pb-test-") as tmp:
            tmp_repo = Path(tmp) / "Telegram-Src"
            orig_eols = {}
            for rel in rel_targets:
                src = TG_SRC / rel
                dst = tmp_repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                raw = src.read_bytes()
                orig_eols[rel] = ("\r\n" in raw.decode("utf-8", errors="ignore"))

            # Pass 1
            pbp.apply(str(tmp_repo), _noop_patch_fn, _eol_patch_fn)
            pass1 = {rel: (tmp_repo / rel).read_bytes() for rel in rel_targets}

            smh = pass1[rel_targets[0]].decode("utf-8")
            self.assertEqual(smh.count("reqSend.flags |= 4;"), 2)
            self.assertIn("request.flags |= 4;", smh)
            self.assertIn("getUserConfig().getCurrentUser().bot", smh)
            self.assertIn("params != null ? params.get(\"bot\") : null", smh)
            self.assertIn("consumeBotPendingMediaMarkup(currentAccount, peer)", smh)

            enter = pass1[rel_targets[1]].decode("utf-8")
            self.assertNotIn("colgramPostButtonsButton", enter)
            self.assertNotIn("// colgram-post-buttons-field-right", enter)
            self.assertIn("// colgram-post-buttons-premium-emoji-bypass", enter)
            self.assertIn("colgramDraftButtonsBar", enter)
            self.assertIn("colgramPostButtonsBadge", enter)
            self.assertIn("colgramUpdatePostButtonsBadge()", enter)
            self.assertIn("colgramSendTextWithPendingButtons(", enter)
            self.assertIn("takeDraftMarkupForBot(currentAccount, dialog_id)", enter)
            self.assertIn("R.drawable.msg_mini_customize", enter)
            badge_init_block = enter.split("// colgram-post-buttons-badge-init", 1)[1].split(
                "// colgram-post-buttons-badge-deferred", 1
            )[0]
            self.assertNotIn("colgramUpdatePostButtonsBadge()", badge_init_block)
            badge_fn = enter.split("public void colgramUpdatePostButtonsBadge()", 1)[1].split(
                "public void checkSendButton(boolean animated)", 1
            )[0]
            self.assertIn("slowModeButton != null", badge_fn)
            self.assertLess(badge_fn.index("slowModeButton != null"), badge_fn.index("checkSendButton(false)"))
            set_dlg_fn = enter.split("public void setDialogId(long id, int account)", 1)[1]
            set_dlg_fn = (
                set_dlg_fn.split("sendPlainEnabled = true;", 1)[0]
                if "sendPlainEnabled = true;" in set_dlg_fn
                else set_dlg_fn[:6500]
            )
            self.assertIn("currentAccount = account;", set_dlg_fn)
            self.assertIn("// colgram-post-buttons-set-dialog", set_dlg_fn)
            self.assertLess(
                set_dlg_fn.index("currentAccount = account;"),
                set_dlg_fn.index("// colgram-post-buttons-set-dialog"),
            )

            chat = pass1[rel_targets[2]].decode("utf-8")
            self.assertIn("COLGRAM_REQ_PICK_POST_MEDIA = 9744;", chat)
            self.assertIn("colgram_post_buttons = 195;", chat)
            self.assertIn("ColgramPostButtonsSheet.detachForChat(this);", chat)
            self.assertIn("options.add(9992);", chat)
            self.assertIn("if (option == 9992)", chat)
            self.assertIn("ColgramPostButtonsSheet.handleActivityResult(", chat)
            self.assertIn("QuoteSpan.stripNewlineHacks", chat)
            self.assertIn("AndroidUtilities.getTrimmedString", chat)

            gtv = pass1[rel_targets[3]].decode("utf-8")
            self.assertIn("COLGRAM_BUTTONS(TabAnimationType.STATIC, R.drawable.msg_customize),", gtv)

            caa = pass1[rel_targets[4]].decode("utf-8")
            self.assertIn("colgramPostButtonsButton", caa)
            self.assertIn("num == 17", caa)
            self.assertIn("openComposerBuilder(colgramChat)", caa)
            self.assertIn("getAttachTabLabel()", caa)
            self.assertIn("colgramImportHud.dismiss();", caa)

            # Pass 2 must be byte-for-byte identical (strict 2-pass idempotency)
            pbp.apply(str(tmp_repo), _noop_patch_fn, _eol_patch_fn)
            pass2 = {rel: (tmp_repo / rel).read_bytes() for rel in rel_targets}
            for rel in rel_targets:
                self.assertEqual(pass1[rel], pass2[rel], f"Pass 2 mutated {rel}")
                text2 = pass2[rel].decode("utf-8")
                if orig_eols[rel]:
                    self.assertNotIn("\n", text2.replace("\r\n", ""), f"Bare LF introduced in CRLF file {rel}")
                else:
                    self.assertNotIn("\r\n", text2, f"CRLF introduced in LF file {rel}")


class TestPostButtonsMultiSurfaceContracts(unittest.TestCase):
    """Contracts for regular-user multi-surface Post Buttons (Workstream B)."""

    @staticmethod
    def _repo_root():
        from pathlib import Path
        return Path(__file__).resolve().parents[1]

    @staticmethod
    def _read_norm(rel_path: str) -> str:
        from pathlib import Path
        root = Path(__file__).resolve().parents[1]
        return (root / rel_path).read_text(encoding="utf-8").replace("\r\n", "\n")

    def test_bot_api_client_rung1_rung2_atyp3_and_emoji_fallback(self):
        src = self._read_norm("colgram-core/src/main/java/org/colgram/core/ColgramBotApiClient.java")
        self.assertIn("performHttpsViaAuthSocksBridge", src)
        self.assertIn("sendMessageWithGridFallback", src)
        self.assertIn("editReplyMarkupWithGridFallback", src)
        self.assertIn("sendMediaWithGridFallback", src)
        self.assertIn("withoutIconCustomEmojiIds", src)
        self.assertNotIn("ColgramHttp", "\n".join(
            ln for ln in src.splitlines() if not ln.lstrip().startswith("//") and not ln.lstrip().startswith("*")
        ))
        # Ensure Rung 1 DPI bridge & Rung 2 SOCKS5 both use performHttpsViaAuthSocksBridge rather than Proxy.Type.SOCKS
        rung1_idx = src.index("// Rung 1: Local DPI bypass listener")
        rung2_idx = src.index("// Rung 2: Explicit user-selected SOCKS5 proxy")
        rung3_idx = src.index("// Rung 3:", rung2_idx)
        self.assertIn("performHttpsViaAuthSocksBridge", src[rung1_idx:rung2_idx])
        self.assertNotIn("Proxy.Type.SOCKS", src[rung1_idx:rung2_idx])
        self.assertIn("performHttpsViaAuthSocksBridge", src[rung2_idx:rung3_idx])
        self.assertNotIn("Proxy.Type.SOCKS", src[rung2_idx:rung3_idx])

    def test_bridge_multisurface_forward_and_media_interception(self):
        src = self._read_norm("scripts/templates/ColgramPostButtonsBridge.java")
        for sym in (
            "enum DeliveryMode",
            "BOT_DM_FORWARD",
            "DIRECT_GROUP",
            "DIRECT_CHANNEL",
            "TL_messages_getHistory",
            "TL_messages_startBot",
            "TL_messages_forwardMessages",
            "drop_author",
            "discoverAvailableColgramBots",
            "openBotFather",
            "bindDraftPreviewBar",
            "sendStagedBotMediaFromDraft",
            "interceptComposerAttachPhotos",
            "interceptComposerPhotoEntry",
            "interceptComposerMediaSend",
            "colgramClearComposerAfterExternalSend",
            "withoutIconCustomEmojiIds",
            "fetchLatestBotDmMsgIdSync",
            "prevMaxMsgId > 0 && m.id <= prevMaxMsgId",
        ):
            self.assertIn(sym, src, f"Missing {sym} in ColgramPostButtonsBridge.java")
        self.assertNotIn("bestFallbackId", src, "Stale Bot-DM bestFallbackId must be removed")

    def test_sheet_showdialog_banner_and_global_editor(self):
        src = self._read_norm("scripts/templates/ColgramPostButtonsSheet.java")
        for sym in (
            "hostFragment.showDialog(",
            "inlineStatusBanner",
            "showSheetFeedback",
            "forwardWarnBanner",
            "discoverAvailableColgramBots",
            "openBotFather",
            "botQuickConnectRow",
            "initialPostText",
            "isFileReferencedByAnyDraft",
            "onlyForwardCompatibleButtons",
        ):
            self.assertIn(sym, src, f"Missing {sym} in ColgramPostButtonsSheet.java")
        # Ensure Grid Preview and Editor are no longer hidden in MODE_GLOBAL_SETUP
        self.assertNotIn(
            "if (mode != MODE_GLOBAL_SETUP) {\n            body.addView(buildGridPreviewCard()",
            src,
        )

    def test_cg17_rich_formatting_and_progressive_fallback_contracts(self):
        payload = self._read_norm("colgram-core/src/main/java/org/colgram/core/ColgramBotApiPayload.java")
        for sym in (
            "hasCustomEmojiEntities(",
            "withoutCustomEmojiEntities(",
            "isButtonIconSpecificEmojiError(",
            "isCustomEmojiRejectedError(",
        ):
            self.assertIn(sym, payload, sym)

        client = self._read_norm("colgram-core/src/main/java/org/colgram/core/ColgramBotApiClient.java")
        for sym in (
            "executeWithProgressiveCustomEmojiFallback(",
            "withoutCustomEmojiEntities(",
            "isButtonIconSpecificEmojiError(",
        ):
            self.assertIn(sym, client, sym)

        bridge = self._read_norm("scripts/templates/ColgramPostButtonsBridge.java")
        for sym in (
            "extractRichTextAndEntities(",
            "QuoteSpan.stripNewlineHacks(",
            "new SpannableStringBuilder(",
            "getAttachTabLabel()",
            "openComposerBuilder(",
            "getEditField().getTextToUse()",
            "formatCustomEmojiStrippedSuffix(",
            "missingBotTokenNotice(",
        ):
            self.assertIn(sym, bridge, sym)

        sheet = self._read_norm("scripts/templates/ColgramPostButtonsSheet.java")
        for sym in (
            "new EditTextCaption(",
            "new EmojiView(",
            "allowEmojisForNonPremium(true)",
            "AnimatedEmojiSpan.cloneSpans(",
            "MediaDataController.stringsEqual(",
            "detachEmojiViewObservers(",
        ):
            self.assertIn(sym, sheet, sym)

    def test_patcher_clean_and_cg14_upgrade_two_pass_idempotency(self):
        import shutil
        import sys
        import tempfile
        from pathlib import Path

        root = self._repo_root()
        scripts_dir = str(root / "scripts")
        if scripts_dir not in sys.path:
            sys.path.insert(0, scripts_dir)
        import post_buttons_patches

        # Assert scoped ChatAttachAlert (num==17 only) and GlassTabView usage with zero Lock #16 edits
        patcher_src = self._read_norm("scripts/post_buttons_patches.py")
        body_after_defs = patcher_src[patcher_src.index("def _eol_replace"):]
        self.assertIn("ChatAttachAlert.java", body_after_defs)
        self.assertIn("GlassTabView.java", body_after_defs)
        self.assertIn("num == 17", body_after_defs)
        self.assertIn("COLGRAM_BUTTONS", body_after_defs)
        self.assertIn("openComposerBuilder(colgramChat)", body_after_defs)
        for forbidden in ("colgramImportHud", "dismissInternal", "ChatAttachAlertPhotoLayout"):
            self.assertNotIn(forbidden, body_after_defs)

        def make_fake_patcher(call_log):
            def _patch_eol(path, old, new, label):
                raw = Path(path).read_bytes().decode("utf-8")
                eol = "\r\n" if "\r\n" in raw else "\n"
                norm = raw.replace("\r\n", "\n")
                cnt = norm.count(old)
                self.assertEqual(cnt, 1, f"{label}: expected 1 match in {path}, got {cnt}")
                call_log.append(label)
                updated = norm.replace(old, new, 1).replace("\n", eol)
                Path(path).write_bytes(updated.encode("utf-8"))
            return _patch_eol

        clean_smh = """package org.telegram.messenger;
public class SendMessagesHelper {
    void a() {
            if (replyMarkup != null && encryptedChat == null) {
                newMsg.flags |= TLRPC.MESSAGE_FLAG_HAS_MARKUP;
                newMsg.reply_markup = replyMarkup;
                String bot = params.get("bot");
                if (bot != null) {
                    newMsg.via_bot_id = Long.parseLong(bot);
                }
            }
                        reqSend.invert_media = newMsg.invert_media;
                        applyMonoForumPeerId(request, sendMessageParams.monoForumPeer);
    }
    void b() {
                        reqSend.invert_media = newMsg.invert_media;
                        applyMonoForumPeerId(sendMessageParams.req, sendMessageParams.monoForumPeer);
                        reqSend.invert_media = newMsg.invert_media;
                        applyMonoForumPeerId(reqSend, sendMessageParams.monoForumPeer);
                        if (sendMessageParams.suggestionParams != null) {}
                        reqSend.invert_media = newMsg.invert_media;
                        applyMonoForumPeerId(reqSend, sendMessageParams.monoForumPeer);
                        if (retryMessageObject == null) {}
                        if (delayedMessage != null) {
                            delayedMessage.sendRequest = request;
                        }
                        applyMonoForumPeerId(request, sendMessageParams.monoForumPeer);
                        reqSend = request;
    }
}
"""
        clean_enter = """package org.telegram.ui.Components;
public class ChatActivityEnterView {
    void init() {
        textFieldContainer.setClipChildren(false);
        textFieldContainer.setClipToPadding(false);
        textFieldContainer.setPadding(0, dp(1), 0, 0);
        addView(textFieldContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.BOTTOM, 0, 1, 0, 0));
                        notifyButton.setContentDescription(silent ? getString("AccDescrChanSilentOn", R.string.AccDescrChanSilentOn) : getString("AccDescrChanSilentOff", R.string.AccDescrChanSilentOff));
                        updateFieldHint(true);
                    }
                });
            }

            attachButton = new ImageView(context) {
            };
        sendButton.setOnLongClickListener(this::onSendLongClick);
        if (AndroidUtilities.isAccessibilityScreenReaderEnabled()) {
            sendButtonContainer.setOnLongClickListener(this::onSendLongClick);
        }
                    sendPopupLayout.addView(sendWithoutSoundButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));
                }
                sendPopupLayout.setupRadialSelectors(getThemedColor(Theme.key_dialogButtonSelector));
                } else {
                    sendWhenOnlineButton.setVisibility(GONE);
                }
            }
            sendPopupLayout.measure(MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST));
                } else {
                    dismissSendPreviewSent = !shownDialog;
                    AndroidUtilities.cancelRunOnUIThread(dismissSendPreview);
                    AndroidUtilities.runOnUIThread(dismissSendPreview, 500);
                }
            });
        }
        options.setupSelectors();
    }
    public int getBackgroundTop() {
        int t = getTop();
        if (topView != null && topView.getVisibility() == View.VISIBLE) {
            t += topView.getLayoutParams().height;
        }
        return t;
    }

    @Override
    protected boolean drawChild(Canvas canvas, View child, long drawingTime) {
        boolean clip = child == topView || child == textFieldContainer;
        if (clip) {
            final float separatorY = getMeasuredHeight() - animatorInputFieldHeight.getFactor();
            canvas.save();
            if (child == textFieldContainer) {
                canvas.clipRect(0, separatorY, getMeasuredWidth(), getMeasuredHeight());
            }
            if (child == topView) {
                canvas.clipRect(0, 0, getMeasuredWidth(), separatorY);
            }
        }
        return true;
    }
    private boolean resizeForTopViewLastShow;
    private void resizeForTopView(boolean show) {
        if (resizeForTopViewLastShow == show) {
            return;
        }

        LayoutParams layoutParams = (LayoutParams) textFieldContainer.getLayoutParams();
        layoutParams.topMargin = (show ? topView.getLayoutParams().height : 0);
        layoutParams.topMargin += dp(9); // for prevent clipping
        textFieldContainer.setLayoutParams(layoutParams);

        resizeForTopViewLastShow = show;
        setMinimumHeight(dp(44) + (show ? topView.getLayoutParams().height : 0));
    }
    public void checkChannelRights() {
        if (parentFragment == null) {
            return;
        }
        updateRecordButton(parentFragment.getCurrentChat(), parentFragment.getCurrentUserInfo());
    }
    public void setDialogId(long id, int account) {
        dialog_id = id;
    }
    void sendMessageInternal() {
            if (checkPremiumAnimatedEmoji(currentAccount, dialog_id, parentFragment, null, message)) {
                return;
            }
            if (processSendingText(message, notify, scheduleDate, scheduleRepeatPeriod, payStars)) {
                if (delegate.hasForwardingMessages() || (scheduleDate != 0 && !isInScheduleMode()) || isInScheduleMode()) {
                    if (messageEditText != null) {
                        messageEditText.setText("");
                    }
                    if (delegate != null) {
                        delegate.onMessageSend(message, notify, scheduleDate, scheduleRepeatPeriod, payStars);
                    }
                } else {
                    messageTransitionIsRunning = false;
                    AndroidUtilities.runOnUIThread(moveToSendStateRunnable = () -> {
                        moveToSendStateRunnable = null;
                        hideTopView(true);
                        if (messageEditText != null) {
                            messageEditText.setText("");
                        }
                        if (delegate != null) {
                            delegate.onMessageSend(message, notify, scheduleDate, scheduleRepeatPeriod, payStars);
                        }
                    }, 200);
                }
            }
    }
    boolean processSendingText() {
        int maxLength = accountInstance.getMessagesController().getMaxMessageLength();
        if (text.length() != 0) {
            do {
                SendMessagesHelper.getInstance(currentAccount).sendMessage(params);
                start = end + 1;
            } while (end != text.length());
        }
        return false;
    }
    public void checkSendButton(boolean animated) {
        if (editingMessageObject != null || recordingAudioVideo) {
        } else if (message.length() > 0 || forceShowSendButton || richDraftActive || audioToSend != null || videoToSendMessageObject != null || slowModeTimer == Integer.MAX_VALUE && !isSlowModeIgnored() || isLiveComment && getStarsPrice() > 0 || animatorIsBlockedByStreaming.getValue()) {
        }
    }
    void updateFieldRight(int attachVisible) {
        if (attachVisible == 0) {
        } else if (attachVisible == 1 || attachVisible == 2/* && layoutParams.rightMargin != dp(2)*/) {
            if (botButton != null && botButton.getVisibility() == VISIBLE && scheduledButton != null && scheduledButton.getVisibility() == VISIBLE && attachButton != null && attachButton.getVisibility() == VISIBLE) {
                layoutParams.rightMargin = dp(146);
            } else if (botButton != null && botButton.getVisibility() == VISIBLE || notifyButton != null && notifyButton.getVisibility() == VISIBLE || scheduledButton != null && scheduledButton.getTag() != null) {
                layoutParams.rightMargin = dp(98);
            } else {
                layoutParams.rightMargin = dp(50);
            }
        }
    }
    private void checkUi_TopViewVisibility() {
        final float visibility = animatorTopViewVisibility.getFloatValue();

        if (topView != null) {
            final float y = getMeasuredHeight() - animatorInputFieldHeight.getFactor();

            topView.setTranslationY(y - topView.getMeasuredHeight() * visibility);
            topView.setVisibility(visibility > 0 ? VISIBLE : GONE);
        }

        resizeForTopView(visibility > 0);
    }



    private float calculateIslandTotalHeight(boolean target) {
        final float fieldHeight = target ?
            animatorInputFieldHeight.getToFactor():
            animatorInputFieldHeight.getFactor();

        final float topViewVisibility = target ?
            (animatorTopViewVisibility.getValue() ? 1 : 0):
            animatorTopViewVisibility.getFloatValue();

        return fieldHeight + (topView != null ? topView.getMeasuredHeight() : 0) * topViewVisibility;
    }
}
"""
        clean_chat = """package org.telegram.ui;
public class ChatActivity {
    private static final int COLGRAM_REQ_PICK_VIDEO_WALLPAPER = 9743;
    private final static int colgram_select_between = 194;
    void destroy() {
        colgramLoadedWallpaperImagePath = null;
        colgramLoadedWallpaperDrawable = null;
    }
    void headerClick() {
                } else if (id == colgram_dm_auto_delete_mute) {
                    colgramToggleDmAutoDeleteMute();
                }
    }
    void createHeader() {
                @Override
                public void onShowSubMenu() {
                    updateScrimSourceBitmap();
                    colgramUpdateDmMuteMenuItem();
                }
            if (themeDelegate.isThemeChangeAvailable(true)) {
                headerItem.lazilyAddSubItem(change_colors, R.drawable.msg_background, LocaleController.getString(R.string.SetWallpapers));
                if (colgramHasAnyRemovableWallpaper()) {
                    headerItem.lazilyAddSubItem(colgram_clear_wallpaper, R.drawable.msg_delete, "Убрать обои");
                }
            }
    }
    void onActivityResult() {
        if (resultCode == Activity.RESULT_OK) {
            if (requestCode == COLGRAM_REQ_PICK_VIDEO_WALLPAPER) {}
        }
    }
    void didPressedButton() {
                        if (!selectedPhotos.isEmpty()) {
                            final int albumsCount = (int) Math.ceil(selectedPhotos.size() / 10f);
                        }
    }
    void didSelectFiles() {
            if (hasFiles) {
                SendMessagesHelper.prepareSendingDocuments(getAccountInstance(), files, files, null, caption, captionEntities, null, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, editingMessageObject, notify, scheduleDate, scheduleRepeatPeriod, null, getMessageChatSendParams(), effectId, invertMedia, payStars, getSendMonoForumPeerId(), getSendMessageSuggestionParams());
            }
    }
    @Override
    public void didSelectPhotos(ArrayList<SendMessagesHelper.SendingMediaInfo> photos, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long payStars) {
        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);
    }
    public void didSelectSearchPhotos() {
        if (photos.isEmpty()) {
            return;
        }
        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);
        SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, false, true, editingMessageObject, notify, scheduleDate, 0, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, 0, getSendMonoForumPeerId(), messageSuggestionParams);
    }
    void sendPhotosGroup() {
            fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);
            SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, forceDocument, true, null, notify, scheduleDate, 0, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, 0, getSendMonoForumPeerId(), messageSuggestionParams);
    }
    void updateBottomOverlay() {
        bottomChannelButtonsLayout.showButton(ChatActivityChannelButtonsLayout.BUTTON_GIGA_GROUP_INFO, showGigaGroupButton && bottomChannelButtonsLayout.getVisibility() == View.VISIBLE, animated);

        checkRaiseSensors();
    }
    void option() {
            selectedObject = null;
            selectedObjectGroup = null;
            selectedObjectToEditCaption = null;
            closeMenu(true);
            return;
        }

        boolean preserveDim = false;
        switch (option) {
        }
    }
    void sendMedia() {
        fillEditingMediaWithCaption(photoEntry.caption, photoEntry.entities);
        AlertsCreator.ensurePaidMessageConfirmation(currentAccount, getDialogId(), 1, payStars -> {
        });
    }
    void menu() {
        final MessageObject message = selectedObject;
        final MessageObject.GroupedMessages groupedMessages = selectedObjectGroup;
    }
    private boolean colgramIsMessageSelected(MessageObject obj) {
        return false;
    }
}
"""
        clean_gtv = """package org.telegram.ui.Components.glass;
public class GlassTabView {
    public enum TabAnimation {
        LINK(TabAnimationType.STATIC, R.drawable.tabs_link_24),
        ARTICLE(R.raw.tab_article, R.raw.tab_article_reverse);
    }
}
"""
        clean_caa = """package org.telegram.ui.Components;
public class ChatAttachAlert {
    void click(int num) {
                } else if (num == 5) {
                }
    }
    class ButtonsAdapter {
        private int locationButton;
        void onBind() {
                    boolean err = false;
                    boolean needPremium = false;
                    } else if (position == locationButton) {
                        attachButton.setTextAndIcon(6, getString(R.string.ChatLocation), GlassTabView.TabAnimation.LOCATION);
                        attachButton.setTag(6);
                    }
                    attachButton.glassTabView.setCounter(err ? "!" : null, err, false);
        }
        public void notifyDataSetChanged() {
            locationButton = -1;
            if (isPollAttach) {
            } else {
                if (plainTextEnabled) {
                    locationButton = buttonsCount++;
                }
            }
        }
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            smh_rel = Path("TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java")
            enter_rel = Path("TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java")
            chat_rel = Path("TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            gtv_rel = Path("TMessagesProj/src/main/java/org/telegram/ui/Components/glass/GlassTabView.java")
            caa_rel = Path("TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java")
            for rel, txt in (
                (smh_rel, clean_smh),
                (enter_rel, clean_enter),
                (chat_rel, clean_chat),
                (gtv_rel, clean_gtv),
                (caa_rel, clean_caa),
            ):
                p = Path(tmp) / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_bytes(txt.replace("\n", "\r\n").encode("utf-8"))

            calls1 = []
            post_buttons_patches.apply(tmp, None, make_fake_patcher(calls1))
            self.assertGreater(len(calls1), 0)

            enter_patched = (Path(tmp) / enter_rel).read_bytes().decode("utf-8")
            chat_patched = (Path(tmp) / chat_rel).read_bytes().decode("utf-8")
            gtv_patched = (Path(tmp) / gtv_rel).read_bytes().decode("utf-8")
            caa_patched = (Path(tmp) / caa_rel).read_bytes().decode("utf-8")
            self.assertNotIn("colgramPostButtonsButton", enter_patched)
            self.assertNotIn("// colgram-post-buttons-field-right", enter_patched)
            for sym in (
                "colgramDraftButtonsBar",
                "colgramSendPopupButtonsItem",
                "colgramDeferClearOnExternalSend",
                "colgramHasPendingStagedMedia",
                "animatorIsBlockedByStreaming.getValue() || (parentFragment != null && parentFragment.colgramHasPendingStagedMedia())",
                "checkUi_TopViewVisibility",
                "calculateIslandTotalHeight",
                "colgramUpdatePostButtonsBadge",
                "// colgram-post-buttons-badge-deferred",
                "slowModeButton != null",
                "// colgram-post-buttons-premium-emoji-bypass",
            ):
                self.assertIn(sym, enter_patched)
            badge_init_clean = enter_patched.split("// colgram-post-buttons-badge-init", 1)[1].split(
                "// colgram-post-buttons-badge-deferred", 1
            )[0]
            self.assertNotIn("colgramUpdatePostButtonsBadge()", badge_init_clean)
            for sym in (
                "colgramPostButtonsItem",
                "colgramUpdatePostButtonsHeaderItem",
                "colgramClearComposerAfterExternalSend",
                "QuoteSpan.stripNewlineHacks",
                "AndroidUtilities.getTrimmedString",
                "colgramHasPendingStagedMedia",
                "interceptComposerAttachPhotos",
                "interceptComposerPhotoEntry",
                "interceptComposerMediaSend",
                "chatMode == MODE_SAVED",
            ):
                self.assertIn(sym, chat_patched)
            self.assertIn("COLGRAM_BUTTONS(TabAnimationType.STATIC, R.drawable.msg_customize),", gtv_patched)
            for sym in (
                "colgramPostButtonsButton",
                "getAttachTabLabel()",
                "openComposerBuilder(colgramChat)",
                "num == 17",
            ):
                self.assertIn(sym, caa_patched)

            # Pass 2 on clean-patched tree MUST be a complete no-op and preserve CRLF
            calls2 = []
            post_buttons_patches.apply(tmp, None, make_fake_patcher(calls2))
            self.assertEqual(calls2, [])
            self.assertIn("\r\n", enter_patched)
            self.assertIn("\r\n", caa_patched)

        # Also verify upgrading + 2-pass idempotency on real Telegram-Src copies across all 5 files (temp copy only!)
        tg_src = root / "Telegram-Src"
        if tg_src.is_dir():
            rel_files = (
                "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
                "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java",
                "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
                "TMessagesProj/src/main/java/org/telegram/ui/Components/glass/GlassTabView.java",
                "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java",
            )
            if all((tg_src / r).is_file() for r in rel_files):
                with tempfile.TemporaryDirectory() as tmp2:
                    for r in rel_files:
                        dst = Path(tmp2) / r
                        dst.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copy2(tg_src / r, dst)
                    c1 = []
                    post_buttons_patches.apply(tmp2, None, make_fake_patcher(c1))
                    c2 = []
                    post_buttons_patches.apply(tmp2, None, make_fake_patcher(c2))
                    self.assertEqual(c2, [])


if __name__ == "__main__":
    unittest.main()
